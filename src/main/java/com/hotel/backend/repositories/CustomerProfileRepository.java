package com.hotel.backend.repositories;

import com.hotel.backend.models.CustomerProfile;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface CustomerProfileRepository extends MongoRepository<CustomerProfile, String> {
    Optional<CustomerProfile> findByUserId(String userId);
    List<CustomerProfile> findAllByCccd(String cccd);
    List<CustomerProfile> findAllByNormalizedPhone(String normalizedPhone);
    List<CustomerProfile> findAllByEmailIgnoreCase(String email);
}
