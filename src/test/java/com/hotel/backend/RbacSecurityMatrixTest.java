package com.hotel.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.config.JwtTokenProvider;
import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.StaffRequest;
import com.hotel.backend.models.AuditLog;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.RefundRequest;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.HoldAttempt;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.TrustScoreService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "app.booking.expiry-sweep-ms=3600000")
class RbacSecurityMatrixTest {

    private static final String TEST_ROOM_1 = "TEST-RBAC-RM-101";
    private static final String TEST_ROOM_2 = "TEST-RBAC-RM-102";
    private static final String TEST_ROOM_NEW = "TEST-RBAC-RM-999";
    private static final String TEST_BOOKING_PREFIX = "TEST-RBAC-BK-";

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private MongoTemplate mongoTemplate;

    @Autowired
    private RoomRepository roomRepository;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private TrustScoreService trustScoreService;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Set<String> trackedBookingIds = new HashSet<>();
    private final Set<String> trackedRoomIds = new HashSet<>(Set.of(TEST_ROOM_1, TEST_ROOM_2, TEST_ROOM_NEW));
    private final Set<String> trackedUserIds = new HashSet<>();

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
        cleanupTestData();
    }

    @AfterEach
    void tearDown() {
        cleanupTestData();
    }

    private void cleanupTestData() {
        Set<String> allBookingIds = new HashSet<>(trackedBookingIds);
        List<Booking> foundBookings = mongoTemplate.find(
                Query.query(new Criteria().orOperator(
                        Criteria.where("_id").regex("^" + TEST_BOOKING_PREFIX),
                        Criteria.where("roomId").in(trackedRoomIds)
                )),
                Booking.class
        );
        for (Booking b : foundBookings) {
            if (b.getId() != null) {
                allBookingIds.add(b.getId());
            }
        }

        if (!allBookingIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("bookingId").in(allBookingIds)), Transaction.class);
            mongoTemplate.remove(Query.query(Criteria.where("bookingId").in(allBookingIds)), RoomNightLock.class);
            mongoTemplate.remove(Query.query(Criteria.where("bookingId").in(allBookingIds)), BookingSaga.class);
            mongoTemplate.remove(Query.query(Criteria.where("bookingId").in(allBookingIds)), HoldAttempt.class);
            mongoTemplate.remove(Query.query(Criteria.where("_id").in(allBookingIds)), Booking.class);
            mongoTemplate.remove(Query.query(Criteria.where("entityId").in(allBookingIds)), AuditLog.class);
        }

        mongoTemplate.remove(Query.query(Criteria.where("roomId").in(trackedRoomIds)), RoomNightLock.class);
        mongoTemplate.remove(Query.query(Criteria.where("roomId").in(trackedRoomIds)), BookingSaga.class);
        mongoTemplate.remove(Query.query(Criteria.where("roomId").in(trackedRoomIds)), HoldAttempt.class);
        mongoTemplate.remove(Query.query(Criteria.where("entityId").in(trackedRoomIds)), AuditLog.class);
        mongoTemplate.remove(Query.query(Criteria.where("_id").in(trackedRoomIds)), Room.class);

        if (!trackedUserIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("userId").in(trackedUserIds)), HoldAttempt.class);
            mongoTemplate.remove(Query.query(Criteria.where("entityId").in(trackedUserIds)), AuditLog.class);
            mongoTemplate.remove(Query.query(Criteria.where("_id").in(trackedUserIds)), User.class);
            trackedUserIds.forEach(trustScoreService::invalidateCache);
        }

        trackedBookingIds.clear();
        trackedUserIds.clear();
    }

    private UserPrincipal buildPrincipal(String id, String username, String... authorities) {
        List<SimpleGrantedAuthority> authList = Arrays.stream(authorities)
                .map(SimpleGrantedAuthority::new)
                .toList();
        return new UserPrincipal(id, username, "encoded", username + "@test.local", "Test " + username, true, authList);
    }

    private Room seedRoom(String id, String name, String type, double price, String status) {
        Instant now = Instant.now();
        return roomRepository.save(Room.builder()
                .id(id)
                .name(name)
                .type(type)
                .price(price)
                .status(status)
                .beds("1 Giường King")
                .view("Thành phố")
                .size("40m2")
                .maxGuests(4)
                .createdAt(now)
                .updatedAt(now)
                .build());
    }

    private Booking seedBooking(String roomId, String status, String checkIn, String checkOut) {
        String id = TEST_BOOKING_PREFIX + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        trackedBookingIds.add(id);
        return bookingRepository.save(Booking.builder()
                .id(id)
                .customerName("TEST RBAC GUEST")
                .phone("0901234567")
                .roomId(roomId)
                .roomName("Test Room")
                .checkIn(checkIn)
                .checkOut(checkOut)
                .nights(2)
                .guestCount(2)
                .totalAmount(3_000_000.0)
                .depositAmount(1_500_000.0)
                .paidAmount(1_500_000.0)
                .remainingAmount(1_500_000.0)
                .depositMethod("VietQR")
                .status(status)
                .createdAt("2026-12-20")
                .createdAtInstant(Instant.now())
                .build());
    }

    private String bookingPayloadJson(String bookingId, String roomId, String checkIn, String checkOut) throws Exception {
        return objectMapper.writeValueAsString(Booking.builder()
                .id(bookingId)
                .roomId(roomId)
                .checkIn(checkIn)
                .checkOut(checkOut)
                .customerName("TEST RBAC GUEST")
                .phone("0901234567")
                .guestCount(2)
                .depositMethod("VietQR")
                .depositAmount(1_500_000.0)
                .build());
    }

    private UserPrincipal seedCustomerPrincipal() {
        Instant now = Instant.now();
        String userId = "TEST-RBAC-USR-" + UUID.randomUUID().toString().substring(0, 8);
        trackedUserIds.add(userId);
        User user = User.builder()
                .id(userId)
                .username(userId.toLowerCase())
                .password("encoded")
                .fullName("TEST RBAC Customer")
                .email(userId.toLowerCase() + "@test.local")
                .roleId("ROLE_USER")
                .roles(Set.of("ROLE_USER"))
                .active(true)
                .trustScore(40)
                .holdExpiredCount24h(0)
                .phoneVerified(false)
                .createdAt(now.minus(Duration.ofDays(2)))
                .build();
        userRepository.save(user);
        return UserPrincipal.create(user);
    }

    @Test
    void receptionLite_getMatrix_returns200OnlyForBookingsAnd403ForRestrictedAndAdminEndpoints() throws Exception {
        UserPrincipal lite = buildPrincipal(
                "TEST-RBAC-LITE-GET",
                "test_reception_lite",
                "ROLE_TEST_RECEPTION_LITE",
                "view_kpi",
                "manage_bookings"
        );

        mockMvc.perform(get("/api/public/bookings").with(user(lite)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        List<String> forbiddenUrls = List.of(
                "/api/public/sagas",
                "/api/public/roles",
                "/api/public/transactions",
                "/api/public/transactions/summary",
                "/api/public/transactions/paged",
                "/api/public/staff",
                "/api/public/audit-logs"
        );
        for (String url : forbiddenUrls) {
            mockMvc.perform(get(url).with(user(lite)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.success").value(false));
        }

        // Authenticated user without SYSADMIN/ADMIN receives 403 (not 401) on /api/admin/**
        mockMvc.perform(get("/api/admin/users").with(user(lite)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));

        mockMvc.perform(get("/api/admin/roles").with(user(lite)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    void receptionLite_writeMatrix_returns403ForCreateCancelCheckInChangeRoomDeleteAndRoomWrite() throws Exception {
        Room room1 = seedRoom(TEST_ROOM_1, "RBAC Room 101", "Deluxe", 1_500_000.0, "Trống");
        seedRoom(TEST_ROOM_2, "RBAC Room 102", "Deluxe", 1_500_000.0, "Trống");
        Booking booking = seedBooking(TEST_ROOM_1, "Chờ check-in", "2027-11-10", "2027-11-12");

        UserPrincipal liteOnly = buildPrincipal(
                "TEST-RBAC-LITE-W1",
                "test_reception_lite_w1",
                "ROLE_TEST_RECEPTION_LITE",
                "view_kpi",
                "manage_bookings"
        );
        UserPrincipal liteWithRoleUser = buildPrincipal(
                "TEST-RBAC-LITE-W2",
                "test_reception_lite_w2",
                "ROLE_TEST_RECEPTION_LITE",
                "ROLE_USER",
                "view_kpi",
                "manage_bookings"
        );

        String newBookingId = TEST_BOOKING_PREFIX + "DENY1";
        trackedBookingIds.add(newBookingId);
        String newBookingJson = bookingPayloadJson(newBookingId, TEST_ROOM_1, "2027-11-20", "2027-11-22");

        // manage_bookings alone cannot create walk-in booking (even if ROLE_USER is also attached)
        mockMvc.perform(post("/api/public/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(newBookingJson)
                        .with(user(liteOnly)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));

        mockMvc.perform(post("/api/public/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(newBookingJson)
                        .with(user(liteWithRoleUser)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));

        // manage_bookings cannot cancel / check-in / check-out
        mockMvc.perform(put("/api/public/bookings/{id}/status", booking.getId())
                        .param("status", "Đã hủy")
                        .with(user(liteOnly)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));

        mockMvc.perform(put("/api/public/bookings/{id}/status", booking.getId())
                        .param("status", "Đã check-in")
                        .with(user(liteOnly)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));

        mockMvc.perform(put("/api/public/bookings/{id}/status", booking.getId())
                        .param("status", "Đã hoàn thành")
                        .with(user(liteOnly)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));

        // manage_bookings cannot change room
        mockMvc.perform(put("/api/public/bookings/{id}/change-room", booking.getId())
                        .param("targetRoomId", TEST_ROOM_2)
                        .with(user(liteOnly)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));

        // manage_bookings cannot delete booking
        mockMvc.perform(delete("/api/public/bookings/{id}", booking.getId())
                        .with(user(liteOnly)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));

        // manage_bookings cannot create/update room
        String roomPayload = objectMapper.writeValueAsString(Room.builder()
                .id(room1.getId())
                .name(room1.getName())
                .type(room1.getType())
                .price(room1.getPrice())
                .status("Đang dọn")
                .build());
        mockMvc.perform(post("/api/public/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(roomPayload)
                        .with(user(liteOnly)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    void roomCleaningOnly_cannotCreateOrModifyCatalogOrSetOccupied_canUpdateCleaningStatus() throws Exception {
        Room existing = seedRoom(TEST_ROOM_1, "RBAC Cleaning Room", "Standard", 1_200_000.0, "Đang dọn");
        UserPrincipal cleaner = buildPrincipal(
                "TEST-RBAC-CLEANER",
                "test_cleaner",
                "ROLE_HOUSEKEEPING",
                "room_cleaning"
        );

        // Cannot create a new room
        String createPayload = objectMapper.writeValueAsString(Room.builder()
                .id(TEST_ROOM_NEW)
                .name("Unauthorized New Room")
                .type("Suite")
                .price(5_000_000.0)
                .status("Trống")
                .build());
        mockMvc.perform(post("/api/public/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload)
                        .with(user(cleaner)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));
        assertThat(roomRepository.existsById(TEST_ROOM_NEW)).isFalse();

        // Cannot modify price
        String priceTamperPayload = objectMapper.writeValueAsString(Room.builder()
                .id(existing.getId())
                .name(existing.getName())
                .type(existing.getType())
                .price(1.0)
                .status("Trống")
                .build());
        mockMvc.perform(post("/api/public/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(priceTamperPayload)
                        .with(user(cleaner)))
                .andExpect(status().isForbidden());

        // Cannot modify name
        String nameTamperPayload = objectMapper.writeValueAsString(Room.builder()
                .id(existing.getId())
                .name("Hacked Room Name")
                .type(existing.getType())
                .price(existing.getPrice())
                .status("Trống")
                .build());
        mockMvc.perform(post("/api/public/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(nameTamperPayload)
                        .with(user(cleaner)))
                .andExpect(status().isForbidden());

        // Cannot modify type
        String typeTamperPayload = objectMapper.writeValueAsString(Room.builder()
                .id(existing.getId())
                .name(existing.getName())
                .type("Presidential Villa")
                .price(existing.getPrice())
                .status("Trống")
                .build());
        mockMvc.perform(post("/api/public/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(typeTamperPayload)
                        .with(user(cleaner)))
                .andExpect(status().isForbidden());

        // Cannot set status to Đang thuê
        String occupiedPayload = objectMapper.writeValueAsString(Room.builder()
                .id(existing.getId())
                .name(existing.getName())
                .type(existing.getType())
                .price(existing.getPrice())
                .status("Đang thuê")
                .build());
        mockMvc.perform(post("/api/public/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(occupiedPayload)
                        .with(user(cleaner)))
                .andExpect(status().isForbidden());

        // Verify catalog fields remain untouched
        Room afterDenied = roomRepository.findById(existing.getId()).orElseThrow();
        assertThat(afterDenied.getName()).isEqualTo("RBAC Cleaning Room");
        assertThat(afterDenied.getType()).isEqualTo("Standard");
        assertThat(afterDenied.getPrice()).isEqualTo(1_200_000.0);
        assertThat(afterDenied.getStatus()).isEqualTo("Đang dọn");

        // Can update cleaning status via POST /api/public/rooms with unchanged catalog fields
        String cleanCompletePayload = objectMapper.writeValueAsString(Room.builder()
                .id(existing.getId())
                .name(existing.getName())
                .type(existing.getType())
                .price(existing.getPrice())
                .status("Trống")
                .build());
        mockMvc.perform(post("/api/public/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cleanCompletePayload)
                        .with(user(cleaner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("Trống"));

        // Can update cleaning status via dedicated PATCH /api/public/rooms/{id}/cleaning-status
        mockMvc.perform(patch("/api/public/rooms/{id}/cleaning-status", existing.getId())
                        .param("status", "Đang dọn")
                        .with(user(cleaner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("Đang dọn"));

        mockMvc.perform(patch("/api/public/rooms/{id}/cleaning-status", existing.getId())
                        .param("status", "Trống")
                        .with(user(cleaner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("Trống"));
    }

    @Test
    void positivePermissions_noRegressionForCustomerStaffSagasRolesAndAdminEndpoints() throws Exception {
        seedRoom(TEST_ROOM_1, "RBAC Pos Room 101", "Suite", 2_000_000.0, "Trống");
        seedRoom(TEST_ROOM_2, "RBAC Pos Room 102", "Suite", 2_000_000.0, "Trống");

        // 1. ROLE_USER customer can self-book
        UserPrincipal customer = seedCustomerPrincipal();
        String customerBookingId = TEST_BOOKING_PREFIX + "CUST1";
        trackedBookingIds.add(customerBookingId);
        mockMvc.perform(post("/api/public/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookingPayloadJson(customerBookingId, TEST_ROOM_1, "2027-12-01", "2027-12-03"))
                        .with(user(customer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        // 2. Staff with create_booking can create walk-in booking
        UserPrincipal creator = buildPrincipal(
                "TEST-RBAC-CREATOR", "test_creator", "ROLE_RECEPTIONIST", "create_booking", "manage_bookings");
        String staffBookingId = TEST_BOOKING_PREFIX + "STAFF1";
        trackedBookingIds.add(staffBookingId);
        mockMvc.perform(post("/api/public/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookingPayloadJson(staffBookingId, TEST_ROOM_1, "2027-12-10", "2027-12-12"))
                        .with(user(creator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        // 3. Staff with room_checkin_checkout can change room and check-in
        Booking bookingForCheckIn = seedBooking(TEST_ROOM_1, "Chờ check-in", "2027-12-15", "2027-12-17");
        UserPrincipal frontDesk = buildPrincipal(
                "TEST-RBAC-FD", "test_fd", "ROLE_RECEPTIONIST", "room_checkin_checkout", "manage_bookings");
        mockMvc.perform(put("/api/public/bookings/{id}/change-room", bookingForCheckIn.getId())
                        .param("targetRoomId", TEST_ROOM_2)
                        .with(user(frontDesk)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roomId").value(TEST_ROOM_2));

        mockMvc.perform(put("/api/public/bookings/{id}/status", bookingForCheckIn.getId())
                        .param("status", "Đã check-in")
                        .with(user(frontDesk)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("Đã check-in"));

        // 4. Staff with cancel_booking can cancel and delete
        Booking bookingForCancel = seedBooking(TEST_ROOM_1, "Chờ check-in", "2027-12-20", "2027-12-22");
        UserPrincipal canceller = buildPrincipal(
                "TEST-RBAC-CANCEL", "test_cancel", "ROLE_TEST_CANCEL", "cancel_booking", "manage_bookings");
        mockMvc.perform(put("/api/public/bookings/{id}/status", bookingForCancel.getId())
                        .param("status", "Đã hủy")
                        .with(user(canceller)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("Đã hủy"))
                .andExpect(jsonPath("$.data.refundStatus").value("PENDING_APPROVAL"))
                .andExpect(jsonPath("$.data.refundAmount").value(1_500_000));
        var refundQuery = Query.query(Criteria.where("bookingId").is(bookingForCancel.getId()));
        try {
            assertThat(mongoTemplate.count(refundQuery, RefundRequest.class)).isEqualTo(1);
            mockMvc.perform(delete("/api/public/bookings/{id}", bookingForCancel.getId())
                            .with(user(canceller)))
                    .andExpect(status().isConflict());
        } finally {
            mongoTemplate.remove(refundQuery, RefundRequest.class);
        }

        // 5. GET /api/public/sagas allowed for SYSADMIN, ADMIN, MANAGER, config_permissions
        for (UserPrincipal p : List.of(
                buildPrincipal("TEST-S1", "ts1", "ROLE_SYSADMIN"),
                buildPrincipal("TEST-S2", "ts2", "ROLE_ADMIN"),
                buildPrincipal("TEST-S3", "ts3", "ROLE_MANAGER"),
                buildPrincipal("TEST-S4", "ts4", "ROLE_CUSTOM", "config_permissions")
        )) {
            mockMvc.perform(get("/api/public/sagas").with(user(p)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));
        }

        // 6. GET /api/public/roles allowed for SYSADMIN, ADMIN, MANAGER, view_staff, manage_staff, config_permissions
        for (UserPrincipal p : List.of(
                buildPrincipal("TEST-R1", "tr1", "ROLE_SYSADMIN"),
                buildPrincipal("TEST-R2", "tr2", "ROLE_ADMIN"),
                buildPrincipal("TEST-R3", "tr3", "ROLE_MANAGER"),
                buildPrincipal("TEST-R4", "tr4", "ROLE_CUSTOM", "view_staff"),
                buildPrincipal("TEST-R5", "tr5", "ROLE_CUSTOM", "manage_staff"),
                buildPrincipal("TEST-R6", "tr6", "ROLE_CUSTOM", "config_permissions")
        )) {
            mockMvc.perform(get("/api/public/roles").with(user(p)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));
        }

        // 7. /api/admin/users and /api/admin/roles: 401 when unauthenticated, 200 for ROLE_ADMIN
        mockMvc.perform(get("/api/admin/users"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/admin/roles"))
                .andExpect(status().isUnauthorized());

        UserPrincipal admin = buildPrincipal("TEST-ADMIN-OK", "test_admin_ok", "ROLE_ADMIN");
        mockMvc.perform(get("/api/admin/users").with(user(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        mockMvc.perform(get("/api/admin/roles").with(user(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    void updateStaffRole_bumpsTokenVersionAndInvalidatesOldJwt() throws Exception {
        Instant now = Instant.now();
        String staffId = "TEST-RBAC-STAFF-" + UUID.randomUUID().toString().substring(0, 8);
        String username = staffId.toLowerCase();
        trackedUserIds.add(staffId);

        User staff = User.builder()
                .id(staffId)
                .username(username)
                .password("encoded")
                .name("Test Receptionist")
                .fullName("Test Receptionist")
                .email(username + "@test.local")
                .roleId("ROLE_RECEPTIONIST")
                .roleName("Nhân Viên Lễ Tân")
                .roles(Set.of("ROLE_RECEPTIONIST"))
                .status("active")
                .active(true)
                .tokenVersion(0L)
                .createdAt(now)
                .updatedAt(now)
                .build();
        userRepository.save(staff);

        UserPrincipal initialPrincipal = UserPrincipal.create(staff);
        String oldJwt = jwtTokenProvider.generateToken(
                new UsernamePasswordAuthenticationToken(initialPrincipal, null, initialPrincipal.getAuthorities()));

        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + oldJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        StaffRequest updateReq = new StaffRequest();
        updateReq.setId(staffId);
        updateReq.setName("Test Receptionist");
        updateReq.setFullName("Test Receptionist");
        updateReq.setUsername(username);
        updateReq.setEmail(username + "@test.local");
        updateReq.setRoleId("ROLE_MANAGER");
        updateReq.setStatus("active");
        updateReq.setActive(true);

        UserPrincipal sysadmin = buildPrincipal("TEST-SYSADMIN-ROLE-CHG", "test_sysadmin_rc", "ROLE_SYSADMIN");
        mockMvc.perform(post("/api/public/staff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(updateReq))
                        .with(user(sysadmin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.roleId").value("ROLE_MANAGER"));

        User updated = userRepository.findById(staffId).orElseThrow();
        assertThat(updated.getRoleId()).isEqualTo("ROLE_MANAGER");
        assertThat(updated.getTokenVersion()).isEqualTo(1L);

        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + oldJwt))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false));

        UserPrincipal updatedPrincipal = UserPrincipal.create(updated);
        String newJwt = jwtTokenProvider.generateToken(
                new UsernamePasswordAuthenticationToken(updatedPrincipal, null, updatedPrincipal.getAuthorities()));

        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + newJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }
}
