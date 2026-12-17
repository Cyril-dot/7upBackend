package com.speedbet.api.payment.velora;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A Velora collection order, saved BEFORE initialize is called (the
 * Velora docs require it: customer, expected amount and a globally
 * unique reference on record first, so a timeout can always be
 * reconciled by verifying the ORIGINAL reference — never by creating
 * a second charge).
 *
 * The row is also the match target for crediting: a verify/callback
 * only credits when its reference, exact gross amount and GHS currency
 * match this saved order. Status is a plain string (PENDING, SUCCESS,
 * FAILED), deliberately NOT a Java enum — same lesson as the gateway
 * columns: a new value must never be blocked by a DB check constraint.
 * New table, so ddl-auto=update creates it on deploy with no SQL.
 */
@Entity
@Table(name = "velora_pending_payments")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class VeloraPendingPayment {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** Our DEP_ reference — globally unique, embeds the userId. */
    @Column(name = "reference", nullable = false, unique = true, length = 80)
    private String reference;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Expected gross amount in GHS (what the wallet is credited). */
    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(name = "currency", nullable = false, length = 10)
    @Builder.Default
    private String currency = "GHS";

    @Column(name = "phone_number", length = 20)
    private String phoneNumber;

    @Column(name = "customer_name", length = 120)
    private String customerName;

    /** PENDING, SUCCESS or FAILED. */
    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private String status = "PENDING";

    /** The exact hosted-checkout URL Velora returned, when it did. */
    @Column(name = "checkout_url", length = 1000)
    private String checkoutUrl;

    /** Provider failure reason, when initialize/verify said failed. */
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
