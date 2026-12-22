package com.hotel.backend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class WaitlistRequest {
    @NotBlank(message = "Mã phòng không được để trống")
    @Size(max = 64, message = "Mã phòng không hợp lệ")
    private String roomId;

    @NotBlank(message = "Ngày nhận phòng không được để trống")
    @Size(max = 20, message = "Ngày nhận phòng không hợp lệ")
    private String checkIn;

    @NotBlank(message = "Ngày trả phòng không được để trống")
    @Size(max = 20, message = "Ngày trả phòng không hợp lệ")
    private String checkOut;
}
