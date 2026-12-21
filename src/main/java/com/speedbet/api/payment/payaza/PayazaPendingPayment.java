package com.speedbet.api.payment.payaza;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A Payaza Ghana checkout deposit, saved BEFORE the customer is
 * redirected to the hosted Payment Page (v278). Credit rule:
 * server-to-server merchant-reference status query must say
 * Completed with the exact amount and GHS. Status is a plain
 * string (PENDING, SUCCESS, FAILED), deliberately NOT a Java
 * enum. network/bank_code stay null for checkout rows; set only
 * on pre-v278 push rows, which settle via legacy check-status.
 * Existing table, ddl-auto=update, no manual SQL.
 */
@Entity
@Table(name = "payaza_pending_payments")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class PayazaPendingPayment {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** Our DEP_ reference — unique, embeds the userId. */
    @Column(name = "reference", nullable = false, unique = true, length = 64)
    private String reference;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(name = "currency", nullable = false, length = 10)
    @Builder.Default
    private String currency = "GHS";

    /** 233… 12 digits, no plus — exactly as sent to Payaza. */
    @Column(name = "phone_number", length = 20)
    private String phoneNumber;

    /** Legacy push rows only; null for checkout. */
    @Column(name = "network", length = 20)
    private String network;

    /** Legacy push rows only; null for checkout. */
    @Column(name = "bank_code", length = 30)
    private String bankCode;

    @Column(name = "customer_name", length = 120)
    private String customerName;

    @Column(name = "customer_email", length = 200)
    private String customerEmail;

    @Column(name = "provider_status", length = 80)
    private String providerStatus;

    @Column(name = "response_code", length = 10)
    private String responseCode;

    /** Credential source used at init: branch or platform. */
    @Column(name = "credential_source", length = 20)
    private String credentialSource;

    /** test or live, from the bundle used at init. */
    @Column(name = "tenant", length = 10)
    private String tenant;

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
