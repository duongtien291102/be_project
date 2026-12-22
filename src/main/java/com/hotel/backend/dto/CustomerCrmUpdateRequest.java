package com.hotel.backend.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CustomerCrmUpdateRequest {
    @Size(max = 30, message = "Kênh liên hệ ưu tiên không hợp lệ")
    private String preferredChannel;
    @Size(max = 150, message = "Tên công ty không được vượt quá 150 ký tự")
    private String companyName;
    @Size(max = 30, message = "Mã số thuế không được vượt quá 30 ký tự")
    @Pattern(
            regexp = "^\\s*(?:\\d{10}(?:-\\d{3})?)?\\s*$",
            message = "Mã số thuế không hợp lệ (gồm 10 chữ số hoặc định dạng 10-3 chữ số)"
    )
    private String taxCode;
    @Size(max = 30, message = "Tối đa 30 sở thích/thẻ khách hàng")
    private List<@Size(max = 60, message = "Mỗi thẻ sở thích tối đa 60 ký tự") String> preferences;
    @Size(max = 30, message = "Trạng thái cờ khách hàng không hợp lệ")
    private String flagStatus;
    @Size(max = 500, message = "Lý do gắn cờ không được vượt quá 500 ký tự")
    private String flagReason;
    @Size(max = 30, message = "Hạng thành viên ghi đè không hợp lệ")
    private String tierOverride;
    @Size(max = 500, message = "Lý do ghi đè hạng thành viên không được vượt quá 500 ký tự")
    private String tierOverrideReason;
    private Boolean clearTierOverride;
}
