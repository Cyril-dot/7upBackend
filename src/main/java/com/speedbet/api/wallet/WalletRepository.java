package com.speedbet.api.wallet;

import com.speedbet.api.user.UserRole;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface WalletRepository extends JpaRepository<Wallet, UUID> {
    Optional<Wallet> findByUserId(UUID userId);

    List<Wallet> findAllByUserIdIn(java.util.Collection<UUID> userIds);

    /**
     * v244: (superAdminId, walletId) pairs for wallets of referred users in
     * each SA's subtree, ONE query for the whole SA set (was one links query
     * per admin + one referrals query + one wallets query per SA).
     */
    @Query("""
        SELECT a.createdByAdminId, w.id
        FROM Wallet w, Referral r, ReferralLink l, com.speedbet.api.user.User a
        WHERE w.userId = r.userId AND r.linkId = l.id AND l.adminId = a.id
          AND a.role = :role AND a.createdByAdminId IN :saIds
        """)
    List<Object[]> findSubtreeWalletPairsBySuperAdmin(@Param("role") UserRole role,
            @Param("saIds") Collection<UUID> saIds);

    /**
     * v244: (superAdminId, walletId) pairs for the admins' own wallets, ONE
     * query. Subtree wallets = referred users' wallets + admins' own wallets
     * (see HierarchyService.subtreeWalletIds).
     */
    @Query("""
        SELECT a.createdByAdminId, w.id
        FROM Wallet w, com.speedbet.api.user.User a
        WHERE w.userId = a.id
          AND a.role = :role AND a.createdByAdminId IN :saIds
        """)
    List<Object[]> findAdminWalletPairsBySuperAdmin(@Param("role") UserRole role,
            @Param("saIds") Collection<UUID> saIds);
}
