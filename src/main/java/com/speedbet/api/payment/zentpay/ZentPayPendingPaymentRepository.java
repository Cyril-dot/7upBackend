package com.speedbet.api.payment.zentpay;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ZentPayPendingPaymentRepository
        extends JpaRepository<ZentPayPendingPayment, UUID> {

    Optional<ZentPayPendingPayment> findByReference(String reference);

    Optional<ZentPayPendingPayment> findByProviderReference(String providerReference);

    /** Webhook match: our DEP_ reference OR ZentPay's own (v286). */
    Optional<ZentPayPendingPayment> findByReferenceOrProviderReference(
            String reference, String providerReference);

    List<ZentPayPendingPayment> findByStatusAndCreatedAtAfterOrderByCreatedAtAsc(
            String status, Instant after);
}
