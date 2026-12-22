package com.hotel.backend.dto;

import jakarta.validation.constraints.NotBlank;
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
public class CustomerNoteRequest {
    @NotBlank(message = "Nội dung ghi chú CSKH không được để trống.")
    @Size(max = 1000, message = "Nội dung ghi chú tối đa 1000 ký tự.")
    private String content;

    @Pattern(
            regexp = "^$|^(PREFERENCE|CARE|COMPLAINT|ALERT)$",
            message = "Loại ghi chú không hợp lệ (chấp nhận: PREFERENCE, CARE, COMPLAINT, ALERT)"
    )
    private String category; // "PREFERENCE" | "CARE" | "COMPLAINT" | "ALERT"
}
