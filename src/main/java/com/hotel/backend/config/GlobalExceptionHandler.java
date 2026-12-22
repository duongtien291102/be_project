package com.hotel.backend.config;

import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.dto.BookingConflictPayload;
import com.hotel.backend.exception.BookingConflictException;
import lombok.extern.slf4j.Slf4j;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Pattern VIETNAMESE_DIACRITIC_PATTERN = Pattern.compile(
            "[\\p{InLatin_Extended_Additional}àáâãèéêìíòóôõùúýăđĩũơưÀÁÂÃÈÉÊÌÍÒÓÔÕÙÚÝĂĐĨŨƠƯ]"
    );

    private static final Set<String> CASE_SENSITIVE_TECHNICAL_MARKERS = Set.of(
            "Exception", "NullPointer", "Invalid ObjectId", "hexString", "Bson", "Mongo"
    );

    private static final List<String> CASE_INSENSITIVE_TECHNICAL_MARKERS = List.of(
            "java.", "javax.", "jakarta.", "org.springframework.", "com.mongodb.", "io.jsonwebtoken.",
            "cannot invoke", "for input string", "bad credentials", "access denied",
            "access is denied", "failed to convert"
    );

    private static final Pattern PACKAGE_STACK_PATTERN = Pattern.compile(
            "\\b(?:java|javax|jakarta|org|com|io)\\.[a-z0-9_]+\\.[A-Za-z0-9_$.]+"
    );

    String sanitizeMessage(String rawMessage, String defaultMessage, Exception ex) {
        if (rawMessage == null || rawMessage.isBlank()) {
            return defaultMessage;
        }
        String trimmed = rawMessage.trim();
        if (containsTechnicalMarker(trimmed) || !VIETNAMESE_DIACRITIC_PATTERN.matcher(trimmed).find()) {
            log.warn("Sanitized internal exception message [{}]: {}",
                    ex != null ? ex.getClass().getSimpleName() : "unknown", trimmed);
            return defaultMessage;
        }
        return trimmed;
    }

    private boolean containsTechnicalMarker(String message) {
        for (String marker : CASE_SENSITIVE_TECHNICAL_MARKERS) {
            if (message.contains(marker)) {
                return true;
            }
        }
        String lower = message.toLowerCase(Locale.ROOT);
        for (String marker : CASE_INSENSITIVE_TECHNICAL_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return PACKAGE_STACK_PATTERN.matcher(message).find();
    }

    @ExceptionHandler(BadCredentialsException.class)
    public ResponseEntity<ApiResponse<Void>> handleBadCredentials(BadCredentialsException ex) {
        String message = sanitizeMessage(ex.getMessage(), "Tên đăng nhập hoặc mật khẩu không chính xác.", ex);
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ApiResponse.error(message));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(AccessDeniedException ex) {
        String message = sanitizeMessage(
                ex.getMessage(),
                "Từ chối truy cập: Bạn không có đủ thẩm quyền (Yêu cầu quyền SysAdmin/Admin).",
                ex
        );
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.error(message));
    }

    @ExceptionHandler(BookingConflictException.class)
    public ResponseEntity<ApiResponse<BookingConflictPayload>> handleBookingConflict(BookingConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiResponse.error(ex.getMessage(), ex.getConflictPayload()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalArgument(IllegalArgumentException ex) {
        String message = sanitizeMessage(
                ex.getMessage(),
                "Yêu cầu không hợp lệ. Vui lòng kiểm tra lại thông tin đã nhập.",
                ex
        );
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(message));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalState(IllegalStateException ex) {
        String message = sanitizeMessage(
                ex.getMessage(),
                "Không thể thực hiện thao tác ở trạng thái hiện tại. Vui lòng tải lại trang và thử lại.",
                ex
        );
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiResponse.error(message));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnreadableMessage(HttpMessageNotReadableException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error("Dữ liệu JSON gửi lên không hợp lệ hoặc sai định dạng."));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingParam(MissingServletRequestParameterException ex) {
        log.warn("Missing required request parameter: {}", ex.getParameterName());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error("Thiếu tham số bắt buộc trong yêu cầu. Vui lòng kiểm tra lại."));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        log.warn("Invalid request parameter type for '{}'", ex.getName());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error("Giá trị tham số trong yêu cầu không đúng định dạng."));
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<ApiResponse<Void>> handleNotFound(Exception ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.error("Không tìm thấy tài nguyên hoặc endpoint yêu cầu."));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidationExceptions(MethodArgumentNotValidException ex) {
        String errors = Stream.concat(
                        ex.getBindingResult().getFieldErrors().stream().map(FieldError::getDefaultMessage),
                        ex.getBindingResult().getGlobalErrors().stream().map(ObjectError::getDefaultMessage)
                )
                .filter(msg -> msg != null && !msg.isBlank())
                .distinct()
                .collect(Collectors.joining("; "));
        if (errors.isBlank()) {
            errors = "Dữ liệu đầu vào không hợp lệ.";
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(errors));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(ConstraintViolationException ex) {
        String errors = ex.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage)
                .filter(msg -> msg != null && !msg.isBlank())
                .distinct()
                .collect(Collectors.joining("; "));
        if (errors.isBlank()) {
            errors = "Dữ liệu đầu vào không hợp lệ.";
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(errors));
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodValidation(HandlerMethodValidationException ex) {
        String errors = ex.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream())
                .map(MessageSourceResolvable::getDefaultMessage)
                .filter(msg -> msg != null && !msg.isBlank())
                .distinct()
                .collect(Collectors.joining("; "));
        if (errors.isBlank()) {
            errors = "Tham số đầu vào không hợp lệ.";
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(errors));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleGeneralException(Exception ex) {
        log.error("Unhandled internal exception", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.error("Lỗi hệ thống nội bộ. Vui lòng thử lại sau."));
    }
}
