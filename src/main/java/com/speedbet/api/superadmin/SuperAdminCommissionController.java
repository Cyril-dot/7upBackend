package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.List;
import java.util.Set;
import org.springframework.format.annotation.DateTimeFormat;

/**
 * Mapped under both the hyphenated path the frontend uses and the legacy
 * unhyphenated one, so existing callers keep working.
 */
@RestController
@RequestMapping({
        "/api/super-admin/commission",
        "/api/superadmin/commission"
})
@PreAuthorize("hasRole('SUPER_ADMIN')")
@RequiredArgsConstructor
@Slf4j
public class SuperAdminCommissionController {

    private final SuperAdminCommissionService commissionService;
    private final SuperAdminCountryReportService countryReportService;
    private final SuperAdminCommissionOperationsService operationsService;
    private final com.speedbet.api.user.HierarchyService hierarchy;

    private boolean isOwner(com.speedbet.api.user.User actor) {
        return actor != null && actor.getRole() == com.speedbet.api.user.UserRole.SITE_OWNER;
    }

    private void requireAdminOf(com.speedbet.api.user.User actor, java.util.UUID adminId) {
        if (isOwner(actor)) return;
        if (!hierarchy.isAdminOf(actor.getId(), adminId)) {
            throw com.speedbet.api.common.ApiException.forbidden("Admin does not belong to your branch");
        }
    }

    /**
     * Daily commission and referred-deposit detail. If adminId is supplied,
     * the response contains only that admin; otherwise it contains all admins.
     * Date is UTC and defaults to today.
     *
     * v253: optional ?country=GH|NG — returns only rows for that country.
     * Country source is the row's own commissionCurrency (NGN → NG,
     * GHS → GH), NOT the admin's country: a daily row is already split per
     * (admin, currency) and its amounts ARE denominated in that currency —
     * e.g. a GH admin with Nigerian depositors emits an NGN row whose money
     * is Nigerian, so filtering by the admin's country would misfile it.
     * CountryUtils.fromCurrency does the mapping; a row whose currency
     * cannot be mapped is dropped when a filter is active.
     */
    @GetMapping("/daily")
    public ResponseEntity<ApiResponse<List<SuperAdminCommissionOperationsDtos.DailyAdminCommissionDto>>> daily(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) UUID adminId,
            @RequestParam(required = false) String country) {
        if (adminId != null) requireAdminOf(actor, adminId);
        // v228: scope BEFORE the service runs. The old code computed the
        // daily rows for every platform admin (3 queries each) and only
        // filtered to this SA's subtree afterwards — an N+1 storm that
        // hung the "Clear commission owed" card. The site owner still
        // sees all admins (allowed == null).
        Set<UUID> allowed = (!isOwner(actor) && adminId == null)
                ? hierarchy.adminIdsOfSuperAdmin(actor.getId()) : null;
        var rows = operationsService.daily(date, adminId, allowed);
        String bucket = requireCountryBucket(country);
        if (bucket != null) {
            rows = rows.stream()
                    .filter(r -> bucket.equals(CountryUtils.fromCurrency(r.commissionCurrency())))
                    .toList();
        }
        return ResponseEntity.ok(ApiResponse.ok(rows));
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
            throw com.speedbet.api.common.ApiException.badRequest("country must be GH or NG");
        }
        return bucket;
    }

    @GetMapping("/daily/{adminId}")
    public ResponseEntity<ApiResponse<List<SuperAdminCommissionOperationsDtos.DailyAdminCommissionDto>>> dailyForAdmin(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @PathVariable UUID adminId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        requireAdminOf(actor, adminId);
        return ResponseEntity.ok(ApiResponse.ok(operationsService.daily(date, adminId)));
    }

    /**
     * Who deposited for one admin on one UTC day, aggregated per user
     * (most-deposited first). Date defaults to today. Same UTC day window
     * as the daily endpoints; a normal super admin is scoped to their own
     * admins, the site owner bypasses scoping.
     */
    @GetMapping("/daily/{adminId}/depositors")
    public ResponseEntity<ApiResponse<List<SuperAdminCommissionOperationsDtos.AdminDailyDepositorDto>>> depositorsForAdmin(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @PathVariable UUID adminId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        requireAdminOf(actor, adminId);
        return ResponseEntity.ok(ApiResponse.ok(operationsService.depositors(adminId, date)));
    }

    /**
     * Mark commission as paid, without requiring an admin request.
     * Without {@code amount}: settles the full unpaid amount for one UTC day.
     * With {@code amount}: records a partial payment, deducted from the balance.
     */
    @PostMapping("/admins/{adminId}/pay")
    public ResponseEntity<ApiResponse<SuperAdminCommissionOperationsDtos.CommissionPayoutDto>> markPaid(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @PathVariable UUID adminId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) BigDecimal amount) {
        requireAdminOf(actor, adminId);
        String operationId = UUID.randomUUID().toString();
        try {
            var result = TransientDbRetry.execute(operationId, "pay", () -> amount != null
                    ? operationsService.payPartial(adminId, date, amount)
                    : operationsService.markPaid(adminId, date));
            return ResponseEntity.ok(ApiResponse.ok(result, amount != null ? "Partial commission payment recorded" : "Commission day marked as paid"));
        } catch (RuntimeException ex) {
            log.error("commission.pay.http-failed operationId={} adminId={} date={} amount={} type={} message={}", operationId, adminId, date, amount, ex.getClass().getSimpleName(), ex.getMessage(), ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error(cleanMessage(ex, operationId,
                            "Could not record the commission payment right now — please try again in a moment.")));
        }
    }

    /** Top up one admin's commission for a UTC day to deposits × current rate. Idempotent. */
    @PostMapping("/admins/{adminId}/reconcile")
    public ResponseEntity<ApiResponse<SuperAdminCommissionOperationsDtos.ReconcileCommissionDto>> reconcile(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @PathVariable UUID adminId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        requireAdminOf(actor, adminId);
        String operationId = UUID.randomUUID().toString();
        try {
            return ResponseEntity.ok(ApiResponse.ok(
                    TransientDbRetry.execute(operationId, "reconcile",
                            () -> operationsService.reconcile(adminId, date)),
                    "Commission reconciled"));
        } catch (RuntimeException ex) {
            log.error("commission.reconcile.http-failed operationId={} adminId={} date={} type={} message={}", operationId, adminId, date, ex.getClass().getSimpleName(), ex.getMessage(), ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error(cleanMessage(ex, operationId,
                            "Could not reconcile commission right now — please try again in a moment.")));
        }
    }

    /** Pay and clear unpaid commission entries for one UTC day across all admins. */
    @PostMapping("/clear")
    public ResponseEntity<ApiResponse<SuperAdminCommissionOperationsDtos.ClearCommissionResult>> clearAll(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        if (!isOwner(actor)) {
            throw com.speedbet.api.common.ApiException.forbidden(
                    "Clearing commission across all admins is a site-owner action; use per-admin pay for your own admins");
        }
        String operationId = UUID.randomUUID().toString();
        try {
            return ResponseEntity.ok(ApiResponse.ok(
                    TransientDbRetry.execute(operationId, "clear",
                            () -> operationsService.clearAll(date)),
                    "Commission day cleared"));
        } catch (RuntimeException ex) {
            log.error("commission.clear.http-failed operationId={} date={} type={} message={}", operationId, date, ex.getClass().getSimpleName(), ex.getMessage(), ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error(cleanMessage(ex, operationId,
                            "Could not clear commission right now — please try again in a moment.")));
        }
    }

    /** Preview settling ALL unpaid commission for the caller's own admins (no date filter). */
    @GetMapping("/settle-all/preview")
    public ResponseEntity<ApiResponse<SuperAdminCommissionOperationsDtos.SettleAllPreviewDto>> previewSettleAll(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor) {
        if (isOwner(actor)) {
            throw com.speedbet.api.common.ApiException.forbidden("Settle-all is a super-admin action for your own admins");
        }
        String operationId = UUID.randomUUID().toString();
        try {
            return ResponseEntity.ok(ApiResponse.ok(operationsService.previewSettleAll(hierarchy.adminIdsOfSuperAdmin(actor.getId()))));
        } catch (RuntimeException ex) {
            log.error("commission.settle-all.preview.http-failed operationId={} type={} message={}", operationId, ex.getClass().getSimpleName(), ex.getMessage(), ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error(cleanMessage(ex, operationId,
                            "Could not load the settle preview right now — please try again in a moment.")));
        }
    }

    /** Settle ALL unpaid commission for the caller's own admins (no date filter). */
    @PostMapping("/settle-all")
    public ResponseEntity<ApiResponse<SuperAdminCommissionOperationsDtos.SettleAllCommissionResult>> settleAll(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor) {
        if (isOwner(actor)) {
            throw com.speedbet.api.common.ApiException.forbidden("Settle-all is a super-admin action for your own admins");
        }
        String operationId = UUID.randomUUID().toString();
        try {
            return ResponseEntity.ok(ApiResponse.ok(
                    TransientDbRetry.execute(operationId, "settle-all",
                            () -> operationsService.settleAll(hierarchy.adminIdsOfSuperAdmin(actor.getId()))),
                    "Commission settled"));
        } catch (RuntimeException ex) {
            log.error("commission.settle-all.http-failed operationId={} type={} message={}", operationId, ex.getClass().getSimpleName(), ex.getMessage(), ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error(cleanMessage(ex, operationId,
                            "Could not settle right now — please try again in a moment.")));
        }
    }

    /**
     * v265: what the panel may show. Business errors carry messages
     * written for humans ("Admin has no unpaid commission for ...") and
     * pass through. Everything else — database/Hibernate failures above
     * all — becomes a short plain sentence plus a short ref that matches
     * the operationId in the server logs. Raw SQL/stack text must never
     * reach the panel (it did on 17 Dec 2026: the settle-all popup
     * showed the full serialization error + INSERT statement).
     */
    private String cleanMessage(RuntimeException ex, String operationId, String fallback) {
        if (ex instanceof IllegalArgumentException
                || ex instanceof com.speedbet.api.common.ApiException) {
            String message = ex.getMessage();
            if (message != null && !message.isBlank()) return message;
        }
        String ref = operationId == null ? "" : operationId.substring(0, Math.min(8, operationId.length()));
        return ref.isEmpty() ? fallback : fallback + " (ref: " + ref + ")";
    }

    // ─── Per-admin (legacy shape) ───────────────────────────────────────────

    @GetMapping("/by-admin/daily")
    public ResponseEntity<ApiResponse<List<SuperAdminDtos.AdminCommissionPeriodDto>>> dailyByAdmin(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(defaultValue = "30") int days) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(commissionService.getDailyCommissionByAdmin(days)));
        }
        return ResponseEntity.ok(ApiResponse.ok(commissionService.getDailyCommissionByAdmin(days, hierarchy.adminIdsOfSuperAdmin(actor.getId()))));
    }

    @GetMapping("/by-admin/weekly")
    public ResponseEntity<ApiResponse<List<SuperAdminDtos.AdminCommissionPeriodDto>>> weeklyByAdmin(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(defaultValue = "12") int weeks) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(commissionService.getWeeklyCommissionByAdmin(weeks)));
        }
        return ResponseEntity.ok(ApiResponse.ok(commissionService.getWeeklyCommissionByAdmin(weeks, hierarchy.adminIdsOfSuperAdmin(actor.getId()))));
    }

    // ─── Platform totals (legacy shape) ─────────────────────────────────────

    @GetMapping("/totals/daily")
    public ResponseEntity<ApiResponse<List<SuperAdminDtos.PlatformPeriodTotalDto>>> dailyTotals(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(defaultValue = "30") int days) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(commissionService.getDailyCommissionTotals(days)));
        }
        return ResponseEntity.ok(ApiResponse.ok(commissionService.getDailyCommissionTotals(days, hierarchy.adminIdsOfSuperAdmin(actor.getId()))));
    }

    @GetMapping("/totals/weekly")
    public ResponseEntity<ApiResponse<List<SuperAdminDtos.PlatformPeriodTotalDto>>> weeklyTotals(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(defaultValue = "12") int weeks) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(commissionService.getWeeklyCommissionTotals(weeks)));
        }
        return ResponseEntity.ok(ApiResponse.ok(commissionService.getWeeklyCommissionTotals(weeks, hierarchy.adminIdsOfSuperAdmin(actor.getId()))));
    }

    // ─── Split by the referred user's country ───────────────────────────────

    @GetMapping("/by-country/daily")
    public ResponseEntity<ApiResponse<List<SuperAdminDtos.CountryPeriodTotalDto>>> dailyByCountry(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(defaultValue = "30") int days) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(commissionService.getDailyByCountry(days)));
        }
        return ResponseEntity.ok(ApiResponse.ok(commissionService.getDailyByCountry(days, hierarchy.adminIdsOfSuperAdmin(actor.getId()))));
    }

    @GetMapping("/by-country/weekly")
    public ResponseEntity<ApiResponse<List<SuperAdminDtos.CountryPeriodTotalDto>>> weeklyByCountry(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(defaultValue = "12") int weeks) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(commissionService.getWeeklyByCountry(weeks)));
        }
        return ResponseEntity.ok(ApiResponse.ok(commissionService.getWeeklyByCountry(weeks, hierarchy.adminIdsOfSuperAdmin(actor.getId()))));
    }

    @GetMapping("/by-admin-country/daily")
    public ResponseEntity<ApiResponse<List<SuperAdminDtos.AdminCommissionCountryDto>>> dailyByAdminCountry(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(defaultValue = "30") int days) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(commissionService.getDailyByAdminAndCountry(days)));
        }
        return ResponseEntity.ok(ApiResponse.ok(commissionService.getDailyByAdminAndCountry(days, hierarchy.adminIdsOfSuperAdmin(actor.getId()))));
    }

    @GetMapping("/by-admin-country/weekly")
    public ResponseEntity<ApiResponse<List<SuperAdminDtos.AdminCommissionCountryDto>>> weeklyByAdminCountry(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(defaultValue = "12") int weeks) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(commissionService.getWeeklyByAdminAndCountry(weeks)));
        }
        return ResponseEntity.ok(ApiResponse.ok(commissionService.getWeeklyByAdminAndCountry(weeks, hierarchy.adminIdsOfSuperAdmin(actor.getId()))));
    }

    // ─── Combined report — one call, everything the analytics page needs ─────

    @GetMapping("/country-report/daily")
    public ResponseEntity<ApiResponse<SuperAdminDtos.CountrySplitReportDto>> dailyReport(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(defaultValue = "30") int days) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(countryReportService.buildDaily(days)));
        }
        return ResponseEntity.ok(ApiResponse.ok(countryReportService.buildDaily(days, hierarchy.subtreeWalletIdsBySuperAdmin(List.of(actor.getId())).getOrDefault(actor.getId(), Set.of()), hierarchy.adminIdsOfSuperAdmin(actor.getId()))));
    }

    @GetMapping("/country-report/weekly")
    public ResponseEntity<ApiResponse<SuperAdminDtos.CountrySplitReportDto>> weeklyReport(
            @org.springframework.security.core.annotation.AuthenticationPrincipal com.speedbet.api.user.User actor,
            @RequestParam(defaultValue = "12") int weeks) {
        if (isOwner(actor)) {
            return ResponseEntity.ok(ApiResponse.ok(countryReportService.buildWeekly(weeks)));
        }
        return ResponseEntity.ok(ApiResponse.ok(countryReportService.buildWeekly(weeks, hierarchy.subtreeWalletIdsBySuperAdmin(List.of(actor.getId())).getOrDefault(actor.getId(), Set.of()), hierarchy.adminIdsOfSuperAdmin(actor.getId()))));
    }
}
