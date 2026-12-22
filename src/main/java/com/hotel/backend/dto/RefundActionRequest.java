package com.hotel.backend.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RefundActionRequest {
    @Size(max = 500, message = "Ghi chú không được vượt quá 500 ký tự")
    private String note;
    @PositiveOrZero(message = "Phí khấu trừ điều chỉnh không được âm")
    @DecimalMax(value = "10000000000", message = "Phí khấu trừ điều chỉnh vượt quá giới hạn cho phép")
    private Double overrideFeeAmount;
    @Size(max = 500, message = "Lý do điều chỉnh phí không được vượt quá 500 ký tự")
    private String overrideReason;
    @Size(max = 50, message = "Phương thức hoàn tiền không hợp lệ")
    private String refundMethod;
    @Size(max = 100, message = "Mã giao dịch/UNC không được vượt quá 100 ký tự")
    private String bankTransferRef;
    @Size(max = 500, message = "Lý do từ chối không được vượt quá 500 ký tự")
    private String rejectReason;
}
