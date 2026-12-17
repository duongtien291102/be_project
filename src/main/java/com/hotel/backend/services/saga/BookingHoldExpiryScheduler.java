package com.hotel.backend.services.saga;

import com.hotel.backend.models.Booking;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.RoomNightLockRepository;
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
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class BookingHoldExpiryScheduler {

    private final BookingRepository bookingRepository;
    private final RoomNightLockRepository roomNightLockRepository;
    private final RoomAvailabilityService roomAvailabilityService;
    private final BookingSagaOrchestrator bookingSagaOrchestrator;
    private final TrustScoreService trustScoreService;
    private final WaitlistService waitlistService;
    private final MongoTemplate mongoTemplate;

    private volatile LocalDate lastSyncedHotelDate = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);

    @Scheduled(fixedDelayString = "${app.booking.expiry-sweep-ms:10000}")
    public void sweepExpiredBookingHolds() {
        Instant now = Instant.now();

        List<Booking> expiredHolds = bookingRepository.findByStatusAndHoldExpiresAtBefore("Đang giữ chỗ", now);
        List<Booking> expiredPendingVerifications = bookingRepository.findByStatusAndHoldExpiresAtBefore("Chờ xác nhận thanh toán", now);
        expireBookingsByStatus(expiredHolds, "Đang giữ chỗ", true, "Hết thời gian giữ chỗ thanh toán VietQR", now);
        expireBookingsByStatus(expiredPendingVerifications, "Chờ xác nhận thanh toán", false, "Hết thời gian chờ xác nhận thanh toán VietQR", now);

        List<RoomNightLock> orphanExpiredLocks = roomNightLockRepository.findByLockTypeAndExpiresAtBefore("HOLD", now);
        if (!orphanExpiredLocks.isEmpty()) {
            Set<String> affectedRoomIds = orphanExpiredLocks.stream()
                    .map(RoomNightLock::getRoomId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            roomNightLockRepository.deleteAll(orphanExpiredLocks);
            log.info("Cleaned {} orphan expired HOLD room-night locks across {} rooms",
                    orphanExpiredLocks.size(), affectedRoomIds.size());

            for (String roomId : affectedRoomIds) {
                try {
                    roomAvailabilityService.recomputeTodayRoomStatus(roomId);
                } catch (Exception ex) {
                    log.warn("Failed to recompute room status for room {} after orphan lock cleanup: {}",
                            roomId, ex.getMessage());
                }
            }
        }

        try {
            waitlistService.expireStaleNotifications();
        } catch (Exception ex) {
            log.warn("Failed to expire stale waitlist notifications: {}", ex.getMessage());
        }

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
