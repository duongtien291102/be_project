package com.hotel.backend.services;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.StaffRequest;
import com.hotel.backend.models.Role;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.RoleRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class StaffManagementService {

    public record StaffSaveResult(User staff, String message) {
    }

    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final PasswordEncoder passwordEncoder;
    private final RealtimeNotificationService realtimeNotificationService;
    private final AuditLogService auditLogService;

    public User sanitizeStaffForResponse(User user) {
        if (user == null) {
            return null;
        }
        return User.builder()
                .id(user.getId())
                .username(user.getUsername())
                .fullName(user.getFullName())
                .name(user.getName())
                .roleId(user.getRoleId())
                .roleName(user.getRoleName())
                .department(user.getDepartment())
                .avatar(user.getAvatar())
                .shift(user.getShift())
                .joinDate(user.getJoinDate())
                .notes(user.getNotes())
                .status(user.getStatus())
                .email(user.getEmail())
                .phone(user.getPhone())
                .lastLogin(user.getLastLogin())
                .roles(user.getRoles())
                .customPermissions(user.getCustomPermissions())
                .active(user.isActive())
                .createdAt(user.getCreatedAt())
                .updatedAt(user.getUpdatedAt())
                .build();
    }

    public List<User> getStaff(Integer page, Integer size) {
        int safePage = page != null ? Math.max(0, page) : 0;
        int safeSize = size != null ? Math.min(Math.max(1, size), 200) : 500;
        var pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt"));
        return userRepository.findAll(pageable).getContent().stream()
                .filter(u -> {
                    boolean isOnlyUser = u.getRoles() != null && !u.getRoles().isEmpty()
                            && u.getRoles().stream().allMatch("ROLE_USER"::equals);
                    return !isOnlyUser && !"ROLE_USER".equals(u.getRoleId());
                })
                .map(this::sanitizeStaffForResponse)
                .toList();
    }

    public StaffSaveResult saveStaff(StaffRequest staffReq, UserPrincipal currentUser) {
        boolean callerIsSysAdmin = HotelDomainUtils.hasAnyAuthority(currentUser, "ROLE_SYSADMIN");
        String requestedRoleId = staffReq.getRoleId().trim();
        String mappedRole = HotelDomainUtils.normalizeRoleId(requestedRoleId);
        if (mappedRole.isEmpty()) {
            throw new IllegalArgumentException("Vai trò nhân viên không hợp lệ.");
        }
        if ("ROLE_USER".equals(mappedRole)) {
            throw new IllegalArgumentException("Không thể gán vai trò khách hàng cho tài khoản nhân sự.");
        }
        if (!roleRepository.existsById(mappedRole)) {
            throw new IllegalArgumentException("Vai trò không tồn tại trong hệ thống.");
        }
        if (("ROLE_SYSADMIN".equals(mappedRole) || "ROLE_ADMIN".equals(mappedRole)) && !callerIsSysAdmin) {
            throw new AccessDeniedException("Chỉ tài khoản SysAdmin mới được phép gán vai trò ROLE_SYSADMIN hoặc ROLE_ADMIN.");
        }
        HotelDomainUtils.validateHumanName(staffReq.getName(), "Họ và tên nhân viên");
        HotelDomainUtils.validateHumanName(staffReq.getFullName(), "Họ và tên đầy đủ");
        HotelDomainUtils.validateEmailStrict(staffReq.getEmail());
        HotelDomainUtils.validatePhone(staffReq.getPhone());
        HotelDomainUtils.validateTrimmedPassword(staffReq.getPassword(), 8, 100, "Mật khẩu");
        if (!HotelDomainUtils.isBlank(staffReq.getStatus())) {
            String normalizedStatus = staffReq.getStatus().trim().toLowerCase();
            if (!"active".equals(normalizedStatus) && !"locked".equals(normalizedStatus)) {
                throw new IllegalArgumentException("Trạng thái nhân sự không hợp lệ (chấp nhận: active hoặc locked).");
            }
        }

        if (!HotelDomainUtils.isBlank(staffReq.getId())) {
            var existingOpt = userRepository.findById(staffReq.getId());
            if (existingOpt.isPresent()) {
                User saved = updateExistingStaff(existingOpt.get(), staffReq, currentUser, callerIsSysAdmin, requestedRoleId, mappedRole);
                return new StaffSaveResult(sanitizeStaffForResponse(saved), "Cập nhật thông tin nhân sự thành công");
            }
        }

        User saved = createNewStaff(staffReq, requestedRoleId, mappedRole);
        return new StaffSaveResult(sanitizeStaffForResponse(saved), "Lưu thông tin nhân sự thành công");
    }

    public Optional<User> toggleStaffStatus(String id, UserPrincipal currentUser) {
        return userRepository.findById(id).map(user -> {
            boolean callerIsSysAdmin = HotelDomainUtils.hasAnyAuthority(currentUser, "ROLE_SYSADMIN");
            if (HotelDomainUtils.isSysAdminAccount(user) && user.isActive()) {
                throw new IllegalArgumentException("Không thể tạm khóa tài khoản SysAdmin.");
            }
            if (!callerIsSysAdmin && HotelDomainUtils.isAdminOrSysAdminAccount(user)) {
                throw new AccessDeniedException("Chỉ SysAdmin mới được thay đổi trạng thái tài khoản Admin.");
            }
            if (currentUser != null && user.getId().equals(currentUser.getId())) {
                throw new IllegalArgumentException("Không thể tự khóa tài khoản của chính mình.");
            }
            boolean newActive = !user.isActive();
            user.setActive(newActive);
            user.setStatus(newActive ? "active" : "locked");
            if (!newActive) {
                user.setTokenVersion(user.getTokenVersion() + 1);
            }
            user.setUpdatedAt(Instant.now());
            userRepository.save(user);
            realtimeNotificationService.broadcastStaffUpdated(user);
            auditLogService.log(
                    "TOGGLE_STAFF_STATUS",
                    "STAFF",
                    user.getId(),
                    (newActive ? "Mở khóa tài khoản nhân sự " : "Tạm khóa tài khoản nhân sự ") + user.getUsername()
            );
            return sanitizeStaffForResponse(user);
        });
    }

    public boolean deleteStaff(String id, UserPrincipal currentUser) {
        User target = userRepository.findById(id).orElse(null);
        if (target == null) {
            return false;
        }
        boolean callerIsSysAdmin = HotelDomainUtils.hasAnyAuthority(currentUser, "ROLE_SYSADMIN");
        if (HotelDomainUtils.isSysAdminAccount(target)) {
            throw new IllegalArgumentException("Không thể xóa tài khoản quản trị cấp cao SysAdmin.");
        }
        if (!callerIsSysAdmin && HotelDomainUtils.isAdminOrSysAdminAccount(target)) {
            throw new AccessDeniedException("Chỉ SysAdmin mới được xóa tài khoản Quản trị viên (Admin).");
        }
        if (currentUser != null && target.getId().equals(currentUser.getId())) {
            throw new IllegalArgumentException("Không thể tự xóa tài khoản của chính mình.");
        }
        userRepository.deleteById(id);
        realtimeNotificationService.broadcast("STAFF_DELETED", Map.of("id", id));
        auditLogService.log(
                "DELETE_STAFF",
                "STAFF",
                id,
                "Xóa nhân sự " + (target.getUsername() != null ? target.getUsername() : id)
        );
        return true;
    }

    private User updateExistingStaff(
            User existing,
            StaffRequest staffReq,
            UserPrincipal currentUser,
            boolean callerIsSysAdmin,
            String requestedRoleId,
            String mappedRole) {
        if (HotelDomainUtils.isSysAdminAccount(existing) && !callerIsSysAdmin) {
            throw new AccessDeniedException("Bạn không có quyền chỉnh sửa tài khoản SysAdmin.");
        }
        if (!callerIsSysAdmin && HotelDomainUtils.isAdminOrSysAdminAccount(existing)) {
            throw new AccessDeniedException("Chỉ tài khoản SysAdmin mới được chỉnh sửa tài khoản Quản trị viên (Admin).");
        }
        if (!callerIsSysAdmin && currentUser != null && existing.getId().equals(currentUser.getId())) {
            throw new AccessDeniedException("Bạn không được tự chỉnh sửa vai trò hoặc thông tin phân quyền của chính mình.");
        }
        if (HotelDomainUtils.isSysAdminAccount(existing) && !"ROLE_SYSADMIN".equals(mappedRole)) {
            throw new IllegalArgumentException("Không thể hạ cấp vai trò của tài khoản SysAdmin.");
        }

        String resolvedName = staffReq.getName().trim();
        existing.setName(resolvedName);
        existing.setFullName(!HotelDomainUtils.isBlank(staffReq.getFullName())
                ? staffReq.getFullName().trim() : resolvedName);

        if (!HotelDomainUtils.isBlank(staffReq.getUsername())) {
            String nextUsername = staffReq.getUsername().trim();
            if (!nextUsername.equals(existing.getUsername())
                    && userRepository.findByUsername(nextUsername)
                    .filter(other -> !other.getId().equals(existing.getId()))
                    .isPresent()) {
                throw new IllegalArgumentException("Tên đăng nhập nhân viên đã tồn tại trong hệ thống.");
            }
            existing.setUsername(nextUsername);
        }
        if (!HotelDomainUtils.isBlank(staffReq.getEmail())) {
            String nextEmail = staffReq.getEmail().trim();
            if (!nextEmail.equalsIgnoreCase(existing.getEmail())
                    && userRepository.findByEmailIgnoreCase(nextEmail)
                    .filter(other -> !other.getId().equals(existing.getId()))
                    .isPresent()) {
                throw new IllegalArgumentException("Email nhân viên đã tồn tại trong hệ thống.");
            }
            existing.setEmail(nextEmail);
        }
        if (staffReq.getPhone() != null) {
            existing.setPhone(HotelDomainUtils.canonicalizePhone(staffReq.getPhone()));
        }

        String previousRoleId = HotelDomainUtils.normalizeRoleId(existing.getRoleId());
        existing.setRoleId(mappedRole);
        existing.setRoles(HotelDomainUtils.isSysAdminAccount(existing)
                ? Set.of("ROLE_SYSADMIN", "ROLE_ADMIN")
                : Set.of(mappedRole));

        String resolvedRoleName = roleRepository.findById(mappedRole)
                .map(Role::getName)
                .orElse(staffReq.getRoleName() != null ? staffReq.getRoleName() : requestedRoleId);
        existing.setRoleName(resolvedRoleName);

        if (!HotelDomainUtils.isBlank(staffReq.getStatus())) {
            if (HotelDomainUtils.isSysAdminAccount(existing) && "locked".equalsIgnoreCase(staffReq.getStatus())) {
                throw new IllegalArgumentException("Không thể khóa tài khoản SysAdmin.");
            }
            existing.setStatus(staffReq.getStatus());
            existing.setActive(!"locked".equalsIgnoreCase(staffReq.getStatus()));
        } else if (staffReq.getActive() != null) {
            if (HotelDomainUtils.isSysAdminAccount(existing) && !staffReq.getActive()) {
                throw new IllegalArgumentException("Không thể khóa tài khoản SysAdmin.");
            }
            existing.setActive(staffReq.getActive());
            existing.setStatus(staffReq.getActive() ? "active" : "locked");
        }

        boolean shouldBumpTokenVersion = !mappedRole.equals(previousRoleId);
        if (!HotelDomainUtils.isBlank(staffReq.getPassword())) {
            existing.setPassword(passwordEncoder.encode(staffReq.getPassword()));
            shouldBumpTokenVersion = true;
        }
        if (!existing.isActive() || shouldBumpTokenVersion) {
            existing.setTokenVersion(existing.getTokenVersion() + 1);
        }
        existing.setUpdatedAt(Instant.now());
        User saved = userRepository.save(existing);
        realtimeNotificationService.broadcastStaffUpdated(saved);
        auditLogService.log(
                "UPDATE_STAFF",
                "STAFF",
                saved.getId(),
                "Cập nhật nhân sự " + saved.getUsername() + " (Vai trò: " + saved.getRoleName() + ")"
        );
        return saved;
    }

    private User createNewStaff(StaffRequest staffReq, String requestedRoleId, String mappedRole) {
        if (HotelDomainUtils.isBlank(staffReq.getPassword())) {
            throw new IllegalArgumentException("Vui lòng nhập mật khẩu (tối thiểu 8 ký tự) cho nhân viên mới.");
        }

        String staffId = (!HotelDomainUtils.isBlank(staffReq.getId()) && !userRepository.existsById(staffReq.getId()))
                ? staffReq.getId().trim()
                : HotelDomainUtils.generateUniqueId("NV-", userRepository::existsById);

        String username = !HotelDomainUtils.isBlank(staffReq.getUsername())
                ? staffReq.getUsername().trim()
                : (!HotelDomainUtils.isBlank(staffReq.getEmail())
                        ? staffReq.getEmail().trim()
                        : staffId.toLowerCase());

        if (userRepository.existsByUsername(username)) {
            throw new IllegalArgumentException("Tên đăng nhập nhân viên đã tồn tại trong hệ thống.");
        }
        if (!HotelDomainUtils.isBlank(staffReq.getEmail())
                && (userRepository.existsByEmailIgnoreCase(staffReq.getEmail().trim())
                || userRepository.existsByEmail(staffReq.getEmail().trim()))) {
            throw new IllegalArgumentException("Email nhân viên đã tồn tại trong hệ thống.");
        }

        String resolvedName = staffReq.getName().trim();
        String resolvedRoleName = roleRepository.findById(mappedRole)
                .map(Role::getName)
                .orElse(staffReq.getRoleName() != null ? staffReq.getRoleName() : requestedRoleId);
        boolean isActive = staffReq.getStatus() != null
                ? !"locked".equalsIgnoreCase(staffReq.getStatus())
                : (staffReq.getActive() == null || staffReq.getActive());

        User newStaff = User.builder()
                .id(staffId)
                .username(username)
                .password(passwordEncoder.encode(staffReq.getPassword()))
                .name(resolvedName)
                .fullName(!HotelDomainUtils.isBlank(staffReq.getFullName()) ? staffReq.getFullName().trim() : resolvedName)
                .email(staffReq.getEmail() != null ? staffReq.getEmail().trim() : null)
                .phone(HotelDomainUtils.canonicalizePhone(staffReq.getPhone()))
                .roleId(mappedRole)
                .roleName(resolvedRoleName)
                .roles(Set.of(mappedRole))
                .status(isActive ? "active" : "locked")
                .active(isActive)
                .lastLogin("Chưa đăng nhập")
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        User saved = userRepository.save(newStaff);
        realtimeNotificationService.broadcastStaffUpdated(saved);
        auditLogService.log(
                "CREATE_STAFF",
                "STAFF",
                saved.getId(),
                "Thêm nhân sự mới " + saved.getUsername() + " (Vai trò: " + saved.getRoleName() + ")"
        );
        return saved;
    }
}
