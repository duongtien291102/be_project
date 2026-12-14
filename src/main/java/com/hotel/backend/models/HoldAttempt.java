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
@Document(collection = "hold_attempts")
public class HoldAttempt {
    @Id
    private String id;

    @Indexed
    private String userId;

    @Indexed
    private String ipAddress;

    private String roomId;
    private String checkIn;
    private String checkOut;
    private String bookingId;

    /**
     * SUCCESS, CONFLICT, RATE_LIMITED, CONCURRENT_LIMIT, BANNED, CAPTCHA_REQUIRED, ERROR
     */
    private String outcome;

    private String reason;
    private Integer trustScoreAtAttempt;

    @Indexed
    private Instant createdAt;
}
