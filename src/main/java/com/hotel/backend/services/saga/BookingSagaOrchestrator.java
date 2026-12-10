package com.hotel.backend.services.saga;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.exception.BookingConflictException;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.RealtimeNotificationService;
import com.hotel.backend.services.RoomAvailabilityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingSagaOrchestrator {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final RoomRepository roomRepository;
    private final BookingRepository bookingRepository;
    private final BookingSagaRepository bookingSagaRepository;
    private final UserRepository userRepository;
    private final RoomAvailabilityService roomAvailabilityService;
    private final InventoryLockService inventoryLockService;
    private final BookingCommandService bookingCommandService;
    private final PaymentSagaService paymentSagaService;
    private final RealtimeNotificationService realtimeNotificationService;

    @Value("${app.booking.hold-ttl-minutes:10}")
    private long holdTtlMinutes;

    public Booking createBookingWithSaga(
            Booking request,
            UserPrincipal currentUser,
            boolean isStaff,
            String idempotencyKey,
            boolean simulatePaymentFailure) {

        String trimmedIdempotencyKey = (idempotencyKey != null && !idempotencyKey.isBlank())
                ? idempotencyKey.trim()
                : null;
        if (trimmedIdempotencyKey != null) {
            Optional<Booking> existingOpt = bookingRepository.findByIdempotencyKey(trimmedIdempotencyKey);
            if (existingOpt.isPresent()) {
                log.info("Returning idempotent booking {} for X-Idempotency-Key {}",
                        existingOpt.get().getId(), trimmedIdempotencyKey);
                return existingOpt.get();
            }
        }

        Room room = roomRepository.findById(request.getRoomId())
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy phòng với mã: " + request.getRoomId()));
        if ("Bảo trì".equalsIgnoreCase(room.getStatus())) {
            throw new IllegalArgumentException("Phòng " + room.getId() + " hiện đang bảo trì, không thể đặt.");
        }

        LocalDate[] dates = bookingCommandService.validateAndParseDates(request, isStaff);
        LocalDate checkInDate = dates[0];
        LocalDate checkOutDate = dates[1];
        bookingCommandService.validateGuestCount(request, room);

        long nights = ChronoUnit.DAYS.between(checkInDate, checkOutDate);
        String sagaId = generateUniqueId("SAGA-", bookingSagaRepository::existsById);
        String bookingId = (request.getId() == null || request.getId().isBlank() || bookingRepository.existsById(request.getId()))
                ? generateUniqueId("BK-", bookingRepository::existsById)
                : request.getId().trim();
        request.setId(bookingId);

        boolean isVietQrHold = bookingCommandService.isVietQrHoldBooking(request, room, nights, isStaff);
        String lockType = isVietQrHold ? "HOLD" : "CONFIRMED";
        Instant holdExpiresAt = isVietQrHold ? Instant.now().plus(holdTtlMinutes, ChronoUnit.MINUTES) : null;

        Instant now = Instant.now();
        BookingSaga saga = BookingSaga.builder()
                .id(sagaId)
                .sagaType("CREATE_BOOKING")
                .bookingId(bookingId)
                .roomId(room.getId())
                .checkIn(checkInDate.toString())
                .checkOut(checkOutDate.toString())
                .idempotencyKey(trimmedIdempotencyKey)
                .status("STARTED")
                .currentStep("LOCK_INVENTORY")
                .steps(new ArrayList<>())
                .createdAt(now)
                .updatedAt(now)
                .build();
        saga = bookingSagaRepository.save(saga);

        // Step 1: Atomic room-night lock acquisition
        recordStep(saga, "LOCK_INVENTORY", "FORWARD", "STARTED",
                "Khóa từng đêm phòng [" + checkInDate + ", " + checkOutDate + ") với chế độ " + lockType);
        try {
            inventoryLockService.acquireRoomNights(
                    sagaId, bookingId, room.getId(), checkInDate, checkOutDate, lockType, holdExpiresAt);
            recordStep(saga, "LOCK_INVENTORY", "FORWARD", "COMPLETED",
                    "Đã khóa thành công " + nights + " đêm cho phòng " + room.getId());
        } catch (BookingConflictException ex) {
            recordStep(saga, "LOCK_INVENTORY", "FORWARD", "FAILED", ex.getMessage());
            recordStep(saga, "LOCK_INVENTORY", "COMPENSATE", "COMPENSATED",
                    "Đã giải phóng toàn bộ lock tạm của đơn " + bookingId + " sau xung đột lịch");
            saga.setStatus("COMPENSATED");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            broadcastSagaCompensated(saga);
            throw ex;
        }

        // Step 2 & Step 3: Booking creation + payment initialization with reverse compensation
        Booking savedBooking = null;
        String failingStep = "CREATE_BOOKING";
        try {
            recordStep(saga, "CREATE_BOOKING", "FORWARD", "STARTED",
                    "Lưu thông tin đơn đặt phòng " + bookingId);
            savedBooking = bookingCommandService.createBookingRecord(
                    sagaId, trimmedIdempotencyKey, request, room, currentUser, isStaff, holdExpiresAt);
            recordStep(saga, "CREATE_BOOKING", "FORWARD", "COMPLETED",
                    "Đã tạo đơn đặt phòng trạng thái: " + savedBooking.getStatus());

            failingStep = "INITIALIZE_PAYMENT";
            recordStep(saga, "INITIALIZE_PAYMENT", "FORWARD", "STARTED",
                    "Khởi tạo bước thanh toán (simulatePaymentFailure=" + simulatePaymentFailure + ")");
            paymentSagaService.initializePaymentStep(savedBooking, simulatePaymentFailure);
            recordStep(saga, "INITIALIZE_PAYMENT", "FORWARD", "COMPLETED",
                    isVietQrHold ? "Đang chờ khách hàng thanh toán VietQR trong " + holdTtlMinutes + " phút" : "Hoàn tất khởi tạo thanh toán");
        } catch (Exception ex) {
            recordStep(saga, failingStep, "FORWARD", "FAILED", ex.getMessage());
            saga.setStatus("COMPENSATING");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);

            // Reverse order compensation
            int cancelledTxs = paymentSagaService.compensateCancelPendingTransactions(bookingId);
            recordStep(saga, "INITIALIZE_PAYMENT", "COMPENSATE", "COMPENSATED",
                    "Đã hủy " + cancelledTxs + " giao dịch chờ xử lý");

            if (savedBooking != null) {
                bookingCommandService.compensateCancelBooking(bookingId, "Đã hủy", "Saga Compensation: " + ex.getMessage());
                recordStep(saga, "CREATE_BOOKING", "COMPENSATE", "COMPENSATED",
                        "Đã hủy đơn đặt phòng " + bookingId);
            }

            inventoryLockService.releaseRoomNights(bookingId);
            recordStep(saga, "LOCK_INVENTORY", "COMPENSATE", "COMPENSATED",
                    "Đã nhả toàn bộ room-night locks của đơn " + bookingId);

            roomAvailabilityService.recomputeTodayRoomStatus(room.getId());
            recordStep(saga, "SYNC_ROOM_STATUS", "COMPENSATE", "COMPENSATED",
                    "Đã đồng bộ lại trạng thái phòng hôm nay");

            saga.setStatus("COMPENSATED");
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            broadcastSagaCompensated(saga);

            if (ex instanceof IllegalArgumentException iae) {
                throw iae;
            }
            if (ex instanceof BookingConflictException bce) {
                throw bce;
            }
            throw new IllegalArgumentException(ex.getMessage(), ex);
        }

        // Step 4: Sync today's room status & broadcast realtime events
        recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "STARTED", "Đồng bộ trạng thái phòng hôm nay");
        roomAvailabilityService.recomputeTodayRoomStatus(room.getId());
        recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "COMPLETED", "Đã đồng bộ trạng thái phòng hôm nay");

        String eventType = "Đang giữ chỗ".equals(savedBooking.getStatus()) ? "BOOKING_HELD" : "BOOKING_CREATED";
        broadcastBookingEvent(eventType, savedBooking);

        saga.setStatus(isVietQrHold ? "AWAITING_PAYMENT" : "COMPLETED");
        saga.setUpdatedAt(Instant.now());
        bookingSagaRepository.save(saga);

        return savedBooking;
    }

    public Map<String, Object> confirmCustomerQrPaymentSaga(
            String bookingId,
            Transaction txInput,
            UserPrincipal currentUser) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng với mã: " + bookingId));

        if (!isStaffBookingHandler(currentUser)) {
            String userCccd = (currentUser != null && currentUser.getId() != null)
                    ? userRepository.findById(currentUser.getId()).map(User::getCccd).orElse(null)
                    : null;
            if (!isBookingOwnedBy(booking, currentUser, userCccd)) {
                throw new AccessDeniedException("Bạn không có quyền ghi nhận thanh toán cho đơn của khách hàng khác.");
            }
        }

        if ("Đang giữ chỗ".equals(booking.getStatus())
                && booking.getHoldExpiresAt() != null
                && booking.getHoldExpiresAt().isBefore(Instant.now())) {
            cancelBookingWithSaga(bookingId, "Hết thời gian giữ chỗ thanh toán VietQR", true);
            throw new IllegalArgumentException(
                    "Đã hết thời gian giữ chỗ VietQR. Đơn đặt phòng đã bị hủy tự động, vui lòng đặt lại.");
        }

        String sagaId = generateUniqueId("SAGA-", bookingSagaRepository::existsById);
        Instant now = Instant.now();
        BookingSaga saga = BookingSaga.builder()
                .id(sagaId)
                .sagaType("CONFIRM_PAYMENT")
                .bookingId(booking.getId())
                .roomId(booking.getRoomId())
                .checkIn(booking.getCheckIn())
                .checkOut(booking.getCheckOut())
                .status("STARTED")
                .currentStep("VALIDATE_HOLD")
                .steps(new ArrayList<>())
                .createdAt(now)
                .updatedAt(now)
                .build();
        saga = bookingSagaRepository.save(saga);

        if ("Đang giữ chỗ".equals(booking.getStatus()) && !inventoryLockService.hasLocksForBooking(bookingId)) {
            String msg = "Giữ chỗ phòng đã hết hạn hoặc bị giải phóng. Vui lòng đặt lại phòng.";
            recordStep(saga, "VALIDATE_HOLD", "FORWARD", "FAILED", msg);
            cancelBookingWithSaga(bookingId, msg, true);
            saga.setStatus("COMPENSATED");
            saga.setFailureReason(msg);
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            throw new IllegalArgumentException(msg);
        }

        try {
            recordStep(saga, "CONFIRM_PAYMENT_TX", "FORWARD", "STARTED",
                    "Ghi nhận giao dịch VietQR chờ xác nhận cho đơn " + bookingId);
            Transaction savedTx = paymentSagaService.confirmCustomerQrPayment(booking, txInput, currentUser);
            recordStep(saga, "CONFIRM_PAYMENT_TX", "FORWARD", "COMPLETED",
                    "Đã tạo giao dịch " + savedTx.getId());

            recordStep(saga, "CONFIRM_LOCKS", "FORWARD", "STARTED",
                    "Chuyển toàn bộ room-night locks sang CONFIRMED");
            inventoryLockService.confirmRoomNights(bookingId);
            recordStep(saga, "CONFIRM_LOCKS", "FORWARD", "COMPLETED",
                    "Đã chốt các đêm phòng sang trạng thái CONFIRMED");

            recordStep(saga, "UPDATE_BOOKING_STATUS", "FORWARD", "STARTED",
                    "Chuyển đơn đặt phòng sang trạng thái Chờ check-in");
            booking.setStatus("Chờ check-in");
            booking.setHoldExpiresAt(null);
            Booking savedBooking = bookingRepository.save(booking);
            recordStep(saga, "UPDATE_BOOKING_STATUS", "FORWARD", "COMPLETED",
                    "Đã chuyển đơn " + bookingId + " sang Chờ check-in");

            recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "STARTED", "Đồng bộ trạng thái phòng hôm nay");
            roomAvailabilityService.recomputeTodayRoomStatus(savedBooking.getRoomId());
            recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "COMPLETED", "Đã đồng bộ trạng thái phòng hôm nay");

            broadcastBookingEvent("BOOKING_CREATED", savedBooking);
            broadcastTransactionCreated(savedTx);

            saga.setStatus("COMPLETED");
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("booking", savedBooking);
            result.put("transaction", savedTx);
            return result;
        } catch (Exception ex) {
            recordStep(saga, "CONFIRM_PAYMENT", "FORWARD", "FAILED", ex.getMessage());
            int cancelledTxs = paymentSagaService.compensateCancelPendingTransactions(bookingId);
            recordStep(saga, "CONFIRM_PAYMENT", "COMPENSATE", "COMPENSATED",
                    "Đã hủy " + cancelledTxs + " giao dịch chờ xác nhận do lỗi xác nhận thanh toán");
            saga.setStatus("COMPENSATED");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            broadcastSagaCompensated(saga);

            if (ex instanceof IllegalArgumentException iae) {
                throw iae;
            }
            if (ex instanceof AccessDeniedException ade) {
                throw ade;
            }
            throw new IllegalArgumentException(ex.getMessage(), ex);
        }
    }

    public Booking cancelBookingWithSaga(String bookingId, String reason, boolean isExpired) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng với mã: " + bookingId));

        if ("Đã hủy".equals(booking.getStatus()) || "Hết hạn giữ chỗ".equals(booking.getStatus())) {
            inventoryLockService.releaseRoomNights(bookingId);
            roomAvailabilityService.recomputeTodayRoomStatus(booking.getRoomId());
            return booking;
        }

        String sagaId = generateUniqueId("SAGA-", bookingSagaRepository::existsById);
        Instant now = Instant.now();
        BookingSaga saga = BookingSaga.builder()
                .id(sagaId)
                .sagaType(isExpired ? "EXPIRE_HOLD" : "CANCEL_BOOKING")
                .bookingId(booking.getId())
                .roomId(booking.getRoomId())
                .checkIn(booking.getCheckIn())
                .checkOut(booking.getCheckOut())
                .status("STARTED")
                .currentStep("COMPENSATE_PAYMENT")
                .steps(new ArrayList<>())
                .createdAt(now)
                .updatedAt(now)
                .build();
        saga = bookingSagaRepository.save(saga);

        int cancelledTxs = paymentSagaService.compensateCancelPendingTransactions(bookingId);
        recordStep(saga, "COMPENSATE_PAYMENT", "COMPENSATE", "COMPENSATED",
                "Đã hủy " + cancelledTxs + " giao dịch chờ xác nhận");

        String targetStatus = isExpired ? "Hết hạn giữ chỗ" : "Đã hủy";
        Booking cancelledBooking = bookingCommandService.compensateCancelBooking(bookingId, targetStatus, reason);
        recordStep(saga, "CANCEL_BOOKING_RECORD", "COMPENSATE", "COMPENSATED",
                "Đã chuyển đơn sang trạng thái " + targetStatus);

        inventoryLockService.releaseRoomNights(bookingId);
        recordStep(saga, "RELEASE_LOCKS", "COMPENSATE", "COMPENSATED",
                "Đã giải phóng toàn bộ room-night locks của đơn " + bookingId);

        roomAvailabilityService.recomputeTodayRoomStatus(booking.getRoomId());
        recordStep(saga, "SYNC_ROOM_STATUS", "COMPENSATE", "COMPENSATED",
                "Đã đồng bộ lại trạng thái phòng hôm nay");

        Booking finalBooking = cancelledBooking != null ? cancelledBooking : booking;
        broadcastBookingEvent(isExpired ? "BOOKING_EXPIRED" : "BOOKING_UPDATED", finalBooking);

        saga.setStatus("COMPENSATED");
        saga.setFailureReason(reason);
        saga.setUpdatedAt(Instant.now());
        bookingSagaRepository.save(saga);

        return finalBooking;
    }

    public Booking transitionBookingStatus(
            String bookingId,
            String status,
            Double paidAmount,
            Double remainingAmount,
            boolean isStaff) {
        Booking booking = bookingRepository.findById(bookingId).orElse(null);
        if (booking == null) {
            return null;
        }

        if ("Đã hủy".equals(status)) {
            return cancelBookingWithSaga(bookingId, "Hủy đơn đặt phòng", false);
        }

        double total = booking.getTotalAmount() != null ? booking.getTotalAmount() : 0.0;

        if ("Đã check-in".equals(status)) {
            inventoryLockService.confirmRoomNights(bookingId);
            booking.setStatus("Đã check-in");
            booking.setHoldExpiresAt(null);
            if (isStaff) {
                applyStaffPaymentFields(booking, total, paidAmount, remainingAmount);
            }
            Booking saved = bookingRepository.save(booking);

            if (saved.getRoomId() != null) {
                roomRepository.findById(saved.getRoomId()).ifPresent(room -> {
                    room.setStatus("Đang thuê");
                    room.setCurrentGuest(saved.getCustomerName());
                    room.setUpdatedAt(Instant.now());
                    Room savedRoom = roomRepository.save(room);
                    broadcastRoomUpdated(savedRoom);
                });
            }

            broadcastBookingEvent("BOOKING_UPDATED", saved);
            return saved;
        }

        if ("Đã hoàn thành".equals(status)) {
            booking.setStatus("Đã hoàn thành");
            booking.setHoldExpiresAt(null);
            booking.setPaidAmount(total);
            booking.setRemainingAmount(0.0);
            Booking saved = bookingRepository.save(booking);

            inventoryLockService.releaseRoomNightsFromDate(bookingId, LocalDate.now(RoomAvailabilityService.HOTEL_ZONE));

            if (saved.getRoomId() != null) {
                roomRepository.findById(saved.getRoomId()).ifPresent(room -> {
                    room.setStatus("Đang dọn");
                    room.setCurrentGuest(null);
                    room.setUpdatedAt(Instant.now());
                    Room savedRoom = roomRepository.save(room);
                    broadcastRoomUpdated(savedRoom);
                });
            }

            broadcastBookingEvent("BOOKING_UPDATED", saved);
            return saved;
        }

        booking.setStatus(status);
        if (isStaff) {
            applyStaffPaymentFields(booking, total, paidAmount, remainingAmount);
        }
        Booking saved = bookingRepository.save(booking);
        roomAvailabilityService.recomputeTodayRoomStatus(saved.getRoomId());
        broadcastBookingEvent("BOOKING_UPDATED", saved);
        return saved;
    }

    private void applyStaffPaymentFields(Booking booking, double total, Double paidAmount, Double remainingAmount) {
        if (paidAmount != null) {
            double clampedPaid = Math.min(Math.max(0.0, paidAmount), total);
            booking.setPaidAmount(clampedPaid);
            booking.setRemainingAmount(Math.max(0.0, total - clampedPaid));
        } else if (remainingAmount != null) {
            booking.setRemainingAmount(Math.max(0.0, Math.min(remainingAmount, total)));
        }
    }

    private void recordStep(BookingSaga saga, String stepName, String action, String status, String detail) {
        if (saga.getSteps() == null) {
            saga.setSteps(new ArrayList<>());
        }
        Instant now = Instant.now();
        saga.getSteps().add(BookingSaga.SagaStepLog.builder()
                .stepName(stepName)
                .action(action)
                .status(status)
                .detail(detail)
                .timestamp(now)
                .build());
        saga.setCurrentStep(stepName);
        saga.setUpdatedAt(now);
        bookingSagaRepository.save(saga);
    }

    private void broadcastBookingEvent(String eventType, Booking booking) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", booking.getId());
        payload.put("roomId", booking.getRoomId());
        payload.put("roomName", booking.getRoomName());
        payload.put("customerName", booking.getCustomerName());
        payload.put("phone", booking.getPhone());
        payload.put("checkIn", booking.getCheckIn());
        payload.put("checkOut", booking.getCheckOut());
        payload.put("totalAmount", booking.getTotalAmount());
        payload.put("depositAmount", booking.getDepositAmount());
        payload.put("depositMethod", booking.getDepositMethod());
        payload.put("status", booking.getStatus());
        payload.put("holdExpiresAt", booking.getHoldExpiresAt());
        payload.put("sagaId", booking.getSagaId());
        payload.put("createdAt", booking.getCreatedAt());
        realtimeNotificationService.broadcast(eventType, payload);
    }

    private void broadcastSagaCompensated(BookingSaga saga) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", saga.getId());
        payload.put("sagaType", saga.getSagaType());
        payload.put("bookingId", saga.getBookingId());
        payload.put("roomId", saga.getRoomId());
        payload.put("checkIn", saga.getCheckIn());
        payload.put("checkOut", saga.getCheckOut());
        payload.put("status", saga.getStatus());
        payload.put("failureReason", saga.getFailureReason());
        realtimeNotificationService.broadcast("SAGA_COMPENSATED", payload);
    }

    private void broadcastTransactionCreated(Transaction tx) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", tx.getId());
        payload.put("bookingId", tx.getBookingId());
        payload.put("customerName", tx.getCustomerName());
        payload.put("amount", tx.getAmount());
        payload.put("method", tx.getMethod());
        payload.put("status", tx.getStatus());
        payload.put("type", tx.getType());
        payload.put("date", tx.getDate());
        realtimeNotificationService.broadcast("TRANSACTION_CREATED", payload);
    }

    private void broadcastRoomUpdated(Room room) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", room.getId());
        payload.put("name", room.getName());
        payload.put("status", room.getStatus());
        payload.put("currentGuest", room.getCurrentGuest());
        realtimeNotificationService.broadcast("ROOM_UPDATED", payload);
    }

    private boolean isStaffBookingHandler(UserPrincipal user) {
        if (user == null || user.getAuthorities() == null) {
            return false;
        }
        Set<String> granted = user.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toSet());
        for (String auth : new String[]{
                "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "ROLE_RECEPTIONIST", "ROLE_CASHIER",
                "manage_bookings", "room_checkin_checkout", "view_revenue", "manage_finances"
        }) {
            if (granted.contains(auth)) {
                return true;
            }
        }
        return false;
    }

    private boolean isBookingOwnedBy(Booking booking, UserPrincipal principal, String userCccd) {
        if (booking == null || principal == null) {
            return false;
        }
        if (principal.getId() != null && principal.getId().equals(booking.getUserId())) {
            return true;
        }
        if (principal.getUsername() != null && principal.getUsername().equalsIgnoreCase(booking.getUsername())) {
            return true;
        }
        return userCccd != null && !userCccd.isBlank() && userCccd.equals(booking.getCccd());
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
}
