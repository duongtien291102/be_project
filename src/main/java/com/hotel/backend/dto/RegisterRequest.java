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
    @Pattern(
            regexp = "^[A-Za-z0-9._@+-]{3,100}$",
            message = "Tên đăng nhập chỉ chấp nhận chữ cái không dấu, chữ số và ký tự . _ @ + -"
    )
    private String username;

    @NotBlank(message = "Mật khẩu không được để trống")
    @Size(min = 8, max = 100, message = "Mật khẩu phải từ 8 đến 100 ký tự")
    private String password;

    @NotBlank(message = "Họ và tên không được để trống")
    @Size(min = 2, max = 100, message = "Họ và tên phải từ 2 đến 100 ký tự")
    private String fullName;

    @NotBlank(message = "Email không được để trống")
    @Size(max = 150, message = "Email không được vượt quá 150 ký tự")
    @Email(message = "Email không đúng định dạng (VD: user@example.com)")
    @Pattern(
            regexp = "^(\\s*|(?!.*\\.\\.)[^\\s@]+@[^\\s@.]+(?:\\.[^\\s@.]+)*\\.[^\\s@.]{2,})$",
            message = "Email không đúng định dạng (VD: user@example.com)"
    )
    private String email;

    @Size(max = 20, message = "Số điện thoại không hợp lệ")
    @Pattern(
            regexp = "^\\s*(?:(?:\\+84\\s+)?0[0-9]{9}|\\+(?!84\\b)[1-9][0-9]{0,3}\\s+[0-9]{10})?\\s*$",
            message = "Số điện thoại phải gồm mã quốc gia (VD: +84, +1) và đúng 10 chữ số (VD: +84 0987612345)"
    )
    private String phone;
    @Size(max = 20, message = "Ngày sinh không hợp lệ")
    private String dob;
    @Size(max = 20, message = "Giới tính không hợp lệ")
    private String gender;
    @Size(max = 80, message = "Quốc tịch quá dài")
    private String nationality;
    @Size(max = 255, message = "Địa chỉ không được vượt quá 255 ký tự")
    private String address;
    @Size(max = 30, message = "Số CCCD không hợp lệ")
    @Pattern(
            regexp = "^\\s*(?:[0-9]{9}|[0-9]{12})?\\s*$",
            message = "Số CCCD không hợp lệ (chỉ gồm 9 hoặc 12 chữ số)"
    )
    private String cccd;
    @Size(max = 20, message = "Ngày cấp CCCD không hợp lệ")
    private String cccdDate;
    @Size(max = 150, message = "Nơi cấp CCCD quá dài")
    private String cccdPlace;
    @Size(max = 3000000, message = "Ảnh CCCD mặt trước vượt quá dung lượng cho phép (tối đa ~2MB)")
    private String cccdFront;

    @Size(max = 3000000, message = "Ảnh CCCD mặt sau vượt quá dung lượng cho phép (tối đa ~2MB)")
    private String cccdBack;

    @Size(max = 500000, message = "Ảnh đại diện vượt quá dung lượng cho phép")
    private String avatar;
}
