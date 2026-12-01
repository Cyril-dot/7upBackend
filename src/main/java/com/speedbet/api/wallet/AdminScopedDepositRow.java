package com.speedbet.api.wallet;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Lightweight JPQL constructor-projection: one deposit + the admin it
 * belongs to + the depositor's country. Bulk counterpart of {@link DepositRow}
 * for the commission /daily endpoint (v229) — one query loads every admin's
 * deposits, grouped by adminId in Java, instead of one 5-table join query
 * per admin.
 */
public record AdminScopedDepositRow(UUID adminId, Instant createdAt, String country, BigDecimal amount) {}
