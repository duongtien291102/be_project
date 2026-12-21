package com.hotel.backend.services;

import com.hotel.backend.dto.DateRangeSummary;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class RoomStatusReconciliationService {

    private static final List<String> ACTIVE_ROOM_BOOKING_STATUSES =
            List.of("Đã check-in", "Chờ check-in", "Đang giữ chỗ", "Chờ xác nhận thanh toán");

    private final RoomRepository roomRepository;
    private final BookingRepository bookingRepository;
    private final RealtimeNotificationService realtimeNotificationService;

    public Room recomputeTodayRoomStatus(String roomId) {
        return recomputeTodayRoomStatus(roomId, true);
    }

    public Room recomputeTodayRoomStatus(String roomId, boolean broadcast) {
        if (roomId == null || roomId.isBlank()) {
            return null;
        }
        Room room = roomRepository.findById(roomId).orElse(null);
        if (room == null) {
            return null;
        }

        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
        Instant now = Instant.now();
        List<Booking> activeBookings = bookingRepository.findByRoomIdAndStatusIn(roomId, ACTIVE_ROOM_BOOKING_STATUSES);
        return reconcileRoom(room, activeBookings, today, now, broadcast);
    }

    public List<Room> reconcileRoomStatusesForToday(boolean broadcast) {
        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
        Instant now = Instant.now();

        List<Room> rooms = roomRepository.findAll();
        Map<String, List<Booking>> bookingsByRoom = bookingRepository.findByStatusIn(ACTIVE_ROOM_BOOKING_STATUSES)
                .stream()
                .filter(b -> b.getRoomId() != null)
                .collect(Collectors.groupingBy(Booking::getRoomId));

        List<Room> reconciled = new ArrayList<>(rooms.size());
        for (Room room : rooms) {
            List<Booking> roomBookings = bookingsByRoom.getOrDefault(room.getId(), Collections.emptyList());
            reconciled.add(reconcileRoom(room, roomBookings, today, now, broadcast));
        }
        return reconciled;
    }

    public List<Room> recomputeAllTodayRoomStatuses(boolean broadcast) {
        return reconcileRoomStatusesForToday(broadcast);
    }

    public boolean rangeIncludesToday(LocalDate checkIn, LocalDate checkOut) {
        if (checkIn == null || checkOut == null) {
            return false;
        }
        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
        return !checkIn.isAfter(today) && checkOut.isAfter(today);
    }

    public boolean isPhysicallyBlockedToday(Room room) {
        return room != null && ("Đang thuê".equalsIgnoreCase(room.getStatus())
                || "Đang dọn".equalsIgnoreCase(room.getStatus()));
    }

    public List<RoomNightLock> mergeTodayConfirmedLockIfMissing(
            String roomId,
            List<RoomNightLock> roomLocks,
            String todayStr) {
        boolean alreadyConfirmedToday = roomLocks != null && roomLocks.stream()
                .anyMatch(l -> todayStr.equals(l.getStayDate()) && !"HOLD".equalsIgnoreCase(l.getLockType()));
        if (alreadyConfirmedToday) {
            return roomLocks;
        }
        List<RoomNightLock> merged = roomLocks != null ? new ArrayList<>(roomLocks) : new ArrayList<>();
        merged.add(RoomNightLock.builder()
                .roomId(roomId)
                .stayDate(todayStr)
                .lockType("CONFIRMED")
                .build());
        return merged;
    }

    public List<DateRangeSummary> buildDateRanges(List<RoomNightLock> activeLocks) {
        if (activeLocks == null || activeLocks.isEmpty()) {
            return List.of();
        }
        TreeMap<LocalDate, RoomNightLock> locksByDate = new TreeMap<>();
        for (RoomNightLock lock : activeLocks) {
            LocalDate date = HotelDomainUtils.parseLocalDate(lock.getStayDate());
            if (date == null) {
                continue;
            }
            RoomNightLock existing = locksByDate.get(date);
            if (existing == null || ("HOLD".equalsIgnoreCase(existing.getLockType()) && !"HOLD".equalsIgnoreCase(lock.getLockType()))) {
                locksByDate.put(date, lock);
            }
        }
        if (locksByDate.isEmpty()) {
            return List.of();
        }

        List<DateRangeSummary> ranges = new ArrayList<>();
        LocalDate rangeStart = null;
        LocalDate rangeEnd = null;
        String rangeStatus = null;
        Instant rangeHoldExpiresAt = null;

        for (Map.Entry<LocalDate, RoomNightLock> entry : locksByDate.entrySet()) {
            LocalDate date = entry.getKey();
            RoomNightLock lock = entry.getValue();
            String status = "HOLD".equalsIgnoreCase(lock.getLockType()) ? "HELD" : "BOOKED";
            Instant lockExpiry = "HELD".equals(status) ? lock.getExpiresAt() : null;

            if (rangeStart == null) {
                rangeStart = date;
                rangeEnd = date.plusDays(1);
                rangeStatus = status;
                rangeHoldExpiresAt = lockExpiry;
            } else if (date.equals(rangeEnd) && status.equals(rangeStatus)) {
                rangeEnd = date.plusDays(1);
                if ("HELD".equals(rangeStatus) && lockExpiry != null) {
                    rangeHoldExpiresAt = (rangeHoldExpiresAt == null || lockExpiry.isBefore(rangeHoldExpiresAt))
                            ? lockExpiry
                            : rangeHoldExpiresAt;
                }
            } else {
                ranges.add(toDateRangeSummary(rangeStart, rangeEnd, rangeStatus, rangeHoldExpiresAt));
                rangeStart = date;
                rangeEnd = date.plusDays(1);
                rangeStatus = status;
                rangeHoldExpiresAt = lockExpiry;
            }
        }

        ranges.add(toDateRangeSummary(rangeStart, rangeEnd, rangeStatus, rangeHoldExpiresAt));

        return ranges;
    }

    private DateRangeSummary toDateRangeSummary(
            LocalDate checkIn, LocalDate checkOut, String status, Instant holdExpiresAt) {
        return DateRangeSummary.builder()
                .checkIn(checkIn.toString())
                .checkOut(checkOut.toString())
                .status(status)
                .holdExpiresAt(holdExpiresAt)
                .bookingId(null)
                .build();
    }

    private Room reconcileRoom(
            Room room,
            List<Booking> roomActiveBookings,
            LocalDate today,
            Instant now,
            boolean broadcast) {
        String newStatus;
        String newGuest;

        Booking checkedIn = selectCheckedInBooking(roomActiveBookings, today);
        if (checkedIn != null) {
            newStatus = "Đang thuê";
            newGuest = checkedIn.getCustomerName();
        } else if ("Đang dọn".equals(room.getStatus()) || "Bảo trì".equals(room.getStatus())) {
            newStatus = room.getStatus();
            newGuest = null;
        } else {
            Booking todayBooking = selectTodayReservedBooking(roomActiveBookings, today, now);
            if (todayBooking != null) {
                newStatus = "Đã đặt";
                newGuest = todayBooking.getCustomerName();
            } else {
                newStatus = "Trống";
                newGuest = null;
            }
        }

        if (!Objects.equals(room.getStatus(), newStatus) || !Objects.equals(room.getCurrentGuest(), newGuest)) {
            room.setStatus(newStatus);
            room.setCurrentGuest(newGuest);
            room.setUpdatedAt(Instant.now());
            room = roomRepository.save(room);

            if (broadcast) {
                realtimeNotificationService.broadcastRoomUpdated(room);
            }
        }

        return room;
    }

    private Booking selectCheckedInBooking(List<Booking> activeBookings, LocalDate today) {
        if (activeBookings == null || activeBookings.isEmpty()) {
            return null;
        }
        List<Booking> checkedInList = activeBookings.stream()
                .filter(b -> "Đã check-in".equals(b.getStatus()))
                .toList();
        if (checkedInList.isEmpty()) {
            return null;
        }
        List<Booking> coveringToday = checkedInList.stream()
                .filter(b -> {
                    LocalDate checkIn = HotelDomainUtils.parseLocalDate(b.getCheckIn());
                    LocalDate checkOut = HotelDomainUtils.parseLocalDate(b.getCheckOut());
                    if (checkIn == null || checkOut == null || checkOut.isBefore(checkIn)) {
                        return false;
                    }
                    LocalDate effectiveCheckOut = checkOut.isEqual(checkIn) ? checkIn.plusDays(1) : checkOut;
                    return !today.isBefore(checkIn) && today.isBefore(effectiveCheckOut);
                })
                .toList();

        if (coveringToday.isEmpty()) {
            return null;
        }
        Comparator<Booking> latestFirst = Comparator
                .comparing((Booking b) -> HotelDomainUtils.parseLocalDate(b.getCheckIn()), Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Booking::getCreatedAtInstant, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Booking::getId, Comparator.nullsLast(Comparator.reverseOrder()));
        return coveringToday.stream().min(latestFirst).orElse(null);
    }

    private Booking selectTodayReservedBooking(List<Booking> activeBookings, LocalDate today, Instant now) {
        Booking heldMatch = null;
        for (Booking booking : activeBookings) {
            String status = booking.getStatus();
            boolean isConfirmedPending = "Chờ check-in".equals(status);
            boolean isPendingVerification = "Chờ xác nhận thanh toán".equals(status);
            boolean isActiveHold = "Đang giữ chỗ".equals(status)
                    && (booking.getHoldExpiresAt() == null || !booking.getHoldExpiresAt().isBefore(now));
            if (!isConfirmedPending && !isPendingVerification && !isActiveHold) {
                continue;
            }
            LocalDate checkIn = HotelDomainUtils.parseLocalDate(booking.getCheckIn());
            LocalDate checkOut = HotelDomainUtils.parseLocalDate(booking.getCheckOut());
            if (checkIn == null || checkOut == null || checkOut.isBefore(checkIn)) {
                continue;
            }
            LocalDate effectiveCheckOut = checkOut.isEqual(checkIn) ? checkIn.plusDays(1) : checkOut;
            if (!today.isBefore(checkIn) && today.isBefore(effectiveCheckOut)) {
                if (isConfirmedPending) {
                    return booking;
                }
                if (heldMatch == null) {
                    heldMatch = booking;
                }
            }
        }
        return heldMatch;
    }
}
