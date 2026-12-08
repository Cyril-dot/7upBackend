package com.speedbet.api.user;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UserRepository extends JpaRepository<User, UUID>,
        JpaSpecificationExecutor<User> {

    Optional<User> findByEmail(String email);

    boolean existsByEmail(String email);

    // keep these — still used elsewhere
    List<User> findAllByRole(UserRole role);

    // Hierarchy: admins owned by one super admin (their createdByAdminId),
    // and super admins created by one site owner.
    List<User> findByRoleAndCreatedByAdminId(UserRole role, UUID createdByAdminId);

    /**
     * v244: admins for a SET of super admins in ONE query (was one query per
     * SA in every owner dashboard). Used by HierarchyService.adminsBySuperAdmin.
     */
    List<User> findByRoleAndCreatedByAdminIdIn(UserRole role, Collection<UUID> createdByAdminIds);

    /**
     * v244: (superAdminId, adminCount) for a set of SAs in ONE query.
     * Rows only exist for SAs that have at least one admin; missing SA = 0.
     */
    @Query("""
        SELECT u.createdByAdminId, COUNT(u)
        FROM User u
        WHERE u.role = :role AND u.createdByAdminId IN :saIds
        GROUP BY u.createdByAdminId
        """)
    List<Object[]> countByRoleAndCreatedByAdminIdIn(@Param("role") UserRole role,
            @Param("saIds") Collection<UUID> saIds);

    /**
     * v253: (superAdminId, rawCountry, adminCount) for a set of SAs in ONE
     * query — the country-filtered counterpart of
     * countByRoleAndCreatedByAdminIdIn. Callers normalise the raw country
     * with CountryUtils.normalize and sum the matching bucket; the DB
     * cannot normalise the free-text country column. Rows only exist for
     * (SA, country) pairs with at least one admin; missing pair = 0.
     */
    @Query("""
        SELECT u.createdByAdminId, u.country, COUNT(u)
        FROM User u
        WHERE u.role = :role AND u.createdByAdminId IN :saIds
        GROUP BY u.createdByAdminId, u.country
        """)
    List<Object[]> countByRoleAndCreatedByAdminIdInGroupedByCountry(@Param("role") UserRole role,
            @Param("saIds") Collection<UUID> saIds);

    /**
     * v253: (rawCountry, userCount) for the WHOLE platform in ONE query —
     * the owner branch of /metrics?country=… sums the matching bucket.
     * Same total as count() when summed over all buckets.
     */
    @Query("SELECT u.country, COUNT(u) FROM User u GROUP BY u.country")
    List<Object[]> countAllGroupedByCountry();

    /**
     * v253: (rawCountry, count) for one role platform-wide in ONE query —
     * the owner branch of /metrics?country=… for totalAdmins.
     */
    @Query("""
        SELECT u.country, COUNT(u)
        FROM User u
        WHERE u.role = :role
        GROUP BY u.country
        """)
    List<Object[]> countByRoleGroupedByCountry(@Param("role") UserRole role);

    long countByRole(UserRole role);

    long countByRoleAndStatus(UserRole role, UserStatus status);

    // Used by WithdrawalService to email all admins on approve/reject
    List<User> findByRoleIn(List<UserRole> roles);

    // findAllFiltered is no longer needed — SuperAdminQueryService
    // now uses Specification<User> instead of calling this method.
    // You can safely delete it, or leave it — it just won't be called.
}