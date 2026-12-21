package com.speedbet.api.bet;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface BetRepository extends JpaRepository<Bet, UUID> {

    boolean existsByBookingCode(String bookingCode);

    /**
     * v245: idempotency lookup — the bet a user already placed with this key,
     * if any. Used to return the existing bet on a retried Place Bet instead
     * of staking (and debiting) twice.
     */
    Optional<Bet> findByUserIdAndIdempotencyKey(UUID userId, String idempotencyKey);

    Page<Bet> findByUserIdOrderByPlacedAtDesc(UUID userId, Pageable pageable);

    Page<Bet> findByStatus(BetStatus status, Pageable pageable);

    List<Bet> findByUserIdAndStatus(UUID userId, BetStatus status);

    @Query("SELECT b FROM Bet b WHERE b.userId = :userId AND b.status = 'WON' AND b.winSeen = false "
            + "AND COALESCE(b.quarantined, false) = false")
    List<Bet> findUnseenWins(UUID userId);

    // v272: quarantined bets are out of every settlement queue for good
    // (COALESCE: pre-v272 rows may have quarantined=null, still settle).
    @Query("SELECT b FROM Bet b JOIN b.selections s WHERE s.matchId = :matchId AND b.status = 'PENDING' "
            + "AND COALESCE(b.quarantined, false) = false")
    List<Bet> findPendingByMatchId(UUID matchId);

    @Query("SELECT b FROM Bet b WHERE b.status = 'PENDING' "
            + "AND COALESCE(b.quarantined, false) = false ORDER BY b.placedAt ASC")
    Page<Bet> findPendingNotQuarantined(Pageable pageable);

    /**
     * v272 quarantine sweep: not-yet-quarantined PENDING/WON bets whose
     * stored stake, total odds or potential return are beyond any sane
     * bound (per-currency stake caps mirror BetService). Runs on a
     * schedule after deploy so the existing corrupt bet is parked with
     * no manual SQL; the quarantined flag makes it a one-time pass.
     */
    @Query("SELECT b FROM Bet b WHERE COALESCE(b.quarantined, false) = false "
            + "AND b.status IN ('PENDING', 'WON') AND ("
            + "(b.currency = 'NGN' AND b.stake > :maxStakeNgn) "
            + "OR (COALESCE(b.currency, 'GHS') <> 'NGN' AND b.stake > :maxStakeGhs) "
            + "OR b.totalOdds > :maxTotalOdds OR b.totalOdds <= 0 "
            + "OR b.potentialReturn > :maxPotentialReturn) "
            + "ORDER BY b.placedAt ASC")
    Page<Bet> findAbsurdUnquarantined(@Param("maxStakeGhs") java.math.BigDecimal maxStakeGhs,
                                      @Param("maxStakeNgn") java.math.BigDecimal maxStakeNgn,
                                      @Param("maxTotalOdds") java.math.BigDecimal maxTotalOdds,
                                      @Param("maxPotentialReturn") java.math.BigDecimal maxPotentialReturn,
                                      Pageable pageable);

    /**
     * Returns true if any bet touching this match still has an unsettled status.
     * Used by the post-settlement delete sweep before removing a FINISHED match.
     *
     * The query joins through BetSelection (which holds the matchId) because
     * Bet itself doesn't carry a direct matchId column — selections do.
     * Statuses checked: PENDING (placed, not yet graded).
     * If your BetStatus enum uses additional unsettled values (e.g. OPEN,
     * ACTIVE) add them to the call-site list in AdminMatchScheduleService.
     */
    @Query("SELECT COUNT(b) > 0 FROM Bet b JOIN b.selections s " +
           "WHERE s.matchId = :matchId AND b.status IN :statuses")
    boolean existsByMatchIdAndStatusIn(
            @Param("matchId")  UUID matchId,
            @Param("statuses") Collection<String> statuses);
}