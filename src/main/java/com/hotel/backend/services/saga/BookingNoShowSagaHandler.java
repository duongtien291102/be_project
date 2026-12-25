package com.hotel.backend.services.saga;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.CancellationPreviewDto;
import com.hotel.backend.dto.NoShowRequest;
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
import com.hotel.backend.services.TrustScoreService;
import com.hotel.backend.services.WaitlistService;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingNoShowSagaHandler {

    private final BookingRepository bookingRepository;
    private final BookingSagaRepository bookingSagaRepository;
    private final RoomRepository roomRepository;
    private final CancellationPolicyService cancellationPolicyService;
    private final RefundManagementService refundManagementService;
    private final PaymentSagaService paymentSagaService;
    private final InventoryLockService inventoryLockService;
    private final RoomAvailabilityService roomAvailabilityService;
    private final WaitlistService waitlistService;
    private final TrustScoreService trustScoreService;
    private final CustomerCrmService customerCrmService;
    private final SagaEventPublisher sagaEventPublisher;

    public Booking markNoShowSaga(String bookingId, NoShowRequest request, UserPrincipal actor) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng: " + bookingId));

        if (!"Chờ check-in".equals(booking.getStatus())) {
            throw new IllegalStateException(
                    "Chỉ có thể đánh dấu Không đến (No-Show) cho đơn đang ở trạng thái 'Chờ check-in' (hiện tại: '" + booking.getStatus() + "').");
        }

        Instant now = Instant.now();
        Room room = booking.getRoomId() != null ? roomRepository.findById(booking.getRoomId()).orElse(null) : null;
        CancellationPreviewDto preview = cancellationPolicyService.evaluateNoShow(booking, room);

        double paidAmount = preview.getPaidAmount();
        double penalty = preview.getPenaltyAmount();
        boolean overrideApplied = false;
        String overrideReason = null;

        boolean wantsOverride = request != null
                && (Boolean.TRUE.equals(request.getWaiveFee()) || request.getOverrideFeeAmount() != null);
        if (wantsOverride) {
            boolean canOverride = HotelDomainUtils.hasAnyAuthority(
                    actor, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "approve_refund");
            if (canOverride) {
                if (HotelDomainUtils.isBlank(request.getOverrideReason())) {
                    throw new IllegalArgumentException("Vui lòng nhập lý do điều chỉnh phí No-Show.");
                }
                if (Boolean.TRUE.equals(request.getWaiveFee())) {
                    penalty = 0.0;
                } else {
                    HotelDomainUtils.validateFiniteAmount(
                            request.getOverrideFeeAmount(), 0.0, paidAmount, "Phí no-show điều chỉnh");
                    penalty = request.getOverrideFeeAmount();
                }
                overrideApplied = true;
                overrideReason = request.getOverrideReason().trim();
            }
        }
        if (request != null) {
            HotelDomainUtils.validateBankDetails(
                    request.getBankName(), request.getBankAccountNo(), request.getBankAccountName(), true);
        }

        double refundable = Math.max(0.0, paidAmount - penalty);
        String note = request != null && !HotelDomainUtils.isBlank(request.getNote())
                ? request.getNote().trim()
                : "Khách không đến nhận phòng (No-Show)";

        String sagaId = HotelDomainUtils.generateUniqueId("SAGA-", bookingSagaRepository::existsById);
        BookingSaga saga = BookingSaga.builder()
                .id(sagaId)
                .sagaType("MARK_NO_SHOW")
                .bookingId(bookingId)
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
        sagaEventPublisher.recordStep(saga, "COMPENSATE_PAYMENT", "COMPENSATE", "COMPENSATED",
                "Đã hủy " + cancelledTxs + " giao dịch chờ xác nhận");

        RefundRequest createdRefund = null;
        if (refundable > 0.0) {
            try {
                createdRefund = refundManagementService.createRefundRequest(
                        booking,
                        "NO_SHOW",
                        preview.getPolicyCode(),
                        paidAmount,
                        penalty,
                        refundable,
                        overrideApplied,
                        overrideReason,
                        request != null ? request.getBankName() : null,
                        request != null ? request.getBankAccountNo() : null,
                        request != null ? request.getBankAccountName() : null,
                        note,
                        actor
                );
                sagaEventPublisher.recordStep(saga, "CREATE_REFUND_REQUEST", "FORWARD", "COMPLETED",
                        "Đã tạo yêu cầu hoàn phần dư " + HotelDomainUtils.formatVnd(refundable));
            } catch (Exception ex) {
                sagaEventPublisher.recordStep(saga, "CREATE_REFUND_REQUEST", "FORWARD", "FAILED", ex.getMessage());
                saga.setStatus("FAILED");
                saga.setFailureReason(ex.getMessage());
                saga.setUpdatedAt(Instant.now());
                bookingSagaRepository.save(saga);
                throw ex;
            }
        }

        booking.setStatus("Không đến");
        booking.setNoShowAt(now);
        booking.setCancelReason(note);
        booking.setHoldExpiresAt(null);
        booking.setCancellationFee(penalty);
        booking.setRefundAmount(refundable);
        booking.setRefundStatus(refundable > 0.0 ? RefundManagementService.STATUS_PENDING : "NONE");
        Booking saved;
        try {
            saved = bookingRepository.save(booking);
        } catch (Exception ex) {
            if (createdRefund != null) {
                refundManagementService.compensateRollbackRefundRequest(
                        createdRefund.getId(), "Rollback do lỗi cập nhật đơn khi đánh dấu No-Show");
                sagaEventPublisher.recordStep(saga, "CREATE_REFUND_REQUEST", "COMPENSATE", "COMPENSATED",
                        "Đã thu hồi yêu cầu hoàn tiền " + createdRefund.getId() + " do lỗi lưu trạng thái No-Show");
            }
            saga.setStatus("COMPENSATED");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            throw ex;
        }
        sagaEventPublisher.recordStep(saga, "MARK_NO_SHOW", "FORWARD", "COMPLETED",
                "Đánh dấu Không đến · Phí phạt: " + HotelDomainUtils.formatVnd(penalty)
                        + " · Hoàn: " + HotelDomainUtils.formatVnd(refundable));

        inventoryLockService.releaseRoomNights(bookingId);
        sagaEventPublisher.recordStep(saga, "RELEASE_LOCKS", "COMPENSATE", "COMPENSATED",
                "Đã giải phóng toàn bộ room-night locks của đơn " + bookingId);

        roomAvailabilityService.recomputeTodayRoomStatus(saved.getRoomId());
        notifyWaitlistQuietly(saved.getRoomId(), saved.getCheckIn(), saved.getCheckOut());

        if (!HotelDomainUtils.isBlank(saved.getUserId())) {
            try {
                trustScoreService.recordNoShowPenalty(saved.getUserId());
            } catch (Exception ex) {
                log.warn("Non-fatal trust score no-show penalty failure for user {}: {}", saved.getUserId(), ex.getMessage());
            }
        }
        try {
            customerCrmService.recordNoShowAndSync(saved);
        } catch (Exception ex) {
            log.warn("Non-fatal CRM no-show sync failure for booking {}: {}", saved.getId(), ex.getMessage());
        }

        sagaEventPublisher.broadcastBookingUpdated(saved);
        saga.setStatus("COMPLETED");
        saga.setUpdatedAt(Instant.now());
        bookingSagaRepository.save(saga);
        return saved;
    }

    public Booking reinstateNoShowSaga(String bookingId, UserPrincipal actor) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng: " + bookingId));

        if (!"Không đến".equals(booking.getStatus())) {
            throw new IllegalStateException(
                    "Chỉ có thể khôi phục đơn đang ở trạng thái 'Không đến' (hiện tại: '" + booking.getStatus() + "').");
        }

        Instant now = Instant.now();
        if (booking.getNoShowAt() != null
                && Duration.between(booking.getNoShowAt(), now).toHours() >= CancellationPolicyService.REINSTATE_WINDOW_HOURS) {
            throw new IllegalStateException(
                    "Đơn đã quá thời hạn khôi phục No-Show (" + CancellationPolicyService.REINSTATE_WINDOW_HOURS + " giờ). Vui lòng tạo đơn đặt phòng mới.");
        }

        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
        LocalDate checkIn = HotelDomainUtils.parseRequiredLocalDate(booking.getCheckIn(), "checkIn");
        LocalDate checkOut = HotelDomainUtils.parseRequiredLocalDate(booking.getCheckOut(), "checkOut");
        if (!checkOut.isAfter(today)) {
            throw new IllegalStateException("Đơn đặt phòng đã qua ngày trả phòng, không thể khôi phục.");
        }

        LocalDate lockFrom = checkIn.isBefore(today) ? today : checkIn;
        String sagaId = HotelDomainUtils.generateUniqueId("SAGA-", bookingSagaRepository::existsById);
        BookingSaga saga = BookingSaga.builder()
                .id(sagaId)
                .sagaType("REINSTATE_NO_SHOW")
                .bookingId(bookingId)
                .roomId(booking.getRoomId())
                .checkIn(lockFrom.toString())
                .checkOut(checkOut.toString())
                .status("STARTED")
                .currentStep("REACQUIRE_ROOM_LOCKS")
                .steps(new ArrayList<>())
                .createdAt(now)
                .updatedAt(now)
                .build();
        saga = bookingSagaRepository.save(saga);

        try {
            inventoryLockService.acquireRoomNights(
                    sagaId, bookingId, booking.getRoomId(), lockFrom, checkOut, "CONFIRMED", null);
            sagaEventPublisher.recordStep(saga, "REACQUIRE_ROOM_LOCKS", "FORWARD", "COMPLETED",
                    "Khóa lại lịch phòng " + booking.getRoomId() + " (" + lockFrom + " → " + checkOut + ")");
        } catch (RuntimeException ex) {
            sagaEventPublisher.recordStep(saga, "REACQUIRE_ROOM_LOCKS", "FORWARD", "FAILED", ex.getMessage());
            saga.setStatus("FAILED");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            throw ex;
        }

        int cancelledRefunds = refundManagementService.cancelOpenRefundsForBooking(
                bookingId, "Đã khôi phục đơn No-Show về trạng thái Chờ check-in");

        booking.setStatus("Chờ check-in");
        booking.setNoShowAt(null);
        booking.setCancelReason(null);
        booking.setCancellationFee(0.0);
        booking.setRefundAmount(0.0);
        booking.setRefundStatus("NONE");
        Booking saved = bookingRepository.save(booking);

        roomAvailabilityService.recomputeTodayRoomStatus(saved.getRoomId());
        sagaEventPublisher.recordStep(saga, "REINSTATE_BOOKING", "FORWARD", "COMPLETED",
                "Khôi phục đơn về 'Chờ check-in', đã hủy " + cancelledRefunds + " yêu cầu hoàn tiền đang mở");
        sagaEventPublisher.broadcastBookingUpdated(saved);

        saga.setStatus("COMPLETED");
        saga.setUpdatedAt(Instant.now());
        bookingSagaRepository.save(saga);
        return saved;
    }

    private void notifyWaitlistQuietly(String roomId, String checkIn, String checkOut) {
        try {
            waitlistService.notifyNextWaiter(roomId, checkIn, checkOut);
        } catch (Exception ex) {
            log.warn("Non-fatal waitlist notify failure after no-show room {}: {}", roomId, ex.getMessage());
        }
    }
}
