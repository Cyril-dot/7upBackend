package com.speedbet.api.superadmin;

import com.speedbet.api.affiliate.AffiliateCommissionBalance;
import com.speedbet.api.affiliate.AffiliateCommissionBalanceRepository;
import com.speedbet.api.affiliate.AffiliateWithdrawalRequest;
import com.speedbet.api.affiliate.AffiliateWithdrawalStatus;
import com.speedbet.api.audit.AuditLog;
import com.speedbet.api.audit.AuditService;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.common.PageResponse;
import com.speedbet.api.referral.ReferralLink;
import com.speedbet.api.referral.ReferralLinkRepository;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRepository;
import com.speedbet.api.user.UserRole;
import com.speedbet.api.user.UserService;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/super-admin")
@PreAuthorize("hasRole('SUPER_ADMIN')")
@RequiredArgsConstructor
public class SuperAdminController {

    private final UserRepository userRepo;
    private final UserService userService;
    private final AuditService auditService;
    private final SuperAdminQueryService queryService;
    private final WalletService walletService;
    private final ReferralLinkRepository referralLinkRepo;
    private final AffiliateCommissionBalanceRepository commissionRepo;
    private final ReferralService referralService;
    private final com.speedbet.api.user.HierarchyService hierarchy;

    // ─── Branch scoping ──────────────────────────────────────────────────
    // The SITE OWNER passes the class-level hasRole('SUPER_ADMIN') guard via
    // the role hierarchy and always sees the whole platform (unscoped).
    // A SUPER_ADMIN sees only their subtree: their admins + users referred
    // through those admins' links. Every handler below routes through these
    // helpers so no endpoint can leak another branch's data.

    private boolean isOwner(com.speedbet.api.user.User actor) {
        return actor != null && actor.getRole() == com.speedbet.api.user.UserRole.SITE_OWNER;
    }

    private void requireAdminOf(com.speedbet.api.user.User actor, java.util.UUID adminId) {
        if (isOwner(actor)) return;
        if (!hierarchy.isAdminOf(actor.getId(), adminId)) {
            throw com.speedbet.api.common.ApiException.forbidden("Admin does not belong to your branch");
        }
    }

    private void requireUserVisible(com.speedbet.api.user.User actor, java.util.UUID userId) {
        if (isOwner(actor)) return;
        if (!hierarchy.isUserVisibleTo(actor.getId(), userId)) {
            throw com.speedbet.api.common.ApiException.forbidden("User does not belong to your branch");
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // EXISTING ENDPOINTS (unchanged)
    // ══════════════════════════════════════════════════════════════════════════

    @GetMapping("/admins")
    public ResponseEntity<ApiResponse<List<User>>> admins(
            @AuthenticationPrincipal User actor) {
        var admins = userRepo.findAll().stream()
                .filter(u -> u.getRole() == UserRole.ADMIN)
                .filter(u -> isOwner(actor) || actor.getId().equals(u.getCreatedByAdminId()))
                .toList();
        return ResponseEntity.ok(ApiResponse.ok(admins));
    }

    @PostMapping("/admins")
    public ResponseEntity<ApiResponse<User>> createAdmin(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, String> req) {
        var admin = userService.createAdmin(
                req.get("email"), req.get("password"),
                req.get("firstName"), req.get("lastName"),
                actor.getId());
        auditService.log(actor.getId(), "CREATE_ADMIN", "users", admin.getId(),
                null, Map.of("email", admin.getEmail()), null);
        return ResponseEntity.ok(ApiResponse.ok(admin, "Admin created"));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // NEW: CREATE ADMIN WITH COMMISSION RATE
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * POST /api/super-admin/admins/with-commission
     *
     * Creates a new admin AND sets their commission rate in one step, at
     * creation time — calls UserService.createAdminWithCommissionRate(...),
     * a separate method from the one the existing POST /admins endpoint
     * above calls. That endpoint (and UserService.createAdmin) are left
     * completely untouched; admins created through it still get no referral
     * link / commission rate until updateAdminCommissionRate (below) is
     * called on them separately.
     *
     * Required body fields: email, password, firstName, lastName, commissionRate
     *   commissionRate is sent as a plain numeric string, e.g. "60" means 60%.
     *   UserService.createAdminWithCommissionRate validates it's between 0 and 100.
     */
    @PostMapping("/admins/with-commission")
    public ResponseEntity<ApiResponse<User>> createAdminWithCommission(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, String> req) {

        var rate = new BigDecimal(req.get("commissionRate"));

        var admin = userService.createAdminWithCommissionRate(
                req.get("email"), req.get("password"),
                req.get("firstName"), req.get("lastName"),
                actor.getId(), rate);

        auditService.log(actor.getId(), "CREATE_ADMIN_WITH_COMMISSION", "users", admin.getId(),
                null, Map.of("email", admin.getEmail(), "commissionRate", rate.toPlainString()), null);

        return ResponseEntity.ok(ApiResponse.ok(admin, "Admin created with " + rate + "% commission rate"));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // NEW: LIST ADMINS WITH COMMISSION INFO
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * GET /api/super-admin/admins/with-commission
     *
     * Lists all admins with their commission rate (from their active referral
     * link), current unpaid commission balance, and lifetime earnings.
     */
    @GetMapping("/admins/with-commission")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> adminsWithCommission(
            @AuthenticationPrincipal User actor,
            @RequestParam(required = false) String country) {
        // v253: optional ?country=GH|NG — filters the already-fetched admin
        // list in memory (no extra query; the v248 3-query batching stands).
        // Every row also now carries commissionCurrency (from the admin's
        // AffiliateCommissionBalance.currency, "GHS" when no balance row)
        // and country (the admin's own country, normalised to GH/NG/...).
        String bucket = requireCountryBucket(country);
        // v248: batched — was userRepo.findAll() (the WHOLE users table) + one
        // links query + one balance query PER admin, so the SA dashboard's
        // parallel calls timed out for a big SA on the slow host. Now 3
        // queries total. Same rows, same link pick (newest-first, first
        // active else first), same zero balances for admins with no row —
        // the only difference: a missing balance row is no longer CREATED
        // as a side effect of this GET (payout flows still getOrCreate).
        var admins = isOwner(actor)
                ? userRepo.findAllByRole(UserRole.ADMIN)
                : userRepo.findByRoleAndCreatedByAdminId(UserRole.ADMIN, actor.getId());
        if (bucket != null) {
            admins = admins.stream()
                    .filter(u -> bucket.equals(CountryUtils.normalize(u.getCountry())))
                    .toList();
        }
        var adminIds = admins.stream().map(User::getId).toList();
        var linksByAdmin = adminIds.isEmpty() ? Map.<UUID, List<ReferralLink>>of()
                : referralLinkRepo.findByAdminIdInOrderByCreatedAtDescIdDesc(adminIds).stream()
                        .collect(Collectors.groupingBy(ReferralLink::getAdminId));
        // v247 lesson: duplicate balance rows exist in prod — tolerate them
        // (first row wins) instead of Collectors.toMap, which throws.
        var balances = adminIds.isEmpty() ? Map.<UUID, AffiliateCommissionBalance>of()
                : commissionRepo.findByUserIdIn(adminIds).stream()
                        .filter(b -> b.getUserId() != null)
                        .collect(Collectors.toMap(AffiliateCommissionBalance::getUserId, b -> b, (a, b) -> a));
        var rows = admins.stream().map(u -> {
            var links = linksByAdmin.getOrDefault(u.getId(), List.of());
            var activeLink = links.stream().filter(l -> l.isActive()).findFirst()
                    .orElse(links.stream().findFirst().orElse(null));
            var balance = balances.get(u.getId());
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("id", u.getId());
            row.put("email", u.getEmail());
            row.put("firstName", u.getFirstName());
            row.put("lastName", u.getLastName());
            row.put("commissionRate", activeLink != null ? activeLink.getCommissionPercent() : null);
            row.put("commissionBalance", balance == null ? BigDecimal.ZERO : balance.getBalance());
            row.put("commissionCurrency", balance == null || balance.getCurrency() == null
                    ? "GHS" : balance.getCurrency());
            row.put("country", CountryUtils.normalize(u.getCountry()));
            row.put("totalEarned", balance == null ? BigDecimal.ZERO : balance.getTotalEarnedLifetime());
            row.put("totalPaidOut", balance == null ? BigDecimal.ZERO : balance.getTotalPaidOutLifetime());
            return row;
        }).toList();
        return ResponseEntity.ok(ApiResponse.ok(rows));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // NEW: UPDATE AN EXISTING ADMIN'S COMMISSION RATE
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * PATCH /api/super-admin/admins/{adminId}/commission-rate
     *
     * Updates the commission rate on an existing admin's active referral
     * link(s) — calls UserService.updateAdminCommissionRate(...), which
     * confirms the target is actually an ADMIN before delegating to
     * ReferralService.updateCommissionRate(). Takes effect immediately on
     * the admin's next referred deposit; nothing already earned at the old
     * rate is recalculated retroactively.
     *
     * Required body field: commissionRate — plain numeric string, e.g. "45" means 45%.
     */
    @PatchMapping("/admins/{adminId}/commission-rate")
    public ResponseEntity<ApiResponse<User>> updateAdminCommissionRate(
            @AuthenticationPrincipal User actor,
            @PathVariable UUID adminId,
            @RequestBody Map<String, String> req) {

        var rate = new BigDecimal(req.get("commissionRate"));

        requireAdminOf(actor, adminId);
        var admin = userService.updateAdminCommissionRate(adminId, rate);

        auditService.log(actor.getId(), "UPDATE_ADMIN_COMMISSION_RATE", "users", admin.getId(),
                null, Map.of("commissionRate", rate.toPlainString()), null);

        return ResponseEntity.ok(ApiResponse.ok(admin, "Commission rate updated to " + rate + "%"));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // NEW: ADD FUNDS TO AN ADMIN'S WALLET
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * POST /api/super-admin/admins/{adminId}/add-funds
     *
     * Credits a super-admin-initiated amount directly to an existing admin's
     * wallet balance — e.g. topping up an admin so they can pay out affiliate
     * withdrawals. Confirms the target is actually an ADMIN (not a regular
     * USER or another SUPER_ADMIN) before touching any wallet, then delegates
     * to WalletService.credit(...), which handles the balance update and
     * writes the resulting Transaction row.
     *
     * NOTE: TxKind.ADMIN_CREDIT below is a placeholder — swap it for whatever
     * your TxKind enum actually names this kind of internal top-up if the
     * name differs (I didn't have the enum source to confirm it).
     *
     * Required body fields:
     *   amount — plain numeric string, e.g. "500.00". Must be > 0.
     *   reason — optional free-text note, stored in the transaction metadata.
     */
    @PostMapping("/admins/{adminId}/add-funds")
    public ResponseEntity<ApiResponse<Map<String, Object>>> addFundsToAdmin(
            @AuthenticationPrincipal User actor,
            @PathVariable UUID adminId,
            @RequestBody Map<String, String> req) {

        var amount = new BigDecimal(req.get("amount"));
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw ApiException.unprocessable("Amount must be greater than zero");
        }

        var target = userRepo.findById(adminId)
                .orElseThrow(() -> ApiException.notFound("User not found"));
        if (target.getRole() != UserRole.ADMIN) {
            throw ApiException.unprocessable("Target user is not an admin");
        }
        requireAdminOf(actor, adminId);

        var reason = req.getOrDefault("reason", null);
        var metadata = reason != null
                ? Map.<String, Object>of("addedBy", actor.getId().toString(), "reason", reason)
                : Map.<String, Object>of("addedBy", actor.getId().toString());

        // Optional client idempotency key: a retried/double-submitted request
        // then 409s inside credit() instead of topping the admin up twice.
        var idemKey = req.get("idempotencyKey");
        String providerRef = idemKey == null || idemKey.isBlank() ? null : "addfunds:" + idemKey.trim();
        var tx = walletService.credit(adminId, amount, TxKind.ADMIN_CREDIT, providerRef, metadata);

        auditService.log(actor.getId(), "ADD_FUNDS_TO_ADMIN", "users", adminId,
                null, Map.of("amount", amount.toPlainString()), null);

        return ResponseEntity.ok(ApiResponse.ok(Map.of(
                "transactionId", tx.getId(),
                "adminId", adminId,
                "amountAdded", amount,
                "balanceAfter", tx.getBalanceAfter()
        ), "Added " + amount + " to admin's wallet"));
    }

    @GetMapping("/metrics")
    public ResponseEntity<ApiResponse<Map<String, Object>>> metrics(
            @AuthenticationPrincipal User actor,
            @RequestParam(required = false) String country) {
        // v253: optional ?country=GH|NG — counts ONLY users/admins of that
        // country. No param = current behaviour (both countries). Still
        // batched: the country-filtered counts go through the v244-style
        // bulk helpers (one grouped query per count), never a per-user loop.
        String bucket = requireCountryBucket(country);
        long totalUsers;
        long totalAdmins;
        if (bucket == null) {
            // v244: the single-SA counts go through the bulk helpers (2 queries)
            // instead of the old subtreeUserCount (one links query per admin).
            totalUsers  = isOwner(actor) ? userRepo.count()
                    : hierarchy.subtreeUserCountsBySuperAdmin(List.of(actor.getId()))
                            .getOrDefault(actor.getId(), 0L);
            totalAdmins = isOwner(actor) ? userRepo.countByRole(UserRole.ADMIN)
                    : hierarchy.adminCountsBySuperAdmin(List.of(actor.getId()))
                            .getOrDefault(actor.getId(), 0L);
        } else if (isOwner(actor)) {
            totalUsers  = hierarchy.countUsersByCountry(bucket);
            totalAdmins = hierarchy.countAdminsByCountry(bucket);
        } else {
            totalUsers  = hierarchy.subtreeUserCountsBySuperAdmin(List.of(actor.getId()), bucket)
                            .getOrDefault(actor.getId(), 0L);
            totalAdmins = hierarchy.adminCountsBySuperAdmin(List.of(actor.getId()), bucket)
                            .getOrDefault(actor.getId(), 0L);
        }
        return ResponseEntity.ok(ApiResponse.ok(Map.of(
                "totalUsers",  totalUsers,
                "totalAdmins", totalAdmins,
                "platform",    "SpeedBet"
        )));
    }

    /**
     * v253: normalises an optional ?country=… param to a GH/NG bucket.
     * Null (param absent) means "no filter". Anything that does not
     * normalise to GH or NG is a 400 — the dashboard only ever sends GH/NG.
     */
    private static String requireCountryBucket(String country) {
        if (country == null || country.isBlank()) return null;
        String bucket = CountryUtils.normalize(country);
        if (!CountryUtils.GH.equals(bucket) && !CountryUtils.NG.equals(bucket)) {
            throw ApiException.badRequest("country must be GH or NG");
        }
        return bucket;
    }

    @GetMapping("/audit-log")
    public ResponseEntity<ApiResponse<PageResponse<AuditLog>>> auditLog(
            @AuthenticationPrincipal User actor,
            @RequestParam(defaultValue = "0")  int page,
            @RequestParam(defaultValue = "50") int size) {
        var pageable = PageRequest.of(page, size);
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(
                    new PageResponse<>(auditService.getAll(pageable))));
        }
        var actors = new java.util.HashSet<java.util.UUID>();
        actors.add(actor.getId());
        actors.addAll(hierarchy.adminIdsOfSuperAdmin(actor.getId()));
        return ResponseEntity.ok(ApiResponse.ok(
                new PageResponse<>(auditService.getByActors(actors, pageable))));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // REVENUE / DEPOSIT OVERVIEW
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * GET /api/super-admin/metrics/deposits
     *
     * LEGACY / DEPRECATED — kept only so nothing currently depending on it
     * breaks. Sums every deposit and withdrawal into ONE figure regardless
     * of country, then hardcodes the "currency" field to "GHS" — meaning any
     * Nigerian (naira) deposits are silently added into a cedi-labeled total.
     * Do not use this for anything requiring an accurate total. Use
     * GET /metrics/deposits/by-country instead.
     *
     * Returns platform-wide deposit and withdrawal totals broken down by
     * all-time, this month, and today.
     *
     * Response:
     * {
     *   "totalDepositsAllTime":    12500000.00,
     *   "totalDepositsThisMonth":    850000.00,
     *   "totalDepositsToday":          3200.00,
     *   "totalWithdrawalsAllTime":   4200000.00,
     *   "totalWithdrawalsThisMonth":  320000.00,
     *   "totalDepositCount":              1240,
     *   "totalWithdrawalCount":            380,
     *   "currency": "GHS"
     * }
     */
    @GetMapping("/metrics/deposits")
    public ResponseEntity<ApiResponse<SuperAdminDtos.RevenueOverviewDto>> depositMetrics(
            @AuthenticationPrincipal User actor) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(queryService.getRevenueOverview()));
        }
        return ResponseEntity.ok(ApiResponse.ok(queryService.getRevenueOverview(
                hierarchy.subtreeWalletIdsBySuperAdmin(List.of(actor.getId()))
                        .getOrDefault(actor.getId(), Set.of()))));
    }

    /**
     * GET /api/super-admin/metrics/deposits/by-country
     *
     * Country-split replacement for /metrics/deposits. Returns Ghana and
     * Nigeria figures as two fully independent blocks — each with its own
     * currency, all-time/month/today deposit totals, withdrawal totals, and
     * counts. GH and NG are never summed into a combined figure; the client
     * must render them as two separate cards.
     *
     * Classification rule (see CountryUtils.classifyForRevenue):
     *   1. The depositing/withdrawing user's own country wins if it resolves
     *      to GH or NG, regardless of the amount. A GH user who deposits
     *      ₵35,000 via bank transfer is still counted as GH.
     *   2. Only when the user's country is OTHER/UNKNOWN does the amount
     *      fallback apply: amount < 30,000 => GH, amount >= 30,000 => NG.
     *      This applies uniformly across every deposit source — the
     *      bank-transfer flow does not get its own override.
     *
     * Scope: only wallet Transaction rows (kind=DEPOSIT / kind=WITHDRAW) are
     * counted. Every approved BankDeposit, SimpleDeposit, and BinanceDeposit
     * submission already produces exactly one such Transaction row via
     * WalletService.credit(...) at approval time, so this total already
     * reflects those flows — it does not need to (and must not) separately
     * add the staging tables on top, or approved deposits would be double
     * counted.
     *
     * Response:
     * {
     *   "ghana": {
     *     "country": "GH",
     *     "currency": "GHS",
     *     "totalDepositsAllTime": 9800000.00,
     *     "totalDepositsThisMonth": 620000.00,
     *     "totalDepositsToday": 2100.00,
     *     "totalWithdrawalsAllTime": 3100000.00,
     *     "totalWithdrawalsThisMonth": 240000.00,
     *     "totalDepositCount": 980,
     *     "totalWithdrawalCount": 260
     *   },
     *   "nigeria": {
     *     "country": "NG",
     *     "currency": "NGN",
     *     "totalDepositsAllTime": 4100000.00,
     *     "totalDepositsThisMonth": 310000.00,
     *     "totalDepositsToday": 45000.00,
     *     "totalWithdrawalsAllTime": 1500000.00,
     *     "totalWithdrawalsThisMonth": 95000.00,
     *     "totalDepositCount": 260,
     *     "totalWithdrawalCount": 120
     *   }
     * }
     */
    @GetMapping("/metrics/deposits/by-country")
    public ResponseEntity<ApiResponse<SuperAdminDtos.CountryRevenueOverviewDto>> depositMetricsByCountry(
            @AuthenticationPrincipal User actor) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(queryService.getCountryRevenueOverview()));
        }
        return ResponseEntity.ok(ApiResponse.ok(queryService.getCountryRevenueOverview(
                hierarchy.subtreeWalletIdsBySuperAdmin(List.of(actor.getId()))
                        .getOrDefault(actor.getId(), Set.of()))));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // ALL USERS (paginated + search)
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * GET /api/super-admin/users
     *
     * Query params:
     *   page   (int,    default 0)
     *   size   (int,    default 20)
     *   search (string, optional) — matches email, firstName, lastName
     *   role   (string, optional) — USER | ADMIN | SUPER_ADMIN
     *
     * Response: paginated list of UserSummaryDto
     */
    @GetMapping("/users")
    public ResponseEntity<ApiResponse<PageResponse<SuperAdminDtos.UserSummaryDto>>> listUsers(
            @AuthenticationPrincipal User actor,
            @RequestParam(defaultValue = "0")  int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false)    String search,
            @RequestParam(required = false)    UserRole role) {

        var pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(
                    new PageResponse<>(queryService.listUsers(search, role, pageable))));
        }
        return ResponseEntity.ok(ApiResponse.ok(
                new PageResponse<>(queryService.listUsers(search, role, pageable,
                        hierarchy.visibleUserIds(actor.getId())))));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // SINGLE USER DETAIL
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * GET /api/super-admin/users/{userId}
     *
     * Returns full user profile + wallet summary (balance, total deposited,
     * total withdrawn, transaction count).
     */
    @GetMapping("/users/{userId}")
    public ResponseEntity<ApiResponse<SuperAdminDtos.UserDetailDto>> getUserDetail(
            @AuthenticationPrincipal User actor,
            @PathVariable UUID userId) {
        requireUserVisible(actor, userId);
        return ResponseEntity.ok(ApiResponse.ok(queryService.getUserDetail(userId)));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // USER DEPOSIT HISTORY
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * GET /api/super-admin/users/{userId}/deposits
     *
     * Returns a paginated list of every deposit made by a specific user,
     * ordered newest-first. Each entry shows who deposited, when, and how much.
     *
     * Query params:
     *   page  (int, default 0)
     *   size  (int, default 20)
     *
     * Example response:
     * {
     *   "content": [
     *     {
     *       "transactionId": "a1b2c3d4-...",
     *       "walletId":      "e5f6a7b8-...",
     *       "userId":        "c9d0e1f2-...",
     *       "userEmail":     "kwame@example.com",
     *       "firstName":     "Kwame",
     *       "lastName":      "Mensah",
     *       "amount":        500.00,
     *       "balanceAfter":  1200.00,
     *       "providerRef":   "PAY-XYZ123",
     *       "status":        "COMPLETED",
     *       "createdAt":     "2025-06-01T10:30:00Z"
     *     }
     *   ],
     *   "page": 0,
     *   "size": 20,
     *   "totalElements": 14,
     *   "totalPages": 1
     * }
     */
    @GetMapping("/users/{userId}/deposits")
    public ResponseEntity<ApiResponse<PageResponse<SuperAdminDtos.UserDepositDto>>> getUserDeposits(
            @AuthenticationPrincipal User actor,
            @PathVariable UUID userId,
            @RequestParam(defaultValue = "0")  int page,
            @RequestParam(defaultValue = "20") int size) {

        requireUserVisible(actor, userId);
        var pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        return ResponseEntity.ok(ApiResponse.ok(
                new PageResponse<>(queryService.listUserDeposits(userId, pageable))));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // SINGLE ADMIN DETAIL
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * GET /api/super-admin/admins/{adminId}
     *
     * Returns admin profile + wallet summary + referral link details
     * (code, commission rate, total referrals, total earnings).
     */
    @GetMapping("/admins/{adminId}")
    public ResponseEntity<ApiResponse<SuperAdminDtos.AdminDetailDto>> getAdminDetail(
            @AuthenticationPrincipal User actor,
            @PathVariable UUID adminId) {
        requireAdminOf(actor, adminId);
        return ResponseEntity.ok(ApiResponse.ok(queryService.getAdminDetail(adminId)));
    }

    /**
     * GET /api/super-admin/admins/{adminId}/referred-users
     *
     * Every user referred by the admin, with their country and total deposits.
     * Used by the super-admin admin-detail view for the per-user, per-country
     * deposit breakdown.
     */
    @GetMapping("/admins/{adminId}/referred-users")
    public ResponseEntity<ApiResponse<List<com.speedbet.api.referral.ReferredUserDTO>>> getAdminReferredUsers(
            @AuthenticationPrincipal User actor,
            @PathVariable UUID adminId) {
        requireAdminOf(actor, adminId);
        return ResponseEntity.ok(ApiResponse.ok(referralService.getReferredUserDTOs(adminId)));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // PLATFORM-WIDE TRANSACTIONS (paginated + filtered)
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * GET /api/super-admin/transactions
     *
     * Query params:
     *   page     (int,     default 0)
     *   size     (int,     default 50)
     *   kind     (TxKind,  optional) — DEPOSIT | WITHDRAWAL | WITHDRAWAL_REFUND | etc.
     *   status   (string,  optional) — COMPLETED | PENDING | FAILED
     *   walletId (UUID,    optional) — filter to a specific wallet
     *   from     (Instant, optional) — ISO-8601 e.g. 2024-01-01T00:00:00Z
     *   to       (Instant, optional) — ISO-8601
     *
     * Response: paginated list of TransactionDto (includes userId + userEmail resolved)
     */
    @GetMapping("/transactions")
    public ResponseEntity<ApiResponse<PageResponse<SuperAdminDtos.TransactionDto>>> listTransactions(
            @AuthenticationPrincipal User actor,
            @RequestParam(defaultValue = "0")  int page,
            @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false)    TxKind kind,
            @RequestParam(required = false)    String status,
            @RequestParam(required = false)    UUID walletId,
            @RequestParam(required = false)    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false)    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {

        var pageable = PageRequest.of(page, size);
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(
                    new PageResponse<>(queryService.listTransactions(kind, status, walletId, from, to, pageable))));
        }
        return ResponseEntity.ok(ApiResponse.ok(
                new PageResponse<>(queryService.listTransactions(kind, status, walletId, from, to, pageable,
                        hierarchy.subtreeWalletIdsBySuperAdmin(List.of(actor.getId()))
                                .getOrDefault(actor.getId(), Set.of())))));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // AFFILIATE WITHDRAWAL HISTORY (all statuses)
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * GET /api/super-admin/affiliate-withdrawals
     *
     * Query params:
     *   page   (int,                       default 0)
     *   size   (int,                       default 20)
     *   status (AffiliateWithdrawalStatus, optional) — PENDING | PROCESSED | REJECTED
     *          Omit to retrieve all statuses.
     *
     * Response: paginated list of AffiliateWithdrawalRequest
     */
    @GetMapping("/affiliate-withdrawals")
    public ResponseEntity<ApiResponse<PageResponse<AffiliateWithdrawalRequest>>> listWithdrawals(
            @AuthenticationPrincipal User actor,
            @RequestParam(defaultValue = "0")  int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false)    AffiliateWithdrawalStatus status) {

        var pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(
                    new PageResponse<>(queryService.listWithdrawals(status, pageable))));
        }
        return ResponseEntity.ok(ApiResponse.ok(
                new PageResponse<>(queryService.listWithdrawals(status, pageable,
                        hierarchy.visibleUserIds(actor.getId())))));
    }
}