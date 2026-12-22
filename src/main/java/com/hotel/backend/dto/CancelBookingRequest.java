package com.hotel.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CancelBookingRequest {
    private String reason;
    private String resolution; // "REFUND" | "KEEP_CREDIT"
    private String bankName;
    private String bankAccountNo;
    private String bankAccountName;
    private Boolean waiveFee;
    private Double overrideFeeAmount;
    private String overrideReason;
}
