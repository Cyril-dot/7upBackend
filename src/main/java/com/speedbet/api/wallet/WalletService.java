package com.speedbet.api.wallet;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.MoneyGuard;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class WalletService {

    private final WalletRepository walletRepo;
    private final TransactionRepository txRepo;
    private final EntityManager em;

    public Wallet getWallet(UUID userId) {
        return walletRepo.findByUserId(userId)
                .orElseThrow(() -> ApiException.notFound("Wallet not found"));
    }

    // ── ADDED ────────────────────────────────────────────────────────
    // Everything below this line is new. Nothing above it was touched.

    /** Convenience read — same lookup as getWallet(), just returns the balance directly. */
    public BigDecimal getBalance(UUID userId) {
        return getWallet(userId).getBalance();
    }

    /**
     * Lean debit for callers that don't have a provider reference or extra
     * metadata to attach (e.g. an in-game stake). Delegates to the full
     * debit() below, so it gets the same SERIALIZABLE isolation, pessimistic
     * row lock, and insufficient-balance check — this is not a separate
     * code path, just a shorter call for the common case.
     */
    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Transaction debit(UUID userId, BigDecimal amount, TxKind kind) {
        return debit(userId, amount, kind, null, Map.of());
    }

    /** Lean credit counterpart — e.g. a game payout with no external provider ref. */
    @Transactional
    public Transaction credit(UUID userId, BigDecimal amount, TxKind kind) {
        return credit(userId, amount, kind, null, Map.of());
    }

    // ── END ADDED ────────────────────────────────────────────────────

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Transaction debit(UUID userId, BigDecimal amount, TxKind kind,
                             String providerRef, Map<String, Object> metadata) {
        // v272: bound-check before any insert (see MoneyGuard).
        MoneyGuard.requireSaneAmount(amount, "debit amount");
        var wallet = em.find(Wallet.class,
                walletRepo.findByUserId(userId).orElseThrow().getId(),
                LockModeType.PESSIMISTIC_WRITE);

        if (wallet.getBalance().compareTo(amount) < 0)
            throw ApiException.unprocessable("Insufficient balance");

        // v272: exact arithmetic (DECIMAL64 silently rounded past 16
        // significant digits) + balance_after must fit numeric(19,4).
        var newBalance = wallet.getBalance().subtract(amount);
        MoneyGuard.requireBalanceFits(newBalance, "debit");
        wallet.setBalance(newBalance);

        return txRepo.save(Transaction.builder()
                .walletId(wallet.getId())
                .kind(kind)
                .amount(amount.negate())
                .balanceAfter(wallet.getBalance())
                .providerRef(providerRef)
                .metadata(metadata)
                .build());
    }

    /** True when a transaction with this provider reference has already been recorded. */
    public boolean alreadyProcessed(String providerRef) {
        return providerRef != null && txRepo.existsByProviderRef(providerRef);
    }

    /**
     * v254: amount of the DEPOSIT already credited under this provider ref,
     * or empty when nothing was credited yet. The status endpoints use this
     * as a DB short-circuit: a ref with a DEPOSIT row here is already paid,
     * so the poll can answer success without another provider retrieve
     * (and without resolving/decrypting gateway keys). Same semantics as
     * the idempotency check in credit(): only a row this credit path wrote
     * counts — other kinds sharing a ref never short-circuit.
     */
    public java.util.Optional<BigDecimal> creditedDepositAmount(String providerRef) {
        if (providerRef == null) return java.util.Optional.empty();
        return txRepo.findByProviderRef(providerRef)
                .filter(tx -> tx.getKind() == TxKind.DEPOSIT)
                .map(Transaction::getAmount);
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Transaction credit(UUID userId, BigDecimal amount, TxKind kind,
                              String providerRef, Map<String, Object> metadata) {
        // v272: bound-check before any insert (see MoneyGuard) — an
        // absurd credit fails here with AMOUNT_OVERFLOW, never as a
        // raw Postgres numeric overflow inside a scheduled loop.
        MoneyGuard.requireSaneAmount(amount, "credit amount");
        // Lock the wallet row FIRST (same pattern as debit): concurrent credits
        // for this wallet serialise here, so the provider-ref check below can
        // no longer be raced. Before this, two duplicate webhook deliveries a
        // few ms apart both passed existsByProviderRef under a plain
        // transaction, wrote duplicate DEPOSIT rows, and BOTH triggered
        // referral commission — a double credit + double commission.
        var wallet = em.find(Wallet.class,
                walletRepo.findByUserId(userId)
                        .orElseThrow(() -> ApiException.notFound("Wallet not found")).getId(),
                LockModeType.PESSIMISTIC_WRITE);

        // Idempotency check — race-free under the wallet lock + SERIALIZABLE.
        if (providerRef != null && txRepo.existsByProviderRef(providerRef))
            throw ApiException.conflict("Transaction already processed: " + providerRef);

        var newBalance = wallet.getBalance().add(amount);
        MoneyGuard.requireBalanceFits(newBalance, "credit");
        wallet.setBalance(newBalance);
        walletRepo.save(wallet);

        return txRepo.save(Transaction.builder()
                .walletId(wallet.getId())
                .kind(kind)
                .amount(amount)
                .balanceAfter(wallet.getBalance())
                .providerRef(providerRef)
                .metadata(metadata)
                .build());
    }

    /**
     * Record an audit-only transaction for money collected externally by a gateway.
     *
     * The wallet balance is NOT mutated — the gateway took the funds directly.
     * This exists purely so the transaction log has a row that reconciles against
     * the gateway dashboard (e.g. the GHS 200 admin upgrade fee).
     *
     * Idempotent: if providerRef already exists in the transaction table the
     * existing row is returned silently — safe for webhook retries.
     *
     * amount is stored as a negative value (matching the debit convention) so
     * reporting queries that sum amounts produce correct totals.
     */
    @Transactional
    public Transaction recordExternalDebit(UUID userId, BigDecimal amount, TxKind kind,
                                           String providerRef, Map<String, Object> metadata) {
        MoneyGuard.requireSaneAmount(amount, "external debit amount");
        // Idempotency — same guard pattern as credit()
        if (providerRef != null && txRepo.existsByProviderRef(providerRef)) {
            return txRepo.findByProviderRef(providerRef)
                    .orElseThrow(() -> ApiException.internal("Idempotency read failed for ref: " + providerRef));
        }

        var wallet = walletRepo.findByUserId(userId)
                .orElseThrow(() -> ApiException.notFound("Wallet not found"));

        // No balance mutation — external provider already collected the funds.
        // balanceAfter reflects the current balance unchanged so the audit row
        // is accurate at the time of recording.
        return txRepo.save(Transaction.builder()
                .walletId(wallet.getId())
                .kind(kind)
                .amount(amount.negate())      // negative = money left the user, matches debit convention
                .balanceAfter(wallet.getBalance())
                .providerRef(providerRef)
                .metadata(metadata)
                .build());
    }

    public Page<Transaction> getTransactions(UUID userId, Pageable pageable) {
        var wallet = getWallet(userId);
        return txRepo.findByWalletIdOrderByCreatedAtDesc(wallet.getId(), pageable);
    }
}