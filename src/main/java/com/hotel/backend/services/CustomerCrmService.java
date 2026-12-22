package com.hotel.backend.services;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.CustomerCrmUpdateRequest;
import com.hotel.backend.dto.CustomerDetailDto;
import com.hotel.backend.dto.CustomerKpiSummaryDto;
import com.hotel.backend.dto.CustomerListResponseDto;
import com.hotel.backend.dto.CustomerNoteRequest;
import com.hotel.backend.dto.CustomerSummaryDto;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.CustomerNote;
import com.hotel.backend.models.CustomerProfile;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.CustomerProfileRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class CustomerCrmService {

    public static final String TIER_NEW = "NEW";
    public static final String TIER_MEMBER = "MEMBER";
    public static final String TIER_SILVER = "SILVER";
    public static final String TIER_GOLD = "GOLD";
    public static final String TIER_VIP = "VIP";

    public static final String FLAG_NORMAL = "NORMAL";
    public static final String FLAG_VIP_ATTENTION = "VIP_ATTENTION";
    public static final String FLAG_WATCHLIST = "WATCHLIST";

    public static final String CHANNEL_ZALO = "ZALO";
    public static final String CHANNEL_PHONE = "PHONE";
    public static final String CHANNEL_EMAIL = "EMAIL";

    public static final String STATUS_COMPLETED = "Đã hoàn thành";
    public static final String STATUS_CANCELLED = "Đã hủy";
    public static final String STATUS_EXPIRED = "Hết hạn giữ chỗ";
    public static final String STATUS_NO_SHOW = "Không đến";
    private static final Set<String> ACTIVE_BOOKING_STATUSES = Set.of(
            "Đang giữ chỗ",
            "Chờ xác nhận thanh toán",
            "Chờ check-in",
            "Đã check-in"
    );
    private static final Set<String> VALID_TIERS = Set.of(
            TIER_NEW, TIER_MEMBER, TIER_SILVER, TIER_GOLD, TIER_VIP
    );
    private static final Set<String> VALID_FLAGS = Set.of(
            FLAG_NORMAL, FLAG_VIP_ATTENTION, FLAG_WATCHLIST
    );
    private static final Set<String> VALID_CHANNELS = Set.of(
            CHANNEL_ZALO, CHANNEL_PHONE, CHANNEL_EMAIL
    );
    private static final Set<String> VALID_NOTE_CATEGORIES = Set.of(
            "PREFERENCE", "CARE", "COMPLAINT", "ALERT"
    );
    private static final List<String> TIER_RANK = List.of(
            TIER_NEW, TIER_MEMBER, TIER_SILVER, TIER_GOLD, TIER_VIP
    );

    public record LoyaltyPricingInfo(
            String customerProfileId,
            String effectiveTier,
            int discountPercent,
            int completedStays,
            double totalSpent
    ) {
        public static LoyaltyPricingInfo defaultNew() {
            return new LoyaltyPricingInfo(null, TIER_NEW, 0, 0, 0.0);
        }
    }

    private record BookingStats(
            int totalBookings,
            int completedStays,
            int activeBookings,
            int cancelledCount,
            int expiredHoldCount,
            int noShowCount,
            int totalNights,
            double totalSpent,
            double averageSpend,
            String lastStayDate,
            String favoriteRoomType,
            String favoriteAddon,
            boolean hasConfirmedBooking
    ) {}

    private final CustomerProfileRepository customerProfileRepository;
    private final UserRepository userRepository;
    private final BookingRepository bookingRepository;
    private final RoomRepository roomRepository;
    private final TrustScoreService trustScoreService;
    private final RealtimeNotificationService realtimeNotificationService;
    private final AuditLogService auditLogService;

    // -------------------------------------------------------------------------
    // Tier & normalization helpers
    // -------------------------------------------------------------------------

    public static String normalizePhone(String raw) {
        if (raw == null) {
            return "";
        }
        String digits = raw.replaceAll("\\D", "");
        if (digits.isEmpty()) {
            return "";
        }
        if (digits.startsWith("840") && digits.length() == 12) {
            return digits.substring(2);
        }
        if (digits.startsWith("84") && digits.length() == 11) {
            return "0" + digits.substring(2);
        }
        return digits;
    }

    public static String normalizeCccd(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
    }

    public static String normalizeTier(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_TIERS.contains(upper)) {
            throw new IllegalArgumentException("Hạng khách hàng không hợp lệ: " + raw);
        }
        return upper;
    }

    public static String computeTier(int completedStays, double totalSpent) {
        if (completedStays >= 15 || totalSpent >= 80_000_000.0) {
            return TIER_VIP;
        }
        if (completedStays >= 8 || totalSpent >= 40_000_000.0) {
            return TIER_GOLD;
        }
        if (completedStays >= 4 || totalSpent >= 15_000_000.0) {
            return TIER_SILVER;
        }
        if (completedStays >= 1 || totalSpent >= 3_000_000.0) {
            return TIER_MEMBER;
        }
        return TIER_NEW;
    }

    public static int getDiscountPercentForTier(String tier) {
        if (tier == null) {
            return 0;
        }
        return switch (tier.trim().toUpperCase(Locale.ROOT)) {
            case TIER_VIP -> 10;
            case TIER_GOLD -> 5;
            case TIER_SILVER -> 3;
            default -> 0;
        };
    }

    public static String getTierDisplayLabel(String tier) {
        if (tier == null) {
            return "Khách mới";
        }
        return switch (tier.trim().toUpperCase(Locale.ROOT)) {
            case TIER_VIP -> "Hạng Priority";
            case TIER_GOLD -> "Hạng Vàng";
            case TIER_SILVER -> "Hạng Bạc";
            case TIER_MEMBER -> "Thân thiết";
            default -> "Khách mới";
        };
    }

    public static int getTierRank(String tier) {
        if (tier == null) {
            return 0;
        }
        int idx = TIER_RANK.indexOf(tier.trim().toUpperCase(Locale.ROOT));
        return Math.max(0, idx);
    }

    public static boolean isCustomerAccount(User user) {
        if (user == null) {
            return false;
        }
        Set<String> roles = user.getRoles();
        if (roles != null && !roles.isEmpty()) {
            boolean hasStaffRole = roles.stream()
                    .map(HotelDomainUtils::normalizeRoleId)
                    .anyMatch(r -> !r.isEmpty() && !"ROLE_USER".equals(r));
            if (hasStaffRole) {
                return false;
            }
            return roles.stream().map(HotelDomainUtils::normalizeRoleId).anyMatch("ROLE_USER"::equals);
        }
        String normRoleId = HotelDomainUtils.normalizeRoleId(user.getRoleId());
        return normRoleId.isEmpty() || "ROLE_USER".equals(normRoleId);
    }

    private static double getCompletedBookingSpend(Booking b) {
        if (b == null || !STATUS_COMPLETED.equals(b.getStatus())) {
            return 0.0;
        }
        double paid = b.getPaidAmount() != null ? b.getPaidAmount() : 0.0;
        double total = b.getTotalAmount() != null ? b.getTotalAmount() : 0.0;
        return paid > 0.0 ? paid : Math.max(0.0, total);
    }

    // -------------------------------------------------------------------------
    // Profile syncing (Online users + Walk-in bookings)
    // -------------------------------------------------------------------------

    public synchronized CustomerProfile syncFromUser(User user) {
        if (!isCustomerAccount(user)) {
            return null;
        }
        String userId = trimToNull(user.getId());
        String cccd = normalizeCccd(user.getCccd());
        String normPhone = normalizePhone(user.getPhone());

        CustomerProfile profile = findExistingProfile(userId, cccd, normPhone);
        Instant now = Instant.now();
        boolean isNew = profile == null;
        if (isNew) {
            profile = CustomerProfile.builder()
                    .id(HotelDomainUtils.generateUniqueId("CUS-", customerProfileRepository::existsById))
                    .preferredChannel(CHANNEL_ZALO)
                    .flagStatus(FLAG_NORMAL)
                    .preferences(new ArrayList<>())
                    .careNotes(new ArrayList<>())
                    .createdAt(user.getCreatedAt() != null ? user.getCreatedAt() : now)
                    .build();
        }

        boolean changed = isNew;
        changed |= setIfDifferent(profile::getUserId, profile::setUserId, userId, true);
        changed |= setIfDifferent(profile::getUsername, profile::setUsername, trimToNull(user.getUsername()), true);

        String displayName = !HotelDomainUtils.isBlank(user.getFullName())
                ? user.getFullName().trim()
                : trimToNull(user.getName());
        if (displayName == null) {
            displayName = trimToNull(user.getUsername());
        }
        changed |= setIfDifferent(profile::getFullName, profile::setFullName, displayName, true);
        changed |= setIfDifferent(profile::getPhone, profile::setPhone, trimToNull(user.getPhone()), true);
        changed |= setIfDifferent(profile::getNormalizedPhone, profile::setNormalizedPhone, emptyToNull(normPhone), true);
        changed |= setIfDifferent(profile::getEmail, profile::setEmail, trimToNull(user.getEmail()), true);
        changed |= setIfDifferent(profile::getDob, profile::setDob, trimToNull(user.getDob()), true);
        changed |= setIfDifferent(profile::getGender, profile::setGender, trimToNull(user.getGender()), true);
        changed |= setIfDifferent(profile::getNationality, profile::setNationality, trimToNull(user.getNationality()), true);
        changed |= setIfDifferent(profile::getAddress, profile::setAddress, trimToNull(user.getAddress()), true);
        changed |= setIfDifferent(profile::getCccd, profile::setCccd, emptyToNull(cccd), true);
        changed |= setIfDifferent(profile::getCccdDate, profile::setCccdDate, trimToNull(user.getCccdDate()), true);
        changed |= setIfDifferent(profile::getCccdPlace, profile::setCccdPlace, trimToNull(user.getCccdPlace()), true);
        changed |= setIfDifferent(profile::getCccdFront, profile::setCccdFront, trimToNull(user.getCccdFront()), false);
        changed |= setIfDifferent(profile::getCccdBack, profile::setCccdBack, trimToNull(user.getCccdBack()), false);

        if (changed) {
            profile.setUpdatedAt(now);
            return customerProfileRepository.save(profile);
        }
        return profile;
    }

    public synchronized CustomerProfile syncFromBooking(Booking booking) {
        if (booking == null) {
            return null;
        }
        String candidateUserId = resolveCustomerUserId(booking.getUserId());
        String cccd = normalizeCccd(booking.getCccd());
        String normPhone = normalizePhone(booking.getPhone());
        String customerName = trimToNull(booking.getCustomerName());

        if (candidateUserId == null && cccd.isEmpty() && normPhone.isEmpty() && customerName == null) {
            return null;
        }

        CustomerProfile profile = findExistingProfile(candidateUserId, cccd, normPhone);
        Instant now = Instant.now();
        boolean isNew = profile == null;
        if (isNew) {
            profile = CustomerProfile.builder()
                    .id(HotelDomainUtils.generateUniqueId("CUS-", customerProfileRepository::existsById))
                    .preferredChannel(CHANNEL_ZALO)
                    .flagStatus(FLAG_NORMAL)
                    .preferences(new ArrayList<>())
                    .careNotes(new ArrayList<>())
                    .createdAt(booking.getCreatedAtInstant() != null ? booking.getCreatedAtInstant() : now)
                    .build();
        }

        boolean changed = isNew;
        if (candidateUserId != null && HotelDomainUtils.isBlank(profile.getUserId())) {
            profile.setUserId(candidateUserId);
            changed = true;
        }
        if (candidateUserId != null && !HotelDomainUtils.isBlank(booking.getUsername()) && HotelDomainUtils.isBlank(profile.getUsername())) {
            profile.setUsername(booking.getUsername().trim());
            changed = true;
        }
        if (customerName != null && (HotelDomainUtils.isBlank(profile.getFullName()) || HotelDomainUtils.isBlank(profile.getUserId()))) {
            if (!Objects.equals(profile.getFullName(), customerName)) {
                profile.setFullName(customerName);
                changed = true;
            }
        }
        changed |= setIfDifferent(profile::getPhone, profile::setPhone, trimToNull(booking.getPhone()), false);
        changed |= setIfDifferent(profile::getNormalizedPhone, profile::setNormalizedPhone, emptyToNull(normPhone), false);
        changed |= setIfDifferent(profile::getDob, profile::setDob, trimToNull(booking.getDob()), false);
        changed |= setIfDifferent(profile::getCccd, profile::setCccd, emptyToNull(cccd), false);
        changed |= setIfDifferent(profile::getCccdDate, profile::setCccdDate, trimToNull(booking.getCccdDate()), false);
        changed |= setIfDifferent(profile::getCccdPlace, profile::setCccdPlace, trimToNull(booking.getCccdPlace()), false);
        changed |= setIfDifferent(profile::getCccdFront, profile::setCccdFront, trimToNull(booking.getCccdFront()), false);
        changed |= setIfDifferent(profile::getCccdBack, profile::setCccdBack, trimToNull(booking.getCccdBack()), false);

        if (changed) {
            profile.setUpdatedAt(now);
            return customerProfileRepository.save(profile);
        }
        return profile;
    }

    public synchronized void syncAllFromUsersAndBookings() {
        List<User> allUsers = userRepository.findAll();
        Map<String, User> customerUsersById = new HashMap<>();
        for (User u : allUsers) {
            if (isCustomerAccount(u) && !HotelDomainUtils.isBlank(u.getId())) {
                customerUsersById.put(u.getId().trim(), u);
            }
        }
        List<Booking> allBookings = bookingRepository.findAll();
        List<CustomerProfile> existing = customerProfileRepository.findAll();

        Map<String, CustomerProfile> byUserId = new HashMap<>();
        Map<String, CustomerProfile> byCccd = new HashMap<>();
        Map<String, CustomerProfile> byPhone = new HashMap<>();
        List<CustomerProfile> toSave = new ArrayList<>();
        Set<CustomerProfile> dirty = new LinkedHashSet<>();

        for (CustomerProfile cp : existing) {
            registerInMaps(cp, byUserId, byCccd, byPhone);
        }

        Instant now = Instant.now();

        for (User u : customerUsersById.values()) {
            String userId = trimToNull(u.getId());
            String cccd = normalizeCccd(u.getCccd());
            String normPhone = normalizePhone(u.getPhone());

            CustomerProfile cp = matchInMaps(userId, cccd, normPhone, byUserId, byCccd, byPhone);
            boolean changed = false;
            if (cp == null) {
                cp = CustomerProfile.builder()
                        .id(HotelDomainUtils.generateUniqueId("CUS-", id -> customerProfileRepository.existsById(id) || containsId(toSave, id)))
                        .preferredChannel(CHANNEL_ZALO)
                        .flagStatus(FLAG_NORMAL)
                        .preferences(new ArrayList<>())
                        .careNotes(new ArrayList<>())
                        .createdAt(u.getCreatedAt() != null ? u.getCreatedAt() : now)
                        .build();
                toSave.add(cp);
                changed = true;
            }
            changed |= setIfDifferent(cp::getUserId, cp::setUserId, userId, true);
            changed |= setIfDifferent(cp::getUsername, cp::setUsername, trimToNull(u.getUsername()), true);
            String displayName = !HotelDomainUtils.isBlank(u.getFullName())
                    ? u.getFullName().trim()
                    : (!HotelDomainUtils.isBlank(u.getName()) ? u.getName().trim() : trimToNull(u.getUsername()));
            changed |= setIfDifferent(cp::getFullName, cp::setFullName, displayName, false);
            changed |= setIfDifferent(cp::getPhone, cp::setPhone, trimToNull(u.getPhone()), false);
            changed |= setIfDifferent(cp::getNormalizedPhone, cp::setNormalizedPhone, emptyToNull(normPhone), false);
            changed |= setIfDifferent(cp::getEmail, cp::setEmail, trimToNull(u.getEmail()), false);
            changed |= setIfDifferent(cp::getDob, cp::setDob, trimToNull(u.getDob()), false);
            changed |= setIfDifferent(cp::getGender, cp::setGender, trimToNull(u.getGender()), false);
            changed |= setIfDifferent(cp::getNationality, cp::setNationality, trimToNull(u.getNationality()), false);
            changed |= setIfDifferent(cp::getAddress, cp::setAddress, trimToNull(u.getAddress()), false);
            changed |= setIfDifferent(cp::getCccd, cp::setCccd, emptyToNull(cccd), false);
            changed |= setIfDifferent(cp::getCccdDate, cp::setCccdDate, trimToNull(u.getCccdDate()), false);
            changed |= setIfDifferent(cp::getCccdPlace, cp::setCccdPlace, trimToNull(u.getCccdPlace()), false);
            changed |= setIfDifferent(cp::getCccdFront, cp::setCccdFront, trimToNull(u.getCccdFront()), false);
            changed |= setIfDifferent(cp::getCccdBack, cp::setCccdBack, trimToNull(u.getCccdBack()), false);
            if (changed) {
                cp.setUpdatedAt(now);
                dirty.add(cp);
            }
            registerInMaps(cp, byUserId, byCccd, byPhone);
        }

        // Process bookings newest-first so latest name/contact fills missing fields cleanly
        List<Booking> sortedBookings = allBookings.stream()
                .sorted(Comparator
                        .comparing(Booking::getCreatedAtInstant, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Booking::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Booking::getId, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();

        for (Booking b : sortedBookings) {
            if (b == null) {
                continue;
            }
            String userId = (!HotelDomainUtils.isBlank(b.getUserId()) && customerUsersById.containsKey(b.getUserId().trim()))
                    ? b.getUserId().trim()
                    : null;
            String cccd = normalizeCccd(b.getCccd());
            String normPhone = normalizePhone(b.getPhone());
            String name = trimToNull(b.getCustomerName());
            if (userId == null && cccd.isEmpty() && normPhone.isEmpty()) {
                continue;
            }
            CustomerProfile cp = matchInMaps(userId, cccd, normPhone, byUserId, byCccd, byPhone);
            boolean changed = false;
            if (cp == null) {
                cp = CustomerProfile.builder()
                        .id(HotelDomainUtils.generateUniqueId("CUS-", id -> customerProfileRepository.existsById(id) || containsId(toSave, id)))
                        .preferredChannel(CHANNEL_ZALO)
                        .flagStatus(FLAG_NORMAL)
                        .preferences(new ArrayList<>())
                        .careNotes(new ArrayList<>())
                        .createdAt(b.getCreatedAtInstant() != null ? b.getCreatedAtInstant() : now)
                        .build();
                toSave.add(cp);
                changed = true;
            }
            changed |= setIfDifferent(cp::getUserId, cp::setUserId, userId, false);
            changed |= setIfDifferent(cp::getFullName, cp::setFullName, name, false);
            changed |= setIfDifferent(cp::getPhone, cp::setPhone, trimToNull(b.getPhone()), false);
            changed |= setIfDifferent(cp::getNormalizedPhone, cp::setNormalizedPhone, emptyToNull(normPhone), false);
            changed |= setIfDifferent(cp::getDob, cp::setDob, trimToNull(b.getDob()), false);
            changed |= setIfDifferent(cp::getCccd, cp::setCccd, emptyToNull(cccd), false);
            changed |= setIfDifferent(cp::getCccdDate, cp::setCccdDate, trimToNull(b.getCccdDate()), false);
            changed |= setIfDifferent(cp::getCccdPlace, cp::setCccdPlace, trimToNull(b.getCccdPlace()), false);
            changed |= setIfDifferent(cp::getCccdFront, cp::setCccdFront, trimToNull(b.getCccdFront()), false);
            changed |= setIfDifferent(cp::getCccdBack, cp::setCccdBack, trimToNull(b.getCccdBack()), false);
            if (changed) {
                cp.setUpdatedAt(now);
                dirty.add(cp);
            }
            registerInMaps(cp, byUserId, byCccd, byPhone);
        }

        if (!dirty.isEmpty()) {
            customerProfileRepository.saveAll(dirty);
        }
    }

    // -------------------------------------------------------------------------
    // Queries: List, Detail, Lookup, Loyalty Resolution, Booking Enrichment
    // -------------------------------------------------------------------------

    public CustomerListResponseDto getCustomerList(
            String search,
            String tier,
            String flagStatus,
            String segment,
            Boolean upcomingBirthday,
            String sortBy) {
        syncAllFromUsersAndBookings();

        List<CustomerProfile> profiles = customerProfileRepository.findAll();
        List<Booking> allBookings = bookingRepository.findAll();
        Map<String, User> usersById = loadUsersById(profiles);
        Map<String, String> roomTypeById = loadRoomTypeById();
        Map<String, List<Booking>> bookingsByProfile = groupBookingsByProfile(profiles, allBookings);

        List<CustomerSummaryDto> allSummaries = new ArrayList<>();
        long returningCount = 0;
        long vipAndGoldCount = 0;
        long upcomingBirthdayCount = 0;
        long watchlistCount = 0;
        long activeStaysCount = 0;

        for (CustomerProfile cp : profiles) {
            List<Booking> cpBookings = bookingsByProfile.getOrDefault(cp.getId(), List.of());
            User linkedUser = !HotelDomainUtils.isBlank(cp.getUserId()) ? usersById.get(cp.getUserId()) : null;
            CustomerSummaryDto dto = buildSummaryDto(cp, linkedUser, cpBookings, roomTypeById);
            allSummaries.add(dto);

            if (dto.isReturningGuest()) returningCount++;
            if (TIER_VIP.equals(dto.getEffectiveTier()) || TIER_GOLD.equals(dto.getEffectiveTier())) vipAndGoldCount++;
            if (dto.isUpcomingBirthday()) upcomingBirthdayCount++;
            if (FLAG_WATCHLIST.equals(dto.getFlagStatus())) watchlistCount++;
            if (dto.getActiveBookings() > 0) activeStaysCount++;
        }

        long totalCustomers = allSummaries.size();
        double retentionRate = totalCustomers > 0
                ? Math.round((returningCount * 1000.0) / totalCustomers) / 10.0
                : 0.0;

        CustomerKpiSummaryDto kpi = CustomerKpiSummaryDto.builder()
                .totalCustomers(totalCustomers)
                .returningCustomers(returningCount)
                .retentionRate(retentionRate)
                .vipAndGoldCount(vipAndGoldCount)
                .upcomingBirthdaysCount(upcomingBirthdayCount)
                .watchlistCount(watchlistCount)
                .activeStaysCount(activeStaysCount)
                .build();

        String q = search != null ? search.trim().toLowerCase(Locale.ROOT) : "";
        String normQPhone = normalizePhone(q);
        String tierFilter = (tier != null && !tier.isBlank() && !"ALL".equalsIgnoreCase(tier))
                ? tier.trim().toUpperCase(Locale.ROOT)
                : null;
        String flagFilter = (flagStatus != null && !flagStatus.isBlank() && !"ALL".equalsIgnoreCase(flagStatus))
                ? flagStatus.trim().toUpperCase(Locale.ROOT)
                : null;
        String segmentFilter = (segment != null && !segment.isBlank() && !"ALL".equalsIgnoreCase(segment))
                ? segment.trim().toUpperCase(Locale.ROOT)
                : null;

        List<CustomerSummaryDto> filtered = allSummaries.stream()
                .filter(c -> {
                    if (!q.isEmpty()) {
                        boolean match = containsIgnoreCase(c.getId(), q)
                                || containsIgnoreCase(c.getFullName(), q)
                                || containsIgnoreCase(c.getPhone(), q)
                                || (!normQPhone.isEmpty() && containsIgnoreCase(c.getNormalizedPhone(), normQPhone))
                                || containsIgnoreCase(c.getCccd(), q)
                                || containsIgnoreCase(c.getEmail(), q)
                                || containsIgnoreCase(c.getUsername(), q)
                                || containsIgnoreCase(c.getCompanyName(), q)
                                || (c.getPreferences() != null && c.getPreferences().stream().anyMatch(p -> containsIgnoreCase(p, q)));
                        if (!match) return false;
                    }
                    if (tierFilter != null && !tierFilter.equals(c.getEffectiveTier())) {
                        return false;
                    }
                    if (flagFilter != null && !flagFilter.equals(c.getFlagStatus())) {
                        return false;
                    }
                    if (Boolean.TRUE.equals(upcomingBirthday) && !c.isUpcomingBirthday()) {
                        return false;
                    }
                    if (segmentFilter != null) {
                        return switch (segmentFilter) {
                            case "RETURNING" -> c.isReturningGuest();
                            case "NEW_GUEST" -> !c.isReturningGuest();
                            case "ACTIVE" -> c.getActiveBookings() > 0;
                            case "BIRTHDAY" -> c.isUpcomingBirthday();
                            case "HAS_ACCOUNT" -> c.isHasAccount();
                            case "WALK_IN" -> !c.isHasAccount();
                            default -> true;
                        };
                    }
                    return true;
                })
                .sorted(buildCustomerComparator(sortBy))
                .toList();

        return CustomerListResponseDto.builder()
                .items(filtered)
                .kpi(kpi)
                .build();
    }

    public CustomerDetailDto getCustomerDetail(String customerId) {
        CustomerProfile cp = customerProfileRepository.findById(customerId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy hồ sơ khách hàng: " + customerId));
        User linkedUser = !HotelDomainUtils.isBlank(cp.getUserId())
                ? userRepository.findById(cp.getUserId()).orElse(null)
                : null;
        List<Booking> matchedBookings = findBookingsForProfile(cp);
        Map<String, String> roomTypeById = loadRoomTypeById();

        CustomerSummaryDto summary = buildSummaryDto(cp, linkedUser, matchedBookings, roomTypeById);

        String cccdFront = firstNonBlank(cp.getCccdFront(),
                linkedUser != null ? linkedUser.getCccdFront() : null,
                matchedBookings.stream().map(Booking::getCccdFront).filter(s -> !HotelDomainUtils.isBlank(s)).findFirst().orElse(null));
        String cccdBack = firstNonBlank(cp.getCccdBack(),
                linkedUser != null ? linkedUser.getCccdBack() : null,
                matchedBookings.stream().map(Booking::getCccdBack).filter(s -> !HotelDomainUtils.isBlank(s)).findFirst().orElse(null));

        List<CustomerNote> sortedNotes = new ArrayList<>(cp.getCareNotes() != null ? cp.getCareNotes() : List.of());
        sortedNotes.sort(Comparator.comparing(CustomerNote::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder())));

        return CustomerDetailDto.builder()
                .profile(summary)
                .cccdFront(cccdFront)
                .cccdBack(cccdBack)
                .careNotes(sortedNotes)
                .bookings(matchedBookings)
                .build();
    }

    public Optional<CustomerSummaryDto> lookupCustomer(String phone, String cccd) {
        String normCccd = normalizeCccd(cccd);
        String normPhone = normalizePhone(phone);
        if (normCccd.isEmpty() && normPhone.isEmpty()) {
            return Optional.empty();
        }
        CustomerProfile cp = findExistingProfile(null, normCccd, normPhone);
        if (cp == null) {
            syncAllFromUsersAndBookings();
            cp = findExistingProfile(null, normCccd, normPhone);
        }
        if (cp == null) {
            return Optional.empty();
        }
        User linkedUser = !HotelDomainUtils.isBlank(cp.getUserId())
                ? userRepository.findById(cp.getUserId()).orElse(null)
                : null;
        List<Booking> matchedBookings = findBookingsForProfile(cp);
        Map<String, String> roomTypeById = loadRoomTypeById();
        return Optional.of(buildSummaryDto(cp, linkedUser, matchedBookings, roomTypeById));
    }

    public LoyaltyPricingInfo resolveLoyaltyForBooking(String userId, String cccd, String phone) {
        String candidateUserId = resolveCustomerUserId(userId);
        String normCccd = normalizeCccd(cccd);
        String normPhone = normalizePhone(phone);
        if (candidateUserId == null && normCccd.isEmpty() && normPhone.isEmpty()) {
            return LoyaltyPricingInfo.defaultNew();
        }

        CustomerProfile cp = findExistingProfile(candidateUserId, normCccd, normPhone);
        if (cp == null && candidateUserId != null) {
            User u = userRepository.findById(candidateUserId).orElse(null);
            if (u != null && isCustomerAccount(u)) {
                cp = findExistingProfile(u.getId(), normalizeCccd(u.getCccd()), normalizePhone(u.getPhone()));
            }
        }

        List<Booking> bookings = cp != null
                ? findBookingsForProfile(cp)
                : findBookingsByIdentifiers(candidateUserId, normCccd, normPhone);
        int completedStays = 0;
        double totalSpent = 0.0;
        for (Booking b : bookings) {
            if (STATUS_COMPLETED.equals(b.getStatus())) {
                completedStays++;
                totalSpent += getCompletedBookingSpend(b);
            }
        }
        String computedTier = computeTier(completedStays, totalSpent);
        String overrideTier = cp != null ? trimToNull(cp.getTierOverride()) : null;
        String effectiveTier = overrideTier != null ? overrideTier.toUpperCase(Locale.ROOT) : computedTier;
        int discountPct = getDiscountPercentForTier(effectiveTier);
        return new LoyaltyPricingInfo(cp != null ? cp.getId() : null, effectiveTier, discountPct, completedStays, totalSpent);
    }

    public LoyaltyPricingInfo resolveLoyaltyForUser(User user) {
        if (!isCustomerAccount(user)) {
            return LoyaltyPricingInfo.defaultNew();
        }
        return resolveLoyaltyForBooking(user.getId(), user.getCccd(), user.getPhone());
    }

    public void enrichBookingsWithCustomerMeta(List<Booking> bookings) {
        if (bookings == null || bookings.isEmpty()) {
            return;
        }
        List<CustomerProfile> profiles = customerProfileRepository.findAll();
        if (profiles.isEmpty()) {
            return;
        }
        Map<String, CustomerProfile> byUserId = new HashMap<>();
        Map<String, CustomerProfile> byCccd = new HashMap<>();
        Map<String, CustomerProfile> byPhone = new HashMap<>();
        for (CustomerProfile cp : profiles) {
            registerInMaps(cp, byUserId, byCccd, byPhone);
        }

        // Load all bookings once to accurately compute completed stays & tier without N+1
        List<Booking> allBookings = bookingRepository.findAll();
        Map<String, List<Booking>> grouped = groupBookingsByProfile(profiles, allBookings);
        Map<String, CustomerProfile> profileById = new HashMap<>();
        Map<String, String> effectiveTierByProfile = new HashMap<>();
        Map<String, Integer> completedByProfile = new HashMap<>();

        for (CustomerProfile cp : profiles) {
            profileById.put(cp.getId(), cp);
            List<Booking> cpBookings = grouped.getOrDefault(cp.getId(), List.of());
            int completed = 0;
            double spent = 0.0;
            for (Booking cb : cpBookings) {
                if (STATUS_COMPLETED.equals(cb.getStatus())) {
                    completed++;
                    spent += getCompletedBookingSpend(cb);
                }
            }
            String computed = computeTier(completed, spent);
            String override = trimToNull(cp.getTierOverride());
            effectiveTierByProfile.put(cp.getId(), override != null ? override.toUpperCase(Locale.ROOT) : computed);
            completedByProfile.put(cp.getId(), completed);
        }

        for (Booking b : bookings) {
            if (b == null) continue;
            CustomerProfile matched = matchInMaps(
                    trimToNull(b.getUserId()),
                    normalizeCccd(b.getCccd()),
                    normalizePhone(b.getPhone()),
                    byUserId, byCccd, byPhone
            );
            if (matched == null) continue;
            b.setCustomerProfileId(matched.getId());
            b.setCustomerTier(effectiveTierByProfile.getOrDefault(matched.getId(), TIER_NEW));
            b.setCustomerCompletedStays(completedByProfile.getOrDefault(matched.getId(), 0));
            b.setCustomerFlagStatus(!HotelDomainUtils.isBlank(matched.getFlagStatus()) ? matched.getFlagStatus() : FLAG_NORMAL);
        }
    }

    // -------------------------------------------------------------------------
    // CRM Updates & Care Notes (Strict Fine-Grained RBAC)
    // -------------------------------------------------------------------------

    public CustomerDetailDto updateCustomerCrm(String customerId, CustomerCrmUpdateRequest req, UserPrincipal actor) {
        if (req == null) {
            throw new IllegalArgumentException("Dữ liệu cập nhật CSKH không hợp lệ.");
        }
        CustomerProfile cp = customerProfileRepository.findById(customerId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy hồ sơ khách hàng: " + customerId));

        boolean canManageNotes = HotelDomainUtils.hasAnyAuthority(
                actor, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "manage_customer_notes", "manage_customers");
        boolean canManageCustomers = HotelDomainUtils.hasAnyAuthority(
                actor, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "manage_customers");
        boolean canManageTier = HotelDomainUtils.hasAnyAuthority(
                actor, "ROLE_SYSADMIN", "ROLE_ADMIN", "manage_customer_tier");

        boolean touchesNotesFields = req.getPreferredChannel() != null
                || req.getCompanyName() != null
                || req.getTaxCode() != null
                || req.getPreferences() != null;
        boolean touchesFlagFields = req.getFlagStatus() != null || req.getFlagReason() != null;
        boolean touchesTierFields = Boolean.TRUE.equals(req.getClearTierOverride())
                || (req.getTierOverride() != null);

        if (touchesTierFields && !canManageTier) {
            throw new AccessDeniedException(
                    "Chỉ Quản trị viên (Admin) hoặc Giám đốc mới có quyền điều chỉnh hạng khách hàng thủ công.");
        }
        if (touchesFlagFields && !canManageCustomers) {
            throw new AccessDeniedException(
                    "Chỉ Quản lý lễ tân, Giám đốc hoặc SysAdmin mới có quyền gắn cờ trạng thái chăm sóc / cảnh báo khách hàng.");
        }
        if (touchesNotesFields && !canManageNotes) {
            throw new AccessDeniedException(
                    "Bạn không có quyền cập nhật sở thích hoặc thông tin CSKH của khách hàng.");
        }

        boolean tierChanged = false;
        String tierChangeDetail = "";
        boolean crmChanged = false;

        if (req.getPreferredChannel() != null) {
            String ch = req.getPreferredChannel().trim().toUpperCase(Locale.ROOT);
            if (!ch.isEmpty() && !VALID_CHANNELS.contains(ch)) {
                throw new IllegalArgumentException("Kênh liên hệ ưa thích không hợp lệ: " + req.getPreferredChannel());
            }
            cp.setPreferredChannel(ch.isEmpty() ? CHANNEL_ZALO : ch);
            crmChanged = true;
        }
        if (req.getCompanyName() != null) {
            cp.setCompanyName(trimToNull(req.getCompanyName()));
            crmChanged = true;
        }
        if (req.getTaxCode() != null) {
            String trimmedTax = trimToNull(req.getTaxCode());
            if (trimmedTax != null && !trimmedTax.matches("^\\d{10}(?:-\\d{3})?$")) {
                throw new IllegalArgumentException("Mã số thuế không hợp lệ (gồm 10 chữ số hoặc định dạng 10-3 chữ số).");
            }
            cp.setTaxCode(trimmedTax);
            crmChanged = true;
        }
        if (req.getPreferences() != null) {
            List<String> cleaned = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String tag : req.getPreferences()) {
                if (tag == null) continue;
                String t = tag.trim();
                if (!t.isEmpty() && seen.add(t.toLowerCase(Locale.ROOT))) {
                    cleaned.add(t.length() > 60 ? t.substring(0, 60) : t);
                }
            }
            cp.setPreferences(cleaned);
            crmChanged = true;
        }

        if (touchesFlagFields) {
            String nextFlagReason = req.getFlagReason() != null ? trimToNull(req.getFlagReason()) : cp.getFlagReason();
            if (req.getFlagStatus() != null) {
                String flag = req.getFlagStatus().trim().toUpperCase(Locale.ROOT);
                if (!VALID_FLAGS.contains(flag)) {
                    throw new IllegalArgumentException("Cờ trạng thái chăm sóc không hợp lệ: " + req.getFlagStatus());
                }
                if (!FLAG_NORMAL.equals(flag) && nextFlagReason == null) {
                    throw new IllegalArgumentException("Vui lòng nhập lý do khi gắn cờ chăm sóc hoặc cảnh báo khách hàng.");
                }
                cp.setFlagStatus(flag);
                if (FLAG_NORMAL.equals(flag) && req.getFlagReason() == null) {
                    cp.setFlagReason(null);
                }
                crmChanged = true;
            }
            if (req.getFlagReason() != null) {
                cp.setFlagReason(trimToNull(req.getFlagReason()));
                crmChanged = true;
            }
        }

        if (touchesTierFields) {
            String previousOverride = cp.getTierOverride();
            String actorLabel = actor != null
                    ? firstNonBlank(actor.getFullName(), actor.getUsername(), actor.getId())
                    : "Admin";
            if (Boolean.TRUE.equals(req.getClearTierOverride()) || (req.getTierOverride() != null && req.getTierOverride().isBlank())) {
                cp.setTierOverride(null);
                cp.setTierOverrideReason(null);
                cp.setTierOverrideBy(actorLabel);
                cp.setTierOverrideAt(Instant.now());
                tierChanged = !Objects.equals(previousOverride, null);
                tierChangeDetail = "Đặt lại hạng khách " + safeName(cp) + " về chế độ tự động theo lịch sử thanh toán";
            } else {
                String nextTier = normalizeTier(req.getTierOverride());
                String nextReason = trimToNull(req.getTierOverrideReason());
                if (nextReason == null) {
                    throw new IllegalArgumentException("Vui lòng nhập lý do khi điều chỉnh hạng thành viên thủ công.");
                }
                cp.setTierOverride(nextTier);
                cp.setTierOverrideReason(nextReason);
                cp.setTierOverrideBy(actorLabel);
                cp.setTierOverrideAt(Instant.now());
                tierChanged = !Objects.equals(previousOverride, nextTier);
                tierChangeDetail = "Điều chỉnh hạng khách " + safeName(cp) + " → " + getTierDisplayLabel(nextTier)
                        + " (-" + getDiscountPercentForTier(nextTier) + "%)"
                        + (cp.getTierOverrideReason() != null ? " · Lý do: " + cp.getTierOverrideReason() : "");
            }
        }

        cp.setUpdatedAt(Instant.now());
        customerProfileRepository.save(cp);

        if (tierChanged) {
            auditLogService.log("UPDATE_CUSTOMER_TIER", "CUSTOMER", cp.getId(), tierChangeDetail);
        }
        if (crmChanged) {
            auditLogService.log(
                    "UPDATE_CUSTOMER_CRM",
                    "CUSTOMER",
                    cp.getId(),
                    "Cập nhật thông tin CSKH cho khách " + safeName(cp)
                            + " (Cờ: " + cp.getFlagStatus() + ", Sở thích: " + (cp.getPreferences() != null ? cp.getPreferences().size() : 0) + " thẻ)"
            );
        }
        broadcastCustomerUpdated(cp);
        return getCustomerDetail(cp.getId());
    }

    public CustomerDetailDto addCareNote(String customerId, CustomerNoteRequest req, UserPrincipal actor) {
        CustomerProfile cp = customerProfileRepository.findById(customerId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy hồ sơ khách hàng: " + customerId));
        String content = req != null ? trimToNull(req.getContent()) : null;
        if (content == null) {
            throw new IllegalArgumentException("Nội dung ghi chú CSKH không được để trống.");
        }
        String category = (req.getCategory() != null && !req.getCategory().isBlank())
                ? req.getCategory().trim().toUpperCase(Locale.ROOT)
                : "CARE";
        if (!VALID_NOTE_CATEGORIES.contains(category)) {
            throw new IllegalArgumentException("Loại ghi chú CSKH không hợp lệ (chấp nhận: PREFERENCE, CARE, COMPLAINT, ALERT).");
        }
        String authorRole = resolvePrimaryRole(actor);
        CustomerNote note = CustomerNote.builder()
                .id("NOTE-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT))
                .category(category)
                .content(content)
                .createdById(actor != null ? actor.getId() : null)
                .createdByName(actor != null ? firstNonBlank(actor.getFullName(), actor.getUsername(), "Nhân viên") : "Hệ thống")
                .createdByRole(authorRole)
                .createdAt(Instant.now())
                .build();

        if (cp.getCareNotes() == null) {
            cp.setCareNotes(new ArrayList<>());
        }
        cp.getCareNotes().add(note);
        cp.setUpdatedAt(Instant.now());
        customerProfileRepository.save(cp);

        auditLogService.log(
                "ADD_CUSTOMER_NOTE",
                "CUSTOMER",
                cp.getId(),
                "Thêm ghi chú CSKH [" + category + "] cho khách " + safeName(cp)
        );
        broadcastCustomerUpdated(cp);
        return getCustomerDetail(cp.getId());
    }

    public CustomerDetailDto deleteCareNote(String customerId, String noteId, UserPrincipal actor) {
        CustomerProfile cp = customerProfileRepository.findById(customerId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy hồ sơ khách hàng: " + customerId));
        if (cp.getCareNotes() == null || cp.getCareNotes().isEmpty()) {
            throw new IllegalArgumentException("Không tìm thấy ghi chú CSKH cần xóa.");
        }
        boolean removed = cp.getCareNotes().removeIf(n -> noteId.equals(n.getId()));
        if (!removed) {
            throw new IllegalArgumentException("Không tìm thấy ghi chú CSKH với mã: " + noteId);
        }
        cp.setUpdatedAt(Instant.now());
        customerProfileRepository.save(cp);

        auditLogService.log(
                "DELETE_CUSTOMER_NOTE",
                "CUSTOMER",
                cp.getId(),
                "Xóa ghi chú CSKH " + noteId + " của khách " + safeName(cp)
        );
        broadcastCustomerUpdated(cp);
        return getCustomerDetail(cp.getId());
    }

    public void broadcastCustomerUpdated(CustomerProfile cp) {
        if (cp == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", cp.getId());
        payload.put("fullName", cp.getFullName());
        payload.put("flagStatus", cp.getFlagStatus());
        payload.put("tierOverride", cp.getTierOverride());
        realtimeNotificationService.broadcast("CUSTOMER_UPDATED", payload);
    }

    // -------------------------------------------------------------------------
    // Internal Helpers
    // -------------------------------------------------------------------------

    private CustomerSummaryDto buildSummaryDto(
            CustomerProfile cp,
            User linkedUser,
            List<Booking> bookings,
            Map<String, String> roomTypeById) {
        BookingStats stats = computeBookingStats(bookings, roomTypeById);
        String computedTier = computeTier(stats.completedStays(), stats.totalSpent());
        String overrideTier = trimToNull(cp.getTierOverride());
        String effectiveTier = overrideTier != null ? overrideTier.toUpperCase(Locale.ROOT) : computedTier;
        int discountPercent = getDiscountPercentForTier(effectiveTier);

        int trustScore = 30;
        if (linkedUser != null) {
            trustScore = trustScoreService.calculateTrustScore(linkedUser);
        } else {
            if (!HotelDomainUtils.isBlank(cp.getPhone())) trustScore += 10;
            if (stats.hasConfirmedBooking()) trustScore += 25;
            trustScore -= Math.min(45, stats.expiredHoldCount() * 15);
            trustScore = Math.max(0, Math.min(100, trustScore));
        }

        String dob = firstNonBlank(cp.getDob(), linkedUser != null ? linkedUser.getDob() : null);
        Integer daysUntilBirthday = computeDaysUntilBirthday(dob);
        boolean upcomingBirthday = daysUntilBirthday != null && daysUntilBirthday >= 0 && daysUntilBirthday <= 7;

        boolean hasCccdImages = !HotelDomainUtils.isBlank(firstNonBlank(cp.getCccdFront(), linkedUser != null ? linkedUser.getCccdFront() : null))
                && !HotelDomainUtils.isBlank(firstNonBlank(cp.getCccdBack(), linkedUser != null ? linkedUser.getCccdBack() : null));

        return CustomerSummaryDto.builder()
                .id(cp.getId())
                .userId(cp.getUserId())
                .username(firstNonBlank(cp.getUsername(), linkedUser != null ? linkedUser.getUsername() : null))
                .fullName(firstNonBlank(cp.getFullName(), linkedUser != null ? linkedUser.getFullName() : null, "Khách hàng"))
                .phone(firstNonBlank(cp.getPhone(), linkedUser != null ? linkedUser.getPhone() : null))
                .normalizedPhone(cp.getNormalizedPhone())
                .email(firstNonBlank(cp.getEmail(), linkedUser != null ? linkedUser.getEmail() : null))
                .dob(dob)
                .gender(firstNonBlank(cp.getGender(), linkedUser != null ? linkedUser.getGender() : null))
                .nationality(firstNonBlank(cp.getNationality(), linkedUser != null ? linkedUser.getNationality() : null))
                .address(firstNonBlank(cp.getAddress(), linkedUser != null ? linkedUser.getAddress() : null))
                .cccd(firstNonBlank(cp.getCccd(), linkedUser != null ? linkedUser.getCccd() : null))
                .cccdDate(firstNonBlank(cp.getCccdDate(), linkedUser != null ? linkedUser.getCccdDate() : null))
                .cccdPlace(firstNonBlank(cp.getCccdPlace(), linkedUser != null ? linkedUser.getCccdPlace() : null))
                .hasAccount(!HotelDomainUtils.isBlank(cp.getUserId()))
                .hasCccdImages(hasCccdImages)
                .computedTier(computedTier)
                .tierOverride(overrideTier)
                .tierOverrideReason(cp.getTierOverrideReason())
                .tierOverrideBy(cp.getTierOverrideBy())
                .tierOverrideAt(cp.getTierOverrideAt())
                .effectiveTier(effectiveTier)
                .discountPercent(discountPercent)
                .returningGuest(stats.completedStays() >= 1)
                .totalBookings(stats.totalBookings())
                .completedStays(stats.completedStays())
                .activeBookings(stats.activeBookings())
                .cancelledCount(stats.cancelledCount())
                .expiredHoldCount(stats.expiredHoldCount())
                .noShowCount(stats.noShowCount())
                .totalNights(stats.totalNights())
                .totalSpent(stats.totalSpent())
                .averageSpend(stats.averageSpend())
                .lastStayDate(stats.lastStayDate())
                .favoriteRoomType(stats.favoriteRoomType())
                .favoriteAddon(stats.favoriteAddon())
                .trustScore(trustScore)
                .upcomingBirthday(upcomingBirthday)
                .daysUntilBirthday(daysUntilBirthday)
                .flagStatus(!HotelDomainUtils.isBlank(cp.getFlagStatus()) ? cp.getFlagStatus() : FLAG_NORMAL)
                .flagReason(cp.getFlagReason())
                .preferences(cp.getPreferences() != null ? new ArrayList<>(cp.getPreferences()) : new ArrayList<>())
                .preferredChannel(!HotelDomainUtils.isBlank(cp.getPreferredChannel()) ? cp.getPreferredChannel() : CHANNEL_ZALO)
                .companyName(cp.getCompanyName())
                .taxCode(cp.getTaxCode())
                .notesCount(cp.getCareNotes() != null ? cp.getCareNotes().size() : 0)
                .createdAt(cp.getCreatedAt())
                .updatedAt(cp.getUpdatedAt())
                .build();
    }

    private BookingStats computeBookingStats(List<Booking> bookings, Map<String, String> roomTypeById) {
        int totalBookings = 0;
        int completedStays = 0;
        int activeBookings = 0;
        int cancelledCount = 0;
        int expiredHoldCount = 0;
        int noShowCount = 0;
        int totalNights = 0;
        double totalSpent = 0.0;
        String lastStayDate = null;
        boolean hasConfirmed = false;

        Map<String, Integer> roomTypeCounts = new HashMap<>();
        Map<String, Integer> addonCounts = new HashMap<>();

        for (Booking b : bookings) {
            if (b == null) continue;
            totalBookings++;
            String status = b.getStatus() != null ? b.getStatus() : "";
            if (STATUS_COMPLETED.equals(status)) {
                completedStays++;
                hasConfirmed = true;
                totalSpent += getCompletedBookingSpend(b);
                totalNights += resolveNights(b);
                String stayDate = firstNonBlank(b.getCheckOut(), b.getCheckIn());
                if (stayDate != null && (lastStayDate == null || stayDate.compareTo(lastStayDate) > 0)) {
                    lastStayDate = stayDate;
                }
            } else if (ACTIVE_BOOKING_STATUSES.contains(status)) {
                activeBookings++;
                if ("Chờ check-in".equals(status) || "Đã check-in".equals(status)) {
                    hasConfirmed = true;
                    totalNights += resolveNights(b);
                    String stayDate = firstNonBlank(b.getCheckIn(), b.getCheckOut());
                    if (stayDate != null && (lastStayDate == null || stayDate.compareTo(lastStayDate) > 0)) {
                        lastStayDate = stayDate;
                    }
                }
            } else if (STATUS_CANCELLED.equals(status)) {
                cancelledCount++;
            } else if (STATUS_EXPIRED.equals(status)) {
                expiredHoldCount++;
            } else if (STATUS_NO_SHOW.equals(status)) {
                noShowCount++;
            }

            if (!STATUS_CANCELLED.equals(status) && !STATUS_EXPIRED.equals(status) && !STATUS_NO_SHOW.equals(status)) {
                String rType = roomTypeById.get(b.getRoomId());
                if (rType != null && !rType.isBlank()) {
                    roomTypeCounts.merge(rType, 1, Integer::sum);
                }
                if (b.getAddons() != null) {
                    for (String addon : b.getAddons()) {
                        if (addon != null && !addon.isBlank()) {
                            addonCounts.merge(addon.trim(), 1, Integer::sum);
                        }
                    }
                }
            }
        }

        double averageSpend = completedStays > 0 ? Math.round(totalSpent / completedStays) : 0.0;
        String favoriteRoomType = findTopKey(roomTypeCounts);
        String favoriteAddon = findTopKey(addonCounts);

        return new BookingStats(
                totalBookings, completedStays, activeBookings, cancelledCount, expiredHoldCount, noShowCount,
                totalNights, totalSpent, averageSpend, lastStayDate, favoriteRoomType, favoriteAddon, hasConfirmed
        );
    }

    public CustomerProfile recordNoShowAndSync(Booking booking) {
        if (booking == null) {
            return null;
        }
        CustomerProfile cp = syncFromBooking(booking);
        if (cp == null) {
            return null;
        }
        String normPhone = normalizePhone(cp.getPhone());
        String cccd = normalizeCccd(cp.getCccd());
        String cpUserId = cp.getUserId();
        long noShowCount = bookingRepository.findAll().stream()
                .filter(b -> STATUS_NO_SHOW.equals(b.getStatus()))
                .filter(b -> (!HotelDomainUtils.isBlank(cpUserId) && cpUserId.equals(b.getUserId()))
                        || (!cccd.isEmpty() && cccd.equals(normalizeCccd(b.getCccd())))
                        || (!normPhone.isEmpty() && normPhone.equals(normalizePhone(b.getPhone()))))
                .count();
        if (noShowCount >= 2 && (HotelDomainUtils.isBlank(cp.getFlagStatus()) || FLAG_NORMAL.equals(cp.getFlagStatus()))) {
            cp.setFlagStatus(FLAG_WATCHLIST);
            cp.setFlagReason("Tự động gắn cờ: Khách không đến (No-Show) " + noShowCount + " lần");
            cp.setUpdatedAt(Instant.now());
            cp = customerProfileRepository.save(cp);
        }
        broadcastCustomerUpdated(cp);
        return cp;
    }

    private Integer computeDaysUntilBirthday(String dob) {
        LocalDate parsed = HotelDomainUtils.parseLocalDate(dob);
        if (parsed == null) {
            return null;
        }
        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
        try {
            MonthDay md = MonthDay.of(parsed.getMonthValue(), parsed.getDayOfMonth());
            LocalDate nextBirthday = md.atYear(today.getYear());
            if (nextBirthday.isBefore(today)) {
                nextBirthday = md.atYear(today.getYear() + 1);
            }
            return (int) ChronoUnit.DAYS.between(today, nextBirthday);
        } catch (Exception ex) {
            return null;
        }
    }

    private Comparator<CustomerSummaryDto> buildCustomerComparator(String sortBy) {
        String key = sortBy != null ? sortBy.trim().toLowerCase(Locale.ROOT) : "spent";
        return switch (key) {
            case "stays" -> Comparator.comparingInt(CustomerSummaryDto::getCompletedStays).reversed()
                    .thenComparing(Comparator.comparingDouble(CustomerSummaryDto::getTotalSpent).reversed());
            case "tier" -> Comparator.comparingInt((CustomerSummaryDto c) -> getTierRank(c.getEffectiveTier())).reversed()
                    .thenComparing(Comparator.comparingDouble(CustomerSummaryDto::getTotalSpent).reversed());
            case "recent" -> Comparator.comparing(CustomerSummaryDto::getLastStayDate, Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(CustomerSummaryDto::getUpdatedAt, Comparator.nullsLast(Comparator.reverseOrder()));
            case "name" -> Comparator.comparing(c -> c.getFullName() != null ? c.getFullName().toLowerCase(Locale.ROOT) : "");
            case "birthday" -> Comparator.comparing(CustomerSummaryDto::getDaysUntilBirthday, Comparator.nullsLast(Comparator.naturalOrder()));
            default -> Comparator.comparingDouble(CustomerSummaryDto::getTotalSpent).reversed()
                    .thenComparing(Comparator.comparingInt(CustomerSummaryDto::getCompletedStays).reversed())
                    .thenComparing(CustomerSummaryDto::getUpdatedAt, Comparator.nullsLast(Comparator.reverseOrder()));
        };
    }

    private CustomerProfile findExistingProfile(String userId, String normCccd, String normPhone) {
        if (userId != null && !userId.isBlank()) {
            Optional<CustomerProfile> byUser = customerProfileRepository.findByUserId(userId.trim());
            if (byUser.isPresent()) {
                return byUser.get();
            }
        }
        if (normCccd != null && !normCccd.isEmpty()) {
            List<CustomerProfile> byCccd = customerProfileRepository.findAllByCccd(normCccd);
            if (!byCccd.isEmpty()) {
                return byCccd.get(0);
            }
        }
        if (normPhone != null && !normPhone.isEmpty()) {
            List<CustomerProfile> byPhone = customerProfileRepository.findAllByNormalizedPhone(normPhone);
            if (!byPhone.isEmpty()) {
                return byPhone.get(0);
            }
        }
        return null;
    }

    private List<Booking> findBookingsForProfile(CustomerProfile cp) {
        return findBookingsByIdentifiers(cp.getUserId(), normalizeCccd(cp.getCccd()), cp.getNormalizedPhone());
    }

    private List<Booking> findBookingsByIdentifiers(String userId, String normCccd, String normPhone) {
        List<Booking> all = bookingRepository.findAll();
        List<Booking> matched = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        for (Booking b : all) {
            if (b == null || (b.getId() != null && !seenIds.add(b.getId()))) {
                continue;
            }
            boolean matchUser = !HotelDomainUtils.isBlank(userId) && userId.equals(trimToNull(b.getUserId()));
            boolean matchCccd = normCccd != null && !normCccd.isEmpty() && normCccd.equals(normalizeCccd(b.getCccd()));
            boolean matchPhone = normPhone != null && !normPhone.isEmpty() && normPhone.equals(normalizePhone(b.getPhone()));
            if (matchUser || matchCccd || matchPhone) {
                matched.add(b);
            }
        }
        matched.sort(Comparator
                .comparing(Booking::getCreatedAtInstant, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Booking::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Booking::getId, Comparator.nullsLast(Comparator.reverseOrder())));
        return matched;
    }

    private Map<String, List<Booking>> groupBookingsByProfile(List<CustomerProfile> profiles, List<Booking> allBookings) {
        Map<String, CustomerProfile> byUserId = new HashMap<>();
        Map<String, CustomerProfile> byCccd = new HashMap<>();
        Map<String, CustomerProfile> byPhone = new HashMap<>();
        for (CustomerProfile cp : profiles) {
            registerInMaps(cp, byUserId, byCccd, byPhone);
        }

        Map<String, List<Booking>> result = new HashMap<>();
        Map<String, Set<String>> seenBookingIds = new HashMap<>();
        for (Booking b : allBookings) {
            if (b == null) continue;
            CustomerProfile matched = matchInMaps(
                    trimToNull(b.getUserId()),
                    normalizeCccd(b.getCccd()),
                    normalizePhone(b.getPhone()),
                    byUserId, byCccd, byPhone
            );
            if (matched == null) continue;
            Set<String> seen = seenBookingIds.computeIfAbsent(matched.getId(), k -> new HashSet<>());
            if (b.getId() == null || seen.add(b.getId())) {
                result.computeIfAbsent(matched.getId(), k -> new ArrayList<>()).add(b);
            }
        }
        return result;
    }

    private Map<String, User> loadUsersById(List<CustomerProfile> profiles) {
        Set<String> userIds = new HashSet<>();
        for (CustomerProfile cp : profiles) {
            if (!HotelDomainUtils.isBlank(cp.getUserId())) {
                userIds.add(cp.getUserId().trim());
            }
        }
        Map<String, User> map = new HashMap<>();
        if (!userIds.isEmpty()) {
            for (User u : userRepository.findAllById(userIds)) {
                if (u != null && !HotelDomainUtils.isBlank(u.getId())) {
                    map.put(u.getId().trim(), u);
                }
            }
        }
        return map;
    }

    private Map<String, String> loadRoomTypeById() {
        Map<String, String> map = new HashMap<>();
        for (Room r : roomRepository.findAll()) {
            if (r != null && !HotelDomainUtils.isBlank(r.getId()) && !HotelDomainUtils.isBlank(r.getType())) {
                map.put(r.getId().trim(), r.getType().trim());
            }
        }
        return map;
    }

    private String resolveCustomerUserId(String userId) {
        String trimmed = trimToNull(userId);
        if (trimmed == null) {
            return null;
        }
        User u = userRepository.findById(trimmed).orElse(null);
        if (u != null && !isCustomerAccount(u)) {
            return null;
        }
        return trimmed;
    }

    private String resolvePrimaryRole(UserPrincipal actor) {
        if (actor == null || actor.getAuthorities() == null) {
            return "";
        }
        return actor.getAuthorities().stream()
                .map(a -> a.getAuthority())
                .filter(a -> a != null && a.startsWith("ROLE_"))
                .findFirst()
                .orElse("");
    }

    private static void registerInMaps(
            CustomerProfile cp,
            Map<String, CustomerProfile> byUserId,
            Map<String, CustomerProfile> byCccd,
            Map<String, CustomerProfile> byPhone) {
        if (cp == null) return;
        if (!HotelDomainUtils.isBlank(cp.getUserId())) {
            byUserId.putIfAbsent(cp.getUserId().trim(), cp);
        }
        String cccd = normalizeCccd(cp.getCccd());
        if (!cccd.isEmpty()) {
            byCccd.putIfAbsent(cccd, cp);
        }
        String phone = normalizePhone(cp.getNormalizedPhone() != null ? cp.getNormalizedPhone() : cp.getPhone());
        if (!phone.isEmpty()) {
            byPhone.putIfAbsent(phone, cp);
        }
    }

    private static CustomerProfile matchInMaps(
            String userId,
            String normCccd,
            String normPhone,
            Map<String, CustomerProfile> byUserId,
            Map<String, CustomerProfile> byCccd,
            Map<String, CustomerProfile> byPhone) {
        if (userId != null && byUserId.containsKey(userId)) {
            return byUserId.get(userId);
        }
        if (normCccd != null && !normCccd.isEmpty() && byCccd.containsKey(normCccd)) {
            return byCccd.get(normCccd);
        }
        if (normPhone != null && !normPhone.isEmpty() && byPhone.containsKey(normPhone)) {
            return byPhone.get(normPhone);
        }
        return null;
    }

    private static int resolveNights(Booking b) {
        if (b.getNights() != null && b.getNights() > 0) {
            return b.getNights();
        }
        LocalDate ci = HotelDomainUtils.parseLocalDate(b.getCheckIn());
        LocalDate co = HotelDomainUtils.parseLocalDate(b.getCheckOut());
        if (ci != null && co != null && co.isAfter(ci)) {
            return (int) ChronoUnit.DAYS.between(ci, co);
        }
        return 1;
    }

    private static String findTopKey(Map<String, Integer> counts) {
        return counts.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse(null);
    }

    private static boolean containsId(List<CustomerProfile> list, String id) {
        return list.stream().anyMatch(p -> id.equals(p.getId()));
    }

    private static boolean setIfDifferent(
            java.util.function.Supplier<String> getter,
            java.util.function.Consumer<String> setter,
            String incoming,
            boolean overwrite) {
        if (incoming == null || incoming.isBlank()) {
            return false;
        }
        String current = getter.get();
        if (overwrite) {
            if (!Objects.equals(current, incoming)) {
                setter.accept(incoming);
                return true;
            }
            return false;
        }
        if (HotelDomainUtils.isBlank(current)) {
            setter.accept(incoming);
            return true;
        }
        return false;
    }

    private static String trimToNull(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String emptyToNull(String raw) {
        return (raw == null || raw.isEmpty()) ? null : raw;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private static boolean containsIgnoreCase(String value, String queryLower) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(queryLower);
    }

    private static String safeName(CustomerProfile cp) {
        return firstNonBlank(cp.getFullName(), cp.getPhone(), cp.getId());
    }
}
