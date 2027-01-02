package com.speedbet.api.gateway;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.speedbet.api.audit.AuditService;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.referral.ReferralLinkRepository;
import com.speedbet.api.referral.ReferralRepository;
import com.speedbet.api.user.HierarchyService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRepository;
import com.speedbet.api.user.UserRole;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Super-admin gateway workflow, with the owner's measures in place:
 *
 *  1. A super admin DECIDES — directly for their own branch
 *     (setOwnGateways, live immediately), or by request for the owner
 *     to approve. A request alone never touches deposits.
 *  2. The site owner SETS — by approving a request, or by setting a
 *     branch directly. Only a direct write (owner or super admin)
 *     changes BranchGatewaySetting.
 *  3. One pending request per super admin, so no stale approve can
 *     overwrite a newer decision. ANY direct set — owner's or the
 *     super admin's own (v270) — supersedes (rejects) any pending
 *     request for that branch.
 *  4. Every owner write is audit-logged with before/after gateways.
 *  5. Users with no branch super admin, and branches with no setting
 *     yet, fall back to the platform defaults (GH AKWAPAY, NG GMP) —
 *     a missing setting can never break deposits.
 *
 * Allowed gateways are exactly the rails the frontend deposit page
 * can actually route today. Flutterwave GH/NG are deliberately NOT
 * allowed yet: Flutterwave NG needs a bank code per deposit and
 * Flutterwave GH needs a callback page the app does not have, so
 * offering them would be a dead choice. They can be added to these
 * two sets only together with their frontend flow.
 */
@Service
@RequiredArgsConstructor
public class GatewayService {

    public static final String DEFAULT_GH = "AKWAPAY"; // v223: AkwaPay (ShinobiPay) is the default + fallback Ghana gateway — the default for non-referred users
    public static final String DEFAULT_NG = "GMP";

    // v230: withdrawal gate. THREE_TIME is the old v210 3-time deposit
    // gate and the default; BAR is the current bar gate. Each super
    // admin picks their branch's gate; members only see their SA's.
    public static final String DEFAULT_WITHDRAWAL_GATE = "THREE_TIME";
    public static final Set<String> ALLOWED_WITHDRAWAL_GATES = Set.of("THREE_TIME", "BAR");

    public static final BigDecimal DEFAULT_NG_DEPOSIT = new BigDecimal("10000");
    public static final BigDecimal DEFAULT_GH_STAKE = new BigDecimal("150");
    public static final BigDecimal DEFAULT_NG_STAKE = new BigDecimal("15000");
    public static final BigDecimal DEFAULT_GH_WITHDRAWAL = new BigDecimal("2000");
    public static final BigDecimal DEFAULT_NG_WITHDRAWAL = new BigDecimal("200000");

    // v297: MANUAL = Manual MoMo selected as the Ghana deposit method;
    // gateway prompt fully deactivated for the branch (see below).
    public static final Set<String> ALLOWED_GH = Set.of("AKWAPAY", "GMP", "DUOSEND", "VELORA", "MEGAPAY", "KEVPAY", "ONEWALLET", "ZENTPAY", "INSTANTPAY", "MANUAL");
    public static final Set<String> ALLOWED_NG = Set.of("GMP", "KORAPAY", "MANUAL", "FLUTTERWAVE");

    // v258: Ghana manual MoMo networks the SA can pick for their receiving
    // number — MTN, Telecel, AirtelTigo, G-Money. Stored uppercase; the
    // deposit page shows the picked network as a pill next to the number.
    public static final Set<String> ALLOWED_GH_MOMO_NETWORKS = Set.of("MTN", "TELECEL", "AIRTELTIGO", "GMONEY");

    private final BranchGatewaySettingRepository settingRepo;
    private final PlatformGatewayKeyRepository platformKeyRepo;
    private final PlatformSettingRepository platformSettingRepo;
    private final GatewayRequestRepository requestRepo;
    private final UserRepository userRepo;
    private final ReferralLinkRepository linkRepo;
    private final ReferralRepository referralRepo;
    private final HierarchyService hierarchy;
    private final AuditService auditService;

    // v255: branch-resolution cache. resolveBranchSuperAdmin is 2–3
    // uncached DB lookups and ran on every gateway init (x2), every
    // status poll and every verifier entry. Present results only, 60s
    // TTL — branch assignment is set once (referral codes are once-only,
    // 409 on re-set; createdByAdminId never changes) and never
    // reassigned, so no stale-branch scenario can change money routing;
    // the TTL bounds even a theoretical change to 60s. Empty results
    // are NOT cached, so a user who later gets a referral resolves
    // fresh. A manual Caffeine cache (not @Cacheable): internal callers
    // in this class bypass the Spring proxy, so an annotation would
    // only help external callers. The v246 save-verify path reads the
    // setting row directly via settingRepo and never touches this.
    private final com.github.benmanes.caffeine.cache.Cache<UUID, UUID> branchSuperAdminCache =
            Caffeine.newBuilder().expireAfterWrite(60, TimeUnit.SECONDS).maximumSize(1000).build();

    // Server env secret that encrypts super-admin gateway credentials.
    // Direct env reference (no application.properties entry needed):
    // set GATEWAY_KEY_SECRET on Railway. Blank = fail-closed: saving
    // branch keys is refused, and reading them falls back to the
    // platform key, so a missing env var can never leak or break.
    @Value("${GATEWAY_KEY_SECRET:}")
    private String gatewayKeySecret;

    // Platform Ghana deposit minimum (Railway env override, same
    // variable the AkwaPay controller falls back to). Used as the
    // Ghana deposit default for branches with no saved setting.
    @Value("${app.platform.min-deposit-amount:50}")
    private BigDecimal platformMinDepositGh;

    // v270: env credential PRESENCE for the platform key status below.
    // Resolution everywhere is branch -> platform DB -> env, so a status
    // that only looked at the DB row would call a gateway NOT LIVE while
    // env keys are actually serving deposits. Only set/unset ever leaves
    // this class — the values are never returned or logged.
    @Value("${app.akwapay.secret-key:}")
    private String envAkwaPaySecretKey;
    @Value("${app.akwapay.webhook-secret:}")
    private String envAkwaPayWebhookSecret;
    @Value("${app.duosend.secret-key:}")
    private String envDuoSendSecretKey;
    @Value("${app.duosend.webhook-secret:}")
    private String envDuoSendWebhookSecret;
    @Value("${POTPAY_SECRET_KEY:}")
    private String envVeloraSecretKey;
    @Value("${VELORA_APPROVED_DOMAIN:}")
    private String envVeloraDomain;
    @Value("${MEGAPAY_SECRET_KEY:}")
    private String envMegaPaySecretKey;

    private static boolean present(String v) {
        return v != null && !v.isBlank();
    }

    // ─── Validation ────────────────────────────────────────────────────

    private String requireGh(String gh) {
        if (gh == null || gh.isBlank()) throw ApiException.badRequest("A Ghana gateway is required.");
        var v = gh.trim().toUpperCase();
        if (!ALLOWED_GH.contains(v)) throw ApiException.badRequest("Ghana gateway must be one of: AKWAPAY, GMP, DUOSEND, VELORA, MEGAPAY, KEVPAY, ONEWALLET, ZENTPAY, INSTANTPAY, MANUAL.");
        return v;
    }

    private String requireNg(String ng) {
        if (ng == null || ng.isBlank()) throw ApiException.badRequest("A Nigeria gateway is required.");
        var v = ng.trim().toUpperCase();
        if (!ALLOWED_NG.contains(v)) throw ApiException.badRequest("Nigeria gateway must be one of: GMP, KORAPAY, MANUAL, FLUTTERWAVE.");
        return v;
    }

    private String optGh(String gh) {
        if (gh == null || gh.isBlank()) return null;
        return requireGh(gh);
    }

    private String optNg(String ng) {
        if (ng == null || ng.isBlank()) return null;
        return requireNg(ng);
    }

    // ─── Branch resolution ─────────────────────────────────────────────

    /**
     * The super admin owning this user's branch, if any. A user belongs
     * to a branch through the admin who referred them (referral link
     * owner) or, for directly created users, through createdByAdminId.
     * Owner-direct users and admins belong to no branch: empty.
     */
    public Optional<UUID> resolveBranchSuperAdmin(User user) {
        if (user == null) return Optional.empty();
        if (user.getRole() == UserRole.SUPER_ADMIN) return Optional.of(user.getId());
        var cached = branchSuperAdminCache.getIfPresent(user.getId());
        if (cached != null) return Optional.of(cached);
        var resolved = resolveBranchSuperAdminUncached(user);
        resolved.ifPresent(sa -> branchSuperAdminCache.put(user.getId(), sa));
        return resolved;
    }

    /** Uncached branch resolution — see resolveBranchSuperAdmin for the 60s present-only cache. */
    private Optional<UUID> resolveBranchSuperAdminUncached(User user) {
        if (user == null) return Optional.empty();
        if (user.getRole() == UserRole.ADMIN) return hierarchy.superAdminOfAdmin(user.getId());
        // End user: referral link owner first, then direct creator.
        if (user.getReferredViaLinkId() != null) {
            var link = linkRepo.findById(user.getReferredViaLinkId()).orElse(null);
            if (link != null) {
                var sa = hierarchy.superAdminOfAdmin(link.getAdminId());
                if (sa.isPresent()) return sa;
            }
        }
        if (user.getCreatedByAdminId() != null) {
            var creator = userRepo.findById(user.getCreatedByAdminId()).orElse(null);
            if (creator != null) {
                if (creator.getRole() == UserRole.SUPER_ADMIN) return Optional.of(creator.getId());
                if (creator.getRole() == UserRole.ADMIN) return hierarchy.superAdminOfAdmin(creator.getId());
            }
        }
        return Optional.empty();
    }

    /**
     * Nigeria manual bank details for a branch setting, or null when the
     * super admin has not set all three. The deposit page hides the manual
     * option on null — a half-set bank detail is never shown to users.
     */
    public static Map<String, Object> ngManualBankRow(BranchGatewaySetting s) {
        if (s == null
                || s.getNgManualBankName() == null || s.getNgManualBankName().isBlank()
                || s.getNgManualAccountNumber() == null || s.getNgManualAccountNumber().isBlank()
                || s.getNgManualAccountName() == null || s.getNgManualAccountName().isBlank()) {
            return null;
        }
        var row = new LinkedHashMap<String, Object>();
        row.put("bankName", s.getNgManualBankName());
        row.put("accountNumber", s.getNgManualAccountNumber());
        row.put("accountName", s.getNgManualAccountName());
        return row;
    }

    /**
     * Ghana manual MoMo receiving details for a branch setting, or null
     * when the super admin has not set all three (v258: number, name,
     * network). The deposit page hides the number option on null —
     * half-set details are never shown to users. The merchant-code
     * option has its own row and switch below.
     */
    public static Map<String, Object> ghManualMomoRow(BranchGatewaySetting s) {
        if (s == null
                || s.getGhManualMomoNumber() == null || s.getGhManualMomoNumber().isBlank()
                || s.getGhManualMomoName() == null || s.getGhManualMomoName().isBlank()
                || s.getGhManualMomoNetwork() == null || s.getGhManualMomoNetwork().isBlank()) {
            return null;
        }
        var row = new LinkedHashMap<String, Object>();
        row.put("number", s.getGhManualMomoNumber());
        row.put("name", s.getGhManualMomoName());
        row.put("network", s.getGhManualMomoNetwork());
        return row;
    }

    /**
     * Whether the branch's manual MoMo option is switched on. Null counts as
     * enabled, so branches that set their details before the switch existed
     * stay live; only an explicit false hides the option from users.
     */
    public static boolean ghManualMomoEnabled(BranchGatewaySetting s) {
        return s == null || s.getGhManualMomoEnabled() == null || s.getGhManualMomoEnabled();
    }

    /**
     * v258: whether THIS user may submit a manual MoMo deposit right now —
     * their branch has all three receiving details set AND the option is
     * switched on. MomoDepositService.submit() enforces this server-side,
     * so a direct API submit cannot bypass a switched-off or unset option.
     * A user with no branch (no setting row) has no receiving details, so
     * this is false — the deposit page never shows them the option either.
     */
    public boolean ghManualMomoAvailableFor(User user) {
        var saId = resolveBranchSuperAdmin(user);
        if (saId.isEmpty()) return false;
        var setting = settingRepo.findBySuperAdminId(saId.get()).orElse(null);
        // v297: MANUAL selected as the Ghana gateway makes manual the
        // branch's deposit method — available on details alone, whatever
        // the option toggle says. The toggle itself is never rewritten,
        // so reselecting a gateway restores its previous state.
        return setting != null && ghManualMomoRow(setting) != null
                && (ghManualMomoEnabled(setting) || "MANUAL".equals(healGh(setting)));
    }

    /**
     * Ghana merchant-code receiving details, or null when the super admin
     * has not saved a merchant ID and name. The name falls back to the
     * legacy account-name column so pre-v258 details remain usable.
     */
    public static Map<String, Object> ghManualMomoMerchantRow(BranchGatewaySetting s) {
        if (s == null || s.getGhManualMomoMerchantId() == null
                || s.getGhManualMomoMerchantId().isBlank()) {
            return null;
        }
        var name = s.getGhManualMomoMerchantName();
        if (name == null || name.isBlank()) name = s.getGhManualMomoAccountName();
        if (name == null || name.isBlank()) return null;
        var row = new LinkedHashMap<String, Object>();
        row.put("merchantId", s.getGhManualMomoMerchantId());
        row.put("name", name);
        row.put("merchantName", s.getGhManualMomoMerchantName());
        row.put("accountName", s.getGhManualMomoAccountName());
        return row;
    }

    /**
     * Whether the restored merchant-code option is switched on. Unlike the
     * number switch, null counts as OFF: preserved pre-v258 details stay
     * hidden until the SA saves them again or flips this toggle on.
     */
    public static boolean ghManualMomoMerchantEnabled(BranchGatewaySetting s) {
        return s != null && Boolean.TRUE.equals(s.getGhManualMomoMerchantEnabled());
    }

    /** Whether this user may submit through the merchant-code option now. */
    public boolean ghManualMomoMerchantAvailableFor(User user) {
        var saId = resolveBranchSuperAdmin(user);
        if (saId.isEmpty()) return false;
        var setting = settingRepo.findBySuperAdminId(saId.get()).orElse(null);
        return setting != null && ghManualMomoMerchantEnabled(setting)
                && ghManualMomoMerchantRow(setting) != null;
    }

    /**
     * Saved manual receiving details for the SA's own Gateways tab. Unlike
     * activeFor(), this returns details even when an option is switched
     * off, together with each independent enabled flag, so the SA can see
     * and flip either toggle back on without re-typing anything.
     */
    public Map<String, Object> saManualMomoSettings(User sa) {
        var setting = sa == null ? null
                : settingRepo.findBySuperAdminId(sa.getId()).orElse(null);
        var out = new LinkedHashMap<String, Object>();
        out.put("ghManualMomo", ghManualMomoRow(setting));
        out.put("ghManualMomoEnabled", ghManualMomoEnabled(setting));
        out.put("ghManualMomoMerchant", ghManualMomoMerchantRow(setting));
        out.put("ghManualMomoMerchantEnabled", ghManualMomoMerchantEnabled(setting));
        return out;
    }

    /**
     * This branch's withdrawal gate, normalised. Null / blank / unknown
     * (e.g. a row written before v230) reads as the default THREE_TIME,
     * so a missing or stale value can never break the withdrawal page.
     */
    public static String withdrawalGateOf(BranchGatewaySetting s) {
        if (s == null || s.getWithdrawalGate() == null) return DEFAULT_WITHDRAWAL_GATE;
        var v = s.getWithdrawalGate().trim().toUpperCase();
        return ALLOWED_WITHDRAWAL_GATES.contains(v) ? v : DEFAULT_WITHDRAWAL_GATE;
    }

    /** Active gateways for a user: their branch's setting, or the platform defaults. */
    public Map<String, Object> activeFor(User user) {
        var saId = resolveBranchSuperAdmin(user);
        var out = new LinkedHashMap<String, Object>();
        out.put("branchSuperAdminId", saId.map(UUID::toString).orElse(null));
        if (saId.isEmpty()) {
            out.put("ghGateway", platformDefaultGh());
            // v271: can the selected gateway actually start a deposit?
            out.put("ghGatewayLive", ghGatewayLiveFor(user, platformDefaultGh()));
            out.put("ghGatewayNotLiveReason", ghGatewayNotLiveReason(user, platformDefaultGh()));
            out.put("ngGateway", platformDefaultNg());
            out.put("ngGatewayLive", ngGatewayLiveFor(user, platformDefaultNg()));
            out.put("ngGatewayNotLiveReason", ngGatewayNotLiveReason(user, platformDefaultNg()));
            out.put("ngManualBank", null);
            out.put("ghManualMomo", null);
            out.put("ghManualMomoMerchant", null);
            out.put("withdrawalGate", DEFAULT_WITHDRAWAL_GATE);
            out.put("isBranchDefault", true);
            return out;
        }
        var setting = settingRepo.findBySuperAdminId(saId.get()).orElse(null);
        // v215: a stored gateway that is no longer allowed (e.g. RUSHPAY,
        // removed) falls back to the platform default instead of returning
        // a dead gateway the frontend cannot render.
        String gh = setting == null ? platformDefaultGh() : healGh(setting);
        out.put("ghGateway", gh);
        // v271: can the selected gateway actually start a deposit?
        out.put("ghGatewayLive", ghGatewayLiveFor(user, gh));
        out.put("ghGatewayNotLiveReason", ghGatewayNotLiveReason(user, gh));
        // v263: same heal on the Nigeria side — a stored gateway that is
        // no longer allowed (the removed gateway) falls back to the
        // platform default instead of returning a dead choice. The stored
        // row is left untouched; the SA's next toggle overwrites it.
        String ng = setting == null ? platformDefaultNg() : setting.getNgGateway();
        if (!ALLOWED_NG.contains(ng)) ng = healNg(setting);
        out.put("ngGateway", ng);
        out.put("ngGatewayLive", ngGatewayLiveFor(user, ng));
        out.put("ngGatewayNotLiveReason", ngGatewayNotLiveReason(user, ng));
        out.put("ngManualBank", ngManualBankRow(setting));
        out.put("ghManualMomo", (ghManualMomoEnabled(setting) || "MANUAL".equals(gh)) ? ghManualMomoRow(setting) : null); // v297
        out.put("ghManualMomoMerchant", ghManualMomoMerchantEnabled(setting)
                ? ghManualMomoMerchantRow(setting) : null);
        out.put("withdrawalGate", withdrawalGateOf(setting));
        out.put("isBranchDefault", setting == null);
        return out;
    }

    /**
     * v271: whether the selected Ghana gateway can actually START a
     * deposit for this user right now — the same branch -> platform DB
     * -> env resolution (decrypted, so a saved-but-unreadable key does
     * not count) each gateway's init uses. The deposit page reads this
     * via activeFor() and, when false, plainly says the gateway is not
     * live and disables Deposit BEFORE submit, instead of letting the
     * user confirm a prompt that can never be sent and only then
     * showing the missing-keys error. Boolean only — no key material,
     * source or last4 leaves this class here. Webhook-secret presence
     * is deliberately NOT required: the secret alone sends the prompt
     * and the status poll / background verifier settle it, so blocking
     * on a missing webhook secret would break working deposits.
     */
    public boolean ghGatewayLiveFor(User user, String gh) {
        try {
            var saId = resolveBranchSuperAdmin(user);
            switch (gh == null ? "" : gh) {
                case "MANUAL":
                    // v297: live only when the branch's manual MoMo
                    // details are set. Missing details = NOT LIVE and
                    // deposit disabled — never a silent gateway fallback.
                    if (saId.isEmpty()) return false;
                    var manualSetting = settingRepo.findBySuperAdminId(saId.get()).orElse(null);
                    return ghManualMomoRow(manualSetting) != null;
                case "DUOSEND":
                    return (saId.isPresent() && branchDuoSendSecretKey(saId.get()).isPresent())
                            || platformDuoSendSecretKey().isPresent()
                            || present(envDuoSendSecretKey);
                case "VELORA":
                    return (saId.isPresent()
                                && branchVeloraSecretKey(saId.get()).isPresent()
                                && branchVeloraDomain(saId.get()).isPresent())
                            || (platformVeloraSecretKey().isPresent()
                                && platformVeloraDomain().isPresent())
                            || (present(envVeloraSecretKey) && present(envVeloraDomain));
                case "KEVPAY":
                    return kevPayCredentialsFor(user).usable();
                case "ONEWALLET":
                    return oneWalletCredentialsFor(user).usable();
                case "ZENTPAY":
                    return zentPayCredentialsFor(user).usable();
                case "INSTANTPAY":
                    return instantPayCredentialsFor(user).usable();
                case "MEGAPAY":
                    return (saId.isPresent()
                                && branchMegaPaySecretKey(saId.get())
                                        .map(k -> megaPayModeForSecret(k) != null).orElse(false))
                            || platformMegaPaySecretKey()
                                    .map(k -> megaPayModeForSecret(k) != null).orElse(false)
                            || megaPayModeForSecret(envMegaPaySecretKey) != null;
                default: // AKWAPAY (and GMP, which the deposit page routes as AkwaPay)
                    return (saId.isPresent() && branchSecretKey(saId.get()).isPresent())
                            || present(envAkwaPaySecretKey);
            }
        } catch (Exception e) {
            // Never let a live-check failure break the deposit page:
            // unknown reads as live, and init still surfaces its error.
            return true;
        }
    }

    /** Plain not-live reason for the deposit page — no gateway label
     *  user-side (kevPay / One Wallet / ZentPay keys). */
    public String ghGatewayNotLiveReason(User user, String gh) {
        try {
            if ("MANUAL".equals(gh)) {
                if (!ghGatewayLiveFor(user, gh))
                    return "Manual MoMo deposits are not set up yet.";
                return null;
            }
            if ("KEVPAY".equals(gh)) {
                if (!kevPayCredentialsFor(user).usable())
                    return "Deposits are not live yet.";
                return null;
            }
            if ("ONEWALLET".equals(gh)) {
                if (!oneWalletCredentialsFor(user).usable())
                    return "Deposits are not live yet.";
                return null;
            }
            if ("ZENTPAY".equals(gh)) {
                if (!zentPayCredentialsFor(user).usable())
                    return "Deposits are not live yet.";
                return null;
            }
            if ("INSTANTPAY".equals(gh)) {
                if (!instantPayCredentialsFor(user).usable())
                    return "Deposits are not live yet.";
                return null;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /** v280: Nigeria One Wallet removed (checkout-only) — a saved
     *  ONEWALLET selection heals to manual bank when details are set,
     *  else the platform default. No SQL; stored row untouched. */
    /** v283: a saved Ghana selection that is no longer allowed (the
     *  removed gateway) heals to the platform default (AKWAPAY unless
     *  the owner set another) — mirror of healNg. No SQL; the stored
     *  row is left untouched and the SA's next toggle overwrites it. */
    public String healGh(BranchGatewaySetting setting) {
        if (setting != null && ALLOWED_GH.contains(setting.getGhGateway()))
            return setting.getGhGateway();
        return platformDefaultGh();
    }

    /** v287: the Ghana gateway actually selected for this user right
     *  now — same resolution activeFor() shows the deposit page
     *  (branch setting healed, else platform default). Deposit inits
     *  enforce selected = active with this, never a substitute. */
    public String selectedGhGatewayFor(User user) {
        var saId = resolveBranchSuperAdmin(user);
        if (saId.isEmpty()) return platformDefaultGh();
        var setting = settingRepo.findBySuperAdminId(saId.get()).orElse(null);
        return setting == null ? platformDefaultGh() : healGh(setting);
    }

    public String healNg(BranchGatewaySetting setting) {
        if (setting != null && ngManualBankRow(setting) != null) return "MANUAL";
        return platformDefaultNg();
    }

    public boolean ngGatewayLiveFor(User user, String ng) {
        return true;
    }

    public String ngGatewayNotLiveReason(User user, String ng) {
        return null;
    }

    // ─── Platform default gateways (v216, site-owner set) ──────────────

    /**
     * The platform default Ghana gateway, as set by the site owner in the
     * app — falls back to DEFAULT_GH (AKWAPAY) when unset or invalid.
     * This is the gateway a branch falls back to when it has no explicit
     * setting, and the fallback for a stored gateway that is no longer
     * allowed.
     */
    public String platformDefaultGh() {
        var row = platformSettingRepo.findById(PlatformSetting.SINGLETON_ID).orElse(null);
        var v = row == null ? null : row.getDefaultGhGateway();
        if (v == null || v.isBlank()) return DEFAULT_GH;
        v = v.trim().toUpperCase();
        return ALLOWED_GH.contains(v) ? v : DEFAULT_GH;
    }

    /** The platform default Nigeria gateway — falls back to DEFAULT_NG (GMP) when unset or invalid. */
    public String platformDefaultNg() {
        var row = platformSettingRepo.findById(PlatformSetting.SINGLETON_ID).orElse(null);
        var v = row == null ? null : row.getDefaultNgGateway();
        if (v == null || v.isBlank()) return DEFAULT_NG;
        v = v.trim().toUpperCase();
        return ALLOWED_NG.contains(v) ? v : DEFAULT_NG;
    }

    /** Current platform defaults for the site-owner panel. */
    public Map<String, Object> platformDefault() {
        var out = new LinkedHashMap<String, Object>();
        out.put("ghGateway", platformDefaultGh());
        out.put("ngGateway", platformDefaultNg());
        return out;
    }

    /**
     * Site owner sets the platform default gateways. Either value may be
     * omitted (null/blank = leave it as-is); at least one must be set.
     * Validated against ALLOWED_GH / ALLOWED_NG like every other setter.
     * Audit-logged with before/after.
     */
    @Transactional
    public Map<String, Object> setPlatformDefault(User owner, String gh, String ng) {
        var ghV = optGh(gh);
        var ngV = optNg(ng);
        if (ghV == null && ngV == null) {
            throw ApiException.badRequest("Set at least one default gateway (ghGateway or ngGateway).");
        }
        var before = platformDefault();
        var row = platformSettingRepo.findById(PlatformSetting.SINGLETON_ID)
                .orElseGet(() -> PlatformSetting.builder().id(PlatformSetting.SINGLETON_ID).build());
        if (ghV != null) row.setDefaultGhGateway(ghV);
        if (ngV != null) row.setDefaultNgGateway(ngV);
        row.setUpdatedAt(Instant.now());
        platformSettingRepo.save(row);
        var after = platformDefault();
        auditService.log(owner.getId(), "SET_PLATFORM_DEFAULT_GATEWAY", "platform_settings",
                PlatformSetting.SINGLETON_ID, before, after, null);
        return after;
    }

    public Map<String, Object> settingRow(BranchGatewaySetting s) {
        var row = new LinkedHashMap<String, Object>();
        row.put("superAdminId", s.getSuperAdminId().toString());
        row.put("ghGateway", healGh(s));
        row.put("ngGateway", ALLOWED_NG.contains(s.getNgGateway()) ? s.getNgGateway() : healNg(s));
        row.put("withdrawalGate", withdrawalGateOf(s));
        row.put("ngManualBank", ngManualBankRow(s));
        row.put("ghManualMomo", ghManualMomoRow(s));
        row.put("ghManualMomoEnabled", ghManualMomoEnabled(s));
        row.put("ghManualMomoMerchant", ghManualMomoMerchantRow(s));
        row.put("ghManualMomoMerchantEnabled", ghManualMomoMerchantEnabled(s));
        row.put("updatedBy", s.getUpdatedBy() == null ? null : s.getUpdatedBy().toString());
        row.put("updatedAt", s.getUpdatedAt() == null ? null : s.getUpdatedAt().toString());
        return row;
    }

    // ─── Super admin sets their own Nigeria manual bank details ──────────

    /**
     * Direct super-admin write — deliberately NOT the gateway-request flow.
     * These bank details are the super admin's OWN receiving account for
     * manual Nigerian deposits, so the super admin sets them directly and
     * they go live immediately. Saving details also flips the branch's
     * Nigeria gateway to MANUAL (checkout is no longer offered to Nigerian
     * users, so the stored gateway must say so). Plain ADMINs and the site
     * owner are refused here (the owner uses the owner endpoints, never a
     * branch's details).
     */
    @Transactional
    public Map<String, Object> setNgManualBank(User sa, String bankName, String accountNumber, String accountName) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set manual bank details for their branch.");
        }
        var bank = bankName == null ? "" : bankName.trim();
        var accNo = accountNumber == null ? "" : accountNumber.trim();
        var accName = accountName == null ? "" : accountName.trim();
        if (bank.isEmpty() || accNo.isEmpty() || accName.isEmpty()) {
            throw ApiException.badRequest("Bank name, account number and account name are all required.");
        }
        if (bank.length() > 100 || accNo.length() > 50 || accName.length() > 100) {
            throw ApiException.badRequest("Bank details are too long (bank name / account name max 100, account number max 50).");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = ngManualBankRow(setting);
        var beforeNg = setting.getNgGateway();
        setting.setNgManualBankName(bank);
        setting.setNgManualAccountNumber(accNo);
        setting.setNgManualAccountName(accName);
        setting.setNgGateway("MANUAL");
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        auditService.log(sa.getId(), "SET_NG_MANUAL_BANK", "branch_gateway_settings", saved.getId(),
                before == null ? null : Map.of("ngManualBank", before, "ngGateway", beforeNg),
                Map.of("ngManualBank", ngManualBankRow(saved), "ngGateway", "MANUAL"), null);
        return ngManualBankRow(saved);


    }

    // ─── Super admin sets their own Ghana manual MoMo details ──────────

    /**
     * Direct super-admin write — deliberately NOT the gateway-request flow.
     * These MoMo details are the super admin's OWN receiving number for
     * manual Ghanaian deposits (v258: number, name, network), so the super
     * admin sets them directly and they go live immediately. Unlike
     * setNgManualBank, this does NOT flip ghGateway: manual MoMo is an
     * ADDITIONAL deposit option next to the gateway checkout, not a
     * replacement for it. Plain ADMINs and the site owner are refused here
     * (the owner uses the owner endpoints, never a branch's details).
     */
    @Transactional
    public Map<String, Object> setGhManualMomo(User sa, String number, String name, String network) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set manual MoMo details for their branch.");
        }
        var num = number == null ? "" : number.trim();
        var nm = name == null ? "" : name.trim();
        var net = network == null ? "" : network.trim().toUpperCase();
        if (num.isEmpty() || nm.isEmpty() || net.isEmpty()) {
            throw ApiException.badRequest("MoMo number, name and network are all required.");
        }
        if (!ALLOWED_GH_MOMO_NETWORKS.contains(net)) {
            throw ApiException.badRequest("Network must be one of: MTN, Telecel, AirtelTigo, G-Money.");
        }
        if (num.length() > 50 || nm.length() > 100 || net.length() > 20) {
            throw ApiException.badRequest("Manual MoMo details are too long (number max 50, name max 100).");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = ghManualMomoRow(setting);
        setting.setGhManualMomoNumber(num);
        setting.setGhManualMomoName(nm);
        setting.setGhManualMomoNetwork(net);
        if (setting.getGhManualMomoEnabled() == null) {
            setting.setGhManualMomoEnabled(true);
        }
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        auditService.log(sa.getId(), "SET_GH_MANUAL_MOMO", "branch_gateway_settings", saved.getId(),
                before == null ? null : Map.of("ghManualMomo", before),
                Map.of("ghManualMomo", ghManualMomoRow(saved)), null);
        return ghManualMomoRow(saved);
    }

    /**
     * On/off switch for the branch's Ghana manual MoMo option. Flipping it
     * off hides the manual option from Ghanaian users but keeps the saved
     * merchant details (the SA panel still shows them, and flipping back on
     * restores the option with no re-typing). Requires details to be set
     * before it can be turned on. Direct SA write, audit-logged.
     */
    @Transactional
    public Map<String, Object> setGhManualMomoEnabled(User sa, boolean enabled) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can change the manual MoMo option for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId()).orElse(null);
        if (setting == null || ghManualMomoRow(setting) == null) {
            throw ApiException.badRequest("Set your MoMo number, name and network first — there is nothing to switch on yet.");
        }
        var before = ghManualMomoEnabled(setting);
        setting.setGhManualMomoEnabled(enabled);
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        auditService.log(sa.getId(), "SET_GH_MANUAL_MOMO_ENABLED", "branch_gateway_settings", saved.getId(),
                Map.of("ghManualMomoEnabled", before),
                Map.of("ghManualMomoEnabled", ghManualMomoEnabled(saved)), null);
        var out = new LinkedHashMap<String, Object>();
        out.put("ghManualMomo", ghManualMomoRow(saved));
        out.put("ghManualMomoEnabled", ghManualMomoEnabled(saved));
        return out;
    }

    /**
     * Direct super-admin write of the branch's Ghana merchant-code details
     * (merchant ID + name). This is independent of the number option: it
     * neither changes ghGateway nor touches the number details/switch.
     * Saving switches the merchant option on when its flag is still null;
     * an explicit OFF choice is preserved when details are edited.
     */
    @Transactional
    public Map<String, Object> setGhManualMomoMerchant(User sa, String merchantId, String name) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set merchant-code details for their branch.");
        }
        var code = merchantId == null ? "" : merchantId.trim();
        var nm = name == null ? "" : name.trim();
        if (code.isEmpty() || nm.isEmpty()) {
            throw ApiException.badRequest("Merchant ID and name are both required.");
        }
        if (code.length() > 50 || nm.length() > 100) {
            throw ApiException.badRequest("Merchant details are too long (merchant ID max 50, name max 100).");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = ghManualMomoMerchantRow(setting);
        setting.setGhManualMomoMerchantId(code);
        setting.setGhManualMomoMerchantName(nm);
        if (setting.getGhManualMomoAccountName() == null
                || setting.getGhManualMomoAccountName().isBlank()) {
            setting.setGhManualMomoAccountName(nm);
        }
        if (setting.getGhManualMomoMerchantEnabled() == null) {
            setting.setGhManualMomoMerchantEnabled(true);
        }
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        auditService.log(sa.getId(), "SET_GH_MANUAL_MOMO_MERCHANT", "branch_gateway_settings", saved.getId(),
                before == null ? null : Map.of("ghManualMomoMerchant", before),
                Map.of("ghManualMomoMerchant", ghManualMomoMerchantRow(saved)), null);
        return ghManualMomoMerchantRow(saved);
    }

    /**
     * Independent on/off switch for the merchant-code option. It does not
     * affect the number option, and saved merchant details stay in place
     * while off so flipping back on needs no re-typing.
     */
    @Transactional
    public Map<String, Object> setGhManualMomoMerchantEnabled(User sa, boolean enabled) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can change the merchant-code option for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId()).orElse(null);
        if (setting == null || ghManualMomoMerchantRow(setting) == null) {
            throw ApiException.badRequest("Set your merchant ID and name first — there is nothing to switch on yet.");
        }
        var before = ghManualMomoMerchantEnabled(setting);
        setting.setGhManualMomoMerchantEnabled(enabled);
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        auditService.log(sa.getId(), "SET_GH_MANUAL_MOMO_MERCHANT_ENABLED", "branch_gateway_settings", saved.getId(),
                Map.of("ghManualMomoMerchantEnabled", before),
                Map.of("ghManualMomoMerchantEnabled", ghManualMomoMerchantEnabled(saved)), null);
        var out = new LinkedHashMap<String, Object>();
        out.put("ghManualMomoMerchant", ghManualMomoMerchantRow(saved));
        out.put("ghManualMomoMerchantEnabled", ghManualMomoMerchantEnabled(saved));
        return out;
    }

    // ─── Super admin's OWN Ghana (AkwaPay) credentials ─────────────────

    private String requireKeySecret() {
        if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) {
            throw ApiException.badRequest(
                    "Gateway key encryption is not configured on the server (GATEWAY_KEY_SECRET).");
        }
        return gatewayKeySecret;
    }

    /** Masked key status only — values are never returned. */
    public Map<String, Object> ghanaKeyStatus(UUID saId) {
        var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
        boolean secretSet = setting != null
                && setting.getGhAkwapaySecretKey() != null
                && !setting.getGhAkwapaySecretKey().isBlank();
        boolean whSet = setting != null
                && setting.getGhAkwapayWebhookSecret() != null
                && !setting.getGhAkwapayWebhookSecret().isBlank();
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", secretSet);
        out.put("secretKeyLast4", secretSet ? setting.getGhAkwapaySecretKeyLast4() : null);
        out.put("webhookSecretSet", whSet);
        return out;
    }

    /**
     * v270: masked PLATFORM AkwaPay credential status. There is no
     * platform DB row for AkwaPay — the platform key IS the env pair
     * (AKWAPAY_SECRET_KEY + AKWAPAY_WEBHOOK_SECRET, read by
     * AkwaPayController) — so this reports env presence only, never a
     * value. usable = both halves present, matching the branch rule.
     */
    public Map<String, Object> platformGhanaKeyStatus() {
        boolean keySet = present(envAkwaPaySecretKey);
        boolean whSet = present(envAkwaPayWebhookSecret);
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", keySet);
        out.put("webhookSecretSet", whSet);
        out.put("envSecretSet", keySet);
        out.put("envWebhookSecretSet", whSet);
        out.put("usable", keySet && whSet);
        return out;
    }

    /**
     * Direct super-admin write of their OWN AkwaPay credentials for
     * Ghana deposits on their branch. Blank fields keep their current
     * value; clear=true wipes both halves back to the platform key.
     * Values are encrypted before storage; audit logs carry only
     * set/unset + last4, never a value.
     */
    @Transactional
    // v254: evict BEFORE the save runs, so any re-read inside this call
    // (and every deposit-path read after it) sees the new keys, never a
    // cached old one. The v246 save-verify re-reads the row directly and
    // is unaffected by the cache either way.
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setGhanaKeys(User sa, String secretKey, String webhookSecret, boolean clear) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set AkwaPay credentials for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = ghanaKeyStatus(sa.getId());
        if (clear) {
            setting.setGhAkwapaySecretKey(null);
            setting.setGhAkwapaySecretKeyLast4(null);
            setting.setGhAkwapayWebhookSecret(null);
        } else {
            String ks = requireKeySecret();
            boolean touched = false;
            if (secretKey != null && !secretKey.isBlank()) {
                String v = secretKey.trim();
                try {
                    setting.setGhAkwapaySecretKey(GatewaySecretCrypto.encrypt(v, ks));
                } catch (Exception e) {
                    throw ApiException.badRequest("Could not store the secret key.");
                }
                setting.setGhAkwapaySecretKeyLast4(v.length() <= 4 ? v : v.substring(v.length() - 4));
                touched = true;
            }
            if (webhookSecret != null && !webhookSecret.isBlank()) {
                try {
                    setting.setGhAkwapayWebhookSecret(GatewaySecretCrypto.encrypt(webhookSecret.trim(), ks));
                } catch (Exception e) {
                    throw ApiException.badRequest("Could not store the webhook secret.");
                }
                touched = true;
            }
            if (!touched) {
                throw ApiException.badRequest("Enter a secret key, a webhook secret, or use Remove to go back to the platform key.");
            }
        }
        boolean finalSecret = setting.getGhAkwapaySecretKey() != null && !setting.getGhAkwapaySecretKey().isBlank();
        boolean finalWh = setting.getGhAkwapayWebhookSecret() != null && !setting.getGhAkwapayWebhookSecret().isBlank();
        if (finalSecret != finalWh) {
            throw ApiException.badRequest("Save both the secret key and the webhook secret together — a key without its webhook secret creates prompts that can never settle.");
        }
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        var after = ghanaKeyStatus(sa.getId());
        auditService.log(sa.getId(), "SET_GHANA_KEYS", "branch_gateway_settings", saved.getId(),
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(before.get("secretKeyLast4")),
                        "webhookSecretSet", before.get("webhookSecretSet")),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(after.get("secretKeyLast4")),
                        "webhookSecretSet", after.get("webhookSecretSet")), null);
        return after;
    }

    /** Decrypted branch secret key, or empty when unset/unreadable. */
    // v254: cached 60s in "gatewayKeys" (see CacheConfig) — the deposit
    // status polls resolve keys every 250ms. Evicted on every key save.
    // NOTE: Spring does not cache an empty Optional, so an unset key still
    // reads the row per call; a SET key is the hot path and is cached.
    @Cacheable(value = "gatewayKeys", key = "'akwa-branch-secret:' + #saId")
    public Optional<String> branchSecretKey(UUID saId) {
        try {
            if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) return Optional.empty();
            var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
            if (setting == null || setting.getGhAkwapaySecretKey() == null
                    || setting.getGhAkwapaySecretKey().isBlank()) return Optional.empty();
            return Optional.of(GatewaySecretCrypto.decrypt(setting.getGhAkwapaySecretKey(), gatewayKeySecret));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** Decrypted branch webhook secret, or empty when unset/unreadable. */
    // v254: cached 60s in "gatewayKeys" (see CacheConfig) — the deposit
    // status polls resolve keys every 250ms. Evicted on every key save.
    // NOTE: Spring does not cache an empty Optional, so an unset key still
    // reads the row per call; a SET key is the hot path and is cached.
    @Cacheable(value = "gatewayKeys", key = "'akwa-branch-webhook:' + #saId")
    public Optional<String> branchWebhookSecret(UUID saId) {
        try {
            if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) return Optional.empty();
            var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
            if (setting == null || setting.getGhAkwapayWebhookSecret() == null
                    || setting.getGhAkwapayWebhookSecret().isBlank()) return Optional.empty();
            return Optional.of(GatewaySecretCrypto.decrypt(setting.getGhAkwapayWebhookSecret(), gatewayKeySecret));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    // ─── Branch deposits maintenance mode (v161) ──────────────────────────
    // A super admin can pause ALL deposits for their branch. The deposit
    // page shows maintenance instead of the form, and the Ghana deposit
    // inits refuse to start (400). Null on the row = enabled (the default),
    // so existing branches change nothing until their super admin flips it.
    public boolean depositsEnabledFor(User user) {
        var saId = resolveBranchSuperAdmin(user);
        if (saId.isEmpty()) return true;
        var setting = settingRepo.findBySuperAdminId(saId.get()).orElse(null);
        if (setting == null || setting.getDepositsEnabled() == null) return true;
        return setting.getDepositsEnabled();
    }

    /**
     * v297: MANUAL selected as the Ghana gateway deactivates every
     * gateway prompt for the branch. Each Ghana gateway init calls
     * this first and rejects plainly — manual MoMo is the only Ghana
     * deposit method until a gateway is reselected. The manual submit
     * itself (MomoDepositService) deliberately does NOT call this.
     */
    public void requireGhGatewayNotManual(User user) {
        if ("MANUAL".equals(selectedGhGatewayFor(user)))
            throw ApiException.badRequest(
                    "Manual MoMo deposit is selected for your branch — gateway deposits are off. Use the manual MoMo option.");
    }

    public void requireDepositsEnabled(User user) {
        if (!depositsEnabledFor(user))
            throw ApiException.badRequest("Deposits are under maintenance for your branch. Please try again later.");
        requireReferralForDeposit(user);
    }

    /**
     * v217: a regular player must be linked to a referral code before they
     * can deposit. Admins / super admins / the site owner are exempt — they
     * don't fall under another SA. A user with a Referral row OR a
     * referredViaLinkId counts as linked.
     */
    public void requireReferralForDeposit(User user) {
        if (user == null || user.getRole() != UserRole.USER) return;
        boolean linked = user.getReferredViaLinkId() != null
                || referralRepo.findByUserId(user.getId()).isPresent();
        if (!linked)
            throw ApiException.badRequest("Set your referral code in Account before you can deposit.");
    }

    @Transactional
    public Map<String, Object> setDepositsEnabled(User sa, boolean enabled) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can pause deposits for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        boolean before = setting.getDepositsEnabled() == null || setting.getDepositsEnabled();
        setting.setDepositsEnabled(enabled);
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        auditService.log(sa.getId(), "SET_DEPOSITS_ENABLED", "branch_gateway_settings", saved.getId(),
                Map.of("depositsEnabled", before),
                Map.of("depositsEnabled", enabled), null);
        return Map.of("depositsEnabled", enabled);
    }

    /**
     * v230: the super admin picks their branch's withdrawal gate —
     * THREE_TIME (the old v210 3-time deposit gate, the default) or BAR
     * (the current bar gate). Direct set, no owner approval: it is the
     * branch's own gate, and it goes live immediately for every user on
     * the branch. Any other value is refused with 400. Plain ADMINs and
     * the site owner are refused here (the owner uses the owner
     * endpoints, never a branch's setting).
     */
    @Transactional
    public Map<String, Object> setWithdrawalGate(User sa, String gate) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set the withdrawal gate for their branch.");
        }
        if (gate == null || gate.isBlank()) {
            throw ApiException.badRequest("withdrawalGate is required (THREE_TIME or BAR).");
        }
        var v = gate.trim().toUpperCase();
        if (!ALLOWED_WITHDRAWAL_GATES.contains(v)) {
            throw ApiException.badRequest("withdrawalGate must be THREE_TIME or BAR.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        String before = withdrawalGateOf(setting);
        setting.setWithdrawalGate(v);
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        auditService.log(sa.getId(), "SET_WITHDRAWAL_GATE", "branch_gateway_settings", saved.getId(),
                Map.of("withdrawalGate", before),
                Map.of("withdrawalGate", v), null);
        return Map.of("withdrawalGate", v);
    }


    /** Branch super admin for a user id (webhook routing has no principal). */

    // ─── DuoSend keys (v220) — mirrors the AkwaPay keys block above ─────────
    // Branch secret key + webhook secret, both-or-neither; platform keys
    // the same, set by the site owner. Resolution order everywhere:
    // branch -> platform DB -> env.

    /** Masked branch DuoSend key status only — the values are never returned. */
    public Map<String, Object> duoSendKeyStatus(UUID saId) {
        var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
        boolean keySet = setting != null
                && setting.getGhDuosendSecretKey() != null
                && !setting.getGhDuosendSecretKey().isBlank();
        boolean whSet = setting != null
                && setting.getGhDuosendWebhookSecret() != null
                && !setting.getGhDuosendWebhookSecret().isBlank();
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", keySet);
        out.put("secretKeyLast4", keySet ? setting.getGhDuosendSecretKeyLast4() : null);
        out.put("webhookSecretSet", whSet);
        out.put("webhookSecretLast4", whSet ? setting.getGhDuosendWebhookSecretLast4() : null);
        return out;
    }

    /**
     * Decrypted branch DuoSend keys for the eye toggle in the SA Gateways
     * tab. Super-admin only, own branch. Audit-logged (set/unset + last4
     * only — the values are returned to the caller and never logged).
     */
    public Map<String, Object> revealDuoSendKeys(User sa) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can view their branch DuoSend keys.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId()).orElse(null);
        var status = duoSendKeyStatus(sa.getId());
        auditService.log(sa.getId(), "REVEAL_DUOSEND_KEYS", "branch_gateway_settings",
                setting == null ? null : setting.getId(),
                Map.of("secretKeySet", status.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(status.get("secretKeyLast4")),
                        "webhookSecretSet", status.get("webhookSecretSet")),
                Map.of(), null);
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKey", branchDuoSendSecretKey(sa.getId()).orElse(null));
        out.put("webhookSecret", branchDuoSendWebhookSecret(sa.getId()).orElse(null));
        return out;
    }

    /**
     * Direct super-admin write of their OWN DuoSend credentials for Ghana
     * deposits on their branch. Blank fields keep their current value;
     * clear=true wipes both halves back to the platform keys. Values are
     * encrypted before storage; audit logs carry only set/unset + last4,
     * never a value. DuoSend needs BOTH halves: the secret key (Bearer
     * auth) creates intents, and the webhook secret verifies settlement
     * webhooks (HMAC) — a key without its webhook secret creates payments
     * that can never settle by webhook, so both-or-neither.
     */
    @Transactional
    // v254: evict BEFORE the save runs, so any re-read inside this call
    // (and every deposit-path read after it) sees the new keys, never a
    // cached old one. The v246 save-verify re-reads the row directly and
    // is unaffected by the cache either way.
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setDuoSendKeys(User sa, String secretKey, String webhookSecret, boolean clear) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set DuoSend credentials for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = duoSendKeyStatus(sa.getId());
        if (clear) {
            setting.setGhDuosendSecretKey(null);
            setting.setGhDuosendSecretKeyLast4(null);
            setting.setGhDuosendWebhookSecret(null);
            setting.setGhDuosendWebhookSecretLast4(null);
        } else {
            String ks = requireKeySecret();
            boolean touched = false;
            if (secretKey != null && !secretKey.isBlank()) {
                String v = secretKey.trim();
                try {
                    setting.setGhDuosendSecretKey(GatewaySecretCrypto.encrypt(v, ks));
                } catch (Exception e) {
                    throw ApiException.badRequest("Could not store the secret key.");
                }
                setting.setGhDuosendSecretKeyLast4(v.length() <= 4 ? v : v.substring(v.length() - 4));
                touched = true;
            }
            if (webhookSecret != null && !webhookSecret.isBlank()) {
                String v = webhookSecret.trim();
                try {
                    setting.setGhDuosendWebhookSecret(GatewaySecretCrypto.encrypt(v, ks));
                } catch (Exception e) {
                    throw ApiException.badRequest("Could not store the webhook secret.");
                }
                setting.setGhDuosendWebhookSecretLast4(v.length() <= 4 ? v : v.substring(v.length() - 4));
                touched = true;
            }
            if (!touched) {
                throw ApiException.badRequest("Enter a secret key, a webhook secret, or use Remove to go back to the platform keys.");
            }
        }
        boolean finalKey = setting.getGhDuosendSecretKey() != null && !setting.getGhDuosendSecretKey().isBlank();
        boolean finalWh = setting.getGhDuosendWebhookSecret() != null && !setting.getGhDuosendWebhookSecret().isBlank();
        if (finalKey != finalWh) {
            throw ApiException.badRequest("Save both the secret key and the webhook secret together — a key without its webhook secret creates payments that can never settle by webhook.");
        }
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        var after = duoSendKeyStatus(sa.getId());
        auditService.log(sa.getId(), "SET_DUOSEND_KEYS", "branch_gateway_settings", saved.getId(),
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(before.get("secretKeyLast4")),
                        "webhookSecretSet", before.get("webhookSecretSet")),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(after.get("secretKeyLast4")),
                        "webhookSecretSet", after.get("webhookSecretSet")), null);
        return after;
    }

    /** Decrypted branch DuoSend secret key, or empty when unset/unreadable. */
    // v254: cached 60s in "gatewayKeys" (see CacheConfig) — the deposit
    // status polls resolve keys every 250ms. Evicted on every key save.
    // NOTE: Spring does not cache an empty Optional, so an unset key still
    // reads the row per call; a SET key is the hot path and is cached.
    @Cacheable(value = "gatewayKeys", key = "'ds-branch-secret:' + #saId")
    public Optional<String> branchDuoSendSecretKey(UUID saId) {
        try {
            if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) return Optional.empty();
            var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
            if (setting == null || setting.getGhDuosendSecretKey() == null
                    || setting.getGhDuosendSecretKey().isBlank()) return Optional.empty();
            return Optional.of(GatewaySecretCrypto.decrypt(setting.getGhDuosendSecretKey(), gatewayKeySecret));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** Decrypted branch DuoSend webhook secret, or empty when unset/unreadable. */
    // v254: cached 60s in "gatewayKeys" (see CacheConfig) — the deposit
    // status polls resolve keys every 250ms. Evicted on every key save.
    // NOTE: Spring does not cache an empty Optional, so an unset key still
    // reads the row per call; a SET key is the hot path and is cached.
    @Cacheable(value = "gatewayKeys", key = "'ds-branch-webhook:' + #saId")
    public Optional<String> branchDuoSendWebhookSecret(UUID saId) {
        try {
            if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) return Optional.empty();
            var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
            if (setting == null || setting.getGhDuosendWebhookSecret() == null
                    || setting.getGhDuosendWebhookSecret().isBlank()) return Optional.empty();
            return Optional.of(GatewaySecretCrypto.decrypt(setting.getGhDuosendWebhookSecret(), gatewayKeySecret));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** Masked PLATFORM DuoSend key status only — the values are never returned. */
    public Map<String, Object> platformDuoSendKeyStatus() {
        var row = platformKeyRepo.findById("DUOSEND").orElse(null);
        boolean keySet = row != null
                && row.getEncryptedSecretKey() != null
                && !row.getEncryptedSecretKey().isBlank();
        boolean whSet = row != null
                && row.getEncryptedWebhookSecret() != null
                && !row.getEncryptedWebhookSecret().isBlank();
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", keySet);
        out.put("secretKeyLast4", keySet ? row.getSecretKeyLast4() : null);
        out.put("webhookSecretSet", whSet);
        out.put("webhookSecretLast4", whSet ? row.getWebhookSecretLast4() : null);
        // v270: env pair also serves deposits (branch -> platform DB ->
        // env), so usable covers both. Presence only, never values.
        boolean envKey = present(envDuoSendSecretKey);
        boolean envWh = present(envDuoSendWebhookSecret);
        out.put("envSecretSet", envKey);
        out.put("envWebhookSecretSet", envWh);
        out.put("usable", (keySet && whSet) || (envKey && envWh));
        return out;
    }

    /**
     * Site-owner write of the PLATFORM (general) DuoSend secret key +
     * webhook secret. Used when a branch has NOT set its own keys.
     * clear=true deletes the row and goes back to the env keys. Encrypted
     * before storage; audit logs carry only set/unset + last4, never the
     * values. Both halves are saved together, like the branch keys.
     */
    @Transactional
    // v254: evict BEFORE the save runs, so any re-read inside this call
    // (and every deposit-path read after it) sees the new keys, never a
    // cached old one. The v246 save-verify re-reads the row directly and
    // is unaffected by the cache either way.
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setPlatformDuoSendKey(User owner, String secretKey, String webhookSecret, boolean clear) {
        if (owner == null || owner.getRole() != UserRole.SITE_OWNER) {
            throw ApiException.forbidden("Only the site owner can set the platform DuoSend keys.");
        }
        var before = platformDuoSendKeyStatus();
        if (clear) {
            platformKeyRepo.deleteById("DUOSEND");
        } else {
            String ks = requireKeySecret();
            var existing = platformKeyRepo.findById("DUOSEND").orElse(null);
            // Start from the saved row (a blank field keeps its current
            // value); then the final row must have both halves or neither.
            String encKey = existing == null ? null : existing.getEncryptedSecretKey();
            String last4Key = existing == null ? null : existing.getSecretKeyLast4();
            String encWh = existing == null ? null : existing.getEncryptedWebhookSecret();
            String last4Wh = existing == null ? null : existing.getWebhookSecretLast4();
            try {
                if (secretKey != null && !secretKey.isBlank()) {
                    String v = secretKey.trim();
                    encKey = GatewaySecretCrypto.encrypt(v, ks);
                    last4Key = v.length() <= 4 ? v : v.substring(v.length() - 4);
                }
                if (webhookSecret != null && !webhookSecret.isBlank()) {
                    String v = webhookSecret.trim();
                    encWh = GatewaySecretCrypto.encrypt(v, ks);
                    last4Wh = v.length() <= 4 ? v : v.substring(v.length() - 4);
                }
            } catch (Exception e) {
                throw ApiException.badRequest("Could not store the DuoSend keys.");
            }
            if ((encKey == null || encKey.isBlank()) != (encWh == null || encWh.isBlank())) {
                throw ApiException.badRequest("Save both the secret key and the webhook secret together — a key without its webhook secret creates payments that can never settle by webhook.");
            }
            if (encKey == null || encKey.isBlank()) {
                throw ApiException.badRequest("Enter the DuoSend secret key and webhook secret, or use Remove to go back to the env keys.");
            }
            platformKeyRepo.save(PlatformGatewayKey.builder()
                    .gateway("DUOSEND")
                    .encryptedSecretKey(encKey)
                    .secretKeyLast4(last4Key)
                    .encryptedWebhookSecret(encWh)
                    .webhookSecretLast4(last4Wh)
                    .updatedAt(Instant.now())
                    .build());
        }
        var after = platformDuoSendKeyStatus();
        auditService.log(owner.getId(), "SET_PLATFORM_DUOSEND_KEYS", "platform_gateway_keys", null,
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(before.get("secretKeyLast4")),
                        "webhookSecretSet", before.get("webhookSecretSet")),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(after.get("secretKeyLast4")),
                        "webhookSecretSet", after.get("webhookSecretSet")), null);
        return after;
    }

    /** Decrypted PLATFORM DuoSend secret key, or empty when unset/unreadable. */
    // v254: cached 60s in "gatewayKeys" (see CacheConfig) — the deposit
    // status polls resolve keys every 250ms. Evicted on every key save.
    // NOTE: Spring does not cache an empty Optional, so an unset key still
    // reads the row per call; a SET key is the hot path and is cached.
    @Cacheable(value = "gatewayKeys", key = "'ds-platform-secret'")
    public Optional<String> platformDuoSendSecretKey() {
        try {
            if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) return Optional.empty();
            var row = platformKeyRepo.findById("DUOSEND").orElse(null);
            if (row == null || row.getEncryptedSecretKey() == null
                    || row.getEncryptedSecretKey().isBlank()) return Optional.empty();
            return Optional.of(GatewaySecretCrypto.decrypt(row.getEncryptedSecretKey(), gatewayKeySecret));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** Decrypted PLATFORM DuoSend webhook secret, or empty when unset/unreadable. */
    // v254: cached 60s in "gatewayKeys" (see CacheConfig) — the deposit
    // status polls resolve keys every 250ms. Evicted on every key save.
    // NOTE: Spring does not cache an empty Optional, so an unset key still
    // reads the row per call; a SET key is the hot path and is cached.
    @Cacheable(value = "gatewayKeys", key = "'ds-platform-webhook'")
    public Optional<String> platformDuoSendWebhookSecret() {
        try {
            if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) return Optional.empty();
            var row = platformKeyRepo.findById("DUOSEND").orElse(null);
            if (row == null || row.getEncryptedWebhookSecret() == null
                    || row.getEncryptedWebhookSecret().isBlank()) return Optional.empty();
            return Optional.of(GatewaySecretCrypto.decrypt(row.getEncryptedWebhookSecret(), gatewayKeySecret));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Decrypted platform DuoSend keys for the eye toggle in the owner
     * panel. Site-owner only. Audit-logged (set/unset + last4 only).
     */
    public Map<String, Object> revealPlatformDuoSendKeys(User owner) {
        if (owner == null || owner.getRole() != UserRole.SITE_OWNER) {
            throw ApiException.forbidden("Only the site owner can view the platform DuoSend keys.");
        }
        var status = platformDuoSendKeyStatus();
        auditService.log(owner.getId(), "REVEAL_PLATFORM_DUOSEND_KEYS", "platform_gateway_keys", null,
                Map.of("secretKeySet", status.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(status.get("secretKeyLast4")),
                        "webhookSecretSet", status.get("webhookSecretSet")),
                Map.of(), null);
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKey", platformDuoSendSecretKey().orElse(null));
        out.put("webhookSecret", platformDuoSendWebhookSecret().orElse(null));
        return out;
    }

    // ─── Velora credentials (v263) — mirrors the DuoSend block above ────────
    // Ghana only (hosted OTP checkout). The merchant secret is the Bearer
    // auth for initialize/verify AND the HMAC key for the signed callback,
    // so there is no separate webhook secret; the second half is the
    // APPROVED DOMAIN sent on every initialize (must be listed under
    // Allowed domains in the Velora dashboard). Secret + domain are
    // both-or-neither; platform credentials the same, set by the site
    // owner. Resolution order everywhere: branch -> platform DB -> env.

    /**
     * Normalises an approved domain to a bare lowercase hostname: scheme,
     * path, port and trailing dot are stripped ("https://www.7upsport.com/"
     * -> "www.7upsport.com"). Returns null when blank; throws when what is
     * left cannot be a hostname, so a pasted URL with spaces or a bare word
     * never reaches Velora as the domain.
     */
    private static String normalizeVeloraDomain(String raw) {
        if (raw == null || raw.isBlank()) return null;
        var v = raw.trim().toLowerCase();
        v = v.replaceFirst("^https?://", "");
        int slash = v.indexOf('/');
        if (slash >= 0) v = v.substring(0, slash);
        int colon = v.indexOf(':');
        if (colon >= 0) v = v.substring(0, colon);
        if (v.endsWith(".")) v = v.substring(0, v.length() - 1);
        if (!v.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")) {
            throw ApiException.badRequest("Approved domain must be a hostname like www.7upsport.com (no https://, no path).");
        }
        return v;
    }

    /** Masked branch Velora credential status only — the secret is never returned. */
    public Map<String, Object> veloraKeyStatus(UUID saId) {
        var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
        boolean keySet = setting != null
                && setting.getGhVeloraSecretKey() != null
                && !setting.getGhVeloraSecretKey().isBlank();
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", keySet);
        out.put("secretKeyLast4", keySet ? setting.getGhVeloraSecretKeyLast4() : null);
        out.put("domain", setting == null ? null : setting.getGhVeloraDomain());
        return out;
    }

    /**
     * Decrypted branch Velora secret for the eye toggle in the SA Gateways
     * tab. Super-admin only, own branch. Audit-logged (set/unset + last4
     * only — the value is returned to the caller and never logged).
     */
    public Map<String, Object> revealVeloraKeys(User sa) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can view their branch Velora secret.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId()).orElse(null);
        var status = veloraKeyStatus(sa.getId());
        auditService.log(sa.getId(), "REVEAL_VELORA_KEYS", "branch_gateway_settings",
                setting == null ? null : setting.getId(),
                Map.of("secretKeySet", status.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(status.get("secretKeyLast4")),
                        "domain", String.valueOf(status.get("domain"))),
                Map.of(), null);
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKey", branchVeloraSecretKey(sa.getId()).orElse(null));
        out.put("domain", status.get("domain"));
        return out;
    }

    /**
     * Direct super-admin write of their OWN Velora credentials for Ghana
     * deposits on their branch. Blank fields keep their current value;
     * clear=true wipes both halves back to the platform credentials. The
     * secret is encrypted before storage; audit logs carry only
     * set/unset + last4 + domain, never the secret. Secret and approved
     * domain are both-or-neither: a secret without its domain (or the
     * reverse) can never initialize a collection.
     */
    @Transactional
    // v254: evict BEFORE the save runs, so any re-read inside this call
    // (and every deposit-path read after it) sees the new credentials,
    // never a cached old one.
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setVeloraKeys(User sa, String secretKey, String domain, boolean clear) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set Velora credentials for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = veloraKeyStatus(sa.getId());
        if (clear) {
            setting.setGhVeloraSecretKey(null);
            setting.setGhVeloraSecretKeyLast4(null);
            setting.setGhVeloraDomain(null);
        } else {
            String ks = requireKeySecret();
            boolean touched = false;
            if (secretKey != null && !secretKey.isBlank()) {
                String v = secretKey.trim();
                try {
                    setting.setGhVeloraSecretKey(GatewaySecretCrypto.encrypt(v, ks));
                } catch (Exception e) {
                    throw ApiException.badRequest("Could not store the secret key.");
                }
                setting.setGhVeloraSecretKeyLast4(v.length() <= 4 ? v : v.substring(v.length() - 4));
                touched = true;
            }
            var dom = normalizeVeloraDomain(domain);
            if (dom != null) {
                setting.setGhVeloraDomain(dom);
                touched = true;
            }
            if (!touched) {
                throw ApiException.badRequest("Enter a secret key, an approved domain, or use Remove to go back to the platform credentials.");
            }
        }
        boolean finalKey = setting.getGhVeloraSecretKey() != null && !setting.getGhVeloraSecretKey().isBlank();
        boolean finalDom = setting.getGhVeloraDomain() != null && !setting.getGhVeloraDomain().isBlank();
        if (finalKey != finalDom) {
            throw ApiException.badRequest("Save both the secret key and the approved domain together — Velora needs both to start a collection.");
        }
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        var after = veloraKeyStatus(sa.getId());
        auditService.log(sa.getId(), "SET_VELORA_KEYS", "branch_gateway_settings", saved.getId(),
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(before.get("secretKeyLast4")),
                        "domain", String.valueOf(before.get("domain"))),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(after.get("secretKeyLast4")),
                        "domain", String.valueOf(after.get("domain"))), null);
        return after;
    }

    /** Decrypted branch Velora secret, or empty when unset/unreadable. */
    // v254 pattern: cached 60s in "gatewayKeys", evicted on every save.
    // Spring does not cache an empty Optional, so an unset secret still
    // reads the row per call; a SET secret is the hot path and is cached.
    @Cacheable(value = "gatewayKeys", key = "'vel-branch-secret:' + #saId")
    public Optional<String> branchVeloraSecretKey(UUID saId) {
        try {
            if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) return Optional.empty();
            var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
            if (setting == null || setting.getGhVeloraSecretKey() == null
                    || setting.getGhVeloraSecretKey().isBlank()) return Optional.empty();
            return Optional.of(GatewaySecretCrypto.decrypt(setting.getGhVeloraSecretKey(), gatewayKeySecret));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** Branch Velora approved domain, or empty when unset. */
    @Cacheable(value = "gatewayKeys", key = "'vel-branch-domain:' + #saId")
    public Optional<String> branchVeloraDomain(UUID saId) {
        var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
        if (setting == null || setting.getGhVeloraDomain() == null
                || setting.getGhVeloraDomain().isBlank()) return Optional.empty();
        return Optional.of(setting.getGhVeloraDomain());
    }

    /** Masked PLATFORM Velora credential status only — the secret is never returned. */
    public Map<String, Object> platformVeloraKeyStatus() {
        var row = platformKeyRepo.findById("VELORA").orElse(null);
        boolean keySet = row != null
                && row.getEncryptedSecretKey() != null
                && !row.getEncryptedSecretKey().isBlank();
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", keySet);
        out.put("secretKeyLast4", keySet ? row.getSecretKeyLast4() : null);
        out.put("domain", row == null ? null : row.getApprovedDomain());
        // v270: env pair (POTPAY_SECRET_KEY + VELORA_APPROVED_DOMAIN)
        // also serves deposits. Presence only, never values; the env
        // domain is a hostname, safe to show like the DB domain.
        boolean envKey = present(envVeloraSecretKey);
        boolean envDom = present(envVeloraDomain);
        out.put("envSecretSet", envKey);
        out.put("envDomain", envDom ? envVeloraDomain.trim() : null);
        out.put("usable", (keySet && row != null && present(row.getApprovedDomain()))
                || (envKey && envDom));
        return out;
    }

    /**
     * Site-owner write of the PLATFORM (general) Velora secret + approved
     * domain. Used when a branch has NOT set its own. clear=true deletes
     * the row and goes back to the env credentials. The secret is
     * encrypted before storage; audit logs carry only set/unset + last4 +
     * domain, never the secret. Both halves are saved together, like the
     * branch credentials.
     */
    @Transactional
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setPlatformVeloraKey(User owner, String secretKey, String domain, boolean clear) {
        if (owner == null || owner.getRole() != UserRole.SITE_OWNER) {
            throw ApiException.forbidden("Only the site owner can set the platform Velora credentials.");
        }
        var before = platformVeloraKeyStatus();
        if (clear) {
            platformKeyRepo.deleteById("VELORA");
        } else {
            String ks = requireKeySecret();
            var existing = platformKeyRepo.findById("VELORA").orElse(null);
            // Start from the saved row (a blank field keeps its current
            // value); then the final row must have both halves or neither.
            String encKey = existing == null ? null : existing.getEncryptedSecretKey();
            String last4Key = existing == null ? null : existing.getSecretKeyLast4();
            String dom = existing == null ? null : existing.getApprovedDomain();
            try {
                if (secretKey != null && !secretKey.isBlank()) {
                    String v = secretKey.trim();
                    encKey = GatewaySecretCrypto.encrypt(v, ks);
                    last4Key = v.length() <= 4 ? v : v.substring(v.length() - 4);
                }
            } catch (Exception e) {
                throw ApiException.badRequest("Could not store the Velora secret.");
            }
            var newDom = normalizeVeloraDomain(domain);
            if (newDom != null) dom = newDom;
            if ((encKey == null || encKey.isBlank()) != (dom == null || dom.isBlank())) {
                throw ApiException.badRequest("Save both the secret key and the approved domain together — Velora needs both to start a collection.");
            }
            if (encKey == null || encKey.isBlank()) {
                throw ApiException.badRequest("Enter the Velora secret key and approved domain, or use Remove to go back to the env credentials.");
            }
            platformKeyRepo.save(PlatformGatewayKey.builder()
                    .gateway("VELORA")
                    .encryptedSecretKey(encKey)
                    .secretKeyLast4(last4Key)
                    .approvedDomain(dom)
                    .updatedAt(Instant.now())
                    .build());
        }
        var after = platformVeloraKeyStatus();
        auditService.log(owner.getId(), "SET_PLATFORM_VELORA_KEYS", "platform_gateway_keys", null,
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(before.get("secretKeyLast4")),
                        "domain", String.valueOf(before.get("domain"))),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(after.get("secretKeyLast4")),
                        "domain", String.valueOf(after.get("domain"))), null);
        return after;
    }

    /** Decrypted PLATFORM Velora secret, or empty when unset/unreadable. */
    @Cacheable(value = "gatewayKeys", key = "'vel-platform-secret'")
    public Optional<String> platformVeloraSecretKey() {
        try {
            if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) return Optional.empty();
            var row = platformKeyRepo.findById("VELORA").orElse(null);
            if (row == null || row.getEncryptedSecretKey() == null
                    || row.getEncryptedSecretKey().isBlank()) return Optional.empty();
            return Optional.of(GatewaySecretCrypto.decrypt(row.getEncryptedSecretKey(), gatewayKeySecret));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** PLATFORM Velora approved domain, or empty when unset. */
    @Cacheable(value = "gatewayKeys", key = "'vel-platform-domain'")
    public Optional<String> platformVeloraDomain() {
        var row = platformKeyRepo.findById("VELORA").orElse(null);
        if (row == null || row.getApprovedDomain() == null
                || row.getApprovedDomain().isBlank()) return Optional.empty();
        return Optional.of(row.getApprovedDomain());
    }

    /**
     * Decrypted platform Velora secret for the eye toggle in the owner
     * panel. Site-owner only. Audit-logged (set/unset + last4 + domain).
     */
    public Map<String, Object> revealPlatformVeloraKeys(User owner) {
        if (owner == null || owner.getRole() != UserRole.SITE_OWNER) {
            throw ApiException.forbidden("Only the site owner can view the platform Velora secret.");
        }
        var status = platformVeloraKeyStatus();
        auditService.log(owner.getId(), "REVEAL_PLATFORM_VELORA_KEYS", "platform_gateway_keys", null,
                Map.of("secretKeySet", status.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(status.get("secretKeyLast4")),
                        "domain", String.valueOf(status.get("domain"))),
                Map.of(), null);
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKey", platformVeloraSecretKey().orElse(null));
        out.put("domain", status.get("domain"));
        return out;
    }


    // ─── MegaPay credentials (v267) — mirrors the Velora block above ────
    // Ghana only (direct MoMo prompt + hosted OTP fallback). MegaPay
    // needs only the secret key: mp_test_sk_... runs against test data,
    // mp_live_sk_... moves real money, and public keys cannot create or
    // read payments — so anything without a secret prefix is refused at
    // save time. The mode is stored beside the encrypted secret so
    // panels can show a TEST/LIVE chip without decrypting. Resolution
    // order everywhere: branch -> platform DB -> env.

    /** TEST / LIVE from a MegaPay secret prefix, or null when not a secret. */
    public static String megaPayModeForSecret(String secret) {
        if (secret == null) return null;
        var v = secret.trim();
        if (v.startsWith("mp_test_sk_")) return "TEST";
        if (v.startsWith("mp_live_sk_")) return "LIVE";
        return null;
    }

    private static String requireMegaPaySecret(String secretKey) {
        var v = secretKey == null ? "" : secretKey.trim();
        if (megaPayModeForSecret(v) == null) {
            throw ApiException.badRequest(
                    "Paste a MegaPay secret key (mp_test_sk_... or mp_live_sk_...). Public keys cannot create payments.");
        }
        return v;
    }

    /** Masked branch MegaPay credential status only — the secret is never returned. */
    public Map<String, Object> megaPayKeyStatus(UUID saId) {
        var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
        boolean keySet = setting != null
                && setting.getGhMegapaySecretKey() != null
                && !setting.getGhMegapaySecretKey().isBlank();
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", keySet);
        out.put("secretKeyLast4", keySet ? setting.getGhMegapaySecretKeyLast4() : null);
        out.put("mode", keySet ? setting.getGhMegapayKeyMode() : null);
        return out;
    }

    /**
     * Decrypted branch MegaPay secret for the eye toggle in the SA
     * Gateways tab. Super-admin only, own branch. Audit-logged
     * (set/unset + last4 + mode only — the value is returned to the
     * caller and never logged).
     */
    public Map<String, Object> revealMegaPayKeys(User sa) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can view their branch MegaPay secret.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId()).orElse(null);
        var status = megaPayKeyStatus(sa.getId());
        auditService.log(sa.getId(), "REVEAL_MEGAPAY_KEYS", "branch_gateway_settings",
                setting == null ? null : setting.getId(),
                Map.of("secretKeySet", status.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(status.get("secretKeyLast4")),
                        "mode", String.valueOf(status.get("mode"))),
                Map.of(), null);
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKey", branchMegaPaySecretKey(sa.getId()).orElse(null));
        out.put("mode", status.get("mode"));
        return out;
    }

    /**
     * Direct super-admin write of their OWN MegaPay secret for Ghana
     * deposits on their branch. clear=true wipes it back to the
     * platform secret. The secret is encrypted before storage; audit
     * logs carry only set/unset + last4 + mode, never the secret.
     */
    @Transactional
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setMegaPayKeys(User sa, String secretKey, boolean clear) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set MegaPay credentials for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = megaPayKeyStatus(sa.getId());
        if (clear) {
            setting.setGhMegapaySecretKey(null);
            setting.setGhMegapaySecretKeyLast4(null);
            setting.setGhMegapayKeyMode(null);
        } else {
            if (secretKey == null || secretKey.isBlank()) {
                throw ApiException.badRequest("Paste your MegaPay secret key, or use Remove to go back to the platform secret.");
            }
            String v = requireMegaPaySecret(secretKey);
            String ks = requireKeySecret();
            try {
                setting.setGhMegapaySecretKey(GatewaySecretCrypto.encrypt(v, ks));
            } catch (Exception e) {
                throw ApiException.badRequest("Could not store the secret key.");
            }
            setting.setGhMegapaySecretKeyLast4(v.length() <= 4 ? v : v.substring(v.length() - 4));
            setting.setGhMegapayKeyMode(megaPayModeForSecret(v));
        }
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        var after = megaPayKeyStatus(sa.getId());
        auditService.log(sa.getId(), "SET_MEGAPAY_KEYS", "branch_gateway_settings", saved.getId(),
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(before.get("secretKeyLast4")),
                        "mode", String.valueOf(before.get("mode"))),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(after.get("secretKeyLast4")),
                        "mode", String.valueOf(after.get("mode"))), null);
        return after;
    }

    /** Decrypted branch MegaPay secret, or empty when unset/unreadable. */
    @Cacheable(value = "gatewayKeys", key = "'mp-branch-secret:' + #saId")
    public Optional<String> branchMegaPaySecretKey(UUID saId) {
        try {
            if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) return Optional.empty();
            var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
            if (setting == null || setting.getGhMegapaySecretKey() == null
                    || setting.getGhMegapaySecretKey().isBlank()) return Optional.empty();
            return Optional.of(GatewaySecretCrypto.decrypt(setting.getGhMegapaySecretKey(), gatewayKeySecret));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** Masked PLATFORM MegaPay credential status only — the secret is never returned. */
    public Map<String, Object> platformMegaPayKeyStatus() {
        var row = platformKeyRepo.findById("MEGAPAY").orElse(null);
        boolean keySet = row != null
                && row.getEncryptedSecretKey() != null
                && !row.getEncryptedSecretKey().isBlank();
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", keySet);
        out.put("secretKeyLast4", keySet ? row.getSecretKeyLast4() : null);
        out.put("mode", keySet ? row.getKeyMode() : null);
        // v270: env secret (MEGAPAY_SECRET_KEY) also serves deposits.
        boolean envKey = present(envMegaPaySecretKey);
        out.put("envSecretSet", envKey);
        out.put("usable", keySet || envKey);
        return out;
    }

    /**
     * Site-owner write of the PLATFORM (general) MegaPay secret. Used
     * when a branch has NOT set its own. clear=true deletes the row and
     * goes back to the env secret. The secret is encrypted before
     * storage; audit logs carry only set/unset + last4 + mode.
     */
    @Transactional
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setPlatformMegaPayKey(User owner, String secretKey, boolean clear) {
        if (owner == null || owner.getRole() != UserRole.SITE_OWNER) {
            throw ApiException.forbidden("Only the site owner can set the platform MegaPay secret.");
        }
        var before = platformMegaPayKeyStatus();
        if (clear) {
            platformKeyRepo.deleteById("MEGAPAY");
        } else {
            if (secretKey == null || secretKey.isBlank()) {
                throw ApiException.badRequest("Paste the MegaPay secret key, or use Remove to go back to the env secret.");
            }
            String v = requireMegaPaySecret(secretKey);
            String ks = requireKeySecret();
            String encKey;
            try {
                encKey = GatewaySecretCrypto.encrypt(v, ks);
            } catch (Exception e) {
                throw ApiException.badRequest("Could not store the MegaPay secret.");
            }
            platformKeyRepo.save(PlatformGatewayKey.builder()
                    .gateway("MEGAPAY")
                    .encryptedSecretKey(encKey)
                    .secretKeyLast4(v.length() <= 4 ? v : v.substring(v.length() - 4))
                    .keyMode(megaPayModeForSecret(v))
                    .updatedAt(Instant.now())
                    .build());
        }
        var after = platformMegaPayKeyStatus();
        auditService.log(owner.getId(), "SET_PLATFORM_MEGAPAY_KEYS", "platform_gateway_keys", null,
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(before.get("secretKeyLast4")),
                        "mode", String.valueOf(before.get("mode"))),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(after.get("secretKeyLast4")),
                        "mode", String.valueOf(after.get("mode"))), null);
        return after;
    }

    /** Decrypted PLATFORM MegaPay secret, or empty when unset/unreadable. */
    @Cacheable(value = "gatewayKeys", key = "'mp-platform-secret'")
    public Optional<String> platformMegaPaySecretKey() {
        try {
            if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) return Optional.empty();
            var row = platformKeyRepo.findById("MEGAPAY").orElse(null);
            if (row == null || row.getEncryptedSecretKey() == null
                    || row.getEncryptedSecretKey().isBlank()) return Optional.empty();
            return Optional.of(GatewaySecretCrypto.decrypt(row.getEncryptedSecretKey(), gatewayKeySecret));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Decrypted platform MegaPay secret for the eye toggle in the owner
     * panel. Site-owner only. Audit-logged (set/unset + last4 + mode).
     */
    public Map<String, Object> revealPlatformMegaPayKeys(User owner) {
        if (owner == null || owner.getRole() != UserRole.SITE_OWNER) {
            throw ApiException.forbidden("Only the site owner can view the platform MegaPay secret.");
        }
        var status = platformMegaPayKeyStatus();
        auditService.log(owner.getId(), "REVEAL_PLATFORM_MEGAPAY_KEYS", "platform_gateway_keys", null,
                Map.of("secretKeySet", status.get("secretKeySet"),
                        "secretKeyLast4", String.valueOf(status.get("secretKeyLast4")),
                        "mode", String.valueOf(status.get("mode"))),
                Map.of(), null);
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKey", platformMegaPaySecretKey().orElse(null));
        out.put("mode", status.get("mode"));
        return out;
    }

    // ─── kevPay credentials (v289) ───────────────────────────────────
    // Ghana MoMo direct push. Secret key (sk_test_.../sk_live_...)
    // required; webhook signing secret (whsec_...) verifies
    // X-KevPay-Signature; API URL is the merchant host (Dashboard ->
    // Developers), default below. Branch bundle (SA-set) else
    // platform bundle (owner-set) — coherent: a branch secret never
    // mixes with the platform webhook secret or API URL. No env
    // fallback: panel-set. Secrets encrypted at rest; status masked.

    public static final String KEVPAY_DEFAULT_API_URL =
            "https://fastpayapi.onrender.com";
    public static final String KEVPAY_WEBHOOK_URL =
            "https://sevenupbackend-v59c.onrender.com/api/webhooks/kevpay";

    public record KevPayCredentials(String secretKey, String webhookSecret,
            String apiUrl, String source) {
        public boolean usable() {
            return secretKey != null && !secretKey.isBlank();
        }
        public String mode() {
            return kevPayMode(secretKey);
        }
        /** Effective API host — never null, no trailing slash, no /v1. */
        public String apiUrl() {
            var v = normalizeKevPayApiUrl(apiUrl);
            return v == null ? KEVPAY_DEFAULT_API_URL : v;
        }
    }

    /**
     * Normalizes a saved kevPay API URL: trims, drops a trailing
     * slash and a trailing /v1 (calls append /v1 themselves).
     * Returns null for blank or non-https (http allowed only for
     * localhost) so a bad saved value falls back to the default
     * host instead of breaking deposits.
     */
    public static String normalizeKevPayApiUrl(String raw) {
        if (raw == null || raw.isBlank()) return null;
        var v = raw.trim();
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        if (v.endsWith("/v1")) v = v.substring(0, v.length() - 3);
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        var lower = v.toLowerCase();
        boolean https = lower.startsWith("https://") && v.length() > 8;
        boolean localHttp = lower.startsWith("http://localhost")
                || lower.startsWith("http://127.0.0.1");
        if (!https && !localHttp) return null;
        if (v.contains(" ") || v.contains("?") || v.contains("#")) return null;
        return v;
    }

    /** Panel write validation: blank = keep/default, else must normalize. */
    private static String optKevPayApiUrl(String raw) {
        if (raw == null || raw.isBlank()) return null;
        var v = normalizeKevPayApiUrl(raw);
        if (v == null) {
            throw ApiException.badRequest(
                    "kevPay API URL must be an https host like https://fastpayapi.onrender.com — copy it from Dashboard, Developers, or leave it blank for the default.");
        }
        return v;
    }

    private static String last4(String v) {
        return v == null ? null : (v.length() <= 4 ? v : v.substring(v.length() - 4));
    }

    private String decryptOrNull(String enc) {
        try {
            if (enc == null || enc.isBlank()
                    || gatewayKeySecret == null || gatewayKeySecret.isBlank()) return null;
            return GatewaySecretCrypto.decrypt(enc, gatewayKeySecret);
        } catch (Exception e) {
            return null;
        }
    }

    private String encryptOrThrow(String v) {
        try {
            return GatewaySecretCrypto.encrypt(v, requireKeySecret());
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("Could not store the credential.");
        }
    }

    /** test | live from the sk_test_ / sk_live_ prefix, else null. */
    public static String kevPayMode(String secretKey) {
        if (secretKey == null) return null;
        var v = secretKey.trim();
        if (v.startsWith("sk_test_") && v.length() > 8) return "test";
        if (v.startsWith("sk_live_") && v.length() > 8) return "live";
        return null;
    }

    private static String requireKevPaySecret(String raw) {
        var v = raw == null ? "" : raw.trim();
        if (kevPayMode(v) == null) {
            throw ApiException.badRequest(
                    "kevPay secret key must start with sk_test_ or sk_live_ — paste the secret key from kevPay.");
        }
        return v;
    }

    /** Optional webhook signing secret; blank = leave as-is. */
    private static String optKevPayWebhookSecret(String raw) {
        if (raw == null || raw.isBlank()) return null;
        var v = raw.trim();
        if (!v.startsWith("whsec_") || v.length() <= 6) {
            throw ApiException.badRequest(
                    "kevPay webhook secret must start with whsec_ — paste it from the kevPay webhook settings, or leave it blank.");
        }
        return v;
    }

    /** Masked branch kevPay status — set/unset + last4 + source only. */
    public Map<String, Object> kevPayKeyStatus(UUID saId) {
        var s = saId == null ? null : settingRepo.findBySuperAdminId(saId).orElse(null);
        boolean sec = s != null && present(s.getGhKevPaySecretKey());
        boolean wh = s != null && present(s.getGhKevPayWebhookSecret());
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", sec);
        out.put("secretKeyLast4", sec ? s.getGhKevPaySecretKeyLast4() : null);
        out.put("webhookSecretSet", wh);
        out.put("webhookSecretLast4", wh ? s.getGhKevPayWebhookSecretLast4() : null);
        out.put("source", sec ? "branch"
                : (platformKevPayCredentials().usable() ? "platform" : "none"));
        out.put("usable", sec);
        var eff = kevPayCredentialsForBranch(saId);
        out.put("apiUrl", eff.apiUrl());
        out.put("mode", eff.mode());
        out.put("webhookUrl", KEVPAY_WEBHOOK_URL);
        return out;
    }

    /** Masked platform kevPay status — set/unset + last4 + source only. */
    public Map<String, Object> platformKevPayKeyStatus() {
        var row = platformKeyRepo.findById("KEVPAY").orElse(null);
        boolean sec = row != null && present(row.getEncryptedSecretKey());
        boolean wh = row != null && present(row.getEncryptedWebhookSecret());
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", sec);
        out.put("secretKeyLast4", sec ? row.getSecretKeyLast4() : null);
        out.put("webhookSecretSet", wh);
        out.put("webhookSecretLast4", wh ? row.getWebhookSecretLast4() : null);
        out.put("source", sec ? "platform" : "none");
        out.put("usable", sec);
        var eff = platformKevPayCredentials();
        out.put("apiUrl", eff.apiUrl());
        out.put("mode", eff.mode());
        out.put("webhookUrl", KEVPAY_WEBHOOK_URL);
        return out;
    }

    /**
     * SA write of their branch kevPay bundle. Blank fields keep the
     * saved value (so the webhook secret can be added on its own);
     * clear=true wipes the whole branch bundle back to platform.
     */
    @Transactional
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setKevPayKeys(User sa, String secretKey,
            String webhookSecret, String apiUrl, boolean clear) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set kevPay credentials for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = kevPayKeyStatus(sa.getId());
        if (clear) {
            setting.setGhKevPaySecretKey(null); setting.setGhKevPaySecretKeyLast4(null);
            setting.setGhKevPayWebhookSecret(null); setting.setGhKevPayWebhookSecretLast4(null);
            setting.setGhKevpayApiUrl(null);
        } else {
            if (present(secretKey)) {
                var v = requireKevPaySecret(secretKey);
                setting.setGhKevPaySecretKey(encryptOrThrow(v));
                setting.setGhKevPaySecretKeyLast4(last4(v));
            }
            var wh = optKevPayWebhookSecret(webhookSecret);
            if (wh != null) {
                setting.setGhKevPayWebhookSecret(encryptOrThrow(wh));
                setting.setGhKevPayWebhookSecretLast4(last4(wh));
            }
            var url = optKevPayApiUrl(apiUrl);
            if (url != null) setting.setGhKevpayApiUrl(url);
            if (!present(setting.getGhKevPaySecretKey())) {
                throw ApiException.badRequest(
                        "Paste the kevPay secret key, or use Use platform.");
            }
        }
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        var after = kevPayKeyStatus(sa.getId());
        auditService.log(sa.getId(), "SET_KEVPAY_KEYS", "branch_gateway_settings", saved.getId(),
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "webhookSecretSet", before.get("webhookSecretSet")),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "webhookSecretSet", after.get("webhookSecretSet")), null);
        return after;
    }

    /** Owner write of the platform kevPay bundle. Same blank/clear rules. */
    @Transactional
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setPlatformKevPayKey(User owner, String secretKey,
            String webhookSecret, String apiUrl, boolean clear) {
        if (owner == null || owner.getRole() != UserRole.SITE_OWNER) {
            throw ApiException.forbidden("Only the site owner can set the platform kevPay credentials.");
        }
        var before = platformKevPayKeyStatus();
        if (clear) {
            platformKeyRepo.deleteById("KEVPAY");
        } else {
            var row = platformKeyRepo.findById("KEVPAY")
                    .orElseGet(() -> PlatformGatewayKey.builder().gateway("KEVPAY").build());
            if (present(secretKey)) {
                var v = requireKevPaySecret(secretKey);
                row.setEncryptedSecretKey(encryptOrThrow(v));
                row.setSecretKeyLast4(last4(v));
            }
            var wh = optKevPayWebhookSecret(webhookSecret);
            if (wh != null) {
                row.setEncryptedWebhookSecret(encryptOrThrow(wh));
                row.setWebhookSecretLast4(last4(wh));
            }
            var url = optKevPayApiUrl(apiUrl);
            if (url != null) row.setApiUrl(url);
            if (!present(row.getEncryptedSecretKey())) {
                throw ApiException.badRequest("Paste the kevPay secret key, or use Remove.");
            }
            row.setUpdatedAt(Instant.now());
            platformKeyRepo.save(row);
        }
        var after = platformKevPayKeyStatus();
        auditService.log(owner.getId(), "SET_PLATFORM_KEVPAY_KEYS", "platform_gateway_keys", null,
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "webhookSecretSet", before.get("webhookSecretSet")),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "webhookSecretSet", after.get("webhookSecretSet")), null);
        return after;
    }

    /** Resolved kevPay bundle for a branch (branch wins, else platform).
     *  The API URL rides with its own bundle; blank = default host. */
    public KevPayCredentials kevPayCredentialsForBranch(UUID saId) {
        var s = saId == null ? null : settingRepo.findBySuperAdminId(saId).orElse(null);
        String branchSecret = s == null ? null : decryptOrNull(s.getGhKevPaySecretKey());
        if (present(branchSecret) && kevPayMode(branchSecret) != null) {
            return new KevPayCredentials(branchSecret,
                    decryptOrNull(s.getGhKevPayWebhookSecret()),
                    s.getGhKevpayApiUrl(), "branch");
        }
        var row = platformKeyRepo.findById("KEVPAY").orElse(null);
        String platformSecret = row == null ? null : decryptOrNull(row.getEncryptedSecretKey());
        if (present(platformSecret) && kevPayMode(platformSecret) != null) {
            return new KevPayCredentials(platformSecret,
                    decryptOrNull(row.getEncryptedWebhookSecret()),
                    row.getApiUrl(), "platform");
        }
        // Not usable, but still surface a saved API URL for the panel.
        var savedUrl = s != null && present(s.getGhKevpayApiUrl())
                ? s.getGhKevpayApiUrl()
                : (row == null ? null : row.getApiUrl());
        return new KevPayCredentials(null, null, savedUrl, "none");
    }

    public KevPayCredentials kevPayCredentialsFor(User user) {
        var saId = user == null ? Optional.<UUID>empty() : resolveBranchSuperAdmin(user);
        return kevPayCredentialsForBranch(saId.orElse(null));
    }

    public KevPayCredentials kevPayCredentialsForUserId(UUID userId) {
        var saId = resolveBranchSuperAdminId(userId);
        return kevPayCredentialsForBranch(saId.orElse(null));
    }

    /** Platform-only bundle (owner Test connection). */
    public KevPayCredentials platformKevPayCredentials() {
        return kevPayCredentialsForBranch(null);
    }

    public Optional<UUID> resolveBranchSuperAdminId(UUID userId) {
        if (userId == null) return Optional.empty();
        var user = userRepo.findById(userId).orElse(null);
        if (user == null) return Optional.empty();
        return resolveBranchSuperAdmin(user);
    }


    // ─── ZentPay credentials (v284) ────────────────────────────────────
    // Ghana MoMo direct push. One secret key (sk_test_.../sk_live_...)
    // is required; the webhook signing secret verifies
    // x-zentpay-signature (HMAC-SHA256) and should be saved for
    // webhook settlement (poll/reconcile settle without it). Branch
    // bundle (SA-set) else platform bundle (owner-set) — the bundle
    // stays coherent: a branch secret never mixes with the platform
    // webhook secret. No env fallback: keys are panel-set. Encrypted
    // at rest; status masked only, never rendered back.

    public record ZentPayCredentials(String secretKey, String webhookSecret,
            String source) {
        public boolean usable() {
            return secretKey != null && !secretKey.isBlank();
        }
        public String mode() {
            return zentPayMode(secretKey);
        }
    }

    /** test | live from the sk_test_ / sk_live_ prefix, else null. */
    public static String zentPayMode(String secretKey) {
        if (secretKey == null) return null;
        var v = secretKey.trim();
        if (v.startsWith("sk_test_") && v.length() > 8) return "test";
        if (v.startsWith("sk_live_") && v.length() > 8) return "live";
        return null;
    }

    private static String requireZentPaySecret(String raw) {
        var v = raw == null ? "" : raw.trim();
        if (zentPayMode(v) == null) {
            throw ApiException.badRequest(
                    "ZentPay secret key must start with sk_test_ or sk_live_ — paste the secret key from ZentPay.");
        }
        return v;
    }

    /** Optional webhook signing secret; blank = leave as-is. The
     *  docs give no prefix for it, so any saved value is accepted. */
    private static String optZentPayWebhookSecret(String raw) {
        if (raw == null || raw.isBlank()) return null;
        var v = raw.trim();
        if (v.length() < 8) {
            throw ApiException.badRequest(
                    "ZentPay webhook secret looks too short — paste the signing secret from ZentPay, or leave it blank.");
        }
        return v;
    }

    /** Masked branch ZentPay status — set/unset + last4 + source only. */
    public Map<String, Object> zentPayKeyStatus(UUID saId) {
        var s = saId == null ? null : settingRepo.findBySuperAdminId(saId).orElse(null);
        boolean sec = s != null && present(s.getGhZentpaySecretKey());
        boolean wh = s != null && present(s.getGhZentpayWebhookSecret());
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", sec);
        out.put("secretKeyLast4", sec ? s.getGhZentpaySecretKeyLast4() : null);
        out.put("webhookSecretSet", wh);
        out.put("webhookSecretLast4", wh ? s.getGhZentpayWebhookSecretLast4() : null);
        out.put("source", sec ? "branch"
                : (platformZentPayCredentials().usable() ? "platform" : "none"));
        out.put("usable", sec);
        return out;
    }

    /** Masked platform ZentPay status — set/unset + last4 + source only. */
    public Map<String, Object> platformZentPayKeyStatus() {
        var row = platformKeyRepo.findById("ZENTPAY").orElse(null);
        boolean sec = row != null && present(row.getEncryptedSecretKey());
        boolean wh = row != null && present(row.getEncryptedWebhookSecret());
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", sec);
        out.put("secretKeyLast4", sec ? row.getSecretKeyLast4() : null);
        out.put("webhookSecretSet", wh);
        out.put("webhookSecretLast4", wh ? row.getWebhookSecretLast4() : null);
        out.put("source", sec ? "platform" : "none");
        out.put("usable", sec);
        return out;
    }

    /**
     * SA write of their branch ZentPay bundle. Blank fields keep the
     * saved value (so the webhook secret can be added on its own);
     * clear=true wipes the whole branch bundle back to platform.
     */
    @Transactional
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setZentPayKeys(User sa, String secretKey,
            String webhookSecret, boolean clear) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set ZentPay credentials for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = zentPayKeyStatus(sa.getId());
        if (clear) {
            setting.setGhZentpaySecretKey(null); setting.setGhZentpaySecretKeyLast4(null);
            setting.setGhZentpayWebhookSecret(null); setting.setGhZentpayWebhookSecretLast4(null);
        } else {
            if (present(secretKey)) {
                var v = requireZentPaySecret(secretKey);
                setting.setGhZentpaySecretKey(encryptOrThrow(v));
                setting.setGhZentpaySecretKeyLast4(last4(v));
            }
            var wh = optZentPayWebhookSecret(webhookSecret);
            if (wh != null) {
                setting.setGhZentpayWebhookSecret(encryptOrThrow(wh));
                setting.setGhZentpayWebhookSecretLast4(last4(wh));
            }
            if (!present(setting.getGhZentpaySecretKey())) {
                throw ApiException.badRequest(
                        "Paste the ZentPay secret key, or use Use platform.");
            }
        }
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        var after = zentPayKeyStatus(sa.getId());
        auditService.log(sa.getId(), "SET_ZENTPAY_KEYS", "branch_gateway_settings", saved.getId(),
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "webhookSecretSet", before.get("webhookSecretSet")),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "webhookSecretSet", after.get("webhookSecretSet")), null);
        return after;
    }

    /** Owner write of the platform ZentPay bundle. Same blank/clear rules. */
    @Transactional
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setPlatformZentPayKey(User owner, String secretKey,
            String webhookSecret, boolean clear) {
        if (owner == null || owner.getRole() != UserRole.SITE_OWNER) {
            throw ApiException.forbidden("Only the site owner can set the platform ZentPay credentials.");
        }
        var before = platformZentPayKeyStatus();
        if (clear) {
            platformKeyRepo.deleteById("ZENTPAY");
        } else {
            var row = platformKeyRepo.findById("ZENTPAY")
                    .orElseGet(() -> PlatformGatewayKey.builder().gateway("ZENTPAY").build());
            if (present(secretKey)) {
                var v = requireZentPaySecret(secretKey);
                row.setEncryptedSecretKey(encryptOrThrow(v));
                row.setSecretKeyLast4(last4(v));
            }
            var wh = optZentPayWebhookSecret(webhookSecret);
            if (wh != null) {
                row.setEncryptedWebhookSecret(encryptOrThrow(wh));
                row.setWebhookSecretLast4(last4(wh));
            }
            if (!present(row.getEncryptedSecretKey())) {
                throw ApiException.badRequest("Paste the ZentPay secret key, or use Remove.");
            }
            row.setUpdatedAt(Instant.now());
            platformKeyRepo.save(row);
        }
        var after = platformZentPayKeyStatus();
        auditService.log(owner.getId(), "SET_PLATFORM_ZENTPAY_KEYS", "platform_gateway_keys", null,
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "webhookSecretSet", before.get("webhookSecretSet")),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "webhookSecretSet", after.get("webhookSecretSet")), null);
        return after;
    }

    /** Resolved ZentPay bundle for a branch (branch wins, else platform). */
    public ZentPayCredentials zentPayCredentialsForBranch(UUID saId) {
        var s = saId == null ? null : settingRepo.findBySuperAdminId(saId).orElse(null);
        String branchSecret = s == null ? null : decryptOrNull(s.getGhZentpaySecretKey());
        if (present(branchSecret) && zentPayMode(branchSecret) != null) {
            return new ZentPayCredentials(branchSecret,
                    decryptOrNull(s.getGhZentpayWebhookSecret()), "branch");
        }
        var row = platformKeyRepo.findById("ZENTPAY").orElse(null);
        String platformSecret = row == null ? null : decryptOrNull(row.getEncryptedSecretKey());
        if (present(platformSecret) && zentPayMode(platformSecret) != null) {
            return new ZentPayCredentials(platformSecret,
                    decryptOrNull(row.getEncryptedWebhookSecret()), "platform");
        }
        return new ZentPayCredentials(null, null, "none");
    }

    public ZentPayCredentials zentPayCredentialsFor(User user) {
        var saId = user == null ? Optional.<UUID>empty() : resolveBranchSuperAdmin(user);
        return zentPayCredentialsForBranch(saId.orElse(null));
    }

    public ZentPayCredentials zentPayCredentialsForUserId(UUID userId) {
        var saId = resolveBranchSuperAdminId(userId);
        return zentPayCredentialsForBranch(saId.orElse(null));
    }

    /** Platform-only bundle (owner Test connection). */
    public ZentPayCredentials platformZentPayCredentials() {
        return zentPayCredentialsForBranch(null);
    }

    // ─── InstantPay credentials (v295, v296 no webhook secret) ───────────
    // Ghana MoMo direct push. One key (ip_test_.../ip_live_...) is
    // all InstantPay provides — there is NO webhook secret, so
    // none is asked for or required; the webhook URL is
    // registered only and deliveries are re-queried with the ip_
    // key before credit. A legacy saved secret (pre-v296) is
    // still honoured: deliveries must then carry a valid
    // x-signature HMAC. Branch key (SA-set) else platform key
    // (owner-set), never mixed. No env fallback: panel-set.
    // Encrypted at rest; status masked only, never rendered back.

    public static final String INSTANTPAY_WEBHOOK_URL =
            "https://sevenupbackend-v59c.onrender.com/api/webhooks/instantpay";

    public record InstantPayCredentials(String secretKey, String webhookSecret,
            String source) {
        public boolean usable() {
            return secretKey != null && !secretKey.isBlank();
        }
        public String mode() {
            return instantPayMode(secretKey);
        }
    }

    /** test | live from the ip_test_ / ip_live_ prefix, else null. */
    public static String instantPayMode(String secretKey) {
        if (secretKey == null) return null;
        var v = secretKey.trim();
        if (v.startsWith("ip_test_") && v.length() > 8) return "test";
        if (v.startsWith("ip_live_") && v.length() > 8) return "live";
        return null;
    }

    private static String requireInstantPaySecret(String raw) {
        var v = raw == null ? "" : raw.trim();
        if (instantPayMode(v) == null) {
            throw ApiException.badRequest(
                    "InstantPay key must start with ip_test_ or ip_live_ — paste the ip_ key from InstantPay.");
        }
        return v;
    }

    /** Legacy-only webhook secret (v296: InstantPay provides
     *  none and the panels no longer ask); blank = leave as-is. */
    private static String optInstantPayWebhookSecret(String raw) {
        if (raw == null || raw.isBlank()) return null;
        var v = raw.trim();
        if (v.length() < 8) {
            throw ApiException.badRequest(
                    "InstantPay webhook secret looks too short — paste the signing secret from InstantPay, or leave it blank.");
        }
        return v;
    }

    /** Masked branch InstantPay status — set/unset + last4 + source only. */
    public Map<String, Object> instantPayKeyStatus(UUID saId) {
        var s = saId == null ? null : settingRepo.findBySuperAdminId(saId).orElse(null);
        boolean sec = s != null && present(s.getGhInstantpaySecretKey());
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", sec);
        out.put("secretKeyLast4", sec ? s.getGhInstantpaySecretKeyLast4() : null);
        out.put("source", sec ? "branch"
                : (platformInstantPayCredentials().usable() ? "platform" : "none"));
        out.put("usable", sec);
        out.put("mode", instantPayCredentialsForBranch(saId).mode());
        out.put("webhookUrl", INSTANTPAY_WEBHOOK_URL);
        return out;
    }

    /** Masked platform InstantPay status — set/unset + last4 + source only. */
    public Map<String, Object> platformInstantPayKeyStatus() {
        var row = platformKeyRepo.findById("INSTANTPAY").orElse(null);
        boolean sec = row != null && present(row.getEncryptedSecretKey());
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", sec);
        out.put("secretKeyLast4", sec ? row.getSecretKeyLast4() : null);
        out.put("source", sec ? "platform" : "none");
        out.put("usable", sec);
        out.put("mode", platformInstantPayCredentials().mode());
        out.put("webhookUrl", INSTANTPAY_WEBHOOK_URL);
        return out;
    }

    /**
     * SA write of their branch InstantPay key (v296: ip_ key
     * only, no webhook secret). Blank keeps the saved key;
     * clear=true wipes the branch key back to platform.
     */
    @Transactional
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setInstantPayKeys(User sa, String secretKey,
            String webhookSecret, boolean clear) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set InstantPay credentials for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = instantPayKeyStatus(sa.getId());
        if (clear) {
            setting.setGhInstantpaySecretKey(null); setting.setGhInstantpaySecretKeyLast4(null);
            setting.setGhInstantpayWebhookSecret(null); setting.setGhInstantpayWebhookSecretLast4(null);
        } else {
            if (present(secretKey)) {
                var v = requireInstantPaySecret(secretKey);
                setting.setGhInstantpaySecretKey(encryptOrThrow(v));
                setting.setGhInstantpaySecretKeyLast4(last4(v));
            }
            var wh = optInstantPayWebhookSecret(webhookSecret);
            if (wh != null) {
                setting.setGhInstantpayWebhookSecret(encryptOrThrow(wh));
                setting.setGhInstantpayWebhookSecretLast4(last4(wh));
            }
            if (!present(setting.getGhInstantpaySecretKey())) {
                throw ApiException.badRequest(
                        "Paste the InstantPay ip_ key, or use Use platform.");
            }
        }
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        var after = instantPayKeyStatus(sa.getId());
        auditService.log(sa.getId(), "SET_INSTANTPAY_KEYS", "branch_gateway_settings", saved.getId(),
                Map.of("secretKeySet", before.get("secretKeySet")),
                Map.of("secretKeySet", after.get("secretKeySet")), null);
        return after;
    }

    /** Owner write of the platform InstantPay key. Same blank/clear rules. */
    @Transactional
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setPlatformInstantPayKey(User owner, String secretKey,
            String webhookSecret, boolean clear) {
        if (owner == null || owner.getRole() != UserRole.SITE_OWNER) {
            throw ApiException.forbidden("Only the site owner can set the platform InstantPay credentials.");
        }
        var before = platformInstantPayKeyStatus();
        if (clear) {
            platformKeyRepo.deleteById("INSTANTPAY");
        } else {
            var row = platformKeyRepo.findById("INSTANTPAY")
                    .orElseGet(() -> PlatformGatewayKey.builder().gateway("INSTANTPAY").build());
            if (present(secretKey)) {
                var v = requireInstantPaySecret(secretKey);
                row.setEncryptedSecretKey(encryptOrThrow(v));
                row.setSecretKeyLast4(last4(v));
            }
            var wh = optInstantPayWebhookSecret(webhookSecret);
            if (wh != null) {
                row.setEncryptedWebhookSecret(encryptOrThrow(wh));
                row.setWebhookSecretLast4(last4(wh));
            }
            if (!present(row.getEncryptedSecretKey())) {
                throw ApiException.badRequest("Paste the InstantPay ip_ key, or use Remove.");
            }
            row.setUpdatedAt(Instant.now());
            platformKeyRepo.save(row);
        }
        var after = platformInstantPayKeyStatus();
        auditService.log(owner.getId(), "SET_PLATFORM_INSTANTPAY_KEYS", "platform_gateway_keys", null,
                Map.of("secretKeySet", before.get("secretKeySet")),
                Map.of("secretKeySet", after.get("secretKeySet")), null);
        return after;
    }

    /** Resolved InstantPay bundle for a branch (branch wins, else platform). */
    public InstantPayCredentials instantPayCredentialsForBranch(UUID saId) {
        var s = saId == null ? null : settingRepo.findBySuperAdminId(saId).orElse(null);
        String branchSecret = s == null ? null : decryptOrNull(s.getGhInstantpaySecretKey());
        if (present(branchSecret) && instantPayMode(branchSecret) != null) {
            return new InstantPayCredentials(branchSecret,
                    decryptOrNull(s.getGhInstantpayWebhookSecret()), "branch");
        }
        var row = platformKeyRepo.findById("INSTANTPAY").orElse(null);
        String platformSecret = row == null ? null : decryptOrNull(row.getEncryptedSecretKey());
        if (present(platformSecret) && instantPayMode(platformSecret) != null) {
            return new InstantPayCredentials(platformSecret,
                    decryptOrNull(row.getEncryptedWebhookSecret()), "platform");
        }
        return new InstantPayCredentials(null, null, "none");
    }

    public InstantPayCredentials instantPayCredentialsFor(User user) {
        var saId = user == null ? Optional.<UUID>empty() : resolveBranchSuperAdmin(user);
        return instantPayCredentialsForBranch(saId.orElse(null));
    }

    public InstantPayCredentials instantPayCredentialsForUserId(UUID userId) {
        var saId = resolveBranchSuperAdminId(userId);
        return instantPayCredentialsForBranch(saId.orElse(null));
    }

    /** Platform-only bundle (owner Test connection). */
    public InstantPayCredentials platformInstantPayCredentials() {
        return instantPayCredentialsForBranch(null);
    }

    // ─── One Wallet credentials (v279) ─────────────────────────────────
    // One secret key (ok_test_.../ok_live_...) serves Ghana MoMo,
    // Nigeria checkout deposits. Branch key (SA-set) else
    // platform key (owner-set); no env fallback. Encrypted at rest;
    // status is masked only (set/unset + last4 + mode).

    public record OneWalletCredentials(String secretKey, String mode, String source) {
        public boolean usable() {
            return secretKey != null && !secretKey.isBlank() && mode != null;
        }
    }

    private static String oneWalletMode(String secretKey) {
        if (secretKey == null) return null;
        var v = secretKey.trim();
        if (v.startsWith("ok_test_") && v.length() > 8) return "test";
        if (v.startsWith("ok_live_") && v.length() > 8) return "live";
        return null;
    }

    private static String requireOneWalletSecret(String raw) {
        var v = raw == null ? "" : raw.trim();
        if (oneWalletMode(v) == null) {
            throw ApiException.badRequest(
                    "One Wallet secret key must start with ok_test_ or ok_live_ — paste the secret key from One Wallet.");
        }
        return v;
    }

    /** Masked branch One Wallet status — set/unset + last4 + mode only. */
    public Map<String, Object> oneWalletKeyStatus(UUID saId) {
        var s = settingRepo.findBySuperAdminId(saId).orElse(null);
        boolean set = s != null && present(s.getGhOnewalletSecretKey());
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", set);
        out.put("secretKeyLast4", set ? s.getGhOnewalletSecretKeyLast4() : null);
        out.put("mode", set ? s.getGhOnewalletKeyMode() : null);
        out.put("usable", set);
        return out;
    }

    /** Masked platform One Wallet status — set/unset + last4 + mode only. */
    public Map<String, Object> platformOneWalletKeyStatus() {
        var row = platformKeyRepo.findById("ONEWALLET").orElse(null);
        boolean set = row != null && present(row.getEncryptedSecretKey());
        var out = new LinkedHashMap<String, Object>();
        out.put("secretKeySet", set);
        out.put("secretKeyLast4", set ? row.getSecretKeyLast4() : null);
        out.put("mode", set ? row.getKeyMode() : null);
        out.put("usable", set);
        return out;
    }

    /**
     * SA write of their branch One Wallet secret. Blank keeps the
     * saved value; clear=true wipes back to platform.
     */
    @Transactional
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setOneWalletKeys(User sa, String secretKey, boolean clear) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set the One Wallet key for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = oneWalletKeyStatus(sa.getId());
        if (clear) {
            setting.setGhOnewalletSecretKey(null);
            setting.setGhOnewalletSecretKeyLast4(null);
            setting.setGhOnewalletKeyMode(null);
        } else {
            if (!present(secretKey)) {
                throw ApiException.badRequest("Paste the One Wallet secret key, or use Use platform.");
            }
            var v = requireOneWalletSecret(secretKey);
            setting.setGhOnewalletSecretKey(encryptOrThrow(v));
            setting.setGhOnewalletSecretKeyLast4(last4(v));
            setting.setGhOnewalletKeyMode(oneWalletMode(v));
        }
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        var saved = settingRepo.save(setting);
        var after = oneWalletKeyStatus(sa.getId());
        auditService.log(sa.getId(), "SET_ONEWALLET_KEYS", "branch_gateway_settings", saved.getId(),
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "mode", String.valueOf(before.get("mode"))),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "mode", String.valueOf(after.get("mode"))), null);
        return after;
    }

    /** Owner write of the platform One Wallet secret. Same rules. */
    @Transactional
    @CacheEvict(value = "gatewayKeys", allEntries = true, beforeInvocation = true)
    public Map<String, Object> setPlatformOneWalletKey(User owner, String secretKey, boolean clear) {
        if (owner == null || owner.getRole() != UserRole.SITE_OWNER) {
            throw ApiException.forbidden("Only the site owner can set the platform One Wallet key.");
        }
        var before = platformOneWalletKeyStatus();
        if (clear) {
            platformKeyRepo.deleteById("ONEWALLET");
        } else {
            if (!present(secretKey)) {
                throw ApiException.badRequest("Paste the One Wallet secret key, or use Remove.");
            }
            var v = requireOneWalletSecret(secretKey);
            var row = platformKeyRepo.findById("ONEWALLET")
                    .orElseGet(() -> PlatformGatewayKey.builder().gateway("ONEWALLET").build());
            row.setEncryptedSecretKey(encryptOrThrow(v));
            row.setSecretKeyLast4(last4(v));
            row.setKeyMode(oneWalletMode(v));
            row.setUpdatedAt(Instant.now());
            platformKeyRepo.save(row);
        }
        var after = platformOneWalletKeyStatus();
        auditService.log(owner.getId(), "SET_PLATFORM_ONEWALLET_KEYS", "platform_gateway_keys", null,
                Map.of("secretKeySet", before.get("secretKeySet"),
                        "mode", String.valueOf(before.get("mode"))),
                Map.of("secretKeySet", after.get("secretKeySet"),
                        "mode", String.valueOf(after.get("mode"))), null);
        return after;
    }

    /** Resolved One Wallet key for a branch (branch wins, else platform). */
    public OneWalletCredentials oneWalletCredentialsForBranch(UUID saId) {
        var s = saId == null ? null : settingRepo.findBySuperAdminId(saId).orElse(null);
        String branchKey = s == null ? null : decryptOrNull(s.getGhOnewalletSecretKey());
        if (present(branchKey) && oneWalletMode(branchKey) != null) {
            return new OneWalletCredentials(branchKey, oneWalletMode(branchKey), "branch");
        }
        var row = platformKeyRepo.findById("ONEWALLET").orElse(null);
        String platformKey = row == null ? null : decryptOrNull(row.getEncryptedSecretKey());
        if (present(platformKey) && oneWalletMode(platformKey) != null) {
            return new OneWalletCredentials(platformKey, oneWalletMode(platformKey), "platform");
        }
        return new OneWalletCredentials(null, null, "none");
    }

    public OneWalletCredentials oneWalletCredentialsFor(User user) {
        var saId = user == null ? Optional.<UUID>empty() : resolveBranchSuperAdmin(user);
        return oneWalletCredentialsForBranch(saId.orElse(null));
    }

    public OneWalletCredentials oneWalletCredentialsForUserId(UUID userId) {
        var saId = resolveBranchSuperAdminId(userId);
        return oneWalletCredentialsForBranch(saId.orElse(null));
    }

    /** Platform-only key (owner Test connection). */
    public OneWalletCredentials platformOneWalletCredentials() {
        return oneWalletCredentialsForBranch(null);
    }

    public Map<String, Object> requestRowOrNull(UUID superAdminId) {
        return requestRepo.findBySuperAdminIdAndStatus(superAdminId, "PENDING")
                .map(this::requestRow).orElse(null);
    }

    public Map<String, Object> requestRow(GatewayRequest r) {
        var row = new LinkedHashMap<String, Object>();
        row.put("id", r.getId().toString());
        row.put("superAdminId", r.getSuperAdminId().toString());
        userRepo.findById(r.getSuperAdminId()).ifPresent(sa -> row.put("superAdminEmail", sa.getEmail()));
        // v269: heal a stored gateway that is no longer allowed to the
        // platform default for display, like activeFor()/branches().
        String gh = r.getGhGateway();
        if (!ALLOWED_GH.contains(gh)) gh = platformDefaultGh();
        row.put("ghGateway", gh);
        String ng = r.getNgGateway();
        if (!ALLOWED_NG.contains(ng)) ng = platformDefaultNg();
        row.put("ngGateway", ng);
        row.put("status", r.getStatus());
        row.put("requestedAt", r.getRequestedAt() == null ? null : r.getRequestedAt().toString());
        row.put("decidedBy", r.getDecidedBy() == null ? null : r.getDecidedBy().toString());
        row.put("decidedAt", r.getDecidedAt() == null ? null : r.getDecidedAt().toString());
        return row;
    }

    // ─── Super admin decides (request only) ────────────────────────────

    @Transactional
    public GatewayRequest requestGateway(User sa, String gh, String ng) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can request gateways for their branch.");
        }
        var ghV = requireGh(gh);
        var ngV = requireNg(ng);
        if (requestRepo.findBySuperAdminIdAndStatus(sa.getId(), "PENDING").isPresent()) {
            throw ApiException.badRequest("You already have a pending gateway request. It stays live as your current gateways until the site owner sets it — ask the owner to approve or reject it first.");
        }
        var req = GatewayRequest.builder()
                .superAdminId(sa.getId()).ghGateway(ghV).ngGateway(ngV)
                .status("PENDING").requestedAt(Instant.now()).build();
        var saved = requestRepo.save(req);
        auditService.log(sa.getId(), "REQUEST_BRANCH_GATEWAY", "gateway_requests", saved.getId(),
                null, Map.of("ghGateway", ghV, "ngGateway", ngV), null);
        return saved;
    }

    // ─── Site owner sets (approve / reject / direct) ───────────────────

    private BranchGatewaySetting applySetting(User owner, UUID saId, String gh, String ng, Map<String, Object> before) {
        var setting = settingRepo.findBySuperAdminId(saId)
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(saId).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        if (gh != null) setting.setGhGateway(gh);
        if (ng != null) setting.setNgGateway(ng);
        setting.setUpdatedBy(owner.getId());
        setting.setUpdatedAt(Instant.now());
        /* v246: saveAndFlush + re-read, like the v242 min-deposit fix. The
           gateway save had the same defect setBranchLimits had: plain
           save() reports success from the in-memory entity, so a value
           that never reached the database still showed as "live" — and
           the next GET (refresh) showed the old gateway (AkwaPay).
           Flushing here makes a persistence failure throw loudly inside
           this call, and the returned row is re-read from the database. */
        var saved = settingRepo.saveAndFlush(setting);
        var persisted = settingRepo.findBySuperAdminId(saId).orElse(saved);
        auditService.log(owner.getId(), "SET_BRANCH_GATEWAY", "branch_gateway_settings", persisted.getId(),
                before, Map.of("ghGateway", persisted.getGhGateway(), "ngGateway", persisted.getNgGateway()), null);
        return persisted;
    }

    /**
     * Reject every PENDING request for this branch, decided by the actor
     * whose direct set supersedes it (site owner via setDirect, or the
     * super admin themselves via setOwnGateways — v270). Audit-logged per
     * request so the trail shows why a pending request died.
     */
    private void supersedePending(User actor, UUID saId) {
        for (var pending : requestRepo.findAllBySuperAdminIdAndStatus(saId, "PENDING")) {
            pending.setStatus("REJECTED");
            pending.setDecidedBy(actor.getId());
            pending.setDecidedAt(Instant.now());
            requestRepo.save(pending);
            auditService.log(actor.getId(), "SUPERSEDE_GATEWAY_REQUEST", "gateway_requests",
                    pending.getId(),
                    Map.of("status", "PENDING",
                            "ghGateway", String.valueOf(pending.getGhGateway()),
                            "ngGateway", String.valueOf(pending.getNgGateway())),
                    Map.of("status", "REJECTED"), null);
        }
    }

    @Transactional
    public Map<String, Object> approveRequest(User owner, UUID requestId) {
        var req = requestRepo.findById(requestId)
                .orElseThrow(() -> ApiException.notFound("Gateway request not found."));
        if (!"PENDING".equals(req.getStatus())) {
            throw ApiException.badRequest("This request was already decided: " + req.getStatus());
        }
        var before = activeFor(userRepo.findById(req.getSuperAdminId()).orElse(null));
        // v269: a stale pending request for a since-removed gateway must
        // never write that dead gateway back — heal to the platform
        // default, the same heal activeFor() applies for deposits.
        String gh = req.getGhGateway();
        if (!ALLOWED_GH.contains(gh)) gh = platformDefaultGh();
        String ng = req.getNgGateway();
        if (!ALLOWED_NG.contains(ng)) ng = platformDefaultNg();
        var setting = applySetting(owner, req.getSuperAdminId(), gh, ng, before);
        req.setStatus("APPROVED");
        req.setDecidedBy(owner.getId());
        req.setDecidedAt(Instant.now());
        requestRepo.save(req);
        auditService.log(owner.getId(), "APPROVE_GATEWAY_REQUEST", "gateway_requests", req.getId(),
                null, Map.of("ghGateway", req.getGhGateway(), "ngGateway", req.getNgGateway()), null);
        var out = new LinkedHashMap<String, Object>();
        out.put("request", requestRow(req));
        out.put("setting", settingRow(setting));
        return out;
    }

    @Transactional
    public Map<String, Object> rejectRequest(User owner, UUID requestId) {
        var req = requestRepo.findById(requestId)
                .orElseThrow(() -> ApiException.notFound("Gateway request not found."));
        if (!"PENDING".equals(req.getStatus())) {
            throw ApiException.badRequest("This request was already decided: " + req.getStatus());
        }
        req.setStatus("REJECTED");
        req.setDecidedBy(owner.getId());
        req.setDecidedAt(Instant.now());
        requestRepo.save(req);
        auditService.log(owner.getId(), "REJECT_GATEWAY_REQUEST", "gateway_requests", req.getId(),
                null, Map.of("ghGateway", req.getGhGateway(), "ngGateway", req.getNgGateway()), null);
        return requestRow(req);
    }

    @Transactional
    public Map<String, Object> setDirect(User owner, UUID saId, String gh, String ng) {
        var sa = userRepo.findById(saId)
                .orElseThrow(() -> ApiException.notFound("Super admin not found."));
        if (sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.badRequest("That user is not a super admin.");
        }
        var ghV = optGh(gh);
        var ngV = optNg(ng);
        if (ghV == null && ngV == null) {
            throw ApiException.badRequest("Set at least one gateway (ghGateway or ngGateway).");
        }
        var before = activeFor(sa);
        // A direct owner set supersedes any pending request for this
        // branch, so a later approve can never resurrect the old choice.
        supersedePending(owner, saId);
        var setting = applySetting(owner, saId, ghV, ngV, before);
        return settingRow(setting);
    }

    // ─── Super admin sets their OWN branch gateways ─────────────────────

    /**
     * Direct super-admin write of their OWN branch's gateways — no site
     * owner approval. Ghana is any ALLOWED_GH gateway (AkwaPay, DuoSend,
     * Velora, MegaPay); Nigeria is MANUAL (manual bank transfer) or
     * FLUTTERWAVE (Flutterwave v3 + v4: bank transfer, USSD, card, Opay).
     * At least one side must be supplied; the other side keeps its
     * current value.
     *
     * v270: a direct set SUPERSEDES any pending gateway request for
     * this branch (REJECTED, decidedBy = this super admin, audit),
     * mirroring the owner's setDirect. Before, the pending request was
     * left alive, so the owner approving that stale request later
     * silently overwrote the super admin's direct toggle (DuoSend
     * flipping back to AkwaPay with no one touching the toggle). The
     * owner can still override the branch directly at any time.
     */
    @Transactional
    public Map<String, Object> setOwnGateways(User sa, String gh, String ng) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set gateways for their branch.");
        }
        String ghV = null, ngV = null;
        if (gh != null && !gh.isBlank()) {
            // v160: restored the v148 fix (v152's stale base reverted it to
            // AKWAPAY-only, so an SA gateway toggle 400'd live).
            // Validate against ALLOWED_GH like every other setter, via optGh.
            ghV = optGh(gh);
        }
        if (ng != null && !ng.isBlank()) {
            ngV = ng.trim().toUpperCase();
            if (!"MANUAL".equals(ngV) && !"FLUTTERWAVE".equals(ngV)) {
                throw ApiException.badRequest("Nigeria gateway is manual bank transfer or Flutterwave.");
            }
        }
        if (ghV == null && ngV == null) {
            throw ApiException.badRequest("Set at least one gateway (ghGateway or ngGateway).");
        }
        // v270: supersede first, like owner setDirect — a stale pending
        // approval must never resurrect the old gateway over this set.
        supersedePending(sa, sa.getId());
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = settingRow(setting);
        if (ghV != null) setting.setGhGateway(ghV);
        if (ngV != null) setting.setNgGateway(ngV);
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        /* v246: saveAndFlush + re-read, like the v242 min-deposit fix. The
           gateway toggle had the same defect setBranchLimits had: plain
           save() reports success from the in-memory entity, so a value
           that never reached the database still showed as "live" — and
           the next GET (refresh) showed the old gateway (AkwaPay).
           Flushing here makes a persistence failure throw loudly inside
           this call, and the response is built from the row re-read from
           the database, so the frontend can verify the save stuck. */
        var saved = settingRepo.saveAndFlush(setting);
        var persisted = settingRepo.findBySuperAdminId(sa.getId()).orElse(saved);
        auditService.log(sa.getId(), "SET_OWN_GATEWAYS", "branch_gateway_settings", persisted.getId(),
                Map.of("ghGateway", before.get("ghGateway"), "ngGateway", before.get("ngGateway")),
                Map.of("ghGateway", persisted.getGhGateway(), "ngGateway", persisted.getNgGateway()), null);
        return settingRow(persisted);
    }

    // ─── Branch platform settings: per-branch limits ─────────────────
    // One row per branch already exists for gateways, so limits live
    // there too: null means "platform default", never "no limit".
    // The deposit page, betslip and withdrawal page read EFFECTIVE
    // values only, so a missing row can never break a flow.

    private static BigDecimal nz(BigDecimal v, BigDecimal d) {
        return v == null ? d : v;
    }

    private static String fmtAmt(BigDecimal v) {
        return v == null ? null : v.stripTrailingZeros().toPlainString();
    }

    public Map<String, Object> branchLimitsForSa(UUID saId) {
        var row = saId == null ? null : settingRepo.findBySuperAdminId(saId).orElse(null);
        return branchLimitsForRow(row);
    }

    /* v242: effective limits from ONE row read. branchSettingsForSa used to
       issue a second findBySuperAdminId inside branchLimitsForSa, so "set"
       and "effective" could in principle come from two different reads.
       A single read keeps them consistent by construction. */
    private Map<String, Object> branchLimitsForRow(BranchGatewaySetting row) {
        var out = new LinkedHashMap<String, Object>();
        out.put("ghMinDeposit", nz(row == null ? null : row.getGhMinDeposit(),
                nz(platformMinDepositGh, new BigDecimal("50"))));
        out.put("ngMinDeposit", nz(row == null ? null : row.getNgMinDeposit(), DEFAULT_NG_DEPOSIT));
        out.put("ghMinStake", nz(row == null ? null : row.getGhMinStake(), DEFAULT_GH_STAKE));
        out.put("ngMinStake", nz(row == null ? null : row.getNgMinStake(), DEFAULT_NG_STAKE));
        out.put("ghMinWithdrawal", nz(row == null ? null : row.getGhMinWithdrawal(), DEFAULT_GH_WITHDRAWAL));
        out.put("ngMinWithdrawal", nz(row == null ? null : row.getNgMinWithdrawal(), DEFAULT_NG_WITHDRAWAL));
        return out;
    }

    public Map<String, Object> branchLimitsFor(User user) {
        return branchLimitsForSa(resolveBranchSuperAdmin(user).orElse(null));
    }

    public Map<String, Object> branchSettingsForSa(UUID saId) {
        var row = saId == null ? null : settingRepo.findBySuperAdminId(saId).orElse(null);
        var set = new LinkedHashMap<String, Object>();
        set.put("ghMinDeposit", row == null ? null : row.getGhMinDeposit());
        set.put("ngMinDeposit", row == null ? null : row.getNgMinDeposit());
        set.put("ghMinStake", row == null ? null : row.getGhMinStake());
        set.put("ngMinStake", row == null ? null : row.getNgMinStake());
        set.put("ghMinWithdrawal", row == null ? null : row.getGhMinWithdrawal());
        set.put("ngMinWithdrawal", row == null ? null : row.getNgMinWithdrawal());
        var out = new LinkedHashMap<String, Object>();
        out.put("set", set);
        out.put("effective", branchLimitsForRow(row));
        var defs = new LinkedHashMap<String, Object>();
        defs.put("ghMinDeposit", nz(platformMinDepositGh, new BigDecimal("50")));
        defs.put("ngMinDeposit", DEFAULT_NG_DEPOSIT);
        defs.put("ghMinStake", DEFAULT_GH_STAKE);
        defs.put("ngMinStake", DEFAULT_NG_STAKE);
        defs.put("ghMinWithdrawal", DEFAULT_GH_WITHDRAWAL);
        defs.put("ngMinWithdrawal", DEFAULT_NG_WITHDRAWAL);
        out.put("defaults", defs);
        return out;
    }

    private BigDecimal parseLimit(String key, Object v) {
        if (v == null) return null;
        if (v instanceof Number n) {
            var bd = new BigDecimal(n.toString());
            if (bd.compareTo(BigDecimal.ZERO) <= 0)
                throw ApiException.badRequest(key + " must be more than 0.");
            return bd;
        }
        var t = v.toString().trim();
        if (t.isEmpty()) return null;
        BigDecimal bd;
        try {
            bd = new BigDecimal(t);
        } catch (NumberFormatException e) {
            throw ApiException.badRequest(key + " is not a valid amount.");
        }
        if (bd.compareTo(BigDecimal.ZERO) <= 0)
            throw ApiException.badRequest(key + " must be more than 0.");
        return bd;
    }

    private static Map<String, Object> auditLimits(Map<String, Object> m) {
        var out = new LinkedHashMap<String, Object>();
        for (var e : m.entrySet())
            out.put(e.getKey(), e.getValue() == null ? "default" : fmtAmt((BigDecimal) e.getValue()));
        return out;
    }

    /**
     * Direct super-admin write of their branch limits. Blank fields keep
     * their saved value; clear=true wipes all six back to platform
     * defaults. Values are plain limits (never secrets), so the audit
     * row carries them in full.
     */
    @Transactional
    public Map<String, Object> setBranchLimits(User sa, Map<String, Object> req, boolean clear) {
        if (sa == null || sa.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can set limits for their branch.");
        }
        var setting = settingRepo.findBySuperAdminId(sa.getId())
                .orElseGet(() -> BranchGatewaySetting.builder()
                        .superAdminId(sa.getId()).ghGateway(DEFAULT_GH).ngGateway(DEFAULT_NG).build());
        var before = branchSettingsForSa(sa.getId());
        @SuppressWarnings("unchecked")
        var beforeSet = (Map<String, Object>) before.get("set");
        if (clear) {
            setting.setGhMinDeposit(null);
            setting.setNgMinDeposit(null);
            setting.setGhMinStake(null);
            setting.setNgMinStake(null);
            setting.setGhMinWithdrawal(null);
            setting.setNgMinWithdrawal(null);
        } else {
            var v = parseLimit("ghMinDeposit", req.get("ghMinDeposit"));
            if (v != null) setting.setGhMinDeposit(v);
            v = parseLimit("ngMinDeposit", req.get("ngMinDeposit"));
            if (v != null) setting.setNgMinDeposit(v);
            v = parseLimit("ghMinStake", req.get("ghMinStake"));
            if (v != null) setting.setGhMinStake(v);
            v = parseLimit("ngMinStake", req.get("ngMinStake"));
            if (v != null) setting.setNgMinStake(v);
            v = parseLimit("ghMinWithdrawal", req.get("ghMinWithdrawal"));
            if (v != null) setting.setGhMinWithdrawal(v);
            v = parseLimit("ngMinWithdrawal", req.get("ngMinWithdrawal"));
            if (v != null) setting.setNgMinWithdrawal(v);
        }
        setting.setUpdatedBy(sa.getId());
        setting.setUpdatedAt(Instant.now());
        /* v242: saveAndFlush, not save — the write must reach the database
           before we build the "after" state. With plain save() the UPDATE
           only flushes at commit, so the PUT response (and the "Saved."
           confirmation) could describe values that never landed, and a
           refresh would then show the old value. Flushing here makes a
           persistence failure throw loudly inside this call instead of
           silently reporting success. */
        var saved = settingRepo.saveAndFlush(setting);
        var after = branchSettingsForSa(sa.getId());
        @SuppressWarnings("unchecked")
        var afterSet = (Map<String, Object>) after.get("set");
        auditService.log(sa.getId(), "SET_BRANCH_LIMITS", "branch_gateway_settings", saved.getId(),
                auditLimits(beforeSet), auditLimits(afterSet), null);
        return after;
    }
}
