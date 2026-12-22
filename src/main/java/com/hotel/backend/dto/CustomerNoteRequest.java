package com.hotel.backend.dto;

import jakarta.validation.constraints.NotBlank;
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

    private String category; // "PREFERENCE" | "CARE" | "COMPLAINT" | "ALERT"
}
