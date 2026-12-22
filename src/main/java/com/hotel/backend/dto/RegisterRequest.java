package com.hotel.backend.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class RegisterRequest {

    @NotBlank(message = "Tên đăng nhập không được để trống")
    @Size(min = 3, max = 100, message = "Tên đăng nhập phải từ 3 đến 100 ký tự")
    private String username;

    @NotBlank(message = "Mật khẩu không được để trống")
    @Size(min = 8, message = "Mật khẩu tối thiểu 8 ký tự")
    private String password;

    @NotBlank(message = "Họ và tên không được để trống")
    private String fullName;

    @NotBlank(message = "Email không được để trống")
    @Email(message = "Email không đúng định dạng (VD: user@example.com)")
    @Pattern(
            regexp = "^(\\s*|[^\\s@]+@[^\\s@.]+(?:\\.[^\\s@.]+)*\\.[^\\s@.]{2,})$",
            message = "Email không đúng định dạng (VD: user@example.com)"
    )
    private String email;

    @Size(max = 30, message = "Số điện thoại không được vượt quá 30 ký tự")
    @Pattern(
            regexp = "^\\s*(?:\\+?[\\s(]*(?:\\d[\\s\\-().]*){7,14}\\d)?\\s*$",
            message = "Số điện thoại không hợp lệ (gồm 8–15 chữ số, hỗ trợ định dạng nội địa và quốc tế)"
    )
    private String phone;
    private String dob;
    private String gender;
    private String nationality;
    private String address;
    @Pattern(
            regexp = "^\\s*(?:[0-9]{9}|[0-9]{12})?\\s*$",
            message = "Số CCCD không hợp lệ (chỉ gồm 9 hoặc 12 chữ số)"
    )
    private String cccd;
    private String cccdDate;
    private String cccdPlace;
    @Size(max = 3000000, message = "Ảnh CCCD mặt trước vượt quá dung lượng cho phép (tối đa ~2MB)")
    private String cccdFront;

    @Size(max = 3000000, message = "Ảnh CCCD mặt sau vượt quá dung lượng cho phép (tối đa ~2MB)")
    private String cccdBack;

    @Size(max = 500000, message = "Ảnh đại diện vượt quá dung lượng cho phép")
    private String avatar;
}
