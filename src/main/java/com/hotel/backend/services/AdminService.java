package com.hotel.backend.services;

import com.hotel.backend.dto.UserSummaryDto;
import com.hotel.backend.models.Role;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.RoleRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class AdminService {

    private final UserRepository userRepository;
    private final RoleRepository roleRepository;

    /**
     * Trao quyền / gán roles cho một tài khoản người dùng
     * Chỉ SysAdmin có quyền thực hiện
     */
    public UserSummaryDto grantRolesToUser(String userId, Set<String> newRoles) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy người dùng với ID: " + userId));

        // Chuẩn hóa và kiểm tra sự tồn tại của role
        Set<String> formattedRoles = newRoles.stream()
                .map(HotelDomainUtils::normalizeRoleId)
                .filter(r -> !r.isEmpty())
                .collect(Collectors.toSet());
        if (formattedRoles.isEmpty()) {
            throw new IllegalArgumentException("Danh sách vai trò hợp lệ không được để trống.");
        }

        if (HotelDomainUtils.isSysAdminAccount(user) && !formattedRoles.contains("ROLE_SYSADMIN")) {
            throw new IllegalArgumentException("Không thể thu hồi vai trò ROLE_SYSADMIN của tài khoản SysAdmin.");
        }

        for (String roleId : formattedRoles) {
            if (!roleRepository.existsById(roleId)) {
                throw new IllegalArgumentException("Vai trò không hợp lệ: " + roleId);
            }
        }

        user.setRoles(formattedRoles);
        String primaryRoleId = formattedRoles.contains("ROLE_SYSADMIN")
                ? "ROLE_SYSADMIN"
                : formattedRoles.iterator().next();
        user.setRoleId(primaryRoleId);
        roleRepository.findById(primaryRoleId).ifPresent(r -> user.setRoleName(r.getName()));
        user.setTokenVersion(user.getTokenVersion() + 1);
        user.setUpdatedAt(Instant.now());
        User saved = userRepository.save(user);

        return toSummaryDto(saved);
    }

    /**
     * Cấu hình quyền hạn chi tiết cho từng Role trong hệ thống
     * Chỉ SysAdmin có quyền cập nhật ma trận phân quyền của các Role
     */
    public Role updateRolePermissions(String roleId, Map<String, Boolean> newPermissions) {
        String formattedRoleId = HotelDomainUtils.normalizeRoleId(roleId);
        if (formattedRoleId.isEmpty() || formattedRoleId.length() > 64) {
            throw new IllegalArgumentException("Mã vai trò không hợp lệ.");
        }
        if (newPermissions == null || newPermissions.isEmpty()) {
            throw new IllegalArgumentException("Danh sách quyền không được để trống.");
        }
        for (Map.Entry<String, Boolean> entry : newPermissions.entrySet()) {
            if (entry.getKey() == null || !entry.getKey().matches("^[a-z][a-z0-9_]{1,63}$")) {
                throw new IllegalArgumentException("Khóa quyền không hợp lệ.");
            }
            if (entry.getValue() == null) {
                throw new IllegalArgumentException("Giá trị quyền không được để trống.");
            }
        }

        Role role = roleRepository.findById(formattedRoleId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy vai trò: " + formattedRoleId));

        // Cập nhật ma trận permissions
        role.getPermissions().putAll(newPermissions);
        if ("ROLE_SYSADMIN".equals(formattedRoleId)) {
            role.getPermissions().put("config_permissions", true);
            role.getPermissions().put("manage_staff", true);
            role.getPermissions().put("manage_roles", true);
            role.getPermissions().put("grant_permissions", true);
        }
        return roleRepository.save(role);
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
        return HotelDomainUtils.dedupeRoles(roleRepository.findAll());
    }

    public UserSummaryDto toggleUserActive(String userId) {
        return toggleUserActive(userId, null);
    }

    public UserSummaryDto toggleUserActive(String userId, String actorUserId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy người dùng với ID: " + userId));

        if (actorUserId != null && actorUserId.equals(user.getId()) && user.isActive()) {
            throw new IllegalArgumentException("Không thể tự khóa tài khoản của chính mình.");
        }

        // Không cho phép khóa tài khoản sysadmin hoặc bất kỳ tài khoản nào có quyền ROLE_SYSADMIN
        if (HotelDomainUtils.isSysAdminAccount(user) && user.isActive()) {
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
