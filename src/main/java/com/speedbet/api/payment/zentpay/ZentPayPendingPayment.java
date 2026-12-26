package com.speedbet.api.payment.zentpay;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A ZentPay Ghana MoMo deposit (v284), saved BEFORE the direct
 * charge call so the reference and the Idempotency-Key survive a
 * timeout (unknown = wait, never re-charge). Amount is the
 * requested cedis amount; the wallet is credited the full amount
 * (house absorbs the provider fee — verify fee/net_amount are
 * logged, never deducted). Status is a plain string (PENDING,
 * SUCCESS, FAILED), deliberately NOT a Java enum. New table via
 * ddl-auto=update, no manual SQL.
 */
@Entity
@Table(name = "zentpay_pending_payments")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class ZentPayPendingPayment {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** Our DEP_ reference — unique, embeds the userId. */
    @Column(name = "reference", nullable = false, unique = true, length = 64)
    private String reference;

    /**
     * ZentPay's own reference from the charge response
     * data.reference (v286, e.g. ZP_DIR_...) — verify-otp and
     * verify are addressed by THIS reference, not our DEP_ one
     * ("Transaction reference not found" when DEP_ was sent).
     * Null until captured; new column via ddl-auto=update.
     */
    @Column(name = "provider_reference", length = 128)
    private String providerReference;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Requested amount, cedis. Credited in full on success. */
    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(name = "currency", nullable = false, length = 10)
    @Builder.Default
    private String currency = "GHS";

    /** MTN | TELECEL | AIRTELTIGO (as picked; AT sent to provider). */
    @Column(name = "network", length = 20)
    private String network;

    /** MoMo number in provider form 0XXXXXXXXX. */
    @Column(name = "phone_number", length = 20)
    private String phoneNumber;

    @Column(name = "customer_email", length = 200)
    private String customerEmail;

    /** Idempotency-Key (UUID) for this charge attempt. */
    @Column(name = "idempotency_key", length = 64)
    private String idempotencyKey;

    /** Provider data.status last seen (PENDING, SUCCESS, FAILED). */
    @Column(name = "provider_status", length = 80)
    private String providerStatus;

    /** Provider ussd_fallback for the wait screen, when sent. */
    @Column(name = "ussd_fallback", length = 200)
    private String ussdFallback;

    /** Credential source used at init: branch or platform. */
    @Column(name = "credential_source", length = 20)
    private String credentialSource;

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
