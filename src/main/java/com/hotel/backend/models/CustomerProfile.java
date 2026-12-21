package com.hotel.backend.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "customer_profiles")
public class CustomerProfile {

    @Id
    private String id; // e.g. "CUS-A1B2C3D4"

    private String userId; // nullable for Walk-in guests without an account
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
    private String cccdFront;
    private String cccdBack;

    // CSKH fields
    @Builder.Default
    private String preferredChannel = "ZALO"; // "ZALO" | "PHONE" | "EMAIL"
    private String companyName;
    private String taxCode;

    @Builder.Default
    private List<String> preferences = new ArrayList<>();

    @Builder.Default
    private String flagStatus = "NORMAL"; // "NORMAL" | "VIP_ATTENTION" | "WATCHLIST"
    private String flagReason;

    @Builder.Default
    private List<CustomerNote> careNotes = new ArrayList<>();

    // Manual Loyalty Tier override (ONLY SYSADMIN / ADMIN)
    private String tierOverride; // null/blank = automatic, else "NEW"|"MEMBER"|"SILVER"|"GOLD"|"VIP"
    private String tierOverrideReason;
    private String tierOverrideBy;
    private Instant tierOverrideAt;

    @CreatedDate
    private Instant createdAt;

    @LastModifiedDate
    private Instant updatedAt;
}
