package com.hotel.backend.repositories;

import com.hotel.backend.models.BookingSaga;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface BookingSagaRepository extends MongoRepository<BookingSaga, String> {
    List<BookingSaga> findTop100ByOrderByCreatedAtDesc();

    List<BookingSaga> findByBookingIdOrderByCreatedAtDesc(String bookingId);

    Optional<BookingSaga> findByIdempotencyKey(String idempotencyKey);
}
