package com.hotel.backend.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CustomerNote {
    private String id;
    private String category; // "PREFERENCE" | "CARE" | "COMPLAINT" | "ALERT"
    private String content;
    private String createdById;
    private String createdByName;
    private String createdByRole;
    private Instant createdAt;
}
