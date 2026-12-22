package com.hotel.backend.controllers;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.dto.RefundActionRequest;
import com.hotel.backend.models.RefundRequest;
import com.hotel.backend.services.RefundManagementService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/public/refunds")
@RequiredArgsConstructor
public class RefundPublicController {

    private final RefundManagementService refundManagementService;

    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<ApiResponse<List<RefundRequest>>> listRefunds(
            @RequestParam(required = false) String status,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        return ResponseEntity.ok(ApiResponse.ok(refundManagementService.listRefunds(status, currentUser)));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'approve_refund')")
    @PutMapping("/{id}/approve")
    public ResponseEntity<ApiResponse<RefundRequest>> approveRefund(
            @PathVariable String id,
            @Valid @RequestBody(required = false) RefundActionRequest request,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        RefundRequest saved = refundManagementService.approveRefund(id, request, currentUser);
        return ResponseEntity.ok(ApiResponse.ok("Đã duyệt yêu cầu hoàn tiền", saved));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_CASHIER', 'process_refund', 'manage_finances')")
    @PutMapping("/{id}/complete")
    public ResponseEntity<ApiResponse<RefundRequest>> completeRefund(
            @PathVariable String id,
            @Valid @RequestBody(required = false) RefundActionRequest request,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        RefundRequest saved = refundManagementService.completeRefund(id, request, currentUser);
        return ResponseEntity.ok(ApiResponse.ok("Đã xác nhận chi hoàn tiền thành công", saved));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'approve_refund')")
    @PutMapping("/{id}/reject")
    public ResponseEntity<ApiResponse<RefundRequest>> rejectRefund(
            @PathVariable String id,
            @Valid @RequestBody(required = false) RefundActionRequest request,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        RefundRequest saved = refundManagementService.rejectRefund(id, request, currentUser);
        return ResponseEntity.ok(ApiResponse.ok("Đã từ chối yêu cầu hoàn tiền", saved));
    }
}
