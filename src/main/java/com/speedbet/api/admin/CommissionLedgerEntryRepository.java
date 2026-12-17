package com.speedbet.api.admin;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface CommissionLedgerEntryRepository extends JpaRepository<CommissionLedgerEntry, UUID> {

    /**
     * All ledger entries for one admin since a given instant, oldest first.
     * Used as the raw input for daily/weekly/monthly bucketing in
     * AdminCommissionService — bucketing itself happens in Java, not SQL,
     * since week/month boundaries are easier to get right with java.time
     * than with database-specific date-trunc functions.
     */
    @Query("SELECT c FROM CommissionLedgerEntry c " +
           "WHERE c.adminId = :adminId AND c.createdAt >= :since " +
           "ORDER BY c.createdAt ASC")
    List<CommissionLedgerEntry> findByAdminIdSince(
            @Param("adminId") UUID adminId,
            @Param("since") Instant since);

    /**
     * v229: bulk counterpart of {@link #findByAdminIdSince} — all ledger
     * entries for a set of admins since a given instant, oldest first.
     * Same filter and ordering as the per-admin version, with IN instead
     * of =, so the commission /daily endpoint loads every admin's ledger
     * in ONE query instead of one per admin.
     */
    @Query("SELECT c FROM CommissionLedgerEntry c " +
           "WHERE c.adminId IN :adminIds AND c.createdAt >= :since " +
           "ORDER BY c.createdAt ASC")
    List<CommissionLedgerEntry> findByAdminIdsSince(
            @Param("adminIds") Collection<UUID> adminIds,
            @Param("since") Instant since);

    @Query("select c from CommissionLedgerEntry c " +
           "where c.adminId = :adminId and c.createdAt >= :from and c.createdAt < :to " +
           "and c.paidAt is null order by c.createdAt asc")
    List<CommissionLedgerEntry> findUnpaidByAdminIdBetween(
            @Param("adminId") UUID adminId,
            @Param("from") Instant from,
            @Param("to") Instant to);

    @Query("select c from CommissionLedgerEntry c where c.adminId = :adminId and c.paidAt is null order by c.createdAt asc")
    List<CommissionLedgerEntry> findUnpaidByAdminId(@Param("adminId") UUID adminId);

    /**
     * v266: bulk counterpart of {@link #findUnpaidByAdminId} — unpaid
     * entries for a SET of admins in ONE query. Settle-all used to run
     * findUnpaidByAdminId (plus a user lookup and a balance lookup) for
     * EVERY admin in the SA's branch, settling or not: ~3 queries per
     * admin inside one long SERIALIZABLE transaction, which kept
     * aborting as an SSI pivot under live traffic until the panel timed
     * out (17 Dec 2026). Callers must not pass an empty collection.
     */
    @Query("select c from CommissionLedgerEntry c where c.adminId in :adminIds and c.paidAt is null order by c.createdAt asc")
    List<CommissionLedgerEntry> findUnpaidByAdminIds(@Param("adminIds") Collection<UUID> adminIds);

    /**
     * v266: bulk counterpart of {@link #findUnpaidByAdminIdBetween} for
     * clear-all (one UTC day, every admin) — ONE query instead of one
     * per platform admin. Callers must not pass an empty collection.
     */
    @Query("select c from CommissionLedgerEntry c " +
           "where c.adminId in :adminIds and c.createdAt >= :from and c.createdAt < :to " +
           "and c.paidAt is null order by c.createdAt asc")
    List<CommissionLedgerEntry> findUnpaidByAdminIdsBetween(
            @Param("adminIds") Collection<UUID> adminIds,
            @Param("from") Instant from,
            @Param("to") Instant to);

    /** v266: unpaid entry IDs for one admin (pay-partial zero-balance clear). */
    @Query("select c.id from CommissionLedgerEntry c where c.adminId = :adminId and c.paidAt is null")
    List<UUID> findUnpaidIdsByAdminId(@Param("adminId") UUID adminId);

    /**
     * v266: mark a snapshot of entries paid in ONE guarded UPDATE
     * (was saveAll — one UPDATE per entry). The paidAt-is-null guard
     * means an entry another transaction already settled is never
     * re-marked; callers compare the returned count with the snapshot
     * size and treat a mismatch as a transient conflict (rollback +
     * retry), so a settle can never silently double-settle. Entries
     * created after the snapshot are not in the ID list and stay
     * unpaid, with their amount still owed in the balance.
     * Callers must not pass an empty collection.
     */
    @Modifying
    @Query("update CommissionLedgerEntry c set c.paidAt = :paidAt where c.id in :ids and c.paidAt is null")
    int markPaidByIds(@Param("ids") Collection<UUID> ids, @Param("paidAt") Instant paidAt);

    /**
     * All UNPAID ledger entries since a given instant, oldest first.
     * v225: the SA commission analytics report shows what is OWED, so
     * settled entries (paidAt set) must not appear — otherwise a settle-all
     * leaves the old amounts on the page. Only used by
     * SuperAdminCommissionService.load() (the analytics report).
     */
    @Query("select c from CommissionLedgerEntry c " +
            "where c.createdAt >= :since and c.paidAt is null " +
            "order by c.createdAt asc")
    List<CommissionLedgerEntry> findAllSince(@Param("since") Instant since);
}
