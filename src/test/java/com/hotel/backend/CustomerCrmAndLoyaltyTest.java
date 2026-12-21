package com.hotel.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.CustomerCrmUpdateRequest;
import com.hotel.backend.dto.CustomerNoteRequest;
import com.hotel.backend.models.AuditLog;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.CustomerProfile;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.CustomerProfileRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.CustomerCrmService;
import com.hotel.backend.services.saga.BookingSagaOrchestrator;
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
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "app.booking.expiry-sweep-ms=3600000")
class CustomerCrmAndLoyaltyTest {

    private static final String TEST_PREFIX = "TEST-CRM-";
    private static final String TEST_ROOM_1 = "TEST-CRM-RM-101";
    private static final String TEST_ROOM_2 = "TEST-CRM-RM-201";

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private MongoTemplate mongoTemplate;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RoomRepository roomRepository;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private CustomerProfileRepository customerProfileRepository;

    @Autowired
    private CustomerCrmService customerCrmService;

    @Autowired
    private BookingSagaOrchestrator bookingSagaOrchestrator;

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Set<String> trackedBookingIds = new HashSet<>();
    private final Set<String> trackedUserIds = new HashSet<>();
    private final Set<String> trackedCustomerIds = new HashSet<>();

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
        cleanup();
        roomRepository.save(Room.builder()
                .id(TEST_ROOM_1)
                .name("CRM Standard Test")
                .type("Standard")
                .price(1_000_000.0)
                .status("Trống")
                .maxGuests(2)
                .build());
        roomRepository.save(Room.builder()
                .id(TEST_ROOM_2)
                .name("CRM Suite Test")
                .type("Suite")
                .price(2_000_000.0)
                .status("Trống")
                .maxGuests(4)
                .build());
    }

    @AfterEach
    void tearDown() {
        cleanup();
    }

    private void cleanup() {
        List<Booking> bookings = mongoTemplate.find(
                Query.query(new Criteria().orOperator(
                        Criteria.where("_id").regex("^" + TEST_PREFIX),
                        Criteria.where("roomId").in(TEST_ROOM_1, TEST_ROOM_2)
                )),
                Booking.class
        );
        Set<String> allBkIds = new HashSet<>(trackedBookingIds);
        for (Booking b : bookings) {
            if (b.getId() != null) allBkIds.add(b.getId());
        }
        if (!allBkIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("bookingId").in(allBkIds)), Transaction.class);
            mongoTemplate.remove(Query.query(Criteria.where("bookingId").in(allBkIds)), RoomNightLock.class);
            mongoTemplate.remove(Query.query(Criteria.where("bookingId").in(allBkIds)), BookingSaga.class);
            mongoTemplate.remove(Query.query(Criteria.where("_id").in(allBkIds)), Booking.class);
        }
        mongoTemplate.remove(Query.query(Criteria.where("_id").in(TEST_ROOM_1, TEST_ROOM_2)), Room.class);

        List<CustomerProfile> profiles = mongoTemplate.find(
                Query.query(new Criteria().orOperator(
                        Criteria.where("phone").regex("^09887766"),
                        Criteria.where("cccd").regex("^09998887"),
                        Criteria.where("userId").in(trackedUserIds),
                        Criteria.where("_id").in(trackedCustomerIds)
                )),
                CustomerProfile.class
        );
        Set<String> allCustIds = new HashSet<>(trackedCustomerIds);
        for (CustomerProfile cp : profiles) {
            if (cp.getId() != null) allCustIds.add(cp.getId());
        }
        if (!allCustIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("entityId").in(allCustIds)), AuditLog.class);
            mongoTemplate.remove(Query.query(Criteria.where("_id").in(allCustIds)), CustomerProfile.class);
        }
        if (!trackedUserIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("_id").in(trackedUserIds)), User.class);
        }
        mongoTemplate.remove(Query.query(Criteria.where("username").regex("^test_crm_user_")), User.class);

        trackedBookingIds.clear();
        trackedUserIds.clear();
        trackedCustomerIds.clear();
    }

    private User createCustomerUser(String suffix, String phone, String cccd) {
        User u = User.builder()
                .username("test_crm_user_" + suffix)
                .password("encoded-password")
                .fullName("Nguyễn Khách " + suffix)
                .name("Nguyễn Khách " + suffix)
                .email("test_crm_" + suffix + "@grandhotel.vn")
                .phone(phone)
                .cccd(cccd)
                .dob(LocalDate.now().plusDays(3).withYear(1992).toString())
                .roleId("ROLE_USER")
                .roleName("Khách Hàng (User)")
                .roles(Set.of("ROLE_USER"))
                .active(true)
                .createdAt(Instant.now().minusSeconds(86400 * 60))
                .build();
        User saved = userRepository.save(u);
        trackedUserIds.add(saved.getId());
        return saved;
    }

    private Booking saveBooking(String id, String userId, String phone, String cccd, String status, double total, double paid) {
        Booking b = Booking.builder()
                .id(id)
                .userId(userId)
                .customerName("Khách CRM " + id)
                .phone(phone)
                .cccd(cccd)
                .roomId(TEST_ROOM_1)
                .roomName("CRM Standard Test")
                .checkIn(LocalDate.now().minusDays(5).toString())
                .checkOut(LocalDate.now().minusDays(3).toString())
                .nights(2)
                .totalAmount(total)
                .paidAmount(paid)
                .remainingAmount(Math.max(0.0, total - paid))
                .status(status)
                .createdAtInstant(Instant.now())
                .build();
        Booking saved = bookingRepository.save(b);
        trackedBookingIds.add(saved.getId());
        return saved;
    }

    private UserPrincipal principal(String id, String username, String... authorities) {
        var auths = java.util.Arrays.stream(authorities).map(SimpleGrantedAuthority::new).toList();
        return new UserPrincipal(id, username, "pw", username, username + "@hotel.vn", true, 0L, auths);
    }

    @Test
    void tierThresholdsMatchRaisedSpecificationAndIgnoreNonCompletedBookings() {
        assertThat(CustomerCrmService.computeTier(0, 0)).isEqualTo("NEW");
        assertThat(CustomerCrmService.computeTier(0, 2_999_999)).isEqualTo("NEW");
        assertThat(CustomerCrmService.computeTier(1, 1_000_000)).isEqualTo("MEMBER");
        assertThat(CustomerCrmService.computeTier(0, 3_000_000)).isEqualTo("MEMBER");
        assertThat(CustomerCrmService.computeTier(3, 14_999_999)).isEqualTo("MEMBER");
        assertThat(CustomerCrmService.computeTier(4, 5_000_000)).isEqualTo("SILVER");
        assertThat(CustomerCrmService.computeTier(0, 15_000_000)).isEqualTo("SILVER");
        assertThat(CustomerCrmService.computeTier(7, 39_999_999)).isEqualTo("SILVER");
        assertThat(CustomerCrmService.computeTier(8, 10_000_000)).isEqualTo("GOLD");
        assertThat(CustomerCrmService.computeTier(0, 40_000_000)).isEqualTo("GOLD");
        assertThat(CustomerCrmService.computeTier(14, 79_999_999)).isEqualTo("GOLD");
        assertThat(CustomerCrmService.computeTier(15, 20_000_000)).isEqualTo("VIP");
        assertThat(CustomerCrmService.computeTier(0, 80_000_000)).isEqualTo("VIP");

        assertThat(CustomerCrmService.getDiscountPercentForTier("VIP")).isEqualTo(10);
        assertThat(CustomerCrmService.getDiscountPercentForTier("GOLD")).isEqualTo(5);
        assertThat(CustomerCrmService.getDiscountPercentForTier("SILVER")).isEqualTo(3);
        assertThat(CustomerCrmService.getDiscountPercentForTier("MEMBER")).isEqualTo(0);
        assertThat(CustomerCrmService.getDiscountPercentForTier("NEW")).isEqualTo(0);

        User u = createCustomerUser("threshold", "0988776601", "099988870101");
        CustomerProfile cp = customerCrmService.syncFromUser(u);
        trackedCustomerIds.add(cp.getId());

        // Cancelled & expired bookings must NOT count toward tier
        saveBooking(TEST_PREFIX + "CANC-1", u.getId(), u.getPhone(), u.getCccd(), "Đã hủy", 90_000_000, 0);
        saveBooking(TEST_PREFIX + "EXP-1", u.getId(), u.getPhone(), u.getCccd(), "Hết hạn giữ chỗ", 90_000_000, 0);
        assertThat(customerCrmService.resolveLoyaltyForUser(u).effectiveTier()).isEqualTo("NEW");

        // Walk-in booking with +84 phone format merges with same Online customer!
        saveBooking(TEST_PREFIX + "COMP-1", null, "+84 988 776 601", null, "Đã hoàn thành", 82_000_000, 82_000_000);
        customerCrmService.syncAllFromUsersAndBookings();

        List<CustomerProfile> allMatches = customerProfileRepository.findAllByNormalizedPhone("0988776601");
        assertThat(allMatches).hasSize(1);

        CustomerCrmService.LoyaltyPricingInfo info = customerCrmService.resolveLoyaltyForUser(u);
        assertThat(info.effectiveTier()).isEqualTo("VIP");
        assertThat(info.discountPercent()).isEqualTo(10);
        assertThat(info.completedStays()).isEqualTo(1);
    }

    @Test
    void vipBookingAppliesServerSideDiscountAndPreservesItOnRoomChange() {
        User vipUser = createCustomerUser("vip_disc", "0988776602", "099988870202");
        CustomerProfile cp = customerCrmService.syncFromUser(vipUser);
        trackedCustomerIds.add(cp.getId());
        saveBooking(TEST_PREFIX + "VIP-HIST", vipUser.getId(), vipUser.getPhone(), vipUser.getCccd(),
                "Đã hoàn thành", 85_000_000, 85_000_000);

        UserPrincipal vipPrincipal = principal(vipUser.getId(), vipUser.getUsername(), "ROLE_USER", "create_booking");
        LocalDate checkIn = LocalDate.now().plusDays(10);
        LocalDate checkOut = checkIn.plusDays(2); // 2 nights * 1,000,000 = 2,000,000; VIP -10% = -200,000; + addon 450,000 = 2,250,000

        Booking request = Booking.builder()
                .id(TEST_PREFIX + "VIP-NEW")
                .customerName(vipUser.getFullName())
                .phone(vipUser.getPhone())
                .cccd(vipUser.getCccd())
                .roomId(TEST_ROOM_1)
                .checkIn(checkIn.toString())
                .checkOut(checkOut.toString())
                .addons(List.of("Đưa Đón Sân Bay"))
                .totalAmount(100_000.0) // Tampered client price MUST be ignored
                .depositMethod("Thanh toán tại khách sạn")
                .paymentPlan("PAY_AT_HOTEL")
                .build();

        Booking created = bookingSagaOrchestrator.createBookingWithSaga(
                request, vipPrincipal, false, TEST_PREFIX + "IDEMP-1", false);
        trackedBookingIds.add(created.getId());

        assertThat(created.getAppliedLoyaltyTier()).isEqualTo("VIP");
        assertThat(created.getLoyaltyDiscountPercent()).isEqualTo(10);
        assertThat(created.getLoyaltyDiscountAmount()).isEqualTo(200_000.0);
        assertThat(created.getTotalAmount()).isEqualTo(2_250_000.0);

        // Room change to TEST_ROOM_2 (2,000,000/night * 2 = 4,000,000; -10% = 400,000; + 450,000 addon = 4,050,000)
        Booking changed = bookingSagaOrchestrator.changeBookingRoomSaga(created.getId(), TEST_ROOM_2);
        assertThat(changed.getRoomId()).isEqualTo(TEST_ROOM_2);
        assertThat(changed.getLoyaltyDiscountPercent()).isEqualTo(10);
        assertThat(changed.getLoyaltyDiscountAmount()).isEqualTo(400_000.0);
        assertThat(changed.getTotalAmount()).isEqualTo(4_050_000.0);
    }

    @Test
    void rbacEnforcesReceptionistVsManagerVsDirectorForTierOverride() throws Exception {
        User target = createCustomerUser("rbac_target", "0988776603", "099988870303");
        CustomerProfile cp = customerCrmService.syncFromUser(target);
        trackedCustomerIds.add(cp.getId());

        UserPrincipal guest = principal("u-guest", "guest", "ROLE_USER");
        UserPrincipal receptionist = principal("u-rec", "receptionist",
                "ROLE_RECEPTIONIST", "view_customers", "manage_customer_notes");
        UserPrincipal manager = principal("u-mgr", "manager",
                "ROLE_MANAGER", "view_customers", "manage_customer_notes", "manage_customers");
        UserPrincipal director = principal("u-dir", "director",
                "ROLE_ADMIN", "view_customers", "manage_customer_notes", "manage_customers", "manage_customer_tier");

        // Regular customer blocked
        mockMvc.perform(get("/api/public/customers").with(user(guest)))
                .andExpect(status().isForbidden());

        // Receptionist can view list & lookup & update preferences & add note
        mockMvc.perform(get("/api/public/customers/lookup")
                        .param("phone", "0988776603")
                        .with(user(receptionist)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(cp.getId()));

        CustomerCrmUpdateRequest prefUpdate = CustomerCrmUpdateRequest.builder()
                .preferences(List.of("Tầng cao", "Không hút thuốc"))
                .preferredChannel("ZALO")
                .build();
        mockMvc.perform(put("/api/public/customers/" + cp.getId() + "/crm")
                        .with(user(receptionist))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(prefUpdate)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.profile.preferences[0]").value("Tầng cao"));

        CustomerNoteRequest noteReq = CustomerNoteRequest.builder()
                .category("PREFERENCE")
                .content("Khách thích gối mềm")
                .build();
        String addNoteRes = mockMvc.perform(post("/api/public/customers/" + cp.getId() + "/notes")
                        .with(user(receptionist))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(noteReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.careNotes[0].content").value("Khách thích gối mềm"))
                .andReturn().getResponse().getContentAsString();
        String noteId = objectMapper.readTree(addNoteRes).path("data").path("careNotes").get(0).path("id").asText();

        // Receptionist CANNOT set flagStatus or tierOverride or delete note
        mockMvc.perform(put("/api/public/customers/" + cp.getId() + "/crm")
                        .with(user(receptionist))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                CustomerCrmUpdateRequest.builder().flagStatus("WATCHLIST").build())))
                .andExpect(status().isForbidden());

        mockMvc.perform(put("/api/public/customers/" + cp.getId() + "/crm")
                        .with(user(receptionist))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                CustomerCrmUpdateRequest.builder().tierOverride("VIP").build())))
                .andExpect(status().isForbidden());

        mockMvc.perform(delete("/api/public/customers/" + cp.getId() + "/notes/" + noteId)
                        .with(user(receptionist)))
                .andExpect(status().isForbidden());

        // Manager CAN set flagStatus and delete note, but CANNOT override tier
        mockMvc.perform(put("/api/public/customers/" + cp.getId() + "/crm")
                        .with(user(manager))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                CustomerCrmUpdateRequest.builder().flagStatus("VIP_ATTENTION").flagReason("Khách đối tác").build())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.profile.flagStatus").value("VIP_ATTENTION"));

        mockMvc.perform(put("/api/public/customers/" + cp.getId() + "/crm")
                        .with(user(manager))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                CustomerCrmUpdateRequest.builder().tierOverride("VIP").build())))
                .andExpect(status().isForbidden());

        mockMvc.perform(delete("/api/public/customers/" + cp.getId() + "/notes/" + noteId)
                        .with(user(manager)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.careNotes").isEmpty());

        // Director (ROLE_ADMIN) CAN override tier to VIP and records audit log
        mockMvc.perform(put("/api/public/customers/" + cp.getId() + "/crm")
                        .with(user(director))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                CustomerCrmUpdateRequest.builder()
                                        .tierOverride("VIP")
                                        .tierOverrideReason("Đối tác chiến lược 2026")
                                        .build())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.profile.effectiveTier").value("VIP"))
                .andExpect(jsonPath("$.data.profile.discountPercent").value(10));

        // Verify /api/auth/me returns customer's recognized VIP tier & 10% discount
        UserPrincipal targetPrincipal = principal(target.getId(), target.getUsername(), "ROLE_USER");
        mockMvc.perform(get("/api/auth/me").with(user(targetPrincipal)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.loyaltyTier").value("VIP"))
                .andExpect(jsonPath("$.data.loyaltyDiscountPercent").value(10));
    }
}
