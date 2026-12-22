package com.hotel.backend;

import com.hotel.backend.dto.CancellationPreviewDto;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Room;
import com.hotel.backend.services.CancellationPolicyService;
import com.hotel.backend.services.RoomAvailabilityService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CancellationPolicyServiceTest {

    private final CancellationPolicyService service = new CancellationPolicyService();

    private Room room(double price) {
        return Room.builder().id("R-101").name("Deluxe Ocean").price(price).status("Trống").maxGuests(2).build();
    }

    private Booking baseBooking(LocalDate checkIn, LocalDate checkOut, double total, double paid) {
        return Booking.builder()
                .id("BK-1001")
                .roomId("R-101")
                .checkIn(checkIn.toString())
                .checkOut(checkOut.toString())
                .nights((int) (checkOut.toEpochDay() - checkIn.toEpochDay()))
                .totalAmount(total)
                .paidAmount(paid)
                .status("Chờ check-in")
                .guaranteeType(paid > 0 ? "GUARANTEED" : "NON_GUARANTEED")
                .cancellationPolicyCode("FLEXIBLE_72H")
                .loyaltyDiscountPercent(0)
                .rescheduleCount(0)
                .build();
    }

    @Test
    void freeCancellationBefore72HoursRefunds100Percent() {
        LocalDate checkIn = LocalDate.of(2026, 12, 25);
        Booking b = baseBooking(checkIn, checkIn.plusDays(3), 6_000_000, 3_000_000);
        Instant now = checkIn.minusDays(4).atTime(14, 0).atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant();

        CancellationPreviewDto preview = service.evaluateCancellation(b, room(2_000_000), now);

        assertThat(preview.isFreeCancellation()).isTrue();
        assertThat(preview.getPenaltyAmount()).isEqualTo(0.0);
        assertThat(preview.getRefundableAmount()).isEqualTo(3_000_000.0);
        assertThat(preview.isRefundRequired()).isTrue();
    }

    @Test
    void cancellationBetween24And72HoursChargesHalfFirstNight() {
        LocalDate checkIn = LocalDate.of(2026, 12, 25);
        Booking b = baseBooking(checkIn, checkIn.plusDays(3), 6_000_000, 3_000_000);
        Instant checkInInstant = checkIn.atTime(14, 0).atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant();
        Instant now = checkInInstant.minusSeconds(48 * 3600L);

        CancellationPreviewDto preview = service.evaluateCancellation(b, room(2_000_000), now);

        assertThat(preview.isFreeCancellation()).isFalse();
        assertThat(preview.getPenaltyAmount()).isEqualTo(1_000_000.0);
        assertThat(preview.getRefundableAmount()).isEqualTo(2_000_000.0);
    }

    @Test
    void cancellationUnder24HoursChargesFullFirstNightCappedAtPaid() {
        LocalDate checkIn = LocalDate.of(2026, 12, 25);
        Booking b = baseBooking(checkIn, checkIn.plusDays(3), 6_000_000, 1_500_000);
        Instant checkInInstant = checkIn.atTime(14, 0).atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant();
        Instant now = checkInInstant.minusSeconds(12 * 3600L);

        CancellationPreviewDto preview = service.evaluateCancellation(b, room(2_000_000), now);

        assertThat(preview.getPenaltyAmount()).isEqualTo(1_500_000.0);
        assertThat(preview.getRefundableAmount()).isEqualTo(0.0);
        assertThat(preview.isRefundRequired()).isFalse();
    }

    @Test
    void unpaidAndNonRefundablePolicies() {
        LocalDate checkIn = LocalDate.of(2026, 12, 25);
        Instant now = checkIn.minusDays(5).atTime(10, 0).atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant();

        Booking unpaid = baseBooking(checkIn, checkIn.plusDays(2), 4_000_000, 0);
        CancellationPreviewDto unpaidPreview = service.evaluateCancellation(unpaid, room(2_000_000), now);
        assertThat(unpaidPreview.getPenaltyAmount()).isEqualTo(0.0);
        assertThat(unpaidPreview.getRefundableAmount()).isEqualTo(0.0);

        Booking nonRef = baseBooking(checkIn, checkIn.plusDays(2), 4_000_000, 4_000_000);
        nonRef.setCancellationPolicyCode("NON_REFUNDABLE");
        CancellationPreviewDto nonRefPreview = service.evaluateCancellation(nonRef, room(2_000_000), now);
        assertThat(nonRefPreview.getPenaltyAmount()).isEqualTo(4_000_000.0);
        assertThat(nonRefPreview.getRefundableAmount()).isEqualTo(0.0);
    }

    @Test
    void noShowMultiNightPrepaidRetainsFirstNightAndRefundsRemainder() {
        LocalDate checkIn = LocalDate.of(2026, 12, 25);
        Booking prepaid = baseBooking(checkIn, checkIn.plusDays(3), 6_000_000, 6_000_000);

        CancellationPreviewDto preview = service.evaluateNoShow(prepaid, room(2_000_000));

        assertThat(preview.getFirstNightAmount()).isEqualTo(2_000_000.0);
        assertThat(preview.getPenaltyAmount()).isEqualTo(2_000_000.0);
        assertThat(preview.getRefundableAmount()).isEqualTo(4_000_000.0);
        assertThat(preview.isRefundRequired()).isTrue();
    }

    @Test
    void rescheduleEligibilityChecksCustomerWindowAndLimit() {
        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
        LocalDate checkIn = today.plusDays(5);
        Booking booking = baseBooking(checkIn, checkIn.plusDays(2), 4_000_000, 2_000_000);
        Instant now = today.atTime(10, 0).atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant();

        service.validateRescheduleEligibility(booking, checkIn.plusDays(2), checkIn.plusDays(4), false, now);

        // Customer blocked under 24h
        Instant tooClose = checkIn.atTime(14, 0).atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant()
                .minusSeconds(12 * 3600L);
        assertThatThrownBy(() -> service.validateRescheduleEligibility(
                booking, checkIn.plusDays(2), checkIn.plusDays(4), false, tooClose))
                .isInstanceOf(IllegalStateException.class);

        // Staff allowed under 24h
        service.validateRescheduleEligibility(booking, checkIn.plusDays(2), checkIn.plusDays(4), true, tooClose);

        // Customer blocked when reschedule limit reached
        booking.setRescheduleCount(2);
        assertThatThrownBy(() -> service.validateRescheduleEligibility(
                booking, checkIn.plusDays(2), checkIn.plusDays(4), false, now))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void noShowCandidateRespectsGuaranteeTypeAndLateArrivalNote() {
        LocalDate checkIn = LocalDate.of(2026, 12, 21);
        Booking nonGuaranteed = baseBooking(checkIn, checkIn.plusDays(2), 4_000_000, 0);
        Booking guaranteed = baseBooking(checkIn, checkIn.plusDays(2), 4_000_000, 2_000_000);
        Booking lateNote = baseBooking(checkIn, checkIn.plusDays(2), 4_000_000, 0);
        lateNote.setLateArrivalNote("Đáp chuyến bay lúc 23:00");

        Instant at17h = checkIn.atTime(17, 0).atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant();
        Instant at19h = checkIn.atTime(19, 0).atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant();
        Instant nextDay07h = checkIn.plusDays(1).atTime(7, 0).atZone(RoomAvailabilityService.HOTEL_ZONE).toInstant();

        assertThat(service.isNoShowCandidate(nonGuaranteed, at17h)).isFalse();
        assertThat(service.isNoShowCandidate(nonGuaranteed, at19h)).isTrue();

        assertThat(service.isNoShowCandidate(guaranteed, at19h)).isFalse();
        assertThat(service.isNoShowCandidate(guaranteed, nextDay07h)).isTrue();

        assertThat(service.isNoShowCandidate(lateNote, at19h)).isFalse();
        assertThat(service.isNoShowCandidate(lateNote, nextDay07h)).isTrue();
    }
}
