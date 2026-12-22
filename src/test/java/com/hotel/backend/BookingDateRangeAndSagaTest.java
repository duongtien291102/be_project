package com.hotel.backend;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.BookingConflictPayload;
import com.hotel.backend.dto.RoomAvailabilityDto;
import com.hotel.backend.dto.RoomCalendarDto;
import com.hotel.backend.exception.BookingConflictException;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.HoldAttempt;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.models.User;
import com.hotel.backend.models.WaitlistEntry;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.repositories.HoldAttemptRepository;
import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.TransactionRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.repositories.WaitlistRepository;
import com.hotel.backend.services.HoldCircuitBreakerService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.services.TrustScoreService;
import com.hotel.backend.services.WaitlistService;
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
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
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
    private UserRepository userRepository;

    @Autowired
    private HoldAttemptRepository holdAttemptRepository;

    @Autowired
    private TrustScoreService trustScoreService;

    @Autowired
    private HoldCircuitBreakerService holdCircuitBreakerService;

    @Autowired
    private WaitlistService waitlistService;

    @Autowired
    private WaitlistRepository waitlistRepository;

    @Autowired
    private BookingSagaRepository bookingSagaRepository;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private RoomAvailabilityService roomAvailabilityService;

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

    @Test
    void testConcurrent100Requests_OnlyOneWinner_AndServerEnforcesVietQrHold() throws InterruptedException {
        saveTestRoom("TEST-RM-601", "Test Suite 601", "Suite", 2_000_000.0);

        int threadCount = 100;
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
                        // Client tries to send depositAmount=0.0 with VietQR; server must enforce 30% deposit + HOLD
                        Booking req = buildBookingRequest(
                                "TEST-BK-100-" + idx,
                                "TEST-RM-601",
                                "2027-06-10",
                                "2027-06-12",
                                "TEST Burst Guest " + idx,
                                0.0,
                                "VietQR"
                        );
                        Booking created = bookingSagaOrchestrator.createBookingWithSaga(
                                req,
                                buildTestCustomer("BURST-" + idx),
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

            assertThat(readyLatch.await(15, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();
            assertThat(doneLatch.await(90, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdownNow();
        }

        assertThat(unexpectedErrors).isEmpty();
        assertThat(winners).hasSize(1);
        assertThat(conflictCount.get()).isEqualTo(99);

        Booking winner = winners.get(0);
        assertThat(winner.getStatus()).isEqualTo("Đang giữ chỗ");
        assertThat(winner.getDepositAmount()).isEqualTo(1_200_000.0);

        List<RoomNightLock> locks = roomNightLockRepository
                .findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan(
                        "TEST-RM-601", "2027-06-10", "2027-06-12");

        assertThat(locks)
                .hasSize(2)
                .extracting(RoomNightLock::getStayDate)
                .containsExactlyInAnyOrder("2027-06-10", "2027-06-11");
        assertThat(locks)
                .extracting(RoomNightLock::getBookingId)
                .containsOnly(winner.getId());
        assertThat(locks)
                .extracting(RoomNightLock::getLockType)
                .containsOnly("HOLD");
    }

    @Test
    void testConfirmCustomerQrPayment_AllowsOnlyOneExtensionAndVerifiesDeposit() {
        saveTestRoom("TEST-RM-701", "Test Suite 701", "Suite", 2_000_000.0);
        UserPrincipal customer = buildTestCustomer("QR-EXT");

        Booking created = bookingSagaOrchestrator.createBookingWithSaga(
                buildBookingRequest("TEST-BK-QREXT-1", "TEST-RM-701", "2027-07-10", "2027-07-12",
                        "TEST QR Guest", 0.0, "VietQR"),
                customer,
                false,
                null,
                false
        );
        trackedBookingIds.add(created.getId());
        assertThat(created.getStatus()).isEqualTo("Đang giữ chỗ");
        assertThat(created.getDepositAmount()).isEqualTo(1_200_000.0);

        // Underpaid amount must be rejected
        com.hotel.backend.models.Transaction underpaidTx = com.hotel.backend.models.Transaction.builder()
                .amount(500_000.0)
                .build();
        assertThatThrownBy(() -> bookingSagaOrchestrator.confirmCustomerQrPaymentSaga(
                created.getId(), underpaidTx, customer))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("thấp hơn tiền cọc");

        // Valid deposit amount succeeds once, extends HOLD by ~60 min (not CONFIRMED)
        com.hotel.backend.models.Transaction validTx = com.hotel.backend.models.Transaction.builder()
                .amount(1_200_000.0)
                .build();
        var result = bookingSagaOrchestrator.confirmCustomerQrPaymentSaga(created.getId(), validTx, customer);
        Booking updated = (Booking) result.get("booking");
        assertThat(updated.getStatus()).isEqualTo("Chờ xác nhận thanh toán");
        assertThat(updated.getHoldExtensionCount()).isEqualTo(1);
        assertThat(updated.getHoldExpiresAt()).isAfter(Instant.now().plus(55, ChronoUnit.MINUTES));
        assertThat(roomNightLockRepository.findByBookingId(created.getId()))
                .hasSize(2)
                .extracting(RoomNightLock::getLockType)
                .containsOnly("HOLD");

        // Second self-extension attempt must be rejected
        assertThatThrownBy(() -> bookingSagaOrchestrator.confirmCustomerQrPaymentSaga(
                created.getId(), validTx, customer))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tối đa 1 lần");
    }

    @Test
    void testVietQrHoldProtection_ConcurrentHoldLimit_TrustGate_AndPenaltyBan() {
        saveTestRoom("TEST-RM-801", "Test Suite 801", "Suite", 2_000_000.0);
        saveTestRoom("TEST-RM-802", "Test Suite 802", "Suite", 2_000_000.0);

        String testUserId = "TEST-USER-HOLD-" + UUID.randomUUID().toString().substring(0, 8);
        User testUser = User.builder()
                .id(testUserId)
                .username(testUserId.toLowerCase())
                .password("encoded")
                .fullName("TEST Hold User")
                .email(testUserId.toLowerCase() + "@test.local")
                .roleId("ROLE_USER")
                .roles(Set.of("ROLE_USER"))
                .active(true)
                .trustScore(30)
                .holdExpiredCount24h(0)
                .phoneVerified(false)
                .createdAt(Instant.now())
                .build();
        userRepository.save(testUser);

        try {
            UserPrincipal principal = UserPrincipal.create(testUser);

            // First VietQR HOLD (2 nights) succeeds; user trust is 40 (base 30 + email 10) -> max 4 held nights
            Booking first = bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-HOLD-1", "TEST-RM-801", "2027-08-10", "2027-08-12",
                            "TEST Hold Guest", 0.0, "VietQR"),
                    principal, false, null, false, "198.51.100.10", null);
            trackedBookingIds.add(first.getId());
            assertThat(first.getStatus()).isEqualTo("Đang giữ chỗ");

            // Trying to hold 3 more nights (total 5 > 4) is rejected with CONCURRENT_LIMIT
            assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-HOLD-2", "TEST-RM-802", "2027-08-10", "2027-08-13",
                            "TEST Hold Guest", 0.0, "VietQR"),
                    principal, false, null, false, "198.51.100.10", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("giữ chỗ đồng thời tối đa");

            // Record 1 expired hold penalty -> trust drops from 40 to 25 (< 40), blocking QR self-extension
            User after1 = trustScoreService.recordExpiredHoldPenalty(testUserId);
            assertThat(after1.getTrustScore()).isLessThan(40);

            assertThatThrownBy(() -> bookingSagaOrchestrator.confirmCustomerQrPaymentSaga(
                    first.getId(),
                    Transaction.builder().amount(first.getDepositAmount()).build(),
                    principal))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Điểm tin cậy tài khoản");

            // Record 2 more expired holds (total 3 in 24h) -> user gets 30-min hold ban
            trustScoreService.recordExpiredHoldPenalty(testUserId);
            User after3 = trustScoreService.recordExpiredHoldPenalty(testUserId);
            assertThat(after3.getHoldExpiredCount24h()).isEqualTo(3);
            assertThat(after3.getHoldBannedUntil()).isAfter(Instant.now());

            // Next hold attempt while banned is rejected and logged as BANNED
            assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-HOLD-3", "TEST-RM-802", "2027-08-20", "2027-08-21",
                            "TEST Hold Guest", 0.0, "VietQR"),
                    principal, false, null, false, "198.51.100.10", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("tạm hạn chế giữ phòng");

            List<HoldAttempt> attempts = holdAttemptRepository.findByUserIdOrderByCreatedAtDesc(testUserId);
            assertThat(attempts)
                    .extracting(HoldAttempt::getOutcome)
                    .contains("SUCCESS", "CONCURRENT_LIMIT", "BANNED");

            // Verify 24h window reset: 2 expired holds 25h ago + 1 new expired hold -> count resets to 1, no ban
            User staleWindowUser = userRepository.findById(testUserId).orElseThrow();
            staleWindowUser.setHoldExpiredCount24h(2);
            staleWindowUser.setHoldExpiredWindowStart(Instant.now().minus(25, java.time.temporal.ChronoUnit.HOURS));
            staleWindowUser.setHoldBannedUntil(null);
            userRepository.save(staleWindowUser);
            trustScoreService.invalidateCache(testUserId);

            User afterWindowReset = trustScoreService.recordExpiredHoldPenalty(testUserId);
            assertThat(afterWindowReset.getHoldExpiredCount24h()).isEqualTo(1);
            assertThat(afterWindowReset.getHoldBannedUntil()).isNull();
        } finally {
            userRepository.deleteById(testUserId);
            mongoTemplate.remove(Query.query(Criteria.where("userId").is(testUserId)), HoldAttempt.class);
        }
    }

    @Test
    void testHoldCircuitBreakerCritical_AndWaitlistPriorityHandoff() {
        saveTestRoom("TEST-RM-901", "Test Suite 901", "Suite", 2_000_000.0);
        saveTestRoom("TEST-RM-902", "Test Suite 902", "Suite", 2_100_000.0);

        UserPrincipal userA = buildTestCustomer("WL-A");
        UserPrincipal userB = buildTestCustomer("WL-B");
        UserPrincipal userC = buildTestCustomer("WL-C");

        try {
            // Circuit Breaker CRITICAL blocks users with trust < 50
            holdCircuitBreakerService.setTestOverrideState(HoldCircuitBreakerService.CircuitState.CRITICAL);
            assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-CB-1", "TEST-RM-901", "2027-09-10", "2027-09-12",
                            "TEST CB Guest", 0.0, "VietQR"),
                    userA, false, null, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("điểm tin cậy >= 50");
            holdCircuitBreakerService.setTestOverrideState(null);

            // User A holds TEST-RM-901; User B registers Waitlist for same room & dates
            Booking heldByA = bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-WL-A", "TEST-RM-901", "2027-09-10", "2027-09-12",
                            "TEST WL User A", 0.0, "VietQR"),
                    userA, false, null, false);
            trackedBookingIds.add(heldByA.getId());

            WaitlistEntry wlEntry = waitlistService.registerWaitlist(userB, "TEST-RM-901", "2027-09-10", "2027-09-12");
            assertThat(wlEntry.getStatus()).isEqualTo("WAITING");

            // Force User A's hold to expire -> Scheduler expires hold & notifies User B
            Booking storedA = bookingRepository.findById(heldByA.getId()).orElseThrow();
            storedA.setHoldExpiresAt(Instant.now().minusSeconds(60));
            bookingRepository.save(storedA);
            bookingHoldExpiryScheduler.sweepExpiredBookingHolds();

            WaitlistEntry notifiedB = waitlistRepository.findById(wlEntry.getId()).orElseThrow();
            assertThat(notifiedB.getStatus()).isEqualTo("NOTIFIED");
            assertThat(notifiedB.getPriorityExpiresAt()).isAfter(Instant.now());

            // User C (not prioritized) tries to book during User B's priority window -> 409 Conflict with alternatives
            assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-WL-C", "TEST-RM-901", "2027-09-10", "2027-09-12",
                            "TEST WL User C", 0.0, "VietQR"),
                    userC, false, null, false))
                    .isInstanceOf(BookingConflictException.class)
                    .hasMessageContaining("ưu tiên cho khách đăng ký danh sách chờ")
                    .satisfies(ex -> {
                        BookingConflictPayload payload = ((BookingConflictException) ex).getConflictPayload();
                        assertThat(payload.isWaitlistEligible()).isTrue();
                        assertThat(payload.getAlternativeRooms()).isNotEmpty();
                        assertThat(payload.getAlternativeRooms())
                                .allMatch(dto -> dto.getCurrentGuest() == null);
                    });

            // User B (prioritized waiter) books successfully -> waitlist entry marked CONVERTED
            Booking wonByB = bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-WL-B", "TEST-RM-901", "2027-09-10", "2027-09-12",
                            "TEST WL User B", 0.0, "VietQR"),
                    userB, false, null, false);
            trackedBookingIds.add(wonByB.getId());
            assertThat(wonByB.getStatus()).isEqualTo("Đang giữ chỗ");

            WaitlistEntry convertedB = waitlistRepository.findById(wlEntry.getId()).orElseThrow();
            assertThat(convertedB.getStatus()).isEqualTo("CONVERTED");
        } finally {
            holdCircuitBreakerService.setTestOverrideState(null);
            mongoTemplate.remove(Query.query(Criteria.where("roomId").is("TEST-RM-901")), WaitlistEntry.class);
            mongoTemplate.remove(Query.query(Criteria.where("roomId").is("TEST-RM-901")), HoldAttempt.class);
        }
    }

    @Test
    void testReconcileRoomStatus_ClearsStaleReservedAndReflectsTodayBooking() {
        Instant now = Instant.now();
        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);

        Room staleRoom = Room.builder()
                .id("TEST-RM-601")
                .name("Test Reconcile Suite")
                .type("Suite")
                .price(2_200_000.0)
                .status("Đã đặt")
                .currentGuest("STALE GUEST")
                .maxGuests(3)
                .createdAt(now)
                .updatedAt(now)
                .build();
        roomRepository.save(staleRoom);

        Room reconciledEmpty = roomAvailabilityService.recomputeTodayRoomStatus("TEST-RM-601", false);
        assertThat(reconciledEmpty.getStatus()).isEqualTo("Trống");
        assertThat(reconciledEmpty.getCurrentGuest()).isNull();

        Booking todayBooking = bookingSagaOrchestrator.createBookingWithSaga(
                buildBookingRequest("TEST-BK-RECON-1", "TEST-RM-601",
                        today.toString(), today.plusDays(2).toString(),
                        "TODAY GUEST", 0.0, "Tiền mặt"),
                buildTestCustomer("RECON"),
                false,
                null,
                false
        );
        trackedBookingIds.add(todayBooking.getId());

        Room afterBooking = roomRepository.findById("TEST-RM-601").orElseThrow();
        assertThat(afterBooking.getStatus()).isEqualTo("Đã đặt");
        assertThat(afterBooking.getCurrentGuest()).isEqualTo("TODAY GUEST");

        afterBooking.setStatus("Đang dọn");
        afterBooking.setCurrentGuest(null);
        roomRepository.save(afterBooking);

        Room whileCleaning = roomAvailabilityService.recomputeTodayRoomStatus("TEST-RM-601", false);
        assertThat(whileCleaning.getStatus()).isEqualTo("Đang dọn");
        assertThat(whileCleaning.getCurrentGuest()).isNull();

        whileCleaning.setStatus("Trống");
        roomRepository.save(whileCleaning);

        Room afterCleaningDone = roomAvailabilityService.recomputeTodayRoomStatus("TEST-RM-601", false);
        assertThat(afterCleaningDone.getStatus()).isEqualTo("Đã đặt");
        assertThat(afterCleaningDone.getCurrentGuest()).isEqualTo("TODAY GUEST");
    }

    @Test
    void testPhysicalStatusAvailability_OccupiedAndCleaningBlockTodayButAllowFutureDates() {
        Instant now = Instant.now();
        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);

        Room occupiedRoom = Room.builder()
                .id("TEST-RM-701")
                .name("Test Occupied Suite")
                .type("Suite")
                .price(2_500_000.0)
                .status("Đang thuê")
                .currentGuest("OCCUPIED GUEST")
                .maxGuests(3)
                .createdAt(now)
                .updatedAt(now)
                .build();
        roomRepository.save(occupiedRoom);

        // Checked-in booking covering today (no lock for tonight, guest is currently staying)
        Booking checkedInBooking = Booking.builder()
                .id("TEST-BK-OCC-1")
                .roomId("TEST-RM-701")
                .roomName("Test Occupied Suite")
                .customerName("OCCUPIED GUEST")
                .phone("0900000002")
                .checkIn(today.minusDays(2).toString())
                .checkOut(today.plusDays(1).toString())
                .nights(3)
                .status("Đã check-in")
                .totalAmount(5_000_000.0)
                .paidAmount(2_500_000.0)
                .remainingAmount(2_500_000.0)
                .createdAtInstant(now)
                .build();
        trackedBookingIds.add(checkedInBooking.getId());
        bookingRepository.save(checkedInBooking);

        Room cleaningRoom = Room.builder()
                .id("TEST-RM-702")
                .name("Test Cleaning Suite")
                .type("Suite")
                .price(2_500_000.0)
                .status("Đang dọn")
                .currentGuest(null)
                .maxGuests(3)
                .createdAt(now)
                .updatedAt(now)
                .build();
        roomRepository.save(cleaningRoom);

        List<RoomAvailabilityDto> todayAvailability = roomAvailabilityService.searchAvailability(
                today, today.plusDays(1), "Suite", null);

        RoomAvailabilityDto occDto = todayAvailability.stream()
                .filter(r -> "TEST-RM-701".equals(r.getId()))
                .findFirst()
                .orElseThrow();
        assertThat(occDto.getStatus()).isEqualTo("Đang thuê");
        assertThat(occDto.isAvailableForRange()).isFalse();
        assertThat(occDto.getAvailabilityState()).isEqualTo("OCCUPIED");
        assertThat(occDto.getConflictRanges()).isNotEmpty();

        RoomAvailabilityDto clnDto = todayAvailability.stream()
                .filter(r -> "TEST-RM-702".equals(r.getId()))
                .findFirst()
                .orElseThrow();
        assertThat(clnDto.getStatus()).isEqualTo("Đang dọn");
        assertThat(clnDto.isAvailableForRange()).isFalse();
        assertThat(clnDto.getAvailabilityState()).isEqualTo("CLEANING");
        assertThat(clnDto.getConflictRanges()).isNotEmpty();

        RoomCalendarDto occCalendar = roomAvailabilityService.getRoomCalendar(
                "TEST-RM-701", today, today.plusDays(10));
        assertThat(occCalendar.getBookedDates()).contains(today.toString());

        RoomCalendarDto clnCalendar = roomAvailabilityService.getRoomCalendar(
                "TEST-RM-702", today, today.plusDays(10));
        assertThat(clnCalendar.getBookedDates()).contains(today.toString());

        Booking occBookingReq = buildBookingRequest(
                "TEST-BK-TRY-OCC", "TEST-RM-701",
                today.toString(), today.plusDays(1).toString(),
                "NEW GUEST 1", 0.0, "Tiền mặt");
        UserPrincipal customer1 = buildTestCustomer("OCC1");
        assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                occBookingReq, customer1, false, null, false))
                .isInstanceOf(BookingConflictException.class)
                .satisfies(t -> {
                    BookingConflictException ex = (BookingConflictException) t;
                    assertThat(ex.getConflictPayload().getConflictingDates()).contains(today.toString());
                });

        Booking clnBookingReq = buildBookingRequest(
                "TEST-BK-TRY-CLN", "TEST-RM-702",
                today.toString(), today.plusDays(1).toString(),
                "NEW GUEST 2", 0.0, "Tiền mặt");
        UserPrincipal customer2 = buildTestCustomer("CLN1");
        assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                clnBookingReq, customer2, false, null, false))
                .isInstanceOf(BookingConflictException.class)
                .satisfies(t -> {
                    BookingConflictException ex = (BookingConflictException) t;
                    assertThat(ex.getConflictPayload().getConflictingDates()).contains(today.toString());
                });

        List<RoomAvailabilityDto> futureAvailability = roomAvailabilityService.searchAvailability(
                today.plusDays(5), today.plusDays(7), "Suite", null);

        RoomAvailabilityDto futureOccDto = futureAvailability.stream()
                .filter(r -> "TEST-RM-701".equals(r.getId()))
                .findFirst()
                .orElseThrow();
        assertThat(futureOccDto.isAvailableForRange()).isTrue();
        assertThat(futureOccDto.getAvailabilityState()).isEqualTo("AVAILABLE");

        RoomAvailabilityDto futureClnDto = futureAvailability.stream()
                .filter(r -> "TEST-RM-702".equals(r.getId()))
                .findFirst()
                .orElseThrow();
        assertThat(futureClnDto.isAvailableForRange()).isTrue();
        assertThat(futureClnDto.getAvailabilityState()).isEqualTo("AVAILABLE");
    }

    @Test
    void testPayAtHotelOnlineBooking_CreatesConfirmedNonGuaranteedBooking() {
        saveTestRoom("TEST-RM-1001", "Test Suite 1001", "Suite", 2_000_000.0);

        Booking req = buildBookingRequest(
                "TEST-BK-PAH-1",
                "TEST-RM-1001",
                "2027-10-01",
                "2027-10-03",
                "TEST Pay At Hotel Guest",
                0.0,
                "Thanh toán tại khách sạn"
        );
        req.setPaymentPlan("PAY_AT_HOTEL");

        Booking created = bookingSagaOrchestrator.createBookingWithSaga(
                req,
                buildTestCustomer("PAH1"),
                false,
                null,
                false
        );
        trackedBookingIds.add(created.getId());

        assertThat(created.getStatus()).isEqualTo("Chờ check-in");
        assertThat(created.getDepositAmount()).isEqualTo(0.0);
        assertThat(created.getPaymentPlan()).isEqualTo("PAY_AT_HOTEL");
        assertThat(created.getGuaranteeType()).isEqualTo("NON_GUARANTEED");
        assertThat(created.getHoldExpiresAt()).isNull();
        assertThat(roomNightLockRepository.findByBookingId(created.getId()))
                .hasSize(2)
                .extracting(RoomNightLock::getLockType)
                .containsOnly("CONFIRMED");
    }

    @Test
    void testNonGuaranteedAntiSpam_LimitsTwoPendingCheckInBookingsAndBlocksBannedUser() {
        saveTestRoom("TEST-RM-1002", "Test Suite 1002", "Suite", 2_000_000.0);
        UserPrincipal repeatGuest = buildTestCustomer("NGB-LIMIT");

        Booking firstReq = buildBookingRequest(
                "TEST-BK-NGB-1", "TEST-RM-1002", "2027-10-10", "2027-10-12",
                "TEST Repeat Non-Guaranteed Guest", 0.0, "Thanh toán tại khách sạn");
        firstReq.setPaymentPlan("PAY_AT_HOTEL");
        Booking first = bookingSagaOrchestrator.createBookingWithSaga(firstReq, repeatGuest, false, null, false);
        trackedBookingIds.add(first.getId());
        assertThat(first.getStatus()).isEqualTo("Chờ check-in");

        Booking secondReq = buildBookingRequest(
                "TEST-BK-NGB-2", "TEST-RM-1002", "2027-10-13", "2027-10-15",
                "TEST Repeat Non-Guaranteed Guest", 0.0, "Thanh toán tại khách sạn");
        secondReq.setPaymentPlan("PAY_AT_HOTEL");
        Booking second = bookingSagaOrchestrator.createBookingWithSaga(secondReq, repeatGuest, false, null, false);
        trackedBookingIds.add(second.getId());
        assertThat(second.getStatus()).isEqualTo("Chờ check-in");

        Booking thirdReq = buildBookingRequest(
                "TEST-BK-NGB-3", "TEST-RM-1002", "2027-10-16", "2027-10-18",
                "TEST Repeat Non-Guaranteed Guest", 0.0, "Thanh toán tại khách sạn");
        thirdReq.setPaymentPlan("PAY_AT_HOTEL");
        assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                thirdReq, repeatGuest, false, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Bạn đã có tối đa 2 đơn đặt phòng không cọc đang chờ check-in");

        String bannedUserId = "TEST-USER-NGB-BAN-" + UUID.randomUUID().toString().substring(0, 8);
        User bannedUser = User.builder()
                .id(bannedUserId)
                .username(bannedUserId.toLowerCase())
                .password("encoded")
                .fullName("TEST Banned Non-Guaranteed User")
                .email(bannedUserId.toLowerCase() + "@test.local")
                .roleId("ROLE_USER")
                .roles(Set.of("ROLE_USER"))
                .active(true)
                .trustScore(20)
                .holdExpiredCount24h(3)
                .holdExpiredWindowStart(Instant.now())
                .holdBannedUntil(Instant.now().plus(20, ChronoUnit.MINUTES))
                .createdAt(Instant.now().minus(10, ChronoUnit.DAYS))
                .build();
        userRepository.save(bannedUser);

        try {
            UserPrincipal bannedPrincipal = UserPrincipal.create(bannedUser);
            Booking bannedReq = buildBookingRequest(
                    "TEST-BK-NGB-BAN", "TEST-RM-1002", "2027-10-20", "2027-10-22",
                    "TEST Banned Guest", 0.0, "Thanh toán tại khách sạn");
            bannedReq.setPaymentPlan("PAY_AT_HOTEL");
            assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                    bannedReq, bannedPrincipal, false, null, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("tạm hạn chế");
        } finally {
            userRepository.deleteById(bannedUserId);
            trustScoreService.invalidateCache(bannedUserId);
        }
    }

    @Test
    void testOnlineDepositBooking_RejectsNonVietQrMethods() {
        saveTestRoom("TEST-RM-1003", "Test Suite 1003", "Suite", 2_000_000.0);
        UserPrincipal customer = buildTestCustomer("NON-VIETQR");

        Booking cashWithDeposit = buildBookingRequest(
                "TEST-BK-CASH-DEP", "TEST-RM-1003", "2027-11-01", "2027-11-03",
                "TEST Cash Deposit Guest", 1_000_000.0, "Tiền mặt");
        assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                cashWithDeposit, customer, false, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("VietQR");

        Booking cardWithPlan = buildBookingRequest(
                "TEST-BK-CARD-DEP", "TEST-RM-1003", "2027-11-04", "2027-11-06",
                "TEST Card Deposit Guest", 2_000_000.0, "Thẻ tín dụng");
        cardWithPlan.setPaymentPlan("DEPOSIT_50");
        assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                cardWithPlan, customer, false, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("VietQR");
    }

    @Test
    void testOnlineVietQrBooking_ZeroDepositTamperingStillEnforcesMinDepositAndHold() {
        saveTestRoom("TEST-RM-1004", "Test Suite 1004", "Suite", 2_000_000.0);

        Booking tamperedReq = buildBookingRequest(
                "TEST-BK-TAMPER-QR", "TEST-RM-1004", "2027-11-10", "2027-11-12",
                "TEST Tampered VietQR Guest", 0.0, "VietQR");

        Booking created = bookingSagaOrchestrator.createBookingWithSaga(
                tamperedReq,
                buildTestCustomer("TAMPER-QR"),
                false,
                null,
                false
        );
        trackedBookingIds.add(created.getId());

        assertThat(created.getStatus()).isEqualTo("Đang giữ chỗ");
        assertThat(created.getDepositAmount()).isEqualTo(1_200_000.0);
        assertThat(created.getGuaranteeType()).isEqualTo("GUARANTEED");
        assertThat(created.getHoldExpiresAt()).isNotNull();
        assertThat(roomNightLockRepository.findByBookingId(created.getId()))
                .hasSize(2)
                .extracting(RoomNightLock::getLockType)
                .containsOnly("HOLD");
    }

    @Test
    void testPendingPaymentVerification_KeepsRoomReservedTodayAndSkipsTrustPenaltyOnExpiry() {
        saveTestRoom("TEST-RM-1005", "Test Suite 1005", "Suite", 2_000_000.0);
        LocalDate today = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);

        String testUserId = "TEST-USER-PENDING-VERIFY-" + UUID.randomUUID().toString().substring(0, 8);
        User testUser = User.builder()
                .id(testUserId)
                .username(testUserId.toLowerCase())
                .password("encoded")
                .fullName("TEST Pending Verify Guest")
                .email(testUserId.toLowerCase() + "@test.local")
                .roleId("ROLE_USER")
                .roles(Set.of("ROLE_USER"))
                .active(true)
                .trustScore(40)
                .holdExpiredCount24h(0)
                .phoneVerified(false)
                .createdAt(Instant.now())
                .build();
        userRepository.save(testUser);

        try {
            UserPrincipal principal = UserPrincipal.create(testUser);
            Booking held = bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-PV-1", "TEST-RM-1005",
                            today.toString(), today.plusDays(2).toString(),
                            "TEST Pending Verify Guest", 0.0, "VietQR"),
                    principal, false, null, false);
            trackedBookingIds.add(held.getId());
            assertThat(held.getStatus()).isEqualTo("Đang giữ chỗ");

            var confirmResult = bookingSagaOrchestrator.confirmCustomerQrPaymentSaga(
                    held.getId(),
                    Transaction.builder().amount(held.getDepositAmount()).build(),
                    principal);
            Booking pendingVerification = (Booking) confirmResult.get("booking");
            assertThat(pendingVerification.getStatus()).isEqualTo("Chờ xác nhận thanh toán");
            assertThat(pendingVerification.getHoldExpiresAt()).isAfter(Instant.now().plus(55, ChronoUnit.MINUTES));

            Room todayRoom = roomAvailabilityService.recomputeTodayRoomStatus("TEST-RM-1005", false);
            assertThat(todayRoom.getStatus()).isEqualTo("Đã đặt");
            assertThat(todayRoom.getCurrentGuest()).isEqualTo("TEST Pending Verify Guest");

            Instant expiredAt = Instant.now().minusSeconds(60);
            pendingVerification.setHoldExpiresAt(expiredAt);
            bookingRepository.save(pendingVerification);

            List<RoomNightLock> locks = roomNightLockRepository.findByBookingId(held.getId());
            for (RoomNightLock lock : locks) {
                lock.setExpiresAt(expiredAt);
            }
            roomNightLockRepository.saveAll(locks);

            bookingHoldExpiryScheduler.sweepExpiredBookingHolds();

            Booking afterSweep = bookingRepository.findById(held.getId()).orElseThrow();
            assertThat(afterSweep.getStatus()).isEqualTo("Chờ xác nhận thanh toán");
            List<RoomNightLock> locksAfterSweep = roomNightLockRepository.findByBookingId(held.getId());
            assertThat(locksAfterSweep).isNotEmpty();
            assertThat(locksAfterSweep).allSatisfy(lock -> {
                assertThat(lock.getLockType()).isEqualTo("HOLD");
                assertThat(lock.getExpiresAt()).isAfter(Instant.now().plus(23, ChronoUnit.HOURS));
            });

            User userAfterExpiry = userRepository.findById(testUserId).orElseThrow();
            assertThat(userAfterExpiry.getHoldExpiredCount24h()).isZero();
            assertThat(userAfterExpiry.getHoldBannedUntil()).isNull();
            assertThat(userAfterExpiry.getTrustScore()).isEqualTo(40);
        } finally {
            userRepository.deleteById(testUserId);
            trustScoreService.invalidateCache(testUserId);
            mongoTemplate.remove(Query.query(Criteria.where("userId").is(testUserId)), HoldAttempt.class);
        }
    }
}
