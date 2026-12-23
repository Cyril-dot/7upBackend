package com.speedbet.api.payment.onewallet;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A One Wallet deposit (v279), saved BEFORE the provider call so the
 * reference + Idempotency-Key survive a timeout (unknown = wait,
 * never re-charge). Amount is the requested major amount; totals are
 * the provider response figures in minor units (fee on top).
 * Status is a plain string (PENDING, SUCCESS, FAILED), deliberately
 * NOT a Java enum. New table via ddl-auto=update, no manual SQL.
 */
@Entity
@Table(name = "onewallet_pending_payments")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class OneWalletPendingPayment {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** Our DEP_ reference — unique, embeds the userId. */
    @Column(name = "reference", nullable = false, unique = true, length = 64)
    private String reference;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Requested amount, major units (cedis / naira). */
    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(name = "currency", nullable = false, length = 10)
    @Builder.Default
    private String currency = "GHS";

    /** mobile_money | bank_transfer | card. */
    @Column(name = "method", length = 30)
    private String method;

    /** MTN | TELECEL | AIRTELTIGO (Ghana only). */
    @Column(name = "network", length = 20)
    private String network;

    @Column(name = "phone_number", length = 20)
    private String phoneNumber;

    @Column(name = "customer_email", length = 200)
    private String customerEmail;

    /** Provider payment intent id (pi_...), once known. */
    @Column(name = "intent_id", length = 80)
    private String intentId;

    /** Idempotency-Key UUID sent on create — replay-safe. */
    @Column(name = "idempotency_key", length = 64)
    private String idempotencyKey;

    /** Provider total incl fee, minor units (response figure). */
    @Column(name = "total_minor")
    private Long totalMinor;

    /** Provider merchant_amount, minor units — the exact credit. */
    @Column(name = "merchant_minor")
    private Long merchantMinor;

    /** Provider fee_charged_to_customer, minor units. */
    @Column(name = "fee_minor")
    private Long feeMinor;

    @Column(name = "provider_status", length = 80)
    private String providerStatus;

    @Column(name = "next_action_type", length = 40)
    private String nextActionType;

    /** Credential source used at init: branch or platform. */
    @Column(name = "credential_source", length = 20)
    private String credentialSource;

    /** test or live, from the key prefix used at init. */
    @Column(name = "mode", length = 10)
    private String mode;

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
