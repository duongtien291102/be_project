package com.hotel.backend.controllers;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.dto.FinancialSummaryDto;
import com.hotel.backend.dto.PagedResponseDto;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.services.FinancialSummaryService;
import com.hotel.backend.services.TransactionManagementService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/public")
@RequiredArgsConstructor
public class TransactionPublicController {

    private final TransactionManagementService transactionManagementService;
    private final FinancialSummaryService financialSummaryService;

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_CASHIER', 'manage_finances', 'view_revenue')")
    @GetMapping("/transactions")
    public ResponseEntity<ApiResponse<List<Transaction>>> getTransactions(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return ResponseEntity.ok(ApiResponse.ok(transactionManagementService.getTransactions(page, size)));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_CASHIER', 'manage_finances', 'view_revenue')")
    @GetMapping("/transactions/summary")
    public ResponseEntity<ApiResponse<FinancialSummaryDto>> getTransactionsSummary() {
        return ResponseEntity.ok(ApiResponse.ok(financialSummaryService.getFinancialSummary()));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_CASHIER', 'manage_finances', 'view_revenue')")
    @GetMapping("/transactions/paged")
    public ResponseEntity<ApiResponse<PagedResponseDto<Transaction>>> getTransactionsPaged(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String method,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Integer year,
            @RequestParam(required = false) Integer month,
            @RequestParam(required = false) String search) {
        PagedResponseDto<Transaction> paged = financialSummaryService.getPagedTransactions(
                page, size, method, status, year, month, search);
        return ResponseEntity.ok(ApiResponse.ok(paged));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'ROLE_RECEPTIONIST', 'ROLE_CASHIER', 'manage_finances', 'room_checkin_checkout')")
    @PutMapping("/transactions/{id}/confirm")
    public ResponseEntity<ApiResponse<Transaction>> confirmTransaction(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        return transactionManagementService.confirmTransaction(id, currentUser)
                .map(res -> ResponseEntity.ok(ApiResponse.ok(res.message(), res.transaction())))
                .orElse(ResponseEntity.notFound().build());
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/transactions")
    public ResponseEntity<ApiResponse<Transaction>> createTransaction(
            @Valid @RequestBody Transaction tx,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        Transaction saved = transactionManagementService.createTransaction(tx, currentUser);
        return ResponseEntity.ok(ApiResponse.ok("Tạo giao dịch thu chi thành công", saved));
    }
}
