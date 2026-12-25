package com.hotel.backend.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RoomCleaningStatusRequest {

    @Size(max = 32, message = "Trạng thái dọn phòng quá dài")
    @Pattern(
            regexp = "^(Trống|Đang dọn|Bảo trì)$",
            message = "Trạng thái dọn phòng không hợp lệ (chỉ chấp nhận: Trống, Đang dọn, Bảo trì)"
    )
    private String status;
}
