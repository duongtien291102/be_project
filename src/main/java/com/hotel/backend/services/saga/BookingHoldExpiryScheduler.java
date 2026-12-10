package com.hotel.backend.services.saga;

import com.hotel.backend.models.Booking;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.services.RoomAvailabilityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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

    @Scheduled(fixedDelayString = "${app.booking.expiry-sweep-ms:30000}")
    public void sweepExpiredBookingHolds() {
        Instant now = Instant.now();

        List<Booking> expiredBookings = bookingRepository.findByStatusAndHoldExpiresAtBefore("Đang giữ chỗ", now);
        for (Booking booking : expiredBookings) {
            try {
                log.info("Expiring VietQR hold booking {} (holdExpiresAt={})",
                        booking.getId(), booking.getHoldExpiresAt());
                bookingSagaOrchestrator.cancelBookingWithSaga(
                        booking.getId(),
                        "Hết thời gian giữ chỗ thanh toán VietQR",
                        true);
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
    }
}
