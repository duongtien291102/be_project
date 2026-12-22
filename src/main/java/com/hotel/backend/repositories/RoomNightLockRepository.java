package com.hotel.backend.repositories;

import com.hotel.backend.models.RoomNightLock;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

@Repository
public interface RoomNightLockRepository extends MongoRepository<RoomNightLock, String> {
    @Query("{ 'stayDate': { '$gte': ?0, '$lt': ?1 } }")
    List<RoomNightLock> findByStayDateGreaterThanEqualAndStayDateLessThan(String checkIn, String checkOut);

    @Query("{ 'roomId': ?0, 'stayDate': { '$gte': ?1, '$lt': ?2 } }")
    List<RoomNightLock> findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan(String roomId, String from, String to);

    List<RoomNightLock> findByBookingId(String bookingId);

    void deleteByBookingId(String bookingId);

    void deleteByBookingIdAndRoomId(String bookingId, String roomId);

    void deleteByBookingIdAndRoomIdAndStayDateIn(String bookingId, String roomId, Collection<String> stayDates);

    void deleteByBookingIdAndStayDateGreaterThanEqual(String bookingId, String fromDate);

    List<RoomNightLock> findByLockTypeAndExpiresAtBefore(String lockType, Instant now);

    long countByLockTypeAndExpiresAtAfter(String lockType, Instant now);

    long countByLockTypeAndUserIdAndExpiresAtAfter(String lockType, String userId, Instant now);

    long countByLockTypeAndClientIpAndExpiresAtAfter(String lockType, String clientIp, Instant now);

    boolean existsByBookingId(String bookingId);
}
