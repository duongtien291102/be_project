package com.hotel.backend.models;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.HashMap;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "roles")
public class Role {

    @Id
    @Size(max = 64, message = "Mã vai trò quá dài")
    private String id; // e.g. "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_USER"

    @NotBlank(message = "Tên vai trò không được để trống")
    @Size(min = 2, max = 100, message = "Tên vai trò phải từ 2 đến 100 ký tự")
    private String name; // e.g. "Quản trị viên hệ thống (SysAdmin)"

    @Size(max = 500, message = "Mô tả vai trò không được vượt quá 500 ký tự")
    private String description;

    @Pattern(regexp = "^$|^#[0-9a-fA-F]{6}$", message = "Mã màu badge phải theo định dạng HEX (#RRGGBB)")
    private String badgeColor;

    @Builder.Default
    @Size(max = 100, message = "Số lượng quyền vượt quá giới hạn cho phép")
    private Map<String, Boolean> permissions = new HashMap<>();
}
