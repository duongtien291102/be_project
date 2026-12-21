package com.hotel.backend.controllers;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.dto.StaffRequest;
import com.hotel.backend.models.User;
import com.hotel.backend.services.StaffManagementService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/public")
@RequiredArgsConstructor
public class StaffPublicController {

    private final StaffManagementService staffManagementService;

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'view_staff', 'manage_staff', 'config_permissions')")
    @GetMapping("/staff")
    public ResponseEntity<ApiResponse<List<User>>> getStaff(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return ResponseEntity.ok(ApiResponse.ok(staffManagementService.getStaff(page, size)));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_staff')")
    @PostMapping("/staff")
    public ResponseEntity<ApiResponse<User>> saveStaff(
            @Valid @RequestBody StaffRequest staffReq,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        StaffManagementService.StaffSaveResult result = staffManagementService.saveStaff(staffReq, currentUser);
        return ResponseEntity.ok(ApiResponse.ok(result.message(), result.staff()));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_staff')")
    @PatchMapping("/staff/{id}/toggle-status")
    public ResponseEntity<ApiResponse<User>> toggleStaffStatus(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        return staffManagementService.toggleStaffStatus(id, currentUser)
                .map(user -> ResponseEntity.ok(ApiResponse.ok("Cập nhật trạng thái nhân sự thành công", user)))
                .orElse(ResponseEntity.notFound().build());
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_staff')")
    @DeleteMapping("/staff/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteStaff(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        if (!staffManagementService.deleteStaff(id, currentUser)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(ApiResponse.ok("Đã xóa nhân viên thành công", null));
    }
}
