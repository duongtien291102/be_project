package com.hotel.backend.controllers;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.dto.CancelBookingRequest;
import com.hotel.backend.dto.CancellationPreviewDto;
import com.hotel.backend.dto.LateArrivalNoteRequest;
import com.hotel.backend.dto.NoShowRequest;
import com.hotel.backend.dto.RescheduleBookingRequest;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Room;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.services.AuditLogService;
import com.hotel.backend.services.CancellationPolicyService;
import com.hotel.backend.services.saga.BookingSagaOrchestrator;
import com.hotel.backend.utils.HotelDomainUtils;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;

@RestController
@RequestMapping("/api/public/bookings")
@RequiredArgsConstructor
public class BookingLifecycleController {

    private final BookingRepository bookingRepository;
    private final RoomRepository roomRepository;
    private final CancellationPolicyService cancellationPolicyService;
    private final BookingSagaOrchestrator bookingSagaOrchestrator;
    private final AuditLogService auditLogService;

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{id}/cancellation-preview")
    public ResponseEntity<ApiResponse<CancellationPreviewDto>> previewCancellation(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        Booking booking = bookingRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng: " + id));
        boolean isStaff = HotelDomainUtils.isStaffBookingHandler(currentUser);
        if (!isStaff && !HotelDomainUtils.isBookingOwnedBy(booking, currentUser)) {
            throw new AccessDeniedException("Bạn không có quyền xem thông tin hủy đơn của khách hàng khác.");
        }
        Room room = booking.getRoomId() != null ? roomRepository.findById(booking.getRoomId()).orElse(null) : null;
        CancellationPreviewDto preview = cancellationPolicyService.evaluateCancellation(booking, room, Instant.now());
        return ResponseEntity.ok(ApiResponse.ok(preview));
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{id}/cancel")
    public ResponseEntity<ApiResponse<Booking>> cancelWithPolicy(
            @PathVariable String id,
            @Valid @RequestBody(required = false) CancelBookingRequest request,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        Booking booking = bookingRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng: " + id));
        boolean isStaff = HotelDomainUtils.isStaffBookingHandler(currentUser);
        if (!isStaff) {
            if (!HotelDomainUtils.isBookingOwnedBy(booking, currentUser)) {
                throw new AccessDeniedException("Bạn không có quyền hủy đơn đặt phòng của khách hàng khác.");
            }
        } else if (!HotelDomainUtils.hasAnyAuthority(
                currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "cancel_booking")) {
            throw new AccessDeniedException("Bạn không có quyền hủy đơn đặt phòng.");
        }

        Booking cancelled = bookingSagaOrchestrator.cancelBookingWithPolicySaga(id, request, currentUser, isStaff);
        auditLogService.log(
                "CANCEL_BOOKING_POLICY",
                "BOOKING",
                id,
                "Hủy đơn " + id + " (Phòng " + cancelled.getRoomId() + ")"
                        + " · Phí hủy: " + HotelDomainUtils.formatVnd(cancelled.getCancellationFee())
                        + " · Hoàn: " + HotelDomainUtils.formatVnd(cancelled.getRefundAmount())
                        + " · Trạng thái hoàn: " + cancelled.getRefundStatus()
        );
        return ResponseEntity.ok(ApiResponse.ok("Đã hủy đơn đặt phòng theo chính sách", cancelled));
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/{id}/reschedule")
    public ResponseEntity<ApiResponse<Booking>> rescheduleBooking(
            @PathVariable String id,
            @Valid @RequestBody RescheduleBookingRequest request,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        Booking booking = bookingRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng: " + id));
        boolean isStaff = HotelDomainUtils.isStaffBookingHandler(currentUser);
        if (!isStaff) {
            if (!HotelDomainUtils.isBookingOwnedBy(booking, currentUser)) {
                throw new AccessDeniedException("Bạn không có quyền đổi lịch đơn đặt phòng của khách hàng khác.");
            }
        } else if (!HotelDomainUtils.hasAnyAuthority(
                currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "room_checkin_checkout", "manage_bookings")) {
            throw new AccessDeniedException("Bạn không có quyền đổi lịch đơn đặt phòng.");
        }

        Booking updated = bookingSagaOrchestrator.rescheduleBookingSaga(id, request, currentUser, isStaff);
        auditLogService.log(
                "RESCHEDULE_BOOKING",
                "BOOKING",
                id,
                "Đổi lịch đơn " + id + ": "
                        + updated.getPreviousCheckIn() + "→" + updated.getPreviousCheckOut()
                        + " sang " + updated.getCheckIn() + "→" + updated.getCheckOut()
                        + " · Phòng " + updated.getRoomId()
        );
        return ResponseEntity.ok(ApiResponse.ok("Đã đổi lịch lưu trú thành công", updated));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'room_checkin_checkout', 'cancel_booking')")
    @PostMapping("/{id}/no-show")
    public ResponseEntity<ApiResponse<Booking>> markNoShow(
            @PathVariable String id,
            @Valid @RequestBody(required = false) NoShowRequest request,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        Booking updated = bookingSagaOrchestrator.markNoShowSaga(id, request, currentUser);
        auditLogService.log(
                "MARK_NO_SHOW",
                "BOOKING",
                id,
                "Đánh dấu Không đến (No-Show) đơn " + id
                        + " (Phòng " + updated.getRoomId() + ")"
                        + " · Phí giữ lại: " + HotelDomainUtils.formatVnd(updated.getCancellationFee())
                        + " · Hoàn: " + HotelDomainUtils.formatVnd(updated.getRefundAmount())
        );
        return ResponseEntity.ok(ApiResponse.ok("Đã đánh dấu khách không đến (No-Show)", updated));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'room_checkin_checkout')")
    @PostMapping("/{id}/reinstate")
    public ResponseEntity<ApiResponse<Booking>> reinstateNoShow(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        Booking updated = bookingSagaOrchestrator.reinstateNoShowSaga(id, currentUser);
        auditLogService.log(
                "REINSTATE_NO_SHOW",
                "BOOKING",
                id,
                "Khôi phục đơn No-Show " + id + " (Phòng " + updated.getRoomId() + ") về Chờ check-in"
        );
        return ResponseEntity.ok(ApiResponse.ok("Đã khôi phục đơn đặt phòng về Chờ check-in", updated));
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/{id}/late-arrival")
    public ResponseEntity<ApiResponse<Booking>> updateLateArrivalNote(
            @PathVariable String id,
            @Valid @RequestBody LateArrivalNoteRequest body,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        Booking booking = bookingRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng: " + id));
        boolean isStaff = HotelDomainUtils.isStaffBookingHandler(currentUser);
        if (!isStaff && !HotelDomainUtils.isBookingOwnedBy(booking, currentUser)) {
            throw new AccessDeniedException("Bạn không có quyền cập nhật ghi chú đến muộn cho đơn này.");
        }
        if (!"Chờ check-in".equals(booking.getStatus())) {
            throw new IllegalStateException("Chỉ có thể ghi chú đến muộn cho đơn ở trạng thái 'Chờ check-in'.");
        }
        String note = body != null
                ? (body.getLateArrivalNote() != null ? body.getLateArrivalNote() : body.getNote())
                : null;
        booking.setLateArrivalNote(note != null && !note.isBlank() ? note.trim() : null);
        Booking saved = bookingRepository.save(booking);
        return ResponseEntity.ok(ApiResponse.ok("Đã cập nhật ghi chú đến muộn", saved));
    }
}
