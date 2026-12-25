package com.hotel.backend.services.saga;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.CancelBookingRequest;
import com.hotel.backend.dto.CancellationPreviewDto;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.RefundRequest;
import com.hotel.backend.models.Room;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.services.CancellationPolicyService;
import com.hotel.backend.services.CustomerCrmService;
import com.hotel.backend.services.RefundManagementService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.services.WaitlistService;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingCancellationSagaHandler {

    private static final Set<String> TERMINAL_STATUSES = Set.of(
            "Đã hủy", "Hết hạn giữ chỗ", "Đã hoàn thành", "Không đến"
    );

    private final BookingRepository bookingRepository;
    private final BookingSagaRepository bookingSagaRepository;
    private final RoomRepository roomRepository;
    private final CancellationPolicyService cancellationPolicyService;
    private final RefundManagementService refundManagementService;
    private final PaymentSagaService paymentSagaService;
    private final InventoryLockService inventoryLockService;
    private final RoomAvailabilityService roomAvailabilityService;
    private final WaitlistService waitlistService;
    private final CustomerCrmService customerCrmService;
    private final SagaEventPublisher sagaEventPublisher;

    public Booking cancelBookingWithPolicySaga(
            String bookingId,
            CancelBookingRequest request,
            UserPrincipal actor,
            boolean isStaff) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng với mã: " + bookingId));

        String currentStatus = booking.getStatus();
        if ("Đã hủy".equals(currentStatus) && booking.getCancelledAt() != null) {
            inventoryLockService.releaseRoomNights(bookingId);
            roomAvailabilityService.recomputeTodayRoomStatus(booking.getRoomId());
            return booking;
        }
        if (TERMINAL_STATUSES.contains(currentStatus)) {
            throw new IllegalStateException(
                    "Đơn đặt phòng đang ở trạng thái kết thúc '" + currentStatus + "', không thể hủy.");
        }
        if (!isStaff
                && !"Đang giữ chỗ".equals(currentStatus)
                && !"Chờ xác nhận thanh toán".equals(currentStatus)
                && !"Chờ check-in".equals(currentStatus)) {
            throw new IllegalStateException(
                    "Khách hàng chỉ có thể hủy đơn khi đang giữ chỗ, chờ xác nhận thanh toán hoặc chờ check-in.");
        }

        Instant now = Instant.now();
        Room room = booking.getRoomId() != null ? roomRepository.findById(booking.getRoomId()).orElse(null) : null;
        CancellationPreviewDto preview = cancellationPolicyService.evaluateCancellation(booking, room, now);

        double paidAmount = preview.getPaidAmount();
        double penalty = preview.getPenaltyAmount();
        boolean overrideApplied = false;
        String overrideReason = null;

        boolean wantsOverride = request != null
                && (Boolean.TRUE.equals(request.getWaiveFee()) || request.getOverrideFeeAmount() != null);
        if (wantsOverride && isStaff) {
            boolean canOverride = HotelDomainUtils.hasAnyAuthority(
                    actor, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "approve_refund");
            if (canOverride) {
                if (HotelDomainUtils.isBlank(request.getOverrideReason())) {
                    throw new IllegalArgumentException("Vui lòng nhập lý do miễn/điều chỉnh phí hủy đơn.");
                }
                if (Boolean.TRUE.equals(request.getWaiveFee())) {
                    penalty = 0.0;
                } else {
                    HotelDomainUtils.validateFiniteAmount(
                            request.getOverrideFeeAmount(), 0.0, paidAmount, "Phí hủy điều chỉnh");
                    penalty = request.getOverrideFeeAmount();
                }
                overrideApplied = true;
                overrideReason = request.getOverrideReason().trim();
            }
        }

        double refundable = Math.max(0.0, paidAmount - penalty);
        String resolution = request != null && !HotelDomainUtils.isBlank(request.getResolution())
                ? request.getResolution().trim().toUpperCase()
                : "REFUND";
        if (!"REFUND".equals(resolution) && !"KEEP_CREDIT".equals(resolution)) {
            throw new IllegalArgumentException("Phương thức xử lý tiền hủy không hợp lệ (chấp nhận: REFUND hoặc KEEP_CREDIT).");
        }
        if (request != null && "REFUND".equals(resolution)) {
            HotelDomainUtils.validateBankDetails(
                    request.getBankName(), request.getBankAccountNo(), request.getBankAccountName(), false);
        }
        String cancelReason = request != null && !HotelDomainUtils.isBlank(request.getReason())
                ? request.getReason().trim()
                : "Hủy đơn đặt phòng theo chính sách " + preview.getPolicyCode();

        String sagaId = HotelDomainUtils.generateUniqueId("SAGA-", bookingSagaRepository::existsById);
        BookingSaga saga = BookingSaga.builder()
                .id(sagaId)
                .sagaType("CANCEL_BOOKING")
                .bookingId(booking.getId())
                .roomId(booking.getRoomId())
                .checkIn(booking.getCheckIn())
                .checkOut(booking.getCheckOut())
                .status("STARTED")
                .currentStep("EVALUATE_POLICY")
                .steps(new ArrayList<>())
                .createdAt(now)
                .updatedAt(now)
                .build();
        saga = bookingSagaRepository.save(saga);
        sagaEventPublisher.recordStep(saga, "EVALUATE_POLICY", "FORWARD", "COMPLETED",
                "Chính sách " + preview.getPolicyCode()
                        + " · Đã thu: " + HotelDomainUtils.formatVnd(paidAmount)
                        + " · Phí hủy: " + HotelDomainUtils.formatVnd(penalty)
                        + " · Hoàn: " + HotelDomainUtils.formatVnd(refundable)
                        + (overrideApplied ? " (Override: " + overrideReason + ")" : ""));

        var preparedRefund = refundManagementService.findPreparedCancellationRefund(bookingId).orElse(null);
        if (preparedRefund == null && refundable > 0.0 && !"KEEP_CREDIT".equals(resolution)) {
            try {
                preparedRefund = refundManagementService.createRefundRequest(
                        booking,
                        "CANCELLATION",
                        preview.getPolicyCode(),
                        paidAmount,
                        penalty,
                        refundable,
                        overrideApplied,
                        overrideReason,
                        request != null ? request.getBankName() : null,
                        request != null ? request.getBankAccountNo() : null,
                        request != null ? request.getBankAccountName() : null,
                        cancelReason,
                        actor
                );
                sagaEventPublisher.recordStep(saga, "CREATE_REFUND_REQUEST", "FORWARD", "COMPLETED",
                        "Đã tạo yêu cầu hoàn tiền " + HotelDomainUtils.formatVnd(refundable) + " chờ duyệt");
            } catch (Exception ex) {
                sagaEventPublisher.recordStep(saga, "CREATE_REFUND_REQUEST", "FORWARD", "FAILED", ex.getMessage());
                saga.setStatus("FAILED");
                saga.setFailureReason(ex.getMessage());
                saga.setUpdatedAt(Instant.now());
                bookingSagaRepository.save(saga);
                throw ex;
            }
        }

        if (preparedRefund != null) {
            penalty = preparedRefund.getPenaltyAmount();
            refundable = preparedRefund.getRefundableAmount();
            cancelReason = preparedRefund.getRequestNote();
            resolution = "REFUND";
        }

        int cancelledTxs = paymentSagaService.compensateCancelPendingTransactions(bookingId);
        sagaEventPublisher.recordStep(saga, "COMPENSATE_PAYMENT", "COMPENSATE", "COMPENSATED",
                "Đã hủy " + cancelledTxs + " giao dịch chờ xác nhận");

        RefundRequest createdRefund = preparedRefund;

        booking.setStatus("Đã hủy");
        booking.setCancelReason(cancelReason);
        booking.setCancelledAt(now);
        booking.setHoldExpiresAt(null);
        booking.setCancellationFee(penalty);
        booking.setRefundAmount(refundable);

        if (refundable > 0.0) {
            if ("KEEP_CREDIT".equals(resolution)) {
                double currentCredit = booking.getCreditBalance() != null ? Math.max(0.0, booking.getCreditBalance()) : 0.0;
                booking.setCreditBalance(currentCredit + refundable);
                booking.setRefundStatus("CREDIT_HELD");
            } else {
                booking.setRefundStatus(RefundManagementService.STATUS_PENDING);
            }
        } else {
            booking.setRefundStatus("NONE");
        }
        Booking saved;
        try {
            saved = bookingRepository.save(booking);
        } catch (Exception ex) {
            if (createdRefund != null) {
                refundManagementService.compensateRollbackRefundRequest(
                        createdRefund.getId(), "Rollback do lỗi cập nhật đơn khi hủy");
                sagaEventPublisher.recordStep(saga, "CREATE_REFUND_REQUEST", "COMPENSATE", "COMPENSATED",
                        "Đã thu hồi yêu cầu hoàn tiền " + createdRefund.getId() + " do lỗi lưu trạng thái hủy đơn");
            }
            saga.setStatus("COMPENSATED");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            throw ex;
        }
        sagaEventPublisher.recordStep(saga, "CANCEL_BOOKING_RECORD", "COMPENSATE", "COMPENSATED",
                "Chuyển đơn sang 'Đã hủy' (refundStatus=" + saved.getRefundStatus() + ")");

        inventoryLockService.releaseRoomNights(bookingId);
        sagaEventPublisher.recordStep(saga, "RELEASE_LOCKS", "COMPENSATE", "COMPENSATED",
                "Đã giải phóng toàn bộ room-night locks của đơn " + bookingId);

        roomAvailabilityService.recomputeTodayRoomStatus(saved.getRoomId());
        sagaEventPublisher.recordStep(saga, "SYNC_ROOM_STATUS", "COMPENSATE", "COMPENSATED",
                "Đã đồng bộ lại trạng thái phòng hôm nay");

        notifyWaitlistQuietly(saved.getRoomId(), saved.getCheckIn(), saved.getCheckOut());
        syncCustomerQuietly(saved);
        sagaEventPublisher.broadcastBookingUpdated(saved);

        saga.setStatus("COMPENSATED");
        saga.setFailureReason(cancelReason);
        saga.setUpdatedAt(Instant.now());
        bookingSagaRepository.save(saga);

        sagaEventPublisher.resolveAwaitingCreateBookingSagas(
                bookingId,
                "COMPENSATED",
                cancelReason,
                "CANCEL_BOOKING_RECORD",
                "COMPENSATE",
                "COMPENSATED",
                "Hủy đơn đặt phòng theo chính sách qua Saga " + saga.getId() + ": " + cancelReason);

        return saved;
    }

    private void notifyWaitlistQuietly(String roomId, String checkIn, String checkOut) {
        try {
            waitlistService.notifyNextWaiter(roomId, checkIn, checkOut);
        } catch (Exception ex) {
            log.warn("Non-fatal waitlist notify failure for room {}: {}", roomId, ex.getMessage());
        }
    }

    private void syncCustomerQuietly(Booking booking) {
        try {
            var cp = customerCrmService.syncFromBooking(booking);
            if (cp != null) {
                customerCrmService.broadcastCustomerUpdated(cp);
            }
        } catch (Exception ex) {
            log.warn("Non-fatal CRM sync failure for booking {}: {}", booking.getId(), ex.getMessage());
        }
    }
}
