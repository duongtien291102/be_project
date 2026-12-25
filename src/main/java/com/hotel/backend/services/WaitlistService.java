package com.hotel.backend.services;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.models.User;
import com.hotel.backend.models.WaitlistEntry;
import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.repositories.WaitlistRepository;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class WaitlistService {

    private static final long PRIORITY_WINDOW_MINUTES = 10L;
    private static final long MAX_WAITLIST_NIGHTS = 90L;

    private final WaitlistRepository waitlistRepository;
    private final RoomRepository roomRepository;
    private final RoomNightLockRepository roomNightLockRepository;
    private final UserRepository userRepository;
    private final RealtimeNotificationService realtimeNotificationService;

    public WaitlistEntry registerWaitlist(UserPrincipal principal, String roomId, String checkIn, String checkOut) {
        if (principal == null || principal.getId() == null) {
            throw new AccessDeniedException("Vui lòng đăng nhập để đăng ký danh sách chờ.");
        }
        if (roomId == null || roomId.isBlank() || !roomRepository.existsById(roomId.trim())) {
            throw new IllegalArgumentException("Không tìm thấy phòng với mã: " + roomId);
        }

        LocalDate checkInDate;
        LocalDate checkOutDate;
        try {
            checkInDate = LocalDate.parse(checkIn.trim());
            checkOutDate = LocalDate.parse(checkOut.trim());
        } catch (DateTimeParseException | NullPointerException ex) {
            throw new IllegalArgumentException("Định dạng ngày nhận/trả phòng không hợp lệ (YYYY-MM-DD).");
        }
        if (checkInDate.isBefore(LocalDate.now(RoomAvailabilityService.HOTEL_ZONE))) {
            throw new IllegalArgumentException("Ngày nhận phòng trong danh sách chờ không được ở trong quá khứ.");
        }
        HotelDomainUtils.validateBookingHorizon(checkInDate);
        if (!checkOutDate.isAfter(checkInDate)) {
            throw new IllegalArgumentException("Ngày trả phòng phải sau ngày nhận phòng ít nhất 1 đêm.");
        }
        if (ChronoUnit.DAYS.between(checkInDate, checkOutDate) > MAX_WAITLIST_NIGHTS) {
            throw new IllegalArgumentException("Thời gian đăng ký danh sách chờ tối đa là " + MAX_WAITLIST_NIGHTS + " đêm.");
        }

        String normalizedRoomId = roomId.trim();
        String ci = checkInDate.toString();
        String co = checkOutDate.toString();

        List<WaitlistEntry> existing = waitlistRepository.findByRoomIdAndStatusIn(
                normalizedRoomId, List.of("WAITING", "NOTIFIED"));
        for (WaitlistEntry item : existing) {
            if (principal.getId().equals(item.getUserId())
                    && ci.equals(item.getCheckIn())
                    && co.equals(item.getCheckOut())) {
                return item;
            }
        }

        User user = userRepository.findById(principal.getId()).orElse(null);
        Instant now = Instant.now();
        WaitlistEntry entry = WaitlistEntry.builder()
                .id("WL-" + UUID.randomUUID().toString().substring(0, 10).toUpperCase())
                .userId(principal.getId())
                .username(principal.getUsername())
                .customerName(user != null && user.getFullName() != null ? user.getFullName() : principal.getFullName())
                .phone(user != null ? user.getPhone() : null)
                .email(user != null ? user.getEmail() : principal.getEmail())
                .roomId(normalizedRoomId)
                .checkIn(ci)
                .checkOut(co)
                .status("WAITING")
                .priorityExpiresAt(null)
                .createdAt(now)
                .updatedAt(now)
                .build();

        return waitlistRepository.save(entry);
    }

    public List<WaitlistEntry> getMyWaitlist(String userId) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        return waitlistRepository.findByUserIdOrderByCreatedAtDesc(userId);
    }

    public void cancelWaitlist(String waitlistId, UserPrincipal principal) {
        WaitlistEntry entry = waitlistRepository.findById(waitlistId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đăng ký danh sách chờ."));
        if (principal == null || !principal.getId().equals(entry.getUserId())) {
            throw new AccessDeniedException("Bạn không có quyền hủy đăng ký danh sách chờ của người khác.");
        }
        if ("CANCELLED".equals(entry.getStatus())
                || "CONVERTED".equals(entry.getStatus())
                || "EXPIRED".equals(entry.getStatus())) {
            throw new IllegalStateException("Đăng ký danh sách chờ đang ở trạng thái kết thúc, không thể hủy lại.");
        }
        entry.setStatus("CANCELLED");
        entry.setPriorityExpiresAt(null);
        entry.setUpdatedAt(Instant.now());
        waitlistRepository.save(entry);
    }

    public Optional<WaitlistEntry> notifyNextWaiter(String roomId, String checkIn, String checkOut) {
        if (roomId == null || roomId.isBlank()) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        List<WaitlistEntry> waiters = waitlistRepository.findByRoomIdAndStatusOrderByCreatedAtAsc(roomId, "WAITING");
        for (WaitlistEntry entry : waiters) {
            if (rangesOverlap(entry.getCheckIn(), entry.getCheckOut(), checkIn, checkOut)
                    && isFullRangeAvailableForWaiter(entry, now)) {
                entry.setStatus("NOTIFIED");
                entry.setPriorityExpiresAt(now.plus(PRIORITY_WINDOW_MINUTES, ChronoUnit.MINUTES));
                entry.setUpdatedAt(now);
                WaitlistEntry saved = waitlistRepository.save(entry);

                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("waitlistId", saved.getId());
                payload.put("userId", saved.getUserId());
                payload.put("roomId", saved.getRoomId());
                payload.put("checkIn", saved.getCheckIn());
                payload.put("checkOut", saved.getCheckOut());
                payload.put("priorityExpiresAt", saved.getPriorityExpiresAt().toString());
                realtimeNotificationService.broadcast("WAITLIST_SLOT_AVAILABLE", payload);

                log.info("Notified waitlist entry {} (user {}) for room {} [{}, {}) until {}",
                        saved.getId(), saved.getUserId(), saved.getRoomId(),
                        saved.getCheckIn(), saved.getCheckOut(), saved.getPriorityExpiresAt());
                return Optional.of(saved);
            }
        }
        return Optional.empty();
    }

    public int expireStaleNotifications() {
        Instant now = Instant.now();
        List<WaitlistEntry> expired = waitlistRepository.findByStatusAndPriorityExpiresAtBefore("NOTIFIED", now);
        int count = 0;
        for (WaitlistEntry entry : expired) {
            entry.setStatus("EXPIRED");
            entry.setUpdatedAt(now);
            waitlistRepository.save(entry);
            count++;
            notifyNextWaiter(entry.getRoomId(), entry.getCheckIn(), entry.getCheckOut());
        }
        return count;
    }

    public Optional<WaitlistEntry> findBlockingPriorityWaiter(
            String roomId, String checkIn, String checkOut, String currentUserId) {
        if (roomId == null || roomId.isBlank()) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        List<WaitlistEntry> notified = waitlistRepository.findByRoomIdAndStatusOrderByCreatedAtAsc(roomId, "NOTIFIED");
        for (WaitlistEntry entry : notified) {
            if (entry.getPriorityExpiresAt() != null
                    && entry.getPriorityExpiresAt().isAfter(now)
                    && rangesOverlap(entry.getCheckIn(), entry.getCheckOut(), checkIn, checkOut)
                    && (currentUserId == null || !currentUserId.equals(entry.getUserId()))) {
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    public void markConvertedIfPresent(String roomId, String checkIn, String checkOut, String userId) {
        if (roomId == null || userId == null || userId.isBlank()) {
            return;
        }
        List<WaitlistEntry> candidates = waitlistRepository.findByRoomIdAndStatusIn(
                roomId, List.of("NOTIFIED", "WAITING"));
        Instant now = Instant.now();
        for (WaitlistEntry entry : candidates) {
            if (userId.equals(entry.getUserId())
                    && rangesOverlap(entry.getCheckIn(), entry.getCheckOut(), checkIn, checkOut)) {
                entry.setStatus("CONVERTED");
                entry.setPriorityExpiresAt(null);
                entry.setUpdatedAt(now);
                waitlistRepository.save(entry);
            }
        }
    }

    private boolean isFullRangeAvailableForWaiter(WaitlistEntry entry, Instant now) {
        LocalDate entryCheckIn = HotelDomainUtils.parseLocalDate(entry.getCheckIn());
        LocalDate entryCheckOut = HotelDomainUtils.parseLocalDate(entry.getCheckOut());
        if (entryCheckIn == null || entryCheckOut == null || !entryCheckOut.isAfter(entryCheckIn)) {
            return false;
        }
        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
        if (entryCheckIn.isBefore(today)) {
            return false;
        }
        Room room = roomRepository.findById(entry.getRoomId()).orElse(null);
        if (room == null || "Bảo trì".equalsIgnoreCase(room.getStatus())) {
            return false;
        }
        boolean includesToday = !entryCheckIn.isAfter(today) && entryCheckOut.isAfter(today);
        if (includesToday && ("Đang thuê".equalsIgnoreCase(room.getStatus())
                || "Đang dọn".equalsIgnoreCase(room.getStatus()))) {
            return false;
        }
        List<RoomNightLock> locks = roomNightLockRepository
                .findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan(
                        entry.getRoomId(), entry.getCheckIn(), entry.getCheckOut());
        boolean hasActiveLock = locks.stream().anyMatch(lock ->
                !("HOLD".equalsIgnoreCase(lock.getLockType())
                        && lock.getExpiresAt() != null
                        && lock.getExpiresAt().isBefore(now)));
        if (hasActiveLock) {
            return false;
        }
        return findBlockingPriorityWaiter(
                entry.getRoomId(), entry.getCheckIn(), entry.getCheckOut(), entry.getUserId()).isEmpty();
    }

    private boolean rangesOverlap(String startA, String endA, String startB, String endB) {
        if (startA == null || endA == null || startB == null || endB == null) {
            return true;
        }
        return startA.compareTo(endB) < 0 && startB.compareTo(endA) < 0;
    }
}
