package com.speedbet.api.payment.onewallet;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface OneWalletWebhookEventRepository extends JpaRepository<OneWalletWebhookEvent, UUID> {

    Optional<OneWalletWebhookEvent> findByEventId(String eventId);
}
