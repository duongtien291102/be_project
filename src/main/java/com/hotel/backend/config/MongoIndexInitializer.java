package com.hotel.backend.config;

import com.hotel.backend.models.Booking;
import com.hotel.backend.models.CustomerProfile;
import com.hotel.backend.models.HoldAttempt;
import com.hotel.backend.models.RefundRequest;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.models.WaitlistEntry;
import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.services.CustomerCrmService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.IndexOperations;
import org.springframework.data.mongodb.core.index.PartialIndexFilter;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Slf4j
@Component
@Order(20)
@RequiredArgsConstructor
public class MongoIndexInitializer implements CommandLineRunner {

    private static final long MAX_BACKFILL_NIGHTS = 3650L;

    private final MongoTemplate mongoTemplate;
    private final RoomNightLockRepository roomNightLockRepository;
    private final RoomAvailabilityService roomAvailabilityService;
    private final CustomerCrmService customerCrmService;

    @Override
    public void run(String... args) {
        ensureIndexes();
        mongoTemplate.updateMulti(Query.query(Criteria.where("version").isNull()),
                new org.springframework.data.mongodb.core.query.Update().set("version", 0L), RefundRequest.class);
        backfillActiveBookingLocks();
        roomAvailabilityService.recomputeAllTodayRoomStatuses(false);
        try {
            customerCrmService.syncAllFromUsersAndBookings();
            log.info("Synchronized customer_profiles from existing users and bookings.");
        } catch (Exception ex) {
            log.warn("Non-fatal error syncing customer_profiles on startup: {}", ex.getMessage());
        }
    }

    private void ensureIndexes() {
        IndexOperations indexOps = mongoTemplate.indexOps(RoomNightLock.class);

        indexOps.createIndex(new Index()
                .on("roomId", Sort.Direction.ASC)
                .on("stayDate", Sort.Direction.ASC)
                .named("uniq_room_stay_date")
                .unique());

        indexOps.createIndex(new Index()
                .on("bookingId", Sort.Direction.ASC)
                .named("idx_room_night_locks_booking_id"));

        indexOps.createIndex(new Index()
                .on("expiresAt", Sort.Direction.ASC)
                .named("idx_room_night_locks_expires_at"));

        indexOps.createIndex(new Index()
                .on("lockType", Sort.Direction.ASC)
                .on("userId", Sort.Direction.ASC)
                .on("expiresAt", Sort.Direction.ASC)
                .named("idx_room_night_locks_user_hold"));

        indexOps.createIndex(new Index()
                .on("lockType", Sort.Direction.ASC)
                .on("clientIp", Sort.Direction.ASC)
                .on("expiresAt", Sort.Direction.ASC)
                .named("idx_room_night_locks_ip_hold"));

        IndexOperations attemptIndexOps = mongoTemplate.indexOps(HoldAttempt.class);
        attemptIndexOps.createIndex(new Index()
                .on("userId", Sort.Direction.ASC)
                .on("createdAt", Sort.Direction.DESC)
                .named("idx_hold_attempts_user_created"));
        attemptIndexOps.createIndex(new Index()
                .on("ipAddress", Sort.Direction.ASC)
                .on("createdAt", Sort.Direction.DESC)
                .named("idx_hold_attempts_ip_created"));

        IndexOperations waitlistIndexOps = mongoTemplate.indexOps(WaitlistEntry.class);
        waitlistIndexOps.createIndex(new Index()
                .on("roomId", Sort.Direction.ASC)
                .on("status", Sort.Direction.ASC)
                .on("createdAt", Sort.Direction.ASC)
                .named("idx_waitlist_room_status_created"));
        waitlistIndexOps.createIndex(new Index()
                .on("status", Sort.Direction.ASC)
                .on("priorityExpiresAt", Sort.Direction.ASC)
                .named("idx_waitlist_status_priority_expiry"));

        IndexOperations bookingIndexOps = mongoTemplate.indexOps(Booking.class);
        bookingIndexOps.createIndex(new Index()
                .on("userId", Sort.Direction.ASC)
                .on("status", Sort.Direction.ASC)
                .named("idx_bookings_user_status"));
        bookingIndexOps.createIndex(new Index()
                .on("phone", Sort.Direction.ASC)
                .named("idx_bookings_phone"));
        bookingIndexOps.createIndex(new Index()
                .on("cccd", Sort.Direction.ASC)
                .named("idx_bookings_cccd"));

        IndexOperations customerIndexOps = mongoTemplate.indexOps(CustomerProfile.class);
        customerIndexOps.createIndex(new Index()
                .on("userId", Sort.Direction.ASC)
                .named("idx_customer_profiles_user_id"));
        customerIndexOps.createIndex(new Index()
                .on("cccd", Sort.Direction.ASC)
                .named("idx_customer_profiles_cccd"));
        customerIndexOps.createIndex(new Index()
                .on("normalizedPhone", Sort.Direction.ASC)
                .named("idx_customer_profiles_normalized_phone"));

        IndexOperations refundIndexOps = mongoTemplate.indexOps(RefundRequest.class);
        refundIndexOps.createIndex(new Index()
                .on("bookingId", Sort.Direction.ASC)
                .named("idx_refund_requests_booking_id"));
        refundIndexOps.createIndex(new Index()
                .on("status", Sort.Direction.ASC)
                .on("createdAt", Sort.Direction.DESC)
                .named("idx_refund_requests_status_created"));
        refundIndexOps.createIndex(new Index()
                .on("userId", Sort.Direction.ASC)
                .named("idx_refund_requests_user_id"));

        IndexOperations txIndexOps = mongoTemplate.indexOps(Transaction.class);
        txIndexOps.createIndex(new Index()
                .on("refundRequestId", Sort.Direction.ASC)
                .named("uniq_transactions_refund_request_id")
                .unique()
                .partial(PartialIndexFilter.of(Criteria.where("refundRequestId").gt(""))));

        log.info("Ensured MongoDB indexes on room_night_locks, hold_attempts, waitlist_entries, bookings, customer_profiles, refund_requests and transactions.");
    }

    private void backfillActiveBookingLocks() {
        Query activeQuery = Query.query(Criteria.where("status").in("Chờ check-in", "Đã check-in"));
        List<Booking> activeBookings = mongoTemplate.find(activeQuery, Booking.class);

        int backfilledBookings = 0;
        int insertedLocks = 0;

        for (Booking booking : activeBookings) {
            if (booking.getId() == null || booking.getId().isBlank()
                    || booking.getRoomId() == null || booking.getRoomId().isBlank()) {
                continue;
            }
            if (roomNightLockRepository.existsByBookingId(booking.getId())) {
                continue;
            }

            LocalDate checkIn = HotelDomainUtils.parseLocalDate(booking.getCheckIn());
            LocalDate checkOut = HotelDomainUtils.parseLocalDate(booking.getCheckOut());
            if (checkIn == null || checkOut == null || checkOut.isBefore(checkIn)) {
                log.warn("Skipping backfill for booking {} due to invalid dates: checkIn='{}', checkOut='{}'",
                        booking.getId(), booking.getCheckIn(), booking.getCheckOut());
                continue;
            }

            // Preserve legacy same-day check-in/check-out bookings as a single occupied night.
            LocalDate effectiveCheckOut = checkOut.isEqual(checkIn) ? checkIn.plusDays(1) : checkOut;
            long nights = ChronoUnit.DAYS.between(checkIn, effectiveCheckOut);
            if (nights <= 0 || nights > MAX_BACKFILL_NIGHTS) {
                log.warn("Skipping backfill for booking {} due to out-of-range nights ({}): checkIn='{}', checkOut='{}'",
                        booking.getId(), nights, booking.getCheckIn(), booking.getCheckOut());
                continue;
            }

            int locksForBooking = 0;
            for (LocalDate date = checkIn; date.isBefore(effectiveCheckOut); date = date.plusDays(1)) {
                String stayDate = date.toString();
                RoomNightLock lock = RoomNightLock.builder()
                        .roomId(booking.getRoomId())
                        .stayDate(stayDate)
                        .bookingId(booking.getId())
                        .sagaId(booking.getSagaId())
                        .lockType("CONFIRMED")
                        .expiresAt(null)
                        .createdAt(Instant.now())
                        .build();
                try {
                    roomNightLockRepository.save(lock);
                    locksForBooking++;
                    insertedLocks++;
                } catch (DuplicateKeyException ex) {
                    log.warn("Duplicate room-night lock skipped during backfill for booking {}, roomId={}, stayDate={}: {}",
                            booking.getId(), booking.getRoomId(), stayDate, ex.getMessage());
                }
            }

            if (locksForBooking > 0) {
                backfilledBookings++;
            }
        }

        log.info("Backfill completed for active bookings: scanned={}, backfilledBookings={}, insertedLocks={}",
                activeBookings.size(), backfilledBookings, insertedLocks);
    }
}
