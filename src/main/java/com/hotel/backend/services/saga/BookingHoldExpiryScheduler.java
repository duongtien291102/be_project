package com.hotel.backend.services.saga;

import com.hotel.backend.models.Booking;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.services.CancellationPolicyService;
import com.hotel.backend.services.RealtimeNotificationService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.services.TrustScoreService;
import com.hotel.backend.services.WaitlistService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class BookingHoldExpiryScheduler {

    private static final long PENDING_VERIFICATION_LOCK_EXTENSION_HOURS = 24L;
    private static final long VERIFICATION_REMINDER_INTERVAL_MINUTES = 30L;
    private static final long NO_SHOW_REMINDER_INTERVAL_MINUTES = 60L;

    private final BookingRepository bookingRepository;
    private final RoomNightLockRepository roomNightLockRepository;
    private final RoomAvailabilityService roomAvailabilityService;
    private final BookingSagaOrchestrator bookingSagaOrchestrator;
    private final InventoryLockService inventoryLockService;
    private final CancellationPolicyService cancellationPolicyService;
    private final RealtimeNotificationService realtimeNotificationService;
    private final TrustScoreService trustScoreService;
    private final WaitlistService waitlistService;
    private final MongoTemplate mongoTemplate;

    private final ConcurrentHashMap<String, Instant> verificationReminderLastSent = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> noShowReminderLastSent = new ConcurrentHashMap<>();
    private volatile LocalDate lastSyncedHotelDate = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);

    @Scheduled(fixedDelayString = "${app.booking.expiry-sweep-ms:10000}")
    public void sweepExpiredBookingHolds() {
        Instant now = Instant.now();

        List<Booking> expiredHolds = bookingRepository.findByStatusAndHoldExpiresAtBefore("Đang giữ chỗ", now);
        expireBookingsByStatus(expiredHolds, "Đang giữ chỗ", true, "Hết thời gian giữ chỗ thanh toán VietQR", now);

        List<Booking> overduePendingVerifications = bookingRepository.findByStatusAndHoldExpiresAtBefore("Chờ xác nhận thanh toán", now);
        handleOverduePendingVerifications(overduePendingVerifications, now);

        List<RoomNightLock> orphanExpiredLocks = roomNightLockRepository.findByLockTypeAndExpiresAtBefore("HOLD", now);
        if (!orphanExpiredLocks.isEmpty()) {
            Set<String> candidateBookingIds = orphanExpiredLocks.stream()
                    .map(RoomNightLock::getBookingId)
                    .filter(Objects::nonNull)
                    .filter(id -> !id.isBlank())
                    .collect(Collectors.toSet());

            Set<String> protectedBookingIds = new HashSet<>();
            if (!candidateBookingIds.isEmpty()) {
                for (Booking b : bookingRepository.findAllById(candidateBookingIds)) {
                    if ("Chờ xác nhận thanh toán".equals(b.getStatus())) {
                        protectedBookingIds.add(b.getId());
                    }
                }
            }

            if (!protectedBookingIds.isEmpty()) {
                Instant extendedLockExpiry = now.plus(PENDING_VERIFICATION_LOCK_EXTENSION_HOURS, ChronoUnit.HOURS);
                for (String protectedBookingId : protectedBookingIds) {
                    try {
                        inventoryLockService.extendHoldExpiry(protectedBookingId, extendedLockExpiry);
                    } catch (Exception ex) {
                        log.warn("Failed to extend HOLD lock for pending verification booking {}: {}",
                                protectedBookingId, ex.getMessage());
                    }
                }
            }

            List<RoomNightLock> deletableOrphanLocks = orphanExpiredLocks.stream()
                    .filter(lock -> lock.getBookingId() == null || !protectedBookingIds.contains(lock.getBookingId()))
                    .toList();

            if (!deletableOrphanLocks.isEmpty()) {
                Set<String> affectedRoomIds = deletableOrphanLocks.stream()
                        .map(RoomNightLock::getRoomId)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());

                roomNightLockRepository.deleteAll(deletableOrphanLocks);
                log.info("Cleaned {} orphan expired HOLD room-night locks across {} rooms",
                        deletableOrphanLocks.size(), affectedRoomIds.size());

                for (String roomId : affectedRoomIds) {
                    try {
                        roomAvailabilityService.recomputeTodayRoomStatus(roomId);
                    } catch (Exception ex) {
                        log.warn("Failed to recompute room status for room {} after orphan lock cleanup: {}",
                                roomId, ex.getMessage());
                    }
                }
            }
        }

        try {
            waitlistService.expireStaleNotifications();
        } catch (Exception ex) {
            log.warn("Failed to expire stale waitlist notifications: {}", ex.getMessage());
        }

        sweepNoShowCandidates(now);

        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
        if (!today.equals(lastSyncedHotelDate)) {
            lastSyncedHotelDate = today;
            try {
                roomAvailabilityService.recomputeAllTodayRoomStatuses(true);
                log.info("Reconciled all room statuses after hotel date rollover to {}", today);
            } catch (Exception ex) {
                log.warn("Failed to reconcile all room statuses after date rollover to {}: {}",
                        today, ex.getMessage());
            }
        }
    }

    private void sweepNoShowCandidates(Instant now) {
        try {
            LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
            List<Booking> pendingCheckIns = bookingRepository.findByStatusAndCheckInLessThanEqual(
                    "Chờ check-in", today.toString());
            Set<String> activeIds = new HashSet<>();
            Instant reminderCutoff = now.minus(NO_SHOW_REMINDER_INTERVAL_MINUTES, ChronoUnit.MINUTES);

            for (Booking booking : pendingCheckIns) {
                if (booking.getId() == null) {
                    continue;
                }
                if (!cancellationPolicyService.isNoShowCandidate(booking, now)) {
                    continue;
                }
                activeIds.add(booking.getId());
                Instant lastSent = noShowReminderLastSent.get(booking.getId());
                if (lastSent == null || lastSent.isBefore(reminderCutoff)) {
                    noShowReminderLastSent.put(booking.getId(), now);
                    String guarantee = "GUARANTEED".equalsIgnoreCase(booking.getGuaranteeType())
                            ? "Có bảo đảm/đã cọc"
                            : "Không cọc (Pay at hotel)";
                    String message = "Đơn " + booking.getId()
                            + " (Phòng " + booking.getRoomId()
                            + " · " + guarantee + ") đã quá mốc nhận phòng ngày " + booking.getCheckIn()
                            + ". Vui lòng liên hệ khách hoặc xác nhận Không đến (No-Show).";
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("id", booking.getId());
                    payload.put("bookingId", booking.getId());
                    payload.put("roomId", booking.getRoomId());
                    payload.put("roomName", booking.getRoomName());
                    payload.put("customerName", booking.getCustomerName());
                    payload.put("phone", booking.getPhone());
                    payload.put("checkIn", booking.getCheckIn());
                    payload.put("guaranteeType", booking.getGuaranteeType());
                    payload.put("paidAmount", booking.getPaidAmount());
                    payload.put("message", message);
                    realtimeNotificationService.broadcast("NO_SHOW_CANDIDATE_REMINDER", payload);
                }
            }
            noShowReminderLastSent.keySet().removeIf(id -> !activeIds.contains(id));
        } catch (Exception ex) {
            log.warn("Failed to sweep no-show candidates: {}", ex.getMessage());
        }
    }

    private void handleOverduePendingVerifications(List<Booking> bookings, Instant now) {
        Set<String> activeOverdueIds = bookings.stream()
                .map(Booking::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        verificationReminderLastSent.keySet().removeIf(id -> !activeOverdueIds.contains(id));

        Instant reminderCutoff = now.minus(VERIFICATION_REMINDER_INTERVAL_MINUTES, ChronoUnit.MINUTES);
        Instant lockThreshold = now.plus(1, ChronoUnit.HOURS);
        Instant extendedLockExpiry = now.plus(PENDING_VERIFICATION_LOCK_EXTENSION_HOURS, ChronoUnit.HOURS);

        for (Booking booking : bookings) {
            try {
                List<RoomNightLock> locks = roomNightLockRepository.findByBookingId(booking.getId());
                boolean needsLockExtension = locks.stream()
                        .anyMatch(lock -> "HOLD".equalsIgnoreCase(lock.getLockType())
                                && lock.getExpiresAt() != null
                                && lock.getExpiresAt().isBefore(lockThreshold));
                if (needsLockExtension) {
                    inventoryLockService.extendHoldExpiry(booking.getId(), extendedLockExpiry);
                    log.info("Extended HOLD locks by {}h for pending verification booking {} (holdExpiresAt={})",
                            PENDING_VERIFICATION_LOCK_EXTENSION_HOURS, booking.getId(), booking.getHoldExpiresAt());
                }

                Instant lastSent = verificationReminderLastSent.get(booking.getId());
                if (lastSent == null || lastSent.isBefore(reminderCutoff)) {
                    verificationReminderLastSent.put(booking.getId(), now);
                    String message = "Đơn " + booking.getId()
                            + " (Phòng " + booking.getRoomId()
                            + ") đã quá hạn đối soát chuyển khoản VietQR, vui lòng lễ tân kiểm tra và duyệt/hủy thủ công.";
                    log.warn("Payment verification overdue reminder for booking {} (room={}, holdExpiresAt={})",
                            booking.getId(), booking.getRoomId(), booking.getHoldExpiresAt());

                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("id", booking.getId());
                    payload.put("bookingId", booking.getId());
                    payload.put("roomId", booking.getRoomId());
                    payload.put("roomName", booking.getRoomName());
                    payload.put("customerName", booking.getCustomerName());
                    payload.put("phone", booking.getPhone());
                    payload.put("depositAmount", booking.getDepositAmount());
                    payload.put("totalAmount", booking.getTotalAmount());
                    payload.put("status", booking.getStatus());
                    payload.put("holdExpiresAt", booking.getHoldExpiresAt());
                    payload.put("message", message);
                    realtimeNotificationService.broadcast("PAYMENT_VERIFICATION_REMINDER", payload);
                }
            } catch (Exception ex) {
                log.error("Failed to handle overdue pending verification booking {}: {}",
                        booking.getId(), ex.getMessage(), ex);
            }
        }
    }

    private void expireBookingsByStatus(
            List<Booking> bookings,
            String expectedStatus,
            boolean applyTrustPenalty,
            String cancelReason,
            Instant now) {
        for (Booking booking : bookings) {
            try {
                // Atomic claim: chỉ 1 instance được quyền xử lý booking hết hạn với đúng trạng thái kỳ vọng
                Query claimQuery = Query.query(Criteria.where("_id").is(booking.getId())
                        .and("status").is(expectedStatus)
                        .and("holdExpiresAt").lt(now));
                Update claimUpdate = new Update().set("status", "Đang xử lý hết hạn");
                Booking claimed = mongoTemplate.findAndModify(
                        claimQuery,
                        claimUpdate,
                        FindAndModifyOptions.options().returnNew(true),
                        Booking.class);
                if (claimed == null) {
                    continue; // Instance khác đã claim và xử lý
                }

                log.info("Expiring VietQR booking {} from status '{}' (holdExpiresAt={}, applyTrustPenalty={})",
                        booking.getId(), expectedStatus, booking.getHoldExpiresAt(), applyTrustPenalty);
                bookingSagaOrchestrator.cancelBookingWithSaga(
                        booking.getId(),
                        cancelReason,
                        true);
                if (applyTrustPenalty && booking.getUserId() != null && !booking.getUserId().isBlank()) {
                    trustScoreService.recordExpiredHoldPenalty(booking.getUserId());
                }
                waitlistService.notifyNextWaiter(booking.getRoomId(), booking.getCheckIn(), booking.getCheckOut());
            } catch (Exception ex) {
                log.error("Failed to expire booking {} from status '{}': {}",
                        booking.getId(), expectedStatus, ex.getMessage(), ex);
            }
        }
    }
}
