package com.hotel.backend.dto;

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
    private String preferredChannel;
    private String companyName;
    private String taxCode;
    private List<String> preferences;
    private String flagStatus;
    private String flagReason;
    private String tierOverride;
    private String tierOverrideReason;
    private Boolean clearTierOverride;
}
