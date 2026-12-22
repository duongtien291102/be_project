package com.hotel.backend.utils;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Role;
import com.hotel.backend.models.User;
import org.springframework.security.core.GrantedAuthority;

import java.security.SecureRandom;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;

public final class HotelDomainUtils {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Set<String> STAFF_BOOKING_HANDLER_AUTHORITIES = Set.of(
            "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "ROLE_RECEPTIONIST", "ROLE_CASHIER",
            "manage_bookings", "room_checkin_checkout", "view_revenue", "manage_finances"
    );

    private HotelDomainUtils() {
    }

    public static String normalizeRoleId(String rawId) {
        if (rawId == null) {
            return "";
        }
        String cleaned = rawId.trim().toUpperCase(Locale.ROOT)
                .replaceAll("[^A-Z0-9_]+", "_")
                .replaceAll("^_+|_+$", "");
        if (cleaned.isEmpty()) {
            return "";
        }
        return cleaned.startsWith("ROLE_") ? cleaned : "ROLE_" + cleaned;
    }

    public static String generateUniqueId(String prefix, Predicate<String> existsChecker) {
        for (int attempt = 0; attempt < 10; attempt++) {
            byte[] bytes = new byte[4];
            SECURE_RANDOM.nextBytes(bytes);
            StringBuilder sb = new StringBuilder(prefix);
            for (byte b : bytes) {
                sb.append(String.format("%02X", b));
            }
            String candidate = sb.toString();
            if (!existsChecker.test(candidate)) {
                return candidate;
            }
        }
        return prefix + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }

    public static boolean isStaffBookingHandler(UserPrincipal user) {
        if (user == null || user.getAuthorities() == null) {
            return false;
        }
        Set<String> granted = user.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toSet());
        for (String auth : STAFF_BOOKING_HANDLER_AUTHORITIES) {
            if (granted.contains(auth)) {
                return true;
            }
        }
        return false;
    }

    public static LocalDate parseLocalDate(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(trimmed);
        } catch (DateTimeParseException ex) {
            if (trimmed.length() > 10 && (trimmed.charAt(10) == 'T' || trimmed.charAt(10) == ' ')) {
                try {
                    return LocalDate.parse(trimmed.substring(0, 10));
                } catch (DateTimeParseException ignored) {
                    return null;
                }
            }
            return null;
        }
    }

    public static String formatVnd(Double amount) {
        long rounded = (amount != null && Double.isFinite(amount)) ? Math.round(amount) : 0L;
        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN"));
        nf.setGroupingUsed(true);
        return nf.format(rounded) + " ₫";
    }

    public static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public static boolean hasAnyAuthority(UserPrincipal user, String... authorities) {
        if (user == null || user.getAuthorities() == null || authorities == null || authorities.length == 0) {
            return false;
        }
        Set<String> granted = user.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toSet());
        for (String auth : authorities) {
            if (granted.contains(auth)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isBookingOwnedBy(Booking booking, UserPrincipal principal) {
        if (booking == null || principal == null) {
            return false;
        }
        if (principal.getId() != null && booking.getUserId() != null) {
            return principal.getId().equals(booking.getUserId());
        }
        return booking.getUserId() == null
                && principal.getUsername() != null
                && principal.getUsername().equalsIgnoreCase(booking.getUsername());
    }

    public static boolean isSysAdminAccount(User user) {
        if (user == null) {
            return false;
        }
        return "sysadmin".equalsIgnoreCase(user.getUsername())
                || "ROLE_SYSADMIN".equalsIgnoreCase(user.getRoleId())
                || (user.getRoles() != null && user.getRoles().contains("ROLE_SYSADMIN"));
    }

    public static boolean isAdminOrSysAdminAccount(User user) {
        if (user == null) {
            return false;
        }
        return isSysAdminAccount(user)
                || "ROLE_ADMIN".equalsIgnoreCase(user.getRoleId())
                || (user.getRoles() != null && user.getRoles().contains("ROLE_ADMIN"));
    }

    public static List<Role> dedupeRoles(List<Role> roles) {
        if (roles == null || roles.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, Role> deduped = new LinkedHashMap<>();
        for (Role r : roles) {
            if (r == null || r.getId() == null) {
                continue;
            }
            String canonicalId = normalizeRoleId(r.getId());
            if (canonicalId.isEmpty()) {
                continue;
            }
            Role existing = deduped.get(canonicalId);
            if (existing == null || (!existing.getId().startsWith("ROLE_") && r.getId().startsWith("ROLE_"))) {
                deduped.put(canonicalId, r);
            }
        }
        return new ArrayList<>(deduped.values());
    }

    public static LocalDate parseRequiredLocalDate(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Tham số ngày " + fieldName + " không được để trống (YYYY-MM-DD).");
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Định dạng ngày " + fieldName + " không hợp lệ (YYYY-MM-DD).");
        }
    }

    public static LocalDate parseOptionalLocalDate(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Định dạng ngày " + fieldName + " không hợp lệ (YYYY-MM-DD).");
        }
    }
}
