package com.speedbet.api.payment.instantpay;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface InstantPayPendingPaymentRepository
        extends JpaRepository<InstantPayPendingPayment, UUID> {

    Optional<InstantPayPendingPayment> findByReference(String reference);

    Optional<InstantPayPendingPayment> findByIntentId(String intentId);

    /** Webhook match: our DEP_ reference OR InstantPay's intent_id. */
    Optional<InstantPayPendingPayment> findByReferenceOrIntentId(
            String reference, String intentId);

    List<InstantPayPendingPayment> findByStatusAndCreatedAtAfterOrderByCreatedAtAsc(
            String status, Instant after);
}
