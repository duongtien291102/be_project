package com.hotel.backend.services.saga;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.services.TrustScoreService;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class BookingPaymentSagaHandler {

    private static final long PENDING_VERIFICATION_HOLD_HOURS = 24L;
    private static final String CUSTOMER_PENDING_VERIFICATION_STEP_NAME =
            "Cập nhật trạng thái đơn sang Chờ xác nhận thanh toán";

    private final BookingRepository bookingRepository;
    private final BookingSagaRepository bookingSagaRepository;
    private final UserRepository userRepository;
    private final RoomAvailabilityService roomAvailabilityService;
    private final InventoryLockService inventoryLockService;
    private final PaymentSagaService paymentSagaService;
    private final TrustScoreService trustScoreService;
    private final SagaEventPublisher sagaEventPublisher;
    private final BookingModificationSagaHandler bookingModificationSagaHandler;

    public Map<String, Object> confirmCustomerQrPaymentSaga(
            String bookingId,
            Transaction txInput,
            UserPrincipal currentUser) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng với mã: " + bookingId));

        boolean isStaff = HotelDomainUtils.isStaffBookingHandler(currentUser);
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
            bookingModificationSagaHandler.cancelBookingWithSaga(
                    bookingId, "Hết thời gian giữ chỗ thanh toán VietQR", true);
            throw new IllegalArgumentException(
                    "Đã hết thời gian giữ chỗ VietQR. Đơn đặt phòng đã bị hủy tự động, vui lòng đặt lại.");
        }

        String sagaId = HotelDomainUtils.generateUniqueId("SAGA-", bookingSagaRepository::existsById);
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
            sagaEventPublisher.recordStep(saga, "VALIDATE_HOLD", "FORWARD", "FAILED", msg);
            bookingModificationSagaHandler.cancelBookingWithSaga(bookingId, msg, true);
            saga.setStatus("COMPENSATED");
            saga.setFailureReason(msg);
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            throw new IllegalArgumentException(msg);
        }

        try {
            sagaEventPublisher.recordStep(saga, "CONFIRM_PAYMENT_TX", "FORWARD", "STARTED",
                    "Ghi nhận giao dịch VietQR chờ xác nhận cho đơn " + bookingId);
            Transaction savedTx = paymentSagaService.confirmCustomerQrPayment(booking, txInput, currentUser);
            sagaEventPublisher.recordStep(saga, "CONFIRM_PAYMENT_TX", "FORWARD", "COMPLETED",
                    "Đã tạo giao dịch " + savedTx.getId());

            String updateStatusStepName = isStaff
                    ? "UPDATE_BOOKING_STATUS"
                    : CUSTOMER_PENDING_VERIFICATION_STEP_NAME;
            if (isStaff) {
                sagaEventPublisher.recordStep(saga, "CONFIRM_LOCKS", "FORWARD", "STARTED",
                        "Chuyển toàn bộ room-night locks sang CONFIRMED");
                inventoryLockService.confirmRoomNights(bookingId);
                sagaEventPublisher.recordStep(saga, "CONFIRM_LOCKS", "FORWARD", "COMPLETED",
                        "Đã chốt các đêm phòng sang trạng thái CONFIRMED");

                sagaEventPublisher.recordStep(saga, updateStatusStepName, "FORWARD", "STARTED",
                        "Chuyển đơn đặt phòng sang trạng thái Chờ check-in");
                booking.setStatus("Chờ check-in");
                booking.setHoldExpiresAt(null);
            } else {
                Instant extendedExpiry = Instant.now().plus(PENDING_VERIFICATION_HOLD_HOURS, ChronoUnit.HOURS);
                sagaEventPublisher.recordStep(saga, "EXTEND_HOLD_LOCK", "FORWARD", "STARTED",
                        "Gia hạn giữ chỗ HOLD thêm " + PENDING_VERIFICATION_HOLD_HOURS + " giờ chờ nhân viên xác nhận giao dịch VietQR");
                inventoryLockService.extendHoldExpiry(bookingId, extendedExpiry);
                sagaEventPublisher.recordStep(saga, "EXTEND_HOLD_LOCK", "FORWARD", "COMPLETED",
                        "Đã gia hạn giữ chỗ HOLD thêm " + PENDING_VERIFICATION_HOLD_HOURS + " giờ đến "
                                + sagaEventPublisher.formatHotelDateTime(extendedExpiry));

                sagaEventPublisher.recordStep(saga, updateStatusStepName, "FORWARD", "STARTED",
                        "Chuyển đơn đặt phòng sang trạng thái Chờ xác nhận thanh toán");
                int nextExtensions = (booking.getHoldExtensionCount() != null ? booking.getHoldExtensionCount() : 0) + 1;
                booking.setHoldExtensionCount(nextExtensions);
                booking.setStatus("Chờ xác nhận thanh toán");
                booking.setHoldExpiresAt(extendedExpiry);
            }
            Booking savedBooking = bookingRepository.save(booking);
            sagaEventPublisher.recordStep(saga, updateStatusStepName, "FORWARD", "COMPLETED",
                    "Đã cập nhật trạng thái đơn " + bookingId + " thành " + savedBooking.getStatus());

            sagaEventPublisher.recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "STARTED", "Đồng bộ trạng thái phòng hôm nay");
            roomAvailabilityService.recomputeTodayRoomStatus(savedBooking.getRoomId());
            sagaEventPublisher.recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "COMPLETED", "Đã đồng bộ trạng thái phòng hôm nay");

            sagaEventPublisher.broadcastBookingCreated(savedBooking);
            sagaEventPublisher.broadcastTransactionCreated(savedTx);

            saga.setStatus("COMPLETED");
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);

            sagaEventPublisher.resolveAwaitingSagasCompleted(
                    bookingId,
                    "Đã hoàn tất xác nhận thanh toán qua Saga " + saga.getId()
                            + " (trạng thái đơn: " + savedBooking.getStatus() + ")");

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("booking", savedBooking);
            result.put("transaction", savedTx);
            return result;
        } catch (Exception ex) {
            sagaEventPublisher.recordStep(saga, "CONFIRM_PAYMENT", "FORWARD", "FAILED", ex.getMessage());
            int cancelledTxs = paymentSagaService.compensateCancelPendingTransactions(bookingId);
            sagaEventPublisher.recordStep(saga, "CONFIRM_PAYMENT", "COMPENSATE", "COMPENSATED",
                    "Đã hủy " + cancelledTxs + " giao dịch chờ xác nhận do lỗi xác nhận thanh toán");
            saga.setStatus("COMPENSATED");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            sagaEventPublisher.broadcastSagaCompensated(saga);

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

    public static void applyStaffPaymentFields(Booking booking, double total, Double paidAmount, Double remainingAmount) {
        if (paidAmount != null) {
            double clampedPaid = Math.min(Math.max(0.0, paidAmount), total);
            booking.setPaidAmount(clampedPaid);
            booking.setRemainingAmount(Math.max(0.0, total - clampedPaid));
        } else if (remainingAmount != null) {
            booking.setRemainingAmount(Math.max(0.0, Math.min(remainingAmount, total)));
        }
    }
}
