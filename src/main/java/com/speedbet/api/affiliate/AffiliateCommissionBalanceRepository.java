package com.speedbet.api.affiliate;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AffiliateCommissionBalanceRepository extends JpaRepository<AffiliateCommissionBalance, UUID> {

    Optional<AffiliateCommissionBalance> findByUserId(UUID userId);

    /**
     * v244: commission balances for a SET of users in ONE query (was one
     * query per SA/admin in the owner stats endpoints).
     */
    List<AffiliateCommissionBalance> findByUserIdIn(Collection<UUID> userIds);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM AffiliateCommissionBalance b WHERE b.userId = :userId")
    Optional<AffiliateCommissionBalance> findByUserIdForUpdate(@Param("userId") UUID userId);

    /**
     * v266: lock the balance rows of a SET of admins in ONE query, in
     * userId order so concurrent settle/clear runs (and single-admin
     * pay, which locks one row) always take locks in a deterministic
     * order and cannot deadlock each other. Commission crediting takes
     * the same row lock (findByUserIdForUpdate), so a credit landing
     * mid-settle either commits before the lock (included in the
     * payable) or waits until the settle commits (lands on the zeroed
     * balance and stays owed). Callers must not pass an empty
     * collection.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM AffiliateCommissionBalance b WHERE b.userId IN :userIds ORDER BY b.userId")
    List<AffiliateCommissionBalance> findByUserIdInForUpdate(@Param("userIds") Collection<UUID> userIds);

    /**
     * All affiliates who currently have a positive commission balance ready for payout.
     * Used by the daily payout scheduler.
     */
    @Query("SELECT b FROM AffiliateCommissionBalance b WHERE b.balance > 0")
    List<AffiliateCommissionBalance> findAllWithPositiveBalance();

    /**
     * Minimum payout threshold — configurable per query so the scheduler
     * can pass in the configured minimum (e.g. GHS 10.00).
     */
    @Query("SELECT b FROM AffiliateCommissionBalance b WHERE b.balance >= :minAmount")
    List<AffiliateCommissionBalance> findAllEligibleForPayout(@Param("minAmount") BigDecimal minAmount);
}