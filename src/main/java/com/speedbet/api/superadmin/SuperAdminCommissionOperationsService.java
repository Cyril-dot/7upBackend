package com.speedbet.api.superadmin;

import com.speedbet.api.affiliate.AffiliateCommissionBalance;
import com.speedbet.api.affiliate.AffiliateCommissionBalanceRepository;
import com.speedbet.api.affiliate.AffiliateCommissionService;
import com.speedbet.api.affiliate.AffiliateWithdrawalRequest;
import com.speedbet.api.affiliate.AffiliateWithdrawalRepository;
import com.speedbet.api.affiliate.AffiliateWithdrawalStatus;
import com.speedbet.api.admin.CommissionLedgerEntry;
import com.speedbet.api.admin.CommissionLedgerEntryRepository;
import com.speedbet.api.referral.ReferralLink;
import com.speedbet.api.referral.ReferralLinkRepository;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRepository;
import com.speedbet.api.user.UserRole;
import com.speedbet.api.wallet.AdminDepositRow;
import com.speedbet.api.wallet.AdminScopedDepositRow;
import com.speedbet.api.wallet.DepositRow;
import com.speedbet.api.wallet.TransactionRepository;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletRepository;
import com.speedbet.api.wallet.WalletService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class SuperAdminCommissionOperationsService {
    private static final ZoneOffset REPORT_ZONE = ZoneOffset.UTC;

    /**
     * NGN → GHS peg used when a GHS-denominated total must include Nigerian
     * deposits. 1 GHS = 135 NGN (hardcoded approximation — same peg used by
     * ReferralService when crediting commission).
     */
    private static final BigDecimal NGN_PER_GHS = BigDecimal.valueOf(135);

    /** Convert a deposit amount to GHS using the depositor's country. */
    private static BigDecimal toGhs(BigDecimal amount, String country) {
        if (amount == null) return BigDecimal.ZERO;
        if (CountryUtils.NG.equals(CountryUtils.normalize(country))) {
            return amount.divide(NGN_PER_GHS, 2, RoundingMode.HALF_UP);
        }
        return amount;
    }

    private final UserRepository userRepo;
    private final ReferralLinkRepository referralLinkRepo;
    private final AffiliateCommissionBalanceRepository balanceRepo;
    private final AffiliateCommissionService commissionService;
    private final AffiliateWithdrawalRepository withdrawalRepo;
    private final TransactionRepository transactionRepo;
    private final WalletRepository walletRepo;
    private final WalletService walletService;
    private final CommissionLedgerEntryRepository ledgerRepo;

    @Transactional(readOnly = true)
    public List<SuperAdminCommissionOperationsDtos.DailyAdminCommissionDto> daily(LocalDate date, UUID adminId) {
        return daily(date, adminId, null);
    }

    /**
     * v228: {@code allowedAdminIds} scopes the computation BEFORE any
     * per-admin query runs. Null means all admins (site owner / legacy
     * callers); a non-null set means only those admins are loaded and
     * queried — the per-admin referral/deposit/ledger queries never run
     * for admins outside the caller's subtree. Response shape unchanged.
     */
    @Transactional(readOnly = true)
    public List<SuperAdminCommissionOperationsDtos.DailyAdminCommissionDto> daily(LocalDate date, UUID adminId,
            Set<UUID> allowedAdminIds) {
        try {
            return dailyInternal(date, adminId, allowedAdminIds);
        } catch (RuntimeException ex) {
            log.error("commission.daily.failed date={} adminId={} allowed={} type={} message={}", date, adminId,
                    allowedAdminIds == null ? "all" : allowedAdminIds.size(),
                    ex.getClass().getSimpleName(), ex.getMessage(), ex);
            throw ex;
        }
    }

    private List<SuperAdminCommissionOperationsDtos.DailyAdminCommissionDto> dailyInternal(LocalDate date, UUID adminId,
            Set<UUID> allowedAdminIds) {
        LocalDate reportDate = date == null ? LocalDate.now(REPORT_ZONE) : date;
        Instant from = reportDate.atStartOfDay(REPORT_ZONE).toInstant();
        Instant to = reportDate.plusDays(1).atStartOfDay(REPORT_ZONE).toInstant();

        List<User> admins = adminId == null
                ? (allowedAdminIds == null
                        ? userRepo.findAllByRole(UserRole.ADMIN)
                        : userRepo.findAllById(allowedAdminIds).stream()
                            .filter(u -> u.getRole() == UserRole.ADMIN).toList())
                : List.of(userRepo.findById(adminId)
                    .filter(u -> u.getRole() == UserRole.ADMIN)
                    .orElseThrow(() -> new IllegalArgumentException("Admin not found: " + adminId)));
        Map<UUID, AffiliateCommissionBalance> balances = balanceRepo.findAll().stream()
                .collect(Collectors.toMap(AffiliateCommissionBalance::getUserId, b -> b, (a, b) -> a));

        List<SuperAdminCommissionOperationsDtos.DailyAdminCommissionDto> result = new ArrayList<>();
        if (admins.isEmpty()) return result;

        // -- v229: bulk loads -------------------------------------------------
        // One query per data source for the WHOLE admin set, grouped by
        // adminId in memory. The per-admin loop below does NO queries — the
        // v228 version ran 3 queries per admin (~201 for a 67-admin branch).
        // Each bulk query mirrors its per-admin counterpart exactly (same
        // joins, same filters, same ordering), so the grouped rows are the
        // same rows v228 saw; the loop applies the same filters and the same
        // per-currency / earned maths, so the emitted rows are identical.
        List<UUID> adminIds = admins.stream().map(User::getId).toList();
        Map<UUID, List<ReferralLink>> linksByAdmin = referralLinkRepo.findByAdminIdIn(adminIds).stream()
                .collect(Collectors.groupingBy(ReferralLink::getAdminId, LinkedHashMap::new, Collectors.toList()));
        Map<UUID, List<AdminScopedDepositRow>> depositsByAdmin = transactionRepo.findDepositsByAdminsSince(adminIds, from).stream()
                .collect(Collectors.groupingBy(AdminScopedDepositRow::adminId, LinkedHashMap::new, Collectors.toList()));
        Map<UUID, List<CommissionLedgerEntry>> ledgerByAdmin = ledgerRepo.findByAdminIdsSince(adminIds, from).stream()
                .collect(Collectors.groupingBy(CommissionLedgerEntry::getAdminId, LinkedHashMap::new, Collectors.toList()));

        for (User admin : admins) {
            List<ReferralLink> links = linksByAdmin.getOrDefault(admin.getId(), List.of());
            BigDecimal rate = links.stream().map(ReferralLink::getCommissionPercent)
                    .filter(Objects::nonNull).findFirst().orElse(BigDecimal.ZERO);
            List<DepositRow> deposits = depositsByAdmin.getOrDefault(admin.getId(), List.of()).stream()
                    .filter(d -> d.createdAt() != null && !d.createdAt().isBefore(from) && d.createdAt().isBefore(to))
                    .map(d -> new DepositRow(d.createdAt(), d.country(), d.amount()))
                    .toList();
            List<CommissionLedgerEntry> ledger = ledgerByAdmin.getOrDefault(admin.getId(), List.of()).stream()
                    .filter(e -> e.getCreatedAt() != null && !e.getCreatedAt().isBefore(from)
                            && e.getCreatedAt().isBefore(to) && e.getPaidAt() == null)
                    .toList();
            AffiliateCommissionBalance balance = balances.get(admin.getId());
            BigDecimal balanceAmount = balance == null ? BigDecimal.ZERO : balance.getBalance();

            // -- Per-currency split -------------------------------------------------
            // Deposits carry the depositor's country, so they group cleanly by
            // currency. The commission ledger records every credit as GHS (see
            // ReferralService.attributeCommission), so per-currency commission
            // is derived with the same formula used at credit time:
            // deposit x rate / 100. One row is emitted per (admin, currency);
            // cedis and naira are never added together.
            Map<String, BigDecimal> depositsByCurrency = new LinkedHashMap<>();
            Map<String, Long> countsByCurrency = new LinkedHashMap<>();
            for (DepositRow d : deposits) {
                String currency = CountryUtils.currencyOf(CountryUtils.normalize(d.country()));
                depositsByCurrency.merge(currency, d.amount() == null ? BigDecimal.ZERO : d.amount(), BigDecimal::add);
                countsByCurrency.merge(currency, 1L, Long::sum);
            }
            boolean hasUnpaid = !ledger.isEmpty();
            if (depositsByCurrency.isEmpty()) {
                // No deposits today - preserve the previous single-row shape so
                // the admin still appears (the frontend hides zero-activity rows).
                String currency = ledger.stream().map(CommissionLedgerEntry::getCurrency).filter(Objects::nonNull)
                        .findFirst().orElse(balance != null ? balance.getCurrency()
                                : CountryUtils.currencyOf(CountryUtils.normalize(admin.getCountry())));
                BigDecimal earned = ledger.stream().map(CommissionLedgerEntry::getAmount).filter(Objects::nonNull)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                result.add(new SuperAdminCommissionOperationsDtos.DailyAdminCommissionDto(
                        reportDate, admin.getId(), admin.getEmail(), displayName(admin), rate, earned,
                        currency, balanceAmount, BigDecimal.ZERO, 0));
            } else {
                for (Map.Entry<String, BigDecimal> entry : depositsByCurrency.entrySet()) {
                    String currency = entry.getKey();
                    BigDecimal depositTotal = entry.getValue();
                    long depositCount = countsByCurrency.getOrDefault(currency, 0L);
                    BigDecimal earned = hasUnpaid
                            ? depositTotal.multiply(rate).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)
                            : BigDecimal.ZERO;
                    result.add(new SuperAdminCommissionOperationsDtos.DailyAdminCommissionDto(
                            reportDate, admin.getId(), admin.getEmail(), displayName(admin), rate, earned,
                            currency, balanceAmount, depositTotal, depositCount));
                }
            }
        }
        result.sort(Comparator.comparing(SuperAdminCommissionOperationsDtos.DailyAdminCommissionDto::adminEmail,
                Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        return result;
    }

    /**
     * Depositors for one admin on one UTC day, aggregated per user.
     * Uses the same UTC day window as {@link #dailyInternal} and the same
     * {@code findAdminDepositsBetween} query the admin-side daily summary
     * uses. Most-deposited first. Throws if the id is not an ADMIN.
     */
    @Transactional(readOnly = true)
    public List<SuperAdminCommissionOperationsDtos.AdminDailyDepositorDto> depositors(UUID adminId, LocalDate date) {
        LocalDate reportDate = date == null ? LocalDate.now(REPORT_ZONE) : date;
        Instant from = reportDate.atStartOfDay(REPORT_ZONE).toInstant();
        Instant to = reportDate.plusDays(1).atStartOfDay(REPORT_ZONE).toInstant();
        getAdmin(adminId);
        List<AdminDepositRow> rows = transactionRepo.findAdminDepositsBetween(adminId, from, to);
        Map<UUID, AdminDailyDepositorAccumulator> grouped = new LinkedHashMap<>();
        for (AdminDepositRow row : rows) {
            BigDecimal amount = row.amount() == null ? BigDecimal.ZERO : row.amount();
            grouped.computeIfAbsent(row.userId(), ignored -> new AdminDailyDepositorAccumulator(row)).add(amount);
        }
        // Most-deposited first. Ordering uses the GHS equivalent so a GH and
        // an NG depositor compare fairly; the returned depositTotal itself
        // stays in each depositor's original currency.
        return grouped.values().stream()
                .map(AdminDailyDepositorAccumulator::toDto)
                .sorted(Comparator.comparing((SuperAdminCommissionOperationsDtos.AdminDailyDepositorDto d) -> toGhs(d.depositTotal(), d.country()), Comparator.reverseOrder())
                        .thenComparing(SuperAdminCommissionOperationsDtos.AdminDailyDepositorDto::email, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .toList();
    }

    private static final class AdminDailyDepositorAccumulator {
        private final AdminDepositRow first;
        private BigDecimal total = BigDecimal.ZERO;
        private long count;
        private AdminDailyDepositorAccumulator(AdminDepositRow first) { this.first = first; }
        private void add(BigDecimal amount) { total = total.add(amount); count++; }
        private SuperAdminCommissionOperationsDtos.AdminDailyDepositorDto toDto() {
            // Currency comes from the depositor's own country; the total stays
            // in that original currency (never converted or combined).
            String currency = CountryUtils.currencyOf(CountryUtils.normalize(first.country()));
            return new SuperAdminCommissionOperationsDtos.AdminDailyDepositorDto(first.userId(), first.email(), first.firstName(),
                    first.lastName(), first.country(), currency, total, count);
        }
    }

    /**
     * Tops up one admin's commission for a UTC day so the amount credited for
     * that day equals referred deposits × the admin's current link rate.
     *
     * Why this does not simply call AffiliateCommissionService.creditCommission:
     * the CommissionLedgerAspect stamps every entry it writes with the instant
     * the credit happens, so a top-up for a past day would land in today's
     * reports — and a re-run for that past day would compute the same
     * shortfall again and double-pay. Instead this mirrors
     * creditCommission's balance update directly and writes the ledger entry
     * dated inside the target day, which keeps reconcile idempotent for any
     * date: a second run sees the top-up in the day's entries and adds zero.
     */
    @Transactional
    public SuperAdminCommissionOperationsDtos.ReconcileCommissionDto reconcile(UUID adminId, LocalDate date) {
        LocalDate reportDate = date == null ? LocalDate.now(REPORT_ZONE) : date;
        User admin = getAdmin(adminId);
        Instant from = reportDate.atStartOfDay(REPORT_ZONE).toInstant();
        Instant to = reportDate.plusDays(1).atStartOfDay(REPORT_ZONE).toInstant();

        BigDecimal rate = referralLinkRepo.findByAdminId(adminId).stream()
                .map(ReferralLink::getCommissionPercent)
                .filter(Objects::nonNull)
                .findFirst().orElse(BigDecimal.ZERO);

        BigDecimal totalDeposits = transactionRepo.findAdminDepositsBetween(adminId, from, to).stream()
                .map(row -> row.amount() == null ? BigDecimal.ZERO : row.amount())
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal expected = totalDeposits.multiply(rate)
                .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);

        List<CommissionLedgerEntry> unpaid = unpaidEntries(adminId, reportDate);
        BigDecimal credited = sum(unpaid);
        BigDecimal shortfall = expected.subtract(credited);

        AffiliateCommissionBalance balance = balanceRepo.findByUserId(adminId).orElse(null);
        String currency = unpaid.stream().map(CommissionLedgerEntry::getCurrency)
                .filter(Objects::nonNull).findFirst()
                .orElse(balance != null ? balance.getCurrency()
                        : CountryUtils.currencyOf(admin.getCountry()));

        BigDecimal toppedUp = BigDecimal.ZERO;
        if (shortfall.compareTo(BigDecimal.ZERO) > 0) {
            AffiliateCommissionBalance bal = balanceRepo.findByUserIdForUpdate(adminId)
                    .orElseGet(() -> balanceRepo.save(AffiliateCommissionBalance.builder()
                            .userId(adminId)
                            .currency(currency)
                            .build()));
            if (!bal.getCurrency().equalsIgnoreCase(currency))
                throw new IllegalArgumentException("Commission currency mismatch: expected "
                        + bal.getCurrency() + ", got " + currency);
            bal.setBalance(bal.getBalance().add(shortfall));
            bal.setTotalEarnedLifetime(bal.getTotalEarnedLifetime().add(shortfall));
            balanceRepo.save(bal);
            balance = bal;

            ledgerRepo.save(CommissionLedgerEntry.builder()
                    .adminId(adminId)
                    .amount(shortfall)
                    .currency(currency)
                    .createdAt(reportDate.atTime(12, 0).toInstant(REPORT_ZONE))
                    .build());
            toppedUp = shortfall;
        }

        log.info("commission.reconcile adminId={} date={} rate={} deposits={} expected={} credited={} toppedUp={}",
                adminId, reportDate, rate, totalDeposits, expected, credited, toppedUp);
        return new SuperAdminCommissionOperationsDtos.ReconcileCommissionDto(
                reportDate, adminId, admin.getEmail(), rate, totalDeposits, expected,
                credited, toppedUp, currency,
                balance == null ? BigDecimal.ZERO : balance.getBalance());
    }

    @Transactional
    public SuperAdminCommissionOperationsDtos.CommissionPayoutDto markPaid(UUID adminId, LocalDate date) {
        LocalDate reportDate = date == null ? LocalDate.now(REPORT_ZONE) : date;
        String operationId = UUID.randomUUID().toString();
        log.info("commission.pay.start operationId={} adminId={} date={}", operationId, adminId, reportDate);
        try {
            var result = settleOne(getAdmin(adminId), reportDate, operationId);
            log.info("commission.pay.success operationId={} adminId={} date={} amount={}", operationId, adminId, reportDate, result.amount());
            return result;
        } catch (RuntimeException ex) {
            log.error("commission.pay.failed operationId={} adminId={} date={} type={} message={}", operationId, adminId, reportDate, ex.getClass().getSimpleName(), ex.getMessage(), ex);
            throw ex;
        }
    }

    /**
     * Record a partial commission payment. Deducts {@code amount} from the
     * admin's commission balance (the "owed" amount) and creates a PROCESSED
     * payout record. When the balance reaches zero, all unpaid ledger entries
     * are marked paid so the daily report flips to Paid.
     */
    @Transactional
    public SuperAdminCommissionOperationsDtos.CommissionPayoutDto payPartial(UUID adminId, LocalDate date, BigDecimal amount) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Payment amount must be greater than zero");
        }
        LocalDate reportDate = date == null ? LocalDate.now(REPORT_ZONE) : date;
        String operationId = UUID.randomUUID().toString();
        log.info("commission.pay-partial.start operationId={} adminId={} date={} amount={}", operationId, adminId, reportDate, amount);
        try {
            User admin = getAdmin(adminId);
            AffiliateCommissionBalance balance = balanceRepo.findByUserIdForUpdate(admin.getId())
                    .orElseThrow(() -> new IllegalArgumentException("Commission balance not found for admin: " + admin.getId()));
            if (amount.compareTo(balance.getBalance()) > 0) {
                throw new IllegalArgumentException("Payment amount " + amount + " exceeds commission owed " + balance.getBalance());
            }

            Instant paidAt = Instant.now();
            BigDecimal newBalance = balance.getBalance().subtract(amount);
            balance.setBalance(newBalance);
            balance.setTotalPaidOutLifetime(balance.getTotalPaidOutLifetime().add(amount));
            balance.setLastPayoutAt(paidAt);

            // Balance fully cleared -> mark all unpaid ledger entries paid so
            // the daily report shows Paid for the affected days.
            if (newBalance.compareTo(BigDecimal.ZERO) == 0) {
                List<CommissionLedgerEntry> entries = ledgerRepo.findByAdminIdSince(admin.getId(), Instant.EPOCH).stream()
                        .filter(entry -> entry.getPaidAt() == null).toList();
                entries.forEach(entry -> entry.setPaidAt(paidAt));
                ledgerRepo.saveAll(entries);
                log.info("commission.pay-partial.ledger-cleared operationId={} adminId={} entries={}", operationId, adminId, entries.size());
            }
            balanceRepo.save(balance);

            String reference = "MANUAL-COMM-PAYOUT-" + admin.getId().toString().substring(0, 8).toUpperCase(Locale.ROOT)
                    + "-" + reportDate + "-" + paidAt.toEpochMilli();
            AffiliateWithdrawalRequest payout = withdrawalRepo.save(AffiliateWithdrawalRequest.builder()
                    .userId(admin.getId()).amount(amount).currency(balance.getCurrency())
                    .status(AffiliateWithdrawalStatus.PROCESSED).reference(reference)
                    .requestedAt(paidAt).processedAt(paidAt).build());
            if (walletRepo.findByUserId(admin.getId()).isPresent()) {
                walletService.recordExternalDebit(admin.getId(), amount, TxKind.AFFILIATE_COMMISSION_PAYOUT, reference,
                        Map.of("type", "manual_affiliate_commission_payout", "paidBy", "SUPER_ADMIN",
                                "commissionDate", reportDate.toString(), "withdrawalRequestId", payout.getId().toString()));
            }
            log.info("commission.pay-partial.success operationId={} adminId={} date={} amount={} remaining={}",
                    operationId, adminId, reportDate, amount, newBalance);
            return new SuperAdminCommissionOperationsDtos.CommissionPayoutDto(
                    payout.getId(), admin.getId(), admin.getEmail(), amount, balance.getCurrency(), reference,
                    payout.getStatus().name(), payout.getProcessedAt());
        } catch (RuntimeException ex) {
            log.error("commission.pay-partial.failed operationId={} adminId={} date={} amount={} type={} message={}",
                    operationId, adminId, reportDate, amount, ex.getClass().getSimpleName(), ex.getMessage(), ex);
            throw ex;
        }
    }

    @Transactional
    public SuperAdminCommissionOperationsDtos.ClearCommissionResult clearAll(LocalDate date) {
        LocalDate reportDate = date == null ? LocalDate.now(REPORT_ZONE) : date;
        Instant clearedAt = Instant.now();
        String operationId = UUID.randomUUID().toString();
        log.info("commission.clear.start operationId={} date={}", operationId, reportDate);
        BigDecimal total = BigDecimal.ZERO;
        List<UUID> ids = new ArrayList<>();
        for (User admin : userRepo.findAllByRole(UserRole.ADMIN)) {
            List<CommissionLedgerEntry> unpaid = unpaidEntries(admin.getId(), reportDate);
            BigDecimal amount = sum(unpaid);
            BigDecimal available = balanceRepo.findByUserId(admin.getId()).map(AffiliateCommissionBalance::getBalance).orElse(BigDecimal.ZERO);
            if (amount.compareTo(BigDecimal.ZERO) <= 0 || available.compareTo(BigDecimal.ZERO) <= 0) continue;
            var payout = settleOne(admin, reportDate, operationId);
            log.info("commission.clear.admin-success operationId={} adminId={} date={} amount={}", operationId, admin.getId(), reportDate, payout.amount());
            total = total.add(payout.amount());
            ids.add(admin.getId());
        }
        log.info("commission.clear.success operationId={} date={} admins={} amount={}", operationId, reportDate, ids.size(), total);
        return new SuperAdminCommissionOperationsDtos.ClearCommissionResult(ids.size(), total, ids, clearedAt);
    }

    /**
     * Preview of {@link #settleAll(Set)}: for each admin id, the payable is
     * the FULL balance (the owing) — v226: the owing settles too, so the
     * payable is NOT capped at the ledger sum. An admin counts if they have
     * unpaid entries OR a positive balance (either is something to settle);
     * only admins with neither are skipped. The preview totals match what
     * settleAll will actually pay. Payables are grouped by BALANCE currency;
     * currencies are never combined.
     */
    @Transactional(readOnly = true)
    public SuperAdminCommissionOperationsDtos.SettleAllPreviewDto previewSettleAll(Set<UUID> adminIds) {
        long adminsWithUnpaid = 0;
        long entriesUnpaid = 0;
        Map<String, BigDecimal> totalsByCurrency = new LinkedHashMap<>();
        if (adminIds != null) {
            for (UUID adminId : adminIds) {
                List<CommissionLedgerEntry> entries = ledgerRepo.findUnpaidByAdminId(adminId);
                AffiliateCommissionBalance balance = balanceRepo.findByUserId(adminId).orElse(null);
                BigDecimal available = balance == null || balance.getBalance() == null
                        ? BigDecimal.ZERO : balance.getBalance();
                if (entries.isEmpty() && available.compareTo(BigDecimal.ZERO) <= 0) continue;
                adminsWithUnpaid++;
                entriesUnpaid += entries.size();
                if (available.compareTo(BigDecimal.ZERO) > 0) {
                    totalsByCurrency.merge(balance.getCurrency(), available, BigDecimal::add);
                }
            }
        }
        return new SuperAdminCommissionOperationsDtos.SettleAllPreviewDto(adminsWithUnpaid, entriesUnpaid, totalsByCurrency);
    }

    /**
     * Settle ALL unpaid commission for each admin in {@code adminIds}, with
     * no date filter: every unpaid ledger entry for an admin is marked paid
     * AND the admin's full balance (the owing) is paid out, so after the
     * run nothing is owed and no unpaid entries remain — v226. The
     * settlement date (reference + metadata) is today (UTC). An admin is
     * settled when they have unpaid entries OR a positive balance; only
     * admins with neither are skipped, never thrown. If no admin has
     * anything to settle, returns an empty result instead of throwing.
     */
    @Transactional
    public SuperAdminCommissionOperationsDtos.SettleAllCommissionResult settleAll(Set<UUID> adminIds) {
        LocalDate settleDate = LocalDate.now(REPORT_ZONE);
        Instant settledAt = Instant.now();
        String operationId = UUID.randomUUID().toString();
        log.info("commission.settle-all.start operationId={} date={} admins={}", operationId, settleDate,
                adminIds == null ? 0 : adminIds.size());
        List<SuperAdminCommissionOperationsDtos.CommissionPayoutDto> payouts = new ArrayList<>();
        Map<String, BigDecimal> totalsByCurrency = new LinkedHashMap<>();
        long adminsSettled = 0;
        long entriesSettled = 0;
        if (adminIds != null) {
            List<User> admins = adminIds.stream()
                    .map(id -> userRepo.findById(id).filter(u -> u.getRole() == UserRole.ADMIN).orElse(null))
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(User::getEmail, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                    .toList();
            for (User admin : admins) {
                List<CommissionLedgerEntry> unpaid = ledgerRepo.findUnpaidByAdminId(admin.getId());
                BigDecimal available = balanceRepo.findByUserId(admin.getId())
                        .map(b -> b.getBalance() == null ? BigDecimal.ZERO : b.getBalance())
                        .orElse(BigDecimal.ZERO);
                if (unpaid.isEmpty() && available.compareTo(BigDecimal.ZERO) <= 0) continue;
                int entriesBefore = unpaid.size();
                var payout = settleAllOne(admin, settleDate, operationId);
                adminsSettled++;
                entriesSettled += entriesBefore;
                if (payout != null) {
                    log.info("commission.settle-all.admin-success operationId={} adminId={} date={} amount={}",
                            operationId, admin.getId(), settleDate, payout.amount());
                    payouts.add(payout);
                    totalsByCurrency.merge(payout.currency(), payout.amount(), BigDecimal::add);
                } else {
                    log.info("commission.settle-all.admin-cleared operationId={} adminId={} date={} entries={} (no payout, balance was zero)",
                            operationId, admin.getId(), settleDate, entriesBefore);
                }
            }
        }
        log.info("commission.settle-all.success operationId={} date={} admins={} entries={} payouts={}",
                operationId, settleDate, adminsSettled, entriesSettled, payouts.size());
        return new SuperAdminCommissionOperationsDtos.SettleAllCommissionResult(
                adminsSettled, entriesSettled, totalsByCurrency, payouts, settledAt);
    }

    /**
     * Settles one admin for settle-all: marks ALL unpaid entries paid and
     * pays out the admin's FULL balance (the owing) — v226: the owing
     * settles too, so the payable is NOT capped at the ledger sum and the
     * balance ends at zero. Never throws for a missing/zero balance: when
     * there is nothing to pay out, the entries are still cleared and null
     * is returned (no payout record). Callers pre-check and skip admins
     * with neither unpaid entries nor a positive balance.
     */
    private SuperAdminCommissionOperationsDtos.CommissionPayoutDto settleAllOne(User admin, LocalDate settleDate, String operationId) {
        List<CommissionLedgerEntry> entries = ledgerRepo.findUnpaidByAdminId(admin.getId());
        BigDecimal amount = sum(entries);
        AffiliateCommissionBalance balance = balanceRepo.findByUserIdForUpdate(admin.getId()).orElse(null);
        BigDecimal available = balance == null || balance.getBalance() == null
                ? BigDecimal.ZERO : balance.getBalance();
        log.info("commission.settle-all.inspect operationId={} adminId={} date={} entries={} ledgerAmount={} balance={}", operationId, admin.getId(), settleDate, entries.size(), amount, available);
        if (available.compareTo(amount) != 0) {
            log.warn("commission.settle-all.balance-vs-ledger operationId={} adminId={} date={} ledgerAmount={} balance={} — paying full balance",
                    operationId, admin.getId(), settleDate, amount, available);
        }

        Instant paidAt = Instant.now();
        if (!entries.isEmpty()) {
            entries.forEach(entry -> entry.setPaidAt(paidAt));
            ledgerRepo.saveAll(entries);
        }
        if (balance == null || available.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        BigDecimal payable = available;
        balance.setBalance(BigDecimal.ZERO);
        balance.setTotalPaidOutLifetime(balance.getTotalPaidOutLifetime().add(payable));
        balance.setLastPayoutAt(paidAt);
        balanceRepo.save(balance);

        String reference = "MANUAL-COMM-PAYOUT-" + admin.getId().toString().substring(0, 8).toUpperCase(Locale.ROOT)
                + "-" + settleDate + "-" + paidAt.toEpochMilli();
        AffiliateWithdrawalRequest payout = withdrawalRepo.save(AffiliateWithdrawalRequest.builder()
                .userId(admin.getId()).amount(payable).currency(balance.getCurrency())
                .status(AffiliateWithdrawalStatus.PROCESSED).reference(reference)
                .requestedAt(paidAt).processedAt(paidAt).build());
        if (walletRepo.findByUserId(admin.getId()).isPresent()) {
            walletService.recordExternalDebit(admin.getId(), payable, TxKind.AFFILIATE_COMMISSION_PAYOUT, reference,
                    Map.of("type", "manual_affiliate_commission_payout", "paidBy", "SUPER_ADMIN",
                            "commissionDate", settleDate.toString(), "withdrawalRequestId", payout.getId().toString()));
        }
        return new SuperAdminCommissionOperationsDtos.CommissionPayoutDto(
                payout.getId(), admin.getId(), admin.getEmail(), payable, balance.getCurrency(), reference,
                payout.getStatus().name(), payout.getProcessedAt());
    }

    private SuperAdminCommissionOperationsDtos.CommissionPayoutDto settleOne(User admin, LocalDate reportDate, String operationId) {
        List<CommissionLedgerEntry> entries = unpaidEntries(admin.getId(), reportDate);
        BigDecimal amount = sum(entries);
        log.info("commission.settle.inspect operationId={} adminId={} date={} entries={} amount={}", operationId, admin.getId(), reportDate, entries.size(), amount);
        if (amount.compareTo(BigDecimal.ZERO) <= 0)
            throw new IllegalArgumentException("Admin has no unpaid commission for " + reportDate);

        AffiliateCommissionBalance balance = balanceRepo.findByUserIdForUpdate(admin.getId())
                .orElseThrow(() -> new IllegalArgumentException("Commission balance not found for admin: " + admin.getId()));
        log.info("commission.settle.balance operationId={} adminId={} balance={} selectedAmount={} walletPresent={}", operationId, admin.getId(), balance.getBalance(), amount, walletRepo.findByUserId(admin.getId()).isPresent());
        BigDecimal payable = balance.getBalance().min(amount);
        if (balance.getBalance().compareTo(amount) < 0) {
            log.warn("commission.settle.balance-mismatch operationId={} adminId={} date={} ledgerAmount={} balance={} payable={}",
                    operationId, admin.getId(), reportDate, amount, balance.getBalance(), payable);
        }

        Instant paidAt = Instant.now();
        entries.forEach(entry -> entry.setPaidAt(paidAt));
        ledgerRepo.saveAll(entries);
        balance.setBalance(balance.getBalance().subtract(payable));
        balance.setTotalPaidOutLifetime(balance.getTotalPaidOutLifetime().add(payable));
        balance.setLastPayoutAt(paidAt);
        balanceRepo.save(balance);

        String reference = "MANUAL-COMM-PAYOUT-" + admin.getId().toString().substring(0, 8).toUpperCase(Locale.ROOT)
                + "-" + reportDate + "-" + paidAt.toEpochMilli();
        AffiliateWithdrawalRequest payout = withdrawalRepo.save(AffiliateWithdrawalRequest.builder()
                .userId(admin.getId()).amount(payable).currency(balance.getCurrency())
                .status(AffiliateWithdrawalStatus.PROCESSED).reference(reference)
                .requestedAt(paidAt).processedAt(paidAt).build());
        if (walletRepo.findByUserId(admin.getId()).isPresent()) {
            walletService.recordExternalDebit(admin.getId(), payable, TxKind.AFFILIATE_COMMISSION_PAYOUT, reference,
                    Map.of("type", "manual_affiliate_commission_payout", "paidBy", "SUPER_ADMIN",
                            "commissionDate", reportDate.toString(), "withdrawalRequestId", payout.getId().toString()));
        }
        return new SuperAdminCommissionOperationsDtos.CommissionPayoutDto(
                payout.getId(), admin.getId(), admin.getEmail(), payable, balance.getCurrency(), reference,
                payout.getStatus().name(), payout.getProcessedAt());
    }

    private List<CommissionLedgerEntry> unpaidEntries(UUID adminId, LocalDate date) {
        Instant from = date.atStartOfDay(REPORT_ZONE).toInstant();
        Instant to = date.plusDays(1).atStartOfDay(REPORT_ZONE).toInstant();
        return ledgerRepo.findUnpaidByAdminIdBetween(adminId, from, to);
    }

    private BigDecimal sum(List<CommissionLedgerEntry> entries) {
        return entries.stream().map(CommissionLedgerEntry::getAmount).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private User getAdmin(UUID adminId) {
        return userRepo.findById(adminId)
                .filter(u -> u.getRole() == UserRole.ADMIN)
                .orElseThrow(() -> new IllegalArgumentException("Admin not found: " + adminId));
    }

    private String displayName(User user) {
        String first = user.getFirstName() == null ? "" : user.getFirstName().trim();
        String last = user.getLastName() == null ? "" : user.getLastName().trim();
        String name = (first + " " + last).trim();
        return name.isBlank() ? user.getEmail() : name;
    }
}
