package com.speedbet.api.referral;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ReferralLinkRepository extends JpaRepository<ReferralLink, UUID> {
    /**
     * v234: deterministic order — newest first, id as tie-break. Every caller
     * that picks "the" link (newestActiveLink, getLinksForAdmin, the SA
     * panels' findFirst) used to get Postgres's arbitrary row order, so once
     * an admin had two active links minted in the same millisecond the
     * displayed code flipped randomly between loads. Ordering here fixes
     * all of them at once; no caller depends on unordered order.
     */
    @Query("""
    SELECT l FROM ReferralLink l
    WHERE l.adminId = :adminId
    ORDER BY l.createdAt DESC, l.id DESC
    """)
    List<ReferralLink> findByAdminId(@Param("adminId") UUID adminId);

    /**
     * v229: bulk counterpart of {@link #findByAdminId} — all links for a set
     * of admins in ONE query, so the commission /daily endpoint stops
     * running one referral-links query per admin.
     */
    List<ReferralLink> findByAdminIdIn(Collection<UUID> adminIds);

    /**
     * v244: all links for a set of admins in ONE query, newest first — the
     * same ordering as findByAdminId, so "first active link" picks the same
     * link as the per-admin call did.
     */
    List<ReferralLink> findByAdminIdInOrderByCreatedAtDescIdDesc(Collection<UUID> adminIds);
    Optional<ReferralLink> findByCode(String code);
    Optional<ReferralLink> findByCodeAndActiveTrue(String code);



    // Add to ReferralLinkRepository
    List<ReferralLink> findByAdminIdAndIdNot(UUID adminId, UUID excludeLinkId);
    @Query("""
    SELECT l FROM ReferralLink l
    WHERE l.code = :code
      AND l.active = true
      AND (l.expiresAt IS NULL OR l.expiresAt > :now)
    """)
    Optional<ReferralLink> findValidByCode(@Param("code") String code, @Param("now") Instant now);
}
