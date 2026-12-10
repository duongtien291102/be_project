package com.hotel.backend.exception;

import com.hotel.backend.dto.BookingConflictPayload;
import lombok.Getter;

@Getter
public class BookingConflictException extends RuntimeException {
    private final BookingConflictPayload conflictPayload;

    public BookingConflictException(String message, BookingConflictPayload conflictPayload) {
        super(message);
        this.conflictPayload = conflictPayload;
    }

    public BookingConflictException(String message, BookingConflictPayload conflictPayload, Throwable cause) {
        super(message, cause);
        this.conflictPayload = conflictPayload;
    }
}
