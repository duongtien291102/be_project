package com.hotel.backend.controllers;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.dto.BookingStatusUpdateRequest;
import com.hotel.backend.dto.FinancialSummaryDto;
import com.hotel.backend.dto.PagedResponseDto;
import com.hotel.backend.dto.RoomAvailabilityDto;
import com.hotel.backend.dto.RoomCalendarDto;
import com.hotel.backend.dto.StaffRequest;
import com.hotel.backend.models.AuditLog;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.Role;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.models.User;
import com.hotel.backend.models.WaitlistEntry;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.repositories.RoleRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.TransactionRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.AuditLogService;
import com.hotel.backend.services.FinancialSummaryService;
import com.hotel.backend.services.HoldCircuitBreakerService;
import com.hotel.backend.services.RealtimeNotificationService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.services.WaitlistService;
import com.hotel.backend.services.saga.BookingSagaOrchestrator;
import com.hotel.backend.services.saga.InventoryLockService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/public")
@RequiredArgsConstructor
public class PublicApiController {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Set<String> PROTECTED_SYSTEM_ROLES = Set.of(
            "ROLE_SYSADMIN",
            "ROLE_ADMIN",
            "ROLE_MANAGER",
            "ROLE_RECEPTIONIST",
            "ROLE_CASHIER",
            "ROLE_HOUSEKEEPING",
            "ROLE_USER"
    );

    private final RoomRepository roomRepository;
    private final BookingRepository bookingRepository;
    private final BookingSagaRepository bookingSagaRepository;
    private final TransactionRepository transactionRepository;
    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final PasswordEncoder passwordEncoder;
    private final RealtimeNotificationService realtimeNotificationService;
    private final RoomAvailabilityService roomAvailabilityService;
    private final BookingSagaOrchestrator bookingSagaOrchestrator;
    private final InventoryLockService inventoryLockService;
    private final AuditLogService auditLogService;
    private final FinancialSummaryService financialSummaryService;
    private final WaitlistService waitlistService;
    private final HoldCircuitBreakerService holdCircuitBreakerService;

    private LocalDate parseRequiredLocalDate(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Tham số ngày " + fieldName + " không được để trống (YYYY-MM-DD).");
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Định dạng ngày " + fieldName + " không hợp lệ (YYYY-MM-DD).");
        }
    }

    private LocalDate parseOptionalLocalDate(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Định dạng ngày " + fieldName + " không hợp lệ (YYYY-MM-DD).");
        }
    }

    private void broadcastRoomUpdated(Room room) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", room.getId());
        payload.put("name", room.getName());
        payload.put("status", room.getStatus());
        payload.put("currentGuest", room.getCurrentGuest());
        realtimeNotificationService.broadcast("ROOM_UPDATED", payload);
    }

    private void broadcastStaffUpdated(User user) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", user.getId());
        payload.put("name", user.getName() != null ? user.getName() : user.getUsername());
        payload.put("roleId", user.getRoleId());
        payload.put("status", user.getStatus());
        realtimeNotificationService.broadcast("STAFF_UPDATED", payload);
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_RECEPTIONIST', 'ROLE_CASHIER', 'manage_bookings', 'manage_finances', 'room_checkin_checkout')")
    @GetMapping(value = "/notifications/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamNotifications() {
        return realtimeNotificationService.subscribe();
    }

    private String generateUniqueId(String prefix, Predicate<String> existsChecker) {
        for (int attempt = 0; attempt < 10; attempt++) {
            byte[] bytes = new byte[4];
            SECURE_RANDOM.nextBytes(bytes);
            StringBuilder sb = new StringBuilder(prefix);
            for (byte b : bytes) {
                sb.append(String.format("%02X", b));
            }
            String candidate = sb.toString();
            if (!existsChecker.test(candidate)) {
                return candidate;
            }
        }
        return prefix + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    private boolean hasAnyAuthority(UserPrincipal user, String... authorities) {
        if (user == null || user.getAuthorities() == null) {
            return false;
        }
        Set<String> granted = user.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toSet());
        for (String auth : authorities) {
            if (granted.contains(auth)) {
                return true;
            }
        }
        return false;
    }

    private boolean isStaffBookingHandler(UserPrincipal user) {
        return hasAnyAuthority(user,
                "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "ROLE_RECEPTIONIST", "ROLE_CASHIER",
                "manage_bookings", "room_checkin_checkout", "view_revenue", "manage_finances");
    }

    private boolean isSysAdminAccount(User user) {
        return "sysadmin".equalsIgnoreCase(user.getUsername())
                || "ROLE_SYSADMIN".equalsIgnoreCase(user.getRoleId())
                || (user.getRoles() != null && user.getRoles().contains("ROLE_SYSADMIN"));
    }

    private boolean isAdminOrSysAdminAccount(User user) {
        return isSysAdminAccount(user)
                || "ROLE_ADMIN".equalsIgnoreCase(user.getRoleId())
                || (user.getRoles() != null && user.getRoles().contains("ROLE_ADMIN"));
    }

    private boolean isBookingOwnedBy(Booking booking, UserPrincipal principal) {
        if (booking == null || principal == null) {
            return false;
        }
        if (principal.getId() != null && booking.getUserId() != null) {
            return principal.getId().equals(booking.getUserId());
        }
        return booking.getUserId() == null
                && principal.getUsername() != null
                && principal.getUsername().equalsIgnoreCase(booking.getUsername());
    }

    private User sanitizeStaffForResponse(User user) {
        if (user == null) {
            return null;
        }
        return User.builder()
                .id(user.getId())
                .username(user.getUsername())
                .fullName(user.getFullName())
                .name(user.getName())
                .roleId(user.getRoleId())
                .roleName(user.getRoleName())
                .department(user.getDepartment())
                .avatar(user.getAvatar())
                .shift(user.getShift())
                .joinDate(user.getJoinDate())
                .notes(user.getNotes())
                .status(user.getStatus())
                .email(user.getEmail())
                .phone(user.getPhone())
                .lastLogin(user.getLastLogin())
                .roles(user.getRoles())
                .customPermissions(user.getCustomPermissions())
                .active(user.isActive())
                .createdAt(user.getCreatedAt())
                .updatedAt(user.getUpdatedAt())
                .build();
    }

    private String formatVnd(Double amount) {
        return AuditLogService.formatVnd(amount);
    }

    private boolean isConfirmedTransaction(Transaction tx) {
        return tx != null
                && !"Chờ xác nhận".equals(tx.getStatus())
                && !"Chờ thanh toán".equals(tx.getStatus())
                && !"Đã hủy".equals(tx.getStatus());
    }

    private double calculateConfirmedTransactionsPaid(String bookingId) {
        if (bookingId == null || bookingId.isBlank()) {
            return 0.0;
        }
        return transactionRepository.findByBookingId(bookingId).stream()
                .filter(this::isConfirmedTransaction)
                .filter(tx -> !FinancialSummaryService.isServiceTransaction(tx))
                .mapToDouble(tx -> tx.getAmount() != null ? Math.max(0.0, tx.getAmount()) : 0.0)
                .sum();
    }

    private List<Booking> sortBookingsNewestFirst(List<Booking> list) {
        Comparator<Booking> cmp = Comparator
                .comparing(Booking::getCreatedAtInstant, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Booking::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Booking::getId, Comparator.nullsLast(Comparator.reverseOrder()));
        return list.stream().sorted(cmp).toList();
    }

    @GetMapping("/rooms")
    public ResponseEntity<ApiResponse<List<Room>>> getRooms(@AuthenticationPrincipal UserPrincipal currentUser) {
        List<Room> rooms = roomAvailabilityService.recomputeAllTodayRoomStatuses(false);
        if (currentUser == null || !isStaffBookingHandler(currentUser)) {
            rooms = rooms.stream().map(r -> Room.builder()
                    .id(r.getId())
                    .name(r.getName())
                    .type(r.getType())
                    .price(r.getPrice())
                    .status(r.getStatus())
                    .image(r.getImage())
                    .beds(r.getBeds())
                    .view(r.getView())
                    .size(r.getSize())
                    .maxGuests(r.getMaxGuests())
                    .createdAt(r.getCreatedAt())
                    .updatedAt(r.getUpdatedAt())
                    .build()).toList();
        }
        return ResponseEntity.ok(ApiResponse.ok(rooms));
    }

    @GetMapping("/rooms/availability")
    public ResponseEntity<ApiResponse<List<RoomAvailabilityDto>>> searchRoomAvailability(
            @RequestParam String checkIn,
            @RequestParam String checkOut,
            @RequestParam(defaultValue = "ALL") String type,
            @RequestParam(required = false) Integer guests,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        LocalDate checkInDate = parseRequiredLocalDate(checkIn, "checkIn");
        LocalDate checkOutDate = parseRequiredLocalDate(checkOut, "checkOut");
        List<RoomAvailabilityDto> list = roomAvailabilityService.searchAvailability(checkInDate, checkOutDate, type, guests);
        if (currentUser == null || !isStaffBookingHandler(currentUser)) {
            list.forEach(dto -> dto.setCurrentGuest(null));
        }
        return ResponseEntity.ok(ApiResponse.ok(list));
    }

    @GetMapping("/rooms/{id}/calendar")
    public ResponseEntity<ApiResponse<RoomCalendarDto>> getRoomCalendar(
            @PathVariable String id,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        LocalDate fromDate = parseOptionalLocalDate(from, "from");
        LocalDate toDate = parseOptionalLocalDate(to, "to");
        return ResponseEntity.ok(ApiResponse.ok(
                roomAvailabilityService.getRoomCalendar(id, fromDate, toDate)));
    }

    private boolean isCatalogFieldModified(Room existing, Room incoming) {
        if (!Objects.equals(existing.getName(), incoming.getName())
                || !Objects.equals(existing.getType(), incoming.getType())) {
            return true;
        }
        boolean priceChanged = existing.getPrice() == null
                ? incoming.getPrice() != null
                : (incoming.getPrice() == null || Double.compare(existing.getPrice(), incoming.getPrice()) != 0);
        if (priceChanged) {
            return true;
        }
        if (incoming.getImage() != null && !Objects.equals(existing.getImage(), incoming.getImage())) {
            return true;
        }
        if (incoming.getBeds() != null && !Objects.equals(existing.getBeds(), incoming.getBeds())) {
            return true;
        }
        if (incoming.getView() != null && !Objects.equals(existing.getView(), incoming.getView())) {
            return true;
        }
        if (incoming.getSize() != null && !Objects.equals(existing.getSize(), incoming.getSize())) {
            return true;
        }
        return incoming.getMaxGuests() != null && !Objects.equals(existing.getMaxGuests(), incoming.getMaxGuests());
    }

    private boolean isAllowedCleaningStatus(String status) {
        if (status == null || status.isBlank()) {
            return false;
        }
        String trimmed = status.trim();
        return "Trống".equalsIgnoreCase(trimmed)
                || "Đang dọn".equalsIgnoreCase(trimmed)
                || "Bảo trì".equalsIgnoreCase(trimmed);
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_rooms', 'room_cleaning', 'room_checkin_checkout')")
    @PostMapping("/rooms")
    public ResponseEntity<ApiResponse<Room>> createOrUpdateRoom(
            @Valid @RequestBody Room room,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        boolean canManageCatalog = hasAnyAuthority(currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "manage_rooms");
        var existingOpt = roomRepository.findById(room.getId());

        if (existingOpt.isEmpty() && !canManageCatalog) {
            throw new AccessDeniedException("Bạn không có quyền thêm phòng mới.");
        }

        if (existingOpt.isPresent() && !canManageCatalog) {
            Room existing = existingOpt.get();
            if (isCatalogFieldModified(existing, room)) {
                throw new AccessDeniedException("Bạn không có quyền chỉnh sửa thông tin danh mục phòng (tên, hạng phòng, giá phòng).");
            }
            boolean canCheckInOut = hasAnyAuthority(currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "room_checkin_checkout");
            if (!canCheckInOut) {
                if (!isAllowedCleaningStatus(room.getStatus())) {
                    throw new AccessDeniedException("Quyền dọn phòng chỉ cho phép cập nhật trạng thái dọn phòng (Trống / Đang dọn / Bảo trì).");
                }
                if ("Đang thuê".equalsIgnoreCase(existing.getStatus()) || "Đã đặt".equalsIgnoreCase(existing.getStatus())) {
                    throw new AccessDeniedException("Không thể đổi trạng thái dọn phòng khi phòng đang có khách thuê hoặc đã được đặt.");
                }
                existing.setStatus(room.getStatus().trim());
                existing.setCurrentGuest(null);
            } else {
                existing.setStatus(room.getStatus());
                boolean clearGuest = "Đang dọn".equalsIgnoreCase(room.getStatus())
                        || "Bảo trì".equalsIgnoreCase(room.getStatus())
                        || "Trống".equalsIgnoreCase(room.getStatus());
                existing.setCurrentGuest(clearGuest ? null : room.getCurrentGuest());
            }
            existing.setUpdatedAt(Instant.now());
            Room saved = roomRepository.save(existing);
            if ("Trống".equalsIgnoreCase(saved.getStatus())) {
                Room reconciled = roomAvailabilityService.recomputeTodayRoomStatus(saved.getId(), false);
                if (reconciled != null) {
                    saved = reconciled;
                }
            }
            broadcastRoomUpdated(saved);
            auditLogService.log(
                    "UPDATE_ROOM_STATUS",
                    "ROOM",
                    saved.getId(),
                    "Cập nhật trạng thái phòng " + saved.getId() + " → " + saved.getStatus()
            );
            return ResponseEntity.ok(ApiResponse.ok("Cập nhật trạng thái phòng thành công", saved));
        }

        if (room.getCreatedAt() == null) {
            room.setCreatedAt(existingOpt.map(Room::getCreatedAt).orElseGet(Instant::now));
        }
        if ("Đang dọn".equalsIgnoreCase(room.getStatus()) || "Bảo trì".equalsIgnoreCase(room.getStatus())) {
            room.setCurrentGuest(null);
        }
        room.setUpdatedAt(Instant.now());
        Room saved = roomRepository.save(room);
        if ("Trống".equalsIgnoreCase(saved.getStatus())) {
            Room reconciled = roomAvailabilityService.recomputeTodayRoomStatus(saved.getId(), false);
            if (reconciled != null) {
                saved = reconciled;
            }
        }
        broadcastRoomUpdated(saved);
        boolean isNewRoom = existingOpt.isEmpty();
        auditLogService.log(
                isNewRoom ? "CREATE_ROOM" : "UPDATE_ROOM",
                "ROOM",
                saved.getId(),
                (isNewRoom ? "Thêm phòng mới " : "Cập nhật thông tin phòng ")
                        + saved.getId() + " (" + saved.getName() + ")"
        );
        return ResponseEntity.ok(ApiResponse.ok("Lưu thông tin phòng thành công", saved));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_rooms', 'room_cleaning')")
    @PatchMapping("/rooms/{id}/cleaning-status")
    public ResponseEntity<ApiResponse<Room>> updateRoomCleaningStatus(
            @PathVariable String id,
            @RequestParam(required = false) String status,
            @RequestBody(required = false) Map<String, String> body,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        String targetStatus = (status != null && !status.isBlank())
                ? status.trim()
                : (body != null && body.get("status") != null ? body.get("status").trim() : null);
        if (!isAllowedCleaningStatus(targetStatus)) {
            throw new IllegalArgumentException("Trạng thái dọn phòng không hợp lệ (chỉ chấp nhận: Trống, Đang dọn, Bảo trì).");
        }
        return roomRepository.findById(id).map(existing -> {
            boolean canManageCatalog = hasAnyAuthority(currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "manage_rooms");
            if (!canManageCatalog
                    && ("Đang thuê".equalsIgnoreCase(existing.getStatus()) || "Đã đặt".equalsIgnoreCase(existing.getStatus()))) {
                throw new AccessDeniedException("Không thể đổi trạng thái dọn phòng khi phòng đang có khách thuê hoặc đã được đặt.");
            }
            existing.setStatus(targetStatus);
            existing.setCurrentGuest(null);
            existing.setUpdatedAt(Instant.now());
            Room saved = roomRepository.save(existing);
            if ("Trống".equalsIgnoreCase(saved.getStatus())) {
                Room reconciled = roomAvailabilityService.recomputeTodayRoomStatus(saved.getId(), false);
                if (reconciled != null) {
                    saved = reconciled;
                }
            }
            broadcastRoomUpdated(saved);
            auditLogService.log(
                    "UPDATE_ROOM_STATUS",
                    "ROOM",
                    saved.getId(),
                    "Cập nhật trạng thái dọn phòng " + saved.getId() + " → " + saved.getStatus()
            );
            return ResponseEntity.ok(ApiResponse.ok("Cập nhật trạng thái dọn phòng thành công", saved));
        }).orElse(ResponseEntity.notFound().build());
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_rooms')")
    @DeleteMapping("/rooms/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteRoom(@PathVariable String id) {
        roomRepository.deleteById(id);
        realtimeNotificationService.broadcast("ROOM_DELETED", Map.of("id", id));
        auditLogService.log("DELETE_ROOM", "ROOM", id, "Xóa phòng " + id);
        return ResponseEntity.ok(ApiResponse.ok("Đã xóa phòng thành công", null));
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private void enrichBookingsWithProfileCccd(List<Booking> bookings) {
        if (bookings == null || bookings.isEmpty()) {
            return;
        }
        Set<String> userIds = new HashSet<>();
        for (Booking b : bookings) {
            if (b != null && (isBlank(b.getCccdFront()) || isBlank(b.getCccdBack())) && !isBlank(b.getUserId())) {
                userIds.add(b.getUserId().trim());
            }
        }
        Map<String, User> usersById = new HashMap<>();
        if (!userIds.isEmpty()) {
            for (User u : userRepository.findAllById(userIds)) {
                if (u != null && !isBlank(u.getId())) {
                    usersById.put(u.getId().trim(), u);
                }
            }
        }
        Map<String, User> usersByUsername = new HashMap<>();
        Map<String, User> usersByCccd = new HashMap<>();
        Set<String> missingUsernames = new HashSet<>();
        Set<String> missingCccds = new HashSet<>();

        for (Booking b : bookings) {
            if (b == null || (!isBlank(b.getCccdFront()) && !isBlank(b.getCccdBack()))) {
                continue;
            }
            User matched = !isBlank(b.getUserId()) ? usersById.get(b.getUserId().trim()) : null;
            if (matched == null && !isBlank(b.getUsername())) {
                String uname = b.getUsername().trim();
                if (!usersByUsername.containsKey(uname) && !missingUsernames.contains(uname)) {
                    User found = userRepository.findByUsername(uname).orElse(null);
                    if (found != null) {
                        usersByUsername.put(uname, found);
                    } else {
                        missingUsernames.add(uname);
                    }
                }
                matched = usersByUsername.get(uname);
            }
            if (matched == null && !isBlank(b.getCccd())) {
                String cccd = b.getCccd().trim();
                if (!usersByCccd.containsKey(cccd) && !missingCccds.contains(cccd)) {
                    List<User> foundList = userRepository.findAllByCccd(cccd);
                    if (foundList != null && foundList.size() == 1) {
                        usersByCccd.put(cccd, foundList.get(0));
                    } else {
                        missingCccds.add(cccd);
                    }
                }
                matched = usersByCccd.get(cccd);
            }
            if (matched == null) {
                continue;
            }
            boolean usedProfile = false;
            if (isBlank(b.getCccdFront()) && !isBlank(matched.getCccdFront())) {
                b.setProfileCccdFront(matched.getCccdFront());
                usedProfile = true;
            }
            if (isBlank(b.getCccdBack()) && !isBlank(matched.getCccdBack())) {
                b.setProfileCccdBack(matched.getCccdBack());
                usedProfile = true;
            }
            if (usedProfile) {
                b.setCccdFromProfile(true);
            }
        }
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/bookings")
    public ResponseEntity<ApiResponse<List<Booking>>> getBookings(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        int safePage = page != null ? Math.max(0, page) : 0;
        int safeSize = size != null ? Math.min(Math.max(1, size), 200) : 500;
        var pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAtInstant"));

        if (isStaffBookingHandler(currentUser)) {
            List<Booking> list = sortBookingsNewestFirst(
                    bookingRepository.findAllByOrderByCreatedAtInstantDesc(pageable).getContent());
            enrichBookingsWithProfileCccd(list);
            return ResponseEntity.ok(ApiResponse.ok(list));
        }

        List<Booking> ownBookings = bookingRepository.findByUserIdOrderByCreatedAtInstantDesc(currentUser.getId(), pageable)
                .getContent();
        return ResponseEntity.ok(ApiResponse.ok(sortBookingsNewestFirst(ownBookings)));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_USER', 'create_booking')")
    @PostMapping("/bookings")
    public ResponseEntity<ApiResponse<Booking>> createBooking(
            @Valid @RequestBody Booking booking,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyKey,
            @RequestHeader(value = "X-Captcha-Token", required = false) String captchaToken,
            @RequestParam(value = "simulatePaymentFailure", defaultValue = "false") boolean simulatePaymentFailure,
            @AuthenticationPrincipal UserPrincipal currentUser,
            HttpServletRequest httpRequest) {
        boolean isStaff = isStaffBookingHandler(currentUser);
        if (isStaff && !hasAnyAuthority(currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "create_booking")) {
            throw new AccessDeniedException("Bạn không có quyền tạo đơn đặt phòng trực tiếp (yêu cầu quyền create_booking).");
        }
        boolean effectiveSimulateFailure = simulatePaymentFailure
                && hasAnyAuthority(currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN");
        String clientIp = httpRequest != null ? httpRequest.getRemoteAddr() : null;
        boolean isIdempotentReplay = idempotencyKey != null && !idempotencyKey.isBlank()
                && bookingRepository.findByIdempotencyKey(idempotencyKey.trim()).isPresent();
        Booking saved = bookingSagaOrchestrator.createBookingWithSaga(
                booking, currentUser, isStaff, idempotencyKey, effectiveSimulateFailure, clientIp, captchaToken);
        if (!isIdempotentReplay) {
            auditLogService.log(
                    "CREATE_BOOKING",
                    "BOOKING",
                    saved.getId(),
                    "Tạo đơn đặt phòng " + saved.getId()
                            + " · Phòng " + saved.getRoomId()
                            + " (" + saved.getCheckIn() + " → " + saved.getCheckOut() + ")"
                            + " · Khách: " + saved.getCustomerName()
                            + " · Tổng: " + formatVnd(saved.getTotalAmount())
                            + " [" + saved.getStatus() + "]"
            );
        }
        String message = "Đặt phòng thành công";
        if ("Đang giữ chỗ".equals(saved.getStatus())) {
            long remainingMillis = saved.getHoldExpiresAt() != null
                    ? Math.max(0L, Duration.between(Instant.now(), saved.getHoldExpiresAt()).toMillis())
                    : 0L;
            if (remainingMillis > 0L && remainingMillis < 50_000L) {
                long holdSeconds = Math.max(1L, Math.round(remainingMillis / 1000.0));
                message = "Đã giữ chỗ phòng tạm thời trong " + holdSeconds + " giây, vui lòng hoàn tất thanh toán VietQR";
            } else {
                long holdMinutes = Math.max(1L, Math.round(remainingMillis / 60_000.0));
                message = "Đã giữ chỗ phòng tạm thời trong " + holdMinutes + " phút, vui lòng hoàn tất thanh toán VietQR";
            }
        }
        return ResponseEntity.ok(ApiResponse.ok(message, saved));
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/bookings/{id}/confirm-payment")
    public ResponseEntity<ApiResponse<Map<String, Object>>> confirmBookingPayment(
            @PathVariable String id,
            @RequestBody(required = false) Transaction txInput,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        Map<String, Object> result = bookingSagaOrchestrator.confirmCustomerQrPaymentSaga(id, txInput, currentUser);
        return ResponseEntity.ok(ApiResponse.ok("Đã ghi nhận thanh toán VietQR và chốt giữ phòng thành công", result));
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/bookings/{id}/status")
    public ResponseEntity<ApiResponse<Booking>> updateBookingStatus(
            @PathVariable String id,
            @RequestParam String status,
            @RequestParam(required = false) Double paidAmount,
            @RequestParam(required = false) Double remainingAmount,
            @RequestParam(required = false) Double minibar,
            @RequestBody(required = false) BookingStatusUpdateRequest body,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        return bookingRepository.findById(id).map(booking -> {
            if (status == null || status.isBlank()) {
                throw new IllegalArgumentException("Trạng thái đích không được để trống.");
            }

            boolean isStaff = isStaffBookingHandler(currentUser);

            if (!isStaff) {
                if (!isBookingOwnedBy(booking, currentUser)) {
                    throw new AccessDeniedException("Bạn không có quyền thao tác trên đơn đặt phòng của khách hàng khác.");
                }
                if (!"Đã hủy".equals(status)) {
                    throw new AccessDeniedException("Khách hàng chỉ có thể tự hủy đơn đặt phòng của mình.");
                }
            } else {
                if ("Đã hủy".equals(status)) {
                    if (!hasAnyAuthority(currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "cancel_booking")) {
                        throw new AccessDeniedException("Bạn không có quyền hủy đơn đặt phòng.");
                    }
                } else if ("Đã check-in".equals(status) || "Đã hoàn thành".equals(status)) {
                    if (!hasAnyAuthority(currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "room_checkin_checkout")) {
                        throw new AccessDeniedException("Bạn không có quyền check-in / trả phòng.");
                    }
                } else {
                    if (!hasAnyAuthority(currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "room_checkin_checkout")) {
                        throw new AccessDeniedException("Bạn không có quyền cập nhật trạng thái đơn đặt phòng.");
                    }
                }
            }

            String currentStatus = booking.getStatus();
            if ("Đã hủy".equals(currentStatus)
                    || "Hết hạn giữ chỗ".equals(currentStatus)
                    || "Đã hoàn thành".equals(currentStatus)) {
                throw new IllegalStateException(
                        "Đơn đặt phòng đang ở trạng thái kết thúc '" + currentStatus + "', không thể chuyển sang '" + status + "'.");
            }
            if (!isStaff
                    && !"Đang giữ chỗ".equals(currentStatus)
                    && !"Chờ xác nhận thanh toán".equals(currentStatus)
                    && !"Chờ check-in".equals(currentStatus)) {
                throw new IllegalStateException(
                        "Chỉ có thể hủy đơn khi đang giữ chỗ, chờ xác nhận thanh toán hoặc chờ check-in (hiện tại: '" + currentStatus + "').");
            }
            if ("Đã hoàn thành".equals(status) && !"Đã check-in".equals(currentStatus)) {
                throw new IllegalStateException(
                        "Chỉ có thể hoàn thành (check-out) đơn đang ở trạng thái 'Đã check-in' (hiện tại: '" + currentStatus + "').");
            }
            if ("Đã check-in".equals(status)
                    && !"Chờ check-in".equals(currentStatus)
                    && !"Chờ xác nhận thanh toán".equals(currentStatus)) {
                throw new IllegalStateException(
                        "Chỉ có thể check-in đơn đang ở trạng thái 'Chờ check-in' hoặc 'Chờ xác nhận thanh toán' (hiện tại: '" + currentStatus + "').");
            }

            Double effectiveMinibar = minibar != null ? minibar : (body != null ? body.getMinibar() : null);
            if (effectiveMinibar != null) {
                if (!isStaff) {
                    throw new AccessDeniedException("Chỉ nhân viên mới được phép cập nhật phí minibar.");
                }
                if (!Double.isFinite(effectiveMinibar) || effectiveMinibar < 0.0) {
                    throw new IllegalArgumentException("Phí minibar không hợp lệ (không được âm).");
                }
            }

            Booking updated;
            if ("Đã hủy".equals(status)) {
                updated = bookingSagaOrchestrator.transitionBookingStatus(id, status, null, null, isStaff);
            } else {
                double oldMinibar = booking.getMinibar() != null ? Math.max(0.0, booking.getMinibar()) : 0.0;
                double oldTotal = booking.getTotalAmount() != null ? Math.max(0.0, booking.getTotalAmount()) : 0.0;
                double recomputedTotal = oldTotal;
                if (isStaff && effectiveMinibar != null) {
                    double baseTotal = Math.max(0.0, oldTotal - oldMinibar);
                    recomputedTotal = baseTotal + effectiveMinibar;
                    booking.setMinibar(effectiveMinibar);
                    booking.setTotalAmount(recomputedTotal);
                    bookingRepository.save(booking);
                }

                // Server-side recalculation: never trust client-supplied paidAmount / remainingAmount
                double confirmedTxPaid = calculateConfirmedTransactionsPaid(id);
                double existingPaid = booking.getPaidAmount() != null ? Math.max(0.0, booking.getPaidAmount()) : 0.0;
                double serverPaid = Math.min(recomputedTotal, Math.max(existingPaid, confirmedTxPaid));
                double serverRemaining = Math.max(0.0, recomputedTotal - serverPaid);

                updated = bookingSagaOrchestrator.transitionBookingStatus(
                        id, status, serverPaid, serverRemaining, isStaff);
            }

            String minibarSuffix = (effectiveMinibar != null && effectiveMinibar > 0)
                    ? " · Minibar: " + formatVnd(effectiveMinibar)
                    : "";
            auditLogService.log(
                    "UPDATE_BOOKING_STATUS",
                    "BOOKING",
                    id,
                    "Đổi trạng thái đơn " + id + " (Phòng " + booking.getRoomId() + "): "
                            + currentStatus + " → " + status + minibarSuffix
            );
            return ResponseEntity.ok(ApiResponse.ok("Cập nhật trạng thái thành công", updated));
        }).orElse(ResponseEntity.notFound().build());
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'room_checkin_checkout')")
    @PutMapping("/bookings/{id}/change-room")
    public ResponseEntity<ApiResponse<Booking>> changeBookingRoom(
            @PathVariable String id,
            @RequestParam String targetRoomId) {
        Booking existing = bookingRepository.findById(id).orElse(null);
        String oldRoomId = existing != null ? existing.getRoomId() : null;
        Booking updated = bookingSagaOrchestrator.changeBookingRoomSaga(id, targetRoomId);
        auditLogService.log(
                "CHANGE_BOOKING_ROOM",
                "BOOKING",
                id,
                "Đổi phòng đơn " + id + ": Phòng " + (oldRoomId != null ? oldRoomId : "?")
                        + " → Phòng " + updated.getRoomId()
        );
        return ResponseEntity.ok(ApiResponse.ok("Đổi phòng cho khách thành công", updated));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'cancel_booking')")
    @DeleteMapping("/bookings/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteBooking(@PathVariable String id) {
        String roomId = bookingRepository.findById(id)
                .map(Booking::getRoomId)
                .orElse(null);
        bookingRepository.deleteById(id);
        inventoryLockService.releaseRoomNights(id);
        if (roomId != null) {
            roomAvailabilityService.recomputeTodayRoomStatus(roomId);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", id);
        if (roomId != null) {
            payload.put("roomId", roomId);
        }
        realtimeNotificationService.broadcast("BOOKING_DELETED", payload);
        auditLogService.log("DELETE_BOOKING", "BOOKING", id, "Xóa đơn đặt phòng " + id + (roomId != null ? " (Phòng " + roomId + ")" : ""));
        return ResponseEntity.ok(ApiResponse.ok("Đã xóa đơn đặt phòng", null));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'config_permissions')")
    @GetMapping("/sagas")
    public ResponseEntity<ApiResponse<List<BookingSaga>>> getBookingSagas() {
        return ResponseEntity.ok(ApiResponse.ok(bookingSagaRepository.findTop100ByOrderByCreatedAtDesc()));
    }

    @PreAuthorize("hasRole('SYSADMIN')")
    @GetMapping("/audit-logs")
    public ResponseEntity<ApiResponse<List<AuditLog>>> getAuditLogs(
            @RequestParam(required = false) String entityType,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "200") int limit) {
        return ResponseEntity.ok(ApiResponse.ok(auditLogService.findRecentLogs(entityType, action, search, limit)));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_CASHIER', 'manage_finances', 'view_revenue')")
    @GetMapping("/transactions")
    public ResponseEntity<ApiResponse<List<Transaction>>> getTransactions(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        int safePage = page != null ? Math.max(0, page) : 0;
        int safeSize = size != null ? Math.min(Math.max(1, size), 200) : 500;
        var pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAtInstant"));
        List<Transaction> list = transactionRepository.findAllByOrderByCreatedAtInstantDesc(pageable).getContent();
        return ResponseEntity.ok(ApiResponse.ok(list));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_CASHIER', 'manage_finances', 'view_revenue')")
    @GetMapping("/transactions/summary")
    public ResponseEntity<ApiResponse<FinancialSummaryDto>> getTransactionsSummary() {
        return ResponseEntity.ok(ApiResponse.ok(financialSummaryService.getFinancialSummary()));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_CASHIER', 'manage_finances', 'view_revenue')")
    @GetMapping("/transactions/paged")
    public ResponseEntity<ApiResponse<PagedResponseDto<Transaction>>> getTransactionsPaged(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String method,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Integer year,
            @RequestParam(required = false) Integer month,
            @RequestParam(required = false) String search) {
        return ResponseEntity.ok(ApiResponse.ok(
                financialSummaryService.getPagedTransactions(page, size, method, status, year, month, search)));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_RECEPTIONIST', 'ROLE_CASHIER', 'manage_finances', 'room_checkin_checkout')")
    @PutMapping("/transactions/{id}/confirm")
    public ResponseEntity<ApiResponse<Transaction>> confirmTransaction(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        return transactionRepository.findById(id).map(tx -> {
            if ("Đã hủy".equals(tx.getStatus())) {
                throw new IllegalArgumentException("Không thể xác nhận giao dịch đã bị hủy.");
            }
            if (!"Chờ xác nhận".equals(tx.getStatus())) {
                return ResponseEntity.ok(ApiResponse.ok("Giao dịch đã được xác nhận trước đó", tx));
            }

            String confirmerName = userRepository.findById(currentUser.getId())
                    .map(u -> {
                        if (u.getFullName() != null && !u.getFullName().isBlank()) return u.getFullName();
                        if (u.getName() != null && !u.getName().isBlank()) return u.getName();
                        return u.getUsername();
                    })
                    .orElse(currentUser.getUsername() != null ? currentUser.getUsername() : "Nhân viên");

            tx.setStatus("Đã hoàn tất");
            if (tx.getStaff() == null || tx.getStaff().isBlank() || "Cổng Online VietQR".equals(tx.getStaff())) {
                tx.setStaff("VietQR (Duyệt: " + confirmerName + ")");
            }
            Transaction savedTx = transactionRepository.save(tx);

            if (tx.getBookingId() != null && !tx.getBookingId().isBlank()) {
                bookingRepository.findById(tx.getBookingId()).ifPresent(booking -> {
                    if (!"Đã hủy".equals(booking.getStatus()) && !"Hết hạn giữ chỗ".equals(booking.getStatus())) {
                        double total = booking.getTotalAmount() != null ? booking.getTotalAmount() : 0.0;
                        double currentPaid = booking.getPaidAmount() != null ? booking.getPaidAmount() : 0.0;
                        double txAmt = tx.getAmount() != null ? tx.getAmount() : 0.0;
                        double newPaid = Math.min(total, currentPaid + txAmt);
                        booking.setPaidAmount(newPaid);
                        booking.setRemainingAmount(Math.max(0.0, total - newPaid));
                        if ("Đang giữ chỗ".equals(booking.getStatus()) || "Chờ xác nhận thanh toán".equals(booking.getStatus())) {
                            inventoryLockService.confirmRoomNights(booking.getId());
                            booking.setStatus("Chờ check-in");
                            booking.setHoldExpiresAt(null);
                            roomAvailabilityService.recomputeTodayRoomStatus(booking.getRoomId());
                        }
                        bookingRepository.save(booking);
                    }
                });
            }

            Map<String, Object> confirmPayload = new LinkedHashMap<>();
            confirmPayload.put("id", savedTx.getId());
            confirmPayload.put("bookingId", savedTx.getBookingId());
            confirmPayload.put("customerName", savedTx.getCustomerName());
            confirmPayload.put("amount", savedTx.getAmount());
            confirmPayload.put("method", savedTx.getMethod());
            confirmPayload.put("status", savedTx.getStatus());
            realtimeNotificationService.broadcast("TRANSACTION_CONFIRMED", confirmPayload);
            auditLogService.log(
                    "APPROVE_TRANSACTION",
                    "TRANSACTION",
                    savedTx.getId(),
                    "Duyệt giao dịch " + savedTx.getId()
                            + (savedTx.getBookingId() != null ? " (Đơn " + savedTx.getBookingId() + ")" : "")
                            + " · " + formatVnd(savedTx.getAmount())
            );

            return ResponseEntity.ok(ApiResponse.ok("Đã xác nhận nhận tiền cọc thành công", savedTx));
        }).orElse(ResponseEntity.notFound().build());
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/transactions")
    public ResponseEntity<ApiResponse<Transaction>> createTransaction(
            @Valid @RequestBody Transaction tx,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        boolean hasFinanceAuthority = hasAnyAuthority(currentUser,
                "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "ROLE_RECEPTIONIST", "ROLE_CASHIER",
                "manage_finances", "room_checkin_checkout");

        if (!hasFinanceAuthority) {
            if (tx.getBookingId() == null || tx.getBookingId().isBlank()) {
                throw new AccessDeniedException("Chỉ nhân viên thu ngân mới được tạo giao dịch thủ công.");
            }
            Booking linkedBooking = bookingRepository.findById(tx.getBookingId())
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng liên kết."));
            if (!isBookingOwnedBy(linkedBooking, currentUser)) {
                throw new AccessDeniedException("Bạn không có quyền ghi nhận giao dịch cho đơn của khách hàng khác.");
            }
            if ("Đã hủy".equals(linkedBooking.getStatus()) || "Hết hạn giữ chỗ".equals(linkedBooking.getStatus())) {
                throw new IllegalArgumentException("Đơn đặt phòng đã bị hủy hoặc hết hạn giữ chỗ, không thể tạo giao dịch thanh toán.");
            }
            if ("Đang giữ chỗ".equals(linkedBooking.getStatus())) {
                Map<String, Object> confirmResult = bookingSagaOrchestrator.confirmCustomerQrPaymentSaga(
                        linkedBooking.getId(), tx, currentUser);
                Transaction confirmedTx = (Transaction) confirmResult.get("transaction");
                return ResponseEntity.ok(ApiResponse.ok("Tạo giao dịch thu chi thành công", confirmedTx));
            }
            // Self-reported online VietQR transfers must be verified by staff before counting as completed
            tx.setMethod("VietQR");
            tx.setStatus("Chờ xác nhận");
            double maxAllowed = linkedBooking.getTotalAmount() != null ? linkedBooking.getTotalAmount() : 0.0;
            tx.setAmount(Math.min(Math.max(0.0, tx.getAmount()), maxAllowed));
            tx.setStaff("Cổng Online VietQR");
        } else if (tx.getStatus() == null || tx.getStatus().isBlank()) {
            tx.setStatus("Đã hoàn tất");
        }

        if (tx.getCategory() != null && !tx.getCategory().isBlank()) {
            String normalizedCat = tx.getCategory().trim().toUpperCase();
            if ("SERVICE".equals(normalizedCat) || "ROOM".equals(normalizedCat)) {
                tx.setCategory(normalizedCat);
            } else {
                tx.setCategory(null);
            }
        } else {
            tx.setCategory(null);
        }
        if (tx.getId() == null || tx.getId().isBlank() || transactionRepository.existsById(tx.getId())) {
            tx.setId(generateUniqueId("TX-", transactionRepository::existsById));
        }
        if (tx.getCreatedAtInstant() == null) {
            tx.setCreatedAtInstant(Instant.now());
        }
        var txZoned = tx.getCreatedAtInstant().atZone(RoomAvailabilityService.HOTEL_ZONE);
        if (tx.getYear() == null) {
            tx.setYear(txZoned.getYear());
        }
        if (tx.getMonth() == null) {
            tx.setMonth(txZoned.getMonthValue());
        }
        Transaction saved = transactionRepository.save(tx);
        if (isConfirmedTransaction(saved)
                && !FinancialSummaryService.isServiceTransaction(saved)
                && !isBlank(saved.getBookingId())) {
            bookingRepository.findById(saved.getBookingId().trim()).ifPresent(linkedBooking -> {
                if ("Đã hủy".equals(linkedBooking.getStatus()) || "Hết hạn giữ chỗ".equals(linkedBooking.getStatus())) {
                    return;
                }
                double total = linkedBooking.getTotalAmount() != null ? Math.max(0.0, linkedBooking.getTotalAmount()) : 0.0;
                double existingPaid = linkedBooking.getPaidAmount() != null ? Math.max(0.0, linkedBooking.getPaidAmount()) : 0.0;
                double confirmedTxPaid = calculateConfirmedTransactionsPaid(linkedBooking.getId());
                if (confirmedTxPaid > existingPaid) {
                    double nextPaid = Math.min(total, confirmedTxPaid);
                    linkedBooking.setPaidAmount(nextPaid);
                    linkedBooking.setRemainingAmount(Math.max(0.0, total - nextPaid));
                    bookingRepository.save(linkedBooking);
                }
            });
        }
        Map<String, Object> txPayload = new LinkedHashMap<>();
        txPayload.put("id", saved.getId());
        txPayload.put("bookingId", saved.getBookingId());
        txPayload.put("customerName", saved.getCustomerName());
        txPayload.put("amount", saved.getAmount());
        txPayload.put("method", saved.getMethod());
        txPayload.put("status", saved.getStatus());
        txPayload.put("type", saved.getType());
        txPayload.put("date", saved.getDate());
        realtimeNotificationService.broadcast("TRANSACTION_CREATED", txPayload);
        auditLogService.log(
                "CREATE_TRANSACTION",
                "TRANSACTION",
                saved.getId(),
                "Tạo giao dịch " + saved.getType() + " · " + formatVnd(saved.getAmount()) + " (" + saved.getMethod() + ")"
        );
        return ResponseEntity.ok(ApiResponse.ok("Tạo giao dịch thu chi thành công", saved));
    }

    private String normalizeRoleId(String rawId) {
        if (rawId == null) return "";
        String cleaned = rawId.trim().toUpperCase().replaceAll("[^A-Z0-9_]+", "_").replaceAll("^_+|_+$", "");
        if (cleaned.isEmpty()) return "";
        return cleaned.startsWith("ROLE_") ? cleaned : "ROLE_" + cleaned;
    }

    private List<Role> dedupeRoles(List<Role> roles) {
        Map<String, Role> deduped = new LinkedHashMap<>();
        for (Role r : roles) {
            if (r == null || r.getId() == null) continue;
            String canonicalId = normalizeRoleId(r.getId());
            if (canonicalId.isEmpty()) continue;
            Role existing = deduped.get(canonicalId);
            if (existing == null || (!existing.getId().startsWith("ROLE_") && r.getId().startsWith("ROLE_"))) {
                deduped.put(canonicalId, r);
            }
        }
        return new ArrayList<>(deduped.values());
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'view_staff', 'manage_staff', 'config_permissions')")
    @GetMapping("/roles")
    public ResponseEntity<ApiResponse<List<Role>>> getRoles() {
        return ResponseEntity.ok(ApiResponse.ok(dedupeRoles(roleRepository.findAll())));
    }

    @PreAuthorize("hasRole('SYSADMIN')")
    @PutMapping("/roles/{id}")
    public ResponseEntity<ApiResponse<Role>> updateRole(
            @PathVariable String id,
            @RequestBody Role role,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        String canonicalId = normalizeRoleId(id);
        if (canonicalId.isEmpty()) {
            throw new IllegalArgumentException("Mã vai trò không hợp lệ.");
        }
        if ("ROLE_SYSADMIN".equals(canonicalId)) {
            if (role.getPermissions() != null) {
                role.getPermissions().put("config_permissions", true);
                role.getPermissions().put("manage_staff", true);
                role.getPermissions().put("manage_roles", true);
                role.getPermissions().put("grant_permissions", true);
            }
        }
        boolean isNewRole = !roleRepository.existsById(canonicalId);
        role.setId(canonicalId);
        Role saved = roleRepository.save(role);
        Map<String, Object> rolePayload = new LinkedHashMap<>();
        rolePayload.put("id", saved.getId());
        rolePayload.put("name", saved.getName() != null ? saved.getName() : saved.getId());
        realtimeNotificationService.broadcast("ROLES_UPDATED", rolePayload);
        String roleLabel = saved.getName() != null ? saved.getName() : saved.getId();
        auditLogService.log(
                isNewRole ? "CREATE_ROLE" : "UPDATE_ROLE_PERMISSIONS",
                "ROLE",
                saved.getId(),
                (isNewRole ? "Tạo mới vai trò " : "Cập nhật quyền hạn cho vai trò ") + roleLabel
        );
        return ResponseEntity.ok(ApiResponse.ok(
                isNewRole ? "Tạo vai trò mới thành công" : "Cập nhật vai trò phân quyền thành công",
                saved));
    }

    @PreAuthorize("hasRole('SYSADMIN')")
    @DeleteMapping("/roles/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteRole(@PathVariable String id) {
        String canonicalId = normalizeRoleId(id);
        if (canonicalId.isEmpty()) {
            throw new IllegalArgumentException("Mã vai trò không hợp lệ.");
        }
        if (PROTECTED_SYSTEM_ROLES.contains(canonicalId)) {
            throw new IllegalArgumentException("Không thể xóa vai trò hệ thống mặc định: " + canonicalId);
        }

        Role existing = roleRepository.findById(canonicalId)
                .orElseGet(() -> !canonicalId.equals(id) ? roleRepository.findById(id).orElse(null) : null);
        if (existing == null) {
            return ResponseEntity.notFound().build();
        }

        long assignedCount = userRepository.findAll().stream()
                .filter(u -> {
                    if (u.getRoleId() != null && canonicalId.equals(normalizeRoleId(u.getRoleId()))) {
                        return true;
                    }
                    return u.getRoles() != null && u.getRoles().stream()
                            .anyMatch(r -> canonicalId.equals(normalizeRoleId(r)));
                })
                .count();
        if (assignedCount > 0) {
            throw new IllegalStateException(
                    "Không thể xóa vai trò " + existing.getId()
                            + " vì vẫn còn " + assignedCount + " nhân sự/tài khoản đang sử dụng.");
        }

        roleRepository.deleteById(existing.getId());
        Map<String, Object> rolePayload = new LinkedHashMap<>();
        rolePayload.put("id", existing.getId());
        rolePayload.put("deleted", true);
        realtimeNotificationService.broadcast("ROLES_UPDATED", rolePayload);
        String roleLabel = existing.getName() != null ? existing.getName() : existing.getId();
        auditLogService.log(
                "DELETE_ROLE",
                "ROLE",
                existing.getId(),
                "Xóa vai trò " + roleLabel + " (" + existing.getId() + ")"
        );
        return ResponseEntity.ok(ApiResponse.ok("Đã xóa vai trò thành công", null));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'view_staff', 'manage_staff', 'config_permissions')")
    @GetMapping("/staff")
    public ResponseEntity<ApiResponse<List<User>>> getStaff(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        int safePage = page != null ? Math.max(0, page) : 0;
        int safeSize = size != null ? Math.min(Math.max(1, size), 200) : 500;
        var pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt"));
        List<User> staffOnly = userRepository.findAll(pageable).getContent().stream()
                .filter(u -> {
                    boolean isOnlyUser = u.getRoles() != null && !u.getRoles().isEmpty()
                            && u.getRoles().stream().allMatch("ROLE_USER"::equals);
                    return !isOnlyUser && !"ROLE_USER".equals(u.getRoleId());
                })
                .map(this::sanitizeStaffForResponse)
                .toList();
        return ResponseEntity.ok(ApiResponse.ok(staffOnly));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_staff')")
    @PostMapping("/staff")
    public ResponseEntity<ApiResponse<User>> saveStaff(
            @Valid @RequestBody StaffRequest staffReq,
            @AuthenticationPrincipal UserPrincipal currentUser) {

        boolean callerIsSysAdmin = hasAnyAuthority(currentUser, "ROLE_SYSADMIN");
        String requestedRoleId = staffReq.getRoleId().trim();
        String mappedRole = normalizeRoleId(requestedRoleId);
        if (mappedRole.isEmpty()) {
            throw new IllegalArgumentException("Vai trò nhân viên không hợp lệ.");
        }

        if (("ROLE_SYSADMIN".equals(mappedRole) || "ROLE_ADMIN".equals(mappedRole)) && !callerIsSysAdmin) {
            throw new AccessDeniedException("Chỉ tài khoản SysAdmin mới được phép gán vai trò ROLE_SYSADMIN hoặc ROLE_ADMIN.");
        }

        if (staffReq.getId() != null && !staffReq.getId().isBlank()) {
            var existingOpt = userRepository.findById(staffReq.getId());
            if (existingOpt.isPresent()) {
                User existing = existingOpt.get();
                if (isSysAdminAccount(existing) && !callerIsSysAdmin) {
                    throw new AccessDeniedException("Bạn không có quyền chỉnh sửa tài khoản SysAdmin.");
                }
                if (!callerIsSysAdmin && isAdminOrSysAdminAccount(existing)) {
                    throw new AccessDeniedException("Chỉ tài khoản SysAdmin mới được chỉnh sửa tài khoản Quản trị viên (Admin).");
                }
                if (!callerIsSysAdmin && currentUser != null && existing.getId().equals(currentUser.getId())) {
                    throw new AccessDeniedException("Bạn không được tự chỉnh sửa vai trò hoặc thông tin phân quyền của chính mình.");
                }
                if (isSysAdminAccount(existing) && !"ROLE_SYSADMIN".equals(mappedRole)) {
                    throw new IllegalArgumentException("Không thể hạ cấp vai trò của tài khoản SysAdmin.");
                }

                String resolvedName = staffReq.getName().trim();
                existing.setName(resolvedName);
                existing.setFullName(staffReq.getFullName() != null && !staffReq.getFullName().isBlank()
                        ? staffReq.getFullName().trim() : resolvedName);

                if (staffReq.getUsername() != null && !staffReq.getUsername().isBlank()) {
                    existing.setUsername(staffReq.getUsername().trim());
                }
                if (staffReq.getEmail() != null && !staffReq.getEmail().isBlank()) {
                    existing.setEmail(staffReq.getEmail().trim());
                }
                if (staffReq.getPhone() != null) {
                    existing.setPhone(staffReq.getPhone().trim());
                }

                existing.setRoleId(mappedRole);
                existing.setRoles(isSysAdminAccount(existing)
                        ? Set.of("ROLE_SYSADMIN", "ROLE_ADMIN")
                        : Set.of(mappedRole));

                String resolvedRoleName = roleRepository.findById(mappedRole)
                        .map(Role::getName)
                        .orElse(staffReq.getRoleName() != null ? staffReq.getRoleName() : requestedRoleId);
                existing.setRoleName(resolvedRoleName);

                if (staffReq.getStatus() != null && !staffReq.getStatus().isBlank()) {
                    if (isSysAdminAccount(existing) && "locked".equalsIgnoreCase(staffReq.getStatus())) {
                        throw new IllegalArgumentException("Không thể khóa tài khoản SysAdmin.");
                    }
                    existing.setStatus(staffReq.getStatus());
                    existing.setActive(!"locked".equalsIgnoreCase(staffReq.getStatus()));
                } else if (staffReq.getActive() != null) {
                    if (isSysAdminAccount(existing) && !staffReq.getActive()) {
                        throw new IllegalArgumentException("Không thể khóa tài khoản SysAdmin.");
                    }
                    existing.setActive(staffReq.getActive());
                    existing.setStatus(staffReq.getActive() ? "active" : "locked");
                }

                boolean shouldBumpTokenVersion = !mappedRole.equals(existing.getRoleId());
                if (staffReq.getPassword() != null && !staffReq.getPassword().isBlank()) {
                    existing.setPassword(passwordEncoder.encode(staffReq.getPassword()));
                    shouldBumpTokenVersion = true;
                }
                if (!existing.isActive() || shouldBumpTokenVersion) {
                    existing.setTokenVersion(existing.getTokenVersion() + 1);
                }
                existing.setUpdatedAt(Instant.now());
                User saved = userRepository.save(existing);
                broadcastStaffUpdated(saved);
                auditLogService.log(
                        "UPDATE_STAFF",
                        "STAFF",
                        saved.getId(),
                        "Cập nhật nhân sự " + saved.getUsername() + " (Vai trò: " + saved.getRoleName() + ")"
                );
                return ResponseEntity.ok(ApiResponse.ok("Cập nhật thông tin nhân sự thành công", sanitizeStaffForResponse(saved)));
            }
        }

        if (staffReq.getPassword() == null || staffReq.getPassword().isBlank()) {
            throw new IllegalArgumentException("Vui lòng nhập mật khẩu (tối thiểu 8 ký tự) cho nhân viên mới.");
        }

        String staffId = (staffReq.getId() != null && !staffReq.getId().isBlank() && !userRepository.existsById(staffReq.getId()))
                ? staffReq.getId().trim()
                : generateUniqueId("NV-", userRepository::existsById);

        String username = (staffReq.getUsername() != null && !staffReq.getUsername().isBlank())
                ? staffReq.getUsername().trim()
                : ((staffReq.getEmail() != null && !staffReq.getEmail().isBlank())
                        ? staffReq.getEmail().trim()
                        : staffId.toLowerCase());

        if (userRepository.existsByUsername(username)) {
            throw new IllegalArgumentException("Tên đăng nhập nhân viên đã tồn tại trong hệ thống.");
        }
        if (staffReq.getEmail() != null && !staffReq.getEmail().isBlank() && userRepository.existsByEmail(staffReq.getEmail().trim())) {
            throw new IllegalArgumentException("Email nhân viên đã tồn tại trong hệ thống.");
        }

        String resolvedName = staffReq.getName().trim();
        String resolvedRoleName = roleRepository.findById(mappedRole)
                .map(Role::getName)
                .orElse(staffReq.getRoleName() != null ? staffReq.getRoleName() : requestedRoleId);
        boolean isActive = staffReq.getStatus() != null
                ? !"locked".equalsIgnoreCase(staffReq.getStatus())
                : (staffReq.getActive() == null || staffReq.getActive());

        User newStaff = User.builder()
                .id(staffId)
                .username(username)
                .password(passwordEncoder.encode(staffReq.getPassword()))
                .name(resolvedName)
                .fullName(staffReq.getFullName() != null && !staffReq.getFullName().isBlank() ? staffReq.getFullName().trim() : resolvedName)
                .email(staffReq.getEmail() != null ? staffReq.getEmail().trim() : null)
                .phone(staffReq.getPhone() != null ? staffReq.getPhone().trim() : null)
                .roleId(mappedRole)
                .roleName(resolvedRoleName)
                .roles(Set.of(mappedRole))
                .status(isActive ? "active" : "locked")
                .active(isActive)
                .lastLogin(staffReq.getLastLogin() != null ? staffReq.getLastLogin() : "Chưa đăng nhập")
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        User saved = userRepository.save(newStaff);
        broadcastStaffUpdated(saved);
        auditLogService.log(
                "CREATE_STAFF",
                "STAFF",
                saved.getId(),
                "Thêm nhân sự mới " + saved.getUsername() + " (Vai trò: " + saved.getRoleName() + ")"
        );
        return ResponseEntity.ok(ApiResponse.ok("Lưu thông tin nhân sự thành công", sanitizeStaffForResponse(saved)));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_staff')")
    @PatchMapping("/staff/{id}/toggle-status")
    public ResponseEntity<ApiResponse<User>> toggleStaffStatus(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        return userRepository.findById(id).map(user -> {
            boolean callerIsSysAdmin = hasAnyAuthority(currentUser, "ROLE_SYSADMIN");
            if (isSysAdminAccount(user) && user.isActive()) {
                throw new IllegalArgumentException("Không thể tạm khóa tài khoản SysAdmin.");
            }
            if (!callerIsSysAdmin && isAdminOrSysAdminAccount(user)) {
                throw new AccessDeniedException("Chỉ SysAdmin mới được thay đổi trạng thái tài khoản Admin.");
            }
            if (currentUser != null && user.getId().equals(currentUser.getId())) {
                throw new IllegalArgumentException("Không thể tự khóa tài khoản của chính mình.");
            }
            boolean newActive = !user.isActive();
            user.setActive(newActive);
            user.setStatus(newActive ? "active" : "locked");
            if (!newActive) {
                user.setTokenVersion(user.getTokenVersion() + 1);
            }
            user.setUpdatedAt(Instant.now());
            userRepository.save(user);
            broadcastStaffUpdated(user);
            auditLogService.log(
                    "TOGGLE_STAFF_STATUS",
                    "STAFF",
                    user.getId(),
                    (newActive ? "Mở khóa tài khoản nhân sự " : "Tạm khóa tài khoản nhân sự ") + user.getUsername()
            );
            return ResponseEntity.ok(ApiResponse.ok("Cập nhật trạng thái nhân sự thành công", sanitizeStaffForResponse(user)));
        }).orElse(ResponseEntity.notFound().build());
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_staff')")
    @DeleteMapping("/staff/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteStaff(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        User target = userRepository.findById(id).orElse(null);
        if (target == null) {
            return ResponseEntity.notFound().build();
        }
        boolean callerIsSysAdmin = hasAnyAuthority(currentUser, "ROLE_SYSADMIN");
        if (isSysAdminAccount(target)) {
            throw new IllegalArgumentException("Không thể xóa tài khoản quản trị cấp cao SysAdmin.");
        }
        if (!callerIsSysAdmin && isAdminOrSysAdminAccount(target)) {
            throw new AccessDeniedException("Chỉ SysAdmin mới được xóa tài khoản Quản trị viên (Admin).");
        }
        if (currentUser != null && target.getId().equals(currentUser.getId())) {
            throw new IllegalArgumentException("Không thể tự xóa tài khoản của chính mình.");
        }
        userRepository.deleteById(id);
        realtimeNotificationService.broadcast("STAFF_DELETED", Map.of("id", id));
        auditLogService.log(
                "DELETE_STAFF",
                "STAFF",
                id,
                "Xóa nhân sự " + (target.getUsername() != null ? target.getUsername() : id)
        );
        return ResponseEntity.ok(ApiResponse.ok("Đã xóa nhân viên thành công", null));
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/waitlist")
    public ResponseEntity<ApiResponse<WaitlistEntry>> registerWaitlist(
            @RequestBody Map<String, String> payload,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        WaitlistEntry entry = waitlistService.registerWaitlist(
                currentUser,
                payload != null ? payload.get("roomId") : null,
                payload != null ? payload.get("checkIn") : null,
                payload != null ? payload.get("checkOut") : null);
        return ResponseEntity.ok(ApiResponse.ok("Đã đăng ký danh sách chờ thành công", entry));
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/waitlist/me")
    public ResponseEntity<ApiResponse<List<WaitlistEntry>>> getMyWaitlist(
            @AuthenticationPrincipal UserPrincipal currentUser) {
        return ResponseEntity.ok(ApiResponse.ok(waitlistService.getMyWaitlist(currentUser.getId())));
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/waitlist/{id}")
    public ResponseEntity<ApiResponse<Void>> cancelWaitlist(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        waitlistService.cancelWaitlist(id, currentUser);
        return ResponseEntity.ok(ApiResponse.ok("Đã hủy đăng ký danh sách chờ", null));
    }

    @PreAuthorize("hasAnyRole('SYSADMIN', 'ADMIN', 'MANAGER')")
    @GetMapping("/circuit-breaker/status")
    public ResponseEntity<ApiResponse<HoldCircuitBreakerService.CircuitSnapshot>> getCircuitBreakerStatus() {
        return ResponseEntity.ok(ApiResponse.ok(holdCircuitBreakerService.getSnapshot()));
    }
}
