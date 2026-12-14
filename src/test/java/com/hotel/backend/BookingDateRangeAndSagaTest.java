package com.hotel.backend;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.BookingConflictPayload;
import com.hotel.backend.dto.RoomAvailabilityDto;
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

        // Valid deposit amount succeeds once, extends HOLD by ~10 min (not CONFIRMED)
        com.hotel.backend.models.Transaction validTx = com.hotel.backend.models.Transaction.builder()
                .amount(1_200_000.0)
                .build();
        var result = bookingSagaOrchestrator.confirmCustomerQrPaymentSaga(created.getId(), validTx, customer);
        Booking updated = (Booking) result.get("booking");
        assertThat(updated.getStatus()).isEqualTo("Chờ xác nhận thanh toán");
        assertThat(updated.getHoldExtensionCount()).isEqualTo(1);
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
    void testAntiAbuseP1_ConcurrentHoldLimit_TrustGate_AndPenaltyBan() {
        saveTestRoom("TEST-RM-801", "Test Suite 801", "Suite", 2_000_000.0);
        saveTestRoom("TEST-RM-802", "Test Suite 802", "Suite", 2_000_000.0);

        String testUserId = "TEST-USER-P1-" + UUID.randomUUID().toString().substring(0, 8);
        User testUser = User.builder()
                .id(testUserId)
                .username(testUserId.toLowerCase())
                .password("encoded")
                .fullName("TEST P1 User")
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

            // 1. First VietQR HOLD (2 nights) succeeds; user trust is 40 (base 30 + email 10) -> max 4 held nights
            Booking first = bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-P1-1", "TEST-RM-801", "2027-08-10", "2027-08-12",
                            "TEST P1 Guest", 0.0, "VietQR"),
                    principal, false, null, false, "198.51.100.10", null);
            trackedBookingIds.add(first.getId());
            assertThat(first.getStatus()).isEqualTo("Đang giữ chỗ");

            // 2. Trying to hold 3 more nights (total 5 > 4) is rejected with CONCURRENT_LIMIT
            assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-P1-2", "TEST-RM-802", "2027-08-10", "2027-08-13",
                            "TEST P1 Guest", 0.0, "VietQR"),
                    principal, false, null, false, "198.51.100.10", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("giữ chỗ đồng thời tối đa");

            // 3. Record 1 expired hold penalty -> trust drops from 40 to 25 (< 40), blocking QR self-extension
            User after1 = trustScoreService.recordExpiredHoldPenalty(testUserId);
            assertThat(after1.getTrustScore()).isLessThan(40);

            assertThatThrownBy(() -> bookingSagaOrchestrator.confirmCustomerQrPaymentSaga(
                    first.getId(),
                    Transaction.builder().amount(first.getDepositAmount()).build(),
                    principal))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Điểm tin cậy tài khoản");

            // 4. Record 2 more expired holds (total 3 in 24h) -> user gets 30-min hold ban
            trustScoreService.recordExpiredHoldPenalty(testUserId);
            User after3 = trustScoreService.recordExpiredHoldPenalty(testUserId);
            assertThat(after3.getHoldExpiredCount24h()).isEqualTo(3);
            assertThat(after3.getHoldBannedUntil()).isAfter(Instant.now());

            // 5. Next hold attempt while banned is rejected and logged as BANNED
            assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-P1-3", "TEST-RM-802", "2027-08-20", "2027-08-21",
                            "TEST P1 Guest", 0.0, "VietQR"),
                    principal, false, null, false, "198.51.100.10", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("tạm hạn chế giữ phòng");

            List<HoldAttempt> attempts = holdAttemptRepository.findByUserIdOrderByCreatedAtDesc(testUserId);
            assertThat(attempts)
                    .extracting(HoldAttempt::getOutcome)
                    .contains("SUCCESS", "CONCURRENT_LIMIT", "BANNED");

            // 6. Verify 24h window reset: 2 expired holds 25h ago + 1 new expired hold -> count resets to 1, no ban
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
    void testPhase3P2_CircuitBreakerCritical_AndWaitlistPriorityHandoff() {
        saveTestRoom("TEST-RM-901", "Test Suite 901", "Suite", 2_000_000.0);
        saveTestRoom("TEST-RM-902", "Test Suite 902", "Suite", 2_100_000.0);

        UserPrincipal userA = buildTestCustomer("WL-A");
        UserPrincipal userB = buildTestCustomer("WL-B");
        UserPrincipal userC = buildTestCustomer("WL-C");

        try {
            // 1. Circuit Breaker CRITICAL blocks users with trust < 50
            holdCircuitBreakerService.setTestOverrideState(HoldCircuitBreakerService.CircuitState.CRITICAL);
            assertThatThrownBy(() -> bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-CB-1", "TEST-RM-901", "2027-09-10", "2027-09-12",
                            "TEST CB Guest", 0.0, "VietQR"),
                    userA, false, null, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("điểm tin cậy >= 50");
            holdCircuitBreakerService.setTestOverrideState(null);

            // 2. User A holds TEST-RM-901; User B registers Waitlist for same room & dates
            Booking heldByA = bookingSagaOrchestrator.createBookingWithSaga(
                    buildBookingRequest("TEST-BK-WL-A", "TEST-RM-901", "2027-09-10", "2027-09-12",
                            "TEST WL User A", 0.0, "VietQR"),
                    userA, false, null, false);
            trackedBookingIds.add(heldByA.getId());

            WaitlistEntry wlEntry = waitlistService.registerWaitlist(userB, "TEST-RM-901", "2027-09-10", "2027-09-12");
            assertThat(wlEntry.getStatus()).isEqualTo("WAITING");

            // 3. Force User A's hold to expire -> Scheduler expires hold & notifies User B
            Booking storedA = bookingRepository.findById(heldByA.getId()).orElseThrow();
            storedA.setHoldExpiresAt(Instant.now().minusSeconds(60));
            bookingRepository.save(storedA);
            bookingHoldExpiryScheduler.sweepExpiredBookingHolds();

            WaitlistEntry notifiedB = waitlistRepository.findById(wlEntry.getId()).orElseThrow();
            assertThat(notifiedB.getStatus()).isEqualTo("NOTIFIED");
            assertThat(notifiedB.getPriorityExpiresAt()).isAfter(Instant.now());

            // 4. User C (not prioritized) tries to book during User B's priority window -> 409 Conflict with alternatives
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

            // 5. User B (prioritized waiter) books successfully -> waitlist entry marked CONVERTED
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
}
