package com.hotel.backend.services.saga;

import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.Room;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.services.CustomerCrmService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingModificationSagaHandler {

    private final RoomRepository roomRepository;
    private final BookingRepository bookingRepository;
    private final BookingSagaRepository bookingSagaRepository;
    private final RoomAvailabilityService roomAvailabilityService;
    private final InventoryLockService inventoryLockService;
    private final BookingCommandService bookingCommandService;
    private final PaymentSagaService paymentSagaService;
    private final SagaEventPublisher sagaEventPublisher;
    private final CustomerCrmService customerCrmService;

    public Booking cancelBookingWithSaga(String bookingId, String reason, boolean isExpired) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng với mã: " + bookingId));

        if ("Đã hủy".equals(booking.getStatus()) || "Hết hạn giữ chỗ".equals(booking.getStatus())) {
            inventoryLockService.releaseRoomNights(bookingId);
            roomAvailabilityService.recomputeTodayRoomStatus(booking.getRoomId());
            sagaEventPublisher.resolveAwaitingCreateBookingSagas(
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

        String sagaId = HotelDomainUtils.generateUniqueId("SAGA-", bookingSagaRepository::existsById);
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
        sagaEventPublisher.recordStep(saga, "COMPENSATE_PAYMENT", "COMPENSATE", "COMPENSATED",
                "Đã hủy " + cancelledTxs + " giao dịch chờ xác nhận");

        String targetStatus = isExpired ? "Hết hạn giữ chỗ" : "Đã hủy";
        Booking cancelledBooking = bookingCommandService.compensateCancelBooking(bookingId, targetStatus, reason);
        sagaEventPublisher.recordStep(saga, "CANCEL_BOOKING_RECORD", "COMPENSATE", "COMPENSATED",
                "Đã chuyển đơn sang trạng thái " + targetStatus);

        inventoryLockService.releaseRoomNights(bookingId);
        sagaEventPublisher.recordStep(saga, "RELEASE_LOCKS", "COMPENSATE", "COMPENSATED",
                "Đã giải phóng toàn bộ room-night locks của đơn " + bookingId);

        roomAvailabilityService.recomputeTodayRoomStatus(booking.getRoomId());
        sagaEventPublisher.recordStep(saga, "SYNC_ROOM_STATUS", "COMPENSATE", "COMPENSATED",
                "Đã đồng bộ lại trạng thái phòng hôm nay");

        Booking finalBooking = cancelledBooking != null ? cancelledBooking : booking;
        sagaEventPublisher.broadcastBookingEvent(isExpired ? "BOOKING_EXPIRED" : "BOOKING_UPDATED", finalBooking);
        syncCustomerQuietly(finalBooking);

        saga.setStatus("COMPENSATED");
        saga.setFailureReason(reason);
        saga.setUpdatedAt(Instant.now());
        bookingSagaRepository.save(saga);

        sagaEventPublisher.resolveAwaitingCreateBookingSagas(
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
        java.util.Set<String> validStatuses = java.util.Set.of(
                "Đang giữ chỗ", "Chờ xác nhận thanh toán", "Chờ check-in", "Đã check-in",
                "Đã hoàn thành", "Đã hủy", "Hết hạn giữ chỗ", "Không đến"
        );
        if (!validStatuses.contains(status.trim())) {
            throw new IllegalArgumentException("Trạng thái đơn đặt phòng không hợp lệ: " + status);
        }
        status = status.trim();
        if ("Đã hủy".equals(currentStatus)
                || "Hết hạn giữ chỗ".equals(currentStatus)
                || "Đã hoàn thành".equals(currentStatus)
                || "Không đến".equals(currentStatus)) {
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
            throw new IllegalStateException("Hãy hủy đơn theo chính sách hoàn tiền.");
        }

        double total = booking.getTotalAmount() != null ? booking.getTotalAmount() : 0.0;

        if ("Đã check-in".equals(status)) {
            inventoryLockService.confirmRoomNights(bookingId);
            booking.setStatus("Đã check-in");
            booking.setHoldExpiresAt(null);
            if (isStaff) {
                BookingPaymentSagaHandler.applyStaffPaymentFields(booking, total, paidAmount, remainingAmount);
            }
            Booking saved = bookingRepository.save(booking);

            roomAvailabilityService.recomputeTodayRoomStatus(saved.getRoomId(), true);
            sagaEventPublisher.resolveAwaitingSagasCompleted(bookingId, "Đơn đặt phòng đã check-in");
            sagaEventPublisher.broadcastBookingUpdated(saved);
            return saved;
        }

        if ("Đã hoàn thành".equals(status)) {
            double rawPaid = paidAmount != null
                    ? paidAmount
                    : (booking.getPaidAmount() != null ? booking.getPaidAmount() : 0.0);
            double effectivePaid = Double.isFinite(rawPaid) ? Math.min(Math.max(0.0, rawPaid), total) : 0.0;
            double effectiveRemaining = Math.max(0.0, total - effectivePaid);
            if (!Double.isFinite(rawPaid) || effectiveRemaining > 0.01) {
                throw new IllegalStateException(
                        "Không thể hoàn tất trả phòng khi đơn vẫn còn số dư chưa thanh toán ("
                                + HotelDomainUtils.formatVnd(effectiveRemaining)
                                + "). Vui lòng ghi nhận giao dịch quyết toán đủ trước khi check-out.");
            }
            booking.setStatus("Đã hoàn thành");
            booking.setHoldExpiresAt(null);
            booking.setPaidAmount(effectivePaid);
            booking.setRemainingAmount(0.0);
            Booking saved = bookingRepository.save(booking);

            inventoryLockService.releaseRoomNightsFromDate(bookingId, LocalDate.now(RoomAvailabilityService.HOTEL_ZONE));

            if (saved.getRoomId() != null) {
                roomRepository.findById(saved.getRoomId()).ifPresent(room -> {
                    room.setStatus("Đang dọn");
                    room.setCurrentGuest(null);
                    room.setUpdatedAt(Instant.now());
                    Room savedRoom = roomRepository.save(room);
                    sagaEventPublisher.broadcastRoomUpdated(savedRoom);
                });
            }

            sagaEventPublisher.resolveAwaitingSagasCompleted(bookingId, "Đơn đặt phòng đã hoàn thành");
            sagaEventPublisher.broadcastBookingUpdated(saved);
            syncCustomerQuietly(saved);
            return saved;
        }

        booking.setStatus(status);
        if (isStaff) {
            BookingPaymentSagaHandler.applyStaffPaymentFields(booking, total, paidAmount, remainingAmount);
        }
        Booking saved = bookingRepository.save(booking);
        if ("Chờ check-in".equals(status)) {
            sagaEventPublisher.resolveAwaitingSagasCompleted(
                    bookingId, "Đơn đặt phòng đã chuyển sang trạng thái Chờ check-in");
        }
        roomAvailabilityService.recomputeTodayRoomStatus(saved.getRoomId());
        sagaEventPublisher.broadcastBookingUpdated(saved);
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
                : (int) Math.max(1, ChronoUnit.DAYS.between(checkIn, checkOut));

        String sagaId = HotelDomainUtils.generateUniqueId("SAGA-", bookingSagaRepository::existsById);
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
            sagaEventPublisher.recordStep(saga, "ACQUIRE_NEW_ROOM_LOCKS", "FORWARD", "SUCCESS",
                    "Khóa lịch phòng mới " + trimmedTargetId + " (" + booking.getCheckIn() + " → " + booking.getCheckOut() + ")");
        } catch (RuntimeException ex) {
            sagaEventPublisher.recordStep(saga, "ACQUIRE_NEW_ROOM_LOCKS", "FORWARD", "FAILED", ex.getMessage());
            saga.setStatus("FAILED");
            saga.setFailureReason(ex.getMessage());
            saga.setUpdatedAt(Instant.now());
            bookingSagaRepository.save(saga);
            throw ex;
        }

        if (oldRoomId != null && !oldRoomId.isBlank()) {
            inventoryLockService.releaseRoomNightsForRoom(bookingId, oldRoomId);
            sagaEventPublisher.recordStep(saga, "RELEASE_OLD_ROOM_LOCKS", "FORWARD", "SUCCESS",
                    "Nhả khóa lịch phòng cũ " + oldRoomId);
        }

        Room oldRoom = oldRoomId != null ? roomRepository.findById(oldRoomId).orElse(null) : null;
        double currentTotal = booking.getTotalAmount() != null ? booking.getTotalAmount() : 0.0;
        double paid = booking.getPaidAmount() != null ? booking.getPaidAmount() : 0.0;
        double oldRoomPrice = oldRoom != null && oldRoom.getPrice() != null ? oldRoom.getPrice() : 0.0;
        double newRoomPrice = targetRoom.getPrice() != null ? targetRoom.getPrice() : 0.0;
        int loyaltyDiscountPercent = booking.getLoyaltyDiscountPercent() != null
                ? Math.max(0, Math.min(50, booking.getLoyaltyDiscountPercent()))
                : 0;
        double oldDiscountAmount = booking.getLoyaltyDiscountAmount() != null
                ? Math.max(0.0, booking.getLoyaltyDiscountAmount())
                : 0.0;
        double newDiscountAmount = bookingCommandService.calculateLoyaltyDiscountAmount(
                targetRoom, nights, loyaltyDiscountPercent);
        double newTotal;
        if (oldRoom != null) {
            double oldRoomNet = Math.max(0.0, oldRoomPrice * nights - oldDiscountAmount);
            double newRoomNet = Math.max(0.0, newRoomPrice * nights - newDiscountAmount);
            newTotal = Math.max(0.0, currentTotal + (newRoomNet - oldRoomNet));
        } else {
            newTotal = Math.max(0.0, newRoomPrice * nights - newDiscountAmount);
        }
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
        booking.setLoyaltyDiscountAmount(newDiscountAmount);
        booking.setTotalAmount(newTotal);
        booking.setDepositAmount(newDepositAmount);
        booking.setRemainingAmount(newRemaining);
        Booking saved = bookingRepository.save(booking);
        sagaEventPublisher.recordStep(saga, "UPDATE_BOOKING_ROOM", "FORWARD", "SUCCESS",
                "Chuyển đơn " + bookingId + " từ phòng " + oldRoomId + " sang phòng " + trimmedTargetId);

        if ("Đã check-in".equals(status) && roomAvailabilityService.rangeIncludesToday(checkIn, checkOut)) {
            if (oldRoom != null) {
                oldRoom.setStatus("Đang dọn");
                oldRoom.setCurrentGuest(null);
                oldRoom.setUpdatedAt(Instant.now());
                sagaEventPublisher.broadcastRoomUpdated(roomRepository.save(oldRoom));
            }
            targetRoom.setStatus("Đang thuê");
            targetRoom.setCurrentGuest(saved.getCustomerName());
            targetRoom.setUpdatedAt(Instant.now());
            sagaEventPublisher.broadcastRoomUpdated(roomRepository.save(targetRoom));
        } else {
            if (oldRoomId != null) {
                roomAvailabilityService.recomputeTodayRoomStatus(oldRoomId);
                roomRepository.findById(oldRoomId).ifPresent(sagaEventPublisher::broadcastRoomUpdated);
            }
            roomAvailabilityService.recomputeTodayRoomStatus(trimmedTargetId);
            roomRepository.findById(trimmedTargetId).ifPresent(sagaEventPublisher::broadcastRoomUpdated);
        }

        sagaEventPublisher.recordStep(saga, "SYNC_ROOM_STATUS", "FORWARD", "SUCCESS",
                "Đồng bộ trạng thái phòng " + oldRoomId + " và " + trimmedTargetId);
        saga.setStatus("COMPLETED");
        saga.setUpdatedAt(Instant.now());
        bookingSagaRepository.save(saga);

        sagaEventPublisher.broadcastBookingUpdated(saved);
        return saved;
    }

    private void syncCustomerQuietly(Booking booking) {
        if (booking == null) return;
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
