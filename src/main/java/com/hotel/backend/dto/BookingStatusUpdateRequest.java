package com.hotel.backend.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class BookingStatusUpdateRequest {
    @PositiveOrZero(message = "Phí minibar không được âm")
    @DecimalMax(value = "1000000000", message = "Phí minibar vượt quá giới hạn tối đa")
    private Double minibar;
}
