package com.hotel.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CustomerSummaryDto {
    private String id;
    private String userId;
    private String username;
    private String fullName;
    private String phone;
    private String normalizedPhone;
    private String email;
    private String dob;
    private String gender;
    private String nationality;
    private String address;
    private String cccd;
    private String cccdDate;
    private String cccdPlace;
    private boolean hasAccount;
    private boolean hasCccdImages;

    private String computedTier;
    private String tierOverride;
    private String tierOverrideReason;
    private String tierOverrideBy;
    private Instant tierOverrideAt;
    private String effectiveTier;
    private int discountPercent;

    private boolean returningGuest;
    private int totalBookings;
    private int completedStays;
    private int activeBookings;
    private int cancelledCount;
    private int expiredHoldCount;
    private int noShowCount;
    private int totalNights;
    private double totalSpent;
    private double averageSpend;
    private String lastStayDate;
    private String favoriteRoomType;
    private String favoriteAddon;

    private int trustScore;
    private boolean upcomingBirthday;
    private Integer daysUntilBirthday;

    private String flagStatus;
    private String flagReason;
    @Builder.Default
    private List<String> preferences = new ArrayList<>();
    private String preferredChannel;
    private String companyName;
    private String taxCode;
    private int notesCount;

    private Instant createdAt;
    private Instant updatedAt;
}
