package com.speedbet.api.wallet;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * v252: backfill for the wallet-currency fix in UserService.register.
 *
 * Wallets were created with a hardcoded "GHS" for every user, so a Nigerian
 * user's wallet said GHS and the owner daily deposit series — which groups
 * by wallet currency — lumped ₦ deposits under GH₵. New wallets now carry
 * the user's own currency at registration; this one-shot, idempotent
 * UPDATE fixes the wallets that already exist, keyed off the user's
 * country the same way CountryUtils.normalize does ("NG", "NGA", "234",
 * "Nigeria..."). Ghanaian and unknown-country wallets are untouched.
 * Runs on boot, no manual SQL.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WalletCurrencyBackfill {

    private final JdbcTemplate jdbcTemplate;

    @jakarta.annotation.PostConstruct
    public void backfillNgnWallets() {
        int updated = jdbcTemplate.update(
                "UPDATE wallets w SET currency = 'NGN' " +
                "FROM users u " +
                "WHERE w.user_id = u.id " +
                "AND w.currency = 'GHS' " +
                "AND (UPPER(TRIM(u.country)) IN ('NG', 'NGA', '234') " +
                "OR UPPER(TRIM(u.country)) LIKE 'NIGERIA%')");
        if (updated > 0) {
            log.info("[WalletCurrencyBackfill] set {} existing Nigerian wallet(s) to NGN", updated);
        }
    }
}
