package com.hotel.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.AuditLog;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.HoldAttempt;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.RefundRequest;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.TrustScoreService;
import com.hotel.backend.services.RefundManagementService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "app.booking.expiry-sweep-ms=3600000")
class FinanceAndBookingAuditTest {

    private static final String TEST_ROOM_ID = "TEST-FIN-RM-101";
    private static final String TEST_ROOM_ID_2 = "TEST-FIN-RM-102";
    private static final String TEST_BOOKING_PREFIX = "TEST-FIN-BK-";
    private static final String TEST_TX_PREFIX = "TEST-FIN-TX-";

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private MongoTemplate mongoTemplate;

    @Autowired
    private RoomRepository roomRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private TrustScoreService trustScoreService;

    @Autowired
    private RefundManagementService refundManagementService;

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Set<String> trackedBookingIds = new HashSet<>();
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
                        Criteria.where("roomId").in(List.of(TEST_ROOM_ID, TEST_ROOM_ID_2))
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
            mongoTemplate.remove(Query.query(Criteria.where("bookingId").in(allBookingIds)), RefundRequest.class);
            mongoTemplate.remove(Query.query(Criteria.where("bookingId").in(allBookingIds)), RoomNightLock.class);
            mongoTemplate.remove(Query.query(Criteria.where("bookingId").in(allBookingIds)), BookingSaga.class);
            mongoTemplate.remove(Query.query(Criteria.where("bookingId").in(allBookingIds)), HoldAttempt.class);
            mongoTemplate.remove(Query.query(Criteria.where("_id").in(allBookingIds)), Booking.class);
            mongoTemplate.remove(Query.query(Criteria.where("entityId").in(allBookingIds)), AuditLog.class);
        }

        mongoTemplate.remove(Query.query(new Criteria().orOperator(
                Criteria.where("_id").regex("^" + TEST_TX_PREFIX),
                Criteria.where("customerName").regex("^TEST AUDIT ")
        )), Transaction.class);
        mongoTemplate.remove(Query.query(Criteria.where("roomId").in(List.of(TEST_ROOM_ID, TEST_ROOM_ID_2))), RoomNightLock.class);
        mongoTemplate.remove(Query.query(Criteria.where("roomId").in(List.of(TEST_ROOM_ID, TEST_ROOM_ID_2))), BookingSaga.class);
        mongoTemplate.remove(Query.query(Criteria.where("roomId").in(List.of(TEST_ROOM_ID, TEST_ROOM_ID_2))), HoldAttempt.class);
        mongoTemplate.remove(Query.query(Criteria.where("_id").in(List.of(TEST_ROOM_ID, TEST_ROOM_ID_2))), Room.class);

        if (!trackedUserIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("userId").in(trackedUserIds)), HoldAttempt.class);
            mongoTemplate.remove(Query.query(Criteria.where("_id").in(trackedUserIds)), User.class);
            trackedUserIds.forEach(trustScoreService::invalidateCache);
        }

        trackedBookingIds.clear();
        trackedUserIds.clear();
    }

    private UserPrincipal buildPrincipal(String id, String username, String... authorities) {
        List<SimpleGrantedAuthority> authList = java.util.Arrays.stream(authorities)
                .map(SimpleGrantedAuthority::new)
                .toList();
        return new UserPrincipal(id, username, "encoded", username + "@test.local", "Test " + username, true, authList);
    }

    @Test
    void concurrentPayoutAndRetryOnlyRecordOneOutflow() throws Exception {
        String bookingId = TEST_BOOKING_PREFIX + "REFUND";
        trackedBookingIds.add(bookingId);
        String refundId = "RF-" + bookingId;
        mongoTemplate.insert(Booking.builder().id(bookingId).status("Đã hủy").build());
        mongoTemplate.insert(RefundRequest.builder().id(refundId).bookingId(bookingId)
                .reasonType("CANCELLATION").status("APPROVED").refundableAmount(750_000.0).build());

        UserPrincipal cashier = buildPrincipal("TEST-CASHIER", "test_cashier", "ROLE_CASHIER");
        var start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Callable<String> payout = () -> {
            start.await();
            try {
                return refundManagementService.completeRefund(refundId, null, cashier).getStatus();
            } catch (IllegalStateException ex) {
                return "CONFLICT";
            }
        };
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = workers.submit(payout);
            var second = workers.submit(payout);
            start.countDown();
            assertThat(List.of(first.get(), second.get())).contains("COMPLETED");
        }
        assertThat(refundManagementService.completeRefund(refundId, null, cashier).getStatus())
                .isEqualTo("COMPLETED");
        assertThat(mongoTemplate.find(Query.query(Criteria.where("refundRequestId").is(refundId)), Transaction.class))
                .singleElement().satisfies(tx -> assertThat(tx.getAmount()).isEqualTo(750_000.0));
    }

    @Test
    void transactionsSummary_returns200ForAuthorizedAnd403ForUnauthorized() throws Exception {
        UserPrincipal sysAdmin = buildPrincipal("TEST-SYSADMIN-1", "test_sysadmin", "ROLE_SYSADMIN", "manage_finances", "view_revenue");
        UserPrincipal viewRevenueUser = buildPrincipal("TEST-REV-1", "test_rev", "ROLE_HOUSEKEEPING", "view_revenue");
        UserPrincipal regularUser = buildPrincipal("TEST-USER-1", "test_user", "ROLE_USER");
        UserPrincipal receptionistNoFinance = buildPrincipal("TEST-RECEP-1", "test_recep", "ROLE_RECEPTIONIST", "manage_bookings");

        mockMvc.perform(get("/api/public/transactions/summary").with(user(sysAdmin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.totalCollected").exists());

        mockMvc.perform(get("/api/public/transactions/summary").with(user(viewRevenueUser)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.totalCollected").exists());

        mockMvc.perform(get("/api/public/transactions/summary").with(user(regularUser)))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/public/transactions/summary").with(user(receptionistNoFinance)))
                .andExpect(status().isForbidden());
    }

    @Test
    void transactionsPaged_returns200ForAuthorizedAnd403ForUnauthorized() throws Exception {
        UserPrincipal financeUser = buildPrincipal("TEST-FIN-1", "test_fin", "ROLE_HOUSEKEEPING", "manage_finances");
        UserPrincipal regularUser = buildPrincipal("TEST-USER-2", "test_user2", "ROLE_USER");

        mockMvc.perform(get("/api/public/transactions/paged")
                        .param("page", "0")
                        .param("size", "15")
                        .with(user(financeUser)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.totalElements").isNumber());

        mockMvc.perform(get("/api/public/transactions/paged")
                        .param("page", "0")
                        .param("size", "15")
                        .with(user(regularUser)))
                .andExpect(status().isForbidden());
    }

    @Test
    void nonExistentEndpoint_returns404Not500() throws Exception {
        UserPrincipal sysAdmin = buildPrincipal("TEST-SYSADMIN-2", "test_sysadmin2", "ROLE_SYSADMIN");

        mockMvc.perform(get("/api/public/does-not-exist").with(user(sysAdmin)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    void invalidQueryParamType_returns400Not500() throws Exception {
        UserPrincipal sysAdmin = buildPrincipal("TEST-SYSADMIN-3", "test_sysadmin3", "ROLE_SYSADMIN", "view_revenue");

        mockMvc.perform(get("/api/public/transactions/paged")
                        .param("year", "not-a-number")
                        .with(user(sysAdmin)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    void createBooking_vietQrHold_messageMatchesHoldExpiresAt_andWritesCreateBookingAuditLog() throws Exception {
        Instant now = Instant.now();
        roomRepository.save(Room.builder()
                .id(TEST_ROOM_ID)
                .name("Test Finance Suite")
                .type("Suite")
                .price(2_000_000.0)
                .status("Trống")
                .maxGuests(4)
                .createdAt(now)
                .updatedAt(now)
                .build());

        String testUserId = "TEST-FIN-USER-" + UUID.randomUUID().toString().substring(0, 8);
        trackedUserIds.add(testUserId);
        // base 30 + email 10 = trustScore 40 -> TrustScoreService returns 600s (10 minutes)
        User customerEntity = User.builder()
                .id(testUserId)
                .username(testUserId.toLowerCase())
                .password("encoded")
                .fullName("TEST Audit Customer")
                .email(testUserId.toLowerCase() + "@test.local")
                .roleId("ROLE_USER")
                .roles(Set.of("ROLE_USER"))
                .active(true)
                .trustScore(40)
                .holdExpiredCount24h(0)
                .phoneVerified(false)
                .createdAt(now.minus(Duration.ofDays(2)))
                .build();
        userRepository.save(customerEntity);
        UserPrincipal customerPrincipal = UserPrincipal.create(customerEntity);

        String bookingId = TEST_BOOKING_PREFIX + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        trackedBookingIds.add(bookingId);

        String payload = objectMapper.writeValueAsString(Booking.builder()
                .id(bookingId)
                .roomId(TEST_ROOM_ID)
                .checkIn("2027-10-10")
                .checkOut("2027-10-12")
                .customerName("TEST AUDIT GUEST")
                .phone("0901234567")
                .guestCount(2)
                .depositMethod("VietQR")
                .depositAmount(2_000_000.0)
                .build());

        MvcResult result = mockMvc.perform(post("/api/public/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload)
                        .with(user(customerPrincipal)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value(bookingId))
                .andExpect(jsonPath("$.data.status").value("Đang giữ chỗ"))
                .andExpect(jsonPath("$.data.holdExpiresAt").exists())
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        String message = root.path("message").asText();
        String holdExpiresAtStr = root.path("data").path("holdExpiresAt").asText();
        Instant holdExpiresAt = Instant.parse(holdExpiresAtStr);
        long remainingMillis = Math.max(0L, Duration.between(Instant.now(), holdExpiresAt).toMillis());
        long expectedMinutes = Math.max(1L, Math.round(remainingMillis / 60_000.0));

        assertThat(message).contains(expectedMinutes + " phút");
        assertThat(message).doesNotContain("2 phút");

        List<AuditLog> logs = mongoTemplate.find(
                Query.query(Criteria.where("action").is("CREATE_BOOKING")
                        .and("entityType").is("BOOKING")
                        .and("entityId").is(bookingId)),
                AuditLog.class
        );
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getSummary()).contains(bookingId);
        assertThat(logs.get(0).getSummary()).contains(TEST_ROOM_ID);
    }

    @Test
    void staffBookingAndChangeRoom_synchronizesDepositAmountWithoutUncollectedDeposit() throws Exception {
        Instant now = Instant.now();
        roomRepository.save(Room.builder()
                .id(TEST_ROOM_ID)
                .name("Test Standard 101")
                .type("Standard")
                .price(1_500_000.0)
                .status("Trống")
                .maxGuests(4)
                .createdAt(now)
                .updatedAt(now)
                .build());
        roomRepository.save(Room.builder()
                .id(TEST_ROOM_ID_2)
                .name("Test Suite 102")
                .type("Suite")
                .price(3_000_000.0)
                .status("Trống")
                .maxGuests(4)
                .createdAt(now)
                .updatedAt(now)
                .build());

        UserPrincipal sysAdmin = buildPrincipal(
                "TEST-SYSADMIN-DEPOSIT", "test_sysadmin_deposit",
                "ROLE_SYSADMIN", "ROLE_ADMIN", "create_booking", "room_checkin_checkout", "manage_bookings");

        // 1. Staff creates booking without collecting deposit (status Chờ check-in, paidAmount 0)
        //    even if client sends depositAmount = 1_500_000
        String staffBookingId = TEST_BOOKING_PREFIX + "STAFF-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        trackedBookingIds.add(staffBookingId);
        String staffPayload = objectMapper.writeValueAsString(Booking.builder()
                .id(staffBookingId)
                .roomId(TEST_ROOM_ID)
                .checkIn("2027-08-10")
                .checkOut("2027-08-12")
                .customerName("TEST AUDIT STAFF GUEST")
                .phone("0901111222")
                .guestCount(2)
                .depositMethod("VietQR")
                .depositAmount(1_500_000.0)
                .paidAmount(0.0)
                .status("Chờ check-in")
                .build());

        mockMvc.perform(post("/api/public/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(staffPayload)
                        .with(user(sysAdmin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("Chờ check-in"))
                .andExpect(jsonPath("$.data.totalAmount").value(3_000_000.0))
                .andExpect(jsonPath("$.data.paidAmount").value(0.0))
                .andExpect(jsonPath("$.data.depositAmount").value(0.0))
                .andExpect(jsonPath("$.data.paymentPlan").value("PAY_AT_HOTEL"))
                .andExpect(jsonPath("$.data.guaranteeType").value("NON_GUARANTEED"));

        // Change room to higher priced TEST_ROOM_ID_2 (3M/night * 2 = 6M)
        mockMvc.perform(put("/api/public/bookings/{id}/change-room", staffBookingId)
                        .param("targetRoomId", TEST_ROOM_ID_2)
                        .with(user(sysAdmin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roomId").value(TEST_ROOM_ID_2))
                .andExpect(jsonPath("$.data.totalAmount").value(6_000_000.0))
                .andExpect(jsonPath("$.data.remainingAmount").value(6_000_000.0))
                .andExpect(jsonPath("$.data.paidAmount").value(0.0))
                .andExpect(jsonPath("$.data.depositAmount").value(0.0));

        // 2. Customer VietQR hold (Đang giữ chỗ, DEPOSIT_50) -> change-room updates depositAmount to 50% of new total
        String testUserId = "TEST-FIN-USER-HOLD-" + UUID.randomUUID().toString().substring(0, 6);
        trackedUserIds.add(testUserId);
        User customerEntity = User.builder()
                .id(testUserId)
                .username(testUserId.toLowerCase())
                .password("encoded")
                .fullName("TEST Audit Customer Hold")
                .email(testUserId.toLowerCase() + "@test.local")
                .roleId("ROLE_USER")
                .roles(Set.of("ROLE_USER"))
                .active(true)
                .trustScore(40)
                .holdExpiredCount24h(0)
                .phoneVerified(false)
                .createdAt(now.minus(Duration.ofDays(2)))
                .build();
        userRepository.save(customerEntity);
        UserPrincipal customerPrincipal = UserPrincipal.create(customerEntity);

        String holdBookingId = TEST_BOOKING_PREFIX + "HOLD-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        trackedBookingIds.add(holdBookingId);
        String holdPayload = objectMapper.writeValueAsString(Booking.builder()
                .id(holdBookingId)
                .roomId(TEST_ROOM_ID)
                .checkIn("2027-08-20")
                .checkOut("2027-08-22")
                .customerName("TEST AUDIT HOLD GUEST")
                .phone("0903333444")
                .guestCount(2)
                .depositMethod("VietQR")
                .paymentPlan("DEPOSIT_50")
                .depositAmount(1_500_000.0)
                .build());

        mockMvc.perform(post("/api/public/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(holdPayload)
                        .with(user(customerPrincipal)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("Đang giữ chỗ"))
                .andExpect(jsonPath("$.data.totalAmount").value(3_000_000.0))
                .andExpect(jsonPath("$.data.depositAmount").value(1_500_000.0));

        mockMvc.perform(put("/api/public/bookings/{id}/change-room", holdBookingId)
                        .param("targetRoomId", TEST_ROOM_ID_2)
                        .with(user(sysAdmin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roomId").value(TEST_ROOM_ID_2))
                .andExpect(jsonPath("$.data.totalAmount").value(6_000_000.0))
                .andExpect(jsonPath("$.data.depositAmount").value(3_000_000.0))
                .andExpect(jsonPath("$.data.remainingAmount").value(6_000_000.0));
    }

    @Test
    void manualServiceTransactionCategory_separatesServiceRevenueAndIncludesFutureYearSummary() throws Exception {
        Instant now = Instant.now();
        roomRepository.save(Room.builder()
                .id(TEST_ROOM_ID)
                .name("Test 2027 Room")
                .type("Deluxe")
                .price(1_000_000.0)
                .status("Trống")
                .maxGuests(4)
                .createdAt(now)
                .updatedAt(now)
                .build());

        UserPrincipal sysAdmin = buildPrincipal(
                "TEST-SYSADMIN-SUMMARY", "test_sysadmin_summary",
                "ROLE_SYSADMIN", "ROLE_ADMIN", "create_booking", "room_checkin_checkout", "manage_finances", "view_revenue");

        // Snapshot summary before creating 2027 booking & service TX
        MvcResult beforeRes = mockMvc.perform(get("/api/public/transactions/summary").with(user(sysAdmin)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode beforeData = objectMapper.readTree(beforeRes.getResponse().getContentAsString()).path("data");
        double beforeServiceTotal = beforeData.path("totalServiceRevenue").asDouble();
        double beforeRoomTotal = beforeData.path("totalRoomRevenue").asDouble();
        long beforeNights2027Nov = findMonthlyNights(beforeData, 2027, 11);

        // Create 2027-11-10 -> 2027-11-12 (2 nights, total = 2_000_000)
        String bookingId = TEST_BOOKING_PREFIX + "2027-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        trackedBookingIds.add(bookingId);
        String bookingPayload = objectMapper.writeValueAsString(Booking.builder()
                .id(bookingId)
                .roomId(TEST_ROOM_ID)
                .checkIn("2027-11-10")
                .checkOut("2027-11-12")
                .customerName("TEST AUDIT 2027 GUEST")
                .phone("0905555666")
                .guestCount(2)
                .depositMethod("Thanh toán tại khách sạn")
                .depositAmount(0.0)
                .paidAmount(0.0)
                .status("Chờ check-in")
                .build());

        mockMvc.perform(post("/api/public/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookingPayload)
                        .with(user(sysAdmin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalAmount").value(2_000_000.0))
                .andExpect(jsonPath("$.data.depositAmount").value(0.0));

        mockMvc.perform(put("/api/public/bookings/{id}/status", bookingId)
                        .param("status", "Đã check-in")
                        .with(user(sysAdmin)))
                .andExpect(status().isOk());

        // Create manual SERVICE TX (+200,000) with reason containing NO service keywords
        String svcTxId = TEST_TX_PREFIX + "SVC-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        String svcTxPayload = objectMapper.writeValueAsString(Transaction.builder()
                .id(svcTxId)
                .bookingId(bookingId)
                .customerName("TEST AUDIT 2027 GUEST")
                .type("Thu phí thêm chai vang tại quầy")
                .category("SERVICE")
                .method("Tiền mặt")
                .amount(200_000.0)
                .date("11/11/2027 15:00")
                .year(2027)
                .month(11)
                .staff("SysAdmin")
                .status("Đã hoàn tất")
                .build());

        mockMvc.perform(post("/api/public/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(svcTxPayload)
                        .with(user(sysAdmin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.category").value("SERVICE"));

        // Linked booking's remainingAmount MUST remain 2_000_000 (service TX does not reduce room balance)
        Booking afterSvcBooking = mongoTemplate.findById(bookingId, Booking.class);
        assertThat(afterSvcBooking).isNotNull();
        assertThat(afterSvcBooking.getPaidAmount()).isZero();
        assertThat(afterSvcBooking.getRemainingAmount()).isEqualTo(2_000_000.0);

        mockMvc.perform(put("/api/public/bookings/{id}/status", bookingId)
                        .param("status", "Đã hoàn thành")
                        .with(user(sysAdmin)))
                .andExpect(status().isConflict());
        assertThat(mongoTemplate.findById(bookingId, Booking.class).getStatus()).isEqualTo("Đã check-in");

        // Settle room and checkout
        String settleTxId = TEST_TX_PREFIX + "ROOM-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        String settleTxPayload = objectMapper.writeValueAsString(Transaction.builder()
                .id(settleTxId)
                .bookingId(bookingId)
                .customerName("TEST AUDIT 2027 GUEST")
                .type("Quyết toán trả phòng " + TEST_ROOM_ID)
                .method("VietQR")
                .amount(2_000_000.0)
                .date("12/11/2027 12:00")
                .year(2027)
                .month(11)
                .staff("SysAdmin")
                .status("Đã hoàn tất")
                .build());

        mockMvc.perform(post("/api/public/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(settleTxPayload)
                        .with(user(sysAdmin)))
                .andExpect(status().isOk());

        mockMvc.perform(put("/api/public/bookings/{id}/status", bookingId)
                        .param("status", "Đã hoàn thành")
                        .with(user(sysAdmin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("Đã hoàn thành"));

        MvcResult afterRes = mockMvc.perform(get("/api/public/transactions/summary").with(user(sysAdmin)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode afterData = objectMapper.readTree(afterRes.getResponse().getContentAsString()).path("data");

        assertThat(afterData.path("totalServiceRevenue").asDouble()).isEqualTo(beforeServiceTotal + 200_000.0);
        assertThat(afterData.path("totalRoomRevenue").asDouble()).isEqualTo(beforeRoomTotal + 2_000_000.0);

        boolean has2027Yearly = false;
        for (JsonNode yNode : afterData.path("yearly")) {
            if (yNode.path("year").asInt() == 2027) {
                has2027Yearly = true;
                break;
            }
        }
        assertThat(has2027Yearly).isTrue();
        assertThat(findMonthlyNights(afterData, 2027, 11)).isEqualTo(beforeNights2027Nov + 2L);
    }

    private long findMonthlyNights(JsonNode summaryData, int year, int month) {
        for (JsonNode node : summaryData.path("monthly")) {
            if (node.path("year").asInt() == year && node.path("month").asInt() == month) {
                return node.path("nights").asLong();
            }
        }
        return 0L;
    }
}
