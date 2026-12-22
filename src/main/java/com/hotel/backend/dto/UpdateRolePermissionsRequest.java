package com.hotel.backend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.Map;

@Data
public class UpdateRolePermissionsRequest {
    @NotEmpty(message = "Danh sách quyền không được để trống")
    @Size(max = 100, message = "Số lượng quyền vượt quá giới hạn cho phép")
    private Map<
            @NotBlank(message = "Khóa quyền không được để trống")
            @Size(max = 64, message = "Khóa quyền quá dài")
            @Pattern(regexp = "^[a-z][a-z0-9_]{1,63}$", message = "Khóa quyền không hợp lệ")
            String,
            @NotNull(message = "Giá trị quyền không được để trống")
            Boolean> permissions;
}
