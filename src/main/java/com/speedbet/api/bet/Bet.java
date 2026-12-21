package com.speedbet.api.bet;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "bets")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class Bet {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(nullable = false, precision = 19, scale = 4)
    private BigDecimal stake;

    // Resolved from user's country at bet placement time in BetService
    @Builder.Default
    @Column(nullable = false)
    private String currency = "GHS";

    @Column(name = "total_odds", precision = 12, scale = 4)
    private BigDecimal totalOdds;

    @Column(name = "potential_return", precision = 19, scale = 4)
    private BigDecimal potentialReturn;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    @Builder.Default
    private BetStatus status = BetStatus.PENDING;

    @Builder.Default
    @Column(name = "win_seen")
    private boolean winSeen = false;

    @Builder.Default
    @Column(name = "placed_at", updatable = false)
    private Instant placedAt = Instant.now();

    @Column(name = "settled_at")
    private Instant settledAt;

    @Column(name = "booking_code_used_id")
    private UUID bookingCodeUsedId;

    /**
     * Server-generated shareable ticket code for THIS bet (GB + 8 unambiguous
     * chars, e.g. GB7KQ2X9M4). Set on every placed bet, all roles — replaces
     * the frontend's locally invented GB+random code, which was never stored
     * server-side and could not be quoted to support or re-found. Unique.
     */
    @Column(name = "booking_code", unique = true, length = 12)
    private String bookingCode;

    /**
     * v245: client-generated idempotency key (one per slip placement). A retried
     * Place Bet (double tap / timeout retry / network replay) replays the SAME
     * key, and BetService returns the existing bet instead of staking twice.
     * Nullable — bets placed before v245 have none. Unique per row.
     */
    @Column(name = "idempotency_key", length = 64, unique = true)
    private String idempotencyKey;

    // ── Cashout fields ────────────────────────────────────────────────────

    /** Amount credited to the wallet when this bet was cashed out. Null if not cashed out. */
    @Column(name = "cashed_out_amount", precision = 19, scale = 4)
    private BigDecimal cashedOutAmount;

    /**
     * "FULL" — bet closed entirely via cashout.
     * "PARTIAL" — a portion was cashed out; bet continued at reduced stake.
     * Null if the bet was never cashed out.
     */
    @Column(name = "cashout_type", length = 10)
    private String cashoutType;

    // ── Quarantine (v272) ─────────────────────────────────────────────────
    // A bet whose stake/odds/payout are absurd (corrupt row) is parked
    // here instead of being paid or retried forever by scheduled
    // settlement. Status is preserved, no money moves, and the reason
    // stays on the record for the owner's later decision. Columns are
    // added by ddl-auto=update on deploy — no manual SQL. Existing rows
    // read back quarantined=false (column default) / null (treated as
    // false everywhere via isQuarantined()).

    @Builder.Default
    @Column(name = "quarantined", columnDefinition = "boolean default false")
    private Boolean quarantined = false;

    @Column(name = "quarantine_reason", length = 500)
    private String quarantineReason;

    @Column(name = "quarantined_at")
    private Instant quarantinedAt;

    /** Null-safe: rows written before v272 may carry quarantined=null. */
    public boolean isQuarantined() {
        return Boolean.TRUE.equals(quarantined);
    }

    // ── Selections ────────────────────────────────────────────────────────

    @OneToMany(mappedBy = "bet", cascade = CascadeType.ALL, fetch = FetchType.EAGER)
    @Builder.Default
    private List<BetSelection> selections = new ArrayList<>();
}