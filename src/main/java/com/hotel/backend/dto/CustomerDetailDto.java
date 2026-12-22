package com.hotel.backend.dto;

import com.hotel.backend.models.Booking;
import com.hotel.backend.models.CustomerNote;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CustomerDetailDto {
    private CustomerSummaryDto profile;
    private String cccdFront;
    private String cccdBack;
    @Builder.Default
    private List<CustomerNote> careNotes = new ArrayList<>();
    @Builder.Default
    private List<Booking> bookings = new ArrayList<>();
}
