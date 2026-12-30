package com.speedbet.api.payment.kevpay;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A kevPay Ghana MoMo deposit (v289), saved BEFORE the create-intent
 * call so the reference and the Idempotency-Key survive a timeout
 * (unknown = wait, never re-charge). Amount is the requested cedis
 * amount; the wallet is credited the full requested amount — the
 * customer fee rides on top (totalAmount = amount + feeAmount,
 * both from the create response's pesewas figures). The provider
 * intent id (pi_...) and the client secret live server-side only:
 * the client secret is stored encrypted (GatewaySecretCrypto, same
 * envelope as gateway secrets) and is never sent to the browser in
 * any shape. Status is a plain string (PENDING, SUCCESS, FAILED),
 * deliberately NOT a Java enum. New table via ddl-auto=update, no
 * manual SQL.
 */
@Entity
@Table(name = "kevpay_pending_payments")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class KevPayPendingPayment {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** Our DEP_ reference — unique, embeds the userId, sent as the
     *  intent reference. */
    @Column(name = "reference", nullable = false, unique = true, length = 64)
    private String reference;

    /** kevPay intent id (pi_...) from the create response. */
    @Column(name = "provider_intent_id", length = 128)
    private String providerIntentId;

    /** Client secret (cs_...), encrypted at rest, server-only. */
    @Column(name = "client_secret_encrypted", length = 1000)
    private String clientSecretEncrypted;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Requested amount, cedis. Credited in full on success. */
    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    /** Grossed total the customer pays (requested + customer fee), cedis. */
    @Column(name = "total_amount", precision = 19, scale = 2)
    private BigDecimal totalAmount;

    /** Customer fee on top of the requested amount, cedis. */
    @Column(name = "fee_amount", precision = 19, scale = 2)
    private BigDecimal feeAmount;

    @Column(name = "currency", nullable = false, length = 10)
    @Builder.Default
    private String currency = "GHS";

    /** MTN | TELECEL | AIRTELTIGO. */
    @Column(name = "network", length = 20)
    private String network;

    /** MoMo number in provider form 0XXXXXXXXX. */
    @Column(name = "phone_number", length = 20)
    private String phoneNumber;

    @Column(name = "customer_email", length = 200)
    private String customerEmail;

    /** Registered account name from prepare (may be null). */
    @Column(name = "account_name", length = 200)
    private String accountName;

    /** Idempotency-Key (UUID) for the create-intent call. */
    @Column(name = "idempotency_key", length = 64)
    private String idempotencyKey;

    /** Provider status last seen (created, requires_action,
     *  processing, succeeded, failed, unknown). */
    @Column(name = "provider_status", length = 80)
    private String providerStatus;

    /** Credential source used at init: branch or platform. */
    @Column(name = "credential_source", length = 20)
    private String credentialSource;

    /** API host used at init, so mid-payment polls/webhook re-queries
     *  hit the same host even if the panel value changes. */
    @Column(name = "api_url", length = 300)
    private String apiUrl;

    /** Last webhook event id processed to a terminal outcome (dedupe). */
    @Column(name = "webhook_event_id", length = 128)
    private String webhookEventId;

    /** Last webhook sequence processed (lower sequences discarded). */
    @Column(name = "webhook_sequence")
    private Long webhookSequence;

    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private String status = "PENDING";

    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    @Column(name = "credited_at")
    private Instant creditedAt;

    @Column(name = "created_at", updatable = false, nullable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    @Builder.Default
    private Instant updatedAt = Instant.now();
}
