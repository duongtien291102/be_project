package com.hotel.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RefundActionRequest {
    private String note;
    private Double overrideFeeAmount;
    private String overrideReason;
    private String refundMethod;
    private String bankTransferRef;
    private String rejectReason;
}
