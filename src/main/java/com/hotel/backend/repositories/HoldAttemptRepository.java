package com.hotel.backend.repositories;

import com.hotel.backend.models.HoldAttempt;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

@Repository
public interface HoldAttemptRepository extends MongoRepository<HoldAttempt, String> {
    long countByUserIdAndCreatedAtAfter(String userId, Instant since);

    long countByIpAddressAndCreatedAtAfter(String ipAddress, Instant since);

    List<HoldAttempt> findByUserIdOrderByCreatedAtDesc(String userId);
}
