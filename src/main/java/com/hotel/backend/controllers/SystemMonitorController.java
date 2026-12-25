package com.hotel.backend.controllers;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.models.AuditLog;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.services.AuditLogService;
import com.hotel.backend.services.HoldCircuitBreakerService;
import com.hotel.backend.services.RealtimeNotificationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

@RestController
@RequestMapping("/api/public")
@RequiredArgsConstructor
public class SystemMonitorController {

    private final RealtimeNotificationService realtimeNotificationService;
    private final BookingSagaRepository bookingSagaRepository;
    private final AuditLogService auditLogService;
    private final HoldCircuitBreakerService holdCircuitBreakerService;

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_RECEPTIONIST', 'ROLE_CASHIER', 'manage_bookings', 'manage_finances', 'room_checkin_checkout')")
    @GetMapping(value = "/notifications/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamNotifications(
            @AuthenticationPrincipal UserPrincipal user) {
        return realtimeNotificationService.subscribe(user);
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'config_permissions')")
    @GetMapping("/sagas")
    public ResponseEntity<ApiResponse<List<BookingSaga>>> getBookingSagas() {
        return ResponseEntity.ok(ApiResponse.ok(bookingSagaRepository.findTop100ByOrderByCreatedAtDesc()));
    }

    @PreAuthorize("hasRole('SYSADMIN')")
    @GetMapping("/audit-logs")
    public ResponseEntity<ApiResponse<List<AuditLog>>> getAuditLogs(
            @RequestParam(required = false) String entityType,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "200") int limit) {
        return ResponseEntity.ok(ApiResponse.ok(auditLogService.findRecentLogs(entityType, action, search, limit)));
    }

    @PreAuthorize("hasAnyRole('SYSADMIN', 'ADMIN', 'MANAGER')")
    @GetMapping("/circuit-breaker/status")
    public ResponseEntity<ApiResponse<HoldCircuitBreakerService.CircuitSnapshot>> getCircuitBreakerStatus() {
        return ResponseEntity.ok(ApiResponse.ok(holdCircuitBreakerService.getSnapshot()));
    }
}
