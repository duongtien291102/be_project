package com.hotel.backend.services;

import com.hotel.backend.dto.UserSummaryDto;
import com.hotel.backend.models.Role;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.RoleRepository;
import com.hotel.backend.repositories.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class AdminService {

    private final UserRepository userRepository;
    private final RoleRepository roleRepository;

    private static String normalizeRoleId(String rawId) {
        if (rawId == null) return "";
        String cleaned = rawId.trim().toUpperCase().replaceAll("[^A-Z0-9_]+", "_").replaceAll("^_+|_+$", "");
        if (cleaned.isEmpty()) return "";
        return cleaned.startsWith("ROLE_") ? cleaned : "ROLE_" + cleaned;
    }

    /**
     * Trao quyền / gán roles cho một tài khoản người dùng
     * Chỉ SysAdmin có quyền thực hiện
     */
    public UserSummaryDto grantRolesToUser(String userId, Set<String> newRoles) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy người dùng với ID: " + userId));

        // Chuẩn hóa và kiểm tra sự tồn tại của role
        Set<String> formattedRoles = newRoles.stream()
                .map(AdminService::normalizeRoleId)
                .filter(r -> !r.isEmpty())
                .collect(Collectors.toSet());

        for (String roleId : formattedRoles) {
            if (!roleRepository.existsById(roleId)) {
                throw new IllegalArgumentException("Vai trò không hợp lệ: " + roleId);
            }
        }

        user.setRoles(formattedRoles);
        user.setUpdatedAt(Instant.now());
        User saved = userRepository.save(user);

        return toSummaryDto(saved);
    }

    /**
     * Cấu hình quyền hạn chi tiết cho từng Role trong hệ thống
     * Chỉ SysAdmin có quyền cập nhật ma trận phân quyền của các Role
     */
    public Role updateRolePermissions(String roleId, Map<String, Boolean> newPermissions) {
        String formattedRoleId = normalizeRoleId(roleId);

        Role role = roleRepository.findById(formattedRoleId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy vai trò: " + formattedRoleId));

        // Cập nhật ma trận permissions
        role.getPermissions().putAll(newPermissions);
        return roleRepository.save(role);
    }

    public List<UserSummaryDto> getAllUsers() {
        return getAllUsers(null, null);
    }

    public List<UserSummaryDto> getAllUsers(Integer page, Integer size) {
        if (page != null && size != null) {
            int safePage = Math.max(0, page);
            int safeSize = Math.min(Math.max(1, size), 200);
            return userRepository.findAll(PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt")))
                    .getContent().stream()
                    .map(this::toSummaryDto)
                    .collect(Collectors.toList());
        }
        return userRepository.findAll(PageRequest.of(0, 500, Sort.by(Sort.Direction.DESC, "createdAt")))
                .getContent().stream()
                .map(this::toSummaryDto)
                .collect(Collectors.toList());
    }

    public List<Role> getAllRoles() {
        Map<String, Role> deduped = new LinkedHashMap<>();
        for (Role r : roleRepository.findAll()) {
            if (r == null || r.getId() == null) continue;
            String canonicalId = normalizeRoleId(r.getId());
            if (canonicalId.isEmpty()) continue;
            Role existing = deduped.get(canonicalId);
            if (existing == null || (!existing.getId().startsWith("ROLE_") && r.getId().startsWith("ROLE_"))) {
                deduped.put(canonicalId, r);
            }
        }
        return new ArrayList<>(deduped.values());
    }

    public UserSummaryDto toggleUserActive(String userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy người dùng với ID: " + userId));

        // Không cho phép khóa tài khoản sysadmin hoặc bất kỳ tài khoản nào có quyền ROLE_SYSADMIN
        boolean isSysAdminAccount = "sysadmin".equalsIgnoreCase(user.getUsername())
                || (user.getRoles() != null && user.getRoles().contains("ROLE_SYSADMIN"))
                || "ROLE_SYSADMIN".equalsIgnoreCase(user.getRoleId());
        if (isSysAdminAccount && user.isActive()) {
            throw new IllegalArgumentException("Không thể khóa tài khoản quản trị cấp cao SysAdmin.");
        }

        boolean nextActive = !user.isActive();
        user.setActive(nextActive);
        user.setStatus(nextActive ? "active" : "locked");
        if (!nextActive) {
            user.setTokenVersion(user.getTokenVersion() + 1);
        }
        user.setUpdatedAt(Instant.now());
        User saved = userRepository.save(user);
        return toSummaryDto(saved);
    }

    private UserSummaryDto toSummaryDto(User user) {
        return UserSummaryDto.builder()
                .id(user.getId())
                .username(user.getUsername())
                .fullName(user.getFullName())
                .email(user.getEmail())
                .phone(user.getPhone())
                .roles(user.getRoles())
                .customPermissions(user.getCustomPermissions())
                .active(user.isActive())
                .createdAt(user.getCreatedAt())
                .build();
    }
}
