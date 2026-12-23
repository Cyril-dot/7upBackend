package com.speedbet.api.payment.onewallet;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OneWalletPendingPaymentRepository extends JpaRepository<OneWalletPendingPayment, UUID> {

    Optional<OneWalletPendingPayment> findByReference(String reference);

    Optional<OneWalletPendingPayment> findByIntentId(String intentId);

    List<OneWalletPendingPayment> findByStatusAndCreatedAtAfterOrderByCreatedAtAsc(String status, Instant after);
}
