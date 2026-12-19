package com.speedbet.api.payment.megapay;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MegaPayPendingPaymentRepository extends JpaRepository<MegaPayPendingPayment, UUID> {

    Optional<MegaPayPendingPayment> findByReference(String reference);

    Optional<MegaPayPendingPayment> findByPaymentId(String paymentId);

    /** Background reconciliation: still-pending orders inside the window, oldest first. */
    List<MegaPayPendingPayment> findByStatusAndCreatedAtAfterOrderByCreatedAtAsc(String status, Instant after);
}
