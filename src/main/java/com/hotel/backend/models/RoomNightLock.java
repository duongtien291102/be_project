package com.hotel.backend.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "room_night_locks")
@CompoundIndex(name = "uniq_room_stay_date", def = "{'roomId': 1, 'stayDate': 1}", unique = true)
public class RoomNightLock {
    @Id
    private String id;

    private String roomId;

    /**
     * Format YYYY-MM-DD representing a single occupied night in [checkIn, checkOut).
     */
    private String stayDate;

    private String bookingId;
    private String sagaId;
    private String userId;
    private String clientIp;

    /**
     * "HOLD" or "CONFIRMED".
     */
    private String lockType;

    /**
     * Expiration timestamp for HOLD locks; null for CONFIRMED locks.
     */
    private Instant expiresAt;

    private Instant createdAt;
}
