package com.hotel.backend.services;

import com.hotel.backend.dto.CancellationPreviewDto;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Room;
import com.hotel.backend.utils.HotelDomainUtils;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

@Service
public class CancellationPolicyService {

    public static final String POLICY_FLEXIBLE_72H = "FLEXIBLE_72H";
    public static final String POLICY_NON_REFUNDABLE = "NON_REFUNDABLE";

    public static final int CHECKIN_HOUR = 14;
    public static final long FREE_CANCEL_HOURS = 72L;
    public static final long LATE_CANCEL_HOURS = 24L;
    public static final long CUSTOMER_RESCHEDULE_MIN_HOURS = 24L;
    public static final int MAX_CUSTOMER_RESCHEDULES = 2;
    public static final long MAX_RESCHEDULE_HORIZON_DAYS = 90L;
    public static final long MAX_BOOKING_NIGHTS = 90L;
    public static final int NON_GUARANTEED_RELEASE_HOUR = 18;
    public static final int GUARANTEED_NIGHT_AUDIT_HOUR = 6;
    public static final long REINSTATE_WINDOW_HOURS = 24L;

    public String resolvePolicyCode(Booking booking) {
        if (booking == null || HotelDomainUtils.isBlank(booking.getCancellationPolicyCode())) {
            return POLICY_FLEXIBLE_72H;
        }
        String code = booking.getCancellationPolicyCode().trim().toUpperCase();
        return POLICY_NON_REFUNDABLE.equals(code) ? POLICY_NON_REFUNDABLE : POLICY_FLEXIBLE_72H;
    }

    public String resolvePolicyLabel(String policyCode) {
        return POLICY_NON_REFUNDABLE.equals(policyCode)
                ? "Không hoàn tiền (Non-Refundable)"
                : "Linh hoạt 72 giờ (Flexible 72h)";
    }

    public Instant computeStandardCheckInInstant(String checkInIso) {
        LocalDate checkInDate = HotelDomainUtils.parseLocalDate(checkInIso);
        if (checkInDate == null) {
            return null;
        }
        return checkInDate.atTime(CHECKIN_HOUR, 0).atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant();
    }

    public long computeHoursUntilCheckIn(Booking booking, Instant now) {
        Instant checkInInstant = booking != null ? computeStandardCheckInInstant(booking.getCheckIn()) : null;
        if (checkInInstant == null || now == null) {
            return 0L;
        }
        long minutes = Duration.between(now, checkInInstant).toMinutes();
        return (long) Math.floor(minutes / 60.0);
    }

    public double computeFirstNightAmount(Booking booking, Room room) {
        if (booking == null) {
            return 0.0;
        }
        double total = booking.getTotalAmount() != null ? Math.max(0.0, booking.getTotalAmount()) : 0.0;
        int nights = booking.getNights() != null && booking.getNights() > 0 ? booking.getNights() : 1;
        double rawFirstNight;
        if (room != null && room.getPrice() != null && room.getPrice() > 0.0) {
            int discountPct = booking.getLoyaltyDiscountPercent() != null
                    ? Math.max(0, Math.min(50, booking.getLoyaltyDiscountPercent()))
                    : 0;
            rawFirstNight = Math.round(room.getPrice() * (1.0 - discountPct / 100.0));
        } else {
            rawFirstNight = Math.round(total / nights);
        }
        return total > 0.0 ? Math.min(total, Math.max(0.0, rawFirstNight)) : Math.max(0.0, rawFirstNight);
    }

    public CancellationPreviewDto evaluateCancellation(Booking booking, Room room, Instant now) {
        if (booking == null) {
            throw new IllegalArgumentException("Thông tin đơn đặt phòng không hợp lệ.");
        }
        String status = booking.getStatus();
        String policyCode = resolvePolicyCode(booking);
        double paidAmount = booking.getPaidAmount() != null ? Math.max(0.0, booking.getPaidAmount()) : 0.0;
        double firstNight = computeFirstNightAmount(booking, room);
        long hoursUntilCheckIn = computeHoursUntilCheckIn(booking, now);

        double penalty;
        boolean freeCancellation = false;
        String explanation;

        if ("Đang giữ chỗ".equals(status) || paidAmount <= 0.0) {
            penalty = 0.0;
            freeCancellation = true;
            explanation = "Đơn chưa phát sinh thanh toán xác nhận — hủy miễn phí, không cần hoàn tiền.";
        } else if (POLICY_NON_REFUNDABLE.equals(policyCode)) {
            penalty = paidAmount;
            explanation = "Đơn thuộc gói Không hoàn tiền (Non-Refundable): giữ lại 100% số tiền đã thanh toán.";
        } else if (hoursUntilCheckIn >= FREE_CANCEL_HOURS) {
            penalty = 0.0;
            freeCancellation = true;
            explanation = "Hủy trước giờ nhận phòng từ 72 giờ trở lên: miễn phí hủy, hoàn 100% số tiền đã thanh toán.";
        } else if (hoursUntilCheckIn >= LATE_CANCEL_HOURS) {
            penalty = Math.min(paidAmount, Math.round(firstNight * 0.5));
            explanation = "Hủy trong khoảng 24h – dưới 72h trước giờ nhận phòng: phí hủy 50% tiền đêm đầu tiên.";
        } else {
            penalty = Math.min(paidAmount, firstNight);
            explanation = "Hủy dưới 24h trước giờ nhận phòng: phí hủy 100% tiền đêm đầu tiên (hoặc tối đa tiền đã thanh toán).";
        }

        double refundable = Math.max(0.0, paidAmount - penalty);

        return CancellationPreviewDto.builder()
                .bookingId(booking.getId())
                .bookingStatus(status)
                .policyCode(policyCode)
                .policyLabel(resolvePolicyLabel(policyCode))
                .hoursUntilCheckIn(hoursUntilCheckIn)
                .paidAmount(paidAmount)
                .firstNightAmount(firstNight)
                .penaltyAmount(penalty)
                .refundableAmount(refundable)
                .freeCancellation(freeCancellation)
                .creditEligible(paidAmount > 0.0 && !"Đang giữ chỗ".equals(status))
                .refundRequired(refundable > 0.0)
                .explanation(explanation)
                .build();
    }

    public CancellationPreviewDto evaluateNoShow(Booking booking, Room room) {
        if (booking == null) {
            throw new IllegalArgumentException("Thông tin đơn đặt phòng không hợp lệ.");
        }
        String policyCode = resolvePolicyCode(booking);
        double paidAmount = booking.getPaidAmount() != null ? Math.max(0.0, booking.getPaidAmount()) : 0.0;
        double firstNight = computeFirstNightAmount(booking, room);

        double penalty;
        String explanation;
        if (paidAmount <= 0.0) {
            penalty = 0.0;
            explanation = "Đơn không đặt cọc (PAY_AT_HOTEL): giải phóng phòng ngay, không phát sinh hoàn tiền.";
        } else if (POLICY_NON_REFUNDABLE.equals(policyCode)) {
            penalty = paidAmount;
            explanation = "Khách không đến (gói Non-Refundable): giữ lại 100% số tiền đã thanh toán.";
        } else {
            penalty = Math.min(paidAmount, firstNight);
            explanation = "Khách không đến (No-Show): thu phí 100% tiền đêm đầu tiên, phần thanh toán còn lại (nếu có) được chuyển vào quy trình hoàn tiền.";
        }

        double refundable = Math.max(0.0, paidAmount - penalty);
        return CancellationPreviewDto.builder()
                .bookingId(booking.getId())
                .bookingStatus(booking.getStatus())
                .policyCode(policyCode)
                .policyLabel(resolvePolicyLabel(policyCode))
                .hoursUntilCheckIn(0L)
                .paidAmount(paidAmount)
                .firstNightAmount(firstNight)
                .penaltyAmount(penalty)
                .refundableAmount(refundable)
                .freeCancellation(false)
                .creditEligible(false)
                .refundRequired(refundable > 0.0)
                .explanation(explanation)
                .build();
    }

    public void validateRescheduleEligibility(
            Booking booking,
            LocalDate newCheckIn,
            LocalDate newCheckOut,
            boolean isStaff,
            Instant now) {
        if (booking == null) {
            throw new IllegalArgumentException("Không tìm thấy đơn đặt phòng.");
        }
        String status = booking.getStatus();
        if (isStaff) {
            if (!"Chờ check-in".equals(status) && !"Chờ xác nhận thanh toán".equals(status)) {
                throw new IllegalStateException(
                        "Chỉ có thể đổi lịch cho đơn đang ở trạng thái 'Chờ check-in' hoặc 'Chờ xác nhận thanh toán' (hiện tại: '" + status + "').");
            }
        } else {
            if (!"Chờ check-in".equals(status)) {
                throw new IllegalStateException(
                        "Khách hàng chỉ có thể tự đổi lịch cho đơn đang ở trạng thái 'Chờ check-in' (hiện tại: '" + status + "').");
            }
        }

        if (newCheckIn == null || newCheckOut == null || !newCheckOut.isAfter(newCheckIn)) {
            throw new IllegalArgumentException("Ngày trả phòng mới phải sau ngày nhận phòng mới ít nhất 1 đêm.");
        }
        long newNights = ChronoUnit.DAYS.between(newCheckIn, newCheckOut);
        if (newNights > MAX_BOOKING_NIGHTS) {
            throw new IllegalArgumentException("Thời gian lưu trú tối đa là " + MAX_BOOKING_NIGHTS + " đêm.");
        }

        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
        if (!isStaff) {
            if (newCheckIn.isBefore(today)) {
                throw new IllegalArgumentException("Ngày nhận phòng mới không được ở trong quá khứ.");
            }
            if (newCheckIn.isAfter(today.plusDays(MAX_RESCHEDULE_HORIZON_DAYS))) {
                throw new IllegalArgumentException(
                        "Ngày nhận phòng mới chỉ được đổi trong vòng " + MAX_RESCHEDULE_HORIZON_DAYS + " ngày tới.");
            }
            int currentCount = booking.getRescheduleCount() != null ? booking.getRescheduleCount() : 0;
            if (currentCount >= MAX_CUSTOMER_RESCHEDULES) {
                throw new IllegalStateException(
                        "Đơn đặt phòng đã đạt giới hạn tự đổi lịch (" + MAX_CUSTOMER_RESCHEDULES + " lần). Vui lòng liên hệ lễ tân để được hỗ trợ.");
            }
            long hoursUntilOldCheckIn = computeHoursUntilCheckIn(booking, now);
            if (hoursUntilOldCheckIn < CUSTOMER_RESCHEDULE_MIN_HOURS) {
                throw new IllegalStateException(
                        "Chỉ được tự đổi lịch trước giờ nhận phòng ít nhất " + CUSTOMER_RESCHEDULE_MIN_HOURS + " giờ. Vui lòng liên hệ lễ tân để được duyệt ngoại lệ.");
            }
        }
    }

    public boolean isNoShowCandidate(Booking booking, Instant now) {
        if (booking == null || now == null || !"Chờ check-in".equals(booking.getStatus())) {
            return false;
        }
        LocalDate checkInDate = HotelDomainUtils.parseLocalDate(booking.getCheckIn());
        if (checkInDate == null) {
            return false;
        }
        boolean guaranteed = "GUARANTEED".equalsIgnoreCase(booking.getGuaranteeType())
                || (booking.getPaidAmount() != null && booking.getPaidAmount() > 0.0);
        boolean hasLateArrival = !HotelDomainUtils.isBlank(booking.getLateArrivalNote());

        Instant cutoff = (guaranteed || hasLateArrival)
                ? checkInDate.plusDays(1).atTime(GUARANTEED_NIGHT_AUDIT_HOUR, 0)
                        .atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant()
                : checkInDate.atTime(NON_GUARANTEED_RELEASE_HOUR, 0)
                        .atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant();
        return !now.isBefore(cutoff);
    }
}
