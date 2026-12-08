package com.speedbet.api.referral;

import com.speedbet.api.user.UserRole;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ReferralRepository extends JpaRepository<Referral, UUID> {

    Optional<Referral> findByUserId(UUID userId);

    List<Referral> findByLinkId(UUID linkId);

    List<Referral> findByLinkIdIn(java.util.Collection<UUID> linkIds);

    /**
     * v244: subtree referred-user counts per super admin in ONE query (was one
     * query per admin per SA in every owner dashboard). Joins referrals &rarr;
     * links &rarr; admins; counts DISTINCT referred users per SA. Matches
     * HierarchyService.subtreeUserIds() semantics exactly: ALL links, active
     * or not, no other filter. Rows only exist for SAs with at least one
     * referred user; missing SA = 0.
     */
    @Query("""
        SELECT a.createdByAdminId, COUNT(DISTINCT r.userId)
        FROM Referral r, ReferralLink l, com.speedbet.api.user.User a
        WHERE r.linkId = l.id AND l.adminId = a.id
          AND a.role = :role AND a.createdByAdminId IN :saIds
        GROUP BY a.createdByAdminId
        """)
    List<Object[]> countSubtreeUsersBySuperAdmin(@Param("role") UserRole role,
            @Param("saIds") Collection<UUID> saIds);

    /**
     * v253: (superAdminId, referredUserRawCountry, distinctUserCount) in ONE
     * query — the country-filtered counterpart of
     * countSubtreeUsersBySuperAdmin. Same joins and semantics (ALL links,
     * active or not), plus a join to the referred user so the caller's
     * country can be grouped. Callers normalise the raw country with
     * CountryUtils.normalize and sum the matching bucket.
     */
    @Query("""
        SELECT a.createdByAdminId, u.country, COUNT(DISTINCT r.userId)
        FROM Referral r, ReferralLink l, com.speedbet.api.user.User a, com.speedbet.api.user.User u
        WHERE r.linkId = l.id AND l.adminId = a.id AND r.userId = u.id
          AND a.role = :role AND a.createdByAdminId IN :saIds
        GROUP BY a.createdByAdminId, u.country
        """)
    List<Object[]> countSubtreeUsersBySuperAdminGroupedByCountry(@Param("role") UserRole role,
            @Param("saIds") Collection<UUID> saIds);

    @Query("SELECT r FROM Referral r WHERE r.linkId IN " +
            "(SELECT l.id FROM ReferralLink l WHERE l.adminId = :adminId)")
    List<Referral> findByAdminId(@Param("adminId") UUID adminId);

    @Query("SELECT COALESCE(SUM(r.lifetimeCommission),0) FROM Referral r WHERE r.linkId IN " +
            "(SELECT l.id FROM ReferralLink l WHERE l.adminId = :adminId)")
    BigDecimal totalCommissionByAdmin(@Param("adminId") UUID adminId);

    // Joins referrals → users so the admin dashboard gets full user info in one query
    @Query("""
        SELECT new com.speedbet.api.referral.ReferredUserDTO(
            u.id,
            u.firstName,
            u.lastName,
            u.email,
            u.country,
            u.createdAt,
            r.lifetimeStake,
            r.lifetimeCommission,
            (SELECT COUNT(t.id)
             FROM com.speedbet.api.wallet.Transaction t, com.speedbet.api.wallet.Wallet w
             WHERE t.walletId = w.id
               AND w.userId = u.id
               AND t.kind = com.speedbet.api.wallet.TxKind.DEPOSIT
               AND t.status = 'COMPLETED'),
            (SELECT COALESCE(SUM(t.amount), 0)
             FROM com.speedbet.api.wallet.Transaction t, com.speedbet.api.wallet.Wallet w
             WHERE t.walletId = w.id
               AND w.userId = u.id
               AND t.kind = com.speedbet.api.wallet.TxKind.DEPOSIT
               AND t.status = 'COMPLETED')
        )
        FROM Referral r
        JOIN com.speedbet.api.user.User u ON u.id = r.userId
        WHERE r.linkId IN (
            SELECT l.id FROM ReferralLink l WHERE l.adminId = :adminId
        )
        ORDER BY u.createdAt DESC
    """)
    List<ReferredUserDTO> findReferredUserDTOsByAdminId(@Param("adminId") UUID adminId);
}