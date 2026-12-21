package com.hotel.backend.repositories;

import com.hotel.backend.models.RefundRequest;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface RefundRequestRepository extends MongoRepository<RefundRequest, String> {
    List<RefundRequest> findAllByOrderByCreatedAtDesc();
    List<RefundRequest> findByBookingIdOrderByCreatedAtDesc(String bookingId);
    List<RefundRequest> findByUserIdOrderByCreatedAtDesc(String userId);
    List<RefundRequest> findByStatusOrderByCreatedAtDesc(String status);
    List<RefundRequest> findByStatusIn(Collection<String> statuses);
    long countByStatusIn(Collection<String> statuses);
}
