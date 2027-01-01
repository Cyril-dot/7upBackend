package com.speedbet.api.payment.instantpay;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * An InstantPay Ghana MoMo deposit (v295), saved BEFORE the
 * POST /api/payments call so the reference and the fresh
 * Idempotency-Key survive a timeout (unknown = wait, never
 * re-charge). Amount is the requested cedis amount; the wallet is
 * credited the FULL requested amount — the house absorbs the
 * provider commission (fee/net from the provider response are
 * stored/logged, never deducted). intentId + intentToken live
 * server-side only: the token is stored encrypted
 * (GatewaySecretCrypto, same envelope as gateway secrets) and is
 * never sent to the browser in any shape. Status is a plain
 * string (PENDING, SUCCESS, FAILED), deliberately NOT a Java
 * enum. New table via ddl-auto=update, no manual SQL.
 */
@Entity
@Table(name = "instantpay_pending_payments")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class InstantPayPendingPayment {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** Our DEP_ reference — unique, embeds the userId, sent as the
     *  payment reference. */
    @Column(name = "reference", nullable = false, unique = true, length = 64)
    private String reference;

    /** InstantPay intentId from the payment response (server-only). */
    @Column(name = "intent_id", length = 128)
    private String intentId;

    /** InstantPay intentToken, encrypted at rest, server-only. */
    @Column(name = "intent_token_encrypted", length = 1000)
    private String intentTokenEncrypted;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Requested amount, cedis. Credited in full on success. */
    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    /** Provider fee from the response, cedis (house absorbs it). */
    @Column(name = "fee_amount", precision = 19, scale = 2)
    private BigDecimal feeAmount;

    /** Provider net from the response, cedis. */
    @Column(name = "net_amount", precision = 19, scale = 2)
    private BigDecimal netAmount;

    @Column(name = "currency", nullable = false, length = 10)
    @Builder.Default
    private String currency = "GHS";

    /** MTN | TELECEL | AIRTELTIGO (as picked; label sent upstream). */
    @Column(name = "network", length = 20)
    private String network;

    /** MoMo number in provider form 0XXXXXXXXX. */
    @Column(name = "phone_number", length = 20)
    private String phoneNumber;

    /** Idempotency-Key (UUID), fresh for this attempt only. */
    @Column(name = "idempotency_key", length = 64)
    private String idempotencyKey;

    /** Provider status last seen (prompt_sent, otp_required,
     *  processing, succeeded, failed, unknown). */
    @Column(name = "provider_status", length = 80)
    private String providerStatus;

    /** Credential source used at init: branch or platform. */
    @Column(name = "credential_source", length = 20)
    private String credentialSource;

    /** Last webhook event processed (dedupe with the SUCCESS row +
     *  wallet providerRef guard). */
    @Column(name = "webhook_event", length = 80)
    private String webhookEvent;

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
