package com.hotel.backend.repositories;

import com.hotel.backend.models.Booking;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface BookingRepository extends MongoRepository<Booking, String> {
    List<Booking> findAllByOrderByCreatedAtDesc();
    List<Booking> findByUserIdOrUsername(String userId, String username);
    List<Booking> findByCccd(String cccd);

    List<Booking> findByRoomIdAndStatusIn(String roomId, Collection<String> statuses);
    List<Booking> findByStatusAndHoldExpiresAtBefore(String status, Instant now);
    Optional<Booking> findByIdempotencyKey(String idempotencyKey);
}
