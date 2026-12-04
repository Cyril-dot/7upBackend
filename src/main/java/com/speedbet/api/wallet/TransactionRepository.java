package com.speedbet.api.wallet;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import com.speedbet.api.user.UserRole;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TransactionRepository
        extends JpaRepository<Transaction, UUID>,
        JpaSpecificationExecutor<Transaction> {

    // ── Existing (unchanged) ──────────────────────────────────────────────────

    Page<Transaction> findByWalletIdOrderByCreatedAtDesc(UUID walletId, Pageable pageable);

    @Query("SELECT COALESCE(SUM(t.amount), 0) FROM Transaction t " +
            "WHERE t.walletId = :walletId AND t.kind = :kind AND t.createdAt >= :since")
    BigDecimal sumByKindSince(
            @Param("walletId") UUID walletId,
            @Param("kind")     TxKind kind,
            @Param("since")    Instant since);

    Optional<Transaction> findByProviderRef(String providerRef);

    boolean existsByProviderRef(String providerRef);

    @Query("SELECT COALESCE(SUM(t.amount), 0) FROM Transaction t WHERE t.kind = :kind")
    BigDecimal sumAllByKind(@Param("kind") TxKind kind);

    // ── Scoped sums (super-admin subtree = wallets of their users+admins) ──
    @Query("SELECT COALESCE(SUM(t.amount), 0) FROM Transaction t WHERE t.kind = :kind AND t.walletId IN :walletIds")
    BigDecimal sumByKindAndWalletIdIn(@Param("kind") TxKind kind, @Param("walletIds") java.util.Collection<java.util.UUID> walletIds);

    @Query("SELECT COALESCE(SUM(t.amount), 0) FROM Transaction t " +
            "WHERE t.kind = :kind AND t.createdAt >= :since AND t.walletId IN :walletIds")
    BigDecimal sumByKindSinceAndWalletIdIn(@Param("kind") TxKind kind, @Param("since") Instant since,
            @Param("walletIds") java.util.Collection<java.util.UUID> walletIds);

    @Query("SELECT COUNT(t) FROM Transaction t WHERE t.kind = :kind AND t.walletId IN :walletIds")
    long countByKindAndWalletIdIn(@Param("kind") TxKind kind, @Param("walletIds") java.util.Collection<java.util.UUID> walletIds);

    @Query("SELECT COALESCE(SUM(t.amount), 0) FROM Transaction t " +
            "WHERE t.kind = :kind AND t.createdAt >= :since")
    BigDecimal sumAllByKindSince(@Param("kind") TxKind kind, @Param("since") Instant since);

    long countByKind(TxKind kind);

    long countByWalletId(UUID walletId);

    Page<Transaction> findByWalletIdAndKindOrderByCreatedAtDesc(
            UUID walletId, TxKind kind, Pageable pageable);

    // ── NEW: added for country-split deposits (Ghana feed) ─────────────────────
    //
    // Paystack and Moolre deposits never create their own review-queue row —
    // they credit the wallet instantly via WalletService.credit(), so the
    // Transaction table (filtered by kind=DEPOSIT and metadata.provider) is
    // the ONLY place they exist. This is what AdminDepositService uses to
    // build the Ghana deposits feed alongside Binance deposits.
    //
    // ASSUMES POSTGRES: uses the jsonb ->> operator on the `metadata` column
    // (mapped via @JdbcTypeCode(SqlTypes.JSON) on Transaction.metadata). If
    // the actual database is MySQL/MariaDB, this needs to be rewritten using
    // JSON_EXTRACT(t.metadata, '$.provider') instead — flagging this as an
    // assumption to confirm before deploying.

    @Query(
            value = "SELECT * FROM transactions t " +
                    "WHERE t.kind = 'DEPOSIT' " +
                    "AND t.metadata ->> 'provider' = :provider " +
                    "AND t.created_at >= :since " +
                    "ORDER BY t.created_at DESC",
            countQuery = "SELECT count(*) FROM transactions t " +
                    "WHERE t.kind = 'DEPOSIT' " +
                    "AND t.metadata ->> 'provider' = :provider " +
                    "AND t.created_at >= :since",
            nativeQuery = true
    )
    Page<Transaction> findDepositsByProviderSince(
            @Param("provider") String provider,
            @Param("since") Instant since,
            Pageable pageable);

    // ── FIXED: was joining on u.createdByAdminId, which is never populated ─────
    //
    // Root cause (confirmed via direct SQL against production data): admins do
    // NOT get their referred users via users.created_by_admin_id — that column
    // is legacy/unused for this flow. The real chain is:
    //
    //   ReferralLink.adminId  ->  ReferralLink.id
    //     -> Referral.linkId  ->  Referral.userId  ->  User.id
    //
    // i.e. an admin has one or more referral_links (each with its own invite
    // code), and every user who registered through one of those links gets a
    // row in `referrals` pointing back at that link. Confirmed against
    // kwadwoasiamah03@gmail.com's data: this join correctly returns their 25
    // referred users' deposits split across GH/NG, matching their dashboard
    // commission numbers.
    //
    // Assumes Referral and ReferralLink JPA entities exist (or are added) in
    // com.speedbet.api.referral, mapped to the `referrals` and `referral_links`
    // tables respectively, with fields userId/linkId and adminId. Adjust the
    // package path below if those entities live elsewhere in the codebase.

    @Query("""
        SELECT new com.speedbet.api.wallet.DepositRow(t.createdAt, u.country, t.amount)
        FROM Transaction t, Wallet w, com.speedbet.api.user.User u,
             com.speedbet.api.referral.Referral r, com.speedbet.api.referral.ReferralLink rl
        WHERE t.walletId = w.id
          AND w.userId = u.id
          AND r.userId = u.id
          AND rl.id = r.linkId
          AND rl.adminId = :adminId
          AND t.kind = com.speedbet.api.wallet.TxKind.DEPOSIT
          AND t.status = 'COMPLETED'
          AND t.createdAt >= :since
        """)
    List<DepositRow> findDepositsByAdminSince(@Param("adminId") UUID adminId, @Param("since") Instant since);

    /**
     * v229: bulk counterpart of {@link #findDepositsByAdminSince} — the same
     * 5-table join (Transaction, Wallet, User, Referral, ReferralLink) with
     * {@code rl.adminId IN :adminIds} instead of {@code = :adminId}, and the
     * adminId carried in the projection so the caller can group by admin in
     * Java. Same {@code >= :since} bound (no {@code < :until}); the day-window
     * filter stays in Java, exactly as the per-admin version. Lets the
     * commission /daily endpoint load every admin's deposits in ONE query.
     */
    @Query("""
        SELECT new com.speedbet.api.wallet.AdminScopedDepositRow(rl.adminId, t.createdAt, u.country, t.amount)
        FROM Transaction t, Wallet w, com.speedbet.api.user.User u,
             com.speedbet.api.referral.Referral r, com.speedbet.api.referral.ReferralLink rl
        WHERE t.walletId = w.id
          AND w.userId = u.id
          AND r.userId = u.id
          AND rl.id = r.linkId
          AND rl.adminId IN :adminIds
          AND t.kind = com.speedbet.api.wallet.TxKind.DEPOSIT
          AND t.status = 'COMPLETED'
          AND t.createdAt >= :since
        """)
    List<AdminScopedDepositRow> findDepositsByAdminsSince(@Param("adminIds") Collection<UUID> adminIds, @Param("since") Instant since);

    @Query("""
        SELECT new com.speedbet.api.wallet.AdminDepositRow(
            t.createdAt, u.id, u.email, u.firstName, u.lastName, u.country, t.amount
        )
        FROM Transaction t, Wallet w, com.speedbet.api.user.User u,
             com.speedbet.api.referral.Referral r, com.speedbet.api.referral.ReferralLink rl
        WHERE t.walletId = w.id
          AND w.userId = u.id
          AND r.userId = u.id
          AND rl.id = r.linkId
          AND rl.adminId = :adminId
          AND t.kind = com.speedbet.api.wallet.TxKind.DEPOSIT
          AND t.status = 'COMPLETED'
          AND t.createdAt >= :since
          AND t.createdAt < :until
        ORDER BY t.createdAt ASC
        """)
    List<AdminDepositRow> findAdminDepositsBetween(
            @Param("adminId") UUID adminId,
            @Param("since") Instant since,
            @Param("until") Instant until);

    // ── NEW: added for daily total-deposit-volume admin dashboard stat ─────────
    //
    // Covers every deposit source in one query: BankDeposit and BinanceDeposit
    // approvals both call walletService.credit(...) internally, and so do
    // Paystack/Moolre webhooks — so grouping all kind=DEPOSIT transactions by
    // day already gives a platform-wide total, no per-country union needed
    // for this particular stat.
    //
    // ASSUMES POSTGRES (date_trunc). MySQL equivalent would use
    // DATE(t.created_at) instead of date_trunc('day', t.created_at).

    @Query(
            value = "SELECT date_trunc('day', t.created_at) AS bucketDate, " +
                    "COALESCE(SUM(t.amount), 0) AS total " +
                    "FROM transactions t " +
                    "WHERE t.kind = 'DEPOSIT' AND t.created_at >= :since " +
                    "GROUP BY date_trunc('day', t.created_at) " +
                    "ORDER BY date_trunc('day', t.created_at)",
            nativeQuery = true
    )
    java.util.List<DailyDepositTotalProjection> sumDepositsByDaySince(@Param("since") Instant since);

    /** Native-query projection for the daily deposit totals stat. */
    interface DailyDepositTotalProjection {
        Instant getBucketDate();
        BigDecimal getTotal();
    }

    List<Transaction> findByKindAndCreatedAtGreaterThanEqualOrderByCreatedAtAsc(
            TxKind kind, Instant since);

    default List<Transaction> findAllByKindSince(TxKind kind, Instant since) {
        return findByKindAndCreatedAtGreaterThanEqualOrderByCreatedAtAsc(kind, since);
    }

    // ── NEW: added for the country-split revenue overview (GH/NG dashboard split) ─
    //
    // Raw projection rows for SuperAdminQueryService.getCountryRevenueOverview().
    // Deliberately does NOT classify country here — it returns each row's raw,
    // un-normalized User.country string plus the amount and timestamp, and lets
    // CountryUtils.classifyForRevenue(rawCountry, amount) decide GH vs NG in
    // Java. That method's amount-threshold fallback and string normalization
    // are business logic that belongs in one place, not duplicated into SQL.
    //
    // Uses the same multi-table FROM/WHERE join style as
    // findDepositsByAdminSince above (Transaction.walletId / Wallet.userId are
    // plain UUID columns, not @ManyToOne relationships), rather than JPQL
    // ad-hoc "JOIN ... ON" syntax, to stay consistent with what's already
    // proven to compile and run in this repository.
    //
    // Called once per TxKind (DEPOSIT, then WITHDRAW) by the service.

    @Query("""
        SELECT new com.speedbet.api.superadmin.SuperAdminDtos$RevenueRawRow(
            t.amount, u.country, t.createdAt, w.id
        )
        FROM Transaction t, Wallet w, com.speedbet.api.user.User u
        WHERE t.walletId = w.id
          AND w.userId = u.id
          AND t.kind = :kind
        """)
    List<com.speedbet.api.superadmin.SuperAdminDtos.RevenueRawRow> findRawRowsByKind(@Param("kind") TxKind kind);

    // ── OWNER STATS (site-owner command centre) ──────────────────────────────
    //
    // Why per-currency: a Transaction carries no currency of its own, but its
    // Wallet does. Summing GH₵ and ₦ into one number would be meaningless, so
    // every owner-stats sum is grouped by wallet currency and the frontend
    // renders GH₵ and ₦ as separate lines. Never add the groups together.
    //
    // Daily series (Postgres date_trunc, same style as sumDepositsByDaySince).

    @Query(
            value = "SELECT date_trunc('day', t.created_at) AS bucketDate, " +
                    "w.currency AS currency, " +
                    "COALESCE(SUM(t.amount), 0) AS total " +
                    "FROM transactions t, wallets w " +
                    "WHERE t.wallet_id = w.id AND t.kind = 'DEPOSIT' AND t.created_at >= :since " +
                    "GROUP BY date_trunc('day', t.created_at), w.currency " +
                    "ORDER BY date_trunc('day', t.created_at), w.currency",
            nativeQuery = true
    )
    java.util.List<DailyCurrencyDepositProjection> sumDepositsByDayAndCurrencySince(@Param("since") Instant since);

    /** Native-query projection for the currency-split daily deposit series. */
    interface DailyCurrencyDepositProjection {
        Instant getBucketDate();
        String getCurrency();
        BigDecimal getTotal();
    }

    /** Per-currency sums for one TxKind, restricted to a wallet set. */
    @Query("""
        SELECT w.currency AS currency, COALESCE(SUM(t.amount), 0) AS total
        FROM Transaction t, Wallet w
        WHERE w.id = t.walletId AND t.kind = :kind AND t.walletId IN :walletIds
        GROUP BY w.currency
        """)
    List<CurrencySumProjection> sumByKindAndWalletIdInGrouped(
            @Param("kind") TxKind kind, @Param("walletIds") java.util.Collection<java.util.UUID> walletIds);

    /** Per-currency sums for one TxKind since an instant, restricted to a wallet set. */
    @Query("""
        SELECT w.currency AS currency, COALESCE(SUM(t.amount), 0) AS total
        FROM Transaction t, Wallet w
        WHERE w.id = t.walletId AND t.kind = :kind AND t.createdAt >= :since
          AND t.walletId IN :walletIds
        GROUP BY w.currency
        """)
    List<CurrencySumProjection> sumByKindSinceAndWalletIdInGrouped(
            @Param("kind") TxKind kind, @Param("since") Instant since,
            @Param("walletIds") java.util.Collection<java.util.UUID> walletIds);

    // ─── v244: batched dashboard sums ─────────────────────────────────────
    // The owner dashboards used to run one money/count query per SA (or per
    // admin) over that row's wallet set. These run ONE query per (kind, window)
    // for the WHOLE set, grouped by super admin (or by admin). The two halves
    // per SA mirror HierarchyService.subtreeWalletIds: referred users' wallets
    // + the admins' own wallets. An admin's own sums count ONLY their
    // referred users' wallets (never their own wallet).

    /** Per-SA per-currency sums for one TxKind over referred users' wallets. */
    @Query("""
        SELECT a.createdByAdminId, w.currency, COALESCE(SUM(t.amount), 0)
        FROM Transaction t, Wallet w, com.speedbet.api.referral.Referral r,
             com.speedbet.api.referral.ReferralLink l, com.speedbet.api.user.User a
        WHERE t.walletId = w.id AND w.userId = r.userId AND r.linkId = l.id AND l.adminId = a.id
          AND a.role = :role AND a.createdByAdminId IN :saIds AND t.kind = :kind
          AND (:since IS NULL OR t.createdAt >= :since)
        GROUP BY a.createdByAdminId, w.currency
        """)
    List<Object[]> sumByKindSinceGroupedBySuperAdmin(@Param("role") UserRole role,
            @Param("saIds") Collection<UUID> saIds, @Param("kind") TxKind kind,
            @Param("since") Instant since);

    /** Per-SA per-currency sums for one TxKind over the admins' own wallets. */
    @Query("""
        SELECT a.createdByAdminId, w.currency, COALESCE(SUM(t.amount), 0)
        FROM Transaction t, Wallet w, com.speedbet.api.user.User a
        WHERE t.walletId = w.id AND w.userId = a.id
          AND a.role = :role AND a.createdByAdminId IN :saIds AND t.kind = :kind
          AND (:since IS NULL OR t.createdAt >= :since)
        GROUP BY a.createdByAdminId, w.currency
        """)
    List<Object[]> sumByKindSinceGroupedBySuperAdminOwn(@Param("role") UserRole role,
            @Param("saIds") Collection<UUID> saIds, @Param("kind") TxKind kind,
            @Param("since") Instant since);

    /** Per-SA counts for one TxKind over referred users' wallets. */
    @Query("""
        SELECT a.createdByAdminId, COUNT(t)
        FROM Transaction t, Wallet w, com.speedbet.api.referral.Referral r,
             com.speedbet.api.referral.ReferralLink l, com.speedbet.api.user.User a
        WHERE t.walletId = w.id AND w.userId = r.userId AND r.linkId = l.id AND l.adminId = a.id
          AND a.role = :role AND a.createdByAdminId IN :saIds AND t.kind = :kind
        GROUP BY a.createdByAdminId
        """)
    List<Object[]> countByKindGroupedBySuperAdmin(@Param("role") UserRole role,
            @Param("saIds") Collection<UUID> saIds, @Param("kind") TxKind kind);

    /** Per-SA counts for one TxKind over the admins' own wallets. */
    @Query("""
        SELECT a.createdByAdminId, COUNT(t)
        FROM Transaction t, Wallet w, com.speedbet.api.user.User a
        WHERE t.walletId = w.id AND w.userId = a.id
          AND a.role = :role AND a.createdByAdminId IN :saIds AND t.kind = :kind
        GROUP BY a.createdByAdminId
        """)
    List<Object[]> countByKindGroupedBySuperAdminOwn(@Param("role") UserRole role,
            @Param("saIds") Collection<UUID> saIds, @Param("kind") TxKind kind);

    /** Per-admin per-currency sums for one TxKind over that admin's referred users' wallets. */
    @Query("""
        SELECT l.adminId, w.currency, COALESCE(SUM(t.amount), 0)
        FROM Transaction t, Wallet w, com.speedbet.api.referral.Referral r,
             com.speedbet.api.referral.ReferralLink l
        WHERE t.walletId = w.id AND w.userId = r.userId AND r.linkId = l.id
          AND l.adminId IN :adminIds AND t.kind = :kind
          AND (:since IS NULL OR t.createdAt >= :since)
        GROUP BY l.adminId, w.currency
        """)
    List<Object[]> sumByKindSinceGroupedByAdmin(@Param("adminIds") Collection<UUID> adminIds,
            @Param("kind") TxKind kind, @Param("since") Instant since);

    /** Per-admin counts for one TxKind over that admin's referred users' wallets. */
    @Query("""
        SELECT l.adminId, COUNT(t)
        FROM Transaction t, Wallet w, com.speedbet.api.referral.Referral r,
             com.speedbet.api.referral.ReferralLink l
        WHERE t.walletId = w.id AND w.userId = r.userId AND r.linkId = l.id
          AND l.adminId IN :adminIds AND t.kind = :kind
        GROUP BY l.adminId
        """)
    List<Object[]> countByKindGroupedByAdmin(@Param("adminIds") Collection<UUID> adminIds,
            @Param("kind") TxKind kind);

    /** Per-currency sums for one TxKind, platform-wide. */
    @Query("""
        SELECT w.currency AS currency, COALESCE(SUM(t.amount), 0) AS total
        FROM Transaction t, Wallet w
        WHERE w.id = t.walletId AND t.kind = :kind
        GROUP BY w.currency
        """)
    List<CurrencySumProjection> sumAllByKindGrouped(@Param("kind") TxKind kind);

    /** Per-currency sums for one TxKind since an instant, platform-wide. */
    @Query("""
        SELECT w.currency AS currency, COALESCE(SUM(t.amount), 0) AS total
        FROM Transaction t, Wallet w
        WHERE w.id = t.walletId AND t.kind = :kind AND t.createdAt >= :since
        GROUP BY w.currency
        """)
    List<CurrencySumProjection> sumAllByKindSinceGrouped(@Param("kind") TxKind kind, @Param("since") Instant since);

    /** JPQL projection for per-currency sums. */
    interface CurrencySumProjection {
        String getCurrency();
        BigDecimal getTotal();
    }
}
