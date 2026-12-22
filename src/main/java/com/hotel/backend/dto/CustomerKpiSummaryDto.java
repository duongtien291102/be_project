package com.hotel.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CustomerKpiSummaryDto {
    private long totalCustomers;
    private long returningCustomers;
    private double retentionRate;
    private long vipAndGoldCount;
    private long upcomingBirthdaysCount;
    private long watchlistCount;
    private long activeStaysCount;
}
