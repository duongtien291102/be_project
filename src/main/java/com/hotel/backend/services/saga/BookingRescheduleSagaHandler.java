package com.hotel.backend.services.saga;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.RescheduleBookingRequest;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.RefundRequest;
import com.hotel.backend.models.Room;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.services.CancellationPolicyService;
import com.hotel.backend.services.RefundManagementService;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingRescheduleSagaHandler {

    private final BookingRepository bookingRepository;
    private final BookingSagaRepository bookingSagaRepository;
    private final RoomRepository roomRepository;
    private final CancellationPolicyService cancellationPolicyService;
    private final BookingCommandService bookingCommandService;
    private final RefundManagementService refundManagementService;
    private final InventoryLockService inventoryLockService;
    private final RoomAvailabilityService roomAvailabilityService;
    private final WaitlistService waitlistService;
    private final SagaEventPublisher sagaEventPublisher;

    public Booking rescheduleBookingSaga(
            String bookingId,
            RescheduleBookingRequest request,
            UserPrincipal actor,
            boolean isStaff) {
        if (request == null) {
            throw new IllegalArgumentException("Thông tin đổi lịch không hợp lệ.");
        }
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng: " + bookingId));

        LocalDate newCheckIn = HotelDomainUtils.parseRequiredLocalDate(request.getNewCheckIn(), "newCheckIn");
        LocalDate newCheckOut = HotelDomainUtils.parseRequiredLocalDate(request.getNewCheckOut(), "newCheckOut");
        Instant now = Instant.now();

        cancellationPolicyService.validateRescheduleEligibility(booking, newCheckIn, newCheckOut, isStaff, now);

        String oldRoomId = booking.getRoomId();
        String oldCheckInStr = booking.getCheckIn();
        String oldCheckOutStr = booking.getCheckOut();
        LocalDate oldCheckIn = HotelDomainUtils.parseLocalDate(oldCheckInStr);
        LocalDate oldCheckOut = HotelDomainUtils.parseLocalDate(oldCheckOutStr);

        String targetRoomId = !HotelDomainUtils.isBlank(request.getTargetRoomId())
                ? request.getTargetRoomId().trim()
                : oldRoomId;
        boolean roomChanged = !targetRoomId.equals(oldRoomId);

        if (!roomChanged && newCheckIn.equals(oldCheckIn) && newCheckOut.equals(oldCheckOut)) {
            throw new IllegalArgumentException("Lịch lưu trú mới trùng với lịch hiện tại.");
        }

        Room targetRoom = roomRepository.findById(targetRoomId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy phòng: " + targetRoomId));
        if ("Bảo trì".equalsIgnoreCase(targetRoom.getStatus())) {
            throw new IllegalArgumentException("Phòng " + targetRoomId + " đang bảo trì, không thể chuyển sang.");
        }
        if (booking.getGuestCount() != null && targetRoom.getMaxGuests() != null
                && booking.getGuestCount() > targetRoom.getMaxGuests()) {
            throw new IllegalArgumentException(
                    "Số lượng khách (" + booking.getGuestCount() + ") vượt quá sức chứa của phòng " + targetRoomId + ".");
        }

        String overpaymentAction = !HotelDomainUtils.isBlank(request.getOverpaymentAction())
                ? request.getOverpaymentAction().trim().toUpperCase()
                : "KEEP_CREDIT";
        if (!"KEEP_CREDIT".equals(overpaymentAction) && !"REFUND".equals(overpaymentAction)) {
            throw new IllegalArgumentException("Phương thức xử lý tiền thừa không hợp lệ (chấp nhận: KEEP_CREDIT hoặc REFUND).");
        }
        HotelDomainUtils.validateBookingHorizon(newCheckIn);
        if ("REFUND".equals(overpaymentAction)) {
            HotelDomainUtils.validateBankDetails(
                    request.getBankName(), request.getBankAccountNo(), request.getBankAccountName(), false);
        }

        String sagaId = HotelDomainUtils.generateUniqueId("SAGA-", bookingSagaRepository::existsById);
        BookingSaga saga = BookingSaga.builder()
                .id(sagaId)
                .sagaType("RESCHEDULE_BOOKING")
                .bookingId(bookingId)
                .roomId(targetRoomId)
                .checkIn(newCheckIn.toString())
                .checkOut(newCheckOut.toString())
                .status("STARTED")
                .currentStep("SWAP_ROOM_NIGHT_LOCKS")
                .steps(new ArrayList<>())
                .createdAt(now)
                .updatedAt(now)
                .build();
        saga = bookingSagaRepository.save(saga);

        try {
            if (!roomChanged && oldCheckIn != null && oldCheckOut != null) {
                Set<LocalDate> oldDates = expandDates(oldCheckIn, oldCheckOut);
                Set<LocalDate> newDates = expandDates(newCheckIn, newCheckOut);

                List<LocalDate> toAcquire = newDates.stream().filter(d -> !oldDates.contains(d)).toList();
                List<String> toRelease = oldDates.stream()
                        .filter(d -> !newDates.contains(d))
                        .map(LocalDate::toString)
                        .toList();

                if (!toAcquire.isEmpty()) {
                    inventoryLockService.acquireSpecificRoomNights(
                            sagaId, bookingId, targetRoomId, toAcquire, "CONFIRMED", null);
                }
                if (!toRelease.isEmpty()) {
                    inventoryLockService.releaseSpecificRoomNights(bookingId, oldRoomId, toRelease);
                }
                sagaEventPublisher.recordStep(saga, "SWAP_ROOM_NIGHT_LOCKS", "FORWARD", "COMPLETED",
                        "Khóa thêm " + toAcquire.size() + " đêm mới, nhả " + toRelease.size() + " đêm cũ (phòng " + targetRoomId + ")");
            } else {
                inventoryLockService.acquireRoomNights(
                        sagaId, bookingId, targetRoomId, newCheckIn, newCheckOut, "CONFIRMED", null);
                if (!HotelDomainUtils.isBlank(oldRoomId)) {
                    inventoryLockService.releaseRoomNightsForRoom(bookingId, oldRoomId);
                }
                sagaEventPublisher.recordStep(saga, "SWAP_ROOM_NIGHT_LOCKS", "FORWARD", "COMPLETED",
                        "Chuyển khóa lịch từ phòng " + oldRoomId + " sang phòng " + targetRoomId);
            }
        } catch (RuntimeException ex) {
            sagaEventPublisher.recordStep(saga, "SWAP_ROOM_NIGHT_LOCKS", "FORWARD", "FAILED", ex.getMessage());
            saga.setStatus("FAILED");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            throw ex;
        }

        long newNights = ChronoUnit.DAYS.between(newCheckIn, newCheckOut);
        int discountPct = booking.getLoyaltyDiscountPercent() != null
                ? Math.max(0, Math.min(50, booking.getLoyaltyDiscountPercent()))
                : 0;
        double newDiscount = bookingCommandService.calculateLoyaltyDiscountAmount(targetRoom, newNights, discountPct);
        double newTotal = bookingCommandService.calculateServerTotalAmount(booking, targetRoom, newNights, true, discountPct);
        double paidAmount = booking.getPaidAmount() != null ? Math.max(0.0, booking.getPaidAmount()) : 0.0;

        double overpaid = 0.0;

        booking.setPreviousCheckIn(oldCheckInStr);
        booking.setPreviousCheckOut(oldCheckOutStr);
        booking.setCheckIn(newCheckIn.toString());
        booking.setCheckOut(newCheckOut.toString());
        booking.setNights((int) newNights);
        booking.setRoomId(targetRoom.getId());
        booking.setRoomName(targetRoom.getName());
        booking.setLoyaltyDiscountAmount(newDiscount);
        booking.setTotalAmount(newTotal);
        booking.setRescheduleCount((booking.getRescheduleCount() != null ? booking.getRescheduleCount() : 0) + 1);

        if (paidAmount > newTotal) {
            overpaid = paidAmount - newTotal;
            booking.setRemainingAmount(0.0);
            if ("REFUND".equals(overpaymentAction)) {
                booking.setPaidAmount(newTotal);
                double prevRefund = booking.getRefundAmount() != null ? Math.max(0.0, booking.getRefundAmount()) : 0.0;
                booking.setRefundAmount(prevRefund + overpaid);
                booking.setRefundStatus(RefundManagementService.STATUS_PENDING);
            } else {
                double prevCredit = booking.getCreditBalance() != null ? Math.max(0.0, booking.getCreditBalance()) : 0.0;
                booking.setCreditBalance(prevCredit + overpaid);
                booking.setRefundStatus("CREDIT_HELD");
            }
        } else {
            booking.setRemainingAmount(Math.max(0.0, newTotal - paidAmount));
        }

        RefundRequest createdRefund = null;
        if (overpaid > 0.0 && "REFUND".equals(overpaymentAction)) {
            try {
                createdRefund = refundManagementService.createRefundRequest(
                        booking,
                        "RESCHEDULE_OVERPAYMENT",
                        cancellationPolicyService.resolvePolicyCode(booking),
                        paidAmount,
                        0.0,
                        overpaid,
                        false,
                        null,
                        request.getBankName(),
                        request.getBankAccountNo(),
                        request.getBankAccountName(),
                        !HotelDomainUtils.isBlank(request.getNote())
                                ? request.getNote()
                                : "Hoàn chênh lệch do đổi lịch lưu trú ngắn hơn",
                        actor
                );
                sagaEventPublisher.recordStep(saga, "CREATE_OVERPAYMENT_REFUND", "FORWARD", "COMPLETED",
                        "Đã tạo yêu cầu hoàn chênh lệch " + HotelDomainUtils.formatVnd(overpaid));
            } catch (Exception ex) {
                sagaEventPublisher.recordStep(saga, "CREATE_OVERPAYMENT_REFUND", "FORWARD", "FAILED", ex.getMessage());
                saga.setStatus("FAILED");
                saga.setFailureReason(ex.getMessage());
                saga.setUpdatedAt(Instant.now());
                bookingSagaRepository.save(saga);
                throw ex;
            }
        }

        Booking saved;
        try {
            saved = bookingRepository.save(booking);
        } catch (Exception ex) {
            if (createdRefund != null) {
                refundManagementService.compensateRollbackRefundRequest(
                        createdRefund.getId(), "Rollback do lỗi cập nhật đơn khi đổi lịch");
                sagaEventPublisher.recordStep(saga, "CREATE_OVERPAYMENT_REFUND", "COMPENSATE", "COMPENSATED",
                        "Đã thu hồi yêu cầu hoàn tiền " + createdRefund.getId() + " do lỗi lưu đơn đổi lịch");
            }
            saga.setStatus("COMPENSATED");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            throw ex;
        }
        sagaEventPublisher.recordStep(saga, "UPDATE_BOOKING_DATES", "FORWARD", "COMPLETED",
                "Đổi lịch " + oldCheckInStr + " → " + oldCheckOutStr
                        + " sang " + saved.getCheckIn() + " → " + saved.getCheckOut()
                        + " · Tổng mới: " + HotelDomainUtils.formatVnd(newTotal));

        if (oldRoomId != null) {
            roomAvailabilityService.recomputeTodayRoomStatus(oldRoomId);
        }
        if (roomChanged) {
            roomAvailabilityService.recomputeTodayRoomStatus(targetRoomId);
        }
        notifyWaitlistQuietly(oldRoomId, oldCheckInStr, oldCheckOutStr);
        sagaEventPublisher.broadcastBookingUpdated(saved);

        saga.setStatus("COMPLETED");
        saga.setUpdatedAt(Instant.now());
        bookingSagaRepository.save(saga);
        return saved;
    }

    private Set<LocalDate> expandDates(LocalDate start, LocalDate end) {
        Set<LocalDate> dates = new LinkedHashSet<>();
        for (LocalDate d = start; d.isBefore(end); d = d.plusDays(1)) {
            dates.add(d);
        }
        return dates;
    }

    private void notifyWaitlistQuietly(String roomId, String checkIn, String checkOut) {
        try {
            waitlistService.notifyNextWaiter(roomId, checkIn, checkOut);
        } catch (Exception ex) {
            log.warn("Non-fatal waitlist notify failure after reschedule room {}: {}", roomId, ex.getMessage());
        }
    }
}
