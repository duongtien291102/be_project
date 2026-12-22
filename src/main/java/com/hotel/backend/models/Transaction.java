package com.hotel.backend.models;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "transactions")
public class Transaction {
    @Id
    @Size(max = 64, message = "Mã giao dịch quá dài")
    private String id; // e.g. "TX-701"
    @Size(max = 64, message = "Mã đặt phòng quá dài")
    private String bookingId;

    @NotBlank(message = "Tên khách hàng không được để trống")
    @Size(max = 120, message = "Tên khách hàng không được vượt quá 120 ký tự")
    private String customerName;

    @NotBlank(message = "Loại/nội dung giao dịch không được để trống")
    @Size(max = 200, message = "Nội dung giao dịch không được vượt quá 200 ký tự")
    private String type; // e.g. "Đặt cọc giữ phòng 50%", "Tiền phòng", "Thanh toán toàn bộ 100%"

    @Size(max = 30, message = "Danh mục giao dịch không hợp lệ")
    private String category; // "SERVICE", "ROOM", "DEPOSIT", "REFUND", "PENALTY", "ADJUSTMENT"

    @Builder.Default
    @Size(max = 10, message = "Chiều giao dịch không hợp lệ")
    private String direction = "IN"; // "IN" (thu vào) or "OUT" (chi hoàn tiền)

    @Size(max = 64, message = "Mã yêu cầu hoàn tiền quá dài")
    private String refundRequestId;
    @Size(max = 100, message = "Mã tham chiếu ngân hàng quá dài")
    private String referenceCode; // Mã giao dịch ngân hàng / UNC

    @NotBlank(message = "Phương thức thanh toán không được để trống")
    @Size(max = 64, message = "Phương thức thanh toán quá dài")
    private String method; // "VietQR", "Tiền mặt", "Thẻ tín dụng"

    @NotNull(message = "Số tiền giao dịch không được để trống")
    @PositiveOrZero(message = "Số tiền giao dịch không được âm")
    @DecimalMax(value = "10000000000", message = "Số tiền giao dịch vượt quá giới hạn tối đa")
    private Double amount;

    @Size(max = 64, message = "Ngày giao dịch quá dài")
    private String date; // "09/10/2026 14:30"
    @Min(value = 1900, message = "Năm giao dịch không hợp lệ")
    @Max(value = 2200, message = "Năm giao dịch không hợp lệ")
    private Integer year; // 2026
    @Min(value = 1, message = "Tháng giao dịch phải từ 1 đến 12")
    @Max(value = 12, message = "Tháng giao dịch phải từ 1 đến 12")
    private Integer month; // 1-12
    @Size(max = 120, message = "Tên nhân viên quá dài")
    private String staff; // "Cổng Online VietQR", "Phạm Đăng Khoa", ...
    @Size(max = 64, message = "Trạng thái giao dịch quá dài")
    private String status; // "Đã hoàn tất", "Chờ xác nhận", "Thành công"
    private Instant createdAtInstant;
}
