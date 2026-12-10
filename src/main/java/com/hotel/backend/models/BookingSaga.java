package com.hotel.backend.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "booking_sagas")
public class BookingSaga {
    @Id
    private String id;

    /**
     * CREATE_BOOKING | CONFIRM_PAYMENT | CANCEL_BOOKING | EXPIRE_HOLD
     */
    private String sagaType;

    private String bookingId;
    private String roomId;
    private String checkIn;
    private String checkOut;
    private String idempotencyKey;

    /**
     * STARTED | AWAITING_PAYMENT | COMPLETED | COMPENSATING | COMPENSATED | FAILED
     */
    private String status;

    private String currentStep;
    private String failureReason;

    @Builder.Default
    private List<SagaStepLog> steps = new ArrayList<>();

    private Instant createdAt;
    private Instant updatedAt;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SagaStepLog {
        private String stepName;

        /**
         * FORWARD | COMPENSATE
         */
        private String action;

        /**
         * STARTED | COMPLETED | FAILED | COMPENSATED
         */
        private String status;

        private String detail;
        private Instant timestamp;
    }
}
