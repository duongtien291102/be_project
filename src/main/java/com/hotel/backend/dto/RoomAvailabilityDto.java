package com.hotel.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RoomAvailabilityDto {
    private String id;
    private String name;
    private String type;
    private Double price;
    private String status;
    private String image;
    private String beds;
    private String view;
    private String size;
    private Integer maxGuests;
    private String currentGuest;

    private boolean availableForRange;

    /**
     * "AVAILABLE" | "HELD" | "BOOKED" | "OCCUPIED" | "CLEANING" | "MAINTENANCE"
     */
    private String availabilityState;

    private int nights;
    private double estimatedTotal;
    private List<DateRangeSummary> conflictRanges;
    private String nextAvailableDate;
    private Instant holdExpiresAt;
}
