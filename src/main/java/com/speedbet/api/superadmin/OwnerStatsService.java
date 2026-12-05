package com.speedbet.api.superadmin;

import com.speedbet.api.affiliate.AffiliateCommissionBalance;
import com.speedbet.api.affiliate.AffiliateCommissionBalanceRepository;
import com.speedbet.api.gateway.GatewayRequestRepository;
import com.speedbet.api.referral.ReferralLinkRepository;
import com.speedbet.api.referral.ReferralRepository;
import com.speedbet.api.user.HierarchyService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRepository;
import com.speedbet.api.user.UserRole;
import com.speedbet.api.user.UserStatus;
import com.speedbet.api.wallet.TransactionRepository;
import com.speedbet.api.wallet.TxKind;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.stream.Collectors;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * SITE OWNER command-centre stats — read-only, never writes anything.
 *
 * Definitions (kept honest on purpose):
 * - "Money made" = confirmed DEPOSIT transactions (TxKind.DEPOSIT rows).
 *   It is gross money in, not profit — the platform also pays withdrawals
 *   and commissions, which are shown alongside so the owner sees net too.
 * - Amounts are NEVER summed across currencies. Every sum is grouped by
 *   the wallet's currency (GHS / NGN) and returned as a map, e.g.
 *   {"GHS": 12500.00, "NGN": 400000.00}. The frontend renders one line
 *   per currency.
 * - A branch's deposits = deposits into wallets of that super admin's
 *   subtree (their admins + users referred through those admins' links),
 *   via HierarchyService.subtreeWalletIds.
 * - An admin's deposits = deposits by users they personally referred
 *   (their downline wallets), NOT their own wallet.
 * - Commission balances are GHS-denominated by design (see
 *   ReferralService: non-GHS commission is converted to GHS on credit),
 *   so commission figures are plain GHS numbers, not currency maps.
 * - Days are UTC days. "Today" = since UTC midnight; "yesterday" = the
 *   previous UTC day; "last 7 days" = today + the 6 days before it.
 */
@Service
@RequiredArgsConstructor
public class OwnerStatsService {

    private final UserRepository userRepo;
    private final HierarchyService hierarchy;
    private final TransactionRepository txRepo;
    private final ReferralLinkRepository linkRepo;
    private final ReferralRepository referralRepo;
    private final AffiliateCommissionBalanceRepository commissionRepo;
    private final GatewayRequestRepository gatewayRequestRepo;

    // ─── Overview ────────────────────────────────────────────────────────────

    @Cacheable(value = "ownerStats", key = "'overview'")
    public Map<String, Object> overview() {
        Instant today = Instant.now().truncatedTo(ChronoUnit.DAYS);
        Instant yesterday = today.minus(1, ChronoUnit.DAYS);
        Instant last7 = today.minus(6, ChronoUnit.DAYS);
        Instant last30 = today.minus(29, ChronoUnit.DAYS);

        // v244: counts from the DB, not a full users-table load; and the
        // per-admin superAdminOfAdmin lookup (2 queries per admin) is an
        // in-memory set test against the SA ids we already load.
        var admins = userRepo.findAllByRole(UserRole.ADMIN);
        var sas = userRepo.findAllByRole(UserRole.SUPER_ADMIN);
        var saIds = new HashSet<>(sas.stream().map(User::getId).toList());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalUsers", userRepo.count());
        out.put("activeUsers", userRepo.countByRoleAndStatus(UserRole.USER, UserStatus.ACTIVE));
        out.put("totalAdmins", admins.size());
        out.put("activeAdmins", countStatus(admins, UserStatus.ACTIVE));
        out.put("totalSuperAdmins", sas.size());
        out.put("activeSuperAdmins", countStatus(sas, UserStatus.ACTIVE));
        out.put("ownerDirectAdmins", admins.stream()
                .filter(a -> a.getCreatedByAdminId() == null || !saIds.contains(a.getCreatedByAdminId())).count());

        out.put("depositsToday", moneyMap(txRepo.sumAllByKindSinceGrouped(TxKind.DEPOSIT, today)));
        out.put("depositsYesterday", moneyMapBetween(TxKind.DEPOSIT, yesterday, today));
        out.put("depositsLast7Days", moneyMap(txRepo.sumAllByKindSinceGrouped(TxKind.DEPOSIT, last7)));
        out.put("depositsLast30Days", moneyMap(txRepo.sumAllByKindSinceGrouped(TxKind.DEPOSIT, last30)));
        out.put("depositsAllTime", moneyMap(txRepo.sumAllByKindGrouped(TxKind.DEPOSIT)));
        out.put("withdrawalsToday", moneyMap(txRepo.sumAllByKindSinceGrouped(TxKind.WITHDRAW, today)));
        out.put("withdrawalsAllTime", moneyMap(txRepo.sumAllByKindGrouped(TxKind.WITHDRAW)));
        out.put("depositCount", txRepo.countByKind(TxKind.DEPOSIT));
        out.put("withdrawalCount", txRepo.countByKind(TxKind.WITHDRAW));

        out.put("daily", dailySeries(last30, today));
        out.put("pendingGatewayRequests",
                gatewayRequestRepo.findByStatusOrderByRequestedAtAsc("PENDING").size());
        BigDecimal owed = BigDecimal.ZERO;
        BigDecimal paidOut = BigDecimal.ZERO;
        for (var b : commissionRepo.findAll()) {
            if (b.getBalance() != null) owed = owed.add(b.getBalance());
            if (b.getTotalPaidOutLifetime() != null) paidOut = paidOut.add(b.getTotalPaidOutLifetime());
        }
        out.put("commissionOwedGhs", owed);
        out.put("commissionPaidOutLifetimeGhs", paidOut);

        // Biggest branch by referred-user count, and by deposit count (count,
        // not amount — ranking by amount across currencies would be meaningless).
        // v244: both counts batched for all SAs (2 queries) — the old loop ran
        // subtreeWalletIds + subtreeUserCount + a tx count per SA.
        var userCounts = hierarchy.subtreeUserCountsBySuperAdmin(saIds);
        var depCounts = depositCountsBySuperAdmin(saIds);
        Map<String, Object> biggestByUsers = null;
        Map<String, Object> biggestByDeposits = null;
        for (var sa : sas) {
            long userCount = userCounts.getOrDefault(sa.getId(), 0L);
            long depCount = depCounts.getOrDefault(sa.getId(), 0L);
            if (biggestByUsers == null || userCount > (long) biggestByUsers.get("userCount")) {
                // v247: Map.of throws NPE on a null email — guard it.
                biggestByUsers = Map.of("id", (Object) sa.getId(), "email", (Object) (sa.getEmail() == null ? "" : sa.getEmail()),
                        "userCount", (Object) userCount);
            }
            if (biggestByDeposits == null || depCount > (long) biggestByDeposits.get("depositCount")) {
                biggestByDeposits = Map.of("id", (Object) sa.getId(), "email", (Object) (sa.getEmail() == null ? "" : sa.getEmail()),
                        "depositCount", (Object) depCount);
            }
        }
        out.put("biggestBranchByUsers", biggestByUsers);
        out.put("biggestBranchByDeposits", biggestByDeposits);
        out.put("newestSuperAdmin", newest(sas));
        out.put("newestAdmin", newest(admins));
        return out;
    }

    // ─── Super admins ────────────────────────────────────────────────────────

    @Cacheable(value = "ownerStats", key = "'superAdmins'")
    public List<Map<String, Object>> superAdmins() {
        Instant today = Instant.now().truncatedTo(ChronoUnit.DAYS);
        Instant last30 = today.minus(29, ChronoUnit.DAYS);
        // v244: everything batched for all SAs — the old loop ran
        // subtreeWalletIds + admins + commission + subtreeUserCount + 4 money
        // sums + a deposit count PER SA (~2N+13 queries per SA).
        var sas = userRepo.findAllByRole(UserRole.SUPER_ADMIN);
        var saIds = sas.stream().map(User::getId).toList();
        var adminsBySa = hierarchy.adminsBySuperAdmin(saIds);
        var userCounts = hierarchy.subtreeUserCountsBySuperAdmin(saIds);
        // v247: tolerant map, not Collectors.toMap — see balancesByUserId.
        var balances = balancesByUserId(saIds);
        var depToday = moneySumsBySuperAdmin(TxKind.DEPOSIT, today, saIds);
        var dep30 = moneySumsBySuperAdmin(TxKind.DEPOSIT, last30, saIds);
        var depAll = moneySumsBySuperAdmin(TxKind.DEPOSIT, null, saIds);
        var wdAll = moneySumsBySuperAdmin(TxKind.WITHDRAW, null, saIds);
        var depCounts = depositCountsBySuperAdmin(saIds);
        var out = new ArrayList<Map<String, Object>>();
        for (var sa : sas) {
            var admins = adminsBySa.getOrDefault(sa.getId(), List.of());
            Map<String, Object> row = userRow(sa);
            row.put("commissionRate", sa.getSuperAdminCommissionPercent());
            var bal = balances.get(sa.getId());
            row.put("commissionBalanceGhs", bal == null ? BigDecimal.ZERO : bal.getBalance());
            row.put("commissionEarnedLifetimeGhs", bal == null ? BigDecimal.ZERO : bal.getTotalEarnedLifetime());
            row.put("adminCount", admins.size());
            row.put("activeAdminCount", countStatus(admins, UserStatus.ACTIVE));
            row.put("userCount", userCounts.getOrDefault(sa.getId(), 0L));
            row.put("depositsToday", depToday.getOrDefault(sa.getId(), Map.of()));
            row.put("depositsLast30Days", dep30.getOrDefault(sa.getId(), Map.of()));
            row.put("depositsAllTime", depAll.getOrDefault(sa.getId(), Map.of()));
            row.put("withdrawalsAllTime", wdAll.getOrDefault(sa.getId(), Map.of()));
            row.put("depositCount", depCounts.getOrDefault(sa.getId(), 0L));
            // v247: Map.of throws NPE on ANY null value — a legacy admin row
            // with a null email/status used to 500 the whole list. Guarded
            // like first/last name already are.
            row.put("admins", admins.stream().map(a -> Map.of(
                    "id", (Object) a.getId(),
                    "email", (Object) (a.getEmail() == null ? "" : a.getEmail()),
                    "firstName", (Object) (a.getFirstName() == null ? "" : a.getFirstName()),
                    "lastName", (Object) (a.getLastName() == null ? "" : a.getLastName()),
                    "status", (Object) (a.getStatus() == null ? "UNKNOWN" : a.getStatus().name()))).toList());
            out.add(row);
        }
        return out;
    }

    // ─── Admins ──────────────────────────────────────────────────────────────

    @Cacheable(value = "ownerStats", key = "'admins'")
    public List<Map<String, Object>> admins() {
        Instant today = Instant.now().truncatedTo(ChronoUnit.DAYS);
        Instant last30 = today.minus(29, ChronoUnit.DAYS);
        // v244: everything batched for all admins — the old loop ran ~12
        // queries per admin (links + referrals + wallets + commission +
        // super-admin lookup + SA lookup + 4 money sums + a deposit count).
        var allAdmins = userRepo.findAllByRole(UserRole.ADMIN);
        var adminIds = allAdmins.stream().map(User::getId).toList();
        var linksByAdmin = linkRepo.findByAdminIdInOrderByCreatedAtDescIdDesc(adminIds).stream()
                .collect(Collectors.groupingBy(l -> l.getAdminId()));
        var linkIds = linksByAdmin.values().stream().flatMap(List::stream)
                .map(l -> l.getId()).toList();
        var referralsByLink = linkIds.isEmpty() ? Map.<UUID, List<com.speedbet.api.referral.Referral>>of()
                : referralRepo.findByLinkIdIn(linkIds).stream()
                        .collect(Collectors.groupingBy(r -> r.getLinkId()));
        Map<UUID, Set<UUID>> referredUserIdsByAdmin = new HashMap<>();
        for (var admin : allAdmins) {
            Set<UUID> uids = new HashSet<>();
            for (var l : linksByAdmin.getOrDefault(admin.getId(), List.of())) {
                for (var r : referralsByLink.getOrDefault(l.getId(), List.of())) {
                    uids.add(r.getUserId());
                }
            }
            referredUserIdsByAdmin.put(admin.getId(), uids);
        }
        // v247: tolerant map, not Collectors.toMap — see balancesByUserId.
        var balances = balancesByUserId(adminIds);
        var saById = userRepo.findAllByRole(UserRole.SUPER_ADMIN).stream()
                .collect(Collectors.toMap(User::getId, u -> u));
        var depToday = moneySumsByAdmin(TxKind.DEPOSIT, today, adminIds);
        var dep30 = moneySumsByAdmin(TxKind.DEPOSIT, last30, adminIds);
        var depAll = moneySumsByAdmin(TxKind.DEPOSIT, null, adminIds);
        var wdAll = moneySumsByAdmin(TxKind.WITHDRAW, null, adminIds);
        var depCounts = depositCountsByAdmin(adminIds);
        var out = new ArrayList<Map<String, Object>>();
        for (var admin : allAdmins) {
            var links = linksByAdmin.getOrDefault(admin.getId(), List.of());
            Map<String, Object> row = userRow(admin);
            // Commission rate = the admin's referral-link rate (their cut of
            // each referred deposit). First active link wins; null when they
            // have no link yet. The bulk list keeps findByAdminId's newest-first
            // order, so the pick is the same as before.
            row.put("commissionRate", links.stream().filter(l -> l.isActive()).findFirst()
                    .map(l -> (Object) l.getCommissionPercent())
                    .orElseGet(() -> links.stream().findFirst()
                            .map(l -> (Object) l.getCommissionPercent()).orElse(null)));
            var bal = balances.get(admin.getId());
            row.put("commissionBalanceGhs", bal == null ? BigDecimal.ZERO : bal.getBalance());
            row.put("commissionEarnedLifetimeGhs", bal == null ? BigDecimal.ZERO : bal.getTotalEarnedLifetime());
            // superAdminOfAdmin was 2 queries per admin; the SA map answers
            // the same question in memory (parent must be a current SUPER_ADMIN).
            var saId = admin.getCreatedByAdminId() != null && saById.containsKey(admin.getCreatedByAdminId())
                    ? admin.getCreatedByAdminId() : null;
            row.put("superAdminId", saId);
            if (saId != null) {
                var sa = saById.get(saId);
                row.put("superAdminEmail", sa.getEmail());
                row.put("superAdminName", ((sa.getFirstName() == null ? "" : sa.getFirstName()) + " "
                        + (sa.getLastName() == null ? "" : sa.getLastName())).trim());
            } else {
                row.put("superAdminEmail", null);
                row.put("superAdminName", null);
            }
            row.put("userCount", referredUserIdsByAdmin.getOrDefault(admin.getId(), Set.of()).size());
            row.put("depositsToday", depToday.getOrDefault(admin.getId(), Map.of()));
            row.put("depositsLast30Days", dep30.getOrDefault(admin.getId(), Map.of()));
            row.put("depositsAllTime", depAll.getOrDefault(admin.getId(), Map.of()));
            row.put("withdrawalsAllTime", wdAll.getOrDefault(admin.getId(), Map.of()));
            row.put("depositCount", depCounts.getOrDefault(admin.getId(), 0L));
            out.add(row);
        }
        return out;
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    private Map<String, Object> userRow(User u) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", u.getId());
        row.put("email", u.getEmail());
        row.put("firstName", u.getFirstName());
        row.put("lastName", u.getLastName());
        row.put("phone", u.getPhone());
        row.put("country", u.getCountry());
        row.put("status", u.getStatus() == null ? null : u.getStatus().name());
        row.put("createdAt", u.getCreatedAt() == null ? null : u.getCreatedAt().toString());
        return row;
    }

    private long countStatus(List<User> users, UserStatus status) {
        return users.stream().filter(u -> u.getStatus() == status).count();
    }

    private Map<String, Object> newest(List<User> users) {
        return users.stream()
                .filter(u -> u.getCreatedAt() != null)
                .max(java.util.Comparator.comparing(User::getCreatedAt))
                // v247: Map.of throws NPE on a null email — guard it.
                .map(u -> Map.<String, Object>of("id", u.getId(), "email", u.getEmail() == null ? "" : u.getEmail(),
                        "createdAt", u.getCreatedAt().toString()))
                .orElse(null);
    }

    // ─── v244: batched money helpers ─────────────────────────────────────────
    // The old code ran moneyForWallets (1-2 queries) per SA / per admin.
    // These run ONE query per (kind, window) for the WHOLE set, grouped by
    // super admin (or by admin). The per-SA sums merge two halves: referred
    // users' wallets + the admins' own wallets — exactly the wallet set
    // HierarchyService.subtreeWalletIds builds. An admin's own sums count
    // ONLY their referred users' wallets, never their own wallet.

    private Map<UUID, Map<String, BigDecimal>> moneySumsBySuperAdmin(TxKind kind, Instant since,
            Collection<UUID> saIds) {
        Map<UUID, Map<String, BigDecimal>> out = new HashMap<>();
        if (saIds == null || saIds.isEmpty()) return out;
        for (Object[] row : txRepo.sumByKindSinceGroupedBySuperAdmin(UserRole.ADMIN, saIds, kind, since)) {
            mergeMoneySum(out, (UUID) row[0], (String) row[1], (BigDecimal) row[2]);
        }
        for (Object[] row : txRepo.sumByKindSinceGroupedBySuperAdminOwn(UserRole.ADMIN, saIds, kind, since)) {
            mergeMoneySum(out, (UUID) row[0], (String) row[1], (BigDecimal) row[2]);
        }
        return out;
    }

    private Map<UUID, Long> depositCountsBySuperAdmin(Collection<UUID> saIds) {
        Map<UUID, Long> out = new HashMap<>();
        if (saIds == null || saIds.isEmpty()) return out;
        for (Object[] row : txRepo.countByKindGroupedBySuperAdmin(UserRole.ADMIN, saIds, TxKind.DEPOSIT)) {
            out.merge((UUID) row[0], (Long) row[1], Long::sum);
        }
        for (Object[] row : txRepo.countByKindGroupedBySuperAdminOwn(UserRole.ADMIN, saIds, TxKind.DEPOSIT)) {
            out.merge((UUID) row[0], (Long) row[1], Long::sum);
        }
        return out;
    }

    private Map<UUID, Map<String, BigDecimal>> moneySumsByAdmin(TxKind kind, Instant since,
            Collection<UUID> adminIds) {
        Map<UUID, Map<String, BigDecimal>> out = new HashMap<>();
        if (adminIds == null || adminIds.isEmpty()) return out;
        for (Object[] row : txRepo.sumByKindSinceGroupedByAdmin(adminIds, kind, since)) {
            mergeMoneySum(out, (UUID) row[0], (String) row[1], (BigDecimal) row[2]);
        }
        return out;
    }

    private Map<UUID, Long> depositCountsByAdmin(Collection<UUID> adminIds) {
        Map<UUID, Long> out = new HashMap<>();
        if (adminIds == null || adminIds.isEmpty()) return out;
        for (Object[] row : txRepo.countByKindGroupedByAdmin(adminIds, TxKind.DEPOSIT)) {
            out.put((UUID) row[0], (Long) row[1]);
        }
        return out;
    }

    private void mergeMoneySum(Map<UUID, Map<String, BigDecimal>> out, UUID key, String currency,
            BigDecimal total) {
        if (key == null || currency == null) return;
        out.computeIfAbsent(key, k -> new LinkedHashMap<>())
                .merge(currency, total == null ? BigDecimal.ZERO : total, BigDecimal::add);
    }

    /**
     * v247: commission balances keyed by user, built WITHOUT Collectors.toMap.
     * The affiliate_commission_balances table predates the entity's unique
     * constraint on user_id (legacy rows exist without it — see
     * CommissionBalanceNullSync, which already repairs legacy NULL money
     * columns in the same table), and AffiliateCommissionService.getOrCreate
     * creates a row without a lock, so duplicate rows for one user are
     * possible in production. Collectors.toMap throws IllegalStateException
     * ("Duplicate key") on the first duplicate and 500s the whole endpoint
     * — that is what took down /stats/super-admins and /stats/admins after
     * v244 switched both lists to the batched findByUserIdIn + toMap.
     * putIfAbsent keeps the first row and the lists load; null keys are
     * skipped. Behaviour is identical when the data is clean (one row per
     * user). The duplicate-creation race itself is flagged as a follow-up —
     * it needs a dedupe + constraint migration, not a read-side change.
     */
    private Map<UUID, AffiliateCommissionBalance> balancesByUserId(Collection<UUID> userIds) {
        Map<UUID, AffiliateCommissionBalance> out = new HashMap<>();
        if (userIds == null || userIds.isEmpty()) return out;
        for (var b : commissionRepo.findByUserIdIn(userIds)) {
            if (b.getUserId() == null) continue;
            out.putIfAbsent(b.getUserId(), b);
        }
        return out;
    }

    private Map<String, BigDecimal> moneyMap(List<TransactionRepository.CurrencySumProjection> rows) {
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        for (var r : rows) {
            if (r.getCurrency() != null && r.getTotal() != null) out.put(r.getCurrency(), r.getTotal());
        }
        return out;
    }

    /** Deposits for a single UTC day, per currency, from the daily series query. */
    private Map<String, BigDecimal> moneyMapBetween(TxKind kind, Instant from, Instant to) {
        if (kind != TxKind.DEPOSIT) return Map.of();
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        for (var r : txRepo.sumDepositsByDayAndCurrencySince(from)) {
            if (r.getBucketDate() != null && !r.getBucketDate().isBefore(from) && r.getBucketDate().isBefore(to)) {
                out.put(r.getCurrency(), r.getTotal());
            }
        }
        return out;
    }

    /** Last-30-days daily series: every UTC day present, zero-filled, per currency. */
    private List<Map<String, Object>> dailySeries(Instant from, Instant today) {
        Map<String, Map<String, BigDecimal>> byDay = new LinkedHashMap<>();
        LocalDate start = LocalDate.ofInstant(from, ZoneOffset.UTC);
        LocalDate end = LocalDate.ofInstant(today, ZoneOffset.UTC);
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            byDay.put(d.toString(), new LinkedHashMap<>());
        }
        for (var r : txRepo.sumDepositsByDayAndCurrencySince(from)) {
            if (r.getBucketDate() == null) continue;
            String day = LocalDate.ofInstant(r.getBucketDate(), ZoneOffset.UTC).toString();
            var m = byDay.get(day);
            if (m != null && r.getCurrency() != null) m.put(r.getCurrency(), r.getTotal());
        }
        var out = new ArrayList<Map<String, Object>>();
        byDay.forEach((day, amounts) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", day);
            row.put("amounts", amounts);
            out.add(row);
        });
        return out;
    }
}
