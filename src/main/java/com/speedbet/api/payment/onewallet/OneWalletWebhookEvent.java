package com.speedbet.api.payment.onewallet;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * One processed One Wallet webhook delivery (v279) — the event id
 * is unique, so a redelivery dedupes instead of re-acting.
 * New table via ddl-auto=update, no manual SQL.
 */
@Entity
@Table(name = "onewallet_webhook_events")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class OneWalletWebhookEvent {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "event_id", nullable = false, unique = true, length = 120)
    private String eventId;

    @Column(name = "event_type", length = 80)
    private String eventType;

    @Column(name = "created_at", updatable = false, nullable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();
}
