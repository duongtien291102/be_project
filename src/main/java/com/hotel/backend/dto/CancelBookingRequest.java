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
public class CancelBookingRequest {
    @Size(max = 500, message = "Lý do hủy không được vượt quá 500 ký tự")
    private String reason;
    @Size(max = 30, message = "Phương thức xử lý tiền hủy không hợp lệ")
    private String resolution; // "REFUND" | "KEEP_CREDIT"
    @Size(max = 100, message = "Tên ngân hàng không được vượt quá 100 ký tự")
    private String bankName;
    @Size(max = 30, message = "Số tài khoản ngân hàng không được vượt quá 30 ký tự")
    private String bankAccountNo;
    @Size(max = 100, message = "Tên chủ tài khoản không được vượt quá 100 ký tự")
    private String bankAccountName;
    private Boolean waiveFee;
    @PositiveOrZero(message = "Phí hủy điều chỉnh không được âm")
    @DecimalMax(value = "10000000000", message = "Phí hủy điều chỉnh vượt quá giới hạn cho phép")
    private Double overrideFeeAmount;
    @Size(max = 500, message = "Lý do điều chỉnh phí không được vượt quá 500 ký tự")
    private String overrideReason;
}
