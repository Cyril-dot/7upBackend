package com.speedbet.api.payment.megapay;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A MegaPay collection order, saved BEFORE the create-payment call.
 * The row carries the customer, expected amount (cedis and pesewas),
 * channel, browser callback and the credential source/mode used, so a
 * timeout can always be reconciled by retrying the SAME reference and
 * Idempotency-Key or by verifying the saved MegaPay payment id — never
 * by creating a second payment for the same order.
 *
 * The row is also the match target for crediting: a webhook/status
 * check only credits when the authenticated GET /payments/:id result
 * matches this saved reference, exact pesewas amount, GHS currency and
 * key mode. Status is a plain string (PENDING, SUCCESS, FAILED),
 * deliberately NOT a Java enum. New table, so ddl-auto=update creates
 * it on deploy with no SQL.
 */
@Entity
@Table(name = "megapay_pending_payments")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class MegaPayPendingPayment {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** Our DEP_ reference — globally unique, embeds the userId, max 64. */
    @Column(name = "reference", nullable = false, unique = true, length = 64)
    private String reference;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Expected deposit amount in GHS (what the wallet is credited). */
    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    /** Expected amount in pesewas, exactly as sent to MegaPay. */
    @Column(name = "amount_pesewas", nullable = false)
    private Long amountPesewas;

    @Column(name = "currency", nullable = false, length = 10)
    @Builder.Default
    private String currency = "GHS";

    @Column(name = "phone_number", length = 20)
    private String phoneNumber;

    /** MTN, TELECEL or AT (MegaPay channel names). */
    @Column(name = "channel", length = 20)
    private String channel;

    @Column(name = "customer_name", length = 120)
    private String customerName;

    @Column(name = "customer_email", length = 200)
    private String customerEmail;

    /** MegaPay payment id (txn_...), saved as soon as MegaPay returns it. */
    @Column(name = "payment_id", length = 120)
    private String paymentId;

    /** Hosted checkout URL for the otp_required stage, when returned. */
    @Column(name = "checkout_url", length = 1000)
    private String checkoutUrl;

    /** Last MegaPay stage: awaiting_authorization / otp_required. */
    @Column(name = "stage", length = 50)
    private String stage;

    /** Last MegaPay payment status seen (initiated/pending/...). */
    @Column(name = "provider_status", length = 50)
    private String providerStatus;

    /** Whether MegaPay last said this payment can be cancelled. */
    @Column(name = "can_cancel")
    private Boolean canCancel;

    /** Credential source used at create: branch, platform or env. */
    @Column(name = "credential_source", length = 20)
    private String credentialSource;

    /** TEST or LIVE, from the secret prefix used at create. */
    @Column(name = "key_mode", length = 10)
    private String keyMode;

    /** Browser return sent as callback_url, kept for exact retries. */
    @Column(name = "callback_url", length = 500)
    private String callbackUrl;

    /** PENDING, SUCCESS or FAILED. */
    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private String status = "PENDING";

    /** Provider failure reason, when create/verify said failed. */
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
