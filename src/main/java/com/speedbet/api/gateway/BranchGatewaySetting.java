package com.speedbet.api.gateway;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * The ACTIVE payment gateways for one super admin's branch.
 *
 * The site owner writes this row (approve a super admin's request, or
 * set a branch directly), and a super admin writes their OWN row too:
 * their branch gateways (direct set) and their own AkwaPay credentials
 * for Ghana deposits. A super admin's gateway REQUEST still lives in
 * GatewayRequest and has NO effect on deposits until the owner
 * approves it.
 *
 * Gateways are plain strings, deliberately NOT a Java enum: a new
 * gateway value must never be blocked by a database check constraint
 * (see the users_role_check lesson — ddl-auto=update does not widen
 * pre-existing constraints). GatewayService validates every value
 * against the allowed lists before it is stored.
 */
@Entity
@Table(name = "branch_gateway_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class BranchGatewaySetting {

    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "super_admin_id", nullable = false, unique = true)
    private UUID superAdminId;

    /** Ghana deposit gateway. Allowed: AKWAPAY, GMP, DUOSEND, VELORA, MEGAPAY, KEVPAY, ONEWALLET, ZENTPAY, INSTANTPAY, MANUAL (v297 Manual MoMo, gateway off). Plain string, so MANUAL needs no SQL. */
    @Column(name = "gh_gateway", nullable = false, length = 30)
    @Builder.Default
    private String ghGateway = "AKWAPAY";

    /** Nigeria deposit gateway. Allowed: GMP, KORAPAY, MANUAL, FLUTTERWAVE, ONEWALLET. */
    @Column(name = "ng_gateway", nullable = false, length = 30)
    @Builder.Default
    private String ngGateway = "GMP";

    /**
     * Withdrawal gate for this branch (v230). Allowed: THREE_TIME, BAR.
     * THREE_TIME is the old v210 3-time deposit gate and the default;
     * BAR is the current bar gate. Plain string, deliberately NOT a Java
     * enum (same lesson as ghGateway/ngGateway above: a new value must
     * never be blocked by a DB check constraint). GatewayService
     * validates every value before it is stored. The DB default in
     * columnDefinition backfills existing rows on deploy, so
     * ddl-auto=update adds this NOT NULL column safely with no SQL.
     */
    @Column(name = "withdrawal_gate", nullable = false, length = 30, columnDefinition = "varchar(30) default 'THREE_TIME'")
    @Builder.Default
    private String withdrawalGate = "THREE_TIME";

    /**
     * Nigeria MANUAL bank details, set directly by the branch's super admin
     * (see GatewayService.setNgManualBank). These are the super admin's OWN
     * receiving bank details, shown to Nigerian users as the manual bank
     * transfer option on the deposit page — they are NOT a platform gateway
     * choice, so unlike ghGateway/ngGateway they need no site-owner approval.
     * All three are null when the super admin has not set them, and the
     * manual option is hidden from users until all three are present.
     * Nullable columns only, so ddl-auto=update adds them safely.
     */
    @Column(name = "ng_manual_bank_name", length = 100)
    private String ngManualBankName;

    @Column(name = "ng_manual_account_number", length = 50)
    private String ngManualAccountNumber;

    @Column(name = "ng_manual_account_name", length = 100)
    private String ngManualAccountName;

    // ── Ghana: this branch's OWN manual MoMo receiving details ──
    // Set directly by the branch's super admin (see GatewayService
    // .setGhManualMomo). These are the super admin's OWN MoMo receiving
    // details — number, name, network — shown to Ghanaian users as the
    // manual MoMo deposit option on the deposit page (v258 spec: the user
    // sends MoMo direct to the shown number, then submits the receipt
    // screenshot + amount sent + their name; the Transaction ID is
    // optional and the SA verifies from the screenshot). They are NOT a
    // platform gateway choice, so unlike ghGateway they need no site-owner
    // approval, and setting them does NOT change ghGateway — manual MoMo
    // is an ADDITIONAL deposit option alongside the gateway checkout.
    // All three NEW fields are null when the super admin has not set
    // them, and the manual option is hidden from users until all three
    // are present. The MoMoPay merchant columns below are the separate
    // merchant-code option restored in v262; the two options have
    // independent on/off switches.
    // Nullable columns only, so ddl-auto=update adds them safely.
    @Column(name = "gh_manual_momo_number", length = 50)
    private String ghManualMomoNumber;

    @Column(name = "gh_manual_momo_name", length = 100)
    private String ghManualMomoName;

    @Column(name = "gh_manual_momo_network", length = 20)
    private String ghManualMomoNetwork;

    // ── Ghana merchant-code (MoMoPay) receiving details ─────────────
    // The original v179 manual option, restored in v262 alongside the
    // number option. Existing merchant details were preserved when v258
    // introduced number + name + network, so an SA who saved them before
    // finds them prefilled. The v262 form edits merchant ID + name;
    // accountName is retained as the legacy fallback name.
    @Column(name = "gh_manual_momo_merchant_id", length = 50)
    private String ghManualMomoMerchantId;

    @Column(name = "gh_manual_momo_merchant_name", length = 100)
    private String ghManualMomoMerchantName;

    @Column(name = "gh_manual_momo_account_name", length = 100)
    private String ghManualMomoAccountName;

    // Independent merchant-code switch. Null means the SA has not used
    // the restored toggle yet and counts as OFF, so preserved legacy
    // details do not suddenly go live before the SA chooses to use them.
    // Saving merchant details switches it on when still null.
    @Column(name = "gh_manual_momo_merchant_enabled")
    private Boolean ghManualMomoMerchantEnabled;

    // ── Ghana manual MoMo on/off switch ──
    // The super admin can flip the number option off without deleting
    // their receiving details: when false, the deposit page hides it
    // option but the SA panel still shows the saved details. Null = enabled
    // (branches that set details before this switch existed stay live).
    @Column(name = "gh_manual_momo_enabled")
    private Boolean ghManualMomoEnabled;

    // ── Ghana: this branch's OWN AkwaPay credentials (optional) ─────────
    // Encrypted with GatewaySecretCrypto (server env GATEWAY_KEY_SECRET).
    // When set, Ghana deposits from users on this branch run on the super
    // admin's own AkwaPay merchant account instead of the platform key.
    // The webhook secret is what verifies settlement webhooks from that
    // merchant, so both halves are needed: a key without its webhook
    // secret would create prompts that can never settle. Blank = fall
    // back to the platform primary key. Only the last 4 of the secret
    // key are ever returned to the frontend, never the values.
    @Column(name = "gh_akwapay_secret_key", length = 500)
    private String ghAkwapaySecretKey;

    @Column(name = "gh_akwapay_secret_key_last4", length = 10)
    private String ghAkwapaySecretKeyLast4;

    @Column(name = "gh_akwapay_webhook_secret", length = 500)
    private String ghAkwapayWebhookSecret;

    // ── Ghana: this branch's OWN DuoSend keys (v220) ──────────────────────
    // Encrypted with GatewaySecretCrypto (server env GATEWAY_KEY_SECRET).
    // When set, Ghana deposits from users on this branch run on the super
    // admin's own DuoSend merchant account instead of the platform keys.
    // DuoSend needs BOTH halves: the secret key (Bearer sk_...) creates
    // payment intents, and the webhook secret (whsec_...) verifies
    // settlement webhooks (HMAC) — a key without its webhook secret would
    // create payments that can never settle by webhook. Blank = fall back
    // to the platform keys. Only the last 4 of each are ever returned,
    // never the values. Nullable columns only, so ddl-auto=update adds
    // them safely.
    @Column(name = "gh_duosend_secret_key", length = 500)
    private String ghDuosendSecretKey;

    @Column(name = "gh_duosend_secret_key_last4", length = 10)
    private String ghDuosendSecretKeyLast4;

    @Column(name = "gh_duosend_webhook_secret", length = 500)
    private String ghDuosendWebhookSecret;

    @Column(name = "gh_duosend_webhook_secret_last4", length = 10)
    private String ghDuosendWebhookSecretLast4;

    // ── Ghana: this branch's OWN Velora credentials (v263) ───────────────
    // Encrypted with GatewaySecretCrypto (server env GATEWAY_KEY_SECRET).
    // Velora (hosted OTP checkout) needs the merchant secret (Bearer auth
    // for initialize/verify, and the HMAC key for the signed callback)
    // plus the branch's APPROVED DOMAIN, which is sent on every
    // initialize and must be listed under Allowed domains in the Velora
    // dashboard. The domain is not a secret and is stored plain. When set,
    // Ghana deposits from users on this branch run on the super admin's
    // own Velora merchant account instead of the platform credentials.
    // Blank = fall back to the platform credentials. Only the last 4 of
    // the secret are ever returned, never the value. Nullable columns
    // only, so ddl-auto=update adds them safely. (The removed gateway's
    // old key columns stay in the database untouched — ddl-auto never
    // drops columns, and no code reads them any more.)
    @Column(name = "gh_velora_secret_key", length = 500)
    private String ghVeloraSecretKey;

    @Column(name = "gh_velora_secret_key_last4", length = 10)
    private String ghVeloraSecretKeyLast4;

    @Column(name = "gh_velora_domain", length = 200)
    private String ghVeloraDomain;

    // ── Ghana: this branch's OWN MegaPay secret (v267) ─────────────────
    // Encrypted with GatewaySecretCrypto (server env GATEWAY_KEY_SECRET).
    // MegaPay needs only the secret key (mp_test_sk_... or
    // mp_live_sk_...); the key prefix decides test/live mode, stored
    // beside it so panels can show a TEST/LIVE chip without decrypting.
    // When set, Ghana deposits from users on this branch run on the
    // super admin's own MegaPay account instead of the platform secret.
    // Blank = fall back to the platform secret. Only the last 4 and the
    // mode are ever returned, never the value. Nullable columns only,
    // so ddl-auto=update adds them safely.
    @Column(name = "gh_megapay_secret_key", length = 500)
    private String ghMegapaySecretKey;

    @Column(name = "gh_megapay_secret_key_last4", length = 10)
    private String ghMegapaySecretKeyLast4;

    @Column(name = "gh_megapay_key_mode", length = 10)
    private String ghMegapayKeyMode;

    // ── Ghana: this branch's OWN kevPay credentials (v289) ───────────
    // Encrypted with GatewaySecretCrypto (server env GATEWAY_KEY_SECRET).
    // Secret key (sk_test_.../sk_live_...) is required for the MoMo
    // direct push; the webhook signing secret (whsec_...) verifies
    // X-KevPay-Signature; the API URL is the merchant's kevPay host
    // (Dashboard -> Developers), plain (not a secret), blank = the
    // platform/default host. Blank bundle = platform bundle. Nullable
    // columns only, ddl-auto=update adds them safely; the removed
    // gateway's old columns stay orphaned in the DB, no SQL.
    @Column(name = "gh_kevpay_secret_key", length = 500)
    private String ghKevPaySecretKey;

    @Column(name = "gh_kevpay_secret_key_last4", length = 10)
    private String ghKevPaySecretKeyLast4;

    @Column(name = "gh_kevpay_webhook_secret", length = 500)
    private String ghKevPayWebhookSecret;

    @Column(name = "gh_kevpay_webhook_secret_last4", length = 10)
    private String ghKevPayWebhookSecretLast4;

    @Column(name = "gh_kevpay_api_url", length = 300)
    private String ghKevpayApiUrl;

    // ── Ghana: this branch's OWN ZentPay credentials (v284) ───────────
    // Encrypted with GatewaySecretCrypto (server env GATEWAY_KEY_SECRET).
    // Secret key (sk_test_.../sk_live_...) is required for the MoMo
    // direct push; the webhook signing secret verifies
    // x-zentpay-signature (HMAC-SHA256). Blank = fall back to the
    // platform bundle. Nullable columns only, ddl-auto=update adds
    // them safely; no SQL.
    @Column(name = "gh_zentpay_secret_key", length = 500)
    private String ghZentpaySecretKey;

    @Column(name = "gh_zentpay_secret_key_last4", length = 10)
    private String ghZentpaySecretKeyLast4;

    @Column(name = "gh_zentpay_webhook_secret", length = 500)
    private String ghZentpayWebhookSecret;

    @Column(name = "gh_zentpay_webhook_secret_last4", length = 10)
    private String ghZentpayWebhookSecretLast4;

    // ── Ghana: this branch's OWN InstantPay credentials (v295) ────────
    // Encrypted with GatewaySecretCrypto (server env GATEWAY_KEY_SECRET).
    // ip_live_.../ip_test_... key is required for the MoMo direct
    // push; the webhook signing secret verifies x-signature
    // (HMAC-SHA256 hex). Blank = fall back to the platform bundle.
    // Nullable columns only, ddl-auto=update adds them safely; no SQL.
    @Column(name = "gh_instantpay_secret_key", length = 500)
    private String ghInstantpaySecretKey;

    @Column(name = "gh_instantpay_secret_key_last4", length = 10)
    private String ghInstantpaySecretKeyLast4;

    @Column(name = "gh_instantpay_webhook_secret", length = 500)
    private String ghInstantpayWebhookSecret;

    @Column(name = "gh_instantpay_webhook_secret_last4", length = 10)
    private String ghInstantpayWebhookSecretLast4;

    // ── This branch's OWN One Wallet secret (v279) ───────────────────
    // One key (ok_test_.../ok_live_...) serves Ghana MoMo, Nigeria
    // checkout deposits. Encrypted with GatewaySecretCrypto;
    // mode (test|live) from the key prefix, stored beside it so
    // panels can show it without decrypting. Blank = platform key.
    // Nullable columns only, ddl-auto=update adds them safely.
    @Column(name = "gh_onewallet_secret_key", length = 500)
    private String ghOnewalletSecretKey;

    @Column(name = "gh_onewallet_secret_key_last4", length = 10)
    private String ghOnewalletSecretKeyLast4;

    @Column(name = "gh_onewallet_key_mode", length = 10)
    private String ghOnewalletKeyMode;

    
    // ── Branch deposits maintenance mode (v161) ──────────────────────────
    // Null = deposits enabled (the default). A super admin flips this from
    // their Gateways tab; when false, users on the branch see the deposit
    // page in maintenance mode and the Ghana deposit inits refuse to start.
    @Column(name = "deposits_enabled")
    private Boolean depositsEnabled;

    // ── Branch platform settings: per-branch limits (optional) ────────
    // Null = platform default. The super admin sets these from their
    // Settings tab; the deposit page, betslip and withdrawal page all
    // read the EFFECTIVE values (branch value, else platform default).
    @Column(name = "gh_min_deposit")
    private BigDecimal ghMinDeposit;

    @Column(name = "ng_min_deposit")
    private BigDecimal ngMinDeposit;

    @Column(name = "gh_min_stake")
    private BigDecimal ghMinStake;

    @Column(name = "ng_min_stake")
    private BigDecimal ngMinStake;

    @Column(name = "gh_min_withdrawal")
    private BigDecimal ghMinWithdrawal;

    @Column(name = "ng_min_withdrawal")
    private BigDecimal ngMinWithdrawal;

    /** The site owner who last set this row. */
    @Column(name = "updated_by")
    private UUID updatedBy;

    @Column(name = "updated_at", nullable = false)
    @Builder.Default
    private Instant updatedAt = Instant.now();

    @Column(name = "created_at", updatable = false, nullable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();
}
