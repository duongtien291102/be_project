package com.hotel.backend.dto;

import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class LateArrivalNoteRequest {
    @Size(max = 500, message = "Ghi chú đến muộn không được vượt quá 500 ký tự")
    private String lateArrivalNote;

    @Size(max = 500, message = "Ghi chú không được vượt quá 500 ký tự")
    private String note;
}
