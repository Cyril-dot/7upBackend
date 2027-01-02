package com.speedbet.api.payment.akwapay;

import com.speedbet.api.chat.AdminUpgradeChatService;
import com.speedbet.api.gateway.GatewayService;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserService;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.math.MathContext;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Optional;
import java.util.UUID;

/**
 * AkwaPay (ShinobiPay) payment integration.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * CURRENT IMPLEMENTATION (upgraded 2026-10-08) — READ BEFORE DEBUGGING
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * ShinobiPay's live rail is now LibertePay 360Pay, reached through its own
 * proxy chain. What that means for this controller:
 *
 *   1. GHS MOBILE MONEY ONLY. Card / USSD / bank-transfer intents are
 *      rejected by the gateway now. Every intent this controller creates is
 *      method=mobile_money with network MTN, TELECEL or AIRTELTIGO.
 *
 *   2. CREATING AN INTENT SENDS THE PROMPT IMMEDIATELY. There is no
 *      deferred creation in the current API: POST /v1/payment_intents
 *      requires method + network + customer.phone and starts the collection
 *      at once, answering next_action.type = "await_prompt". The hosted
 *      checkout page (checkout_url in the same response) is a completion /
 *      recovery surface for that intent, not an alternative creation path —
 *      which is why /api/wallet/deposit/akwapay/checkout also needs the
 *      phone number and simply returns the intent + its checkout_url.
 *
 *   3. THE OTP FLOW ({@link #submitOtp}) IS DORMANT on this rail — MoMo
 *      collections are push prompts, there is no OTP step. The endpoint is
 *      kept for gateways that still use one.
 *
 *   4. CUSTOMER SURCHARGE. ShinobiPay adds 5% (below GHS 200) or 4.5%
 *      (GHS 200+) ON TOP of the amount at the prompt — the customer pays
 *      amount + surcharge; the intent amount, the webhook amount and what
 *      we credit are always the original deposit amount, never the
 *      surcharged figure.
 *
 *   5. CREDENTIALS LIVE AND DIE WITH THE SHINOBIPAY MERCHANT. The API key
 *      (AKWAPAY_SECRET_KEY) and webhook secret (AKWAPAY_WEBHOOK_SECRET)
 *      belong to a merchant account + a registered webhook endpoint inside
 *      ShinobiPay. If that merchant or endpoint is ever deleted/recreated,
 *      BOTH Railway env vars must be rotated to the new values or every
 *      deposit fails (401 on create, bad signature on webhooks).
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * REFERENCE FORMAT — HYPHENS NOT UNDERSCORES
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * References use hyphens as separators (kept from the original format —
 * in-flight references must stay parseable by {@link #parseReference}):
 *
 *     sbdep-<32-hex userId>-<8-hex nonce>     wallet deposit
 *     sbadm-<32-hex userId>-<8-hex nonce>     admin upgrade
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * WHY customer.email IS SYNTHETIC (PER-ATTEMPT)
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * The email sent as customer.email is unique per attempt via
 * plus-addressing: kojo@gmail.com → kojo+1724449830123@gmail.com. This
 * keeps gateway-side customer records from colliding across attempts.
 * The real email travels in metadata for audit.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * RELIABILITY GUARANTEE
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Settlement is WEBHOOK-ONLY (owner's order, 2026-10-09). An earlier
 * design also ran a reconciliation sweep that polled AkwaPay for pending
 * intents and credited from the poll; in production that path
 * double-credited wallets and marked transactions successful, so it was
 * removed entirely. A deposit or upgrade now settles ONLY when the
 * signed payment_intent.succeeded webhook lands; credits dedupe via
 * WalletService.credit() (409 on duplicate reference). If a webhook is
 * genuinely lost, the payment is credited by hand — never by a poller.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * WEBHOOK PAYLOAD
 * ─────────────────────────────────────────────────────────────────────────────
 *
 *   {
 *     "id":         "evt_<chargePublicId>",
 *     "type":       "payment_intent.succeeded",
 *     "sequence":   <int>,
 *     "created_at": "<ISO-8601>",
 *     "data": {
 *       "intent_id": "<pi_...>",
 *       "amount":    <integer pesewas>,
 *       "currency":  "GHS",
 *       "reference": "<your reference string>",
 *       "status":    "succeeded"
 *     }
 *   }
 *
 * Delivery is at-least-once. Deduped inside WalletService.credit() via the
 * reference (409 → skip).
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * COMMISSION CREDITING — ALIGNED WITH LEGACY PATTERN (2026-08-25)
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Same rule as the legacy mobile-money controller.handleDeposit: as soon as the
 * depositing user's wallet is successfully credited, referral commission is
 * attributed unconditionally in the same call — no separate flag, no extra
 * gating condition beyond "the deposit credit succeeded". Commission failure
 * is caught and logged but never rolls back the deposit, matching the legacy gateway.
 */
@Slf4j
@EnableScheduling
@RestController
@RequiredArgsConstructor
public class AkwaPayController {

    private static final int    ADMIN_UPGRADE_FEE_PESEWAS = 20_000; // GHS 200 × 100
    private static final String UPGRADE_INTENT_ADMIN      = "admin";

    private static final BigDecimal ADMIN_COMMISSION_RATE = new BigDecimal("0.70");

    // Hyphens only — Flutterwave rejects underscores in tx_ref.
    private static final String REF_PREFIX_DEPOSIT = "sbdep-";
    private static final String REF_PREFIX_ADMIN   = "sbadm-";

    private final Duration akwapayTimeout      = Duration.ofSeconds(15);

    // Verify-number reuse cache: one verification per (phone, network,
    // amount) is reused for 24h — each verification burns provider quota
    // shared with collections, so a repeat deposit must not re-verify.
    private record CachedVerify(Map<String, Object> body, long expiresAt) {}
    private final ConcurrentHashMap<String, CachedVerify> verifyCache = new ConcurrentHashMap<>();
    private static final long VERIFY_CACHE_TTL_MS = 24L * 60 * 60 * 1000;
    // Intent creation gets a longer leash: the ShinobiPay API runs on a
    // free-tier host that can cold-start for ~60s, and a 15s timeout turned
    // every cold start into a failed deposit. Retrying a create is safe —
    // the same Idempotency-Key and the same reference are replayed, so the
    // API deduplicates instead of double-charging (the retry filter below
    // only fires on timeout / transport errors, never on 4xx/5xx answers).
    // v254: 30s + max 1 retry (was 60s + 2 retries, worst ~180s). A retry
    // after a cold-start timeout can hit a warm host, so the worst case is
    // now ~60s instead of ~180s; the frontend's 25s BAPI abort still bounds
    // what the user waits through on a cold start (see report).
    private final Duration akwapayCreateTimeout = Duration.ofSeconds(30);
    private final long     akwapayRetryAttempts = 1;

    private static final long     SIGNATURE_TOLERANCE_SECONDS = 300;
    private static final Map<String, String> GH_NETWORK_PREFIXES = new LinkedHashMap<>();
    static {
        for (var p : new String[]{"024", "025", "053", "054", "055", "059"}) GH_NETWORK_PREFIXES.put(p, "MTN");
        for (var p : new String[]{"020", "050"})                             GH_NETWORK_PREFIXES.put(p, "TELECEL");
        for (var p : new String[]{"026", "027", "056", "057"})               GH_NETWORK_PREFIXES.put(p, "AIRTELTIGO");
    }

    private final WalletService                  walletService;
    private final UserService                    userService;
    private final AdminUpgradeChatService        adminUpgradeChatService;
    private final ReferralService                referralService;
    private final GatewayService                 gatewayService;
    private final AkwaPayPendingIntentRepository pendingIntents;
    private final WebClient.Builder              webClientBuilder;
    private final ObjectMapper                   objectMapper;

    @Value("${app.akwapay.secret-key}")              private String     secretKey;
    @Value("${app.akwapay.webhook-secret}")          private String     webhookSecret;
    @Value("${app.akwapay.base-url}")                private String     baseUrl;
    @Value("${app.platform.min-deposit-amount:50}") private BigDecimal minDeposit;
    @Value("${app.platform.frontend-url}")           private String     frontendUrl;

    // ─── Deposit Init ─────────────────────────────────────────────────────────

        // Branch-effective Ghana deposit minimum: the branch super admin's
    // setting, else the platform env default. Falls back to minDeposit
    // if the branch lookup fails, so a gateway hiccup can never block
    // deposits.
    private BigDecimal branchGhMinDeposit(User user) {
        try {
            var v = gatewayService.branchLimitsFor(user).get("ghMinDeposit");
            if (v instanceof BigDecimal bd) return bd;
            if (v != null) return new BigDecimal(v.toString());
        } catch (Exception e) {
            log.warn("branchGhMinDeposit: falling back to platform minimum");
        }
        return minDeposit;
    }

    @PostMapping("/api/wallet/deposit/akwapay/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initDeposit(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        gatewayService.requireDepositsEnabled(user);
        gatewayService.requireGhGatewayNotManual(user); // v297
        var amount = new BigDecimal(req.get("amount").toString());
        var effMin = branchGhMinDeposit(user);
        if (amount.compareTo(effMin) < 0)
            throw ApiException.badRequest("Minimum deposit is GHS " + effMin.stripTrailingZeros().toPlainString());

        var amountPesewas = amount
                .multiply(BigDecimal.valueOf(100), MathContext.DECIMAL64)
                .intValue();

        var reference = buildReference(REF_PREFIX_DEPOSIT, user.getId());

        var phone        = req.get("phone")   == null ? null : req.get("phone").toString();
        var requestedNet = req.get("network") == null ? null : req.get("network").toString();
        var network      = resolveNetwork(requestedNet, phone);

        log.info("initDeposit: userId='{}' amount={} pesewas={} ref='{}' requestedNetwork='{}' resolvedNetwork='{}'",
                user.getId(), amount, amountPesewas, reference, requestedNet, network);

        var response = akwapayCreateIntent(
                secretKeyFor(user),
                amountPesewas,
                reference,
                user.getEmail(),
                phone,
                network,
                frontendUrl + "/wallet?payment=success",
                Map.of("userId", user.getId().toString(), "purpose", "deposit",
                        "email", user.getEmail())
        );

        var intentId = String.valueOf(response.get("id"));
        recordPending(reference, intentId, user.getId(), amount, false);

        log.info("initDeposit: intent='{}' status='{}' next_action='{}' for userId='{}'",
                intentId, response.get("status"), nextActionType(response), user.getId());

        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    // ─── Deposit Init — hosted checkout variant ───────────────────────────────

    /**
     * The frontend's "Use hosted checkout instead" path. Under the current
     * ShinobiPay API there is no phone-less intent creation — an intent IS
     * the collection — so this creates the same intent as initDeposit and
     * returns the API response, whose checkout_url is what the frontend
     * sends the user to. The prompt is sent at creation; the hosted page is
     * where the user watches / completes it. Settlement arrives through the
     * same webhook as a direct deposit (pending intent recorded).
     */
    @PostMapping("/api/wallet/deposit/akwapay/checkout")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initDepositCheckout(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        gatewayService.requireDepositsEnabled(user);
        gatewayService.requireGhGatewayNotManual(user); // v297
        var amount = new BigDecimal(req.get("amount").toString());
        var effMin = branchGhMinDeposit(user);
        if (amount.compareTo(effMin) < 0)
            throw ApiException.badRequest("Minimum deposit is GHS " + effMin.stripTrailingZeros().toPlainString());

        var phone = req.get("phone") == null ? null : req.get("phone").toString();
        if (phone == null || phone.isBlank())
            throw ApiException.badRequest(
                    "Enter the mobile money number — hosted checkout still sends the payment prompt to a number.");

        var amountPesewas = amount
                .multiply(BigDecimal.valueOf(100), MathContext.DECIMAL64)
                .intValue();

        var reference = buildReference(REF_PREFIX_DEPOSIT, user.getId());

        var requestedNet = req.get("network") == null ? null : req.get("network").toString();
        var network      = resolveNetwork(requestedNet, phone);

        log.info("initDepositCheckout: userId='{}' amount={} ref='{}' network='{}'",
                user.getId(), amount, reference, network);

        var response = akwapayCreateIntent(
                secretKeyFor(user),
                amountPesewas,
                reference,
                user.getEmail(),
                phone,
                network,
                frontendUrl + "/wallet?payment=success",
                Map.of("userId", user.getId().toString(), "purpose", "deposit",
                        "channel", "hosted_checkout", "email", user.getEmail())
        );

        var intentId = String.valueOf(response.get("id"));
        recordPending(reference, intentId, user.getId(), amount, false);

        log.info("initDepositCheckout: intent='{}' status='{}' checkout_url present={} for userId='{}'",
                intentId, response.get("status"), response.get("checkout_url") != null, user.getId());

        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    // ─── Admin Upgrade Init ───────────────────────────────────────────────────

    @PostMapping("/api/user/upgrade-to-admin/akwapay/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initAdminUpgrade(
            @AuthenticationPrincipal User user,
            @RequestBody(required = false) Map<String, Object> req) {

        if (user.getRole().name().equals("ADMIN"))
            throw ApiException.badRequest("You are already an Admin.");

        var reference = buildReference(REF_PREFIX_ADMIN, user.getId());

        var phone        = req == null || req.get("phone")   == null ? null : req.get("phone").toString();
        var requestedNet = req == null || req.get("network") == null ? null : req.get("network").toString();
        var network      = resolveNetwork(requestedNet, phone);

        log.info("initAdminUpgrade: userId='{}' email='{}' ref='{}' requestedNetwork='{}' resolvedNetwork='{}'",
                user.getId(), user.getEmail(), reference, requestedNet, network);

        var upgradeAmountGhs = BigDecimal.valueOf(ADMIN_UPGRADE_FEE_PESEWAS)
                .divide(BigDecimal.valueOf(100), MathContext.DECIMAL64);

        var response = akwapayCreateIntent(
                secretKey,
                ADMIN_UPGRADE_FEE_PESEWAS,
                reference,
                user.getEmail(),
                phone,
                network,
                frontendUrl + "/app/upgrade?payment=success",
                Map.of(
                        "userId",        user.getId().toString(),
                        "upgradeIntent", UPGRADE_INTENT_ADMIN,
                        "email",         user.getEmail()
                )
        );

        var intentId = String.valueOf(response.get("id"));
        recordPending(reference, intentId, user.getId(), upgradeAmountGhs, true);

        log.info("initAdminUpgrade: intent='{}' status='{}' for userId='{}'",
                intentId, response.get("status"), user.getId());

        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    private void recordPending(String reference, String intentId, UUID userId,
                               BigDecimal amountGhs, boolean adminUpgrade) {
        try {
            pendingIntents.save(new AkwaPayPendingIntent(
                    reference, intentId, userId, amountGhs, adminUpgrade, Instant.now(), 0, null));
            log.info("recordPending: ref='{}' intent='{}' persisted — settles only when the webhook lands",
                    reference, intentId);
        } catch (Exception e) {
            log.error("recordPending: FAILED to persist ref='{}' intent='{}' userId='{}' amount={} — " +
                            "this payment can now only be credited by webhook or by hand. Investigate.",
                    reference, intentId, userId, amountGhs, e);
        }
    }

    // ─── Status probe (read only) ─────────────────────────────────────────────

    @GetMapping("/api/wallet/deposit/akwapay/status/{intentId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @PathVariable String intentId) {

        @SuppressWarnings("unchecked")
        var result = (Map<String, Object>) webClientBuilder.build()
                .get().uri(baseUrl + "/payment_intents/" + intentId)
                .header("Authorization", "Bearer " + secretKeyFor(user))
                .retrieve()
                .onStatus(
                        s -> s.isError(),
                        r -> r.bodyToMono(String.class).map(body -> {
                            log.error("AkwaPay status probe error: status={} body={}", r.statusCode(), body);
                            return new RuntimeException("AkwaPay returned " + r.statusCode());
                        })
                )
                .bodyToMono(Map.class)
                .timeout(akwapayTimeout)
                .block();

        if (result == null) throw new RuntimeException("AkwaPay returned an empty response.");

        log.info("status: userId='{}' intent='{}' status='{}'",
                user.getId(), intentId, result.get("status"));

        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    // ─── OTP submission ───────────────────────────────────────────────────────

    // ─── Verify a MoMo number before prompting (ShinobiPay 31 Oct 2026) ──
    // Opt-in verify-first flow: the frontend calls this BEFORE creating
    // an intent, shows the account name + exact total for confirmation,
    // and only then sends the prompt. no_account -> never prompt.
    // Provider 502 -> the check itself failed: retry later, never prompt
    // blind. Results are cached per (phone, network, amount) for 24h so
    // repeat deposits do not burn provider quota. Uses the same key the
    // prompt will use (branch key when the SA set one, else platform).
    @PostMapping("/api/wallet/deposit/akwapay/verify-number")
    public ResponseEntity<ApiResponse<Map<String, Object>>> verifyNumber(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        var phoneRaw = req.get("phone") == null ? "" : req.get("phone").toString();
        var digits = phoneRaw.replaceAll("\\D", "");
        if (digits.startsWith("0") && digits.length() == 10) digits = "233" + digits.substring(1);
        if (!digits.startsWith("233") || digits.length() != 12)
            throw ApiException.badRequest("Enter a valid Ghana MoMo number.");

        var amountObj = req.get("amount");
        if (amountObj == null) throw ApiException.badRequest("Enter an amount to verify.");
        BigDecimal amount;
        try {
            amount = new BigDecimal(amountObj.toString());
        } catch (Exception e) {
            throw ApiException.badRequest("Enter a valid amount.");
        }
        if (amount.compareTo(BigDecimal.ZERO) <= 0)
            throw ApiException.badRequest("Enter an amount to verify.");
        long amountMinor;
        try {
            amountMinor = amount.multiply(BigDecimal.valueOf(100))
                    .setScale(0, RoundingMode.HALF_UP).longValueExact();
        } catch (Exception e) {
            throw ApiException.badRequest("Enter a valid amount.");
        }

        var network = req.get("network") == null ? null : req.get("network").toString().trim().toUpperCase();
        if (network != null && network.isEmpty()) network = null;

        var key = digits + "|" + (network == null ? "" : network) + "|" + amountMinor;
        var now = System.currentTimeMillis();
        var cached = verifyCache.get(key);
        if (cached != null && cached.expiresAt() > now)
            return ResponseEntity.ok(ApiResponse.ok(cached.body()));

        var body = new LinkedHashMap<String, Object>();
        body.put("phone", digits);
        if (network != null) body.put("network", network);
        body.put("amount_minor", amountMinor);

        @SuppressWarnings("unchecked")
        var result = (Map<String, Object>) webClientBuilder.build()
                .post().uri(baseUrl + "/verify-number")
                .header("Authorization", "Bearer " + secretKeyFor(user))
                .header("Content-Type", "application/json")
                .bodyValue(body)
                .retrieve()
                .onStatus(
                        s -> s.isError(),
                        r -> r.bodyToMono(String.class).map(errBody -> {
                            log.error("AkwaPay verify-number error: status={} body={}", r.statusCode(), errBody);
                            int code = r.statusCode().value();
                            if (code == 502)
                                return (Throwable) new ApiException(
                                        "Number verification could not run \u2014 please wait a little and try again. No prompt has been sent.",
                                        HttpStatus.BAD_GATEWAY);
                            if (code == 429)
                                return (Throwable) ApiException.badRequest(
                                        "The network is busy right now \u2014 please wait a few minutes and try again. No money has been taken");
                            return (Throwable) ApiException.internal(
                                    "Number verification failed. Please try again.");
                        })
                )
                .bodyToMono(Map.class)
                .timeout(akwapayTimeout)
                .block();

        if (result == null) throw ApiException.internal("Number verification failed. Please try again.");

        var out = new LinkedHashMap<String, Object>();
        out.put("verified", result.get("verified"));
        out.put("accountName", result.get("account_name"));
        out.put("canPrompt", result.get("can_prompt"));
        out.put("phone", result.get("phone") == null ? digits : result.get("phone").toString());
        out.put("network", result.get("network") == null ? network : result.get("network").toString());
        out.put("amount", result.get("amount"));
        verifyCache.put(key, new CachedVerify(out, now + VERIFY_CACHE_TTL_MS));
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    @PostMapping("/api/wallet/deposit/akwapay/otp")
    public ResponseEntity<ApiResponse<Map<String, Object>>> submitOtp(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        var intentId     = req.get("intentId")     == null ? "" : req.get("intentId").toString().trim();
        var clientSecret = req.get("clientSecret") == null ? "" : req.get("clientSecret").toString().trim();
        var otp          = req.get("otp")          == null ? "" : req.get("otp").toString().trim();

        if (intentId.isBlank() || clientSecret.isBlank() || otp.isBlank())
            throw ApiException.badRequest("intentId, clientSecret and otp are all required");

        log.info("submitOtp: userId='{}' intent='{}'", user.getId(), intentId);

        var akwapayRoot = baseUrl.replaceAll("/v1.*$", "");

        URI validateUri = UriComponentsBuilder
                .fromUriString(akwapayRoot + "/v1/checkout/" + intentId + "/validate")
                .queryParam("cs", clientSecret)
                .build()
                .toUri();

        log.info("submitOtp: forwarding to AkwaPay uri='{}'", validateUri);

        @SuppressWarnings("unchecked")
        var result = (Map<String, Object>) webClientBuilder.build()
                .post()
                .uri(validateUri)
                .header("Content-Type", "application/json")
                .bodyValue(Map.of("otp", otp))
                .retrieve()
                .onStatus(
                        s -> s.isError(),
                        r -> r.bodyToMono(String.class).map(body -> {
                            log.error("submitOtp: AkwaPay error status={} body={} intent='{}'",
                                    r.statusCode(), body, intentId);
                            return new RuntimeException(
                                    "AkwaPay returned " + r.statusCode() + ": " + body);
                        })
                )
                .bodyToMono(Map.class)
                .timeout(akwapayTimeout)
                .block();

        if (result == null) throw new RuntimeException("AkwaPay returned an empty response for OTP validation.");

        log.info("submitOtp: intent='{}' akwapay_result='{}' — push prompt now in flight if OTP was accepted",
                intentId, result);

        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    // ─── Webhook ──────────────────────────────────────────────────────────────

    @PostMapping("/api/webhooks/akwapay")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "X-AkwaPay-Signature",   required = false) String signature,
            @RequestHeader(value = "X-AkwaPay-Event-Type",  required = false) String headerEventType,
            @RequestHeader(value = "X-AkwaPay-Delivery-Id", required = false) String deliveryId,
            HttpServletRequest request) {

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("AkwaPay webhook: failed to read request body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        if (signature == null || signature.isBlank()) {
            log.warn("AkwaPay webhook: missing X-AkwaPay-Signature header, delivery='{}'", deliveryId);
            return ResponseEntity.status(400).body("Missing signature");
        }

        // Route the signature check: a wallet-deposit webhook carries the
        // depositor in its reference, so a branch that saved its own
        // AkwaPay webhook secret verifies against that secret first, then
        // the platform secret (covers key rotation + in-flight prompts).
        // Admin-upgrade webhooks always use the platform secret. The
        // reference is only used to PICK the secret here — nothing is
        // acted on until a signature actually verifies below.
        var candidates = new ArrayList<String>();
        try {
            @SuppressWarnings("unchecked")
            var pre = (Map<String, Object>) objectMapper.readValue(new String(rawBody, StandardCharsets.UTF_8), Map.class);
            @SuppressWarnings("unchecked")
            var preData = pre.get("data") instanceof Map ? (Map<String, Object>) pre.get("data") : null;
            var preRef = preData == null || preData.get("reference") == null ? null : preData.get("reference").toString();
            var preParsed = preRef == null ? null : parseReference(preRef);
            if (preParsed != null && !preParsed.adminUpgrade()) {
                webhookSecretForUserId(preParsed.userId()).ifPresent(candidates::add);
            }
        } catch (Exception e) {
            log.debug("AkwaPay webhook: routing pre-parse failed, verifying with platform secret only");
        }
        candidates.add(webhookSecret);
        if (!verifySignature(rawBody, signature, candidates.toArray(new String[0]))) {
            log.warn("AkwaPay webhook: invalid signature, delivery='{}' eventType='{}' — " +
                            "check AKWAPAY_WEBHOOK_SECRET matches the whsec_ for this endpoint",
                    deliveryId, headerEventType);
            return ResponseEntity.status(400).body("Invalid signature");
        }

        try {
            @SuppressWarnings("unchecked")
            var event = (Map<String, Object>) objectMapper
                    .readValue(new String(rawBody, StandardCharsets.UTF_8), Map.class);

            var eventId   = String.valueOf(event.get("id"));
            var eventType = String.valueOf(event.get("type"));
            var sequence  = event.get("sequence");

            log.info("AkwaPay webhook: event='{}' type='{}' sequence={} delivery='{}'",
                    eventId, eventType, sequence, deliveryId);

            if (!"payment_intent.succeeded".equals(eventType)) {
                log.info("AkwaPay webhook: ignoring event type='{}' (event='{}')", eventType, eventId);
                return ResponseEntity.ok("Ignored");
            }

            @SuppressWarnings("unchecked")
            var data = (Map<String, Object>) event.get("data");
            if (data == null) {
                log.error("AkwaPay webhook: no data block on event='{}'", eventId);
                return ResponseEntity.status(400).body("Missing data");
            }

            var reference = data.get("reference") == null ? null : data.get("reference").toString();
            var intentId  = data.get("intent_id") == null ? "" : data.get("intent_id").toString();

            if (reference == null || reference.isBlank()) {
                log.error("AkwaPay webhook: no reference on event='{}' intent='{}'", eventId, intentId);
                return ResponseEntity.status(400).body("Missing reference");
            }

            var amountPesewas = Long.parseLong(data.get("amount").toString());
            var amount        = BigDecimal.valueOf(amountPesewas)
                    .divide(BigDecimal.valueOf(100), MathContext.DECIMAL64);

            var parsed = parseReference(reference);
            if (parsed == null) {
                log.warn("AkwaPay webhook: unrecognised reference '{}' on event='{}' intent='{}' " +
                                "amount={} — returning 200 so AkwaPay stops retrying an unroutable event. " +
                                "If this is a real customer payment, credit it manually.",
                        reference, eventId, intentId, amount);
                return ResponseEntity.ok("Ignored: foreign reference");
            }

            if (parsed.adminUpgrade()) {
                handleAdminUpgrade(parsed.userId(), reference, amount, intentId);
            } else {
                handleDeposit(parsed.userId(), reference, amount, intentId);
            }

            deletePending(reference, "settled by webhook");

        } catch (ApiException e) {
            log.error("AkwaPay webhook: bad request — {}", e.getMessage(), e);
            return ResponseEntity.status(400).body("Bad request: " + e.getMessage());
        } catch (Exception e) {
            log.error("AkwaPay webhook: unexpected error — will be retried", e);
            return ResponseEntity.status(500).body("Processing error");
        }

        return ResponseEntity.ok("OK");
    }

    private void deletePending(String reference, String why) {
        try {
            if (pendingIntents.existsById(reference)) {
                pendingIntents.deleteById(reference);
                log.info("deletePending: ref='{}' removed from pending ledger ({})", reference, why);
            }
        } catch (Exception e) {
            log.warn("deletePending: could not remove ref='{}' ({}) — the pending row stays until a webhook settles it: {}",
                    reference, why, e.getMessage());
        }
    }

    // ─── Private handlers ─────────────────────────────────────────────────────

    /**
     * Matches the legacy mobile-money controller.handleDeposit exactly:
     * 1. Credit the wallet.
     * 2. Immediately, unconditionally attribute referral commission on the
     *    same successful credit — no separate gate, no missing call path.
     * 3. Commission failures are caught/logged but never roll back the credit.
     */
    private void handleDeposit(UUID userId, String ref, BigDecimal amount, String intentId) {
        log.info("handleDeposit: userId='{}' amount={} ref='{}' intent='{}'",
                userId, amount, ref, intentId);
        try {
            walletService.credit(userId, amount, TxKind.DEPOSIT, ref,
                    Map.of("provider", "akwapay", "reference", ref, "intentId", intentId));
            log.info("handleDeposit: GHS {} credited to userId='{}' ref='{}'", amount, userId, ref);
        } catch (ApiException ex) {
            if (ex.getStatus().value() == 409) {
                log.warn("handleDeposit: duplicate ref='{}' already processed — skipping", ref);
                return;
            }
            throw ex;
        }

        try {
            referralService.attributeCommission(userId, amount);
            log.info("handleDeposit: commission attributed for userId='{}' deposit={} adminRate={}",
                    userId, amount, ADMIN_COMMISSION_RATE);
        } catch (Exception ex) {
            // Commission failure must NEVER roll back the deposit — matches the legacy gateway.
            log.error("handleDeposit: commission attribution failed for userId='{}' — investigate",
                    userId, ex);
        }
    }

    private void handleAdminUpgrade(UUID userId, String ref, BigDecimal amount, String intentId) {
        log.info("handleAdminUpgrade: userId='{}' amount={} ref='{}' intent='{}'",
                userId, amount, ref, intentId);

        if (amount.compareTo(BigDecimal.valueOf(200)) < 0) {
            log.error("handleAdminUpgrade: amount {} < GHS 200 for userId='{}' ref='{}'",
                    amount, userId, ref);
            throw ApiException.badRequest(
                    "Upgrade payment GHS " + amount + " is less than required GHS 200.");
        }

        try {
            userService.upgradeToAdmin(userId, ref);
            log.info("handleAdminUpgrade: userId='{}' promoted to ADMIN with {}% commission ref='{}'",
                    userId,
                    ADMIN_COMMISSION_RATE.multiply(BigDecimal.valueOf(100)).toPlainString(),
                    ref);
        } catch (ApiException ex) {
            if (ex.getStatus().value() == 409) {
                log.warn("handleAdminUpgrade: duplicate ref='{}' — skipping", ref);
                return;
            }
            throw ex;
        }

        walletService.recordExternalDebit(userId, amount, TxKind.ADMIN_UPGRADE_FEE, ref,
                Map.of("provider", "akwapay", "reference", ref, "intentId", intentId));
        log.info("handleAdminUpgrade: audit tx recorded for userId='{}' ref='{}'", userId, ref);

        adminUpgradeChatService.createUpgradeChat(userId);
        log.info("handleAdminUpgrade: upgrade chat created for userId='{}'", userId);
    }

    // ─── Network resolution ───────────────────────────────────────────────────

    private String resolveNetwork(String requested, String phone) {
        if (requested != null && !requested.isBlank()) {
            var normalized = requested.trim().toUpperCase();
            log.info("resolveNetwork: using client-selected network '{}'", normalized);
            return normalized;
        }

        var detected = detectNetworkFromPhone(phone);
        if (detected.isPresent()) {
            log.info("resolveNetwork: auto-detected network '{}' from phone prefix", detected.get());
            return detected.get();
        }

        log.warn("resolveNetwork: could not resolve a network from phone='{}' and no network was selected",
                phone == null ? "null" : "<redacted>");
        throw ApiException.badRequest(
                "We couldn't tell which network that number is on. Please choose MTN, Telecel, or AirtelTigo.");
    }

    private Optional<String> detectNetworkFromPhone(String phone) {
        if (phone == null || phone.isBlank()) return Optional.empty();

        var digits = phone.replaceAll("[^\\d]", "");

        String local;
        if (digits.startsWith("233") && digits.length() == 12) {
            local = "0" + digits.substring(3);
        } else if (digits.length() == 10 && digits.startsWith("0")) {
            local = digits;
        } else {
            return Optional.empty();
        }

        return Optional.ofNullable(GH_NETWORK_PREFIXES.get(local.substring(0, 3)));
    }

    // ─── AkwaPay API helper ───────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Map<String, Object> akwapayCreateIntent(String apiKey,
                                                    int amountPesewas,
                                                    String reference,
                                                    String email,
                                                    String phone,
                                                    String network,
                                                    String returnUrl,
                                                    Map<String, Object> metadata) {

        // Unique-per-attempt email using plus-addressing so gateway-side
        // customer records never collide across attempts.
        // kojo@gmail.com → kojo+1724449830123@gmail.com
        String syntheticEmail;
        if (email != null && email.contains("@")) {
            int atIdx = email.indexOf("@");
            syntheticEmail = email.substring(0, atIdx)
                    + "+" + System.currentTimeMillis()
                    + email.substring(atIdx);
        } else {
            syntheticEmail = reference.replaceAll("[^a-zA-Z0-9]", "")
                    + System.currentTimeMillis()
                    + "@customers.akwapay.com";
        }

        log.info("akwapayCreateIntent: ref='{}' syntheticEmail='{}'", reference, syntheticEmail);

        var customer = new HashMap<String, Object>();
        customer.put("email", syntheticEmail);
        if (phone != null && !phone.isBlank()) customer.put("phone", phone);

        var body = new HashMap<String, Object>();
        body.put("amount",     amountPesewas);
        body.put("currency",   "GHS");
        body.put("reference",  reference);
        body.put("return_url", returnUrl);
        body.put("metadata",   metadata);
        body.put("customer",   customer);
        body.put("method",     "mobile_money");
        body.put("network",    network.toUpperCase());

        var idempotencyKey = UUID.randomUUID().toString();

        var result = (Map<String, Object>) webClientBuilder.build()
                .post().uri(baseUrl + "/payment_intents")
                .header("Authorization",   "Bearer " + apiKey)
                .header("Idempotency-Key", idempotencyKey)
                .header("Content-Type",    "application/json")
                .bodyValue(body)
                .retrieve()
                .onStatus(
                        status -> status.isError(),
                        clientResponse -> clientResponse.bodyToMono(String.class)
                                .map(errBody -> {
                                    log.error("AkwaPay API error: status={} ref='{}' body={}",
                                            clientResponse.statusCode(), reference, errBody);

                                    int code = clientResponse.statusCode().value();
                                    // 429 is provider throttling: the customer must see
                                    // the busy message, never a raw rejection, and the
                                    // frontend cools the Pay button down for 60s.
                                    if (code == 429) {
                                        return (Throwable) ApiException.badRequest(
                                                "The network is busy right now \u2014 please wait a few minutes and try again. No money has been taken");
                                    }
                                    // 503 is surfaced too: it is how the API says
                                    // "payments are switched off" (gateway_unavailable,
                                    // with the operator's message in the body) — the
                                    // user should see that message, not a raw failure.
                                    if ((code >= 400 && code < 500) || code == 503) {
                                        String fallback = code == 503
                                                ? "The payment gateway is unavailable right now. Please try again shortly."
                                                : "Payment was rejected. Please check your details and try again.";
                                        String userMessage;
                                        try {
                                            @SuppressWarnings("unchecked")
                                            var parsed = (Map<String, Object>)
                                                    objectMapper.readValue(errBody, Map.class);
                                            @SuppressWarnings("unchecked")
                                            var error = (Map<String, Object>) parsed.get("error");
                                            var msg = error != null ? (String) error.get("message") : null;
                                            userMessage = (msg != null && !msg.isBlank())
                                                    ? msg
                                                    : fallback;
                                        } catch (Exception parseEx) {
                                            userMessage = fallback;
                                        }
                                        return (Throwable) ApiException.badRequest(userMessage);
                                    }

                                    return new RuntimeException(
                                            "AkwaPay returned " + clientResponse.statusCode() + ": " + errBody);
                                })
                )
                .bodyToMono(Map.class)
                .timeout(akwapayCreateTimeout)
                .retryWhen(Retry.max(akwapayRetryAttempts)
                        .filter(ex -> !(ex instanceof RuntimeException) || ex.getCause() != null))
                .onErrorMap(
                        ex -> !(ex instanceof RuntimeException) || ex.getMessage() == null,
                        ex -> {
                            log.error("AkwaPay API unreachable after {} retries", akwapayRetryAttempts, ex);
                            return new RuntimeException("AkwaPay is currently unavailable. Please try again.");
                        }
                )
                .block();

        if (result == null) {
            throw new RuntimeException("AkwaPay returned an empty response.");
        }

        var status = String.valueOf(result.get("status"));
        log.info("akwapayCreateIntent: intent='{}' status='{}' ref='{}'",
                result.get("id"), status, reference);

        if (result.get("error") != null) {
            log.error("akwapayCreateIntent: error on ref='{}' — {}", reference, result.get("error"));
            throw new RuntimeException("AkwaPay error: " + result.get("error"));
        }

        if ("failed".equals(status)) {
            log.error("akwapayCreateIntent: intent created but already failed, ref='{}'", reference);
            throw new RuntimeException("Payment could not be started. Please try again.");
        }

        return result;
    }

    private String nextActionType(Map<String, Object> response) {
        var na = response.get("next_action");
        if (!(na instanceof Map<?, ?> m)) return "none";
        return String.valueOf(m.get("type"));
    }

    // ─── Reference encoding / decoding ────────────────────────────────────────

    private String buildReference(String prefix, UUID userId) {
        var nonce = Long.toHexString(System.nanoTime() & 0xFFFFFFFFL);
        // Hyphens only — Flutterwave rejects underscores in tx_ref.
        return prefix
                + userId.toString().replace("-", "")
                + "-"
                + String.format("%8s", nonce).replace(' ', '0');
    }

    private ParsedRef parseReference(String reference) {
        boolean adminUpgrade;
        if (reference.startsWith(REF_PREFIX_DEPOSIT))      adminUpgrade = false;
        else if (reference.startsWith(REF_PREFIX_ADMIN))   adminUpgrade = true;
        else return null;

        var rest = reference.substring(REF_PREFIX_DEPOSIT.length());
        if (rest.length() < 32) return null;

        var hex = rest.substring(0, 32);
        try {
            var userId = UUID.fromString(
                    hex.substring(0, 8)  + "-" +
                            hex.substring(8, 12) + "-" +
                            hex.substring(12, 16) + "-" +
                            hex.substring(16, 20) + "-" +
                            hex.substring(20, 32));
            return new ParsedRef(userId, adminUpgrade);
        } catch (IllegalArgumentException e) {
            log.warn("parseReference: malformed userId segment in ref='{}'", reference);
            return null;
        }
    }

    private record ParsedRef(UUID userId, boolean adminUpgrade) {}

    // ─── Signature verification ───────────────────────────────────────────────

    // ─── Per-branch AkwaPay credentials ───────────────────────────────
    // A Ghana deposit runs on the depositor's branch super admin's OWN
    // AkwaPay keys when that super admin saved them, and on the platform
    // primary key otherwise. Admin upgrades always use the platform key.
    private String secretKeyFor(User user) {
        if (user != null) {
            try {
                var saId = gatewayService.resolveBranchSuperAdmin(user);
                if (saId.isPresent()) {
                    var branch = gatewayService.branchSecretKey(saId.get());
                    if (branch.isPresent()) return branch.get();
                }
            } catch (Exception e) {
                log.warn("AkwaPay key resolution fell back to platform key: {}", e.getMessage());
            }
        }
        return secretKey;
    }

    private Optional<String> webhookSecretForUserId(UUID userId) {
        try {
            var saId = gatewayService.resolveBranchSuperAdminId(userId);
            if (saId.isPresent()) return gatewayService.branchWebhookSecret(saId.get());
        } catch (Exception e) {
            log.warn("AkwaPay webhook-secret resolution fell back to platform secret: {}", e.getMessage());
        }
        return Optional.empty();
    }

    private boolean verifySignature(byte[] rawBody, String header, String... secrets) {
        try {
            String t = null, v1 = null;
            for (var part : header.split(",")) {
                var kv = part.trim().split("=", 2);
                if (kv.length != 2) continue;
                if ("t".equals(kv[0]))       t  = kv[1].trim();
                else if ("v1".equals(kv[0])) v1 = kv[1].trim();
            }

            if (t == null || v1 == null) {
                log.warn("AkwaPay webhook: malformed signature header — missing 't' or 'v1' part");
                return false;
            }

            long timestamp;
            try {
                timestamp = Long.parseLong(t);
            } catch (NumberFormatException e) {
                log.warn("AkwaPay webhook: non-numeric timestamp in signature header");
                return false;
            }

            var age = Math.abs(Instant.now().getEpochSecond() - timestamp);
            if (age > SIGNATURE_TOLERANCE_SECONDS) {
                log.warn("AkwaPay webhook: signature timestamp {}s old (tolerance {}s) — replay rejected",
                        age, SIGNATURE_TOLERANCE_SECONDS);
                return false;
            }

            for (String secret : secrets) {
                if (secret == null || secret.isBlank()) continue;
                var mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
                mac.update(rawBody);
                var expected = HexFormat.of().formatHex(mac.doFinal());
                if (MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.UTF_8),
                        v1.getBytes(StandardCharsets.UTF_8))) return true;
            }
            return false;

        } catch (Exception e) {
            log.error("AkwaPay webhook: signature verification threw unexpectedly", e);
            return false;
        }
    }
}