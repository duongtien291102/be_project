package com.hotel.backend.repositories;

import com.hotel.backend.models.Transaction;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface TransactionRepository extends MongoRepository<Transaction, String> {
    List<Transaction> findAllByOrderByCreatedAtInstantDesc();
    Page<Transaction> findAllByOrderByCreatedAtInstantDesc(Pageable pageable);
    List<Transaction> findByYear(Integer year);
    List<Transaction> findByBookingId(String bookingId);
}
