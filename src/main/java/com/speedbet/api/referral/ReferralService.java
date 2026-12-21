package com.speedbet.api.referral;

import com.speedbet.api.affiliate.AffiliateCommissionService;
import com.speedbet.api.bet.CurrencyResolver;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.user.UserRepository;
import com.speedbet.api.user.UserRole;
import com.speedbet.api.user.UserStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class ReferralService {

    private static final String       CHARSET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM  = new SecureRandom();

    // ── Commission defaults ───────────────────────────────────────────────────

    /** Commission rate for regular (non-admin) referral links. */
    private static final BigDecimal DEFAULT_USER_COMMISSION = BigDecimal.valueOf(2);

    /**
     * Default commission rate (%) applied immediately after an admin upgrade,
     * before Super Admin finalises it via the onboarding chat.
     *
     * Rate: 70% — the admin earns 70% of every deposit made by their referred users.
     * This is credited to the admin's COMMISSION BALANCE (not their main wallet).
     * Super Admin can adjust this per-admin at any time via
     * AdminUpgradeChatService.setCommission → updateCommissionRate().
     *
     * Examples of custom rates:
     *   70% (default) — standard admin rate
     *   45%           — negotiated lower rate
     *   75%           — negotiated higher rate for top performers
     */
    private static final BigDecimal DEFAULT_ADMIN_COMMISSION = BigDecimal.valueOf(70);

    private final ReferralLinkRepository     linkRepo;
    private final ReferralRepository         referralRepo;
    private final AffiliateCommissionService commissionService; // ← commission balance, NOT wallet
    private final UserRepository             userRepo;

    /**
     * NGN → GHS conversion used when crediting commission. The commission
     * balance is GHS-denominated, so non-GHS commission is converted here.
     * 1 GHS = 135 NGN (hardcoded approximation — same peg as AdminAffiliateService).
     */
    private static final BigDecimal NGN_PER_GHS = BigDecimal.valueOf(135);

    // ─── Link Resolution ──────────────────────────────────────────────────────

    public Optional<UUID> findLinkIdByCode(String code) {
        Optional<UUID> result = linkRepo.findValidByCode(code, Instant.now())
                .map(ReferralLink::getId);
        log.info("findLinkIdByCode: code={} found={}", code, result.isPresent());
        return result;
    }

    public Optional<ReferralLink> findValidLinkByCode(String code) {
        return linkRepo.findValidByCode(code, Instant.now());
    }

    /**
     * The admin's newest usable link: active and not expired. Used when an
     * upgrade reuses a link instead of minting a new one, and when a
     * superseded code is healed at registration.
     *
     * v234: deterministic — findByAdminId is ordered newest-first with an
     * id tie-break, so two links minted in the same millisecond can no
     * longer make this pick (and the displayed code) flip randomly.
     */
    public Optional<ReferralLink> newestActiveLink(UUID adminId) {
        Instant now = Instant.now();
        return linkRepo.findByAdminId(adminId).stream()
                .filter(ReferralLink::isActive)
                .filter(l -> l.getExpiresAt() == null || l.getExpiresAt().isAfter(now))
                .findFirst();
    }

    /**
     * Resolves a referral code supplied at registration into an attribution
     * decision. Registration is NEVER blocked by a bad code: an unrecognised,
     * expired or deactivated code — or a code belonging to the registering
     * user themself (self-referral) — resolves to linkId=null with
     * refValid=false, and the frontend shows the "not recognised" message
     * while registration continues without attribution.
     *
     * @param code  the raw ?ref= code supplied at registration, may be null
     * @param email the registering user's email, for the self-referral check
     * @return linkId to attribute (null when nothing should be attributed)
     *         plus refValid (true when no code was supplied or it resolved)
     */
    public record ReferralResolution(UUID linkId, boolean refValid) {}

    @Transactional(readOnly = true)
    public ReferralResolution resolveRegistrationReferral(String code, String email) {
        if (code == null || code.isBlank()) return new ReferralResolution(null, true);
        // v272: codes are stored uppercase — match the typed form too.
        code = code.trim().toUpperCase();
        ReferralLink link = findValidLinkByCode(code).orElse(null);
        if (link == null) {
            // Heal superseded codes: a code that exists but is inactive was
            // almost certainly killed by a past admin upgrade, which used to
            // deactivate every old link. The admin behind it is still real,
            // so resolve to their current active link instead of rejecting
            // the registration. Naturally-expired links are NOT healed:
            // those are still active=true, so they never reach this branch.
            link = linkRepo.findByCode(code)
                    .filter(l -> !l.isActive())
                    .flatMap(l -> newestActiveLink(l.getAdminId()))
                    .orElse(null);
            if (link == null) {
                log.info("resolveRegistrationReferral: code={} did not resolve to a valid link", code);
                return new ReferralResolution(null, false);
            }
            log.info("resolveRegistrationReferral: code={} superseded — healed to admin's active linkId={}",
                    code, link.getId());
        }
        var owner = userRepo.findById(link.getAdminId()).orElse(null);
        if (owner != null && owner.getEmail() != null && owner.getEmail().equalsIgnoreCase(email)) {
            log.info("resolveRegistrationReferral: code={} is the registering user's own link — self-referral blocked", code);
            return new ReferralResolution(null, false);
        }
        return new ReferralResolution(link.getId(), true);
    }

    // ─── Referral Attribution ─────────────────────────────────────────────────

    @Transactional
    public void attributeUser(UUID linkId, UUID userId) {
        if (referralRepo.findByUserId(userId).isPresent()) {
            log.info("attributeUser: userId={} already attributed — skipping", userId);
            return;
        }
        referralRepo.save(Referral.builder()
                .linkId(linkId)
                .userId(userId)
                .build());
        log.info("attributeUser: userId={} attributed to linkId={}", userId, linkId);
    }

    /**
     * One-time referral-code set for an existing user (Account page, v217).
     * The user types a code; on success they join that SA/admin's referral
     * tree. Can only be done ONCE — a user who already has a referral (via
     * registration or a previous set) gets a 409.
     */
    @Transactional
    public ReferralLink setReferralForUser(UUID userId, String code, String email) {
        String clean = code == null ? "" : code.trim().toUpperCase();
        if (clean.isEmpty())
            throw ApiException.badRequest("Enter a referral code.");
        var user = userRepo.findById(userId).orElse(null);
        if (user == null)
            throw ApiException.notFound("User not found.");
        if (user.getReferredViaLinkId() != null || referralRepo.findByUserId(userId).isPresent())
            throw ApiException.conflict("Referral code already set. You can only set it once.");
        ReferralResolution res = resolveRegistrationReferral(clean, email);
        if (!res.refValid() || res.linkId() == null)
            throw ApiException.badRequest("Referral code not recognised. Check the code and try again.");
        ReferralLink link = linkRepo.findById(res.linkId()).orElse(null);
        if (link == null)
            throw ApiException.badRequest("Referral code not recognised. Check the code and try again.");
        attributeUser(link.getId(), userId);
        user.setReferredViaLinkId(link.getId());
        userRepo.save(user);
        log.info("setReferralForUser: userId={} joined linkId={} code={}", userId, link.getId(), clean);
        return link;
    }

    /** The referral link a user is currently under, if any. */
    @Transactional(readOnly = true)
    public Optional<ReferralLink> findReferralLinkForUser(UUID userId) {
        Optional<UUID> linkId = referralRepo.findByUserId(userId).map(Referral::getLinkId);
        if (linkId.isEmpty()) {
            linkId = userRepo.findById(userId).map(u -> u.getReferredViaLinkId());
        }
        return linkId.flatMap(linkRepo::findById);
    }

    /**
     * Attributes commission to the referring admin when a referred user deposits.
     *
     * ┌──────────────────────────────────────────────────────────────────────┐
     * │  deposit  ×  (commissionPercent / 100)  =  commission earned        │
     * │                                                                      │
     * │  Credited to:  admin's COMMISSION BALANCE (AffiliateCommissionService)│
     * │  NOT credited: admin's main wallet (separate ledger, never touched) │
     * └──────────────────────────────────────────────────────────────────────┘
     *
     * The rate is stored on the ReferralLink (commissionPercent). It defaults
     * to 70% at upgrade time. Super Admin can change it per-admin at any point
     * via updateCommissionRate() — the new rate applies on the very next deposit.
     *
     * Example (default 70% rate):
     *   User deposits GHS 100
     *   Commission = GHS 100 × 70% = GHS 70
     *   → GHS 70 added to admin's commission balance
     *   → Admin's main wallet: unchanged
     *   → Commission balance paid out daily by AffiliateDailyPayoutScheduler
     *
     * The deposit currency is resolved from the depositor's own country —
     * never hardcoded. Commission balances are GHS-denominated, so a
     * non-GHS deposit (e.g. NGN) has its commission converted to GHS
     * before crediting. Previously this hardcoded "GHS", so a ₦44,000
     * deposit credited GH₵44,000 of commission (135x too much).
     *
     * @param userId  the depositing referred user
     * @param deposit gross deposit amount, in the depositor's own currency
     */
    // v254: @Async — commission attribution runs after the credit transaction
    // has committed (callers invoke this after walletService.credit returns,
    // and no deposit controller is @Transactional), so moving it off the
    // request thread cannot see uncommitted state. @Async is already enabled
    // app-wide (AsyncConfig, used by WithdrawalEmailService). Failure was
    // already swallowed at every call site, so correctness is unchanged —
    // only the deposit response no longer waits on the commission writes.
    @Async
    @Transactional
    public void attributeCommission(UUID userId, BigDecimal deposit) {
        log.info("attributeCommission: userId={} deposit={}", userId, deposit);

        Referral referral = referralRepo.findByUserId(userId).orElse(null);
        if (referral == null) {
            log.info("attributeCommission: userId={} has no referral — no commission to attribute", userId);
            return;
        }

        ReferralLink link = linkRepo.findById(referral.getLinkId()).orElse(null);
        if (link == null) {
            log.warn("attributeCommission: linkId={} not found for userId={} — skipping",
                    referral.getLinkId(), userId);
            return;
        }

        // Off-switches: a deactivated or expired link stops paying existing
        // referrals, and a DISABLED link owner stops earning. All skips are
        // silent by design — call sites wrap attribution in try/catch so a
        // skip here can never fail the deposit itself.
        if (!link.isActive()) {
            log.info("attributeCommission: linkId={} is deactivated — skipping", link.getId());
            return;
        }
        if (link.getExpiresAt() != null && link.getExpiresAt().isBefore(Instant.now())) {
            log.info("attributeCommission: linkId={} expired at {} — skipping", link.getId(), link.getExpiresAt());
            return;
        }
        var owner = userRepo.findById(link.getAdminId()).orElse(null);
        if (owner != null && owner.getStatus() == UserStatus.DISABLED) {
            log.info("attributeCommission: link owner adminId={} is DISABLED — skipping", link.getAdminId());
            return;
        }

        // Resolve the deposit currency from the depositor's country — the
        // deposit amount arrives in the depositor's own currency (GHS for
        // Ghana MoMo, NGN for Nigerian bank transfers, ...).
        String depositCurrency = userRepo.findById(userId)
                .map(u -> CurrencyResolver.forCountry(u.getCountry()))
                .orElse("GHS");

        BigDecimal rate       = link.getCommissionPercent();   // e.g. 70, 45, 75 — set per admin
        BigDecimal commission = deposit.multiply(
                rate.divide(BigDecimal.valueOf(100), MathContext.DECIMAL64));

        // Commission balances are GHS-denominated: convert before crediting.
        // Lifetime stats are kept in GHS too so every number stays comparable.
        BigDecimal commissionGhs = toGhs(commission, depositCurrency);
        BigDecimal depositGhs    = toGhs(deposit, depositCurrency);

        // Update referral lifetime stats
        referral.setLifetimeStake(referral.getLifetimeStake().add(depositGhs));
        referral.setLifetimeCommission(referral.getLifetimeCommission().add(commissionGhs));
        referralRepo.save(referral);

        // ── Credit commission balance, NOT the main wallet ────────────────────
        // The old code used walletService.credit() here which was wrong — it
        // would have added commission money directly into the admin's spendable
        // wallet balance. Commission earned from referrals lives in a separate
        // ledger and is paid out daily via AffiliateDailyPayoutScheduler.
        commissionService.creditCommission(link.getAdminId(), commissionGhs, "GHS");

        // ── Super-admin commission (owner-set rate on subtree deposits) ──
        // The link owner's creating super admin earns their owner-set rate
        // on the SAME deposit, as a separate ledger credit. It stacks with
        // the admin's cut (both are percents of the deposit, set by different
        // levels: owner sets the SA rate, SA sets the admin rate).
        // Skipped silently, like every other attribution skip, when:
        //   - the link owner has no creating super admin (owner-direct
        //     admins, and regular-user 2% links, belong to no SA), or
        //   - the super admin is DISABLED, or has no rate / a zero rate.
        // A DISABLED super admin stops only their own cut; the admin's cut
        // above still pays, so deactivating an SA never punishes admins.
        UUID superAdminId = owner != null ? owner.getCreatedByAdminId() : null;
        if (superAdminId != null) {
            var superAdmin = userRepo.findById(superAdminId).orElse(null);
            if (superAdmin != null
                    && superAdmin.getRole() == UserRole.SUPER_ADMIN
                    && superAdmin.getStatus() != UserStatus.DISABLED
                    && superAdmin.getSuperAdminCommissionPercent() != null
                    && superAdmin.getSuperAdminCommissionPercent().compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal saCommissionGhs = depositGhs.multiply(
                        superAdmin.getSuperAdminCommissionPercent()
                                .divide(BigDecimal.valueOf(100), MathContext.DECIMAL64));
                commissionService.creditCommission(superAdminId, saCommissionGhs, "GHS");
                log.info("attributeCommission: super-admin {} GHS → commission balance of superAdminId={} | "
                                + "userId={} deposited {} {} at SA rate {}%",
                        saCommissionGhs, superAdminId, userId, deposit, depositCurrency,
                        superAdmin.getSuperAdminCommissionPercent());
            }
        }

        log.info("attributeCommission: {} GHS ({} {}) → commission balance of adminId={} | "
                        + "userId={} deposited {} {} at {}%",
                commissionGhs, commission, depositCurrency,
                link.getAdminId(), userId, deposit, depositCurrency, rate);
    }

    /** Convert an amount to GHS for the GHS-denominated commission ledger. */
    private static BigDecimal toGhs(BigDecimal amount, String currency) {
        if (amount == null) return BigDecimal.ZERO;
        if ("NGN".equalsIgnoreCase(currency)) {
            return amount.divide(NGN_PER_GHS, 2, RoundingMode.HALF_UP);
        }
        return amount;
    }

    // ─── Link Management ──────────────────────────────────────────────────────

    /**
     * Creates a referral link for a regular (non-admin) user at 2%.
     */
    @Transactional
    public ReferralLink createUserLink(UUID userId, String label, Instant expiresAt) {
        log.info("createUserLink: userId={} label='{}' expiresAt={}", userId, label, expiresAt);
        return createLink(userId, label, DEFAULT_USER_COMMISSION, expiresAt);
    }

    /**
     * Low-level link factory. commissionPercent is always required explicitly.
     */
    @Transactional
    public ReferralLink createLink(UUID adminId, String label,
                                   BigDecimal commissionPercent, Instant expiresAt) {
        if (commissionPercent == null)
            throw new IllegalArgumentException(
                    "commissionPercent must be provided explicitly. " +
                            "Use createUserLink() for regular users (2%) or " +
                            "createAdminUpgradeLink() for admins (" + DEFAULT_ADMIN_COMMISSION + "%).");

        log.info("createLink: adminId={} label='{}' commission={}% expiresAt={}",
                adminId, label, commissionPercent, expiresAt);

        ReferralLink link = linkRepo.save(ReferralLink.builder()
                .adminId(adminId)
                .code(generateUniqueCode())
                .label(label)
                .commissionPercent(commissionPercent)
                .expiresAt(expiresAt)
                .active(true)
                .build());

        log.info("createLink: created code={} id={} commission={}%",
                link.getCode(), link.getId(), link.getCommissionPercent());
        return link;
    }

    /**
     * v234: admin link factory — exactly ONE active link per admin. Mints the
     * new link, then deactivates every other active link for the admin, so a
     * deliberate regenerate can never leave two active codes fighting over
     * which one the panels display. Mint-first-then-deactivate (the order
     * createAdminUpgradeLink already used): if two regenerates ever race,
     * the later one still wins deterministically via the createdAt/id order.
     * Regular-user links are untouched — use createLink/createUserLink for them.
     */
    @Transactional
    public ReferralLink createAdminLink(UUID adminId, String label,
                                        BigDecimal commissionPercent, Instant expiresAt) {
        ReferralLink link = createLink(adminId, label, commissionPercent, expiresAt);
        int deactivated = 0;
        for (ReferralLink old : linkRepo.findByAdminId(adminId)) {
            if (!old.getId().equals(link.getId()) && old.isActive()) {
                old.setActive(false);
                linkRepo.save(old);
                deactivated++;
            }
        }
        log.info("createAdminLink: created code={} id={} — deactivated {} old active link(s) for adminId={}",
                link.getCode(), link.getId(), deactivated, adminId);
        return link;
    }

    /**
     * v234: idempotent backfill for the admin Overview tab. Returns the
     * admin's current active link when one exists — NO mint. The old
     * backfill path minted unconditionally, so every Overview visit whose
     * links GET had failed (or which raced a second render) minted a
     * brand-new random code — that is how an admin's code "changed
     * randomly". Only mints when the admin genuinely has no usable link.
     *
     * v238: heal + restore-before-mint. Admins who accumulated several
     * active links (or whose links were all deactivated by a past
     * deactivate cycle) kept getting a NEW code: with no active link the
     * backfill minted fresh, and with several active links the pick could
     * flip. Now this method first normalises to exactly one active link,
     * and when there is no active link it RESTORES the newest inactive
     * non-expired link instead of minting — the admin keeps the code they
     * already shared. A fresh code is minted only when the admin has no
     * link row at all.
     */
    @Transactional
    public ReferralLink ensureAdminLink(UUID adminId) {
        normalizeAdminLinks(adminId);
        Optional<ReferralLink> existing = newestActiveLink(adminId);
        if (existing.isPresent()) {
            log.info("ensureAdminLink: adminId={} already has active link code={} — no mint",
                    adminId, existing.get().getCode());
            return existing.get();
        }
        Instant now = Instant.now();
        Optional<ReferralLink> restore = linkRepo.findByAdminId(adminId).stream()
                .filter(l -> !l.isActive())
                .filter(l -> l.getExpiresAt() == null || l.getExpiresAt().isAfter(now))
                .findFirst();
        if (restore.isPresent()) {
            ReferralLink link = restore.get();
            link.setActive(true);
            linkRepo.save(link);
            log.info("ensureAdminLink: adminId={} restored inactive link code={} — no mint",
                    adminId, link.getCode());
            return link;
        }
        return createAdminLink(adminId, "Admin referral link", DEFAULT_ADMIN_COMMISSION, null);
    }

    /**
     * v238: keep exactly ONE active link per admin — the newest
     * (createdAt DESC, id DESC, per findByAdminId). Any extra active links
     * (minted before v234's exactly-one-active rule) are deactivated, so
     * no pick anywhere can ever flip between two live codes again.
     * Idempotent: a second call is a no-op.
     */
    @Transactional
    public void normalizeAdminLinks(UUID adminId) {
        boolean seenActive = false;
        int deactivated = 0;
        for (ReferralLink l : linkRepo.findByAdminId(adminId)) {
            if (!l.isActive()) continue;
            if (!seenActive) { seenActive = true; continue; }
            l.setActive(false);
            linkRepo.save(l);
            deactivated++;
        }
        if (deactivated > 0) {
            log.info("normalizeAdminLinks: adminId={} deactivated {} extra active link(s)",
                    adminId, deactivated);
        }
    }

    /**
     * Called by UserService.upgradeToAdmin() after role promotion.
     *
     * 1. Creates a new referral link at DEFAULT_ADMIN_COMMISSION (70%).
     * 2. Migrates ALL existing referrals to the new link so their referred
     *    users immediately earn at the new rate.
     * 3. Deactivates all old links.
     *
     * Super Admin can adjust the 70% default at any time via the onboarding
     * chat → updateCommissionRate(). The change takes effect immediately.
     */
    @Transactional
    public ReferralLink createAdminUpgradeLink(UUID adminId) {
        log.info("createAdminUpgradeLink: adminId={} defaultRate={}%",
                adminId, DEFAULT_ADMIN_COMMISSION);

        // Reuse the admin's newest active link when one exists: the code
        // people already shared (WhatsApp, flyers) keeps working, and
        // bumping its rate in place means existing referrals earn the new
        // rate with no migration. Nothing is deactivated — deactivating old
        // links is what used to silently kill shared links. Only mint a
        // fresh link when the admin has no active link at all.
        Optional<ReferralLink> reused = newestActiveLink(adminId);
        if (reused.isPresent()) {
            ReferralLink link = reused.get();
            link.setCommissionPercent(DEFAULT_ADMIN_COMMISSION);
            linkRepo.save(link);
            log.info("createAdminUpgradeLink: reused active link code={} id={} at {}%",
                    link.getCode(), link.getId(), DEFAULT_ADMIN_COMMISSION);

            List<Referral> existing = referralRepo.findByAdminId(adminId);
            for (Referral r : existing) {
                r.setLinkId(link.getId());
                referralRepo.save(r);
            }
            log.info("createAdminUpgradeLink: migrated {} referral(s) to linkId={} at {}%",
                    existing.size(), link.getId(), DEFAULT_ADMIN_COMMISSION);
            return link;
        }

        ReferralLink newLink = createLink(
                adminId,
                "Admin upgrade link",
                DEFAULT_ADMIN_COMMISSION,   // 70% default, adjustable per admin
                null
        );

        // Migrate existing referrals to the new link
        List<Referral> existing = referralRepo.findByAdminId(adminId);
        for (Referral r : existing) {
            r.setLinkId(newLink.getId());
            referralRepo.save(r);
        }
        log.info("createAdminUpgradeLink: migrated {} referral(s) to linkId={} at {}%",
                existing.size(), newLink.getId(), DEFAULT_ADMIN_COMMISSION);

        // Deactivate old links (all inactive already — there was no active
        // link to reuse — but keep the sweep for safety).
        List<ReferralLink> oldLinks = linkRepo.findByAdminIdAndIdNot(adminId, newLink.getId());
        for (ReferralLink old : oldLinks) {
            old.setActive(false);
            linkRepo.save(old);
        }
        log.info("createAdminUpgradeLink: deactivated {} old link(s) for adminId={}",
                oldLinks.size(), adminId);

        return newLink;
    }

    // ─── Commission Rate Update ───────────────────────────────────────────────

    /**
     * Updates the commission rate on ALL active referral links for this admin.
     *
     * Called by AdminUpgradeChatService when Super Admin sets a custom rate
     * for a specific admin, either during onboarding or at any later time.
     *
     * The rate takes effect immediately — the very next deposit by any of
     * this admin's referred users will use the new rate.
     *
     * There is no system-wide cap enforced here — Super Admin decides the rate.
     * The only constraint is 0 ≤ rate ≤ 100.
     *
     * @param adminUserId the admin whose rate is being changed
     * @param rate        new rate as a percentage value, e.g. 60 means 60%
     */
    @Transactional
    public void updateCommissionRate(UUID adminUserId, BigDecimal rate) {
        if (rate == null || rate.compareTo(BigDecimal.ZERO) < 0
                || rate.compareTo(BigDecimal.valueOf(100)) > 0)
            throw ApiException.badRequest("Commission rate must be between 0 and 100.");

        log.info("updateCommissionRate: adminUserId={} newRate={}%", adminUserId, rate);

        List<ReferralLink> activeLinks = linkRepo.findByAdminId(adminUserId)
                .stream()
                .filter(ReferralLink::isActive)
                .toList();

        if (activeLinks.isEmpty())
            throw ApiException.notFound(
                    "No active referral link found for this admin. Cannot update commission rate.");

        for (ReferralLink link : activeLinks) {
            BigDecimal oldRate = link.getCommissionPercent();
            link.setCommissionPercent(rate);
            linkRepo.save(link);
            log.info("updateCommissionRate: linkId={} {}% → {}% for adminUserId={}",
                    link.getId(), oldRate, rate, adminUserId);
        }
    }

    // ─── Queries ──────────────────────────────────────────────────────────────

    public List<ReferralLink> getLinksForAdmin(UUID adminId) {
        return linkRepo.findByAdminId(adminId);
    }

    public List<Referral> getReferralsForAdmin(UUID adminId) {
        return referralRepo.findByAdminId(adminId);
    }

    public List<ReferredUserDTO> getReferredUserDTOs(UUID adminId) {
        return referralRepo.findReferredUserDTOsByAdminId(adminId);
    }

    // ─── Code Generation ──────────────────────────────────────────────────────

    private String generateUniqueCode() {
        for (int attempt = 1; attempt <= 10; attempt++) {
            var sb = new StringBuilder(8);
            for (int i = 0; i < 8; i++)
                sb.append(CHARSET.charAt(RANDOM.nextInt(CHARSET.length())));
            String code = sb.toString();
            if (linkRepo.findByCode(code).isEmpty()) return code;
        }
        throw new IllegalStateException("Could not generate a unique referral code after 10 attempts");
    }
}