package com.speedbet.api.payment.kevpay;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface KevPayPendingPaymentRepository
        extends JpaRepository<KevPayPendingPayment, UUID> {

    Optional<KevPayPendingPayment> findByReference(String reference);

    Optional<KevPayPendingPayment> findByProviderIntentId(String providerIntentId);

    /** Webhook match: our DEP_ reference OR kevPay's intent id. */
    Optional<KevPayPendingPayment> findByReferenceOrProviderIntentId(
            String reference, String providerIntentId);

    List<KevPayPendingPayment> findByStatusAndCreatedAtAfterOrderByCreatedAtAsc(
            String status, Instant after);
}
