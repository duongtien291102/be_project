package com.hotel.backend.controllers;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.dto.BookingStatusUpdateRequest;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.services.AuditLogService;
import com.hotel.backend.services.BookingQueryService;
import com.hotel.backend.services.RealtimeNotificationService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.services.TransactionManagementService;
import com.hotel.backend.services.saga.BookingSagaOrchestrator;
import com.hotel.backend.services.saga.InventoryLockService;
import com.hotel.backend.utils.HotelDomainUtils;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/public")
@RequiredArgsConstructor
public class BookingPublicController {

    private static final String STATUS_HOLD = "Đang giữ chỗ";
    private static final String STATUS_PENDING_PAYMENT = "Chờ xác nhận thanh toán";
    private static final String STATUS_PENDING_CHECKIN = "Chờ check-in";
    private static final String STATUS_CHECKED_IN = "Đã check-in";
    private static final String STATUS_COMPLETED = "Đã hoàn thành";
    private static final String STATUS_CANCELLED = "Đã hủy";
    private static final String STATUS_EXPIRED = "Hết hạn giữ chỗ";
    private static final String STATUS_NO_SHOW = "Không đến";

    private static final java.util.Set<String> VALID_BOOKING_STATUSES = java.util.Set.of(
            STATUS_HOLD, STATUS_PENDING_PAYMENT, STATUS_PENDING_CHECKIN, STATUS_CHECKED_IN,
            STATUS_COMPLETED, STATUS_CANCELLED, STATUS_EXPIRED, STATUS_NO_SHOW
    );

    private final BookingRepository bookingRepository;
    private final BookingQueryService bookingQueryService;
    private final BookingSagaOrchestrator bookingSagaOrchestrator;
    private final InventoryLockService inventoryLockService;
    private final RoomAvailabilityService roomAvailabilityService;
    private final TransactionManagementService transactionManagementService;
    private final RealtimeNotificationService realtimeNotificationService;
    private final AuditLogService auditLogService;

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/bookings")
    public ResponseEntity<ApiResponse<List<Booking>>> getBookings(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        return ResponseEntity.ok(ApiResponse.ok(bookingQueryService.getBookings(page, size, currentUser)));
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
        boolean isStaff = HotelDomainUtils.isStaffBookingHandler(currentUser);
        if (isStaff && !HotelDomainUtils.hasAnyAuthority(
                currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "create_booking")) {
            throw new AccessDeniedException(
                    "Bạn không có quyền tạo đơn đặt phòng trực tiếp (yêu cầu quyền create_booking).");
        }
        boolean effectiveSimulateFailure = simulatePaymentFailure
                && HotelDomainUtils.hasAnyAuthority(currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN");
        String clientIp = httpRequest != null ? httpRequest.getRemoteAddr() : null;
        boolean isReplay = !HotelDomainUtils.isBlank(idempotencyKey)
                && bookingRepository.findByIdempotencyKey(idempotencyKey.trim()).isPresent();

        Booking saved = bookingSagaOrchestrator.createBookingWithSaga(
                booking, currentUser, isStaff, idempotencyKey, effectiveSimulateFailure, clientIp, captchaToken);
        if (!isReplay) {
            auditLogService.log(
                    "CREATE_BOOKING",
                    "BOOKING",
                    saved.getId(),
                    "Tạo đơn đặt phòng " + saved.getId()
                            + " · Phòng " + saved.getRoomId()
                            + " (" + saved.getCheckIn() + " → " + saved.getCheckOut() + ")"
                            + " · Khách: " + saved.getCustomerName()
                            + " · Tổng: " + HotelDomainUtils.formatVnd(saved.getTotalAmount())
                            + " [" + saved.getStatus() + "]"
            );
        }
        return ResponseEntity.ok(ApiResponse.ok(buildCreateBookingMessage(saved), saved));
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
            @Valid @RequestBody(required = false) BookingStatusUpdateRequest body,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        return bookingRepository.findById(id).map(booking -> {
            if (HotelDomainUtils.isBlank(status)) {
                throw new IllegalArgumentException("Trạng thái đích không được để trống.");
            }
            if (!VALID_BOOKING_STATUSES.contains(status.trim())) {
                throw new IllegalArgumentException("Trạng thái đơn đặt phòng không hợp lệ: " + status);
            }
            String normalizedStatus = status.trim();
            boolean isStaff = HotelDomainUtils.isStaffBookingHandler(currentUser);
            authorizeStatusChange(booking, normalizedStatus, isStaff, currentUser);
            String currentStatus = booking.getStatus();
            validateStatusTransition(currentStatus, normalizedStatus, isStaff);

            Double effectiveMinibar = minibar != null ? minibar : (body != null ? body.getMinibar() : null);
            validateMinibar(effectiveMinibar, isStaff);

            Booking updated = STATUS_CANCELLED.equals(normalizedStatus)
                    ? bookingSagaOrchestrator.cancelBookingWithPolicySaga(id, null, currentUser, isStaff)
                    : applyStatusUpdate(booking, id, normalizedStatus, effectiveMinibar, isStaff);
            String minibarSuffix = (effectiveMinibar != null && effectiveMinibar > 0)
                    ? " · Minibar: " + HotelDomainUtils.formatVnd(effectiveMinibar)
                    : "";
            auditLogService.log(
                    "UPDATE_BOOKING_STATUS",
                    "BOOKING",
                    id,
                    "Đổi trạng thái đơn " + id + " (Phòng " + booking.getRoomId() + "): "
                            + currentStatus + " → " + normalizedStatus + minibarSuffix
            );
            return ResponseEntity.ok(ApiResponse.ok("Cập nhật trạng thái thành công", updated));
        }).orElse(ResponseEntity.notFound().build());
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'room_checkin_checkout')")
    @PutMapping("/bookings/{id}/change-room")
    public ResponseEntity<ApiResponse<Booking>> changeBookingRoom(
            @PathVariable String id,
            @RequestParam String targetRoomId) {
        String oldRoomId = bookingRepository.findById(id).map(Booking::getRoomId).orElse(null);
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
        Booking existing = bookingRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng cần xóa."));
        if (!STATUS_CANCELLED.equals(existing.getStatus()) && !STATUS_EXPIRED.equals(existing.getStatus())) {
            throw new IllegalStateException("Chỉ có thể xóa đơn đã hủy hoặc hết hạn giữ chỗ.");
        }
        if ((existing.getPaidAmount() != null && existing.getPaidAmount() > 0)
                || (existing.getRefundAmount() != null && existing.getRefundAmount() > 0)
                || transactionManagementService.calculateConfirmedTransactionsPaid(id) > 0) {
            throw new IllegalStateException("Không thể xóa đơn có lịch sử thanh toán hoặc hoàn tiền.");
        }
        String roomId = existing.getRoomId();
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
        auditLogService.log(
                "DELETE_BOOKING",
                "BOOKING",
                id,
                "Xóa đơn đặt phòng " + id + (roomId != null ? " (Phòng " + roomId + ")" : "")
        );
        return ResponseEntity.ok(ApiResponse.ok("Đã xóa đơn đặt phòng", null));
    }

    private void authorizeStatusChange(Booking booking, String target, boolean isStaff, UserPrincipal actor) {
        if (!isStaff) {
            if (!HotelDomainUtils.isBookingOwnedBy(booking, actor)) {
                throw new AccessDeniedException("Bạn không có quyền thao tác trên đơn đặt phòng của khách hàng khác.");
            }
            if (!STATUS_CANCELLED.equals(target)) {
                throw new AccessDeniedException("Khách hàng chỉ có thể tự hủy đơn đặt phòng của mình.");
            }
            return;
        }
        if (STATUS_CANCELLED.equals(target)) {
            if (!HotelDomainUtils.hasAnyAuthority(actor, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "cancel_booking")) {
                throw new AccessDeniedException("Bạn không có quyền hủy đơn đặt phòng.");
            }
        } else if (STATUS_CHECKED_IN.equals(target) || STATUS_COMPLETED.equals(target)) {
            if (!HotelDomainUtils.hasAnyAuthority(actor, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "room_checkin_checkout")) {
                throw new AccessDeniedException("Bạn không có quyền check-in / trả phòng.");
            }
        } else if (!HotelDomainUtils.hasAnyAuthority(actor, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "room_checkin_checkout")) {
            throw new AccessDeniedException("Bạn không có quyền cập nhật trạng thái đơn đặt phòng.");
        }
    }

    private void validateStatusTransition(String current, String target, boolean isStaff) {
        if (STATUS_CANCELLED.equals(current)
                || STATUS_EXPIRED.equals(current)
                || STATUS_COMPLETED.equals(current)
                || STATUS_NO_SHOW.equals(current)) {
            throw new IllegalStateException(
                    "Đơn đặt phòng đang ở trạng thái kết thúc '" + current + "', không thể chuyển sang '" + target + "'.");
        }
        if (!isStaff
                && !STATUS_HOLD.equals(current)
                && !STATUS_PENDING_PAYMENT.equals(current)
                && !STATUS_PENDING_CHECKIN.equals(current)) {
            throw new IllegalStateException(
                    "Chỉ có thể hủy đơn khi đang giữ chỗ, chờ xác nhận thanh toán hoặc chờ check-in (hiện tại: '" + current + "').");
        }
        if (STATUS_COMPLETED.equals(target) && !STATUS_CHECKED_IN.equals(current)) {
            throw new IllegalStateException(
                    "Chỉ có thể hoàn thành (check-out) đơn đang ở trạng thái 'Đã check-in' (hiện tại: '" + current + "').");
        }
        if (STATUS_CHECKED_IN.equals(target)
                && !STATUS_PENDING_CHECKIN.equals(current)
                && !STATUS_PENDING_PAYMENT.equals(current)) {
            throw new IllegalStateException(
                    "Chỉ có thể check-in đơn đang ở trạng thái 'Chờ check-in' hoặc 'Chờ xác nhận thanh toán' (hiện tại: '" + current + "').");
        }
    }

    private void validateMinibar(Double minibar, boolean isStaff) {
        if (minibar == null) {
            return;
        }
        if (!isStaff) {
            throw new AccessDeniedException("Chỉ nhân viên mới được phép cập nhật phí minibar.");
        }
        if (!Double.isFinite(minibar) || minibar < 0.0) {
            throw new IllegalArgumentException("Phí minibar không hợp lệ (không được âm).");
        }
        if (minibar > 1_000_000_000.0) {
            throw new IllegalArgumentException("Phí minibar vượt quá giới hạn tối đa (1.000.000.000 ₫).");
        }
    }

    private Booking applyStatusUpdate(Booking booking, String id, String target, Double minibar, boolean isStaff) {
        double oldMinibar = booking.getMinibar() != null ? Math.max(0.0, booking.getMinibar()) : 0.0;
        double oldTotal = booking.getTotalAmount() != null ? Math.max(0.0, booking.getTotalAmount()) : 0.0;
        double recomputedTotal = oldTotal;
        if (isStaff && minibar != null) {
            double baseTotal = Math.max(0.0, oldTotal - oldMinibar);
            recomputedTotal = baseTotal + minibar;
        }
        // Recalculate payment amounts strictly server-side from persisted booking and confirmed transactions
        double confirmedTxPaid = transactionManagementService.calculateConfirmedTransactionsPaid(id);
        double existingPaid = booking.getPaidAmount() != null ? Math.max(0.0, booking.getPaidAmount()) : 0.0;
        double serverPaid = Math.min(recomputedTotal, Math.max(existingPaid, confirmedTxPaid));
        double serverRemaining = Math.max(0.0, recomputedTotal - serverPaid);
        if (STATUS_COMPLETED.equals(target) && (!Double.isFinite(serverRemaining) || serverRemaining > 0.01)) {
            throw new IllegalStateException(
                    "Không thể hoàn tất trả phòng khi đơn vẫn còn số dư chưa thanh toán ("
                            + HotelDomainUtils.formatVnd(serverRemaining)
                            + "). Vui lòng ghi nhận giao dịch quyết toán đủ trước khi check-out.");
        }
        if (isStaff && minibar != null) {
            booking.setMinibar(minibar);
            booking.setTotalAmount(recomputedTotal);
            bookingRepository.save(booking);
        }
        return bookingSagaOrchestrator.transitionBookingStatus(id, target, serverPaid, serverRemaining, isStaff);
    }

    private String buildCreateBookingMessage(Booking saved) {
        if (!STATUS_HOLD.equals(saved.getStatus())) {
            return "Đặt phòng thành công";
        }
        long remainingMillis = saved.getHoldExpiresAt() != null
                ? Math.max(0L, Duration.between(Instant.now(), saved.getHoldExpiresAt()).toMillis())
                : 0L;
        if (remainingMillis > 0L && remainingMillis < 50_000L) {
            long holdSeconds = Math.max(1L, Math.round(remainingMillis / 1000.0));
            return "Đã giữ chỗ phòng tạm thời trong " + holdSeconds + " giây, vui lòng hoàn tất thanh toán VietQR";
        }
        long holdMinutes = Math.max(1L, Math.round(remainingMillis / 60_000.0));
        return "Đã giữ chỗ phòng tạm thời trong " + holdMinutes + " phút, vui lòng hoàn tất thanh toán VietQR";
    }
}
