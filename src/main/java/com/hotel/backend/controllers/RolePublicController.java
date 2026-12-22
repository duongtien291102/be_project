package com.hotel.backend.controllers;

import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.models.Role;
import com.hotel.backend.repositories.RoleRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.AuditLogService;
import com.hotel.backend.services.RealtimeNotificationService;
import com.hotel.backend.utils.HotelDomainUtils;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/public")
@RequiredArgsConstructor
public class RolePublicController {

    private static final Set<String> PROTECTED_SYSTEM_ROLES = Set.of(
            "ROLE_SYSADMIN",
            "ROLE_ADMIN",
            "ROLE_MANAGER",
            "ROLE_RECEPTIONIST",
            "ROLE_CASHIER",
            "ROLE_HOUSEKEEPING",
            "ROLE_USER"
    );

    private final RoleRepository roleRepository;
    private final UserRepository userRepository;
    private final RealtimeNotificationService realtimeNotificationService;
    private final AuditLogService auditLogService;

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'ROLE_MANAGER', 'view_staff', 'manage_staff', 'config_permissions')")
    @GetMapping("/roles")
    public ResponseEntity<ApiResponse<List<Role>>> getRoles() {
        return ResponseEntity.ok(ApiResponse.ok(HotelDomainUtils.dedupeRoles(roleRepository.findAll())));
    }

    @PreAuthorize("hasRole('SYSADMIN')")
    @PutMapping("/roles/{id}")
    public ResponseEntity<ApiResponse<Role>> updateRole(
            @PathVariable String id,
            @Valid @RequestBody Role role) {
        String canonicalId = HotelDomainUtils.normalizeRoleId(id);
        if (canonicalId.isEmpty() || canonicalId.length() > 64) {
            throw new IllegalArgumentException("Mã vai trò không hợp lệ (tối đa 64 ký tự).");
        }
        if (role.getPermissions() != null) {
            for (Map.Entry<String, Boolean> entry : role.getPermissions().entrySet()) {
                if (entry.getKey() == null || !entry.getKey().matches("^[a-z][a-z0-9_]{1,63}$")) {
                    throw new IllegalArgumentException("Khóa quyền không hợp lệ.");
                }
                if (entry.getValue() == null) {
                    throw new IllegalArgumentException("Giá trị quyền không được để trống.");
                }
            }
        }
        if ("ROLE_SYSADMIN".equals(canonicalId) && role.getPermissions() != null) {
            role.getPermissions().put("config_permissions", true);
            role.getPermissions().put("manage_staff", true);
            role.getPermissions().put("manage_roles", true);
            role.getPermissions().put("grant_permissions", true);
        }
        boolean isNewRole = !roleRepository.existsById(canonicalId);
        role.setId(canonicalId);
        Role saved = roleRepository.save(role);
        Map<String, Object> rolePayload = new LinkedHashMap<>();
        rolePayload.put("id", saved.getId());
        rolePayload.put("name", saved.getName() != null ? saved.getName() : saved.getId());
        realtimeNotificationService.broadcast("ROLES_UPDATED", rolePayload);
        String roleLabel = saved.getName() != null ? saved.getName() : saved.getId();
        auditLogService.log(
                isNewRole ? "CREATE_ROLE" : "UPDATE_ROLE_PERMISSIONS",
                "ROLE",
                saved.getId(),
                (isNewRole ? "Tạo mới vai trò " : "Cập nhật quyền hạn cho vai trò ") + roleLabel
        );
        return ResponseEntity.ok(ApiResponse.ok(
                isNewRole ? "Tạo vai trò mới thành công" : "Cập nhật vai trò phân quyền thành công",
                saved));
    }

    @PreAuthorize("hasRole('SYSADMIN')")
    @DeleteMapping("/roles/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteRole(@PathVariable String id) {
        String canonicalId = HotelDomainUtils.normalizeRoleId(id);
        if (canonicalId.isEmpty()) {
            throw new IllegalArgumentException("Mã vai trò không hợp lệ.");
        }
        if (PROTECTED_SYSTEM_ROLES.contains(canonicalId)) {
            throw new IllegalArgumentException("Không thể xóa vai trò hệ thống mặc định: " + canonicalId);
        }

        Role existing = roleRepository.findById(canonicalId)
                .orElseGet(() -> !canonicalId.equals(id) ? roleRepository.findById(id).orElse(null) : null);
        if (existing == null) {
            return ResponseEntity.notFound().build();
        }

        long assignedCount = userRepository.findAll().stream()
                .filter(u -> {
                    if (u.getRoleId() != null && canonicalId.equals(HotelDomainUtils.normalizeRoleId(u.getRoleId()))) {
                        return true;
                    }
                    return u.getRoles() != null && u.getRoles().stream()
                            .anyMatch(r -> canonicalId.equals(HotelDomainUtils.normalizeRoleId(r)));
                })
                .count();
        if (assignedCount > 0) {
            throw new IllegalStateException(
                    "Không thể xóa vai trò " + existing.getId()
                            + " vì vẫn còn " + assignedCount + " nhân sự/tài khoản đang sử dụng.");
        }

        roleRepository.deleteById(existing.getId());
        Map<String, Object> rolePayload = new LinkedHashMap<>();
        rolePayload.put("id", existing.getId());
        rolePayload.put("deleted", true);
        realtimeNotificationService.broadcast("ROLES_UPDATED", rolePayload);
        String roleLabel = existing.getName() != null ? existing.getName() : existing.getId();
        auditLogService.log(
                "DELETE_ROLE",
                "ROLE",
                existing.getId(),
                "Xóa vai trò " + roleLabel + " (" + existing.getId() + ")"
        );
        return ResponseEntity.ok(ApiResponse.ok("Đã xóa vai trò thành công", null));
    }
}
