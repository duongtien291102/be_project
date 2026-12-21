package com.hotel.backend.services.saga;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.BookingConflictPayload;
import com.hotel.backend.exception.BookingConflictException;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.HoldAttempt;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.repositories.HoldAttemptRepository;
import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.HoldCircuitBreakerService;
import com.hotel.backend.services.RealtimeNotificationService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.services.TrustScoreService;
import com.hotel.backend.services.TurnstileVerificationService;
import com.hotel.backend.services.WaitlistService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
    private static final int MAX_CONCURRENT_HELD_NIGHTS_PER_IP = 10;
    private static final int MAX_HOURLY_ATTEMPTS_PER_IP = 20;
    private static final int MAX_ACTIVE_NON_GUARANTEED_BOOKINGS_PER_USER = 2;
    private static final long PENDING_VERIFICATION_HOLD_HOURS = 24L;
    private static final DateTimeFormatter HOTEL_DATE_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("HH:mm:ss dd/MM/yyyy").withZone(RoomAvailabilityService.HOTEL_ZONE);
    private static final String CUSTOMER_PENDING_VERIFICATION_STEP_NAME =
            "Cập nhật trạng thái đơn sang Chờ xác nhận thanh toán";

    private final RoomRepository roomRepository;
    private final BookingRepository bookingRepository;
    private final BookingSagaRepository bookingSagaRepository;
    private final UserRepository userRepository;
    private final RoomNightLockRepository roomNightLockRepository;
    private final HoldAttemptRepository holdAttemptRepository;
    private final RoomAvailabilityService roomAvailabilityService;
    private final InventoryLockService inventoryLockService;
    private final BookingCommandService bookingCommandService;
    private final PaymentSagaService paymentSagaService;
    private final RealtimeNotificationService realtimeNotificationService;
    private final TrustScoreService trustScoreService;
    private final TurnstileVerificationService turnstileVerificationService;
    private final HoldCircuitBreakerService holdCircuitBreakerService;
    private final WaitlistService waitlistService;
    private final BookingPriorityQueueService bookingPriorityQueueService;

    @Value("${app.booking.hold-ttl-seconds:120}")
    private long holdTtlSeconds;

    public Booking createBookingWithSaga(
            Booking request,
            UserPrincipal currentUser,
            boolean isStaff,
            String idempotencyKey,
            boolean simulatePaymentFailure) {
        return createBookingWithSaga(request, currentUser, isStaff, idempotencyKey, simulatePaymentFailure, null, null);
    }

    public Booking createBookingWithSaga(
            Booking request,
            UserPrincipal currentUser,
            boolean isStaff,
            String idempotencyKey,
            boolean simulatePaymentFailure,
            String clientIp,
            String captchaToken) {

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

        Room room = roomAvailabilityService.recomputeTodayRoomStatus(request.getRoomId(), false);
        if (room == null) {
            throw new IllegalArgumentException("Không tìm thấy phòng với mã: " + request.getRoomId());
        }
        if ("Bảo trì".equalsIgnoreCase(room.getStatus())) {
            throw new IllegalArgumentException("Phòng " + room.getId() + " hiện đang bảo trì, không thể đặt.");
        }

        LocalDate[] dates = bookingCommandService.validateAndParseDates(request, isStaff);
        LocalDate checkInDate = dates[0];
        LocalDate checkOutDate = dates[1];
        bookingCommandService.validateGuestCount(request, room);

        if (roomAvailabilityService.rangeIncludesToday(checkInDate, checkOutDate)) {
            String todayIso = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).toString();
            if ("Đang thuê".equalsIgnoreCase(room.getStatus())) {
                BookingConflictPayload payload = roomAvailabilityService.buildConflictPayload(
                        room.getId(), checkInDate, checkOutDate, List.of(todayIso));
                throw new BookingConflictException(
                        "Phòng " + room.getId() + " hiện đang có khách lưu trú hôm nay, vui lòng chọn ngày khác hoặc phòng khác.",
                        payload);
            }
            if ("Đang dọn".equalsIgnoreCase(room.getStatus())) {
                BookingConflictPayload payload = roomAvailabilityService.buildConflictPayload(
                        room.getId(), checkInDate, checkOutDate, List.of(todayIso));
                throw new BookingConflictException(
                        "Phòng " + room.getId() + " hiện đang được dọn dẹp hôm nay, vui lòng chọn ngày khác hoặc phòng khác.",
                        payload);
            }
        }

        long nights = ChronoUnit.DAYS.between(checkInDate, checkOutDate);
        String sagaId = generateUniqueId("SAGA-", bookingSagaRepository::existsById);
        String bookingId = (request.getId() == null || request.getId().isBlank() || bookingRepository.existsById(request.getId()))
                ? generateUniqueId("BK-", bookingRepository::existsById)
                : request.getId().trim();
        request.setId(bookingId);

        boolean isVietQrHold = bookingCommandService.isVietQrHoldBooking(request, room, nights, isStaff);
        String lockType = isVietQrHold ? "HOLD" : "CONFIRMED";
        String userId = currentUser != null ? currentUser.getId() : null;
        Instant now = Instant.now();
        int trustScore = 30;
        long effectiveHoldTtl = holdTtlSeconds;

        if (!isStaff) {
            var blockingWaiter = waitlistService.findBlockingPriorityWaiter(
                    room.getId(), checkInDate.toString(), checkOutDate.toString(), userId);
            if (blockingWaiter.isPresent()) {
                var payload = roomAvailabilityService.buildConflictPayload(
                        room.getId(), checkInDate, checkOutDate, List.of(checkInDate.toString()));
                throw new BookingConflictException(
                        "Phòng " + room.getId() + " đang trong khung thời gian ưu tiên cho khách đăng ký danh sách chờ (Waitlist).",
                        payload);
            }
        }

        if (isVietQrHold) {
            User userEntity = (userId != null && !userId.isBlank())
                    ? userRepository.findById(userId).orElse(null)
                    : null;
            trustScore = userEntity != null ? trustScoreService.resolveAndRefreshTrustScore(userId) : 30;
            HoldCircuitBreakerService.CircuitState circuitState = holdCircuitBreakerService.getSnapshot().state();
            if (!holdCircuitBreakerService.allowsUserTrust(circuitState, trustScore)) {
                recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                        bookingId, "CIRCUIT_BREAKER", "Circuit Breaker CRITICAL chặn user trust < 50", trustScore, now);
                throw new IllegalArgumentException(
                        "Hệ thống đang có lượng giữ phòng cao. Hiện chỉ tài khoản có điểm tin cậy >= 50 mới có thể giữ chỗ VietQR.");
            }
            effectiveHoldTtl = holdCircuitBreakerService.getEffectiveHoldTtlSeconds(
                    circuitState, trustScoreService.getHoldTtlSeconds(trustScore, holdTtlSeconds));
            Instant oneHourAgo = now.minus(1, ChronoUnit.HOURS);

            if (userEntity != null && userEntity.getHoldBannedUntil() != null
                    && userEntity.getHoldBannedUntil().isAfter(now)) {
                recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                        bookingId, "BANNED", "Tài khoản đang bị tạm khóa giữ phòng", trustScore, now);
                throw new IllegalArgumentException(
                        "Tài khoản của bạn đang bị tạm hạn chế giữ phòng do nhiều lần hết hạn giữ chỗ. Vui lòng thử lại sau.");
            }

            long recentUserAttempts = 0;
            if (userId != null && !userId.isBlank()) {
                long activeUserHeldNights = roomNightLockRepository
                        .countByLockTypeAndUserIdAndExpiresAtAfter("HOLD", userId, now);
                int maxUserHeldNights = holdCircuitBreakerService.getEffectiveMaxUserHeldNights(
                        circuitState, trustScoreService.getMaxConcurrentHeldNightsPerUser(trustScore));
                if (activeUserHeldNights + nights > maxUserHeldNights) {
                    recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                            bookingId, "CONCURRENT_LIMIT", "Vượt giới hạn đêm phòng giữ chỗ đồng thời theo tài khoản", trustScore, now);
                    throw new IllegalArgumentException(
                            "Bạn chỉ được giữ chỗ đồng thời tối đa " + maxUserHeldNights + " đêm phòng. Vui lòng hoàn tất hoặc hủy đơn đang giữ trước.");
                }

                recentUserAttempts = holdAttemptRepository.countByUserIdAndCreatedAtAfter(userId, oneHourAgo);
                int maxHourlyUser = trustScoreService.getMaxHourlyAttemptsPerUser(trustScore);
                if (recentUserAttempts >= maxHourlyUser) {
                    recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                            bookingId, "RATE_LIMITED", "Vượt giới hạn số lần giữ phòng/giờ theo tài khoản", trustScore, now);
                    throw new IllegalArgumentException(
                            "Bạn đã vượt quá số lần giữ chỗ cho phép trong 1 giờ (" + maxHourlyUser + " lần). Vui lòng thử lại sau.");
                }
            }

            if (clientIp != null && !clientIp.isBlank()) {
                long activeIpHeldNights = roomNightLockRepository
                        .countByLockTypeAndClientIpAndExpiresAtAfter("HOLD", clientIp, now);
                if (activeIpHeldNights + nights > MAX_CONCURRENT_HELD_NIGHTS_PER_IP) {
                    recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                            bookingId, "CONCURRENT_LIMIT", "Vượt giới hạn đêm phòng giữ chỗ đồng thời theo IP", trustScore, now);
                    throw new IllegalArgumentException(
                            "Địa chỉ mạng này đang giữ quá nhiều đêm phòng cùng lúc. Vui lòng thử lại sau.");
                }

                long recentIpAttempts = holdAttemptRepository.countByIpAddressAndCreatedAtAfter(clientIp, oneHourAgo);
                if (recentIpAttempts >= MAX_HOURLY_ATTEMPTS_PER_IP) {
                    recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                            bookingId, "RATE_LIMITED", "Vượt giới hạn số lần giữ phòng/giờ theo IP", trustScore, now);
                    throw new IllegalArgumentException(
                            "Địa chỉ mạng này đã gửi quá nhiều yêu cầu giữ chỗ trong 1 giờ. Vui lòng thử lại sau.");
                }
            }

            boolean captchaNeeded = trustScoreService.requiresCaptcha(userEntity, trustScore, recentUserAttempts, now)
                    || holdCircuitBreakerService.requiresCaptcha(circuitState);
            if (turnstileVerificationService.isEnabled()
                    && captchaNeeded
                    && !turnstileVerificationService.verifyToken(captchaToken, clientIp)) {
                recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                        bookingId, "CAPTCHA_REQUIRED", "Thiếu hoặc sai mã xác minh Turnstile CAPTCHA", trustScore, now);
                throw new IllegalArgumentException("Vui lòng hoàn tất xác minh CAPTCHA trước khi giữ chỗ phòng.");
            }
        } else if (!isStaff) {
            User userEntity = (userId != null && !userId.isBlank())
                    ? userRepository.findById(userId).orElse(null)
                    : null;
            trustScore = userEntity != null ? trustScoreService.resolveAndRefreshTrustScore(userId) : 30;

            if (userEntity != null && userEntity.getHoldBannedUntil() != null
                    && userEntity.getHoldBannedUntil().isAfter(now)) {
                throw new IllegalArgumentException(
                        "Tài khoản của bạn đang bị tạm hạn chế đặt phòng do nhiều lần hết hạn giữ chỗ. Vui lòng thử lại sau.");
            }

            if (userId != null && !userId.isBlank()) {
                long activeNonGuaranteedCount = bookingRepository.findByUserIdAndStatus(userId, "Chờ check-in").stream()
                        .filter(this::isNonGuaranteedBooking)
                        .count();
                if (activeNonGuaranteedCount >= MAX_ACTIVE_NON_GUARANTEED_BOOKINGS_PER_USER) {
                    throw new IllegalArgumentException(
                            "Bạn đã có tối đa 2 đơn đặt phòng không cọc đang chờ check-in. Vui lòng hoàn tất hoặc chọn đặt cọc VietQR để đặt thêm.");
                }
            }

            boolean isNewAccount = userEntity == null
                    || userEntity.getCreatedAt() == null
                    || userEntity.getCreatedAt().isAfter(now.minus(24, ChronoUnit.HOURS));
            boolean captchaNeeded = trustScore < 30 || isNewAccount;
            if (turnstileVerificationService.isEnabled()
                    && captchaNeeded
                    && !turnstileVerificationService.verifyToken(captchaToken, clientIp)) {
                throw new IllegalArgumentException("Vui lòng hoàn tất xác minh CAPTCHA trước khi đặt phòng.");
            }
        }

        double serverTotalAmount = bookingCommandService.calculateServerTotalAmount(request, room, nights, isStaff);
        BookingPriorityQueueService.QueueDecision queueDecision = bookingPriorityQueueService.awaitTurn(
                room.getId(),
                checkInDate,
                checkOutDate,
                userId,
                serverTotalAmount,
                isStaff);
        if (!queueDecision.allowed()) {
            if (isVietQrHold) {
                recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                        bookingId, "QUEUE_PRIORITY_REJECTED", queueDecision.rejectionMessage(), trustScore, Instant.now());
            }
            var payload = roomAvailabilityService.buildConflictPayload(
                    room.getId(), checkInDate, checkOutDate, queueDecision.conflictDates());
            throw new BookingConflictException(queueDecision.rejectionMessage(), payload);
        }

        Instant sagaStartedAt = Instant.now();
        Instant holdExpiresAt = isVietQrHold ? sagaStartedAt.plusSeconds(effectiveHoldTtl) : null;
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
                .createdAt(sagaStartedAt)
                .updatedAt(sagaStartedAt)
                .build();
        saga = bookingSagaRepository.save(saga);

        // Acquire atomic room-night inventory locks for the requested stay range
        recordStep(saga, "LOCK_INVENTORY", "FORWARD", "STARTED",
                "Khóa từng đêm phòng [" + checkInDate + ", " + checkOutDate + ") với chế độ " + lockType);
        try {
            inventoryLockService.acquireRoomNights(
                    sagaId, bookingId, room.getId(), checkInDate, checkOutDate, lockType, holdExpiresAt, userId, clientIp);
            recordStep(saga, "LOCK_INVENTORY", "FORWARD", "COMPLETED",
                    "Đã khóa thành công " + nights + " đêm cho phòng " + room.getId());
        } catch (BookingConflictException ex) {
            if (isVietQrHold) {
                recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                        bookingId, "CONFLICT", ex.getMessage(), trustScore, Instant.now());
            }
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

        // Persist booking record and initialize payment, rolling back in reverse order on failure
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
                    isVietQrHold
                            ? "Đang chờ khách hàng thanh toán VietQR trong " + formatHoldDuration(effectiveHoldTtl)
                                    + " (hạn đến " + formatHotelDateTime(holdExpiresAt) + ")"
                            : "Hoàn tất khởi tạo thanh toán");
        } catch (Exception ex) {
            recordStep(saga, failingStep, "FORWARD", "FAILED", ex.getMessage());
            saga.setStatus("COMPENSATING");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);

            // Compensate completed saga steps in reverse order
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
            if (ex instanceof IllegalStateException ise) {
                throw new IllegalArgumentException(ise.getMessage(), ise);
            }
            if (ex instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Không thể hoàn tất đặt phòng", ex);
        }

        // Recompute today's room status and publish realtime booking events
        recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "STARTED", "Đồng bộ trạng thái phòng hôm nay");
        roomAvailabilityService.recomputeTodayRoomStatus(room.getId());
        recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "COMPLETED", "Đã đồng bộ trạng thái phòng hôm nay");

        String eventType = "Đang giữ chỗ".equals(savedBooking.getStatus()) ? "BOOKING_HELD" : "BOOKING_CREATED";
        broadcastBookingEvent(eventType, savedBooking);

        if (isVietQrHold) {
            recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                    savedBooking.getId(), "SUCCESS", "Giữ chỗ thành công (" + formatHoldDuration(effectiveHoldTtl) + ")", trustScore, Instant.now());
        }
        waitlistService.markConvertedIfPresent(room.getId(), checkInDate.toString(), checkOutDate.toString(), userId);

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

        boolean isStaff = isStaffBookingHandler(currentUser);
        if (!isStaff) {
            boolean isOwner = currentUser != null && ((currentUser.getId() != null && booking.getUserId() != null
                    && currentUser.getId().equals(booking.getUserId()))
                    || (booking.getUserId() == null && currentUser.getUsername() != null
                    && currentUser.getUsername().equalsIgnoreCase(booking.getUsername())));
            if (!isOwner) {
                throw new AccessDeniedException("Bạn không có quyền ghi nhận thanh toán cho đơn của khách hàng khác.");
            }
            int currentExtensions = booking.getHoldExtensionCount() != null ? booking.getHoldExtensionCount() : 0;
            if (currentExtensions >= 1) {
                throw new IllegalArgumentException(
                        "Đơn đặt phòng chỉ được xác nhận gia hạn giữ chỗ VietQR tối đa 1 lần. Vui lòng chờ nhân viên duyệt giao dịch.");
            }
            if (currentUser != null && currentUser.getId() != null) {
                userRepository.findById(currentUser.getId()).ifPresent(u -> {
                    int score = trustScoreService.resolveAndRefreshTrustScore(u.getId());
                    if (!trustScoreService.canSelfExtendHold(score)) {
                        throw new IllegalArgumentException(
                                "Điểm tin cậy tài khoản hiện tại (" + score + ") chưa đủ để tự gia hạn giữ chỗ (yêu cầu >= 40). Vui lòng chờ nhân viên duyệt giao dịch.");
                    }
                });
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

            String updateStatusStepName = isStaff
                    ? "UPDATE_BOOKING_STATUS"
                    : CUSTOMER_PENDING_VERIFICATION_STEP_NAME;
            if (isStaff) {
                recordStep(saga, "CONFIRM_LOCKS", "FORWARD", "STARTED",
                        "Chuyển toàn bộ room-night locks sang CONFIRMED");
                inventoryLockService.confirmRoomNights(bookingId);
                recordStep(saga, "CONFIRM_LOCKS", "FORWARD", "COMPLETED",
                        "Đã chốt các đêm phòng sang trạng thái CONFIRMED");

                recordStep(saga, updateStatusStepName, "FORWARD", "STARTED",
                        "Chuyển đơn đặt phòng sang trạng thái Chờ check-in");
                booking.setStatus("Chờ check-in");
                booking.setHoldExpiresAt(null);
            } else {
                Instant extendedExpiry = Instant.now().plus(PENDING_VERIFICATION_HOLD_HOURS, ChronoUnit.HOURS);
                recordStep(saga, "EXTEND_HOLD_LOCK", "FORWARD", "STARTED",
                        "Gia hạn giữ chỗ HOLD thêm " + PENDING_VERIFICATION_HOLD_HOURS + " giờ chờ nhân viên xác nhận giao dịch VietQR");
                inventoryLockService.extendHoldExpiry(bookingId, extendedExpiry);
                recordStep(saga, "EXTEND_HOLD_LOCK", "FORWARD", "COMPLETED",
                        "Đã gia hạn giữ chỗ HOLD thêm " + PENDING_VERIFICATION_HOLD_HOURS + " giờ đến " + formatHotelDateTime(extendedExpiry));

                recordStep(saga, updateStatusStepName, "FORWARD", "STARTED",
                        "Chuyển đơn đặt phòng sang trạng thái Chờ xác nhận thanh toán");
                int nextExtensions = (booking.getHoldExtensionCount() != null ? booking.getHoldExtensionCount() : 0) + 1;
                booking.setHoldExtensionCount(nextExtensions);
                booking.setStatus("Chờ xác nhận thanh toán");
                booking.setHoldExpiresAt(extendedExpiry);
            }
            Booking savedBooking = bookingRepository.save(booking);
            recordStep(saga, updateStatusStepName, "FORWARD", "COMPLETED",
                    "Đã cập nhật trạng thái đơn " + bookingId + " thành " + savedBooking.getStatus());

            recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "STARTED", "Đồng bộ trạng thái phòng hôm nay");
            roomAvailabilityService.recomputeTodayRoomStatus(savedBooking.getRoomId());
            recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "COMPLETED", "Đã đồng bộ trạng thái phòng hôm nay");

            broadcastBookingEvent("BOOKING_CREATED", savedBooking);
            broadcastTransactionCreated(savedTx);

            saga.setStatus("COMPLETED");
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);

            resolveAwaitingCreateBookingSagas(
                    bookingId,
                    "COMPLETED",
                    null,
                    "CONFIRM_PAYMENT",
                    "FORWARD",
                    "COMPLETED",
                    "Đã hoàn tất xác nhận thanh toán qua Saga " + saga.getId()
                            + " (trạng thái đơn: " + savedBooking.getStatus() + ")");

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
            if (ex instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Không thể xử lý xác nhận thanh toán", ex);
        }
    }

    public Booking cancelBookingWithSaga(String bookingId, String reason, boolean isExpired) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng với mã: " + bookingId));

        if ("Đã hủy".equals(booking.getStatus()) || "Hết hạn giữ chỗ".equals(booking.getStatus())) {
            inventoryLockService.releaseRoomNights(bookingId);
            roomAvailabilityService.recomputeTodayRoomStatus(booking.getRoomId());
            resolveAwaitingCreateBookingSagas(
                    bookingId,
                    "COMPENSATED",
                    reason,
                    "CANCEL_BOOKING_RECORD",
                    "COMPENSATE",
                    "COMPENSATED",
                    "Đơn đã ở trạng thái " + booking.getStatus()
                            + (reason != null && !reason.isBlank() ? ": " + reason : ""));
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

        resolveAwaitingCreateBookingSagas(
                bookingId,
                "COMPENSATED",
                reason,
                "CANCEL_BOOKING_RECORD",
                "COMPENSATE",
                "COMPENSATED",
                (isExpired ? "Hết hạn giữ chỗ qua Saga " : "Hủy đơn đặt phòng qua Saga ")
                        + saga.getId()
                        + (reason != null && !reason.isBlank() ? ": " + reason : ""));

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

        String currentStatus = booking.getStatus();
        if (status == null || status.isBlank()) {
            throw new IllegalArgumentException("Trạng thái đích không được để trống.");
        }
        if ("Đã hủy".equals(currentStatus)
                || "Hết hạn giữ chỗ".equals(currentStatus)
                || "Đã hoàn thành".equals(currentStatus)) {
            throw new IllegalStateException(
                    "Đơn đặt phòng đang ở trạng thái kết thúc '" + currentStatus + "', không thể chuyển sang '" + status + "'.");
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

            roomAvailabilityService.recomputeTodayRoomStatus(saved.getRoomId(), true);

            resolveAwaitingCreateBookingSagas(
                    bookingId,
                    "COMPLETED",
                    null,
                    "CONFIRM_PAYMENT",
                    "FORWARD",
                    "COMPLETED",
                    "Đơn đặt phòng đã check-in");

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

            resolveAwaitingCreateBookingSagas(
                    bookingId,
                    "COMPLETED",
                    null,
                    "CONFIRM_PAYMENT",
                    "FORWARD",
                    "COMPLETED",
                    "Đơn đặt phòng đã hoàn thành");

            broadcastBookingEvent("BOOKING_UPDATED", saved);
            return saved;
        }

        booking.setStatus(status);
        if (isStaff) {
            applyStaffPaymentFields(booking, total, paidAmount, remainingAmount);
        }
        Booking saved = bookingRepository.save(booking);
        if ("Chờ check-in".equals(status)) {
            resolveAwaitingCreateBookingSagas(
                    bookingId,
                    "COMPLETED",
                    null,
                    "CONFIRM_PAYMENT",
                    "FORWARD",
                    "COMPLETED",
                    "Đơn đặt phòng đã chuyển sang trạng thái Chờ check-in");
        }
        roomAvailabilityService.recomputeTodayRoomStatus(saved.getRoomId());
        broadcastBookingEvent("BOOKING_UPDATED", saved);
        return saved;
    }

    public Booking changeBookingRoomSaga(String bookingId, String targetRoomId) {
        if (targetRoomId == null || targetRoomId.isBlank()) {
            throw new IllegalArgumentException("Vui lòng chọn phòng mới cần chuyển.");
        }

        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng: " + bookingId));

        String status = booking.getStatus();
        if (!"Đang giữ chỗ".equals(status) && !"Chờ check-in".equals(status) && !"Đã check-in".equals(status)) {
            throw new IllegalArgumentException("Chỉ có thể đổi phòng cho đơn đang giữ chỗ, chờ check-in hoặc đã check-in.");
        }

        String oldRoomId = booking.getRoomId();
        String trimmedTargetId = targetRoomId.trim();
        if (trimmedTargetId.equals(oldRoomId)) {
            throw new IllegalArgumentException("Phòng mới trùng với phòng hiện tại.");
        }

        Room targetRoom = roomRepository.findById(trimmedTargetId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy phòng đích: " + trimmedTargetId));

        if ("Bảo trì".equals(targetRoom.getStatus())) {
            throw new IllegalArgumentException("Phòng " + trimmedTargetId + " đang bảo trì, không thể chuyển sang.");
        }

        if (booking.getGuestCount() != null && targetRoom.getMaxGuests() != null
                && booking.getGuestCount() > targetRoom.getMaxGuests()) {
            throw new IllegalArgumentException("Số lượng khách (" + booking.getGuestCount()
                    + ") vượt quá sức chứa tối đa của phòng " + trimmedTargetId
                    + " (" + targetRoom.getMaxGuests() + " khách).");
        }

        LocalDate checkIn = LocalDate.parse(booking.getCheckIn());
        LocalDate checkOut = LocalDate.parse(booking.getCheckOut());
        int nights = booking.getNights() != null && booking.getNights() > 0
                ? booking.getNights()
                : (int) Math.max(1, java.time.temporal.ChronoUnit.DAYS.between(checkIn, checkOut));

        String sagaId = generateUniqueId("SAGA-", bookingSagaRepository::existsById);
        Instant now = Instant.now();
        BookingSaga saga = BookingSaga.builder()
                .id(sagaId)
                .sagaType("CHANGE_ROOM")
                .bookingId(bookingId)
                .roomId(trimmedTargetId)
                .checkIn(booking.getCheckIn())
                .checkOut(booking.getCheckOut())
                .status("STARTED")
                .currentStep("ACQUIRE_NEW_ROOM_LOCKS")
                .steps(new ArrayList<>())
                .createdAt(now)
                .updatedAt(now)
                .build();
        bookingSagaRepository.save(saga);

        String lockType = "Đang giữ chỗ".equals(status) ? "HOLD" : "CONFIRMED";
        Instant holdExpiry = "HOLD".equals(lockType) ? booking.getHoldExpiresAt() : null;

        try {
            inventoryLockService.acquireRoomNights(
                    sagaId, bookingId, trimmedTargetId, checkIn, checkOut, lockType, holdExpiry);
            recordStep(saga, "ACQUIRE_NEW_ROOM_LOCKS", "FORWARD", "SUCCESS",
                    "Khóa lịch phòng mới " + trimmedTargetId + " (" + booking.getCheckIn() + " → " + booking.getCheckOut() + ")");
        } catch (RuntimeException ex) {
            recordStep(saga, "ACQUIRE_NEW_ROOM_LOCKS", "FORWARD", "FAILED", ex.getMessage());
            saga.setStatus("FAILED");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            throw ex;
        }

        if (oldRoomId != null && !oldRoomId.isBlank()) {
            inventoryLockService.releaseRoomNightsForRoom(bookingId, oldRoomId);
            recordStep(saga, "RELEASE_OLD_ROOM_LOCKS", "FORWARD", "SUCCESS",
                    "Nhả khóa lịch phòng cũ " + oldRoomId);
        }

        Room oldRoom = oldRoomId != null ? roomRepository.findById(oldRoomId).orElse(null) : null;
        double currentTotal = booking.getTotalAmount() != null ? booking.getTotalAmount() : 0.0;
        double paid = booking.getPaidAmount() != null ? booking.getPaidAmount() : 0.0;
        double oldRoomPrice = oldRoom != null && oldRoom.getPrice() != null ? oldRoom.getPrice() : 0.0;
        double newRoomPrice = targetRoom.getPrice() != null ? targetRoom.getPrice() : 0.0;
        double newTotal = oldRoom != null
                ? Math.max(0.0, currentTotal + (newRoomPrice - oldRoomPrice) * nights)
                : Math.max(0.0, newRoomPrice * nights);
        double newRemaining = Math.max(0.0, newTotal - paid);

        double newDepositAmount;
        if ("Đang giữ chỗ".equals(status)) {
            String plan = booking.getPaymentPlan();
            double oldDeposit = booking.getDepositAmount() != null ? Math.max(0.0, booking.getDepositAmount()) : 0.0;
            if (BookingCommandService.PLAN_PREPAID_100.equalsIgnoreCase(plan)) {
                newDepositAmount = newTotal;
            } else if (BookingCommandService.PLAN_DEPOSIT_50.equalsIgnoreCase(plan)) {
                newDepositAmount = Math.round(newTotal * 0.50);
            } else if (BookingCommandService.PLAN_PAY_AT_HOTEL.equalsIgnoreCase(plan)) {
                newDepositAmount = 0.0;
            } else if (oldDeposit > 0.0 && currentTotal > 0.0) {
                newDepositAmount = Math.min(newTotal, Math.round(newTotal * Math.min(1.0, oldDeposit / currentTotal)));
            } else {
                newDepositAmount = Math.min(newTotal, oldDeposit);
            }
        } else {
            double pendingTxAmount = paymentSagaService.sumPendingTransactionAmount(bookingId);
            if (pendingTxAmount > 0.0) {
                newDepositAmount = Math.min(newTotal, paid + pendingTxAmount);
            } else {
                newDepositAmount = paid;
                if (paid <= 0.0) {
                    booking.setDepositMethod(BookingCommandService.METHOD_PAY_AT_HOTEL);
                    booking.setPaymentPlan(BookingCommandService.PLAN_PAY_AT_HOTEL);
                    booking.setGuaranteeType(BookingCommandService.GUARANTEE_NON_GUARANTEED);
                }
            }
        }

        booking.setRoomId(targetRoom.getId());
        booking.setRoomName(targetRoom.getName());
        booking.setTotalAmount(newTotal);
        booking.setDepositAmount(newDepositAmount);
        booking.setRemainingAmount(newRemaining);
        Booking saved = bookingRepository.save(booking);
        recordStep(saga, "UPDATE_BOOKING_ROOM", "FORWARD", "SUCCESS",
                "Chuyển đơn " + bookingId + " từ phòng " + oldRoomId + " sang phòng " + trimmedTargetId);

        if ("Đã check-in".equals(status) && roomAvailabilityService.rangeIncludesToday(checkIn, checkOut)) {
            if (oldRoom != null) {
                oldRoom.setStatus("Đang dọn");
                oldRoom.setCurrentGuest(null);
                oldRoom.setUpdatedAt(Instant.now());
                broadcastRoomUpdated(roomRepository.save(oldRoom));
            }
            targetRoom.setStatus("Đang thuê");
            targetRoom.setCurrentGuest(saved.getCustomerName());
            targetRoom.setUpdatedAt(Instant.now());
            broadcastRoomUpdated(roomRepository.save(targetRoom));
        } else {
            if (oldRoomId != null) {
                roomAvailabilityService.recomputeTodayRoomStatus(oldRoomId);
                roomRepository.findById(oldRoomId).ifPresent(this::broadcastRoomUpdated);
            }
            roomAvailabilityService.recomputeTodayRoomStatus(trimmedTargetId);
            roomRepository.findById(trimmedTargetId).ifPresent(this::broadcastRoomUpdated);
        }

        recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "SUCCESS",
                "Đồng bộ trạng thái phòng " + oldRoomId + " và " + trimmedTargetId);
        saga.setStatus("COMPLETED");
        saga.setUpdatedAt(Instant.now());
        bookingSagaRepository.save(saga);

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

    private void resolveAwaitingCreateBookingSagas(
            String bookingId,
            String targetStatus,
            String failureReason,
            String stepName,
            String action,
            String stepStatus,
            String detail) {
        if (bookingId == null || bookingId.isBlank()) {
            return;
        }
        List<BookingSaga> bookingSagas = bookingSagaRepository.findByBookingIdOrderByCreatedAtDesc(bookingId);
        Instant now = Instant.now();
        for (BookingSaga origin : bookingSagas) {
            if ("CREATE_BOOKING".equals(origin.getSagaType()) && "AWAITING_PAYMENT".equals(origin.getStatus())) {
                if (origin.getSteps() == null) {
                    origin.setSteps(new ArrayList<>());
                }
                origin.getSteps().add(BookingSaga.SagaStepLog.builder()
                        .stepName(stepName)
                        .action(action)
                        .status(stepStatus)
                        .detail(detail)
                        .timestamp(now)
                        .build());
                origin.setCurrentStep(stepName);
                origin.setStatus(targetStatus);
                if (failureReason != null && !failureReason.isBlank()) {
                    origin.setFailureReason(failureReason);
                }
                origin.setUpdatedAt(now);
                bookingSagaRepository.save(origin);
            }
        }
    }

    private String formatHotelDateTime(Instant instant) {
        return instant == null ? "" : HOTEL_DATE_TIME_FORMATTER.format(instant);
    }

    private String formatHoldDuration(long ttlSeconds) {
        if (ttlSeconds >= 60 && ttlSeconds % 60 == 0) {
            return ttlSeconds + " giây (" + (ttlSeconds / 60) + " phút)";
        }
        if (ttlSeconds >= 60) {
            return ttlSeconds + " giây (" + (ttlSeconds / 60) + " phút " + (ttlSeconds % 60) + " giây)";
        }
        return ttlSeconds + " giây";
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

    private boolean isNonGuaranteedBooking(Booking booking) {
        if (booking == null) {
            return false;
        }
        if (BookingCommandService.GUARANTEE_NON_GUARANTEED.equalsIgnoreCase(booking.getGuaranteeType())) {
            return true;
        }
        if (BookingCommandService.GUARANTEE_GUARANTEED.equalsIgnoreCase(booking.getGuaranteeType())) {
            return false;
        }
        return booking.getDepositAmount() == null || booking.getDepositAmount() <= 0.0;
    }

    private void recordHoldAttempt(
            String userId,
            String ipAddress,
            String roomId,
            String checkIn,
            String checkOut,
            String bookingId,
            String outcome,
            String reason,
            int trustScore,
            Instant now) {
        try {
            HoldAttempt attempt = HoldAttempt.builder()
                    .id("HA-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase())
                    .userId(userId)
                    .ipAddress(ipAddress)
                    .roomId(roomId)
                    .checkIn(checkIn)
                    .checkOut(checkOut)
                    .bookingId(bookingId)
                    .outcome(outcome)
                    .reason(reason)
                    .trustScoreAtAttempt(trustScore)
                    .createdAt(now)
                    .build();
            holdAttemptRepository.save(attempt);
        } catch (Exception ex) {
            log.warn("Failed to record HoldAttempt for booking {}: {}", bookingId, ex.getMessage());
        }
    }
}
