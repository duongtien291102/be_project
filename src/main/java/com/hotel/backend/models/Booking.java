package com.hotel.backend.models;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "bookings")
public class Booking {
    @Id
    @Size(max = 64, message = "Mã đặt phòng quá dài")
    private String id; // e.g. "BK-1082"

    private String userId;
    private String username;

    @NotBlank(message = "Tên khách hàng không được để trống")
    @Size(min = 2, max = 120, message = "Tên khách hàng phải từ 2 đến 120 ký tự")
    private String customerName;

    @Size(max = 20, message = "Số điện thoại không hợp lệ")
    @Pattern(
            regexp = "^\\s*(?:(?:\\+84\\s+)?0[0-9]{9}|\\+(?!84\\b)[1-9][0-9]{0,3}\\s+[0-9]{10})?\\s*$",
            message = "Số điện thoại phải gồm mã quốc gia (VD: +84, +1) và đúng 10 chữ số (VD: +84 0987612345)"
    )
    private String phone;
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
    @Size(max = 20, message = "Ngày sinh không hợp lệ")
    private String dob;

    @Size(max = 3000000, message = "Ảnh CCCD mặt trước vượt quá dung lượng cho phép")
    private String cccdFront;

    @Size(max = 3000000, message = "Ảnh CCCD mặt sau vượt quá dung lượng cho phép")
    private String cccdBack;

    @NotBlank(message = "Mã phòng không được để trống")
    @Size(max = 64, message = "Mã phòng không hợp lệ")
    private String roomId;

    private String roomName;

    @NotBlank(message = "Ngày nhận phòng không được để trống")
    @Size(max = 20, message = "Ngày nhận phòng không hợp lệ")
    private String checkIn;

    @NotBlank(message = "Ngày trả phòng không được để trống")
    @Size(max = 20, message = "Ngày trả phòng không hợp lệ")
    private String checkOut;

    @PositiveOrZero(message = "Số đêm không được âm")
    private Integer nights;

    @Size(max = 20, message = "Tối đa 20 dịch vụ đi kèm")
    private List<@Size(max = 120, message = "Tên dịch vụ đi kèm quá dài") String> addons;

    @PositiveOrZero(message = "Phí minibar không được âm")
    @DecimalMax(value = "1000000000", message = "Phí minibar vượt quá giới hạn tối đa")
    private Double minibar;

    @PositiveOrZero(message = "Tổng tiền không được âm")
    @DecimalMax(value = "10000000000", message = "Tổng tiền vượt quá giới hạn tối đa")
    private Double totalAmount;

    @PositiveOrZero(message = "Tiền cọc không được âm")
    @DecimalMax(value = "10000000000", message = "Tiền cọc vượt quá giới hạn tối đa")
    private Double depositAmount;

    @Size(max = 64, message = "Phương thức đặt cọc không hợp lệ")
    private String depositMethod;
    private String paymentPlan; // "PAY_AT_HOTEL", "DEPOSIT_50", "PREPAID_100"
    private String guaranteeType; // "NON_GUARANTEED", "GUARANTEED"

    @PositiveOrZero(message = "Số tiền đã thanh toán không được âm")
    @DecimalMax(value = "10000000000", message = "Số tiền đã thanh toán vượt quá giới hạn tối đa")
    private Double paidAmount;

    @PositiveOrZero(message = "Số tiền còn lại không được âm")
    @DecimalMax(value = "10000000000", message = "Số tiền còn lại vượt quá giới hạn tối đa")
    private Double remainingAmount;

    private String status; // "Đang giữ chỗ", "Chờ xác nhận thanh toán", "Chờ check-in", "Đã check-in", "Đã hoàn thành", "Đã hủy", "Hết hạn giữ chỗ", "Không đến"
    private String createdAt;
    private Instant createdAtInstant;

    private String sagaId;
    private String idempotencyKey;
    private Instant holdExpiresAt;
    @Builder.Default
    private Integer holdExtensionCount = 0;
    private String cancelReason;
    private Instant cancelledAt;
    private Integer guestCount;

    // Lifecycle: cancellation, reschedule, no-show & refund snapshot fields
    @Builder.Default
    private String cancellationPolicyCode = "FLEXIBLE_72H";
    @Size(max = 500, message = "Ghi chú đến muộn không được vượt quá 500 ký tự")
    private String lateArrivalNote;
    @Builder.Default
    private Integer rescheduleCount = 0;
    private String previousCheckIn;
    private String previousCheckOut;
    @Builder.Default
    private Double cancellationFee = 0.0;
    @Builder.Default
    private Double refundAmount = 0.0;
    @Builder.Default
    private String refundStatus = "NONE"; // "NONE", "PENDING_APPROVAL", "APPROVED", "COMPLETED", "REJECTED", "CREDIT_HELD"
    @Builder.Default
    private Double creditBalance = 0.0;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private List<String> appliedRefundCredits;
    private Instant noShowAt;

    // Loyalty discount snapshot applied server-side when creating the booking
    private String appliedLoyaltyTier;
    @Builder.Default
    private Integer loyaltyDiscountPercent = 0;
    @Builder.Default
    private Double loyaltyDiscountAmount = 0.0;

    @Transient
    private String profileCccdFront;

    @Transient
    private String profileCccdBack;

    @Transient
    private Boolean cccdFromProfile;

    @Transient
    private String customerProfileId;

    @Transient
    private String customerTier;

    @Transient
    private Integer customerCompletedStays;

    @Transient
    private String customerFlagStatus;
}
