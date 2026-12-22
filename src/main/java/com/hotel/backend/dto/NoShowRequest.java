package com.hotel.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NoShowRequest {
    private String note;
    private Boolean waiveFee;
    private Double overrideFeeAmount;
    private String overrideReason;
    private String bankName;
    private String bankAccountNo;
    private String bankAccountName;
}
