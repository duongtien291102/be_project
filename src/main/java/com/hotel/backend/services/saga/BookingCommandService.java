package com.hotel.backend.services.saga;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Room;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.services.CustomerCrmService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingCommandService {

    public static final String PLAN_PAY_AT_HOTEL = "PAY_AT_HOTEL";
    public static final String PLAN_DEPOSIT_50 = "DEPOSIT_50";
    public static final String PLAN_PREPAID_100 = "PREPAID_100";
    public static final String GUARANTEE_NON_GUARANTEED = "NON_GUARANTEED";
    public static final String GUARANTEE_GUARANTEED = "GUARANTEED";
    public static final String METHOD_PAY_AT_HOTEL = "Thanh toán tại khách sạn";
    public static final String METHOD_VIETQR = "VietQR";

    private static final long MAX_BOOKING_NIGHTS = 90L;
    private static final double MIN_VIETQR_DEPOSIT_RATE = 0.30;
    private static final double DEPOSIT_50_RATE = 0.50;
    private static final String ONLINE_DEPOSIT_VIETQR_ONLY_ERROR =
            "Đặt phòng trực tuyến có đặt cọc hiện chỉ hỗ trợ thanh toán qua VietQR. Vui lòng chọn VietQR hoặc chọn Thanh toán tại khách sạn (0% cọc).";
    private static final DateTimeFormatter CREATED_AT_FORMATTER = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");

    private static final Map<String, Double> ADDON_FIXED_PRICES = Map.of(
            "Buffet Ăn Sáng Hoàng Gia", 450_000.0,
            "Đưa Đón Sân Bay", 450_000.0,
            "Đưa Đón Sân Bay Khứ Hồi", 450_000.0,
            "Lotus Spa", 600_000.0,
            "Lotus Spa VIP", 450_000.0
    );

    private static final java.util.Set<String> ALLOWED_INITIAL_STAFF_STATUSES = java.util.Set.of(
            "Đang giữ chỗ", "Chờ xác nhận thanh toán", "Chờ check-in", "Đã check-in"
    );
    private static final java.util.Set<String> ALLOWED_CANCELLATION_POLICIES = java.util.Set.of(
            "FLEXIBLE_72H", "NON_REFUNDABLE"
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
        HotelDomainUtils.validateBookingHorizon(checkInDate);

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
        if ((room == null || room.getMaxGuests() == null) && guestCount > 50) {
            throw new IllegalArgumentException("Số lượng khách không được vượt quá 50 người.");
        }
    }

    public double calculateLoyaltyDiscountAmount(Room room, long nights, int loyaltyDiscountPercent) {
        if (room == null || room.getPrice() == null || nights <= 0 || loyaltyDiscountPercent <= 0) {
            return 0.0;
        }
        int clampedPct = Math.max(0, Math.min(50, loyaltyDiscountPercent));
        double roomBase = room.getPrice() * nights;
        return Math.round(roomBase * (clampedPct / 100.0));
    }

    public double calculateServerTotalAmount(Booking request, Room room, long nights, boolean isStaff) {
        return calculateServerTotalAmount(request, room, nights, isStaff, 0);
    }

    public double calculateServerTotalAmount(Booking request, Room room, long nights, boolean isStaff, int loyaltyDiscountPercent) {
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
        double roomBase = roomPrice * nights;
        double loyaltyDiscount = calculateLoyaltyDiscountAmount(room, nights, loyaltyDiscountPercent);
        double minibar = (isStaff && request.getMinibar() != null) ? Math.max(0.0, request.getMinibar()) : 0.0;
        return Math.max(0.0, roomBase - loyaltyDiscount) + addonTotal + minibar;
    }

    private String normalizeExplicitPaymentPlan(Booking request) {
        if (request == null || request.getPaymentPlan() == null || request.getPaymentPlan().isBlank()) {
            return null;
        }
        String normalized = request.getPaymentPlan().trim().toUpperCase(Locale.ROOT);
        if (PLAN_PAY_AT_HOTEL.equals(normalized)
                || PLAN_DEPOSIT_50.equals(normalized)
                || PLAN_PREPAID_100.equals(normalized)) {
            return normalized;
        }
        throw new IllegalArgumentException("Gói thanh toán không hợp lệ: " + request.getPaymentPlan());
    }

    private void validateOnlineDepositMethod(Booking request) {
        String method = (request != null && request.getDepositMethod() != null)
                ? request.getDepositMethod().trim()
                : "";
        if (!METHOD_VIETQR.equalsIgnoreCase(method)) {
            throw new IllegalArgumentException(ONLINE_DEPOSIT_VIETQR_ONLY_ERROR);
        }
    }

    public boolean isPayAtHotelBooking(Booking request, boolean isStaff) {
        if (request == null) {
            return false;
        }
        String explicitPlan = normalizeExplicitPaymentPlan(request);
        if (PLAN_PAY_AT_HOTEL.equals(explicitPlan)) {
            return true;
        }
        if (PLAN_DEPOSIT_50.equals(explicitPlan) || PLAN_PREPAID_100.equals(explicitPlan)) {
            return false;
        }

        String method = request.getDepositMethod() != null ? request.getDepositMethod().trim() : "";
        double requestedDeposit = request.getDepositAmount() != null ? request.getDepositAmount() : 0.0;

        if (!isStaff) {
            if (METHOD_PAY_AT_HOTEL.equalsIgnoreCase(method)) {
                return true;
            }
            if ("Tiền mặt".equalsIgnoreCase(method) && requestedDeposit <= 0.0) {
                return true;
            }
            return method.isEmpty() && requestedDeposit <= 0.0;
        }

        double requestedPaid = request.getPaidAmount() != null ? request.getPaidAmount() : 0.0;
        return requestedDeposit <= 0.0 && requestedPaid <= 0.0;
    }

    public String resolvePaymentPlan(Booking request, boolean isStaff) {
        if (request == null || isPayAtHotelBooking(request, isStaff)) {
            return PLAN_PAY_AT_HOTEL;
        }
        String explicitPlan = normalizeExplicitPaymentPlan(request);
        if (explicitPlan != null) {
            return explicitPlan;
        }
        double requestedDeposit = request.getDepositAmount() != null ? request.getDepositAmount() : 0.0;
        double requestedPaid = request.getPaidAmount() != null ? request.getPaidAmount() : 0.0;
        double upfront = isStaff ? Math.max(requestedDeposit, requestedPaid) : requestedDeposit;
        if (request.getTotalAmount() != null
                && request.getTotalAmount() > 0.0
                && upfront >= request.getTotalAmount()) {
            return PLAN_PREPAID_100;
        }
        return PLAN_DEPOSIT_50;
    }

    public double calculateServerDepositAmount(Booking request, double serverTotalAmount, boolean isStaff) {
        if (request == null) {
            return 0.0;
        }
        double requestedDeposit = request.getDepositAmount() != null ? request.getDepositAmount() : 0.0;
        if (!isStaff) {
            if (isPayAtHotelBooking(request, false)) {
                return 0.0;
            }
            validateOnlineDepositMethod(request);
            if (serverTotalAmount <= 0) {
                return 0.0;
            }
            String explicitPlan = normalizeExplicitPaymentPlan(request);
            double minDeposit;
            if (PLAN_PREPAID_100.equals(explicitPlan)) {
                minDeposit = serverTotalAmount;
            } else if (PLAN_DEPOSIT_50.equals(explicitPlan)) {
                minDeposit = Math.round(serverTotalAmount * DEPOSIT_50_RATE);
            } else {
                minDeposit = Math.round(serverTotalAmount * MIN_VIETQR_DEPOSIT_RATE);
            }
            return Math.min(Math.max(minDeposit, requestedDeposit), serverTotalAmount);
        }
        if (serverTotalAmount <= 0) {
            return 0.0;
        }
        return Math.min(Math.max(0.0, requestedDeposit), serverTotalAmount);
    }

    public boolean isVietQrHoldBooking(Booking request, Room room, long nights, boolean isStaff) {
        return isVietQrHoldBooking(request, room, nights, isStaff, 0);
    }

    public boolean isVietQrHoldBooking(Booking request, Room room, long nights, boolean isStaff, int loyaltyDiscountPercent) {
        if (isStaff || request == null) {
            return false;
        }
        if (isPayAtHotelBooking(request, false)) {
            return false;
        }
        validateOnlineDepositMethod(request);
        double serverTotalAmount = calculateServerTotalAmount(request, room, nights, false, loyaltyDiscountPercent);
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
        return createBookingRecord(
                sagaId, idempotencyKey, request, room, currentUser, isStaff, holdExpiresAt,
                CustomerCrmService.LoyaltyPricingInfo.defaultNew());
    }

    public Booking createBookingRecord(
            String sagaId,
            String idempotencyKey,
            Booking request,
            Room room,
            UserPrincipal currentUser,
            boolean isStaff,
            Instant holdExpiresAt,
            CustomerCrmService.LoyaltyPricingInfo loyaltyInfo) {
        LocalDate[] dates = validateAndParseDates(request, isStaff);
        validateGuestCount(request, room);
        HotelDomainUtils.validateHumanName(request.getCustomerName(), "Tên khách hàng");
        HotelDomainUtils.validatePhone(request.getPhone());
        if (request.getPhone() != null && !request.getPhone().isBlank()) {
            request.setPhone(HotelDomainUtils.canonicalizePhone(request.getPhone()));
        }
        HotelDomainUtils.validateDobAndCccdDate(request.getDob(), request.getCccdDate());
        HotelDomainUtils.validateImagePayload(request.getCccdFront(), 3000000, false, "Ảnh CCCD mặt trước");
        HotelDomainUtils.validateImagePayload(request.getCccdBack(), 3000000, false, "Ảnh CCCD mặt sau");
        HotelDomainUtils.validateFiniteAmount(request.getMinibar(), 0.0, 1_000_000_000.0, "Phí minibar");
        HotelDomainUtils.validateFiniteAmount(request.getDepositAmount(), 0.0, 10_000_000_000.0, "Tiền cọc");
        HotelDomainUtils.validateFiniteAmount(request.getPaidAmount(), 0.0, 10_000_000_000.0, "Số tiền đã thanh toán");
        if (request.getAddons() != null) {
            for (String addon : request.getAddons()) {
                if (addon == null || addon.isBlank()) {
                    throw new IllegalArgumentException("Tên dịch vụ đi kèm không được để trống.");
                }
            }
        }
        if (!HotelDomainUtils.isBlank(request.getCancellationPolicyCode())) {
            String normalizedPolicy = request.getCancellationPolicyCode().trim().toUpperCase(Locale.ROOT);
            if (!ALLOWED_CANCELLATION_POLICIES.contains(normalizedPolicy)) {
                throw new IllegalArgumentException("Chính sách hủy phòng không hợp lệ: " + request.getCancellationPolicyCode());
            }
            request.setCancellationPolicyCode(normalizedPolicy);
        } else {
            request.setCancellationPolicyCode("FLEXIBLE_72H");
        }

        CustomerCrmService.LoyaltyPricingInfo resolvedLoyalty = loyaltyInfo != null
                ? loyaltyInfo
                : CustomerCrmService.LoyaltyPricingInfo.defaultNew();
        int discountPercent = Math.max(0, Math.min(50, resolvedLoyalty.discountPercent()));

        long nights = ChronoUnit.DAYS.between(dates[0], dates[1]);
        double minibar = (isStaff && request.getMinibar() != null) ? Math.max(0.0, request.getMinibar()) : 0.0;
        double loyaltyDiscountAmount = calculateLoyaltyDiscountAmount(room, nights, discountPercent);
        double serverTotalAmount = calculateServerTotalAmount(request, room, nights, isStaff, discountPercent);
        boolean payAtHotel = isPayAtHotelBooking(request, isStaff);
        double clampedDeposit = calculateServerDepositAmount(request, serverTotalAmount, isStaff);

        request.setCheckIn(dates[0].toString());
        request.setCheckOut(dates[1].toString());
        request.setRoomName(room.getName());
        request.setNights((int) nights);
        request.setMinibar(minibar);
        request.setAppliedLoyaltyTier(resolvedLoyalty.effectiveTier());
        request.setLoyaltyDiscountPercent(discountPercent);
        request.setLoyaltyDiscountAmount(loyaltyDiscountAmount);
        request.setTotalAmount(serverTotalAmount);
        request.setDepositAmount(clampedDeposit);
        request.setSagaId(sagaId);
        request.setIdempotencyKey((idempotencyKey != null && !idempotencyKey.isBlank()) ? idempotencyKey.trim() : null);

        // Always reset server-owned lifecycle fields on new booking creation to prevent overposting
        request.setHoldExtensionCount(0);
        request.setCancelReason(null);
        request.setCancelledAt(null);
        request.setRescheduleCount(0);
        request.setPreviousCheckIn(null);
        request.setPreviousCheckOut(null);
        request.setCancellationFee(0.0);
        request.setRefundAmount(0.0);
        request.setRefundStatus("NONE");
        request.setCreditBalance(0.0);
        request.setNoShowAt(null);

        Instant now = Instant.now();
        request.setCreatedAtInstant(now);
        request.setCreatedAt(now.atZone(RoomAvailabilityService.HOTEL_ZONE).format(CREATED_AT_FORMATTER));

        if (!isStaff) {
            if (currentUser != null) {
                request.setUserId(currentUser.getId());
                request.setUsername(currentUser.getUsername());
            }
            if (!payAtHotel && clampedDeposit > 0) {
                request.setPaymentPlan(resolvePaymentPlan(request, false));
                request.setDepositMethod(METHOD_VIETQR);
                request.setGuaranteeType(GUARANTEE_GUARANTEED);
                request.setStatus("Đang giữ chỗ");
                request.setHoldExpiresAt(holdExpiresAt);
            } else {
                request.setDepositAmount(0.0);
                request.setDepositMethod(METHOD_PAY_AT_HOTEL);
                request.setPaymentPlan(PLAN_PAY_AT_HOTEL);
                request.setGuaranteeType(GUARANTEE_NON_GUARANTEED);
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
            String effectiveStatus = (request.getStatus() == null || request.getStatus().isBlank())
                    ? "Chờ check-in"
                    : request.getStatus().trim();
            if (!ALLOWED_INITIAL_STAFF_STATUSES.contains(effectiveStatus)) {
                throw new IllegalArgumentException("Trạng thái khởi tạo đơn đặt phòng không hợp lệ: " + effectiveStatus);
            }
            request.setStatus(effectiveStatus);
            request.setHoldExpiresAt(null);
            if (clampedPaid <= 0.0
                    && !"Đang giữ chỗ".equals(effectiveStatus)
                    && !"Chờ xác nhận thanh toán".equals(effectiveStatus)) {
                request.setDepositAmount(0.0);
                request.setDepositMethod(METHOD_PAY_AT_HOTEL);
                request.setPaymentPlan(PLAN_PAY_AT_HOTEL);
                request.setGuaranteeType(GUARANTEE_NON_GUARANTEED);
            } else {
                if (clampedPaid > 0.0) {
                    request.setDepositAmount(clampedPaid);
                }
                request.setPaymentPlan(resolvePaymentPlan(request, true));
                if (request.getGuaranteeType() == null || request.getGuaranteeType().isBlank()) {
                    double effectiveDeposit = request.getDepositAmount() != null ? request.getDepositAmount() : 0.0;
                    request.setGuaranteeType(
                            Math.max(effectiveDeposit, clampedPaid) > 0.0
                                    ? GUARANTEE_GUARANTEED
                                    : GUARANTEE_NON_GUARANTEED
                    );
                }
            }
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
