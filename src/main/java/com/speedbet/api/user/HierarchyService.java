package com.speedbet.api.user;

import com.speedbet.api.referral.ReferralLinkRepository;
import com.speedbet.api.referral.ReferralRepository;
import com.speedbet.api.superadmin.CountryUtils;
import com.speedbet.api.wallet.WalletRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * The ownership tree, in one place:
 *
 *   SITE_OWNER ──createdByAdminId──▶ SUPER_ADMIN ──createdByAdminId──▶ ADMIN
 *   ──referral link──▶ USER
 *
 * A super admin's SUBTREE is: their admins + every user who signed up
 * through one of those admins' referral links. Every super-admin-scoped
 * query and guard in the codebase goes through here, so "whose data is
 * this" can never drift between endpoints.
 *
 * The SITE OWNER is deliberately NOT part of any subtree: the owner sees
 * the whole platform (unscoped queries), never a filtered view.
 */
@Service
@RequiredArgsConstructor
public class HierarchyService {

    private final UserRepository userRepo;
    private final ReferralLinkRepository linkRepo;
    private final ReferralRepository referralRepo;
    private final WalletRepository walletRepo;

    /** Admins created by one super admin. */
    public List<User> adminsOfSuperAdmin(UUID superAdminId) {
        return userRepo.findByRoleAndCreatedByAdminId(UserRole.ADMIN, superAdminId);
    }

    /** Ids of the admins created by one super admin. */
    public Set<UUID> adminIdsOfSuperAdmin(UUID superAdminId) {
        return adminsOfSuperAdmin(superAdminId).stream()
                .map(User::getId).collect(Collectors.toSet());
    }

    /** Super admins created by one site owner. */
    public List<User> superAdminsOfOwner(UUID ownerId) {
        return userRepo.findByRoleAndCreatedByAdminId(UserRole.SUPER_ADMIN, ownerId);
    }

    /**
     * Every end-user inside a super admin's subtree: users attributed to a
     * referral link owned by one of the super admin's admins.
     * v248: batched — ONE links query for ALL the SA's admins (was one
     * findByAdminId per admin, so the SA Users tab ran 2 + N queries before
     * the paged query even started and timed out on the slow host).
     */
    public Set<UUID> subtreeUserIds(UUID superAdminId) {
        return subtreeUserIdsForAdmins(adminIdsOfSuperAdmin(superAdminId));
    }

    /** Same as subtreeUserIds, but reuses an already-fetched admin set. */
    private Set<UUID> subtreeUserIdsForAdmins(Set<UUID> adminIds) {
        if (adminIds == null || adminIds.isEmpty()) return Set.of();
        List<UUID> linkIds = linkRepo.findByAdminIdIn(adminIds).stream()
                .map(l -> l.getId()).toList();
        if (linkIds.isEmpty()) return Set.of();
        return referralRepo.findByLinkIdIn(linkIds).stream()
                .map(r -> r.getUserId()).collect(Collectors.toSet());
    }

    /**
     * Everyone a super admin may see as a "user": subtree users + own admins.
     * v248: the admin list is fetched ONCE and reused (was fetched again
     * inside subtreeUserIds, so visibleUserIds ran 2 + N queries).
     */
    public Set<UUID> visibleUserIds(UUID superAdminId) {
        Set<UUID> adminIds = adminIdsOfSuperAdmin(superAdminId);
        Set<UUID> ids = new HashSet<>(subtreeUserIdsForAdmins(adminIds));
        ids.addAll(adminIds);
        return ids;
    }

    /** Wallets belonging to everyone in the subtree (users + admins). */
    public Set<UUID> subtreeWalletIds(UUID superAdminId) {
        Set<UUID> userIds = visibleUserIds(superAdminId);
        if (userIds.isEmpty()) return Set.of();
        return walletRepo.findAllByUserIdIn(userIds).stream()
                .map(w -> w.getId()).collect(Collectors.toSet());
    }

    public long subtreeUserCount(UUID superAdminId) {
        return subtreeUserIds(superAdminId).size();
    }

    // ─── v244: batched counterparts ─────────────────────────────────────────
    // The owner dashboards called the single-SA methods above once per SA
    // (and the link lookup once per admin), so the dashboard ran 10 + 3S + A
    // queries and timed out on the slow host. These run ONE query per count
    // for the WHOLE SA set. Semantics are identical to the single-SA methods;
    // a missing SA simply has no row, which callers read as 0 / empty.

    /** Admin counts per super admin, ONE query for the whole set. */
    public Map<UUID, Long> adminCountsBySuperAdmin(Collection<UUID> saIds) {
        if (saIds == null || saIds.isEmpty()) return Map.of();
        Map<UUID, Long> out = new HashMap<>();
        for (Object[] row : userRepo.countByRoleAndCreatedByAdminIdIn(UserRole.ADMIN, saIds)) {
            out.put((UUID) row[0], (Long) row[1]);
        }
        return out;
    }

    /** Subtree referred-user counts per super admin, ONE query for the whole set. */
    public Map<UUID, Long> subtreeUserCountsBySuperAdmin(Collection<UUID> saIds) {
        if (saIds == null || saIds.isEmpty()) return Map.of();
        Map<UUID, Long> out = new HashMap<>();
        for (Object[] row : referralRepo.countSubtreeUsersBySuperAdmin(UserRole.ADMIN, saIds)) {
            out.put((UUID) row[0], (Long) row[1]);
        }
        return out;
    }

    // ─── v253: country-filtered counterparts ───────────────────────────────
    // Same ONE-query-per-count batching as the v244 helpers above, but the
    // queries group by the raw country column as well; the bucket is summed
    // here in Java via CountryUtils.normalize because the DB cannot
    // normalise the free-text country column ("Ghana" / "GH" / "233" are
    // all the same bucket). A null/blank country normalises to UNKNOWN and
    // is never counted for GH or NG. Missing (SA, country) pair = 0.

    /** Subtree referred-user counts per super admin, ONLY users of the given country (GH/NG). */
    public Map<UUID, Long> subtreeUserCountsBySuperAdmin(Collection<UUID> saIds, String country) {
        if (saIds == null || saIds.isEmpty()) return Map.of();
        Map<UUID, Long> out = new HashMap<>();
        for (Object[] row : referralRepo.countSubtreeUsersBySuperAdminGroupedByCountry(UserRole.ADMIN, saIds)) {
            if (country.equals(CountryUtils.normalize((String) row[1]))) {
                out.merge((UUID) row[0], (Long) row[2], Long::sum);
            }
        }
        return out;
    }

    /** Admin counts per super admin, ONLY admins of the given country (GH/NG). */
    public Map<UUID, Long> adminCountsBySuperAdmin(Collection<UUID> saIds, String country) {
        if (saIds == null || saIds.isEmpty()) return Map.of();
        Map<UUID, Long> out = new HashMap<>();
        for (Object[] row : userRepo.countByRoleAndCreatedByAdminIdInGroupedByCountry(UserRole.ADMIN, saIds)) {
            if (country.equals(CountryUtils.normalize((String) row[1]))) {
                out.merge((UUID) row[0], (Long) row[2], Long::sum);
            }
        }
        return out;
    }

    /** Platform-wide user count, ONLY users of the given country (GH/NG). Site-owner branch of /metrics. */
    public long countUsersByCountry(String country) {
        long total = 0;
        for (Object[] row : userRepo.countAllGroupedByCountry()) {
            if (country.equals(CountryUtils.normalize((String) row[0]))) {
                total += (Long) row[1];
            }
        }
        return total;
    }

    /** Platform-wide admin count, ONLY admins of the given country (GH/NG). Site-owner branch of /metrics. */
    public long countAdminsByCountry(String country) {
        long total = 0;
        for (Object[] row : userRepo.countByRoleGroupedByCountry(UserRole.ADMIN)) {
            if (country.equals(CountryUtils.normalize((String) row[0]))) {
                total += (Long) row[1];
            }
        }
        return total;
    }

    /** Admins per super admin, ONE query for the whole set. */
    public Map<UUID, List<User>> adminsBySuperAdmin(Collection<UUID> saIds) {
        if (saIds == null || saIds.isEmpty()) return Map.of();
        Map<UUID, List<User>> out = new HashMap<>();
        for (User a : userRepo.findByRoleAndCreatedByAdminIdIn(UserRole.ADMIN, saIds)) {
            out.computeIfAbsent(a.getCreatedByAdminId(), k -> new ArrayList<>()).add(a);
        }
        return out;
    }

    /**
     * Subtree wallet ids per super admin, TWO queries for the whole set
     * (referred users' wallets + admins' own wallets). Same semantics as
     * subtreeWalletIds().
     */
    public Map<UUID, Set<UUID>> subtreeWalletIdsBySuperAdmin(Collection<UUID> saIds) {
        if (saIds == null || saIds.isEmpty()) return Map.of();
        Map<UUID, Set<UUID>> out = new HashMap<>();
        for (Object[] row : walletRepo.findSubtreeWalletPairsBySuperAdmin(UserRole.ADMIN, saIds)) {
            out.computeIfAbsent((UUID) row[0], k -> new HashSet<>()).add((UUID) row[1]);
        }
        for (Object[] row : walletRepo.findAdminWalletPairsBySuperAdmin(UserRole.ADMIN, saIds)) {
            out.computeIfAbsent((UUID) row[0], k -> new HashSet<>()).add((UUID) row[1]);
        }
        return out;
    }

    /** True when the admin was created by this super admin. */
    public boolean isAdminOf(UUID superAdminId, UUID adminId) {
        if (superAdminId == null || adminId == null) return false;
        return userRepo.findById(adminId)
                .map(u -> u.getRole() == UserRole.ADMIN
                        && superAdminId.equals(u.getCreatedByAdminId()))
                .orElse(false);
    }

    /** True when the user is inside the super admin's subtree (or is their admin). */
    public boolean isUserVisibleTo(UUID superAdminId, UUID userId) {
        if (superAdminId == null || userId == null) return false;
        return visibleUserIds(superAdminId).contains(userId);
    }

    /**
     * The super admin an admin belongs to, if any. Empty when the admin was
     * created by the site owner directly (owner-direct admins belong to no
     * super admin, so no super-admin commission applies to their users).
     *
     * v270: walk the createdByAdminId chain — an admin created by another
     * admin (ADMIN -> ADMIN -> SUPER_ADMIN) belongs to that super admin's
     * branch. Before, only a DIRECT super-admin parent resolved, so a
     * deep-chain admin (and every user referred through them) fell back
     * to the platform default gateway (AkwaPay) even when the branch had
     * DuoSend selected. Only ADMIN links are traversed: a USER or
     * SITE_OWNER link stops the walk (empty). A SUPER_ADMIN input
     * resolves to itself, so a referral link owned by the super admin
     * directly lands on their branch. Cycle + depth guards bound the
     * walk; callers (GatewayService branch resolution,
     * SupportTelegramService) both want exactly this branch owner.
     */
    public Optional<UUID> superAdminOfAdmin(UUID adminId) {
        if (adminId == null) return Optional.empty();
        var seen = new HashSet<UUID>();
        UUID currentId = adminId;
        for (int depth = 0; depth < 20 && currentId != null && seen.add(currentId); depth++) {
            var current = userRepo.findById(currentId).orElse(null);
            if (current == null) return Optional.empty();
            if (current.getRole() == UserRole.SUPER_ADMIN) return Optional.of(current.getId());
            if (current.getRole() != UserRole.ADMIN) return Optional.empty();
            currentId = current.getCreatedByAdminId();
        }
        return Optional.empty();
    }
}
