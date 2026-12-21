package com.hotel.backend.services.saga;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.BookingConflictPayload;
import com.hotel.backend.dto.CancelBookingRequest;
import com.hotel.backend.dto.NoShowRequest;
import com.hotel.backend.dto.RescheduleBookingRequest;
import com.hotel.backend.exception.BookingConflictException;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.services.CustomerCrmService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.services.WaitlistService;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingSagaOrchestrator {

    private final BookingRepository bookingRepository;
    private final BookingSagaRepository bookingSagaRepository;
    private final RoomAvailabilityService roomAvailabilityService;
    private final InventoryLockService inventoryLockService;
    private final BookingCommandService bookingCommandService;
    private final PaymentSagaService paymentSagaService;
    private final WaitlistService waitlistService;
    private final BookingPriorityQueueService bookingPriorityQueueService;
    private final BookingHoldPolicyService bookingHoldPolicyService;
    private final SagaEventPublisher sagaEventPublisher;
    private final BookingPaymentSagaHandler bookingPaymentSagaHandler;
    private final BookingModificationSagaHandler bookingModificationSagaHandler;
    private final BookingCancellationSagaHandler bookingCancellationSagaHandler;
    private final BookingRescheduleSagaHandler bookingRescheduleSagaHandler;
    private final BookingNoShowSagaHandler bookingNoShowSagaHandler;
    private final CustomerCrmService customerCrmService;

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
        String sagaId = HotelDomainUtils.generateUniqueId("SAGA-", bookingSagaRepository::existsById);
        String bookingId = (request.getId() == null || request.getId().isBlank() || bookingRepository.existsById(request.getId()))
                ? HotelDomainUtils.generateUniqueId("BK-", bookingRepository::existsById)
                : request.getId().trim();
        request.setId(bookingId);

        String userId = currentUser != null ? currentUser.getId() : null;
        Instant now = Instant.now();

        CustomerCrmService.LoyaltyPricingInfo loyaltyInfo;
        try {
            loyaltyInfo = customerCrmService.resolveLoyaltyForBooking(
                    !isStaff ? userId : request.getUserId(),
                    request.getCccd(),
                    request.getPhone());
        } catch (Exception ex) {
            log.warn("Could not resolve loyalty tier for booking {}: {}", bookingId, ex.getMessage());
            loyaltyInfo = CustomerCrmService.LoyaltyPricingInfo.defaultNew();
        }
        int loyaltyDiscountPercent = loyaltyInfo.discountPercent();

        boolean isVietQrHold = bookingCommandService.isVietQrHoldBooking(request, room, nights, isStaff, loyaltyDiscountPercent);
        String lockType = isVietQrHold ? "HOLD" : "CONFIRMED";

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

        BookingHoldPolicyService.HoldPolicyResult policy = bookingHoldPolicyService.evaluateCreateBookingPolicy(
                isVietQrHold, isStaff, userId, clientIp, captchaToken,
                room.getId(), checkInDate, checkOutDate, nights, bookingId, now);
        int trustScore = policy.trustScore();
        long effectiveHoldTtl = policy.effectiveHoldTtlSeconds();

        double serverTotalAmount = bookingCommandService.calculateServerTotalAmount(request, room, nights, isStaff, loyaltyDiscountPercent);
        BookingPriorityQueueService.QueueDecision queueDecision = bookingPriorityQueueService.awaitTurn(
                room.getId(),
                checkInDate,
                checkOutDate,
                userId,
                serverTotalAmount,
                isStaff);
        if (!queueDecision.allowed()) {
            if (isVietQrHold) {
                bookingHoldPolicyService.recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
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
        sagaEventPublisher.recordStep(saga, "LOCK_INVENTORY", "FORWARD", "STARTED",
                "Khóa từng đêm phòng [" + checkInDate + ", " + checkOutDate + ") với chế độ " + lockType);
        try {
            inventoryLockService.acquireRoomNights(
                    sagaId, bookingId, room.getId(), checkInDate, checkOutDate, lockType, holdExpiresAt, userId, clientIp);
            sagaEventPublisher.recordStep(saga, "LOCK_INVENTORY", "FORWARD", "COMPLETED",
                    "Đã khóa thành công " + nights + " đêm cho phòng " + room.getId());
        } catch (BookingConflictException ex) {
            if (isVietQrHold) {
                bookingHoldPolicyService.recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                        bookingId, "CONFLICT", ex.getMessage(), trustScore, Instant.now());
            }
            sagaEventPublisher.recordStep(saga, "LOCK_INVENTORY", "FORWARD", "FAILED", ex.getMessage());
            sagaEventPublisher.recordStep(saga, "LOCK_INVENTORY", "COMPENSATE", "COMPENSATED",
                    "Đã giải phóng toàn bộ lock tạm của đơn " + bookingId + " sau xung đột lịch");
            saga.setStatus("COMPENSATED");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            sagaEventPublisher.broadcastSagaCompensated(saga);
            throw ex;
        }

        // Persist booking record and initialize payment, rolling back in reverse order on failure
        Booking savedBooking = null;
        String failingStep = "CREATE_BOOKING";
        try {
            sagaEventPublisher.recordStep(saga, "CREATE_BOOKING", "FORWARD", "STARTED",
                    "Lưu thông tin đơn đặt phòng " + bookingId);
            savedBooking = bookingCommandService.createBookingRecord(
                    sagaId, trimmedIdempotencyKey, request, room, currentUser, isStaff, holdExpiresAt, loyaltyInfo);
            sagaEventPublisher.recordStep(saga, "CREATE_BOOKING", "FORWARD", "COMPLETED",
                    "Đã tạo đơn đặt phòng trạng thái: " + savedBooking.getStatus());

            failingStep = "INITIALIZE_PAYMENT";
            sagaEventPublisher.recordStep(saga, "INITIALIZE_PAYMENT", "FORWARD", "STARTED",
                    "Khởi tạo bước thanh toán (simulatePaymentFailure=" + simulatePaymentFailure + ")");
            paymentSagaService.initializePaymentStep(savedBooking, simulatePaymentFailure);
            sagaEventPublisher.recordStep(saga, "INITIALIZE_PAYMENT", "FORWARD", "COMPLETED",
                    isVietQrHold
                            ? "Đang chờ khách hàng thanh toán VietQR trong "
                                    + bookingHoldPolicyService.formatHoldDuration(effectiveHoldTtl)
                                    + " (hạn đến " + sagaEventPublisher.formatHotelDateTime(holdExpiresAt) + ")"
                            : "Hoàn tất khởi tạo thanh toán");
        } catch (Exception ex) {
            log.warn("Saga compensation triggered for booking {} (sagaId={}, failingStep={}): {}",
                    bookingId, sagaId, failingStep, ex.getMessage());
            sagaEventPublisher.recordStep(saga, failingStep, "FORWARD", "FAILED", ex.getMessage());
            saga.setStatus("COMPENSATING");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);

            // Compensate completed saga steps in reverse order
            int cancelledTxs = paymentSagaService.compensateCancelPendingTransactions(bookingId);
            sagaEventPublisher.recordStep(saga, "INITIALIZE_PAYMENT", "COMPENSATE", "COMPENSATED",
                    "Đã hủy " + cancelledTxs + " giao dịch chờ xử lý");

            if (savedBooking != null) {
                String guestCancelReason = "INITIALIZE_PAYMENT".equals(failingStep)
                        ? "Đơn đặt phòng đã được tự động hủy do không thể hoàn tất khởi tạo thanh toán."
                        : "Đơn đặt phòng đã được tự động hủy do phát sinh sự cố trong quá trình xử lý đặt phòng.";
                bookingCommandService.compensateCancelBooking(bookingId, "Đã hủy", guestCancelReason);
                sagaEventPublisher.recordStep(saga, "CREATE_BOOKING", "COMPENSATE", "COMPENSATED",
                        "Đã hủy đơn đặt phòng " + bookingId);
            }

            inventoryLockService.releaseRoomNights(bookingId);
            sagaEventPublisher.recordStep(saga, "LOCK_INVENTORY", "COMPENSATE", "COMPENSATED",
                    "Đã nhả toàn bộ room-night locks của đơn " + bookingId);

            roomAvailabilityService.recomputeTodayRoomStatus(room.getId());
            sagaEventPublisher.recordStep(saga, "SYNC_ROOM_STATUS", "COMPENSATE", "COMPENSATED",
                    "Đã đồng bộ lại trạng thái phòng hôm nay");

            saga.setStatus("COMPENSATED");
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            sagaEventPublisher.broadcastSagaCompensated(saga);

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
        sagaEventPublisher.recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "STARTED", "Đồng bộ trạng thái phòng hôm nay");
        roomAvailabilityService.recomputeTodayRoomStatus(room.getId());
        sagaEventPublisher.recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "COMPLETED", "Đã đồng bộ trạng thái phòng hôm nay");

        String eventType = "Đang giữ chỗ".equals(savedBooking.getStatus()) ? "BOOKING_HELD" : "BOOKING_CREATED";
        sagaEventPublisher.broadcastBookingEvent(eventType, savedBooking);

        try {
            customerCrmService.syncFromBooking(savedBooking);
        } catch (Exception ex) {
            log.warn("Non-fatal CRM sync failure after creating booking {}: {}", savedBooking.getId(), ex.getMessage());
        }

        if (isVietQrHold) {
            bookingHoldPolicyService.recordHoldAttempt(userId, clientIp, room.getId(), checkInDate.toString(), checkOutDate.toString(),
                    savedBooking.getId(), "SUCCESS",
                    "Giữ chỗ thành công (" + bookingHoldPolicyService.formatHoldDuration(effectiveHoldTtl) + ")",
                    trustScore, Instant.now());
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
        return bookingPaymentSagaHandler.confirmCustomerQrPaymentSaga(bookingId, txInput, currentUser);
    }

    public Booking cancelBookingWithSaga(String bookingId, String reason, boolean isExpired) {
        return bookingModificationSagaHandler.cancelBookingWithSaga(bookingId, reason, isExpired);
    }

    public Booking transitionBookingStatus(
            String bookingId,
            String status,
            Double paidAmount,
            Double remainingAmount,
            boolean isStaff) {
        return bookingModificationSagaHandler.transitionBookingStatus(
                bookingId, status, paidAmount, remainingAmount, isStaff);
    }

    public Booking changeBookingRoomSaga(String bookingId, String targetRoomId) {
        return bookingModificationSagaHandler.changeBookingRoomSaga(bookingId, targetRoomId);
    }

    public Booking cancelBookingWithPolicySaga(
            String bookingId,
            CancelBookingRequest request,
            UserPrincipal actor,
            boolean isStaff) {
        return bookingCancellationSagaHandler.cancelBookingWithPolicySaga(bookingId, request, actor, isStaff);
    }

    public Booking rescheduleBookingSaga(
            String bookingId,
            RescheduleBookingRequest request,
            UserPrincipal actor,
            boolean isStaff) {
        return bookingRescheduleSagaHandler.rescheduleBookingSaga(bookingId, request, actor, isStaff);
    }

    public Booking markNoShowSaga(String bookingId, NoShowRequest request, UserPrincipal actor) {
        return bookingNoShowSagaHandler.markNoShowSaga(bookingId, request, actor);
    }

    public Booking reinstateNoShowSaga(String bookingId, UserPrincipal actor) {
        return bookingNoShowSagaHandler.reinstateNoShowSaga(bookingId, actor);
    }
}
