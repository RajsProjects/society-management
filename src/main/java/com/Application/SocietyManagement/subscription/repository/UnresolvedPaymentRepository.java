package com.Application.SocietyManagement.subscription.repository;

import com.Application.SocietyManagement.subscription.entity.UnresolvedPayment;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Optional;

public interface UnresolvedPaymentRepository extends MongoRepository<UnresolvedPayment, String> {
    Optional<UnresolvedPayment> findByRazorpayOrderIdAndRazorpayPaymentId(
            String razorpayOrderId, String razorpayPaymentId);
}
