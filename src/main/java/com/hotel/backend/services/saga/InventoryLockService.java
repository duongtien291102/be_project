package com.hotel.backend.services.saga;

import com.hotel.backend.dto.BookingConflictPayload;
import com.hotel.backend.exception.BookingConflictException;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.services.RoomAvailabilityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class InventoryLockService {

    private final RoomNightLockRepository roomNightLockRepository;
    private final RoomAvailabilityService roomAvailabilityService;

    public List<RoomNightLock> acquireRoomNights(
            String sagaId,
            String bookingId,
            String roomId,
            LocalDate checkIn,
            LocalDate checkOut,
            String lockType,
            Instant expiresAt) {
        return acquireRoomNights(sagaId, bookingId, roomId, checkIn, checkOut, lockType, expiresAt, null, null);
    }

    public List<RoomNightLock> acquireRoomNights(
            String sagaId,
            String bookingId,
            String roomId,
            LocalDate checkIn,
            LocalDate checkOut,
            String lockType,
            Instant expiresAt,
            String userId,
            String clientIp) {
        if (checkIn == null || checkOut == null || !checkOut.isAfter(checkIn)) {
            throw new IllegalArgumentException("Ngày trả phòng phải sau ngày nhận phòng ít nhất 1 đêm.");
        }

        Instant now = Instant.now();
        List<RoomNightLock> existingInRange = roomNightLockRepository
                .findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan(
                        roomId, checkIn.toString(), checkOut.toString());

        List<RoomNightLock> expiredHolds = existingInRange.stream()
                .filter(lock -> "HOLD".equalsIgnoreCase(lock.getLockType())
                        && lock.getExpiresAt() != null
                        && lock.getExpiresAt().isBefore(now))
                .toList();
        if (!expiredHolds.isEmpty()) {
            roomNightLockRepository.deleteAll(expiredHolds);
            log.info("Cleaned {} expired HOLD locks for room {} in [{}, {}) before acquiring locks for booking {}",
                    expiredHolds.size(), roomId, checkIn, checkOut, bookingId);
        }

        String normalizedLockType = "HOLD".equalsIgnoreCase(lockType) ? "HOLD" : "CONFIRMED";
        Instant effectiveExpiry = "HOLD".equals(normalizedLockType) ? expiresAt : null;

        List<RoomNightLock> insertedLocks = new ArrayList<>();
        for (LocalDate date = checkIn; date.isBefore(checkOut); date = date.plusDays(1)) {
            String stayDate = date.toString();
            RoomNightLock lock = RoomNightLock.builder()
                    .roomId(roomId)
                    .stayDate(stayDate)
                    .bookingId(bookingId)
                    .sagaId(sagaId)
                    .userId(userId)
                    .clientIp(clientIp)
                    .lockType(normalizedLockType)
                    .expiresAt(effectiveExpiry)
                    .createdAt(now)
                    .build();
            try {
                insertedLocks.add(roomNightLockRepository.insert(lock));
            } catch (DuplicateKeyException ex) {
                if (!insertedLocks.isEmpty()) {
                    roomNightLockRepository.deleteAll(insertedLocks);
                    log.warn("Compensated {} partial room-night locks for booking {} after conflict on {}",
                            insertedLocks.size(), bookingId, stayDate);
                }

                Instant conflictCheckNow = Instant.now();
                List<String> conflictingDates = roomNightLockRepository
                        .findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan(
                                roomId, checkIn.toString(), checkOut.toString())
                        .stream()
                        .filter(l -> roomAvailabilityService.isLockActive(l, conflictCheckNow))
                        .map(RoomNightLock::getStayDate)
                        .distinct()
                        .sorted()
                        .toList();

                if (conflictingDates.isEmpty()) {
                    conflictingDates = List.of(stayDate);
                }

                BookingConflictPayload payload = roomAvailabilityService.buildConflictPayload(
                        roomId, checkIn, checkOut, conflictingDates);
                throw new BookingConflictException(
                        "Phòng " + roomId + " đã có người đặt hoặc đang được giữ chỗ trong khoảng ngày đã chọn.",
                        payload,
                        ex);
            }
        }

        return insertedLocks;
    }

    public void extendHoldExpiry(String bookingId, Instant newExpiry) {
        if (bookingId == null || bookingId.isBlank() || newExpiry == null) {
            return;
        }
        List<RoomNightLock> locks = roomNightLockRepository.findByBookingId(bookingId);
        if (locks.isEmpty()) {
            return;
        }
        for (RoomNightLock lock : locks) {
            if ("HOLD".equals(lock.getLockType())) {
                lock.setExpiresAt(newExpiry);
            }
        }
        roomNightLockRepository.saveAll(locks);
    }

    public void confirmRoomNights(String bookingId) {
        if (bookingId == null || bookingId.isBlank()) {
            return;
        }
        List<RoomNightLock> locks = roomNightLockRepository.findByBookingId(bookingId);
        if (locks.isEmpty()) {
            return;
        }
        for (RoomNightLock lock : locks) {
            lock.setLockType("CONFIRMED");
            lock.setExpiresAt(null);
        }
        roomNightLockRepository.saveAll(locks);
    }

    public void releaseRoomNights(String bookingId) {
        if (bookingId == null || bookingId.isBlank()) {
            return;
        }
        roomNightLockRepository.deleteByBookingId(bookingId);
    }

    public void releaseRoomNightsForRoom(String bookingId, String roomId) {
        if (bookingId == null || bookingId.isBlank() || roomId == null || roomId.isBlank()) {
            return;
        }
        roomNightLockRepository.deleteByBookingIdAndRoomId(bookingId, roomId);
    }

    public void releaseRoomNightsFromDate(String bookingId, LocalDate fromDate) {
        if (bookingId == null || bookingId.isBlank() || fromDate == null) {
            return;
        }
        roomNightLockRepository.deleteByBookingIdAndStayDateGreaterThanEqual(bookingId, fromDate.toString());
    }

    public boolean hasLocksForBooking(String bookingId) {
        return bookingId != null && !bookingId.isBlank() && roomNightLockRepository.existsByBookingId(bookingId);
    }
}
