package com.hotel.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DateRangeSummary {
    private String checkIn;
    private String checkOut;
    private String status;
    private Instant holdExpiresAt;
    private String bookingId;
}
