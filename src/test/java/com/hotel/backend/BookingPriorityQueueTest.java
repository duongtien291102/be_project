package com.hotel.backend;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.exception.BookingConflictException;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.saga.BookingSagaOrchestrator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "app.booking.expiry-sweep-ms=3600000",
        "app.booking.queue-window-ms=800"
})
class BookingPriorityQueueTest {

    private static final String TEST_PREFIX_REGEX = "^TEST-PQ-";

    @Autowired
    private BookingSagaOrchestrator bookingSagaOrchestrator;

    @Autowired
    private RoomRepository roomRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private MongoTemplate mongoTemplate;

    private String testRoomId;

    @BeforeEach
    void setUp() {
        cleanupTestData();
        testRoomId = "TEST-PQ-RM-101";
        roomRepository.save(Room.builder()
                .id(testRoomId)
                .name("Test Priority Queue Villa")
                .type("Villa")
                .price(1_000_000.0)
                .status("Trống")
                .maxGuests(4)
                .build());
    }

    @AfterEach
    void tearDown() {
        cleanupTestData();
    }

    private void cleanupTestData() {
        mongoTemplate.remove(Query.query(Criteria.where("_id").regex(TEST_PREFIX_REGEX)), "bookings");
        mongoTemplate.remove(Query.query(Criteria.where("roomId").regex(TEST_PREFIX_REGEX)), "room_night_locks");
        mongoTemplate.remove(Query.query(Criteria.where("roomId").regex(TEST_PREFIX_REGEX)), "booking_sagas");
        mongoTemplate.remove(Query.query(Criteria.where("roomId").regex(TEST_PREFIX_REGEX)), "hold_attempts");
        mongoTemplate.remove(Query.query(Criteria.where("bookingId").regex(TEST_PREFIX_REGEX)), "transactions");
        mongoTemplate.remove(Query.query(Criteria.where("_id").regex(TEST_PREFIX_REGEX)), "rooms");
        mongoTemplate.remove(Query.query(Criteria.where("_id").regex(TEST_PREFIX_REGEX)), "users");
    }

    private UserPrincipal createUser(String userId) {
        userRepository.save(User.builder()
                .id(userId)
                .username(userId.toLowerCase())
                .fullName("User " + userId)
                .email(userId.toLowerCase() + "@test.local")
                .phone("0900000000")
                .phoneVerified(true)
                .trustScore(80)
                .createdAt(Instant.now().minusSeconds(86400 * 40))
                .build());
        return new UserPrincipal(
                userId,
                userId.toLowerCase(),
                "User " + userId,
                userId.toLowerCase() + "@test.local",
                "",
                true,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))
        );
    }

    private Booking buildBookingRequest(String bookingId, String checkIn, String checkOut, List<String> addons, double spoofedTotal) {
        return Booking.builder()
                .id(bookingId)
                .roomId(testRoomId)
                .customerName("Test Guest")
                .phone("0900000000")
                .cccd("012345678901")
                .checkIn(checkIn)
                .checkOut(checkOut)
                .guestCount(2)
                .addons(addons)
                .totalAmount(spoofedTotal)
                .depositMethod("Tiền mặt")
                .depositAmount(0.0)
                .build();
    }

    @Test
    void concurrentBookings_highestServerTotalWins_ignoringSpoofedClientTotal() throws Exception {
        UserPrincipal userLow = createUser("TEST-PQ-U-LOW");
        UserPrincipal userHigh = createUser("TEST-PQ-U-HIGH");

        String checkIn = LocalDate.now().plusDays(10).toString();
        String checkOut = LocalDate.now().plusDays(11).toString();

        // userLow tries to spoof totalAmount=99_000_000, but has no addons (server total = 1_000_000)
        // userHigh has Lotus Spa addon (server total = 1_600_000) and starts slightly after userLow
        Booking reqLow = buildBookingRequest("TEST-PQ-BK-LOW", checkIn, checkOut, List.of(), 99_000_000.0);
        Booking reqHigh = buildBookingRequest("TEST-PQ-BK-HIGH", checkIn, checkOut, List.of("Lotus Spa"), 1_600_000.0);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);

        Future<Object> fLow = pool.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            try {
                return bookingSagaOrchestrator.createBookingWithSaga(reqLow, userLow, false, null, false);
            } catch (Exception ex) {
                return ex;
            }
        });

        Future<Object> fHigh = pool.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            Thread.sleep(40);
            try {
                return bookingSagaOrchestrator.createBookingWithSaga(reqHigh, userHigh, false, null, false);
            } catch (Exception ex) {
                return ex;
            }
        });

        ready.await(5, TimeUnit.SECONDS);
        go.countDown();

        Object resLow = fLow.get(15, TimeUnit.SECONDS);
        Object resHigh = fHigh.get(15, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(resHigh).isInstanceOf(Booking.class);
        assertThat(((Booking) resHigh).getId()).isEqualTo("TEST-PQ-BK-HIGH");
        assertThat(((Booking) resHigh).getTotalAmount()).isEqualTo(1_600_000.0);

        assertThat(resLow).isInstanceOf(BookingConflictException.class);
        assertThat(((BookingConflictException) resLow).getMessage()).contains("tổng giá trị cao hơn");
    }

    @Test
    void concurrentBookings_equalAmount_loyalCustomerWithHistoryWins() throws Exception {
        UserPrincipal userNew = createUser("TEST-PQ-U-NEW");
        UserPrincipal userLoyal = createUser("TEST-PQ-U-LOYAL");

        // Seed 2 completed historical bookings for userLoyal
        mongoTemplate.save(Booking.builder()
                .id("TEST-PQ-HIST-1")
                .userId("TEST-PQ-U-LOYAL")
                .roomId("OTHER-ROOM")
                .status("Đã hoàn thành")
                .totalAmount(500_000.0)
                .build(), "bookings");
        mongoTemplate.save(Booking.builder()
                .id("TEST-PQ-HIST-2")
                .userId("TEST-PQ-U-LOYAL")
                .roomId("OTHER-ROOM")
                .status("Đã hoàn thành")
                .totalAmount(500_000.0)
                .build(), "bookings");

        String checkIn = LocalDate.now().plusDays(15).toString();
        String checkOut = LocalDate.now().plusDays(16).toString();

        Booking reqNew = buildBookingRequest("TEST-PQ-BK-NEW", checkIn, checkOut, List.of(), 1_000_000.0);
        Booking reqLoyal = buildBookingRequest("TEST-PQ-BK-LOYAL", checkIn, checkOut, List.of(), 1_000_000.0);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);

        Future<Object> fNew = pool.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            try {
                return bookingSagaOrchestrator.createBookingWithSaga(reqNew, userNew, false, null, false);
            } catch (Exception ex) {
                return ex;
            }
        });

        Future<Object> fLoyal = pool.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            Thread.sleep(40);
            try {
                return bookingSagaOrchestrator.createBookingWithSaga(reqLoyal, userLoyal, false, null, false);
            } catch (Exception ex) {
                return ex;
            }
        });

        ready.await(5, TimeUnit.SECONDS);
        go.countDown();

        Object resNew = fNew.get(15, TimeUnit.SECONDS);
        Object resLoyal = fLoyal.get(15, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(resLoyal).isInstanceOf(Booking.class);
        assertThat(((Booking) resLoyal).getId()).isEqualTo("TEST-PQ-BK-LOYAL");

        assertThat(resNew).isInstanceOf(BookingConflictException.class);
        assertThat(((BookingConflictException) resNew).getMessage()).contains("khách hàng thân quen");
    }

    @Test
    void concurrentBookings_nonOverlappingDatesOnSameRoom_bothSucceed() throws Exception {
        UserPrincipal userA = createUser("TEST-PQ-U-A");
        UserPrincipal userB = createUser("TEST-PQ-U-B");

        Booking reqA = buildBookingRequest(
                "TEST-PQ-BK-A",
                LocalDate.now().plusDays(20).toString(),
                LocalDate.now().plusDays(21).toString(),
                List.of(),
                1_000_000.0);
        Booking reqB = buildBookingRequest(
                "TEST-PQ-BK-B",
                LocalDate.now().plusDays(25).toString(),
                LocalDate.now().plusDays(26).toString(),
                List.of(),
                1_000_000.0);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);

        Future<Object> fA = pool.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            return bookingSagaOrchestrator.createBookingWithSaga(reqA, userA, false, null, false);
        });

        Future<Object> fB = pool.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            return bookingSagaOrchestrator.createBookingWithSaga(reqB, userB, false, null, false);
        });

        ready.await(5, TimeUnit.SECONDS);
        go.countDown();

        Object resA = fA.get(15, TimeUnit.SECONDS);
        Object resB = fB.get(15, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(resA).isInstanceOf(Booking.class);
        assertThat(resB).isInstanceOf(Booking.class);
    }

    @Test
    void transitionBookingStatus_rejectsExpiredToCompletedWithIllegalState() {
        mongoTemplate.save(Booking.builder()
                .id("TEST-PQ-EXP-1")
                .roomId(testRoomId)
                .status("Hết hạn giữ chỗ")
                .totalAmount(1_000_000.0)
                .paidAmount(0.0)
                .remainingAmount(1_000_000.0)
                .build(), "bookings");

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        bookingSagaOrchestrator.transitionBookingStatus("TEST-PQ-EXP-1", "Đã hoàn thành", null, null, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Hết hạn giữ chỗ");
    }
}
