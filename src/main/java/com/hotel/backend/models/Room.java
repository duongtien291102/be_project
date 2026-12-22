package com.hotel.backend.models;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "rooms")
public class Room {
    @Id
    @NotBlank(message = "Số phòng không được để trống")
    @Size(max = 64, message = "Mã phòng không được vượt quá 64 ký tự")
    @Pattern(regexp = "^[A-Za-z0-9_-]{1,64}$", message = "Mã phòng chỉ chấp nhận chữ cái không dấu, chữ số, _ hoặc -")
    private String id; // e.g. "101", "102"

    @NotBlank(message = "Tên phòng không được để trống")
    @Size(min = 2, max = 150, message = "Tên phòng phải từ 2 đến 150 ký tự")
    private String name;

    @NotBlank(message = "Hạng phòng không được để trống")
    @Size(max = 64, message = "Hạng phòng quá dài")
    private String type; // "Standard", "Superior", "Suite", "Villa"

    @NotNull(message = "Giá phòng không được để trống")
    @PositiveOrZero(message = "Giá phòng không được âm")
    @DecimalMax(value = "1000000000", message = "Giá phòng vượt quá giới hạn tối đa")
    private Double price;

    @NotBlank(message = "Trạng thái phòng không được để trống")
    @Pattern(
            regexp = "^(Trống|Đang thuê|Đã đặt|Đang dọn|Bảo trì)$",
            message = "Trạng thái phòng không hợp lệ (chấp nhận: Trống, Đang thuê, Đã đặt, Đang dọn, Bảo trì)"
    )
    private String status; // "Trống", "Đang thuê", "Đã đặt", "Đang dọn", "Bảo trì"

    @Size(max = 3000000, message = "Hình ảnh phòng vượt quá dung lượng cho phép")
    private String image;
    @Size(max = 150, message = "Thông tin giường không được vượt quá 150 ký tự")
    private String beds;
    @Size(max = 150, message = "Thông tin hướng nhìn không được vượt quá 150 ký tự")
    private String view;
    @Size(max = 64, message = "Diện tích phòng không được vượt quá 64 ký tự")
    private String size;

    @Min(value = 1, message = "Số khách tối đa phải ít nhất là 1")
    @Max(value = 50, message = "Số khách tối đa không được vượt quá 50")
    private Integer maxGuests;

    @Size(max = 150, message = "Tên khách hiện tại quá dài")
    private String currentGuest;
    private Instant createdAt;
    private Instant updatedAt;
}
