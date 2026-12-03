package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.referral.ReferralLinkRepository;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRepository;
import com.speedbet.api.user.UserStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class SuperAdminUserManagementService {

    private final UserRepository userRepo;
    private final ReferralLinkRepository linkRepo;

    @Transactional
    public SuperAdminDtos.UserStatusUpdateDto deactivateUser(UUID userId, UUID adminId) {
        log.info("deactivateUser: adminId='{}' targeting userId='{}'", adminId, userId);

        User user = userRepo.findById(userId)
                .orElseThrow(() -> ApiException.notFound("User not found"));

        guardSuperAdmin(user, "deactivate");

        if (user.getStatus() == UserStatus.DISABLED) {
            log.warn("deactivateUser: userId='{}' is already DISABLED — no-op", userId);
            throw ApiException.badRequest("User account is already deactivated");
        }

        user.setStatus(UserStatus.DISABLED);
        user.setUpdatedAt(LocalDateTime.now());
        userRepo.save(user);

        // A deactivated admin stops earning: deactivate their active referral
        // links so no new signups attribute to them. (Attribution itself also
        // skips DISABLED owners, so existing referrals stop paying too.)
        // v234: reactivation restores the newest link (see activateUser), so
        // a deactivate/reactivate cycle no longer silently forces a new code.
        int deactivatedLinks = 0;
        for (var link : linkRepo.findByAdminId(userId)) {
            if (link.isActive()) {
                link.setActive(false);
                linkRepo.save(link);
                deactivatedLinks++;
            }
        }
        log.info("deactivateUser: userId='{}' set to DISABLED by adminId='{}', {} active referral link(s) deactivated",
                userId, adminId, deactivatedLinks);

        return new SuperAdminDtos.UserStatusUpdateDto(
                user.getId(),
                user.getEmail(),
                user.getFirstName(),
                user.getLastName(),
                user.getStatus().name(),
                "Account deactivated successfully",
                LocalDateTime.now()
        );
    }

    @Transactional
    public SuperAdminDtos.UserStatusUpdateDto activateUser(UUID userId, UUID adminId) {
        log.info("activateUser: adminId='{}' targeting userId='{}'", adminId, userId);

        User user = userRepo.findById(userId)
                .orElseThrow(() -> ApiException.notFound("User not found"));

        guardSuperAdmin(user, "activate");

        if (user.getStatus() == UserStatus.ACTIVE) {
            log.warn("activateUser: userId='{}' is already ACTIVE — no-op", userId);
            throw ApiException.badRequest("User account is already active");
        }

        user.setStatus(UserStatus.ACTIVE);
        user.setUpdatedAt(LocalDateTime.now());
        userRepo.save(user);

        log.info("activateUser: userId='{}' set to ACTIVE by adminId='{}'", userId, adminId);

        // v234: restore the admin's newest referral link — the same code they
        // shared before deactivation — so a deactivate/reactivate cycle can
        // no longer silently force a new code on them. While DISABLED the
        // links stayed inactive and attribution skips DISABLED owners, so
        // nothing earned during the deactivation itself. Only the newest
        // non-expired link is restored; older ones stay inactive.
        Instant now = Instant.now();
        linkRepo.findByAdminId(userId).stream()
                .filter(l -> !l.isActive())
                .filter(l -> l.getExpiresAt() == null || l.getExpiresAt().isAfter(now))
                .findFirst()
                .ifPresent(l -> {
                    l.setActive(true);
                    linkRepo.save(l);
                    log.info("activateUser: restored referral link code={} for userId='{}'",
                            l.getCode(), userId);
                });

        return new SuperAdminDtos.UserStatusUpdateDto(
                user.getId(),
                user.getEmail(),
                user.getFirstName(),
                user.getLastName(),
                user.getStatus().name(),
                "Account activated successfully",
                LocalDateTime.now()
        );
    }

    @Transactional
    public SuperAdminDtos.UserStatusUpdateDto toggleUserStatus(UUID userId, UUID adminId) {
        log.info("toggleUserStatus: adminId='{}' targeting userId='{}'", adminId, userId);

        User user = userRepo.findById(userId)
                .orElseThrow(() -> ApiException.notFound("User not found"));

        guardSuperAdmin(user, "toggle");

        if (user.getStatus() == UserStatus.ACTIVE) {
            return deactivateUser(userId, adminId);
        } else {
            return activateUser(userId, adminId);
        }
    }

    // ─── Guard ────────────────────────────────────────────────────────────────

    private void guardSuperAdmin(User user, String action) {
        if (user.getRole().name().equals("SUPER_ADMIN")) {
            log.warn("guardSuperAdmin: attempted to {} SUPER_ADMIN userId='{}'",
                    action, user.getId());
            throw ApiException.badRequest("Cannot modify the status of a SUPER_ADMIN account");
        }
    }
}