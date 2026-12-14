package com.hotel.backend.services.saga;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Room;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.services.RoomAvailabilityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingCommandService {

    private static final long MAX_BOOKING_NIGHTS = 90L;
    private static final double MIN_VIETQR_DEPOSIT_RATE = 0.30;
    private static final DateTimeFormatter CREATED_AT_FORMATTER = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");

    private static final Map<String, Double> ADDON_FIXED_PRICES = Map.of(
            "Buffet Ăn Sáng Hoàng Gia", 450_000.0,
            "Đưa Đón Sân Bay", 450_000.0,
            "Đưa Đón Sân Bay Khứ Hồi", 450_000.0,
            "Lotus Spa", 600_000.0,
            "Lotus Spa VIP", 450_000.0
    );

    private final BookingRepository bookingRepository;

    public LocalDate[] validateAndParseDates(Booking request, boolean isStaff) {
        if (request == null) {
            throw new IllegalArgumentException("Thông tin đặt phòng không hợp lệ.");
        }
        LocalDate checkInDate;
        LocalDate checkOutDate;
        try {
            checkInDate = LocalDate.parse(request.getCheckIn().trim());
            checkOutDate = LocalDate.parse(request.getCheckOut().trim());
        } catch (DateTimeParseException | NullPointerException ex) {
            throw new IllegalArgumentException("Định dạng ngày nhận/trả phòng không hợp lệ (YYYY-MM-DD).");
        }

        if (!checkOutDate.isAfter(checkInDate)) {
            throw new IllegalArgumentException("Ngày trả phòng phải sau ngày nhận phòng ít nhất 1 đêm.");
        }
        long nights = ChronoUnit.DAYS.between(checkInDate, checkOutDate);
        if (nights > MAX_BOOKING_NIGHTS) {
            throw new IllegalArgumentException("Thời gian đặt phòng tối đa là " + MAX_BOOKING_NIGHTS + " đêm mỗi đơn.");
        }

        if (!isStaff && checkInDate.isBefore(LocalDate.now(RoomAvailabilityService.HOTEL_ZONE))) {
            throw new IllegalArgumentException("Ngày nhận phòng không được ở trong quá khứ.");
        }

        return new LocalDate[]{checkInDate, checkOutDate};
    }

    public void validateGuestCount(Booking request, Room room) {
        if (request == null || request.getGuestCount() == null) {
            return;
        }
        int guestCount = request.getGuestCount();
        if (guestCount <= 0) {
            throw new IllegalArgumentException("Số lượng khách phải lớn hơn 0.");
        }
        if (room != null && room.getMaxGuests() != null && guestCount > room.getMaxGuests()) {
            throw new IllegalArgumentException(
                    "Số lượng khách (" + guestCount + ") vượt quá sức chứa tối đa của phòng (" + room.getMaxGuests() + " khách).");
        }
    }

    public double calculateServerTotalAmount(Booking request, Room room, long nights, boolean isStaff) {
        double addonTotal = 0.0;
        if (request.getAddons() != null) {
            for (String addon : request.getAddons()) {
                if ("Buffet Sáng Michelin".equals(addon)) {
                    addonTotal += 200_000.0 * nights;
                } else {
                    addonTotal += ADDON_FIXED_PRICES.getOrDefault(addon, 0.0);
                }
            }
        }
        double roomPrice = (room != null && room.getPrice() != null) ? room.getPrice() : 0.0;
        double minibar = (isStaff && request.getMinibar() != null) ? Math.max(0.0, request.getMinibar()) : 0.0;
        return (roomPrice * nights) + addonTotal + minibar;
    }

    public double calculateServerDepositAmount(Booking request, double serverTotalAmount, boolean isStaff) {
        if (serverTotalAmount <= 0) {
            return 0.0;
        }
        double requestedDeposit = (request != null && request.getDepositAmount() != null)
                ? request.getDepositAmount()
                : 0.0;
        if (!isStaff && request != null && "VietQR".equalsIgnoreCase(request.getDepositMethod())) {
            double minDeposit = Math.round(serverTotalAmount * MIN_VIETQR_DEPOSIT_RATE);
            double clamped = Math.min(Math.max(minDeposit, requestedDeposit), serverTotalAmount);
            return clamped;
        }
        return Math.min(Math.max(0.0, requestedDeposit), serverTotalAmount);
    }

    public boolean isVietQrHoldBooking(Booking request, Room room, long nights, boolean isStaff) {
        if (isStaff || request == null || !"VietQR".equalsIgnoreCase(request.getDepositMethod())) {
            return false;
        }
        double serverTotalAmount = calculateServerTotalAmount(request, room, nights, false);
        double serverDeposit = calculateServerDepositAmount(request, serverTotalAmount, false);
        return serverDeposit > 0;
    }

    public Booking createBookingRecord(
            String sagaId,
            String idempotencyKey,
            Booking request,
            Room room,
            UserPrincipal currentUser,
            boolean isStaff,
            Instant holdExpiresAt) {
        LocalDate[] dates = validateAndParseDates(request, isStaff);
        validateGuestCount(request, room);

        long nights = ChronoUnit.DAYS.between(dates[0], dates[1]);
        double minibar = (isStaff && request.getMinibar() != null) ? Math.max(0.0, request.getMinibar()) : 0.0;
        double serverTotalAmount = calculateServerTotalAmount(request, room, nights, isStaff);
        double clampedDeposit = calculateServerDepositAmount(request, serverTotalAmount, isStaff);

        if (!isStaff) {
            if (currentUser != null) {
                request.setUserId(currentUser.getId());
                request.setUsername(currentUser.getUsername());
            }
            if ("VietQR".equalsIgnoreCase(request.getDepositMethod()) && clampedDeposit > 0) {
                request.setStatus("Đang giữ chỗ");
                request.setHoldExpiresAt(holdExpiresAt);
            } else {
                request.setStatus("Chờ check-in");
                request.setHoldExpiresAt(null);
            }
            request.setPaidAmount(0.0);
            request.setRemainingAmount(serverTotalAmount);
        } else {
            double requestedPaid = request.getPaidAmount() != null ? request.getPaidAmount() : 0.0;
            double clampedPaid = Math.min(Math.max(0.0, requestedPaid), serverTotalAmount);
            request.setPaidAmount(clampedPaid);
            request.setRemainingAmount(Math.max(0.0, serverTotalAmount - clampedPaid));
            if (request.getStatus() == null || request.getStatus().isBlank()) {
                request.setStatus("Chờ check-in");
            }
            request.setHoldExpiresAt(null);
        }

        request.setCheckIn(dates[0].toString());
        request.setCheckOut(dates[1].toString());
        request.setRoomName(room.getName());
        request.setNights((int) nights);
        request.setMinibar(minibar);
        request.setTotalAmount(serverTotalAmount);
        request.setDepositAmount(clampedDeposit);
        request.setSagaId(sagaId);
        request.setIdempotencyKey((idempotencyKey != null && !idempotencyKey.isBlank()) ? idempotencyKey.trim() : null);

        Instant now = Instant.now();
        if (request.getCreatedAtInstant() == null) {
            request.setCreatedAtInstant(now);
        }
        if (request.getCreatedAt() == null || request.getCreatedAt().isBlank()) {
            request.setCreatedAt(now.atZone(RoomAvailabilityService.HOTEL_ZONE).format(CREATED_AT_FORMATTER));
        }

        return bookingRepository.save(request);
    }

    public Booking compensateCancelBooking(String bookingId, String targetStatus, String reason) {
        if (bookingId == null || bookingId.isBlank()) {
            return null;
        }
        return bookingRepository.findById(bookingId).map(booking -> {
            booking.setStatus(targetStatus);
            booking.setCancelReason(reason);
            booking.setCancelledAt(Instant.now());
            booking.setHoldExpiresAt(null);
            return bookingRepository.save(booking);
        }).orElse(null);
    }
}
