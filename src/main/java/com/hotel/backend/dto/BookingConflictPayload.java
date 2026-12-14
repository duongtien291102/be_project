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
public class BookingConflictPayload {
    private String roomId;
    private String requestedCheckIn;
    private String requestedCheckOut;
    private List<String> conflictingDates;
    private String nextAvailableDate;
    private List<RoomAvailabilityDto> alternativeRooms;
    @Builder.Default
    private boolean waitlistEligible = true;
}
