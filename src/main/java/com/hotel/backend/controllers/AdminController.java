package com.hotel.backend.controllers;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.dto.GrantRoleRequest;
import com.hotel.backend.dto.UpdateRolePermissionsRequest;
import com.hotel.backend.dto.UserSummaryDto;
import com.hotel.backend.models.Role;
import com.hotel.backend.services.AdminService;
import com.hotel.backend.services.AuditLogService;
import com.hotel.backend.services.RealtimeNotificationService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminController {

    private final AdminService adminService;
    private final RealtimeNotificationService realtimeNotificationService;
    private final AuditLogService auditLogService;

    /**
     * Trao quyền / gán vai trò cho người dùng
     * CHỈ SYSADMIN MỚI CÓ QUYỀN
     */
    @PreAuthorize("hasRole('SYSADMIN')")
    @PostMapping("/roles/grant-to-user/{userId}")
    public ResponseEntity<ApiResponse<UserSummaryDto>> grantRolesToUser(
            @PathVariable String userId,
            @Valid @RequestBody GrantRoleRequest request) {
        UserSummaryDto updated = adminService.grantRolesToUser(userId, request.getRoles());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", updated.getId() != null ? updated.getId() : userId);
        payload.put("name", updated.getFullName() != null ? updated.getFullName() : updated.getUsername());
        realtimeNotificationService.broadcast("STAFF_UPDATED", payload);
        auditLogService.log(
                "GRANT_USER_ROLE",
                "STAFF",
                userId,
                "Cấp vai trò " + request.getRoles() + " cho tài khoản " + (updated.getUsername() != null ? updated.getUsername() : userId)
        );
        return ResponseEntity.ok(ApiResponse.ok("SysAdmin đã trao quyền / cập nhật vai trò thành công cho người dùng", updated));
    }

    /**
     * Cập nhật chi tiết ma trận quyền hạn cho một Role
     * CHỈ SYSADMIN MỚI CÓ QUYỀN
     */
    @PreAuthorize("hasRole('SYSADMIN')")
    @PutMapping("/roles/{roleId}/permissions")
    public ResponseEntity<ApiResponse<Role>> updateRolePermissions(
            @PathVariable String roleId,
            @Valid @RequestBody UpdateRolePermissionsRequest request) {
        Role updated = adminService.updateRolePermissions(roleId, request.getPermissions());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", updated.getId() != null ? updated.getId() : roleId);
        payload.put("name", updated.getName() != null ? updated.getName() : roleId);
        realtimeNotificationService.broadcast("ROLES_UPDATED", payload);
        auditLogService.log(
                "UPDATE_ROLE_PERMISSIONS",
                "ROLE",
                roleId,
                "Cập nhật ma trận quyền hạn cho vai trò " + roleId
        );
        return ResponseEntity.ok(ApiResponse.ok("SysAdmin đã cập nhật quyền hạn cho vai trò: " + roleId, updated));
    }

    /**
     * Lấy danh sách tất cả các Role cùng cấu hình quyền hạn
     */
    @PreAuthorize("hasAnyRole('SYSADMIN', 'ADMIN')")
    @GetMapping("/roles")
    public ResponseEntity<ApiResponse<List<Role>>> getAllRoles() {
        return ResponseEntity.ok(ApiResponse.ok(adminService.getAllRoles()));
    }

    /**
     * Lấy danh sách tất cả tài khoản người dùng
     */
    @PreAuthorize("hasAnyRole('SYSADMIN', 'ADMIN')")
    @GetMapping("/users")
    public ResponseEntity<ApiResponse<List<UserSummaryDto>>> getAllUsers(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return ResponseEntity.ok(ApiResponse.ok(adminService.getAllUsers(page, size)));
    }

    /**
     * Khóa / Mở khóa tài khoản
     */
    @PreAuthorize("hasAnyRole('SYSADMIN', 'ADMIN')")
    @PatchMapping("/users/{userId}/toggle-status")
    public ResponseEntity<ApiResponse<UserSummaryDto>> toggleUserStatus(
            @PathVariable String userId,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        UserSummaryDto updated = adminService.toggleUserActive(userId, currentUser != null ? currentUser.getId() : null);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", updated.getId() != null ? updated.getId() : userId);
        payload.put("name", updated.getFullName() != null ? updated.getFullName() : updated.getUsername());
        realtimeNotificationService.broadcast("STAFF_UPDATED", payload);
        auditLogService.log(
                "TOGGLE_STAFF_STATUS",
                "STAFF",
                userId,
                "Đổi trạng thái hoạt động tài khoản " + (updated.getUsername() != null ? updated.getUsername() : userId)
        );
        return ResponseEntity.ok(ApiResponse.ok("Đã cập nhật trạng thái hoạt động của tài khoản", updated));
    }
}
