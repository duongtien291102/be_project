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
public class RoomCalendarDto {
    private String roomId;
    private String roomName;
    private String from;
    private String to;
    private List<String> bookedDates;
    private List<String> heldDates;
    private List<DateRangeSummary> ranges;
}
