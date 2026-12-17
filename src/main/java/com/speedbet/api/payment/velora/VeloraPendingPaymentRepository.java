package com.speedbet.api.payment.velora;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface VeloraPendingPaymentRepository extends JpaRepository<VeloraPendingPayment, UUID> {

    Optional<VeloraPendingPayment> findByReference(String reference);

    /** Background reconciliation: still-pending orders inside the window, oldest first. */
    List<VeloraPendingPayment> findByStatusAndCreatedAtAfterOrderByCreatedAtAsc(String status, Instant after);
}
