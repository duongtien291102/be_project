package com.hotel.backend;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.BookingConflictPayload;
import com.hotel.backend.dto.RoomAvailabilityDto;
import com.hotel.backend.exception.BookingConflictException;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.TransactionRepository;
import com.hotel.backend.services.saga.BookingHoldExpiryScheduler;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "app.booking.expiry-sweep-ms=3600000")
class BookingDateRangeAndSagaTest {

    private static final String TEST_ID_REGEX = "^TEST-";
    private static final String TEST_ROOM_ID_REGEX = "^TEST-RM-";

    @Autowired
    private BookingSagaOrchestrator bookingSagaOrchestrator;

    @Autowired
    private BookingHoldExpiryScheduler bookingHoldExpiryScheduler;

    @Autowired
    private RoomRepository roomRepository;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private RoomNightLockRepository roomNightLockRepository;

    @Autowired
    private BookingSagaRepository bookingSagaRepository;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private MongoTemplate mongoTemplate;

    private final Set<String> trackedBookingIds = ConcurrentHashMap.newKeySet();

    @BeforeEach
    void setUp() {
        cleanupTestData();
    }

    @AfterEach
    void tearDown() {
        cleanupTestData();

        assertThat(mongoTemplate.count(
                Query.query(Criteria.where("id").regex(TEST_ROOM_ID_REGEX)), Room.class))
                .isZero();
        assertThat(mongoTemplate.count(
                Query.query(Criteria.where("roomId").regex(TEST_ROOM_ID_REGEX)), RoomNightLock.class))
                .isZero();
        assertThat(mongoTemplate.count(
                Query.query(new Criteria().orOperator(
                        Criteria.where("id").regex(TEST_ID_REGEX),
                        Criteria.where("roomId").regex(TEST_ROOM_ID_REGEX)
                )), Booking.class))
                .isZero();
        assertThat(mongoTemplate.count(
                Query.query(new Criteria().orOperator(
                        Criteria.where("roomId").regex(TEST_ROOM_ID_REGEX),
                        Criteria.where("bookingId").regex(TEST_ID_REGEX)
                )), BookingSaga.class))
                .isZero();
    }

    private void cleanupTestData() {
        Query testBookingsQuery = Query.query(new Criteria().orOperator(
                Criteria.where("id").regex(TEST_ID_REGEX),
                Criteria.where("roomId").regex(TEST_ROOM_ID_REGEX),
                Criteria.where("idempotencyKey").regex(TEST_ID_REGEX)
        ));
        List<Booking> foundBookings = mongoTemplate.find(testBookingsQuery, Booking.class);

        Set<String> allTestBookingIds = new HashSet<>(trackedBookingIds);
        for (Booking booking : foundBookings) {
            if (booking.getId() != null) {
                allTestBookingIds.add(booking.getId());
            }
        }

        List<Criteria> txCriteria = new ArrayList<>();
        txCriteria.add(Criteria.where("bookingId").regex(TEST_ID_REGEX));
        if (!allTestBookingIds.isEmpty()) {
            txCriteria.add(Criteria.where("bookingId").in(allTestBookingIds));
        }
        mongoTemplate.remove(Query.query(new Criteria().orOperator(txCriteria.toArray(new Criteria[0]))), Transaction.class);

        List<Criteria> lockCriteria = new ArrayList<>();
        lockCriteria.add(Criteria.where("roomId").regex(TEST_ROOM_ID_REGEX));
        lockCriteria.add(Criteria.where("bookingId").regex(TEST_ID_REGEX));
        if (!allTestBookingIds.isEmpty()) {
            lockCriteria.add(Criteria.where("bookingId").in(allTestBookingIds));
        }
        mongoTemplate.remove(Query.query(new Criteria().orOperator(lockCriteria.toArray(new Criteria[0]))), RoomNightLock.class);

        List<Criteria> sagaCriteria = new ArrayList<>();
        sagaCriteria.add(Criteria.where("roomId").regex(TEST_ROOM_ID_REGEX));
        sagaCriteria.add(Criteria.where("bookingId").regex(TEST_ID_REGEX));
        sagaCriteria.add(Criteria.where("idempotencyKey").regex(TEST_ID_REGEX));
        if (!allTestBookingIds.isEmpty()) {
            sagaCriteria.add(Criteria.where("bookingId").in(allTestBookingIds));
        }
        mongoTemplate.remove(Query.query(new Criteria().orOperator(sagaCriteria.toArray(new Criteria[0]))), BookingSaga.class);

        List<Criteria> bookingDeleteCriteria = new ArrayList<>();
        bookingDeleteCriteria.add(Criteria.where("id").regex(TEST_ID_REGEX));
        bookingDeleteCriteria.add(Criteria.where("roomId").regex(TEST_ROOM_ID_REGEX));
        bookingDeleteCriteria.add(Criteria.where("idempotencyKey").regex(TEST_ID_REGEX));
        if (!allTestBookingIds.isEmpty()) {
            bookingDeleteCriteria.add(Criteria.where("id").in(allTestBookingIds));
        }
        mongoTemplate.remove(Query.query(new Criteria().orOperator(bookingDeleteCriteria.toArray(new Criteria[0]))), Booking.class);

        mongoTemplate.remove(Query.query(Criteria.where("id").regex(TEST_ROOM_ID_REGEX)), Room.class);

        trackedBookingIds.clear();
    }

    private Room saveTestRoom(String roomId, String name, String type, double price) {
        Instant now = Instant.now();
        Room room = Room.builder()
                .id(roomId)
                .name(name)
                .type(type)
                .price(price)
                .status("Trống")
                .maxGuests(4)
                .createdAt(now)
                .updatedAt(now)
                .build();
        return roomRepository.save(room);
    }

    private UserPrincipal buildTestCustomer(String suffix) {
        return new UserPrincipal(
                "TEST-USER-" + suffix,
                "test_user_" + suffix.toLowerCase(),
                "encoded-pass",
                "test-" + suffix.toLowerCase() + "@example.com",
                "Test Guest " + suffix,
                true,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))
        );
    }

    private Booking buildBookingRequest(
            String bookingId,
            String roomId,
            String checkIn,
            String checkOut,
            String customerName,
            double depositAmount,
            String depositMethod) {
        trackedBookingIds.add(bookingId);
        return Booking.builder()
                .id(bookingId)
                .roomId(roomId)
                .checkIn(checkIn)
                .checkOut(checkOut)
                .customerName(customerName)
                .phone("0900000001")
                .guestCount(2)
                .depositAmount(depositAmount)
                .depositMethod(depositMethod)
                .build();
    }

    @Test
    void testDateRangeBooking_NonOverlappingRangesAllowed_OverlappingRejected() {
        saveTestRoom("TEST-RM-101", "Test Suite 101", "Suite", 2_000_000.0);
        // Low price ensures TEST-RM-102 always appears within top 5 Suite alternatives
        saveTestRoom("TEST-RM-102", "Test Suite 102", "Suite", 1_000.0);

        Booking bookingA = bookingSagaOrchestrator.createBookingWithSaga(
                buildBookingRequest("TEST-BK-DR-A", "TEST-RM-101", "2027-01-01", "2027-01-03",
                        "TEST Guest A", 0.0, "Tiền mặt"),
                buildTestCustomer("A"),
                false,
                null,
                false
        );
        trackedBookingIds.add(bookingA.getId());
        assertThat(bookingA.getStatus()).isEqualTo("Chờ check-in");

        List<RoomNightLock> locksA = roomNightLockRepository.findByBookingId(bookingA.getId());
        assertThat(locksA)
                .hasSize(2)
                .extracting(RoomNightLock::getStayDate)
                .containsExactlyInAnyOrder("2027-01-01", "2027-01-02");

        Booking bookingB = bookingSagaOrchestrator.createBookingWithSaga(
                buildBookingRequest("TEST-BK-DR-B", "TEST-RM-101", "2027-01-04", "2027-01-06",
                        "TEST Guest B", 0.0, "Tiền mặt"),
                buildTestCustomer("B"),
                false,
                null,
                false
        );
        trackedBookingIds.add(bookingB.getId());
        assertThat(bookingB.getStatus()).isEqualTo("Chờ check-in");
        assertThat(roomNightLockRepository.findByBookingId(bookingB.getId()))
                .hasSize(2)
                .extracting(RoomNightLock::getStayDate)
                .containsExactlyInAnyOrder("2027-01-04", "2027-01-05");

        Booking bookingC = bookingSagaOrchestrator.createBookingWithSaga(
                buildBookingRequest("TEST-BK-DR-C", "TEST-RM-101", "2027-01-03", "2027-01-04",
                        "TEST Guest C", 0.0, "Tiền mặt"),
                buildTestCustomer("C"),
                false,
                null,
                false
        );
        trackedBookingIds.add(bookingC.getId());
        assertThat(bookingC.getStatus()).isEqualTo("Chờ check-in");
        assertThat(roomNightLockRepository.findByBookingId(bookingC.getId()))
                .hasSize(1)
                .extracting(RoomNightLock::getStayDate)
                .containsExactly("2027-01-03");

        Booking requestD = buildBookingRequest("TEST-BK-DR-D", "TEST-RM-101", "2027-01-02", "2027-01-05",
                "TEST Guest D", 0.0, "Tiền mặt");
        UserPrincipal customerD = buildTestCustomer("D");

        assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                requestD, customerD, false, null, false))
                .isInstanceOf(BookingConflictException.class)
                .satisfies(throwable -> {
                    BookingConflictException ex = (BookingConflictException) throwable;
                    BookingConflictPayload payload = ex.getConflictPayload();
                    assertThat(payload).isNotNull();
                    assertThat(payload.getConflictingDates()).contains("2027-01-02");
                    assertThat(payload.getNextAvailableDate()).isEqualTo("2027-01-06");
                    assertThat(payload.getAlternativeRooms())
                            .extracting(RoomAvailabilityDto::getId)
                            .contains("TEST-RM-102");
                });
    }

    @Test
    void testConcurrentDoubleBooking_OnlyOneWinner() throws InterruptedException {
        saveTestRoom("TEST-RM-201", "Test Suite 201", "Suite", 2_000_000.0);

        int threadCount = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);

        List<Booking> winners = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger conflictCount = new AtomicInteger(0);
        List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());

        try {
            for (int i = 0; i < threadCount; i++) {
                final int idx = i;
                executor.submit(() -> {
                    readyLatch.countDown();
                    try {
                        startLatch.await();
                        Booking req = buildBookingRequest(
                                "TEST-BK-CONC-" + idx,
                                "TEST-RM-201",
                                "2027-02-10",
                                "2027-02-12",
                                "TEST Concurrent Guest " + idx,
                                0.0,
                                "Tiền mặt"
                        );
                        Booking created = bookingSagaOrchestrator.createBookingWithSaga(
                                req,
                                buildTestCustomer("CONC-" + idx),
                                false,
                                null,
                                false
                        );
                        trackedBookingIds.add(created.getId());
                        winners.add(created);
                    } catch (BookingConflictException ex) {
                        conflictCount.incrementAndGet();
                    } catch (Throwable t) {
                        unexpectedErrors.add(t);
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            assertThat(readyLatch.await(10, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();
            assertThat(doneLatch.await(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdownNow();
        }

        assertThat(unexpectedErrors).isEmpty();
        assertThat(winners).hasSize(1);
        assertThat(conflictCount.get()).isEqualTo(9);

        String winningBookingId = winners.get(0).getId();
        List<RoomNightLock> locks = roomNightLockRepository
                .findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan(
                        "TEST-RM-201", "2027-02-10", "2027-02-12");

        assertThat(locks)
                .hasSize(2)
                .extracting(RoomNightLock::getStayDate)
                .containsExactlyInAnyOrder("2027-02-10", "2027-02-11");
        assertThat(locks)
                .extracting(RoomNightLock::getBookingId)
                .containsOnly(winningBookingId);
    }

    @Test
    void testSagaCompensation_WhenPaymentStepFails_ReleasesAllLocks() {
        saveTestRoom("TEST-RM-301", "Test Suite 301", "Suite", 2_000_000.0);

        Booking failedRequest = buildBookingRequest(
                "TEST-BK-SAGA-FAIL-1",
                "TEST-RM-301",
                "2027-03-01",
                "2027-03-03",
                "TEST Saga Fail Guest",
                0.0,
                "Tiền mặt"
        );
        UserPrincipal guest1 = buildTestCustomer("SAGA1");

        assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                failedRequest, guest1, false, null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Saga Compensation");

        List<RoomNightLock> locksAfterFailure = roomNightLockRepository
                .findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan(
                        "TEST-RM-301", "2027-03-01", "2027-03-03");
        assertThat(locksAfterFailure).isEmpty();

        Booking cancelledBooking = bookingRepository.findById("TEST-BK-SAGA-FAIL-1").orElseThrow();
        assertThat(cancelledBooking.getStatus()).isEqualTo("Đã hủy");

        List<BookingSaga> sagas = bookingSagaRepository.findByBookingIdOrderByCreatedAtDesc("TEST-BK-SAGA-FAIL-1");
        assertThat(sagas).isNotEmpty();
        BookingSaga latestSaga = sagas.get(0);
        assertThat(latestSaga.getStatus()).isEqualTo("COMPENSATED");
        assertThat(latestSaga.getSteps())
                .anySatisfy(step -> assertThat(step.getAction()).isEqualTo("COMPENSATE"));

        Booking retryBooking = bookingSagaOrchestrator.createBookingWithSaga(
                buildBookingRequest("TEST-BK-SAGA-RETRY-1", "TEST-RM-301", "2027-03-01", "2027-03-03",
                        "TEST Saga Retry Guest", 0.0, "Tiền mặt"),
                buildTestCustomer("SAGA2"),
                false,
                null,
                false
        );
        trackedBookingIds.add(retryBooking.getId());

        assertThat(retryBooking.getStatus()).isEqualTo("Chờ check-in");
        assertThat(roomNightLockRepository.findByBookingId(retryBooking.getId()))
                .hasSize(2)
                .extracting(RoomNightLock::getStayDate)
                .containsExactlyInAnyOrder("2027-03-01", "2027-03-02");
    }

    @Test
    void testHoldExpiryScheduler_ReleasesExpiredVietQrHold() {
        saveTestRoom("TEST-RM-401", "Test Suite 401", "Suite", 2_000_000.0);

        // 2 nights * 2,000,000 = 4,000,000; 50% VietQR deposit = 2,000,000
        Booking heldBooking = bookingSagaOrchestrator.createBookingWithSaga(
                buildBookingRequest("TEST-BK-HOLD-1", "TEST-RM-401", "2027-04-01", "2027-04-03",
                        "TEST VietQR Guest", 2_000_000.0, "VietQR"),
                buildTestCustomer("HOLD1"),
                false,
                null,
                false
        );
        trackedBookingIds.add(heldBooking.getId());

        assertThat(heldBooking.getStatus()).isEqualTo("Đang giữ chỗ");
        assertThat(heldBooking.getHoldExpiresAt()).isNotNull();

        List<RoomNightLock> holdLocks = roomNightLockRepository.findByBookingId(heldBooking.getId());
        assertThat(holdLocks)
                .hasSize(2)
                .allSatisfy(lock -> assertThat(lock.getLockType()).isEqualTo("HOLD"));

        Instant expiredAt = Instant.now().minusSeconds(120);
        heldBooking.setHoldExpiresAt(expiredAt);
        bookingRepository.save(heldBooking);

        for (RoomNightLock lock : holdLocks) {
            lock.setExpiresAt(expiredAt);
        }
        roomNightLockRepository.saveAll(holdLocks);

        bookingHoldExpiryScheduler.sweepExpiredBookingHolds();

        Booking expiredBooking = bookingRepository.findById(heldBooking.getId()).orElseThrow();
        assertThat(expiredBooking.getStatus()).isEqualTo("Hết hạn giữ chỗ");
        assertThat(roomNightLockRepository.findByBookingId(heldBooking.getId())).isEmpty();
        assertThat(roomNightLockRepository.findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan(
                "TEST-RM-401", "2027-04-01", "2027-04-03")).isEmpty();

        Booking replacementBooking = bookingSagaOrchestrator.createBookingWithSaga(
                buildBookingRequest("TEST-BK-HOLD-NEW-1", "TEST-RM-401", "2027-04-01", "2027-04-03",
                        "TEST New Guest After Expiry", 0.0, "Tiền mặt"),
                buildTestCustomer("HOLD2"),
                false,
                null,
                false
        );
        trackedBookingIds.add(replacementBooking.getId());

        assertThat(replacementBooking.getStatus()).isEqualTo("Chờ check-in");
        assertThat(roomNightLockRepository.findByBookingId(replacementBooking.getId()))
                .hasSize(2)
                .extracting(RoomNightLock::getStayDate)
                .containsExactlyInAnyOrder("2027-04-01", "2027-04-02");
    }

    @Test
    void testIdempotencyKey_PreventsDuplicateBookings() {
        saveTestRoom("TEST-RM-501", "Test Suite 501", "Suite", 2_000_000.0);

        String idempotencyKey = "TEST-IDEM-" + UUID.randomUUID();
        UserPrincipal customer = buildTestCustomer("IDEM");

        Booking first = bookingSagaOrchestrator.createBookingWithSaga(
                buildBookingRequest("TEST-BK-IDEM-1", "TEST-RM-501", "2027-05-01", "2027-05-03",
                        "TEST Idempotent Guest", 0.0, "Tiền mặt"),
                customer,
                false,
                idempotencyKey,
                false
        );
        trackedBookingIds.add(first.getId());

        Booking second = bookingSagaOrchestrator.createBookingWithSaga(
                buildBookingRequest("TEST-BK-IDEM-2", "TEST-RM-501", "2027-05-01", "2027-05-03",
                        "TEST Idempotent Guest", 0.0, "Tiền mặt"),
                customer,
                false,
                idempotencyKey,
                false
        );

        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(bookingRepository.findById("TEST-BK-IDEM-2")).isEmpty();
        assertThat(mongoTemplate.count(
                Query.query(Criteria.where("roomId").is("TEST-RM-501")), Booking.class))
                .isEqualTo(1L);
        assertThat(roomNightLockRepository.findByBookingId(first.getId()))
                .hasSize(2)
                .extracting(RoomNightLock::getStayDate)
                .containsExactlyInAnyOrder("2027-05-01", "2027-05-02");
    }
}
