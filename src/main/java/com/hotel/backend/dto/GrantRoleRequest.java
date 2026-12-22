package com.hotel.backend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.Set;

@Data
public class GrantRoleRequest {
    @NotEmpty(message = "Danh sách vai trò không được để trống")
    @Size(max = 10, message = "Chỉ được gán tối đa 10 vai trò cho một tài khoản")
    private Set<@NotBlank(message = "Mã vai trò không được để trống") @Size(max = 64, message = "Mã vai trò quá dài") String> roles;
}
