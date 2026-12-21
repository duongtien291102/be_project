package com.hotel.backend.dto;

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
public class CustomerListResponseDto {
    @Builder.Default
    private List<CustomerSummaryDto> items = new ArrayList<>();
    private CustomerKpiSummaryDto kpi;
}
