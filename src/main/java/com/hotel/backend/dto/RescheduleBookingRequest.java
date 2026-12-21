package com.hotel.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RescheduleBookingRequest {
    private String newCheckIn;
    private String newCheckOut;
    private String targetRoomId;
    private String overpaymentAction; // "KEEP_CREDIT" | "REFUND"
    private String bankName;
    private String bankAccountNo;
    private String bankAccountName;
    private String note;
}
