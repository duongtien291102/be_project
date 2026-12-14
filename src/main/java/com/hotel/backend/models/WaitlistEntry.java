package com.hotel.backend.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "waitlist_entries")
public class WaitlistEntry {
    @Id
    private String id;

    @Indexed
    private String userId;

    private String username;
    private String customerName;
    private String phone;
    private String email;

    @Indexed
    private String roomId;

    private String checkIn;
    private String checkOut;

    /**
     * WAITING, NOTIFIED, CONVERTED, EXPIRED, CANCELLED
     */
    @Indexed
    private String status;

    private Instant priorityExpiresAt;
    private Instant createdAt;
    private Instant updatedAt;
}
