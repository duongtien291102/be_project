package com.hotel.backend.services;

import com.hotel.backend.config.JwtTokenProvider;
import com.hotel.backend.dto.AuthResponse;
import com.hotel.backend.dto.LoginRequest;
import com.hotel.backend.dto.ProfileUpdateRequest;
import com.hotel.backend.dto.RegisterRequest;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.RoleRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private static final DateTimeFormatter LOGIN_TIME_FMT =
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private static final String INVALID_CREDENTIALS_MSG = "Tài khoản hoặc mật khẩu không chính xác";
    private static final String ACCOUNT_LOCKED_MSG = "Tài khoản của bạn đã bị khóa hoặc vô hiệu hóa.";
    private static final String PROFILE_CONFLICT_MSG =
            "Hồ sơ đã được cập nhật ở tab/thiết bị khác. Vui lòng tải lại trước khi lưu.";

    private final AuthenticationManager authenticationManager;
    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final MongoTemplate mongoTemplate;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider tokenProvider;
    private final CustomerCrmService customerCrmService;

    public AuthResponse login(LoginRequest request) {
        String input = request.getUsernameOrEmail() != null ? request.getUsernameOrEmail().trim() : "";
        String normalizedInputPhone = normalizePhone(input);
        var phoneCandidates = HotelDomainUtils.phoneLookupCandidates(input);
        if (normalizedInputPhone != null && !normalizedInputPhone.isBlank()) {
            phoneCandidates.add(normalizedInputPhone);
        }

        // Tìm kiếm theo username, email, phone hoặc cccd (tránh lỗi 500 nếu dữ liệu cũ bị trùng phone/cccd)
        User user = userRepository.findByUsernameOrEmail(input, input)
                .or(() -> {
                    for (String candidate : phoneCandidates) {
                        var match = findUniqueMatch(userRepository.findAllByPhone(candidate));
                        if (match.isPresent()) {
                            return match;
                        }
                    }
                    return Optional.empty();
                })
                .or(() -> findUniqueMatch(userRepository.findAllByCccd(input)))
                .orElseThrow(() -> new BadCredentialsException(INVALID_CREDENTIALS_MSG));

        if (request.getPassword() == null || user.getPassword() == null
                || !passwordEncoder.matches(request.getPassword(), user.getPassword())) {
            throw new BadCredentialsException(INVALID_CREDENTIALS_MSG);
        }

        if (!user.isActive() || "locked".equalsIgnoreCase(user.getStatus())) {
            throw new BadCredentialsException(ACCOUNT_LOCKED_MSG);
        }

        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(user.getUsername(), request.getPassword())
            );
        } catch (DisabledException | LockedException ex) {
            throw new BadCredentialsException(ACCOUNT_LOCKED_MSG);
        } catch (BadCredentialsException ex) {
            throw new BadCredentialsException(INVALID_CREDENTIALS_MSG);
        } catch (AuthenticationException ex) {
            throw new BadCredentialsException(INVALID_CREDENTIALS_MSG);
        }

        int nextLoginCount = resolvePreviousLoginCount(user) + 1;
        user.setLoginCount(nextLoginCount);
        user.setLastLogin(LOGIN_TIME_FMT.format(Instant.now()));
        userRepository.save(user);

        String token = tokenProvider.generateToken(authentication);
        return buildAuthResponse(user, token);
    }

    public AuthResponse register(RegisterRequest request) {
        String username = request.getUsername().trim();
        String email = request.getEmail().trim();
        HotelDomainUtils.validatePhone(request.getPhone());
        String phone = HotelDomainUtils.canonicalizePhone(request.getPhone());
        String cccd = request.getCccd() != null ? request.getCccd().trim() : null;
        String fullName = request.getFullName().trim();
        HotelDomainUtils.validateTrimmedPassword(request.getPassword(), 8, 100, "Mật khẩu");
        HotelDomainUtils.validateHumanName(fullName, "Họ và tên");
        HotelDomainUtils.validateEmailStrict(email);

        String dob = trimOrNull(request.getDob());
        String gender = trimOrNull(request.getGender());
        String nationality = trimOrNull(request.getNationality());
        String address = trimOrNull(request.getAddress());
        String cccdDate = trimOrNull(request.getCccdDate());
        String cccdPlace = trimOrNull(request.getCccdPlace());
        HotelDomainUtils.validateDobAndCccdDate(dob, cccdDate);
        HotelDomainUtils.validateGender(gender);
        HotelDomainUtils.validateImagePayload(request.getCccdFront(), 3000000, false, "Ảnh CCCD mặt trước");
        HotelDomainUtils.validateImagePayload(request.getCccdBack(), 3000000, false, "Ảnh CCCD mặt sau");
        HotelDomainUtils.validateImagePayload(request.getAvatar(), 500000, true, "Ảnh đại diện");

        if (userRepository.existsByUsername(username)) {
            throw new IllegalArgumentException("Tên đăng nhập đã tồn tại trong hệ thống.");
        }
        if (userRepository.existsByEmailIgnoreCase(email) || userRepository.existsByEmail(email)) {
            throw new IllegalArgumentException("Địa chỉ email đã được đăng ký.");
        }
        if (phone != null && !phone.isBlank()
                && HotelDomainUtils.phoneLookupCandidates(phone).stream().anyMatch(userRepository::existsByPhone)) {
            throw new IllegalArgumentException("Số điện thoại đã được đăng ký bởi tài khoản khác.");
        }
        if (cccd != null && !cccd.isBlank() && userRepository.existsByCccd(cccd)) {
            throw new IllegalArgumentException("Số CCCD đã được đăng ký bởi tài khoản khác.");
        }

        String nowStr = LOGIN_TIME_FMT.format(Instant.now());

        // Quy định nghiệp vụ: Tài khoản tạo ra bình thường mặc định có quyền ROLE_USER
        User newUser = User.builder()
                .username(username)
                .password(passwordEncoder.encode(request.getPassword()))
                .fullName(fullName)
                .name(fullName)
                .email(email)
                .phone(phone)
                .dob(dob)
                .gender(gender)
                .nationality(nationality)
                .address(address)
                .cccd(cccd)
                .cccdDate(cccdDate)
                .cccdPlace(cccdPlace)
                .cccdFront(request.getCccdFront())
                .cccdBack(request.getCccdBack())
                .avatar(request.getAvatar() != null ? request.getAvatar() : fullName.substring(0, 1).toUpperCase())
                .roleId("ROLE_USER")
                .roleName("Khách Hàng (User)")
                .status("active")
                .lastLogin(nowStr)
                .loginCount(1)
                .roles(Set.of("ROLE_USER"))
                .active(true)
                .profileVersion(0L)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        User savedUser = userRepository.save(newUser);
        try {
            customerCrmService.syncFromUser(savedUser);
        } catch (Exception ex) {
            log.warn("Non-fatal CRM sync failure on register for user {}: {}", savedUser.getUsername(), ex.getMessage());
        }

        Authentication authentication = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(username, request.getPassword())
        );

        String token = tokenProvider.generateToken(authentication);
        return buildAuthResponse(savedUser, token);
    }

    public AuthResponse getCurrentUser(String username) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin người dùng."));

        return buildAuthResponse(user, null);
    }

    public AuthResponse updateProfile(String username, ProfileUpdateRequest profileUpdate) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin người dùng."));

        long currentVersion = user.getProfileVersion() != null ? user.getProfileVersion() : 0L;
        Long clientVersion = profileUpdate.getProfileVersion();
        if (clientVersion != null && !clientVersion.equals(currentVersion)) {
            throw new IllegalStateException(PROFILE_CONFLICT_MSG);
        }

        Update update = new Update();

        if (profileUpdate.getFullName() != null && !profileUpdate.getFullName().isBlank()) {
            String fullName = profileUpdate.getFullName().trim();
            HotelDomainUtils.validateHumanName(fullName, "Họ và tên");
            update.set("fullName", fullName);
            update.set("name", fullName);
        } else if (profileUpdate.getName() != null && !profileUpdate.getName().isBlank()) {
            String name = profileUpdate.getName().trim();
            HotelDomainUtils.validateHumanName(name, "Tên hiển thị");
            update.set("name", name);
            update.set("fullName", name);
        }
        if (profileUpdate.getPhone() != null) {
            HotelDomainUtils.validatePhone(profileUpdate.getPhone());
            String nextPhone = HotelDomainUtils.canonicalizePhone(profileUpdate.getPhone());
            if (!nextPhone.isBlank() && HotelDomainUtils.phoneLookupCandidates(nextPhone).stream()
                    .anyMatch(candidate -> userRepository.findAllByPhone(candidate).stream()
                            .anyMatch(other -> !other.getId().equals(user.getId())))) {
                throw new IllegalArgumentException("Số điện thoại đã được sử dụng bởi tài khoản khác.");
            }
            update.set("phone", nextPhone);
        }
        String effectiveDobForCheck = profileUpdate.getDob() != null
                ? profileUpdate.getDob().trim()
                : user.getDob();
        String effectiveCccdDateForCheck = profileUpdate.getCccdDate() != null
                ? profileUpdate.getCccdDate().trim()
                : user.getCccdDate();
        if (profileUpdate.getDob() != null || profileUpdate.getCccdDate() != null) {
            HotelDomainUtils.validateDobAndCccdDate(
                    profileUpdate.getDob() != null ? effectiveDobForCheck : effectiveDobForCheck,
                    profileUpdate.getCccdDate() != null ? effectiveCccdDateForCheck : null
            );
        }
        if (profileUpdate.getDob() != null) update.set("dob", profileUpdate.getDob().trim());
        if (profileUpdate.getGender() != null) {
            String nextGender = profileUpdate.getGender().trim();
            HotelDomainUtils.validateGender(nextGender);
            update.set("gender", nextGender);
        }
        if (profileUpdate.getNationality() != null) update.set("nationality", profileUpdate.getNationality().trim());
        if (profileUpdate.getAddress() != null) update.set("address", profileUpdate.getAddress().trim());
        if (profileUpdate.getCccd() != null) {
            String nextCccd = profileUpdate.getCccd().trim();
            if (!nextCccd.isBlank() && userRepository.findAllByCccd(nextCccd).stream()
                    .anyMatch(other -> !other.getId().equals(user.getId()))) {
                throw new IllegalArgumentException("Số CCCD đã được sử dụng bởi tài khoản khác.");
            }
            update.set("cccd", nextCccd);
        }
        if (profileUpdate.getCccdDate() != null) update.set("cccdDate", profileUpdate.getCccdDate().trim());
        if (profileUpdate.getCccdPlace() != null) update.set("cccdPlace", profileUpdate.getCccdPlace().trim());
        if (profileUpdate.getCccdFront() != null) {
            HotelDomainUtils.validateImagePayload(profileUpdate.getCccdFront(), 3000000, false, "Ảnh CCCD mặt trước");
            update.set("cccdFront", profileUpdate.getCccdFront().trim());
        }
        if (profileUpdate.getCccdBack() != null) {
            HotelDomainUtils.validateImagePayload(profileUpdate.getCccdBack(), 3000000, false, "Ảnh CCCD mặt sau");
            update.set("cccdBack", profileUpdate.getCccdBack().trim());
        }
        if (profileUpdate.getAvatar() != null) {
            HotelDomainUtils.validateImagePayload(profileUpdate.getAvatar(), 500000, true, "Ảnh đại diện");
            update.set("avatar", profileUpdate.getAvatar().trim());
        }

        update.set("profileVersion", currentVersion + 1L);
        update.set("updatedAt", Instant.now());

        Query query;
        if (clientVersion != null) {
            if (clientVersion == 0L) {
                query = Query.query(new Criteria().andOperator(
                        Criteria.where("_id").is(user.getId()),
                        new Criteria().orOperator(
                                Criteria.where("profileVersion").is(0L),
                                Criteria.where("profileVersion").exists(false),
                                Criteria.where("profileVersion").is(null)
                        )
                ));
            } else {
                query = Query.query(Criteria.where("_id").is(user.getId())
                        .and("profileVersion").is(clientVersion));
            }
        } else {
            query = Query.query(Criteria.where("_id").is(user.getId()));
        }

        User saved = mongoTemplate.findAndModify(
                query,
                update,
                FindAndModifyOptions.options().returnNew(true),
                User.class
        );
        if (saved == null) {
            throw new IllegalStateException(PROFILE_CONFLICT_MSG);
        }
        try {
            customerCrmService.syncFromUser(saved);
        } catch (Exception ex) {
            log.warn("Non-fatal CRM sync failure on profile update for user {}: {}", saved.getUsername(), ex.getMessage());
        }
        return buildAuthResponse(saved, null);
    }

    private String trimOrNull(String value) {
        return value == null ? null : value.trim();
    }

    private AuthResponse buildAuthResponse(User user, String token) {
        Map<String, Boolean> effectivePermissions = calculateEffectivePermissions(user);
        String displayName = user.getName() != null ? user.getName() : user.getFullName();
        int effectiveLoginCount = user.getLoginCount() != null
                ? user.getLoginCount()
                : (hasRecordedLogin(user.getLastLogin()) ? 1 : 0);
        boolean isReturningLogin = effectiveLoginCount > 1;

        CustomerCrmService.LoyaltyPricingInfo loyaltyInfo = CustomerCrmService.LoyaltyPricingInfo.defaultNew();
        if (CustomerCrmService.isCustomerAccount(user)) {
            try {
                loyaltyInfo = customerCrmService.resolveLoyaltyForUser(user);
            } catch (Exception ex) {
                log.warn("Could not resolve loyalty info for user {}: {}", user.getUsername(), ex.getMessage());
            }
        }

        return AuthResponse.builder()
                .token(token)
                .type("Bearer")
                .id(user.getId())
                .username(user.getUsername())
                .fullName(user.getFullName())
                .name(displayName)
                .email(user.getEmail())
                .phone(user.getPhone())
                .roleId(user.getRoleId())
                .roleName(user.getRoleName())
                .status(user.getStatus())
                .avatar(user.getAvatar())
                .dob(user.getDob())
                .gender(user.getGender())
                .nationality(user.getNationality())
                .address(user.getAddress())
                .cccd(user.getCccd())
                .cccdDate(user.getCccdDate())
                .cccdPlace(user.getCccdPlace())
                .cccdFront(user.getCccdFront())
                .cccdBack(user.getCccdBack())
                .profileVersion(user.getProfileVersion() != null ? user.getProfileVersion() : 0L)
                .customerProfileId(loyaltyInfo.customerProfileId())
                .loyaltyTier(loyaltyInfo.effectiveTier())
                .loyaltyDiscountPercent(loyaltyInfo.discountPercent())
                .completedStays(loyaltyInfo.completedStays())
                .totalSpent(loyaltyInfo.totalSpent())
                .loginCount(effectiveLoginCount)
                .returningLogin(isReturningLogin)
                .roles(user.getRoles())
                .effectivePermissions(effectivePermissions)
                .build();
    }

    private boolean hasRecordedLogin(String lastLogin) {
        if (lastLogin == null) {
            return false;
        }
        String trimmed = lastLogin.trim();
        return !trimmed.isEmpty() && !"Chưa đăng nhập".equalsIgnoreCase(trimmed);
    }

    private int resolvePreviousLoginCount(User user) {
        if (user.getLoginCount() != null && user.getLoginCount() > 0) {
            return user.getLoginCount();
        }
        return hasRecordedLogin(user.getLastLogin()) ? 1 : 0;
    }

    private Map<String, Boolean> calculateEffectivePermissions(User user) {
        Map<String, Boolean> permissions = new HashMap<>();

        // Tổng hợp quyền từ tất cả các role của người dùng
        if (user.getRoles() != null) {
            for (String roleId : user.getRoles()) {
                roleRepository.findById(roleId).ifPresent(role -> {
                    if (role.getPermissions() != null) {
                        permissions.putAll(role.getPermissions());
                    }
                });
            }
        }

        // Nếu có custom permissions riêng theo user thì ghi đè
        if (user.getCustomPermissions() != null) {
            permissions.putAll(user.getCustomPermissions());
        }

        return permissions;
    }

    private String normalizePhone(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        boolean hasPlus = trimmed.startsWith("+");
        String digits = trimmed.replaceAll("\\D", "");
        if (digits.isEmpty()) {
            return "";
        }
        return hasPlus ? "+" + digits : digits;
    }

    private Optional<User> findUniqueMatch(List<User> matches) {
        if (matches == null || matches.size() != 1) {
            return Optional.empty();
        }
        return Optional.of(matches.get(0));
    }
}
