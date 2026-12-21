package com.speedbet.api.common;

import java.math.BigDecimal;

/**
 * v272: pre-insert money bounds for every wallet movement.
 *
 * transactions.amount / balance_after and wallets.balance are
 * numeric(19,4): absolute value must stay below 10^15. Before v272 a
 * corrupt bet payout (GH₵100,842,000,000,000) reached the INSERT,
 * Postgres threw numeric-field-overflow, the settlement transaction
 * rolled back, the bet stayed PENDING, and the scheduled orphan
 * recovery retried — and failed — every run, forever.
 *
 * Every credit/debit now checks BEFORE touching the wallet:
 *  - amount present and strictly positive (a negative debit was a
 *    free credit; a negative credit silently drained a wallet);
 *  - amount within a sane single-movement bound (far above any real
 *    deposit, payout cap or commission settle on this platform);
 *  - resulting balance_after fits numeric(19,4).
 * A violation fails cleanly with a named AMOUNT_OVERFLOW /
 * INVALID_AMOUNT error — never a raw Postgres overflow, and never
 * inside a scheduled loop without the caller quarantining first
 * (see BetService.settleBet).
 */
public final class MoneyGuard {

    /** Largest absolute value numeric(19,4) can hold. */
    public static final BigDecimal NUMERIC_19_4_MAX = new BigDecimal("999999999999999.9999");

    /**
     * Sane bound for one wallet movement. The largest legitimate
     * credits are capped bet payouts (GH₵1.2M / ₦120M), deposits and
     * commission settles — all orders of magnitude below this.
     */
    public static final BigDecimal MAX_SINGLE_AMOUNT = new BigDecimal("1000000000000");

    private MoneyGuard() {}

    public static boolean fitsNumeric19_4(BigDecimal value) {
        return value != null && value.abs().compareTo(NUMERIC_19_4_MAX) <= 0;
    }

    /** True when the amount could ever be a legitimate wallet movement. */
    public static boolean isSaneAmount(BigDecimal amount) {
        return amount != null
                && amount.compareTo(BigDecimal.ZERO) > 0
                && amount.compareTo(MAX_SINGLE_AMOUNT) <= 0;
    }

    /** Throws a named ApiException when the amount is not sane. */
    public static void requireSaneAmount(BigDecimal amount, String what) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0)
            throw ApiException.badRequest("INVALID_AMOUNT: " + what
                    + " must be greater than zero (was " + amount + ").");
        if (amount.compareTo(MAX_SINGLE_AMOUNT) > 0)
            throw ApiException.unprocessable("AMOUNT_OVERFLOW: " + what + " " + amount
                    + " exceeds the sane bound " + MAX_SINGLE_AMOUNT
                    + " and was not processed. Needs manual review.");
    }

    /** Throws a named ApiException when balance_after would overflow numeric(19,4). */
    public static void requireBalanceFits(BigDecimal balanceAfter, String what) {
        if (!fitsNumeric19_4(balanceAfter))
            throw ApiException.unprocessable("AMOUNT_OVERFLOW: " + what
                    + " would take the wallet balance to " + balanceAfter
                    + ", outside numeric(19,4). Not processed. Needs manual review.");
    }
}
