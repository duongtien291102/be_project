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

    @Scheduled(fixedDelayString = "${app.booking.expiry-sweep-ms:10000}")
    public void sweepExpiredBookingHolds() {
        Instant now = Instant.now();

        List<Booking> expiredHolds = bookingRepository.findByStatusAndHoldExpiresAtBefore("Đang giữ chỗ", now);
        List<Booking> expiredPendingVerifications = bookingRepository.findByStatusAndHoldExpiresAtBefore("Chờ xác nhận thanh toán", now);
        List<Booking> expiredBookings = new java.util.ArrayList<>(expiredHolds);
        expiredBookings.addAll(expiredPendingVerifications);
        for (Booking booking : expiredBookings) {
            try {
                // Atomic claim: chỉ 1 instance được quyền xử lý & trừ trust penalty cho booking hết hạn này
                Query claimQuery = Query.query(Criteria.where("_id").is(booking.getId())
                        .and("status").in("Đang giữ chỗ", "Chờ xác nhận thanh toán")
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

                log.info("Expiring VietQR hold booking {} (holdExpiresAt={})",
                        booking.getId(), booking.getHoldExpiresAt());
                bookingSagaOrchestrator.cancelBookingWithSaga(
                        booking.getId(),
                        "Hết thời gian giữ chỗ thanh toán VietQR",
                        true);
                if (booking.getUserId() != null && !booking.getUserId().isBlank()) {
                    trustScoreService.recordExpiredHoldPenalty(booking.getUserId());
                }
                waitlistService.notifyNextWaiter(booking.getRoomId(), booking.getCheckIn(), booking.getCheckOut());
            } catch (Exception ex) {
                log.error("Failed to expire hold booking {}: {}", booking.getId(), ex.getMessage(), ex);
            }
        }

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
    }
}
