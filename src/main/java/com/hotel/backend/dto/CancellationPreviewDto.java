package com.hotel.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CancellationPreviewDto {
    private String bookingId;
    private String bookingStatus;
    private String policyCode;
    private String policyLabel;
    private long hoursUntilCheckIn;
    private double paidAmount;
    private double firstNightAmount;
    private double penaltyAmount;
    private double refundableAmount;
    private boolean freeCancellation;
    private boolean creditEligible;
    private boolean refundRequired;
    private String explanation;
}
