package com.hotel.backend.services.saga;

import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.services.RealtimeNotificationService;
import com.hotel.backend.services.RoomAvailabilityService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class SagaEventPublisher {

    private static final DateTimeFormatter HOTEL_DATE_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("HH:mm:ss dd/MM/yyyy").withZone(RoomAvailabilityService.HOTEL_ZONE);

    private final BookingSagaRepository bookingSagaRepository;
    private final RealtimeNotificationService realtimeNotificationService;

    public void recordStep(BookingSaga saga, String stepName, String action, String status, String detail) {
        if (saga.getSteps() == null) {
            saga.setSteps(new ArrayList<>());
        }
        Instant now = Instant.now();
        saga.getSteps().add(BookingSaga.SagaStepLog.builder()
                .stepName(stepName)
                .action(action)
                .status(status)
                .detail(detail)
                .timestamp(now)
                .build());
        saga.setCurrentStep(stepName);
        saga.setUpdatedAt(now);
        bookingSagaRepository.save(saga);
    }

    public void resolveAwaitingCreateBookingSagas(
            String bookingId,
            String targetStatus,
            String failureReason,
            String stepName,
            String action,
            String stepStatus,
            String detail) {
        if (bookingId == null || bookingId.isBlank()) {
            return;
        }
        List<BookingSaga> bookingSagas = bookingSagaRepository.findByBookingIdOrderByCreatedAtDesc(bookingId);
        Instant now = Instant.now();
        for (BookingSaga origin : bookingSagas) {
            if ("CREATE_BOOKING".equals(origin.getSagaType()) && "AWAITING_PAYMENT".equals(origin.getStatus())) {
                if (origin.getSteps() == null) {
                    origin.setSteps(new ArrayList<>());
                }
                origin.getSteps().add(BookingSaga.SagaStepLog.builder()
                        .stepName(stepName)
                        .action(action)
                        .status(stepStatus)
                        .detail(detail)
                        .timestamp(now)
                        .build());
                origin.setCurrentStep(stepName);
                origin.setStatus(targetStatus);
                if (failureReason != null && !failureReason.isBlank()) {
                    origin.setFailureReason(failureReason);
                }
                origin.setUpdatedAt(now);
                bookingSagaRepository.save(origin);
            }
        }
    }

    public void resolveAwaitingSagasCompleted(String bookingId, String detail) {
        resolveAwaitingCreateBookingSagas(
                bookingId,
                "COMPLETED",
                null,
                "CONFIRM_PAYMENT",
                "FORWARD",
                "COMPLETED",
                detail);
    }

    public String formatHotelDateTime(Instant instant) {
        return instant == null ? "" : HOTEL_DATE_TIME_FORMATTER.format(instant);
    }

    public void broadcastBookingEvent(String eventType, Booking booking) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", booking.getId());
        payload.put("roomId", booking.getRoomId());
        payload.put("roomName", booking.getRoomName());
        payload.put("customerName", booking.getCustomerName());
        payload.put("phone", booking.getPhone());
        payload.put("checkIn", booking.getCheckIn());
        payload.put("checkOut", booking.getCheckOut());
        payload.put("totalAmount", booking.getTotalAmount());
        payload.put("depositAmount", booking.getDepositAmount());
        payload.put("depositMethod", booking.getDepositMethod());
        payload.put("status", booking.getStatus());
        payload.put("holdExpiresAt", booking.getHoldExpiresAt());
        payload.put("sagaId", booking.getSagaId());
        payload.put("createdAt", booking.getCreatedAt());
        realtimeNotificationService.broadcast(eventType, payload);
    }

    public void broadcastBookingCreated(Booking booking) {
        broadcastBookingEvent("BOOKING_CREATED", booking);
    }

    public void broadcastBookingUpdated(Booking booking) {
        broadcastBookingEvent("BOOKING_UPDATED", booking);
    }

    public void broadcastRoomUpdated(Room room) {
        realtimeNotificationService.broadcastRoomUpdated(room);
    }

    public void broadcastSagaUpdated(BookingSaga saga) {
        broadcastSagaCompensated(saga);
    }

    public void broadcastSagaCompensated(BookingSaga saga) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", saga.getId());
        payload.put("sagaType", saga.getSagaType());
        payload.put("bookingId", saga.getBookingId());
        payload.put("roomId", saga.getRoomId());
        payload.put("checkIn", saga.getCheckIn());
        payload.put("checkOut", saga.getCheckOut());
        payload.put("status", saga.getStatus());
        payload.put("failureReason", saga.getFailureReason());
        realtimeNotificationService.broadcast("SAGA_COMPENSATED", payload);
    }

    public void broadcastTransactionCreated(Transaction tx) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", tx.getId());
        payload.put("bookingId", tx.getBookingId());
        payload.put("customerName", tx.getCustomerName());
        payload.put("amount", tx.getAmount());
        payload.put("method", tx.getMethod());
        payload.put("status", tx.getStatus());
        payload.put("type", tx.getType());
        payload.put("date", tx.getDate());
        realtimeNotificationService.broadcast("TRANSACTION_CREATED", payload);
    }
}
