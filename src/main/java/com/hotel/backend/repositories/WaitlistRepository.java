package com.hotel.backend.repositories;

import com.hotel.backend.models.WaitlistEntry;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

@Repository
public interface WaitlistRepository extends MongoRepository<WaitlistEntry, String> {
    List<WaitlistEntry> findByUserIdOrderByCreatedAtDesc(String userId);

    List<WaitlistEntry> findByRoomIdAndStatusOrderByCreatedAtAsc(String roomId, String status);

    List<WaitlistEntry> findByRoomIdAndStatusIn(String roomId, Collection<String> statuses);

    List<WaitlistEntry> findByStatusAndPriorityExpiresAtBefore(String status, Instant now);
}
