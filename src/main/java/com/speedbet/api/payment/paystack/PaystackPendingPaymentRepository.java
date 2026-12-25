package com.speedbet.api.payment.paystack;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaystackPendingPaymentRepository
        extends JpaRepository<PaystackPendingPayment, UUID> {

    Optional<PaystackPendingPayment> findByReference(String reference);

    List<PaystackPendingPayment> findByStatusAndCreatedAtAfterOrderByCreatedAtAsc(
            String status, Instant after);
}
