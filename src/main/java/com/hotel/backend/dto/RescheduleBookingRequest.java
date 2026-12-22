package com.hotel.backend.dto;

import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RescheduleBookingRequest {
    @Size(max = 20, message = "Ngày nhận phòng mới không hợp lệ")
    private String newCheckIn;
    @Size(max = 20, message = "Ngày trả phòng mới không hợp lệ")
    private String newCheckOut;
    @Size(max = 64, message = "Mã phòng mới không hợp lệ")
    private String targetRoomId;
    @Size(max = 30, message = "Phương thức xử lý tiền thừa không hợp lệ")
    private String overpaymentAction; // "KEEP_CREDIT" | "REFUND"
    @Size(max = 100, message = "Tên ngân hàng không được vượt quá 100 ký tự")
    private String bankName;
    @Size(max = 30, message = "Số tài khoản ngân hàng không được vượt quá 30 ký tự")
    private String bankAccountNo;
    @Size(max = 100, message = "Tên chủ tài khoản không được vượt quá 100 ký tự")
    private String bankAccountName;
    @Size(max = 500, message = "Ghi chú không được vượt quá 500 ký tự")
    private String note;
}
