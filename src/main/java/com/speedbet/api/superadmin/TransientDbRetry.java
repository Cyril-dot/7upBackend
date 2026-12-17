package com.speedbet.api.superadmin;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.ConcurrencyFailureException;

import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * v265: bounded retry for transient database conflicts on commission
 * money mutations (settle-all and its siblings).
 *
 * Production evidently runs SERIALIZABLE by default (no isolation is set
 * in code or config for these paths, yet settle-all aborted with an SSI
 * pivot error on 17 Dec 2026: SQLSTATE 40001, "could not serialize
 * access due to read/write dependencies among transactions"). Under SSI
 * a concurrent deposit/bet writing commission + wallet rows can abort a
 * settle-all that read/wrote overlapping rows. PostgreSQL's own hint is
 * the remedy: "The transaction might succeed if retried."
 *
 * The retry wraps the transactional service call from OUTSIDE, so every
 * attempt runs in a fresh transaction and re-reads current state. That
 * is what makes it safe: a serialization/deadlock abort rolls the whole
 * attempt back (entries marked paid, balance zeroed, payout record and
 * wallet audit row are one transaction), so nothing from a failed
 * attempt persists and a retry can never double-credit or
 * double-settle. After a successful settle, a repeat call finds no
 * unpaid entries and a zero balance and skips the admin.
 *
 * Only transient conflicts retry: SQLSTATE 40001 (serialization
 * failure) / 40P01 (deadlock) anywhere in the cause chain, or Spring's
 * ConcurrencyFailureException family. Business/validation errors fail
 * immediately, exactly as before.
 */
@Slf4j
final class TransientDbRetry {

    static final int MAX_ATTEMPTS = 5;

    /** Backoff before attempts 2..5 (ms), plus up to 100ms jitter each. */
    static long[] backoffMs = {100, 250, 500, 1000};

    private TransientDbRetry() {
    }

    static <T> T execute(String operationId, String label, Supplier<T> action) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return action.get();
            } catch (RuntimeException ex) {
                last = ex;
                if (!isTransientConflict(ex) || attempt == MAX_ATTEMPTS) {
                    throw ex;
                }
                long sleepMs = backoffMs[Math.min(attempt - 1, backoffMs.length - 1)]
                        + ThreadLocalRandom.current().nextLong(101);
                log.warn("commission.{}.transient-conflict operationId={} attempt={}/{} sqlState={} retryInMs={}",
                        label, operationId, attempt, MAX_ATTEMPTS, sqlStateOf(ex), sleepMs);
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
        throw last; // unreachable: loop either returns or throws
    }

    /**
     * True only for transient concurrency conflicts. Business errors
     * (IllegalArgumentException and friends) are never retried, even if
     * they somehow wrap a database cause.
     */
    static boolean isTransientConflict(Throwable ex) {
        if (ex instanceof IllegalArgumentException) {
            return false;
        }
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof ConcurrencyFailureException) {
                return true;
            }
            if (t instanceof SQLException sql
                    && ("40001".equals(sql.getSQLState()) || "40P01".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    /** First SQLSTATE found in the cause chain, for logging; null if none. */
    static String sqlStateOf(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }
}
