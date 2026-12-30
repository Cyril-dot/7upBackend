package com.speedbet.api.payment.expresspay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.chat.AdminUpgradeChatService;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserService;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.util.retry.Retry;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@RestController
@RequiredArgsConstructor
public class ExpressPayController {

    private static final int    ADMIN_UPGRADE_FEE_GHS = 200;
    private static final String UPGRADE_INTENT_ADMIN  = "admin";
    private static final String RESULT_APPROVED       = "1";
    private static final String RESULT_PENDING        = "4";

    /**
     * Commission rate applied to every deposit for affiliate attribution.
     * Admins earn 70% of the configured platform commission on each referred deposit.
     * The actual per-admin rate is stored on the Referral entity (set during
     * upgradeToAdmin) and resolved inside ReferralService.attributeCommission().
     * This constant is for logging/documentation purposes only.
     */
    private static final BigDecimal ADMIN_COMMISSION_RATE = new BigDecimal("0.70");

    /** Shared, reusable ObjectMapper for manual JSON parsing (see expressPayPost). */
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /** How long to wait for expressPay to respond before timing out. */
    private final Duration expressPayTimeout = Duration.ofSeconds(10);

    /**
     * How many times to retry on transient network failures (e.g. "Connection reset
     * by peer"). Does NOT retry on expressPay 4xx/5xx — those are mapped to a
     * RuntimeException by the onStatus handler and are therefore excluded from retry.
     */
    private final long expressPayRetryAttempts = 2;

    private final WalletService           walletService;
    private final UserService             userService;
    private final AdminUpgradeChatService adminUpgradeChatService;
    private final ReferralService         referralService;
    private final WebClient.Builder       webClientBuilder;

    @Value("${app.expresspay.merchant-id}")                       private String     merchantId;
    @Value("${app.expresspay.api-key}")                           private String     apiKey;
    @Value("${app.expresspay.base-url:https://expresspaygh.com}") private String     baseUrl;
    @Value("${app.platform.min-deposit-amount:3}")              private BigDecimal minDeposit;

    /**
     * Public base URL of THIS backend, used to build the post-url callback that
     * expressPay invokes when a pending mobile-money payment resolves.
     *
     * Defaults to the deployed Railway URL. Override per-environment via
     * app.platform.backend-url (e.g. http://localhost:8080 for local dev — but
     * note expressPay cannot reach localhost, so momo webhooks will not fire
     * against a local instance).
     */
    @Value("${app.platform.backend-url:https://futballbackend-production-f14d.up.railway.app}")
    private String backendUrl;

    /**
     * redirect-url — REQUIRED by expressPay's LIVE submit.php. This is where
     * expressPay sends the USER'S BROWSER after checkout finishes (distinct from
     * post-url, the server-to-server webhook that actually credits the wallet).
     * Points at the wallet page so the user lands back on their balance, which
     * should refresh on load. Overridable via app.expresspay.redirect-url.
     *
     * NOTE: crediting does NOT depend on the user reaching this URL — the webhook
     * credits independently, so even if the user closes the tab after paying,
     * the wallet is still credited once the webhook + query confirm succeed.
     */
    @Value("${app.expresspay.redirect-url:https://www.omegabett.site/wallet}")
    private String redirectUrl;

    /**
     * Transactions we've submitted to expressPay but not yet confirmed, keyed
     * by our own order-id. expressPay has no metadata field like the legacy gateway, so
     * we track userId/amount/intent ourselves here.
     *
     * NOTE: this is in-memory for illustration only. In production this must
     * be a database table (unique constraint on order_id) so it survives
     * restarts and works correctly across multiple app instances.
     */
    private final Map<String, PendingTx> pendingTransactions = new ConcurrentHashMap<>();

    private record PendingTx(UUID userId, BigDecimal amount, String intent, AtomicBoolean processed) {
    }

    // ─── Deposit Init ─────────────────────────────────────────────────────────

    @PostMapping("/api/wallet/deposit/expresspay/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initDeposit(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        log.info("initDeposit: ▶ START userId='{}' rawAmount='{}'", user.getId(), req.get("amount"));

        var amount = new BigDecimal(req.get("amount").toString());
        if (amount.compareTo(minDeposit) < 0) {
            log.warn("initDeposit: ✗ REJECTED amount={} below minDeposit={} userId='{}'",
                    amount, minDeposit, user.getId());
            throw ApiException.badRequest("Minimum deposit is GHS " + minDeposit);
        }

        var orderId = UUID.randomUUID().toString();
        pendingTransactions.put(orderId, new PendingTx(user.getId(), amount, "deposit", new AtomicBoolean(false)));

        log.info("initDeposit: pending record stored userId='{}' amount={} orderId='{}' pendingCount={}",
                user.getId(), amount, orderId, pendingTransactions.size());

        var response = expressPaySubmit(user, amount, orderId);
        var token = String.valueOf(response.get("token"));
        var checkoutUrl = baseUrl + "/api/checkout.php?token=" + token;

        log.info("initDeposit: ✔ DONE expressPay status='{}' token-present={} orderId='{}' userId='{}'",
                response.get("status"), response.get("token") != null, orderId, user.getId());

        return ResponseEntity.ok(ApiResponse.ok(Map.of(
                "token", token,
                "orderId", orderId,
                "checkoutUrl", checkoutUrl
        )));
    }

    // ─── Deposit Verify (hosted-checkout return) ───────────────────────────────

    /**
     * Verify a deposit after the user returns from expressPay's hosted checkout.
     *
     * WHY THIS EXISTS: expressPay's post-url webhook is not always delivered
     * (unlike the legacy gateway's reliable, signed webhook). So rather than depend solely
     * on the webhook to credit, the frontend stores { token, orderId } before
     * redirecting to checkout, and calls this endpoint when the user lands back
     * on the wallet page. This confirms the payment authoritatively via query.php
     * and credits — independent of whether the webhook ever fires.
     *
     * This is the same mechanism as momo/verify, exposed under a clearer name for
     * the hosted-checkout (card) return path. Idempotent: finalizeTransaction
     * guards against double-crediting, so it's safe even if the webhook ALSO
     * fires for the same order — whichever arrives first credits, the other is a
     * no-op.
     *
     * Body: { token, orderId }
     */
    @PostMapping("/api/wallet/deposit/expresspay/verify")
    public ResponseEntity<ApiResponse<Map<String, Object>>> verifyDeposit(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        var token   = require(req, "token");
        var orderId = require(req, "orderId");

        log.info("verifyDeposit: ▶ userId='{}' orderId='{}' token='{}'", user.getId(), orderId, mask(token));

        var queryResult = expressPayQuery(token);
        var resultCode  = String.valueOf(queryResult.get("result"));
        var credited    = false;

        if (RESULT_APPROVED.equals(resultCode)) {
            log.info("verifyDeposit: ✔ APPROVED orderId='{}' — finalizing", orderId);
            finalizeTransaction(orderId, String.valueOf(queryResult.get("transaction-id")));
            credited = true;
        } else {
            log.info("verifyDeposit: orderId='{}' result='{}' — not credited (may still be pending)",
                    orderId, resultCode);
        }

        return ResponseEntity.ok(ApiResponse.ok(Map.of(
                "result", resultCode,
                "result-text", String.valueOf(queryResult.get("result-text")),
                "credited", credited
        )));
    }

    // ─── Admin Upgrade Init ───────────────────────────────────────────────────

    @PostMapping("/api/user/upgrade-to-admin/expresspay/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initAdminUpgrade(
            @AuthenticationPrincipal User user) {

        log.info("initAdminUpgrade: ▶ START userId='{}' email='{}' currentRole='{}'",
                user.getId(), user.getEmail(), user.getRole().name());

        if (user.getRole().name().equals("ADMIN")) {
            log.warn("initAdminUpgrade: ✗ REJECTED userId='{}' is already ADMIN", user.getId());
            throw ApiException.badRequest("You are already an Admin.");
        }

        var orderId = UUID.randomUUID().toString();
        var amount  = BigDecimal.valueOf(ADMIN_UPGRADE_FEE_GHS);
        pendingTransactions.put(orderId, new PendingTx(user.getId(), amount, UPGRADE_INTENT_ADMIN, new AtomicBoolean(false)));

        log.info("initAdminUpgrade: pending record stored userId='{}' amount={} orderId='{}' intent='{}'",
                user.getId(), amount, orderId, UPGRADE_INTENT_ADMIN);

        var response = expressPaySubmit(user, amount, orderId);
        var token = String.valueOf(response.get("token"));
        var checkoutUrl = baseUrl + "/api/checkout.php?token=" + token;

        log.info("initAdminUpgrade: ✔ DONE expressPay status='{}' token-present={} orderId='{}' userId='{}'",
                response.get("status"), response.get("token") != null, orderId, user.getId());

        return ResponseEntity.ok(ApiResponse.ok(Map.of(
                "token", token,
                "orderId", orderId,
                "checkoutUrl", checkoutUrl
        )));
    }

    // ─── Hosted checkout note ──────────────────────────────────────────────
    //
    // Card payments use expressPay's HOSTED CHECKOUT (init returns a checkoutUrl,
    // the browser is redirected there). Raw card data never reaches this backend.
    //
    // Mobile money additionally supports an IN-APP DIRECT flow below: the user
    // enters their momo number here, expressPay pushes an approval prompt to
    // their phone, and we confirm via query.php before crediting. This uses
    // expressPay's DIRECT API (/api/direct/checkout.php), which must be enabled
    // on the merchant account — see EXPRESSPAY_USSD_FLOW.md.

    // ─── Deposit: Mobile Money (in-app direct / USSD) ──────────────────────────

    /**
     * Step 1 (momo): submit + push an approval prompt to the user's phone.
     *
     * Body: { amount, mobileNumber, mobileNetwork }
     *   mobileNetwork ∈ { MTN_MM, AIRTEL_MM, TIGO_CASH, VODAFONE_CASH } (verify vs docs)
     *
     * Returns the expressPay result so the frontend can branch:
     *   result=1 approved (credited now) · result=4 pending (poll verify) · else failed
     */
    @PostMapping("/api/wallet/deposit/expresspay/momo/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initMomo(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        log.info("initMomo: ▶ START userId='{}' rawAmount='{}'", user.getId(), req.get("amount"));

        var amount = new BigDecimal(req.get("amount").toString());
        if (amount.compareTo(minDeposit) < 0) {
            log.warn("initMomo: ✗ REJECTED amount={} below minDeposit={} userId='{}'",
                    amount, minDeposit, user.getId());
            throw ApiException.badRequest("Minimum deposit is GHS " + minDeposit);
        }

        var mobileNumber  = require(req, "mobileNumber");
        var mobileNetwork = require(req, "mobileNetwork");

        var orderId = UUID.randomUUID().toString();
        pendingTransactions.put(orderId, new PendingTx(user.getId(), amount, "deposit", new AtomicBoolean(false)));
        log.info("initMomo: pending stored userId='{}' amount={} orderId='{}' network='{}' number='{}'",
                user.getId(), amount, orderId, mobileNetwork, maskPhone(mobileNumber));

        var submit = expressPaySubmit(user, amount, orderId);
        var token  = String.valueOf(submit.get("token"));

        var charge     = expressPayCheckoutMomo(token, mobileNumber, mobileNetwork, null);
        var resultCode = String.valueOf(charge.get("result"));

        if (RESULT_APPROVED.equals(resultCode)) {
            log.info("initMomo: ✔ APPROVED immediately orderId='{}' — finalizing", orderId);
            finalizeTransaction(orderId, String.valueOf(charge.get("transaction-id")));
        } else if (RESULT_PENDING.equals(resultCode)) {
            log.info("initMomo: ⏳ PENDING orderId='{}' — user must approve on phone", orderId);
        } else {
            log.warn("initMomo: ✗ NOT APPROVED orderId='{}' result='{}' text='{}'",
                    orderId, resultCode, charge.get("result-text"));
        }

        return ResponseEntity.ok(ApiResponse.ok(Map.of(
                "orderId", orderId,
                "token", token,
                "result", resultCode,
                "result-text", String.valueOf(charge.get("result-text"))
        )));
    }

    /**
     * Step 2 (momo, optional): submit an OTP/voucher if the network requires it.
     * Only used when initMomo's response indicates an OTP challenge. Verify the
     * exact field name expressPay expects (mobile-auth-token vs otp) against docs.
     *
     * Body: { token, otp }
     */
    @PostMapping("/api/wallet/deposit/expresspay/momo/otp")
    public ResponseEntity<ApiResponse<Map<String, Object>>> submitMomoOtp(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        var token = require(req, "token");
        var otp   = require(req, "otp");

        log.info("submitMomoOtp: ▶ userId='{}' token='{}'", user.getId(), mask(token));

        // Re-submitting checkout with the OTP attached. mobile-number/network are
        // not needed again once the token carries the pending charge; if expressPay
        // requires them, the frontend should resend and we can add them here.
        var result     = expressPayCheckoutMomo(token, null, null, otp);
        var resultCode = String.valueOf(result.get("result"));

        log.info("submitMomoOtp: ◀ token='{}' result='{}' text='{}'",
                mask(token), resultCode, result.get("result-text"));

        return ResponseEntity.ok(ApiResponse.ok(Map.of(
                "result", resultCode,
                "result-text", String.valueOf(result.get("result-text"))
        )));
    }

    /**
     * Step 3 (momo): verify — polled by the frontend while the user approves on
     * their phone. Authoritative status check via query.php; credits on approval.
     * Idempotent (finalizeTransaction guards duplicates), so it's safe to poll
     * and safe to race with the webhook.
     *
     * Body: { token, orderId }
     */
    @PostMapping("/api/wallet/deposit/expresspay/momo/verify")
    public ResponseEntity<ApiResponse<Map<String, Object>>> verifyMomo(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        var token   = require(req, "token");
        var orderId = require(req, "orderId");

        log.info("verifyMomo: ▶ userId='{}' orderId='{}' token='{}'", user.getId(), orderId, mask(token));

        var queryResult = expressPayQuery(token);
        var resultCode  = String.valueOf(queryResult.get("result"));
        var credited    = false;

        if (RESULT_APPROVED.equals(resultCode)) {
            log.info("verifyMomo: ✔ APPROVED orderId='{}' — finalizing", orderId);
            finalizeTransaction(orderId, String.valueOf(queryResult.get("transaction-id")));
            credited = true;
        } else {
            log.info("verifyMomo: orderId='{}' still result='{}' — not credited yet", orderId, resultCode);
        }

        return ResponseEntity.ok(ApiResponse.ok(Map.of(
                "result", resultCode,
                "result-text", String.valueOf(queryResult.get("result-text")),
                "credited", credited
        )));
    }


    // ─── Webhook (post-url callback) ────────────────────────────────────────

    /**
     * expressPay invokes this URL when a pending mobile-money payment resolves
     * (this is also where USSD-completed payments surface). Unlike the legacy gateway,
     * expressPay's callback carries no signature header, so the payload itself
     * is never trusted for crediting funds — we always re-confirm with a
     * server-to-server Query call first.
     *
     * CONTENT TYPE: expressPay posts callbacks as application/x-www-form-urlencoded
     * (not JSON), like the rest of its API. We therefore bind loosely with
     * @RequestParam so form fields populate correctly. A JSON fallback is also
     * accepted so the endpoint is robust to either encoding.
     */
    @PostMapping("/api/webhooks/expresspay")
    public ResponseEntity<String> webhook(
            @RequestParam(required = false) Map<String, String> form,
            @RequestBody(required = false) Map<String, Object> json) {

        // Prefer form params (expressPay's actual encoding); fall back to JSON.
        Map<String, Object> body = new java.util.HashMap<>();
        if (form != null) form.forEach(body::put);
        if (json != null) body.putAll(json);

        var orderId = body.get("order-id") != null ? body.get("order-id").toString() : null;
        var token   = body.get("token") != null ? body.get("token").toString() : null;

        log.info("webhook: ▶ RECEIVED callback orderId='{}' token='{}' payloadKeys={}",
                orderId, mask(token), body.keySet());

        if (orderId == null || orderId.isBlank() || token == null || token.isBlank()) {
            log.warn("webhook: ✗ missing order-id or token in payload — rejecting");
            return ResponseEntity.status(400).body("Missing order-id or token");
        }

        var pending = pendingTransactions.get(orderId);

        // Confirm with expressPay FIRST — the payload is never trusted, and the
        // token in the payload is enough to query even if our in-memory pending
        // map was wiped (e.g. a Railway restart while the user was on the hosted
        // checkout page). This decouples "is the payment real?" from "do we still
        // have the local record?".
        String resultCode;
        String transactionId;
        try {
            log.info("webhook: re-confirming orderId='{}' via server-to-server query", orderId);
            var queryResult = expressPayQuery(token);
            resultCode    = String.valueOf(queryResult.get("result"));
            transactionId = String.valueOf(queryResult.get("transaction-id"));
            log.info("webhook: query confirmed orderId='{}' result='{}' text='{}'",
                    orderId, resultCode, queryResult.get("result-text"));
        } catch (Exception e) {
            log.error("webhook: ✗ error confirming orderId='{}' — expressPay will retry callback", orderId, e);
            return ResponseEntity.status(500).body("Processing error");
        }

        if (!RESULT_APPROVED.equals(resultCode)) {
            log.warn("webhook: ✗ orderId='{}' not approved (result='{}') — no wallet action", orderId, resultCode);
            return ResponseEntity.ok("OK — not approved");
        }

        if (pending == null) {
            // Payment is CONFIRMED APPROVED by expressPay, but we have no local
            // record of who to credit or how much. This is money at risk: the
            // customer paid and we cannot auto-credit. This happens when the
            // in-memory pendingTransactions map was lost (restart / redeploy /
            // multi-instance) between init and the callback.
            //
            // ⚠️ THIS IS WHY pendingTransactions MUST BE A DATABASE TABLE. With a
            // DB, we would look up the order here and credit normally. Until then,
            // we log CRITICALLY so the payment can be reconciled/credited by hand.
            log.error("webhook: ‼ CRITICAL orderId='{}' txId='{}' is APPROVED but has NO pending record — "
                            + "customer PAID but cannot be auto-credited. MANUAL RECONCILIATION REQUIRED. "
                            + "(root cause: in-memory pending map lost; migrate to a DB table to fix permanently)",
                    orderId, transactionId);
            // Return 200 so expressPay stops retrying — retrying won't help, the
            // record is gone. The CRITICAL log above is the recovery signal.
            return ResponseEntity.ok("Acknowledged — manual reconciliation required");
        }

        try {
            log.info("webhook: ✔ APPROVED orderId='{}' — finalizing", orderId);
            finalizeTransaction(orderId, transactionId);
        } catch (Exception e) {
            log.error("webhook: ✗ finalize failed orderId='{}' — expressPay will retry callback", orderId, e);
            return ResponseEntity.status(500).body("Processing error");
        }

        log.info("webhook: ✔ DONE orderId='{}'", orderId);
        return ResponseEntity.ok("OK");
    }

    // ─── Finalization (idempotent) ──────────────────────────────────────────

    private void finalizeTransaction(String orderId, String transactionId) {

        log.info("finalizeTransaction: ▶ orderId='{}' txId='{}'", orderId, transactionId);

        var pending = pendingTransactions.get(orderId);
        if (pending == null) {
            log.warn("finalizeTransaction: ✗ orderId='{}' has no pending record — skipping", orderId);
            return;
        }

        if (!pending.processed().compareAndSet(false, true)) {
            log.info("finalizeTransaction: ⏩ orderId='{}' already processed — skipping duplicate (idempotency guard)",
                    orderId);
            return;
        }

        if (UPGRADE_INTENT_ADMIN.equals(pending.intent())) {
            log.info("finalizeTransaction: routing orderId='{}' to ADMIN UPGRADE handler", orderId);
            handleAdminUpgrade(pending.userId(), orderId, pending.amount());
        } else {
            log.info("finalizeTransaction: routing orderId='{}' to DEPOSIT handler", orderId);
            handleDeposit(pending.userId(), orderId, pending.amount());
        }

        pendingTransactions.remove(orderId);
        log.info("finalizeTransaction: ✔ orderId='{}' finalized and removed from pending map txId='{}' pendingCount={}",
                orderId, transactionId, pendingTransactions.size());
    }

    // ─── Private wallet/user handlers ─────────────────────────────────────────

    /**
     * Credits the depositing user's wallet, then attributes commission
     * to their referrer (if they were referred).
     *
     * Commission structure:
     *   The referring admin earns a percentage of every deposit made by users
     *   they referred. The rate is stored on the Referral entity and defaults
     *   to 70% of the platform commission. Resolution is handled entirely inside
     *   ReferralService.attributeCommission() — this method just triggers it.
     *
     * Flow:
     *   deposit amount → walletService.credit (user wallet)
     *                  → referralService.attributeCommission (admin affiliate wallet)
     */
    private void handleDeposit(UUID userId, String ref, BigDecimal amount) {
        log.info("handleDeposit: ▶ userId='{}' amount={} ref='{}'", userId, amount, ref);
        try {
            walletService.credit(userId, amount, TxKind.DEPOSIT, ref,
                    Map.of("provider", "expresspay", "reference", ref));
            log.info("handleDeposit: ✔ GHS {} credited to userId='{}' ref='{}'", amount, userId, ref);
        } catch (ApiException ex) {
            if (ex.getStatus().value() == 409) {
                log.warn("handleDeposit: ⏩ duplicate ref='{}' already processed — skipping", ref);
                return;
            }
            log.error("handleDeposit: ✗ credit failed userId='{}' ref='{}' status={}",
                    userId, ref, ex.getStatus().value());
            throw ex;
        }

        // ── Attribute commission to referring admin based on commission structure ──
        // The admin's rate (default 70%) is resolved from the Referral entity inside
        // ReferralService. No rate logic lives here — just trigger attribution.
        try {
            referralService.attributeCommission(userId, amount);
            log.info("handleDeposit: ✔ commission attributed for userId='{}' deposit='{}' adminRate={}",
                    userId, amount, ADMIN_COMMISSION_RATE);
        } catch (Exception ex) {
            // Never block a deposit because of a commission failure.
            log.error("handleDeposit: ✗ commission attribution failed for userId='{}' — investigate", userId, ex);
        }
    }

    /**
     * Handles an admin upgrade payment.
     *
     * Steps:
     *   1. Validates amount >= GHS 200
     *   2. Promotes user to ADMIN + initialises their referral link at 70% commission
     *   3. Records an audit transaction (expressPay already collected the funds externally)
     *   4. Creates onboarding chat with Super Admin for commission confirmation
     */
    private void handleAdminUpgrade(UUID userId, String ref, BigDecimal amount) {
        log.info("handleAdminUpgrade: ▶ userId='{}' amount={} ref='{}'", userId, amount, ref);

        if (amount.compareTo(BigDecimal.valueOf(ADMIN_UPGRADE_FEE_GHS)) < 0) {
            log.error("handleAdminUpgrade: ✗ amount {} < GHS {} for userId='{}' ref='{}'",
                    amount, ADMIN_UPGRADE_FEE_GHS, userId, ref);
            throw ApiException.badRequest(
                    "Upgrade payment GHS " + amount + " is less than required GHS " + ADMIN_UPGRADE_FEE_GHS + ".");
        }

        try {
            userService.upgradeToAdmin(userId, ref);
            log.info("handleAdminUpgrade: ✔ userId='{}' promoted to ADMIN with {}% commission ref='{}'",
                    userId, ADMIN_COMMISSION_RATE.multiply(BigDecimal.valueOf(100)).toPlainString(), ref);
        } catch (ApiException ex) {
            if (ex.getStatus().value() == 409) {
                log.warn("handleAdminUpgrade: ⏩ duplicate ref='{}' — skipping", ref);
                return;
            }
            log.error("handleAdminUpgrade: ✗ upgrade failed userId='{}' ref='{}' status={}",
                    userId, ref, ex.getStatus().value());
            throw ex;
        }

        // Audit record — expressPay collected GHS 200 externally, no wallet debit needed.
        walletService.recordExternalDebit(userId, amount, TxKind.ADMIN_UPGRADE_FEE, ref,
                Map.of("provider", "expresspay", "reference", ref));
        log.info("handleAdminUpgrade: ✔ audit tx recorded for userId='{}' ref='{}'", userId, ref);

        // Create onboarding chat so Super Admin can confirm/adjust the 70% commission rate.
        adminUpgradeChatService.createUpgradeChat(userId);
        log.info("handleAdminUpgrade: ✔ upgrade chat created for userId='{}'", userId);
    }

    // ─── expressPay API calls ───────────────────────────────────────────────

    /**
     * Step 1: Submit — initiates a transaction and returns a token for checkout.
     *
     * LIVE REQUIRED FIELDS: expressPay's production submit.php rejects the call
     * with status=3 unless email AND redirect-url are present (sandbox did not
     * enforce these). firstname/lastname/phonenumber are also sent — expressPay
     * accepts them and they improve receipts/fraud checks. All customer fields
     * are pulled from the authenticated User; email is mandatory so we fail fast
     * with a clear message if it's missing rather than letting expressPay reject.
     */
    private Map<String, Object> expressPaySubmit(User user, BigDecimal amount, String orderId) {

        var postUrl = backendUrl + "/api/webhooks/expresspay";

        var email = user.getEmail();
        if (email == null || email.isBlank()) {
            log.error("expressPaySubmit: ✗ orderId='{}' userId='{}' has no email — expressPay requires it",
                    orderId, user.getId());
            throw ApiException.badRequest("An email address is required to make a payment.");
        }

        // Optional-but-recommended customer fields, read defensively so this
        // compiles against any User shape (see readUserField).
        var firstName = readUserField(user, "getFirstName", "getFirstname", "getGivenName");
        var lastName  = readUserField(user, "getLastName", "getLastname", "getSurname", "getFamilyName");
        var phone     = readUserField(user, "getPhone", "getPhoneNumber", "getPhonenumber", "getMobile", "getMsisdn");

        var form = new LinkedMultiValueMap<String, String>();
        form.add("merchant-id", merchantId);
        form.add("api-key", apiKey);
        form.add("currency", "GHS");
        form.add("amount", amount.setScale(2, RoundingMode.HALF_UP).toPlainString());
        form.add("order-id", orderId);
        form.add("post-url", postUrl);
        form.add("redirect-url", redirectUrl);   // LIVE-required
        form.add("email", email);                // LIVE-required
        addIfPresent(form, "firstname", firstName);
        addIfPresent(form, "lastname", lastName);
        addIfPresent(form, "phonenumber", phone);

        log.info("expressPaySubmit: ▶ orderId='{}' amount={} postUrl='{}' redirectUrl='{}' email='{}' "
                        + "firstnamePresent={} lastnamePresent={} phonePresent={} merchantId='{}' apiKey='{}'",
                orderId, amount, postUrl, redirectUrl, maskEmail(email),
                firstName != null, lastName != null, phone != null, merchantId, mask(apiKey));

        long startNanos = System.nanoTime();
        var result = expressPayPost("/api/submit.php", form);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;

        var status = asInt(result.get("status"));

        log.info("expressPaySubmit: ◀ orderId='{}' status={} token-present={} elapsedMs={}",
                orderId, status, result.get("token") != null, elapsedMs);

        if (!Integer.valueOf(1).equals(status)) {
            log.error("expressPaySubmit: ✗ orderId='{}' failed status={} body={}", orderId, status, result);
            throw new RuntimeException("expressPay submit failed for orderId=" + orderId + " (status=" + status + ")");
        }

        return result;
    }

    /**
     * Direct checkout — mobile money. POSTs to /api/direct/checkout.php to push
     * an approval prompt to the user's phone. Requires the direct API to be
     * enabled on the merchant account (see EXPRESSPAY_USSD_FLOW.md).
     *
     * mobileNumber/mobileNetwork may be null on an OTP resubmit (the token
     * already carries the pending charge). Verify field names against docs:
     * mobile-network values and the OTP field (mobile-auth-token vs otp).
     */
    private Map<String, Object> expressPayCheckoutMomo(
            String token, String mobileNumber, String mobileNetwork, String otp) {

        var form = new LinkedMultiValueMap<String, String>();
        form.add("token", token);
        addIfPresent(form, "mobile-number", mobileNumber);
        addIfPresent(form, "mobile-network", mobileNetwork);
        addIfPresent(form, "mobile-auth-token", otp); // OTP/voucher when required

        log.info("expressPayCheckoutMomo: ▶ token='{}' network='{}' number='{}' otpPresent={}",
                mask(token), mobileNetwork, maskPhone(mobileNumber), otp != null && !otp.isBlank());

        long startNanos = System.nanoTime();
        var result = expressPayPost("/api/direct/checkout.php", form);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;

        log.info("expressPayCheckoutMomo: ◀ token='{}' result={} text='{}' elapsedMs={}",
                mask(token), result.get("result"), result.get("result-text"), elapsedMs);

        return result;
    }

    /**
     * Step 4: Query — authoritative status check. expressPay's post-url callback
     * carries no signature, so this MUST be called to confirm a transaction
     * before any wallet action is taken — never trust the callback body alone.
     */
    private Map<String, Object> expressPayQuery(String token) {

        var form = new LinkedMultiValueMap<String, String>();
        form.add("merchant-id", merchantId);
        form.add("api-key", apiKey);
        form.add("token", token);

        log.info("expressPayQuery: ▶ token='{}' merchantId='{}'", mask(token), merchantId);

        long startNanos = System.nanoTime();
        var result = expressPayPost("/api/query.php", form);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;

        log.info("expressPayQuery: ◀ token='{}' result={} text='{}' transaction-id='{}' elapsedMs={}",
                mask(token), result.get("result"), result.get("result-text"),
                result.get("transaction-id"), elapsedMs);

        return result;
    }

    // ─── HTTP helper ─────────────────────────────────────────────────────────

    /**
     * Posts a form to expressPay and parses the response as JSON.
     *
     * IMPORTANT: expressPay sometimes returns a 200 OK with Content-Type
     * text/html even though the body is valid JSON (or, when something is
     * genuinely wrong — bad credentials, IP not whitelisted, WAF challenge —
     * an actual HTML error page). Relying on retrieve().bodyToMono(Map.class)
     * throws UnsupportedMediaTypeException in both cases and hides the real
     * body from the logs.
     *
     * To fix this we use exchangeToMono to read the body as a raw String
     * first, regardless of the declared Content-Type, and parse it as JSON
     * ourselves. If parsing fails, we log the raw body (truncated) so the
     * actual HTML/error text is visible for diagnosis, instead of surfacing
     * only a generic UnsupportedMediaTypeException / RetryExhaustedException.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> expressPayPost(String path, MultiValueMap<String, String> form) {

        log.debug("expressPayPost: ▶ POST {}{} formKeys={}", baseUrl, path, form.keySet());

        Map<String, Object> result;
        try {
            result = webClientBuilder.build()
                    .post()
                    .uri(baseUrl + path)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .bodyValue(form)
                    .exchangeToMono(clientResponse -> {
                        if (clientResponse.statusCode().isError()) {
                            return clientResponse.bodyToMono(String.class).map(body -> {
                                log.error("expressPayPost: ✗ HTTP error path='{}' status={} body={}",
                                        path, clientResponse.statusCode(), truncate(body, 500));
                                throw new RuntimeException(
                                        "expressPay returned " + clientResponse.statusCode() + ": " + body);
                            });
                        }
                        // Read as raw text first — ignore the declared Content-Type, since
                        // expressPay sometimes mislabels JSON as text/html.
                        return clientResponse.bodyToMono(String.class).map(raw -> {
                            log.debug("expressPayPost: ◀ raw response path='{}' contentType='{}' body='{}'",
                                    path,
                                    clientResponse.headers().contentType().map(Object::toString).orElse("none"),
                                    truncate(raw, 500));
                            try {
                                return (Map<String, Object>) OBJECT_MAPPER.readValue(raw, Map.class);
                            } catch (Exception parseEx) {
                                log.error("expressPayPost: ✗ non-JSON body path='{}' raw='{}'",
                                        path, truncate(raw, 300));
                                throw new RuntimeException(
                                        "expressPay returned an unexpected response (not JSON): "
                                                + truncate(raw, 300));
                            }
                        });
                    })
                    // Fail fast so we never hold a request thread indefinitely.
                    .timeout(expressPayTimeout)
                    // Retry only transient network failures (e.g. connection reset). The
                    // RuntimeException thrown directly above has no wrapped cause, so
                    // genuine 4xx/5xx responses and non-JSON bodies are excluded from retry.
                    .retryWhen(Retry.max(expressPayRetryAttempts)
                            .filter(ex -> !(ex instanceof RuntimeException) || ex.getCause() != null)
                            .doBeforeRetry(sig -> log.warn(
                                    "expressPayPost: ⟳ retry #{} path='{}' cause='{}'",
                                    sig.totalRetries() + 1, path,
                                    sig.failure() != null ? sig.failure().getMessage() : "unknown")))
                    .onErrorMap(
                            ex -> !(ex instanceof RuntimeException) || ex.getMessage() == null,
                            ex -> {
                                log.error("expressPayPost: ✗ unreachable after {} retries path='{}'",
                                        expressPayRetryAttempts, path, ex);
                                return new RuntimeException("expressPay is currently unavailable. Please try again.");
                            })
                    .block();
        } catch (RuntimeException ex) {
            log.error("expressPayPost: ✗ call failed path='{}' message='{}'", path, ex.getMessage());
            throw ex;
        }

        if (result == null) {
            log.error("expressPayPost: ✗ path='{}' returned empty response", path);
            throw new RuntimeException("expressPay returned an empty response.");
        }

        log.debug("expressPayPost: ✔ path='{}' parsed keys={}", path, result.keySet());
        return result;
    }

    // ─── Small helpers ───────────────────────────────────────────────────────

    /**
     * Reads an optional String field from the User via the first getter name
     * that exists, without a compile-time dependency on that getter. This keeps
     * the controller compiling regardless of whether User exposes getFirstName(),
     * getPhone(), getPhoneNumber(), etc. Returns null if none of the candidate
     * getters exist or all return blank.
     *
     * NOTE: this is a pragmatic bridge so the LIVE required-fields fix (email,
     * names, phone) works without hand-editing for your exact User shape. If you
     * know the real getters, replacing these reflection calls with direct calls
     * (e.g. user.getFirstName()) is cleaner and faster — do that when convenient.
     */
    private String readUserField(User user, String... getterNames) {
        for (var getter : getterNames) {
            try {
                var m = user.getClass().getMethod(getter);
                var val = m.invoke(user);
                if (val != null && !val.toString().isBlank()) {
                    return val.toString();
                }
            } catch (ReflectiveOperationException ignored) {
                // getter doesn't exist on this User type — try the next candidate
            }
        }
        return null;
    }

    private void addIfPresent(MultiValueMap<String, String> form, String key, String value) {
        if (value != null && !value.isBlank()) {
            form.add(key, value);
        }
    }

    private String require(Map<String, Object> req, String key) {
        var value = req.get(key);
        if (value == null || value.toString().isBlank()) {
            throw ApiException.badRequest("Missing required field: " + key);
        }
        return value.toString();
    }

    private Integer asInt(Object o) {
        if (o == null) return null;
        if (o instanceof Integer i) return i;
        try {
            return Integer.parseInt(o.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String mask(String token) {
        if (token == null || token.length() < 8) return "****";
        return token.substring(0, 4) + "..." + token.substring(token.length() - 4);
    }

    private String maskPhone(String phone) {
        if (phone == null || phone.length() < 4) return "****";
        return "*".repeat(Math.max(0, phone.length() - 4)) + phone.substring(phone.length() - 4);
    }

    private String maskEmail(String email) {
        if (email == null || !email.contains("@")) return "****";
        var at = email.indexOf('@');
        var name = email.substring(0, at);
        var domain = email.substring(at);
        var head = name.isEmpty() ? "" : name.substring(0, 1);
        return head + "***" + domain;
    }

    private String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }
}