package com.hotel.backend.controllers;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.dto.CustomerCrmUpdateRequest;
import com.hotel.backend.dto.CustomerDetailDto;
import com.hotel.backend.dto.CustomerListResponseDto;
import com.hotel.backend.dto.CustomerNoteRequest;
import com.hotel.backend.dto.CustomerSummaryDto;
import com.hotel.backend.services.CustomerCrmService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;

@RestController
@RequestMapping("/api/public/customers")
@RequiredArgsConstructor
public class CustomerPublicController {

    private final CustomerCrmService customerCrmService;

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'view_customers')")
    @GetMapping
    public ResponseEntity<ApiResponse<CustomerListResponseDto>> getCustomers(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String tier,
            @RequestParam(required = false) String flagStatus,
            @RequestParam(required = false) String segment,
            @RequestParam(required = false) Boolean upcomingBirthday,
            @RequestParam(required = false, defaultValue = "spent") String sortBy) {
        CustomerListResponseDto response = customerCrmService.getCustomerList(
                search, tier, flagStatus, segment, upcomingBirthday, sortBy);
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'view_customers', 'create_booking', 'manage_bookings')")
    @GetMapping("/lookup")
    public ResponseEntity<ApiResponse<CustomerSummaryDto>> lookupCustomer(
            @RequestParam(required = false) String phone,
            @RequestParam(required = false) String cccd) {
        Optional<CustomerSummaryDto> found = customerCrmService.lookupCustomer(phone, cccd);
        return ResponseEntity.ok(ApiResponse.ok(found.orElse(null)));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'view_customers')")
    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<CustomerDetailDto>> getCustomerDetail(@PathVariable String id) {
        return ResponseEntity.ok(ApiResponse.ok(customerCrmService.getCustomerDetail(id)));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'manage_customer_notes', 'manage_customers', 'manage_customer_tier')")
    @PutMapping("/{id}/crm")
    public ResponseEntity<ApiResponse<CustomerDetailDto>> updateCustomerCrm(
            @PathVariable String id,
            @Valid @RequestBody CustomerCrmUpdateRequest request,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        CustomerDetailDto updated = customerCrmService.updateCustomerCrm(id, request, currentUser);
        return ResponseEntity.ok(ApiResponse.ok("Cập nhật thông tin CSKH khách hàng thành công", updated));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'manage_customer_notes', 'manage_customers')")
    @PostMapping("/{id}/notes")
    public ResponseEntity<ApiResponse<CustomerDetailDto>> addCareNote(
            @PathVariable String id,
            @Valid @RequestBody CustomerNoteRequest request,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        CustomerDetailDto updated = customerCrmService.addCareNote(id, request, currentUser);
        return ResponseEntity.ok(ApiResponse.ok("Đã thêm ghi chú CSKH thành công", updated));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'manage_customers')")
    @DeleteMapping("/{id}/notes/{noteId}")
    public ResponseEntity<ApiResponse<CustomerDetailDto>> deleteCareNote(
            @PathVariable String id,
            @PathVariable String noteId,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        CustomerDetailDto updated = customerCrmService.deleteCareNote(id, noteId, currentUser);
        return ResponseEntity.ok(ApiResponse.ok("Đã xóa ghi chú CSKH", updated));
    }
}
