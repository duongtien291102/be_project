package com.hotel.backend.repositories;

import com.hotel.backend.models.RoomNightLock;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

@Repository
public interface RoomNightLockRepository extends MongoRepository<RoomNightLock, String> {
    @Query("{ 'stayDate': { '$gte': ?0, '$lt': ?1 } }")
    List<RoomNightLock> findByStayDateGreaterThanEqualAndStayDateLessThan(String checkIn, String checkOut);

    @Query("{ 'roomId': ?0, 'stayDate': { '$gte': ?1, '$lt': ?2 } }")
    List<RoomNightLock> findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan(String roomId, String from, String to);

    List<RoomNightLock> findByRoomIdAndStayDateGreaterThanEqualOrderByStayDateAsc(String roomId, String fromDate);

    List<RoomNightLock> findByBookingId(String bookingId);

    void deleteByBookingId(String bookingId);

    void deleteByBookingIdAndStayDateGreaterThanEqual(String bookingId, String fromDate);

    List<RoomNightLock> findByLockTypeAndExpiresAtBefore(String lockType, Instant now);

    boolean existsByBookingId(String bookingId);
}
