package com.speedbet.api.payment.zentpay;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ZentPayPendingPaymentRepository
        extends JpaRepository<ZentPayPendingPayment, UUID> {

    Optional<ZentPayPendingPayment> findByReference(String reference);

    List<ZentPayPendingPayment> findByStatusAndCreatedAtAfterOrderByCreatedAtAsc(
            String status, Instant after);
}
