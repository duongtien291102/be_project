package com.hotel.backend.config;

import com.hotel.backend.models.Role;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.RoleRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class DataInitializer implements CommandLineRunner {

    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final PasswordEncoder passwordEncoder;

    @Value("${app.sysadmin.username:sysadmin}")
    private String sysadminUsername;

    @Value("${app.sysadmin.password:}")
    private String sysadminPassword;

    @Value("${app.sysadmin.email:sysadmin@grandhotel.vn}")
    private String sysadminEmail;

    @Value("${app.sysadmin.fullName:Hệ Thống Quản Trị Cấp Cao (SysAdmin)}")
    private String sysadminFullName;

    @Override
    public void run(String... args) {
        initRoles();
        migrateLegacyRolesAndUsers();
        ensureCustomerCrmPermissions();
        ensureRefundPermissions();
        initSysAdmin();
    }

    private static Map<String, Boolean> makeMap(Object... entries) {
        Map<String, Boolean> map = new HashMap<>();
        for (int i = 0; i < entries.length; i += 2) {
            map.put((String) entries[i], (Boolean) entries[i + 1]);
        }
        return map;
    }

    private void initRoles() {
        createRoleIfNotFound("ROLE_SYSADMIN", "Quản Trị Viên Hệ Thống (SysAdmin)",
                "Toàn quyền quản trị hệ thống, cấp phát quyền hạn và phân công vai trò cho mọi tài khoản",
                "#b91c1c", makeMap(
                        "manage_roles", true,
                        "grant_permissions", true,
                        "view_kpi", true,
                        "view_revenue", true,
                        "manage_rooms", true,
                        "room_checkin_checkout", true,
                        "room_cleaning", true,
                        "manage_bookings", true,
                        "create_booking", true,
                        "cancel_booking", true,
                        "manage_finances", true,
                        "approve_refund", true,
                        "process_refund", true,
                        "view_customers", true,
                        "manage_customer_notes", true,
                        "manage_customers", true,
                        "manage_customer_tier", true,
                        "view_staff", true,
                        "manage_staff", true,
                        "config_permissions", true,
                        "system_reset", true
                ));

        createRoleIfNotFound("ROLE_ADMIN", "Giám Đốc / Tổng Quản Lý",
                "Toàn quyền điều hành hoạt động kinh doanh khách sạn",
                "#dc2626", makeMap(
                        "view_kpi", true,
                        "view_revenue", true,
                        "manage_rooms", true,
                        "room_checkin_checkout", true,
                        "room_cleaning", true,
                        "manage_bookings", true,
                        "create_booking", true,
                        "cancel_booking", true,
                        "manage_finances", true,
                        "approve_refund", true,
                        "process_refund", true,
                        "view_customers", true,
                        "manage_customer_notes", true,
                        "manage_customers", true,
                        "manage_customer_tier", true,
                        "view_staff", true,
                        "manage_staff", true,
                        "config_permissions", true,
                        "system_reset", true
                ));

        createRoleIfNotFound("ROLE_MANAGER", "Quản Lý Lễ Tân",
                "Quản lý hoạt động sảnh, buồng phòng và nhân sự trực ban",
                "#d97706", makeMap(
                        "view_kpi", true,
                        "view_revenue", true,
                        "manage_rooms", true,
                        "room_checkin_checkout", true,
                        "room_cleaning", true,
                        "manage_bookings", true,
                        "create_booking", true,
                        "cancel_booking", true,
                        "manage_finances", true,
                        "approve_refund", true,
                        "process_refund", true,
                        "view_customers", true,
                        "manage_customer_notes", true,
                        "manage_customers", true,
                        "manage_customer_tier", false,
                        "view_staff", true,
                        "manage_staff", false,
                        "config_permissions", false,
                        "system_reset", false
                ));

        createRoleIfNotFound("ROLE_RECEPTIONIST", "Nhân Viên Lễ Tân",
                "Thực hiện đặt phòng, check-in, check-out và thu tiền khách lẻ",
                "#2563eb", makeMap(
                        "view_kpi", true,
                        "view_revenue", false,
                        "manage_rooms", false,
                        "room_checkin_checkout", true,
                        "room_cleaning", false,
                        "manage_bookings", true,
                        "create_booking", true,
                        "cancel_booking", false,
                        "manage_finances", true,
                        "approve_refund", false,
                        "process_refund", false,
                        "view_customers", true,
                        "manage_customer_notes", true,
                        "manage_customers", false,
                        "manage_customer_tier", false,
                        "view_staff", false,
                        "manage_staff", false,
                        "config_permissions", false,
                        "system_reset", false
                ));

        createRoleIfNotFound("ROLE_CASHIER", "Kế Toán / Thủ Quỹ",
                "Kiểm soát dòng tiền, quyết toán đơn đặt và báo cáo thu chi",
                "#7c3aed", makeMap(
                        "view_kpi", true,
                        "view_revenue", true,
                        "manage_rooms", false,
                        "room_checkin_checkout", true,
                        "room_cleaning", false,
                        "manage_bookings", true,
                        "create_booking", false,
                        "cancel_booking", false,
                        "manage_finances", true,
                        "approve_refund", false,
                        "process_refund", true,
                        "view_customers", true,
                        "manage_customer_notes", false,
                        "manage_customers", false,
                        "manage_customer_tier", false,
                        "view_staff", false,
                        "manage_staff", false,
                        "config_permissions", false,
                        "system_reset", false
                ));

        createRoleIfNotFound("ROLE_HOUSEKEEPING", "Quản Lý Buồng Phòng",
                "Cập nhật trạng thái vệ sinh phòng sẵn sàng đón khách",
                "#059669", makeMap(
                        "view_kpi", false,
                        "view_revenue", false,
                        "manage_rooms", false,
                        "room_checkin_checkout", false,
                        "room_cleaning", true,
                        "manage_bookings", false,
                        "create_booking", false,
                        "cancel_booking", false,
                        "manage_finances", false,
                        "approve_refund", false,
                        "process_refund", false,
                        "view_customers", false,
                        "manage_customer_notes", false,
                        "manage_customers", false,
                        "manage_customer_tier", false,
                        "view_staff", false,
                        "manage_staff", false,
                        "config_permissions", false,
                        "system_reset", false
                ));

        // Default role assigned on self-registration
        createRoleIfNotFound("ROLE_USER", "Khách Hàng (User)",
                "Quyền hạn cơ bản dành cho tài khoản người dùng đăng ký thông thường",
                "#64748b", makeMap(
                        "view_rooms", true,
                        "create_booking", true,
                        "view_my_bookings", true
                ));
    }

    private void createRoleIfNotFound(String roleId, String name, String desc, String badgeColor, Map<String, Boolean> perms) {
        if (!roleRepository.existsById(roleId)) {
            Role role = Role.builder()
                    .id(roleId)
                    .name(name)
                    .description(desc)
                    .badgeColor(badgeColor)
                    .permissions(new HashMap<>(perms))
                    .build();
            roleRepository.save(role);
            log.info("Initialized role: {}", roleId);
        }
    }

    private void migrateLegacyRolesAndUsers() {
        for (Role role : roleRepository.findAll()) {
            String rawId = role.getId();
            String canonicalId = HotelDomainUtils.normalizeRoleId(rawId);
            if (!canonicalId.isEmpty() && !canonicalId.equals(rawId)) {
                var canonicalOpt = roleRepository.findById(canonicalId);
                if (canonicalOpt.isPresent()) {
                    Role canonical = canonicalOpt.get();
                    Map<String, Boolean> canonPerms = canonical.getPermissions() != null
                            ? new HashMap<>(canonical.getPermissions())
                            : new HashMap<>();
                    boolean permsChanged = false;
                    if (role.getPermissions() != null) {
                        for (Map.Entry<String, Boolean> entry : role.getPermissions().entrySet()) {
                            if (!canonPerms.containsKey(entry.getKey())) {
                                canonPerms.put(entry.getKey(), entry.getValue());
                                permsChanged = true;
                            }
                        }
                    }
                    if (permsChanged) {
                        canonical.setPermissions(canonPerms);
                        roleRepository.save(canonical);
                    }
                } else {
                    Role migrated = Role.builder()
                            .id(canonicalId)
                            .name(role.getName())
                            .description(role.getDescription())
                            .badgeColor(role.getBadgeColor())
                            .permissions(role.getPermissions() != null ? new HashMap<>(role.getPermissions()) : new HashMap<>())
                            .build();
                    roleRepository.save(migrated);
                }
                roleRepository.deleteById(rawId);
                log.info("Migrated legacy role '{}' -> '{}'", rawId, canonicalId);
            }
        }

        for (User user : userRepository.findAll()) {
            boolean changed = false;
            Set<String> normalizedRoles = new LinkedHashSet<>();
            if (user.getRoles() != null) {
                for (String r : user.getRoles()) {
                    String nr = HotelDomainUtils.normalizeRoleId(r);
                    if (!nr.isEmpty()) {
                        normalizedRoles.add(nr);
                    }
                }
            }
            if (user.getRoles() == null || !normalizedRoles.equals(user.getRoles())) {
                user.setRoles(normalizedRoles);
                changed = true;
            }

            String currentRoleId = user.getRoleId();
            String normRoleId = (currentRoleId != null && !currentRoleId.isBlank()) ? HotelDomainUtils.normalizeRoleId(currentRoleId) : "";
            if (normRoleId.isEmpty() && !normalizedRoles.isEmpty()) {
                normRoleId = normalizedRoles.contains("ROLE_SYSADMIN") ? "ROLE_SYSADMIN" : normalizedRoles.iterator().next();
            }
            if (!normRoleId.isEmpty() && !normRoleId.equals(currentRoleId)) {
                user.setRoleId(normRoleId);
                changed = true;
            }

            if ((user.getRoleName() == null || user.getRoleName().isBlank()) && !normRoleId.isEmpty()) {
                roleRepository.findById(normRoleId).ifPresent(role -> {
                    if (role.getName() != null && !role.getName().isBlank()) {
                        user.setRoleName(role.getName());
                    }
                });
                if (user.getRoleName() != null && !user.getRoleName().isBlank()) {
                    changed = true;
                }
            }

            if (changed) {
                userRepository.save(user);
                log.info("Normalized legacy role fields for user: {}", user.getUsername());
            }
        }
    }

    private void ensureCustomerCrmPermissions() {
        Map<String, Map<String, Boolean>> defaults = Map.of(
                "ROLE_SYSADMIN", makeMap(
                        "view_customers", true,
                        "manage_customer_notes", true,
                        "manage_customers", true,
                        "manage_customer_tier", true
                ),
                "ROLE_ADMIN", makeMap(
                        "view_customers", true,
                        "manage_customer_notes", true,
                        "manage_customers", true,
                        "manage_customer_tier", true
                ),
                "ROLE_MANAGER", makeMap(
                        "view_customers", true,
                        "manage_customer_notes", true,
                        "manage_customers", true,
                        "manage_customer_tier", false
                ),
                "ROLE_RECEPTIONIST", makeMap(
                        "view_customers", true,
                        "manage_customer_notes", true,
                        "manage_customers", false,
                        "manage_customer_tier", false
                ),
                "ROLE_CASHIER", makeMap(
                        "view_customers", true,
                        "manage_customer_notes", false,
                        "manage_customers", false,
                        "manage_customer_tier", false
                ),
                "ROLE_HOUSEKEEPING", makeMap(
                        "view_customers", false,
                        "manage_customer_notes", false,
                        "manage_customers", false,
                        "manage_customer_tier", false
                )
        );
        defaults.forEach((roleId, permDefaults) -> roleRepository.findById(roleId).ifPresent(role -> {
            Map<String, Boolean> perms = role.getPermissions() != null
                    ? new HashMap<>(role.getPermissions())
                    : new HashMap<>();
            boolean changed = false;
            for (Map.Entry<String, Boolean> entry : permDefaults.entrySet()) {
                if (!perms.containsKey(entry.getKey())) {
                    perms.put(entry.getKey(), entry.getValue());
                    changed = true;
                }
            }
            if (changed) {
                role.setPermissions(perms);
                roleRepository.save(role);
                log.info("Added missing CRM permissions to role: {}", roleId);
            }
        }));
    }

    private void ensureRefundPermissions() {
        Map<String, Map<String, Boolean>> defaults = Map.of(
                "ROLE_SYSADMIN", makeMap("approve_refund", true, "process_refund", true),
                "ROLE_ADMIN", makeMap("approve_refund", true, "process_refund", true),
                "ROLE_MANAGER", makeMap("approve_refund", true, "process_refund", true),
                "ROLE_CASHIER", makeMap("approve_refund", false, "process_refund", true),
                "ROLE_RECEPTIONIST", makeMap("approve_refund", false, "process_refund", false),
                "ROLE_HOUSEKEEPING", makeMap("approve_refund", false, "process_refund", false)
        );
        defaults.forEach((roleId, permDefaults) -> roleRepository.findById(roleId).ifPresent(role -> {
            Map<String, Boolean> perms = role.getPermissions() != null
                    ? new HashMap<>(role.getPermissions())
                    : new HashMap<>();
            boolean changed = false;
            for (Map.Entry<String, Boolean> entry : permDefaults.entrySet()) {
                if (!perms.containsKey(entry.getKey())) {
                    perms.put(entry.getKey(), entry.getValue());
                    changed = true;
                }
            }
            if (changed) {
                role.setPermissions(perms);
                roleRepository.save(role);
                log.info("Added missing refund permissions to role: {}", roleId);
            }
        }));
    }

    private void initSysAdmin() {
        User sysadmin = userRepository.findByUsername(sysadminUsername).orElse(null);
        if (sysadmin == null) {
            String initialPassword = (sysadminPassword != null && !sysadminPassword.isBlank())
                    ? sysadminPassword
                    : UUID.randomUUID().toString();
            sysadmin = User.builder()
                    .username(sysadminUsername)
                    .password(passwordEncoder.encode(initialPassword))
                    .fullName(sysadminFullName)
                    .name(sysadminFullName)
                    .email(sysadminEmail)
                    .phone("0900000000")
                    .roleId("ROLE_SYSADMIN")
                    .roleName("Quản Trị Viên Hệ Thống (SysAdmin)")
                    .status("active")
                    .roles(Set.of("ROLE_SYSADMIN", "ROLE_ADMIN"))
                    .active(true)
                    .createdAt(Instant.now())
                    .updatedAt(Instant.now())
                    .build();

            userRepository.save(sysadmin);
            log.info("Initialized default SysAdmin account (username={}, roles=[ROLE_SYSADMIN, ROLE_ADMIN])", sysadminUsername);
            if (sysadminPassword == null || sysadminPassword.isBlank()) {
                log.warn("SYSADMIN_PASSWORD chưa được cấu hình; hệ thống đã gán mật khẩu ngẫu nhiên (vui lòng đặt SYSADMIN_PASSWORD trong .env và reset mật khẩu nếu cần).");
            }
        } else {
            boolean changed = false;
            if (sysadmin.getName() == null || sysadmin.getName().isBlank()) {
                sysadmin.setName(sysadmin.getFullName() != null ? sysadmin.getFullName() : sysadminFullName);
                changed = true;
            }
            if (sysadmin.getRoleId() == null || sysadmin.getRoleId().isBlank()) {
                sysadmin.setRoleId("ROLE_SYSADMIN");
                changed = true;
            }
            if (sysadmin.getRoleName() == null || sysadmin.getRoleName().isBlank()) {
                sysadmin.setRoleName("Quản Trị Viên Hệ Thống (SysAdmin)");
                changed = true;
            }
            if (sysadmin.getStatus() == null || sysadmin.getStatus().isBlank()) {
                sysadmin.setStatus(sysadmin.isActive() ? "active" : "locked");
                changed = true;
            }
            if (changed) {
                userRepository.save(sysadmin);
            }
        }
        initStaffPasswords();
    }

    private void initStaffPasswords() {
        userRepository.findAll().forEach(u -> {
            if (u.getPassword() == null || u.getPassword().isBlank()) {
                u.setPassword(passwordEncoder.encode(UUID.randomUUID().toString()));
                if (u.getStatus() == null || u.getStatus().isBlank()) {
                    u.setStatus(u.isActive() ? "active" : "locked");
                }
                userRepository.save(u);
                log.info("Initialized secure random password hash for existing staff account: {}", u.getUsername());
            }
        });
    }
}
