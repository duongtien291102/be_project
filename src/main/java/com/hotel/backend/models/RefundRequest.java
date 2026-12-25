package com.hotel.backend.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "refund_requests")
public class RefundRequest {
    @Id
    private String id; // e.g. "RF-A1B2C3D4"

    @com.fasterxml.jackson.annotation.JsonIgnore
    @org.springframework.data.annotation.Version
    private Long version;

    private String bookingId;
    private String userId;
    private String customerName;
    private String phone;
    private String roomId;
    private String roomName;

    private String reasonType; // "CANCELLATION" | "NO_SHOW" | "RESCHEDULE_OVERPAYMENT"
    private String policyCode;

    private Double originalPaidAmount;
    private Double penaltyAmount;
    private Double refundableAmount;

    @Builder.Default
    private boolean overrideApplied = false;
    private String overrideReason;

    private String refundMethod; // "VietQR" | "Chuyển khoản" | "Tiền mặt" | "CREDIT_VOUCHER"
    private String bankName;
    private String bankAccountNo;
    private String bankAccountName;

    @Builder.Default
    private String status = "PENDING_APPROVAL"; // "PENDING_APPROVAL" | "APPROVED" | "COMPLETED" | "REJECTED" | "CANCELLED"

    private String requestedBy;
    private Instant requestedAt;
    private String requestNote;

    private String approvedBy;
    private Instant approvedAt;
    private String approvalNote;

    private String processedBy;
    private Instant processedAt;
    private String bankTransferRef;
    private String payoutNote;
    private String refundTransactionId;

    private String rejectedBy;
    private Instant rejectedAt;
    private String rejectReason;

    private Instant createdAt;
    private Instant updatedAt;
}
