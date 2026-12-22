package com.hotel.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.AuditLog;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "app.booking.expiry-sweep-ms=3600000")
class MultiTabConcurrencyAndStatusTest {

    private static final String TEST_ROOM_ID = "TEST-MT-RM-101";
    private static final String TEST_BOOKING_PREFIX = "TEST-MT-BK-";
    private static final String EXPECTED_CONFLICT_MSG =
            "Hồ sơ đã được cập nhật ở tab/thiết bị khác. Vui lòng tải lại trước khi lưu.";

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
        if (!trackedBookingIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("entityId").in(trackedBookingIds)), AuditLog.class);
            mongoTemplate.remove(Query.query(Criteria.where("_id").in(trackedBookingIds)), Booking.class);
        }
        mongoTemplate.remove(Query.query(Criteria.where("_id").regex("^" + TEST_BOOKING_PREFIX)), Booking.class);
        mongoTemplate.remove(Query.query(Criteria.where("_id").is(TEST_ROOM_ID)), Room.class);

        if (!trackedUserIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("_id").in(trackedUserIds)), User.class);
        }

        trackedBookingIds.clear();
        trackedUserIds.clear();
    }

    private User seedCustomer(String suffix, String address) {
        String id = "TEST-MT-USR-" + suffix + "-" + UUID.randomUUID().toString().substring(0, 8);
        trackedUserIds.add(id);
        User user = User.builder()
                .id(id)
                .username(id.toLowerCase())
                .password("encoded")
                .fullName("TEST MT Customer " + suffix)
                .name("TEST MT Customer " + suffix)
                .email(id.toLowerCase() + "@test.local")
                .phone("090" + String.format("%07d", Math.abs(id.hashCode() % 10_000_000)))
                .address(address)
                .cccd("0790" + String.format("%08d", Math.abs(id.hashCode() % 100_000_000)))
                .cccdDate("2022-01-01")
                .cccdPlace("Cục CS QLHC")
                .roleId("ROLE_USER")
                .roleName("Khách Hàng (User)")
                .roles(Set.of("ROLE_USER"))
                .status("active")
                .active(true)
                .profileVersion(0L)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();
        return userRepository.save(user);
    }

    private Room seedRoom() {
        Instant now = Instant.now();
        return roomRepository.save(Room.builder()
                .id(TEST_ROOM_ID)
                .name("MT Test Room 101")
                .type("Deluxe")
                .price(1_200_000.0)
                .status("Trống")
                .beds("1 Giường King")
                .view("Thành phố")
                .size("35m2")
                .maxGuests(2)
                .createdAt(now)
                .updatedAt(now)
                .build());
    }

    private Booking seedBookingOwnedBy(User owner, String status) {
        String id = TEST_BOOKING_PREFIX + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        trackedBookingIds.add(id);
        return bookingRepository.save(Booking.builder()
                .id(id)
                .userId(owner.getId())
                .username(owner.getUsername())
                .customerName(owner.getFullName())
                .phone(owner.getPhone())
                .cccd(owner.getCccd())
                .roomId(TEST_ROOM_ID)
                .roomName("MT Test Room 101")
                .checkIn("2027-10-10")
                .checkOut("2027-10-12")
                .nights(2)
                .guestCount(2)
                .totalAmount(2_400_000.0)
                .depositAmount(0.0)
                .paidAmount(0.0)
                .remainingAmount(2_400_000.0)
                .depositMethod("Thanh toán tại khách sạn")
                .status(status)
                .createdAt("2026-12-20")
                .createdAtInstant(Instant.now())
                .build());
    }

    @Test
    void profileUpdate_optimisticLocking_blocksStaleVersionWith409AndPreservesLatestData() throws Exception {
        User customer = seedCustomer("LOCK", "Address V0");
        UserPrincipal principal = UserPrincipal.create(customer);

        mockMvc.perform(get("/api/auth/me").with(user(principal)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.profileVersion").value(0))
                .andExpect(jsonPath("$.data.address").value("Address V0"));

        Map<String, Object> v1Body = new HashMap<>();
        v1Body.put("fullName", customer.getFullName());
        v1Body.put("address", "Address V1");
        v1Body.put("profileVersion", 0);

        mockMvc.perform(put("/api/auth/profile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(v1Body))
                        .with(user(principal)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.profileVersion").value(1))
                .andExpect(jsonPath("$.data.address").value("Address V1"));

        Map<String, Object> staleBody = new HashMap<>();
        staleBody.put("fullName", customer.getFullName());
        staleBody.put("address", "Stale V0");
        staleBody.put("profileVersion", 0);

        mockMvc.perform(put("/api/auth/profile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(staleBody))
                        .with(user(principal)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value(EXPECTED_CONFLICT_MSG));

        User persisted = userRepository.findById(customer.getId()).orElseThrow();
        assertThat(persisted.getAddress()).isEqualTo("Address V1");
        assertThat(persisted.getProfileVersion()).isEqualTo(1L);

        Map<String, Object> v2Body = new HashMap<>();
        v2Body.put("fullName", customer.getFullName());
        v2Body.put("address", "Address V2");
        v2Body.put("profileVersion", 1);

        mockMvc.perform(put("/api/auth/profile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(v2Body))
                        .with(user(principal)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.profileVersion").value(2))
                .andExpect(jsonPath("$.data.address").value("Address V2"));
    }

    @Test
    void customerCancelBooking_terminalStatesReturn409_not403_andOtherUserStillGets403() throws Exception {
        seedRoom();
        User customerA = seedCustomer("A", "Address A");
        User customerB = seedCustomer("B", "Address B");
        UserPrincipal principalA = UserPrincipal.create(customerA);
        UserPrincipal principalB = UserPrincipal.create(customerB);

        List<String> terminalStatuses = List.of("Đã hủy", "Hết hạn giữ chỗ", "Đã hoàn thành");
        for (String statusVal : terminalStatuses) {
            Booking booking = seedBookingOwnedBy(customerA, statusVal);
            mockMvc.perform(put("/api/public/bookings/{id}/status", booking.getId())
                            .param("status", "Đã hủy")
                            .with(user(principalA)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.success").value(false));
        }

        Booking checkedIn = seedBookingOwnedBy(customerA, "Đã check-in");
        mockMvc.perform(put("/api/public/bookings/{id}/status", checkedIn.getId())
                        .param("status", "Đã hủy")
                        .with(user(principalA)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false));

        Booking pending = seedBookingOwnedBy(customerA, "Đã hủy");
        mockMvc.perform(put("/api/public/bookings/{id}/status", pending.getId())
                        .param("status", "Đã hủy")
                        .with(user(principalB)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));
    }
}
