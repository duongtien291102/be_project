package com.hotel.backend.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class StaffRequest {

    @Pattern(regexp = "^$|^[A-Za-z0-9_-]{1,64}$", message = "Mã nhân viên chỉ chấp nhận chữ, số, _ hoặc -")
    @Size(max = 64, message = "Mã nhân viên quá dài")
    private String id;

    @Pattern(regexp = "^$|^[A-Za-z0-9._@+-]{3,100}$", message = "Tên đăng nhập nhân viên phải từ 3–100 ký tự, không chứa khoảng trắng hoặc ký tự đặc biệt")
    @Size(max = 100, message = "Tên đăng nhập không được vượt quá 100 ký tự")
    private String username;

    @NotBlank(message = "Họ và tên nhân viên không được để trống")
    @Size(min = 2, max = 100, message = "Họ và tên phải từ 2 đến 100 ký tự")
    private String name;

    @Size(max = 100, message = "Họ và tên đầy đủ không được vượt quá 100 ký tự")
    private String fullName;

    @Email(message = "Email nhân viên không đúng định dạng")
    @Pattern(
            regexp = "^(\\s*|(?!.*\\.\\.)[^\\s@]+@[^\\s@.]+(?:\\.[^\\s@.]+)*\\.[^\\s@.]{2,})$",
            message = "Email nhân viên không đúng định dạng (VD: user@example.com)"
    )
    @Size(max = 150, message = "Email quá dài")
    private String email;

    @Size(max = 20, message = "Số điện thoại không hợp lệ")
    @Pattern(
            regexp = "^\\s*(?:(?:\\+84\\s+)?0[0-9]{9}|\\+(?!84\\b)[1-9][0-9]{0,3}\\s+[0-9]{10})?\\s*$",
            message = "Số điện thoại phải gồm mã quốc gia (VD: +84, +1) và đúng 10 chữ số (VD: +84 0987612345)"
    )
    private String phone;

    @NotBlank(message = "Vai trò không được để trống")
    @Size(max = 64, message = "Mã vai trò không hợp lệ")
    private String roleId;

    @Size(max = 120, message = "Tên vai trò quá dài")
    private String roleName;

    @Pattern(regexp = "^$|^(active|locked)$", message = "Trạng thái nhân sự không hợp lệ (active hoặc locked)")
    @Size(max = 30, message = "Trạng thái không hợp lệ")
    private String status;

    private Boolean active;

    @Size(max = 64, message = "Thông tin đăng nhập cuối quá dài")
    private String lastLogin;

    @Pattern(regexp = "^$|.{8,100}", message = "Mật khẩu phải từ 8 đến 100 ký tự")
    private String password;
}
