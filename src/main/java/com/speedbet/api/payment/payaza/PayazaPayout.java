package com.speedbet.api.payment.payaza;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * One SA-initiated Payaza mobile_money payout (v276): the super
 * admin withdraws from the SA Payout tab to a number + amount of
 * their choosing. This is NOT user-withdrawal automation — general
 * withdrawals stay on the manual queue untouched. The reference is
 * unique per payout; accepted (09) means queued, not delivered —
 * success is NIP_SUCCESS / ESCROW_SUCCESS, failure surfaces the
 * provider reason verbatim in the SA history. Plain-string status
 * (QUEUED, SUCCESS, FAILED, UNKNOWN). New table via ddl-auto.
 */
@Entity
@Table(name = "payaza_payouts")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class PayazaPayout {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** The super admin who initiated this payout. */
    @Column(name = "super_admin_id", nullable = false)
    private UUID superAdminId;

    /** Unique transaction_reference sent to Payaza (>= 10 chars). */
    @Column(name = "reference", nullable = false, unique = true, length = 64)
    private String reference;

    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    /** 233… 12 digits, no plus. */
    @Column(name = "account_number", length = 20)
    private String accountNumber;

    /** Resolved by name enquiry before the transfer. */
    @Column(name = "account_name", length = 150)
    private String accountName;

    @Column(name = "network", length = 20)
    private String network;

    @Column(name = "bank_code", length = 30)
    private String bankCode;

    @Column(name = "provider_status", length = 80)
    private String providerStatus;

    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private String status = "QUEUED";

    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    @Column(name = "credential_source", length = 20)
    private String credentialSource;

    @Column(name = "tenant", length = 10)
    private String tenant;

    @Column(name = "created_at", updatable = false, nullable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    @Builder.Default
    private Instant updatedAt = Instant.now();
}
