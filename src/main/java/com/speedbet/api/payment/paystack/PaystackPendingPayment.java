package com.speedbet.api.payment.paystack;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A Paystack Ghana MoMo deposit (v283), saved BEFORE the /charge
 * call so the reference survives a timeout (unknown = wait, never
 * re-charge). Amount is the requested cedis amount; the wallet is
 * credited the full amount (house absorbs the provider fee).
 * Status is a plain string (PENDING, SUCCESS, FAILED), deliberately
 * NOT a Java enum. New table via ddl-auto=update, no manual SQL.
 */
@Entity
@Table(name = "paystack_pending_payments")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class PaystackPendingPayment {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** Our DEP_ reference — unique, embeds the userId. */
    @Column(name = "reference", nullable = false, unique = true, length = 64)
    private String reference;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Requested amount, cedis. Credited in full on success. */
    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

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

    /** Provider data.status last seen (pay_offline, send_otp, ...). */
    @Column(name = "provider_status", length = 80)
    private String providerStatus;

    /** Provider display_text for the prompt / OTP step. */
    @Column(name = "display_text", length = 500)
    private String displayText;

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
