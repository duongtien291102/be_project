package com.hotel.backend.utils;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Role;
import com.hotel.backend.models.User;
import org.springframework.security.core.GrantedAuthority;

import java.net.URI;
import java.security.SecureRandom;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.Period;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class HotelDomainUtils {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final ZoneId DEFAULT_HOTEL_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Set<String> VALID_GENDERS = Set.of("Nam", "Nữ", "Khác", "Male", "Female", "Other");
    private static final Pattern UNICODE_LETTER_PATTERN = Pattern.compile("\\p{L}");
    private static final Pattern BASE64_IMAGE_DATA_URI_PATTERN = Pattern.compile(
            "^data:image/(?:jpeg|jpg|png|webp);base64,[A-Za-z0-9+/=\\s]+$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern BANK_ACCOUNT_PATTERN = Pattern.compile("^[A-Za-z0-9\\s-]{6,30}$");
    private static final Pattern STRICT_ISO_DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern STRICT_VN_LOCAL_PHONE_PATTERN = Pattern.compile("^0[0-9]{9}$");
    private static final Pattern STRICT_INTL_PHONE_PATTERN = Pattern.compile("^(\\+[1-9][0-9]{0,3})\\s+([0-9]{10})$");
    private static final Pattern ALL_ZERO_DIGITS_PATTERN = Pattern.compile("^0+$");
    private static final Pattern EMAIL_NO_CONSECUTIVE_DOTS_PATTERN = Pattern.compile(
            "^(?!.*\\.\\.)[^\\s@]+@[^\\s@.]+(?:\\.[^\\s@.]+)*\\.[^\\s@.]{2,}$"
    );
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

    public static void validateHumanName(String value, String fieldLabel) {
        if (value == null || value.isBlank()) {
            return;
        }
        String trimmed = value.trim();
        if (trimmed.length() < 2) {
            throw new IllegalArgumentException(fieldLabel + " phải có ít nhất 2 ký tự.");
        }
        if (!UNICODE_LETTER_PATTERN.matcher(trimmed).find()) {
            throw new IllegalArgumentException(fieldLabel + " phải chứa ít nhất một chữ cái hợp lệ.");
        }
    }

    public static void validatePhone(String phone) {
        if (phone == null || phone.isBlank()) {
            return;
        }
        String trimmed = phone.trim();
        if (STRICT_VN_LOCAL_PHONE_PATTERN.matcher(trimmed).matches()) {
            if (ALL_ZERO_DIGITS_PATTERN.matcher(trimmed).matches()) {
                throw new IllegalArgumentException("Số điện thoại không hợp lệ (không được chỉ gồm các chữ số 0).");
            }
            return;
        }
        Matcher m = STRICT_INTL_PHONE_PATTERN.matcher(trimmed);
        if (m.matches()) {
            String dialCode = m.group(1);
            String local = m.group(2);
            if ("+84".equals(dialCode) && !local.startsWith("0")) {
                throw new IllegalArgumentException("Số điện thoại Việt Nam (+84) phải gồm đúng 10 chữ số bắt đầu bằng 0 (VD: +84 0987612345).");
            }
            if (ALL_ZERO_DIGITS_PATTERN.matcher(local).matches()) {
                throw new IllegalArgumentException("Số điện thoại không hợp lệ (không được chỉ gồm các chữ số 0).");
            }
            return;
        }
        throw new IllegalArgumentException("Số điện thoại phải gồm mã quốc gia (VD: +84, +1) và đúng 10 chữ số (VD: +84 0987612345).");
    }

    public static String canonicalizePhone(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        Matcher m = STRICT_INTL_PHONE_PATTERN.matcher(trimmed);
        if (m.matches()) {
            return m.group(1) + " " + m.group(2);
        }
        return trimmed;
    }

    public static Set<String> phoneLookupCandidates(String raw) {
        Set<String> candidates = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return candidates;
        }
        String trimmed = raw.trim();
        String canonical = canonicalizePhone(trimmed);
        candidates.add(trimmed);
        candidates.add(canonical);
        Matcher m = STRICT_INTL_PHONE_PATTERN.matcher(canonical);
        if (m.matches() && "+84".equals(m.group(1))) {
            String local = m.group(2);
            candidates.add(local);
            candidates.add("+84" + local);
        } else if (STRICT_VN_LOCAL_PHONE_PATTERN.matcher(canonical).matches()) {
            candidates.add("+84 " + canonical);
            candidates.add("+84" + canonical);
        }
        return candidates;
    }

    public static void validatePhoneNotAllZeros(String phone) {
        validatePhone(phone);
    }

    public static void validateEmailStrict(String email) {
        if (email == null || email.isBlank()) {
            return;
        }
        String trimmed = email.trim();
        if (trimmed.length() > 150 || !EMAIL_NO_CONSECUTIVE_DOTS_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Email không đúng định dạng (VD: user@example.com).");
        }
    }

    public static void validateGender(String gender) {
        if (gender == null || gender.isBlank()) {
            return;
        }
        String trimmed = gender.trim();
        if (!VALID_GENDERS.contains(trimmed)) {
            throw new IllegalArgumentException("Giới tính không hợp lệ (chấp nhận: Nam, Nữ, Khác, Male, Female, Other).");
        }
    }

    public static void validateDobAndCccdDate(String dobRaw, String cccdDateRaw) {
        LocalDate today = LocalDate.now(DEFAULT_HOTEL_ZONE);
        LocalDate dob = null;
        if (dobRaw != null && !dobRaw.isBlank()) {
            String trimmedDob = dobRaw.trim();
            if (!STRICT_ISO_DATE_PATTERN.matcher(trimmedDob).matches()) {
                throw new IllegalArgumentException("Ngày sinh không đúng định dạng YYYY-MM-DD.");
            }
            try {
                dob = LocalDate.parse(trimmedDob);
            } catch (DateTimeParseException ex) {
                throw new IllegalArgumentException("Ngày sinh không tồn tại trên lịch.");
            }
            if (dob.isAfter(today)) {
                throw new IllegalArgumentException("Ngày sinh không được ở tương lai.");
            }
            if (dob.getYear() < 1900) {
                throw new IllegalArgumentException("Ngày sinh phải từ năm 1900 trở về sau.");
            }
            int age = Period.between(dob, today).getYears();
            if (age < 14 || age > 120) {
                throw new IllegalArgumentException("Độ tuổi không hợp lệ (từ 14 đến 120 tuổi).");
            }
        }
        if (cccdDateRaw != null && !cccdDateRaw.isBlank()) {
            String trimmedCccdDate = cccdDateRaw.trim();
            if (!STRICT_ISO_DATE_PATTERN.matcher(trimmedCccdDate).matches()) {
                throw new IllegalArgumentException("Ngày cấp CCCD không đúng định dạng YYYY-MM-DD.");
            }
            LocalDate cccdDate;
            try {
                cccdDate = LocalDate.parse(trimmedCccdDate);
            } catch (DateTimeParseException ex) {
                throw new IllegalArgumentException("Ngày cấp CCCD không tồn tại trên lịch.");
            }
            if (cccdDate.isAfter(today)) {
                throw new IllegalArgumentException("Ngày cấp CCCD không được ở tương lai.");
            }
            if (cccdDate.getYear() < 1950) {
                throw new IllegalArgumentException("Ngày cấp CCCD phải từ năm 1950 trở về sau.");
            }
            if (dob != null && cccdDate.isBefore(dob)) {
                throw new IllegalArgumentException("Ngày cấp CCCD không được sớm hơn ngày sinh.");
            }
            if (dob != null && Period.between(dob, cccdDate).getYears() < 14) {
                throw new IllegalArgumentException("Ngày cấp CCCD không hợp lệ (phải đủ 14 tuổi tại thời điểm cấp).");
            }
        }
    }

    public static void validateImagePayload(String value, int maxLength, boolean allowInitials, String fieldLabel) {
        if (value == null || value.isBlank()) {
            return;
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(fieldLabel + " vượt quá dung lượng cho phép.");
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("javascript:") || lower.startsWith("data:image/svg") || lower.contains("<") || lower.contains(">")) {
            throw new IllegalArgumentException(fieldLabel + " chứa định dạng không an toàn hoặc không được hỗ trợ.");
        }
        if (lower.startsWith("data:")) {
            if (!BASE64_IMAGE_DATA_URI_PATTERN.matcher(trimmed).matches()) {
                throw new IllegalArgumentException(fieldLabel + " chỉ chấp nhận định dạng ảnh JPEG, PNG hoặc WEBP.");
            }
            return;
        }
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            try {
                URI uri = URI.create(trimmed);
                if (uri.getHost() == null || uri.getHost().isBlank()) {
                    throw new IllegalArgumentException("URL không hợp lệ.");
                }
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("Đường dẫn URL của " + fieldLabel + " không hợp lệ.");
            }
            return;
        }
        if (allowInitials && trimmed.codePointCount(0, trimmed.length()) <= 3) {
            return;
        }
        throw new IllegalArgumentException("Định dạng " + fieldLabel + " không hợp lệ (chỉ chấp nhận ảnh Base64 JPEG/PNG/WEBP hoặc URL http/https).");
    }

    public static void validateFiniteAmount(Double amount, double min, double max, String fieldLabel) {
        if (amount == null) {
            return;
        }
        if (!Double.isFinite(amount)) {
            throw new IllegalArgumentException(fieldLabel + " phải là một số hợp lệ.");
        }
        if (amount < min) {
            throw new IllegalArgumentException(fieldLabel + " không được nhỏ hơn " + formatVnd(min) + ".");
        }
        if (amount > max) {
            throw new IllegalArgumentException(fieldLabel + " vượt quá giới hạn tối đa " + formatVnd(max) + ".");
        }
    }

    public static void validateBankDetails(String bankName, String bankAccountNo, String bankAccountName, boolean requireAllIfAny) {
        boolean hasName = !isBlank(bankName);
        boolean hasNo = !isBlank(bankAccountNo);
        boolean hasHolder = !isBlank(bankAccountName);
        if (requireAllIfAny && (hasName || hasNo || hasHolder) && !(hasName && hasNo && hasHolder)) {
            throw new IllegalArgumentException("Vui lòng nhập đầy đủ tên ngân hàng, số tài khoản và tên chủ tài khoản.");
        }
        if (hasName && bankName.trim().length() > 100) {
            throw new IllegalArgumentException("Tên ngân hàng không được vượt quá 100 ký tự.");
        }
        if (hasNo) {
            String trimmedNo = bankAccountNo.trim();
            if (!BANK_ACCOUNT_PATTERN.matcher(trimmedNo).matches()) {
                throw new IllegalArgumentException("Số tài khoản ngân hàng không hợp lệ (gồm 6–30 ký tự chữ/số).");
            }
        }
        if (hasHolder && bankAccountName.trim().length() > 100) {
            throw new IllegalArgumentException("Tên chủ tài khoản không được vượt quá 100 ký tự.");
        }
    }

    public static void validateBookingHorizon(LocalDate checkInDate) {
        if (checkInDate == null) {
            return;
        }
        LocalDate maxAllowed = LocalDate.now(DEFAULT_HOTEL_ZONE).plusDays(730);
        if (checkInDate.isAfter(maxAllowed)) {
            throw new IllegalArgumentException("Ngày nhận phòng chỉ được đặt trước tối đa 730 ngày (2 năm).");
        }
    }

    public static void validateTrimmedPassword(String rawPassword, int min, int max, String fieldLabel) {
        if (rawPassword == null || rawPassword.isEmpty()) {
            return;
        }
        if (rawPassword.length() > max) {
            throw new IllegalArgumentException(fieldLabel + " không được vượt quá " + max + " ký tự.");
        }
        if (rawPassword.isBlank() || rawPassword.trim().length() < min) {
            throw new IllegalArgumentException(fieldLabel + " phải có ít nhất " + min + " ký tự (không chỉ gồm khoảng trắng).");
        }
    }
}
