package com.hotel.backend.services;

import com.hotel.backend.dto.BookingConflictPayload;
import com.hotel.backend.dto.DateRangeSummary;
import com.hotel.backend.dto.RoomAvailabilityDto;
import com.hotel.backend.dto.RoomCalendarDto;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class RoomAvailabilityService {

    public static final ZoneId HOTEL_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final int NEXT_AVAILABLE_SEARCH_DAYS = 90;
    private static final int MAX_ALTERNATIVE_ROOMS = 5;

    private final RoomNightLockRepository roomNightLockRepository;
    private final RoomStatusReconciliationService roomStatusReconciliationService;

    public boolean rangeIncludesToday(LocalDate checkIn, LocalDate checkOut) {
        return roomStatusReconciliationService.rangeIncludesToday(checkIn, checkOut);
    }

    public boolean isLockActive(RoomNightLock lock, Instant now) {
        if (lock == null) {
            return false;
        }
        return !("HOLD".equalsIgnoreCase(lock.getLockType())
                && lock.getExpiresAt() != null
                && lock.getExpiresAt().isBefore(now));
    }

    public LocalDate parseLocalDate(String raw) {
        return HotelDomainUtils.parseLocalDate(raw);
    }

    public List<RoomAvailabilityDto> searchAvailability(
            LocalDate checkIn,
            LocalDate checkOut,
            String roomType,
            Integer guests) {
        if (checkIn == null || checkOut == null || !checkOut.isAfter(checkIn)) {
            throw new IllegalArgumentException("Ngày trả phòng phải sau ngày nhận phòng ít nhất 1 đêm.");
        }
        if (checkIn.isBefore(LocalDate.now(HOTEL_ZONE))) {
            throw new IllegalArgumentException("Ngày nhận phòng không được ở trong quá khứ.");
        }
        HotelDomainUtils.validateBookingHorizon(checkIn);
        if (guests != null && (guests <= 0 || guests > 50)) {
            throw new IllegalArgumentException("Số lượng khách tìm kiếm phải từ 1 đến 50 người.");
        }

        int nights = (int) ChronoUnit.DAYS.between(checkIn, checkOut);
        if (nights > 90) {
            throw new IllegalArgumentException("Thời gian lưu trú tìm kiếm tối đa là 90 đêm.");
        }
        Instant now = Instant.now();
        String normalizedType = (roomType != null && !roomType.isBlank() && !"ALL".equalsIgnoreCase(roomType.trim()))
                ? roomType.trim()
                : null;

        List<Room> rooms = recomputeAllTodayRoomStatuses(false).stream()
                .filter(room -> normalizedType == null || normalizedType.equalsIgnoreCase(room.getType()))
                .filter(room -> guests == null || guests <= 0 || room.getMaxGuests() == null || room.getMaxGuests() >= guests)
                .toList();

        List<RoomNightLock> locksInRange = roomNightLockRepository
                .findByStayDateGreaterThanEqualAndStayDateLessThan(checkIn.toString(), checkOut.toString());

        Map<String, List<RoomNightLock>> activeLocksByRoom = locksInRange.stream()
                .filter(lock -> isLockActive(lock, now))
                .filter(lock -> lock.getRoomId() != null)
                .collect(Collectors.groupingBy(RoomNightLock::getRoomId));

        List<RoomAvailabilityDto> result = new ArrayList<>(rooms.size());
        for (Room room : rooms) {
            List<RoomNightLock> roomLocks = activeLocksByRoom.getOrDefault(room.getId(), Collections.emptyList());
            result.add(toAvailabilityDto(room, roomLocks, checkIn, nights, now, true));
        }
        return result;
    }

    public RoomCalendarDto getRoomCalendar(String roomId, LocalDate from, LocalDate to) {
        Room room = recomputeTodayRoomStatus(roomId, false);
        if (room == null) {
            throw new IllegalArgumentException("Không tìm thấy phòng với mã: " + roomId);
        }

        LocalDate effectiveFrom = from != null ? from : LocalDate.now(HOTEL_ZONE).withDayOfMonth(1);
        LocalDate effectiveTo = to != null ? to : effectiveFrom.plusDays(60);
        if (!effectiveTo.isAfter(effectiveFrom)) {
            throw new IllegalArgumentException("Ngày kết thúc lịch phòng phải sau ngày bắt đầu.");
        }
        if (ChronoUnit.DAYS.between(effectiveFrom, effectiveTo) > 366) {
            throw new IllegalArgumentException("Khoảng thời gian xem lịch phòng tối đa là 366 ngày.");
        }

        Instant now = Instant.now();
        List<RoomNightLock> activeLocks = roomNightLockRepository
                .findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan(
                        roomId, effectiveFrom.toString(), effectiveTo.toString())
                .stream()
                .filter(lock -> isLockActive(lock, now))
                .toList();

        Set<String> bookedDateSet = new TreeSet<>();
        Set<String> heldDateSet = new TreeSet<>();
        for (RoomNightLock lock : activeLocks) {
            if (lock.getStayDate() == null || lock.getStayDate().isBlank()) {
                continue;
            }
            if ("HOLD".equalsIgnoreCase(lock.getLockType())) {
                heldDateSet.add(lock.getStayDate());
            } else {
                bookedDateSet.add(lock.getStayDate());
            }
        }

        List<RoomNightLock> locksForRanges = activeLocks;
        LocalDate today = LocalDate.now(HOTEL_ZONE);
        boolean blockTodayPhysically = roomStatusReconciliationService.isPhysicallyBlockedToday(room);
        if (blockTodayPhysically && !today.isBefore(effectiveFrom) && today.isBefore(effectiveTo)) {
            String todayStr = today.toString();
            bookedDateSet.add(todayStr);
            locksForRanges = roomStatusReconciliationService.mergeTodayConfirmedLockIfMissing(
                    room.getId(), activeLocks, todayStr);
        }
        heldDateSet.removeAll(bookedDateSet);

        return RoomCalendarDto.builder()
                .roomId(room.getId())
                .roomName(room.getName())
                .from(effectiveFrom.toString())
                .to(effectiveTo.toString())
                .bookedDates(new ArrayList<>(bookedDateSet))
                .heldDates(new ArrayList<>(heldDateSet))
                .ranges(roomStatusReconciliationService.buildDateRanges(locksForRanges))
                .build();
    }

    public BookingConflictPayload buildConflictPayload(
            String roomId,
            LocalDate checkIn,
            LocalDate checkOut,
            List<String> conflictingDates) {
        int nights = (int) Math.max(1L, ChronoUnit.DAYS.between(checkIn, checkOut));
        Instant now = Instant.now();
        boolean includesToday = rangeIncludesToday(checkIn, checkOut);

        List<Room> allRooms = recomputeAllTodayRoomStatuses(false);
        Room targetRoom = allRooms.stream()
                .filter(r -> Objects.equals(r.getId(), roomId))
                .findFirst()
                .orElse(null);
        String targetType = targetRoom != null ? targetRoom.getType() : null;
        boolean targetBlockToday = roomStatusReconciliationService.isPhysicallyBlockedToday(targetRoom);
        String nextAvailableDate = (targetRoom != null && "Bảo trì".equalsIgnoreCase(targetRoom.getStatus()))
                ? null
                : findNextAvailableDate(roomId, checkIn, nights, now, targetBlockToday);

        List<RoomNightLock> locksInRange = roomNightLockRepository
                .findByStayDateGreaterThanEqualAndStayDateLessThan(checkIn.toString(), checkOut.toString());
        Set<String> occupiedRoomIds = locksInRange.stream()
                .filter(lock -> isLockActive(lock, now))
                .map(RoomNightLock::getRoomId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        Comparator<Room> altComparator = Comparator
                .comparing((Room r) -> targetType != null && targetType.equalsIgnoreCase(r.getType()) ? 0 : 1)
                .thenComparing(r -> r.getPrice() != null ? r.getPrice() : Double.MAX_VALUE)
                .thenComparing(Room::getId, Comparator.nullsLast(Comparator.naturalOrder()));

        List<RoomAvailabilityDto> alternativeRooms = allRooms.stream()
                .filter(room -> !Objects.equals(room.getId(), roomId))
                .filter(room -> !"Bảo trì".equalsIgnoreCase(room.getStatus()))
                .filter(room -> !includesToday || !roomStatusReconciliationService.isPhysicallyBlockedToday(room))
                .filter(room -> !occupiedRoomIds.contains(room.getId()))
                .sorted(altComparator)
                .limit(MAX_ALTERNATIVE_ROOMS)
                .map(room -> {
                    RoomAvailabilityDto dto = toAvailabilityDto(room, Collections.emptyList(), checkIn, nights, now, false);
                    dto.setCurrentGuest(null);
                    return dto;
                })
                .toList();

        List<String> normalizedConflicts = conflictingDates == null
                ? List.of()
                : conflictingDates.stream().filter(Objects::nonNull).distinct().sorted().toList();

        return BookingConflictPayload.builder()
                .roomId(roomId)
                .requestedCheckIn(checkIn.toString())
                .requestedCheckOut(checkOut.toString())
                .conflictingDates(normalizedConflicts)
                .nextAvailableDate(nextAvailableDate)
                .alternativeRooms(alternativeRooms)
                .waitlistEligible(true)
                .build();
    }

    public Room recomputeTodayRoomStatus(String roomId) {
        return roomStatusReconciliationService.recomputeTodayRoomStatus(roomId);
    }

    public Room recomputeTodayRoomStatus(String roomId, boolean broadcast) {
        return roomStatusReconciliationService.recomputeTodayRoomStatus(roomId, broadcast);
    }

    public List<Room> recomputeAllTodayRoomStatuses(boolean broadcast) {
        return roomStatusReconciliationService.reconcileRoomStatusesForToday(broadcast);
    }

    private RoomAvailabilityDto toAvailabilityDto(
            Room room,
            List<RoomNightLock> roomLocks,
            LocalDate checkIn,
            int nights,
            Instant now,
            boolean computeNextAvailable) {
        double price = room.getPrice() != null ? room.getPrice() : 0.0;
        double estimatedTotal = price * nights;

        boolean availableForRange;
        String availabilityState;
        Instant holdExpiresAt = null;
        List<DateRangeSummary> conflictRanges = List.of();
        String nextAvailableDate = null;

        LocalDate today = LocalDate.now(HOTEL_ZONE);
        boolean includesToday = rangeIncludesToday(checkIn, checkIn.plusDays(nights));
        boolean isMaintenance = "Bảo trì".equalsIgnoreCase(room.getStatus());
        boolean isOccupiedPhysical = "Đang thuê".equalsIgnoreCase(room.getStatus());
        boolean isCleaningPhysical = "Đang dọn".equalsIgnoreCase(room.getStatus());
        boolean isOccupiedToday = includesToday && isOccupiedPhysical;
        boolean isCleaningToday = includesToday && isCleaningPhysical;
        boolean blockToday = isOccupiedPhysical || isCleaningPhysical;

        if (isMaintenance) {
            availableForRange = false;
            availabilityState = "MAINTENANCE";
        } else if (isOccupiedToday) {
            availableForRange = false;
            availabilityState = "OCCUPIED";
            List<RoomNightLock> mergedLocks = roomStatusReconciliationService.mergeTodayConfirmedLockIfMissing(
                    room.getId(), roomLocks, today.toString());
            conflictRanges = roomStatusReconciliationService.buildDateRanges(mergedLocks);
            if (computeNextAvailable) {
                nextAvailableDate = findNextAvailableDate(room.getId(), checkIn, nights, now, true);
            }
        } else if (roomLocks != null && !roomLocks.isEmpty()) {
            availableForRange = false;
            boolean allHold = roomLocks.stream().allMatch(l -> "HOLD".equalsIgnoreCase(l.getLockType()));
            availabilityState = allHold ? "HELD" : "BOOKED";
            if (allHold) {
                holdExpiresAt = roomLocks.stream()
                        .map(RoomNightLock::getExpiresAt)
                        .filter(Objects::nonNull)
                        .min(Instant::compareTo)
                        .orElse(null);
            }
            conflictRanges = roomStatusReconciliationService.buildDateRanges(roomLocks);
            if (computeNextAvailable) {
                nextAvailableDate = findNextAvailableDate(room.getId(), checkIn, nights, now, blockToday);
            }
        } else if (isCleaningToday) {
            availableForRange = false;
            availabilityState = "CLEANING";
            conflictRanges = List.of(DateRangeSummary.builder()
                    .checkIn(today.toString())
                    .checkOut(today.plusDays(1).toString())
                    .status("CLEANING")
                    .bookingId(null)
                    .build());
            if (computeNextAvailable) {
                nextAvailableDate = findNextAvailableDate(room.getId(), checkIn, nights, now, true);
            }
        } else {
            availableForRange = true;
            availabilityState = "AVAILABLE";
        }

        return RoomAvailabilityDto.builder()
                .id(room.getId())
                .name(room.getName())
                .type(room.getType())
                .price(room.getPrice())
                .status(room.getStatus())
                .image(room.getImage())
                .beds(room.getBeds())
                .view(room.getView())
                .size(room.getSize())
                .maxGuests(room.getMaxGuests())
                .currentGuest(room.getCurrentGuest())
                .availableForRange(availableForRange)
                .availabilityState(availabilityState)
                .nights(nights)
                .estimatedTotal(estimatedTotal)
                .conflictRanges(conflictRanges)
                .nextAvailableDate(nextAvailableDate)
                .holdExpiresAt(holdExpiresAt)
                .build();
    }

    private String findNextAvailableDate(String roomId, LocalDate checkIn, int nights, Instant now, boolean blockToday) {
        if (roomId == null || checkIn == null || nights <= 0) {
            return null;
        }
        LocalDate windowStart = checkIn.plusDays(1);
        LocalDate windowEnd = checkIn.plusDays(NEXT_AVAILABLE_SEARCH_DAYS + (long) nights + 1L);

        List<RoomNightLock> futureLocks = roomNightLockRepository
                .findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan(
                        roomId, windowStart.toString(), windowEnd.toString());

        Set<String> occupiedDates = new HashSet<>();
        for (RoomNightLock lock : futureLocks) {
            if (isLockActive(lock, now) && lock.getStayDate() != null) {
                occupiedDates.add(lock.getStayDate());
            }
        }
        if (blockToday) {
            occupiedDates.add(LocalDate.now(HOTEL_ZONE).toString());
        }

        for (int offset = 1; offset <= NEXT_AVAILABLE_SEARCH_DAYS; offset++) {
            LocalDate candidate = checkIn.plusDays(offset);
            boolean allNightsFree = true;
            for (int i = 0; i < nights; i++) {
                if (occupiedDates.contains(candidate.plusDays(i).toString())) {
                    allNightsFree = false;
                    break;
                }
            }
            if (allNightsFree) {
                return candidate.toString();
            }
        }
        return null;
    }
}
