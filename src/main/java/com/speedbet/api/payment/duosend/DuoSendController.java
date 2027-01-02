package com.speedbet.api.payment.duosend;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.gateway.GatewayService;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRole;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.util.retry.Retry;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DuoSend (https://duosendapi-production.up.railway.app/v1) mobile-money
 * deposit integration — Ghana MoMo only (GHS). Same structure as the
 * other Ghana gateway controllers; only the provider details
 * differ (no /yebeck account check, no /momo step — creating the intent
 * IS the prompt).
 *
 * Flow (v272: checkout-based — the create response's checkout_url is
 * passed to the frontend, which redirects the browser to DuoSend's
 * hosted checkout; the old direct-prompt wait screen blocked that
 * redirect, so no prompt ever arrived. No checkout_url in the
 * response keeps the direct-prompt wait+poll. Credit still happens
 * only on verified success via status poll/webhook, once-only):
 *  1. POST /api/wallet/deposit/duosend/init {amount, phone, network?}
 *     -> POST /v1/payment_intents creates the intent (amount in
 *        PESEWAS, Idempotency-Key = our DEP_ reference). 201:
 *        {id: "pi_...", status: "requires_action", next_action:
 *        {type: "await_prompt", expires_at, ussd_fallback},
 *        client_secret, checkout_url}. The customer approves the prompt
 *        on the handset with their MoMo PIN.
 *        Returns {reference, intentId, status: "PENDING", accountName,
 *        total, fee}. The reference is OURS (DEP_<userId>_<random>) so
 *        the userId is recoverable from every later call and webhook.
 *  2. Customer approves on the phone; DuoSend POSTs the success event
 *     to /api/webhooks/duosend.
 *  3. GET  /api/wallet/deposit/duosend/status?ref=...&intentId=... ->
 *     frontend poll; server-to-server GET /v1/payment_intents/{id},
 *     credits on succeeded (idempotent — duplicate references 409 and
 *     are swallowed). If next_action.type is submit_otp the poll returns
 *     requires_otp and the frontend posts the code to /validate.
 *     Statuses: requires_action, processing, succeeded, failed,
 *     unknown — unknown is pending, NEVER re-charged.
 *
 * Why server-to-server: DuoSend's intent API is a plain Bearer-auth
 * server API — no browser-scoped widget session — so the secret key
 * never leaves this backend. Do not move the intent call to the browser.
 *
 * Security model:
 *  - Webhook identity = HMAC-SHA256 over "t.<raw body>", keyed with the
 *    webhook secret (header X-DuoSend-Signature: t=<unix>,v1=<hex>).
 *    Timestamps older than 300s are rejected. The secret is resolved
 *    per payment from the reference: branch key, else platform key,
 *    else env.
 *  - Even after the signature passes, we NEVER trust the payload: we call
 *    DuoSend's retrieve API and credit only the amount/status it returns
 *    server-to-server.
 *  - Delivery is at-least-once: webhook events are deduped by event id.
 *  - The reference embeds the userId, and the status endpoint asserts it
 *    belongs to the authenticated user, so one user can't trigger or
 *    inspect another user's deposit.
 *
 * Money rule: the wallet is credited the FULL requested amount; the
 * customer pays amount + 2% (DuoSend's fee, on top). The total the
 * customer pays is the requested amount + 2% (computed here, shown in
 * the pre-payment modal); the credit uses the requested amount. The
 * house absorbs the difference.
 *
 * Phone guard: 5 consecutive failed initiations on a number = blockade
 * (1st 1h, then 24h), keyed by the number. A successful initiation
 * resets the count. A 429 payment_in_progress is NOT a failure — a
 * prompt for that number is already live, so the frontend reattaches
 * instead of starting a second payment.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class DuoSendController {

    // DEP_<32 hex userId without dashes>_<12 hex random>
    private static final Pattern REF_PATTERN = Pattern.compile("^DEP_([0-9a-f]{32})_[0-9a-f]{12}$");

    private static final Set<String> MTN_GH_PREFIXES = Set.of("024", "025", "053", "054", "055", "059");
    private static final Set<String> ATL_GH_PREFIXES = Set.of("026", "027", "056", "057");
    private static final Set<String> VOD_GH_PREFIXES = Set.of("020", "050");

    // DuoSend takes 2% from the customer on top of the requested amount.
    private static final BigDecimal FEE_RATE = new BigDecimal("0.02");

    // Init calls get 30s each; verify (status check) gets 5s (v254: was
    // 2s) plus max 1 retry for retrieve, so a slow provider retrieve
    // answers instead of failing outright. The init POST keeps the full
    // 30s and is never retried.
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(5); // v254: was 2s — a slow provider retrieve failed outright instead of answering

    // Webhook signature timestamps older than this are rejected.
    private static final long SIGNATURE_MAX_AGE_SECONDS = 300;

    private final WalletService    walletService;
    private final ReferralService  referralService;
    private final WebClient.Builder webClientBuilder;
    private final ObjectMapper     objectMapper;
    private final GatewayService   gatewayService;

    @Value("${app.duosend.secret-key:}")
    private String secretKey;
    @Value("${app.duosend.webhook-secret:}")
    private String webhookSecret;
    // DuoSend production base.
    private final String baseUrl = "https://duosendapi-production.up.railway.app/v1";
    @Value("${app.platform.min-deposit-amount:1}")
    private BigDecimal minDeposit;

    // Charge email for EVERY deposit (owner's order, 21 Nov 2026): one known-good address for all
    // intents, so a bad/blank player email can never get a charge
    // rejected.
    private static final String CHARGE_EMAIL = "kbaah299@gmail.com";

    @PostConstruct
    public void logDuoSendHealthAtStartup() {
        try {
            var h = probeHealth();
            log.info("[DuoSend][startup] baseUrl='{}' reachable={} status={} error={}",
                    baseUrl, h.get("reachable"), h.get("status"), h.get("error"));
        } catch (Exception e) {
            log.warn("[DuoSend][startup] health check failed — {}", e.getMessage());
        }
    }

    private static final AtomicReference<Map<String, Object>> LAST_INIT_FAILURE = new AtomicReference<>();

    private static void recordInitFailure(String kind, String detail, String phoneMasked) {
        var m = new LinkedHashMap<String, Object>();
        m.put("at", Instant.now().toString());
        m.put("kind", kind);
        m.put("detail", detail);
        if (phoneMasked != null) m.put("phone", phoneMasked);
        LAST_INIT_FAILURE.set(m);
    }

    private static String last4(String v) {
        if (v == null || v.isBlank()) return null;
        return v.length() <= 4 ? v : v.substring(v.length() - 4);
    }

    private String apiHost() {
        try { return URI.create(baseUrl).getHost(); } catch (Exception e) { return "the DuoSend API"; }
    }

    /** Short plain-language reason for an upstream failure (no stack traces leave the server). */
    private String upstreamReason(Throwable e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof UnknownHostException)
                return "Could not reach DuoSend — could not resolve " + apiHost();
            if (t instanceof ConnectException)
                return "Could not reach DuoSend — connection refused";
            if (t instanceof SocketTimeoutException || t instanceof TimeoutException)
                return "DuoSend did not answer in time (30s timeout)";
            if (t instanceof SSLException)
                return "Could not reach DuoSend — secure connection failed";
            t = t.getCause();
        }
        if (e != null && (e.getClass().getSimpleName().contains("Decoding") || e.getClass().getSimpleName().contains("Json")))
            return "DuoSend returned an unexpected response";
        return "DuoSend is currently unavailable";
    }

    private ApiException upstreamUnavailable(Throwable e) {
        return new ApiException(upstreamReason(e) + ". Please try again.", HttpStatus.BAD_GATEWAY);
    }

    // ─── Phone guard ──────────────────────────────────────────────────────────
    // NOTE: the phone guard is a fresh implementation of the stated rule (5 consecutive
    // failed initiations on a number = blockade, 1st 1h, then 24h).
    // Keyed by the full normalized number: keying by the 3-digit prefix
    // alone would blockade every user on that network after any 5
    // failures anywhere. A successful initiation resets the count; a
    // 429 payment_in_progress is never counted (a prompt is already live).
    private record PhoneGuardState(int consecutiveFailures, Instant blockedUntil, int blockadeCount) {}

    private static final ConcurrentHashMap<String, PhoneGuardState> PHONE_GUARD = new ConcurrentHashMap<>();
    private static final int PHONE_GUARD_MAX_FAILURES = 5;
    private static final Duration PHONE_GUARD_FIRST_BLOCKADE = Duration.ofHours(1);
    private static final Duration PHONE_GUARD_REPEAT_BLOCKADE = Duration.ofHours(24);

    private void checkPhoneGuard(String phone) {
        var state = PHONE_GUARD.get(phone);
        if (state != null && state.blockedUntil() != null && Instant.now().isBefore(state.blockedUntil())) {
            throw new ApiException("Too many failed payment attempts for this number. Try again later.",
                    HttpStatus.TOO_MANY_REQUESTS);
        }
    }

    private void recordPhoneInitFailure(String phone) {
        PHONE_GUARD.compute(phone, (k, prev) -> {
            int failures = (prev == null ? 0 : prev.consecutiveFailures()) + 1;
            int blockades = prev == null ? 0 : prev.blockadeCount();
            if (failures >= PHONE_GUARD_MAX_FAILURES) {
                var length = blockades == 0 ? PHONE_GUARD_FIRST_BLOCKADE : PHONE_GUARD_REPEAT_BLOCKADE;
                log.warn("[DuoSend][phone-guard] phone='{}' blocked for {} after {} consecutive failed initiations (blockade #{})",
                        maskPhone(phone), length, failures, blockades + 1);
                return new PhoneGuardState(0, Instant.now().plus(length), blockades + 1);
            }
            return new PhoneGuardState(failures, prev == null ? null : prev.blockedUntil(), blockades);
        });
    }

    private void recordPhoneInitSuccess(String phone) {
        PHONE_GUARD.remove(phone);
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Step 1 — Direct MoMo intent (create IS the prompt)
    // Body: { "amount": 50, "phone": "0241234567", "network": "MTN" (optional) }
    // ═══════════════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/duosend/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> init(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        gatewayService.requireDepositsEnabled(user);
        gatewayService.requireGhGatewayNotManual(user); // v297
        log.info("[DuoSend][init] START — userId='{}'", user.getId());

        var amount = extractValidAmount(req);

        String phone = null;
        var rawPhone = req.get("phone");
        if (rawPhone != null && !rawPhone.toString().isBlank()) {
            phone = normalizeGhanaPhone(rawPhone.toString().trim());
            warnIfUnknownPrefix(phone);
        }
        if (phone == null) {
            throw ApiException.badRequest("Enter your MoMo number.");
        }

        // Network: explicit body value wins; else derive from the prefix;
        // unknown prefix -> omit and let DuoSend auto-detect.
        String network = null;
        var rawNet = req.get("network");
        if (rawNet != null && !rawNet.toString().isBlank()) {
            network = normalizeNetwork(rawNet.toString().trim());
        }
        if (network == null) {
            network = networkForPrefix(phone.substring(0, 3));
        }

        var reference = buildReference(user.getId());
        var key = secretKeyFor(user);
        // Amount in minor units (pesewas) — DuoSend takes integers.
        long amountMinor = amount.multiply(BigDecimal.valueOf(100))
                .setScale(0, RoundingMode.HALF_UP).longValueExact();
        // Customer pays requested + 2% (DuoSend fee, on top).
        var fee = amount.multiply(FEE_RATE).setScale(2, RoundingMode.HALF_UP);
        var total = amount.add(fee).setScale(2, RoundingMode.HALF_UP);

        checkPhoneGuard(phone);

        // Create the payment intent (201). Creating the intent sends the
        // MoMo prompt straight to the customer's handset — there is no
        // separate account-check or prompt step in the DuoSend flow.
        // Idempotency-Key = our DEP_ reference, so a retried create can
        // never double-charge.
        var intentBody = new LinkedHashMap<String, Object>();
        intentBody.put("amount", amountMinor);
        intentBody.put("currency", "GHS");
        intentBody.put("method", "mobile_money");
        if (network != null) intentBody.put("network", network);
        intentBody.put("customer", Map.of("phone", phone, "email", CHARGE_EMAIL));
        intentBody.put("reference", reference);
        intentBody.put("description", "7UP BET deposit");
        intentBody.put("metadata", Map.of("user_id", user.getId().toString(), "reference", reference));

        Map<String, Object> created;
        try {
            created = callDuoSend(HttpMethod.POST, "/payment_intents", intentBody, true, "create-intent", key, reference);
        } catch (ApiException e) {
            if (e.getStatus() == HttpStatus.TOO_MANY_REQUESTS) {
                // 429 payment_in_progress: a prompt for this number is
                // already live — reattach, never start a second payment.
                // Not a failure, so the phone guard does not count it.
                recordInitFailure("payment-in-progress", e.getMessage(), maskPhone(phone));
                throw e;
            }
            // v271: missing keys (our config) and upstream 5xx/timeout
            // (provider outage) are not the number's fault — counting
            // them blockaded the number for 1h after 5 tries, so the
            // prompt stayed blocked even after keys were saved.
            boolean noKeys = e.getMessage() != null
                    && e.getMessage().startsWith("DuoSend is not set up");
            if (!noKeys && e.getStatus().value() < 500) recordPhoneInitFailure(phone);
            if (noKeys) {
                recordInitFailure("no-keys", e.getMessage(), maskPhone(phone));
                throw e;
            }
            if (e.getStatus() == HttpStatus.PAYMENT_REQUIRED)
                recordInitFailure("no-account", e.getMessage(), maskPhone(phone));
            else if (e.getStatus().value() >= 500)
                recordInitFailure("upstream", e.getMessage(), maskPhone(phone));
            else
                recordInitFailure("create-failed", e.getMessage(), maskPhone(phone));
            throw e;
        }
        // v271: some DuoSend responses wrap the intent in data — unwrap
        // like verifyResult already does, or a good create reads as
        // "no id" and the prompt the customer just got looks failed.
        if (created.get("id") == null && created.get("data") instanceof Map<?, ?> dm) {
            @SuppressWarnings("unchecked")
            var inner = (Map<String, Object>) dm;
            created = inner;
        }
        // v271: a created intent that is ALREADY failed/cancelled (or
        // carries an error) will never send a prompt. Before, init
        // ignored the created status and always returned PENDING, so
        // the user sat on "Check your phone" for 5 minutes with no
        // prompt and no reason — the reported bug. Surface the
        // provider's reason verbatim now, like AkwaPay init does.
        var createdStatus = created.get("status") != null
                ? String.valueOf(created.get("status")).toLowerCase() : "";
        if ("failed".equals(createdStatus) || "canceled".equals(createdStatus)
                || "cancelled".equals(createdStatus) || created.get("error") != null) {
            var why = extractFailureReason(created);
            if (why == null) why = "DuoSend could not start the payment"
                    + (createdStatus.isBlank() ? "." : " (status: " + createdStatus + ").");
            recordInitFailure("create-failed", why, maskPhone(phone));
            recordPhoneInitFailure(phone);
            throw ApiException.badRequest(why);
        }
        var intentId = created.get("id") != null ? String.valueOf(created.get("id")) : null;
        var clientSecret = created.get("client_secret") != null ? String.valueOf(created.get("client_secret")) : null;
        if (intentId == null || intentId.isBlank()) {
            recordInitFailure("bad-intent", "Create intent returned no id", maskPhone(phone));
            recordPhoneInitFailure(phone);
            throw new ApiException("DuoSend did not start the payment. Please try again.", HttpStatus.BAD_GATEWAY);
        }
        if (clientSecret == null || clientSecret.isBlank()) {
            log.warn("[DuoSend][init] create returned no client_secret — intentId='{}'", intentId);
        }
        String accountName = null;
        if (created.get("account_name") != null) accountName = String.valueOf(created.get("account_name"));
        else if (created.get("accountName") != null) accountName = String.valueOf(created.get("accountName"));
        log.info("[DuoSend][init] intent created — userId='{}' ref='{}' intentId='{}' amountGHS={} phone='{}' network='{}'",
                user.getId(), reference, intentId, amount, maskPhone(phone), network);

        // A successful initiation resets the phone guard for this number.
        recordPhoneInitSuccess(phone);

        // Background verifier: a PENDING intent is checked server-side
        // and credited on succeeded even if the user leaves the page or
        // the webhook never arrives. Failed intents are never registered.
        PENDING.put(reference, new PendingIntent(user.getId(), intentId, clientSecret, Instant.now()));
        log.info("[DuoSend][init] DONE — userId='{}' ref='{}' intentId='{}' status='PENDING'", user.getId(), reference, intentId);

        var out = new LinkedHashMap<String, Object>();
        out.put("reference", reference);
        out.put("intentId", intentId);
        // v271: pass the provider's next_action through — a submit_otp
        // intent shows the OTP box at once instead of waiting for the
        // first status poll to discover it.
        // v272: DuoSend is checkout-based — the create response carries
        // checkout_url (see class doc) and the customer must be
        // redirected there to pay. It was dropped here, so the frontend
        // sat on "Check your phone" forever and no prompt arrived.
        // Pass it through (exact URL, never rewritten); the frontend
        // redirects and resume-polls on return. No URL = direct prompt,
        // existing wait+poll unchanged.
        var checkoutUrl = extractCheckoutUrl(created);
        out.put("status", checkoutUrl != null ? "checkout_required"
                : requiresOtp(created) ? "requires_otp" : "PENDING");
        if (checkoutUrl != null) {
            out.put("checkoutUrl", checkoutUrl);
            out.put("checkout_url", checkoutUrl);
            log.info("[DuoSend][init] checkout redirect — ref='{}' intentId='{}'", reference, intentId);
        }
        if (created.get("next_action") != null) out.put("next_action", created.get("next_action"));
        out.put("amount", amount);
        out.put("fee", fee);
        out.put("total", total);
        if (accountName != null) out.put("accountName", accountName);
        if (network != null) out.put("network", network);
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    // ─── Background verifier ────────────────────────────────────────────────
    // Once init returns PENDING the intent is
    // registered here; every 0.5s the verifier asks DuoSend itself and
    // credits on succeeded (same idempotent creditFromVerified the poll +
    // webhook use — a duplicate 409 is swallowed, so it can never
    // double-credit). Failed drops out, still-pending stays until the
    // 5-minute cap (same window as the frontend poll), then drops.
    // In-memory only: a restart loses the pending list, and those intents
    // fall back to the webhook + frontend poll. Never throws.
    private record PendingIntent(UUID userId, String intentId, String clientSecret, Instant createdAt) {}

    private static final ConcurrentHashMap<String, PendingIntent> PENDING = new ConcurrentHashMap<>();

    @Scheduled(fixedDelay = 500)
    public void verifyPendingIntents() {
        if (PENDING.isEmpty()) return;
        var now = Instant.now();
        for (var entry : PENDING.entrySet()) {
            var ref = entry.getKey();
            var pc = entry.getValue();
            if (Duration.between(pc.createdAt(), now).toMinutes() >= 5) {
                PENDING.remove(ref);
                log.info("[DuoSend][verify-bg] Giving up on ref='{}' after 5 min (still pending)", ref);
                continue;
            }
            try {
                var retrieved = duoSendRetrieve(pc.intentId(), secretKeyForUserId(pc.userId()));
                var result = verifyResult(retrieved, ref);
                var status = String.valueOf(result.get("status"));
                if ("success".equals(status)) {
                    boolean credited;
                    try {
                        credited = creditFromVerified(pc.userId(), ref, retrieved);
                    } catch (ApiException ce) {
                        log.error("[DuoSend][verify-bg] credit FAILED for ref='{}' — {} — retrying until the 5-min cap", ref, ce.getMessage());
                        continue;
                    }
                    PENDING.remove(ref);
                    log.info("[DuoSend][verify-bg] ref='{}' {} in background", ref, credited ? "credited" : "already credited");
                } else if ("failed".equals(status)) {
                    PENDING.remove(ref);
                    log.info("[DuoSend][verify-bg] ref='{}' failed — dropping", ref);
                }
            } catch (Exception e) {
                log.warn("[DuoSend][verify-bg] ref='{}' check failed — {} — retrying", ref, e.getMessage());
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Step 2 — Status poll (frontend, 0.25s, up to 5 min)
    // GET /api/wallet/deposit/duosend/status?ref=DEP_...&intentId=pi_...
    // ═══════════════════════════════════════════════════════════════════════════
    @GetMapping("/api/wallet/deposit/duosend/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @RequestParam("ref") String ref,
            @RequestParam(value = "intentId", required = false) String intentId) {

        if (ref == null || ref.isBlank()) {
            throw ApiException.badRequest("ref is required.");
        }
        assertReferenceBelongsTo(user, ref);
        log.info("[DuoSend][status] userId='{}' ref='{}' intentId='{}'", user.getId(), ref, intentId);

        // v254: DB short-circuit — this ref already has a DEPOSIT row, so the
        // wallet is credited and no provider retrieve (and no gateway-key
        // resolution / AES decrypt) is needed. The amount is our own credited
        // amount, in the same major units this endpoint normally returns, so
        // the frontend sees exactly what the normal already-credited path
        // returns. Same semantics as the credit-path idempotency check.
        var alreadyCredited = walletService.creditedDepositAmount(ref);
        if (alreadyCredited.isPresent()) {
            log.info("[DuoSend][status] SHORT-CIRCUIT — ref='{}' already credited, no provider retrieve", ref);
            var out = new LinkedHashMap<String, Object>();
            out.put("credited", false);
            out.put("status", "success");
            out.put("message", "Payment was already processed.");
            out.put("amount", alreadyCredited.get());
            return ResponseEntity.ok(ApiResponse.ok(out));
        }

        // The intent id comes from the frontend (init returned it); fall
        // back to the background-verifier map when the frontend has none
        // (e.g. an older client that only kept the reference).
        String iid = intentId;
        if ((iid == null || iid.isBlank()) && PENDING.get(ref) != null) {
            iid = PENDING.get(ref).intentId();
        }
        if (iid == null || iid.isBlank()) {
            throw ApiException.badRequest("intentId is required.");
        }

        Map<String, Object> retrieved;
        try {
            retrieved = duoSendRetrieve(iid, secretKeyFor(user));
        } catch (ApiException e) {
            // A freshly created intent may not be visible to retrieve yet
            // (404 "not found"). Treat it as PENDING so the frontend poll
            // keeps waiting instead of 400ing on every attempt.
            if (e.getStatus() == HttpStatus.BAD_REQUEST
                    && e.getMessage() != null
                    && e.getMessage().toLowerCase().contains("not found")) {
                log.info("[DuoSend][status] retrieve 404 for intentId='{}' — treating as PENDING", iid);
                var out = new LinkedHashMap<String, Object>();
                out.put("credited", false);
                out.put("status", "pending");
                out.put("message", "Payment is still pending.");
                return ResponseEntity.ok(ApiResponse.ok(out));
            }
            throw e;
        }
        // The intent must be ours: its reference has to match the ref the
        // user asked about, so one user can't inspect another's intent.
        var intentRef = extractIntentReference(retrieved);
        if (intentRef != null && !intentRef.equals(ref)) {
            throw ApiException.badRequest("Unknown reference.");
        }
        var result = verifyResult(retrieved, ref);
        var status = String.valueOf(result.get("status"));

        boolean credited = false;
        if ("success".equals(status)) {
            credited = creditFromVerified(user.getId(), ref, retrieved);
        }

        log.info("[DuoSend][status] DONE — ref='{}' status='{}' credited={}", ref, status, credited);
        var out = new LinkedHashMap<String, Object>();
        out.put("credited", credited);
        out.put("status", status);
        // v271: a failed poll carries the provider's own reason when it
        // gave one — the generic line hid why no prompt/approval worked.
        var failReason = "failed".equals(status) ? extractFailureReason(retrieved) : null;
        out.put("message", "success".equals(status)
                ? (credited ? "Payment verified. Your wallet has been credited."
                            : "Payment was already processed.")
                : "failed".equals(status)
                        ? (failReason != null ? failReason
                                : "Payment failed or was cancelled. No money left your account.")
                        : "requires_otp".equals(status)
                                ? "Enter the OTP sent to your phone to approve this payment."
                                : "Payment is still pending.");
        var amt = extractIntentAmountGhs(retrieved);
        if (amt != null) out.put("amount", amt);
        // v272: surface the checkout URL on poll too, so a returning
        // customer who has not finished checkout can reopen it.
        var pollCheckoutUrl = extractCheckoutUrl(retrieved);
        if (pollCheckoutUrl != null && !"success".equals(status) && !"failed".equals(status)) {
            out.put("checkoutUrl", pollCheckoutUrl);
            out.put("checkout_url", pollCheckoutUrl);
        }
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Step 2b — OTP validation (only when the intent's next_action.type is
    // submit_otp). POST /api/wallet/deposit/duosend/validate
    // Body: { "intentId": "pi_...", "otp": "123456" } — "ref": "DEP_..."
    // is optional; when supplied the intent must belong to the caller.
    // A wrong code returns 402 otp_invalid from DuoSend.
    // ═══════════════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/duosend/validate")
    public ResponseEntity<ApiResponse<Map<String, Object>>> validate(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        var ref = req == null || req.get("ref") == null ? "" : String.valueOf(req.get("ref")).trim();
        var intentId = req == null || req.get("intentId") == null ? "" : String.valueOf(req.get("intentId")).trim();
        var otp = req == null || req.get("otp") == null ? "" : String.valueOf(req.get("otp")).trim();
        if (intentId.isBlank()) throw ApiException.badRequest("intentId is required.");
        if (otp.isBlank()) throw ApiException.badRequest("Enter the OTP code.");
        if (!ref.isBlank()) assertReferenceBelongsTo(user, ref);
        log.info("[DuoSend][validate] userId='{}' ref='{}' intentId='{}'", user.getId(), ref, intentId);

        var body = Map.of("otp", otp);
        Map<String, Object> result;
        try {
            result = callDuoSend(HttpMethod.POST, "/payment_intents/" + intentId + "/validate",
                    body, true, "validate-otp", secretKeyFor(user), null);
        } catch (ApiException e) {
            // DuoSend answers a wrong code with 402 otp_invalid.
            if (e.getStatus() == HttpStatus.PAYMENT_REQUIRED) {
                throw ApiException.badRequest("Wrong OTP code. Check the code and try again.");
            }
            throw e;
        }
        var out = new LinkedHashMap<String, Object>();
        if (!ref.isBlank()) out.put("reference", ref);
        out.put("intentId", intentId);
        out.put("status", String.valueOf(result.get("status") != null ? result.get("status") : "pending"));
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // WEBHOOK — POST /api/webhooks/duosend   (covered by POST /api/webhooks/** permitAll)
    // Header: X-DuoSend-Signature: t=<unix>,v1=HMAC-SHA256(secret, t + '.' + raw body)
    // Timestamps older than 300s are rejected. Events:
    // payment_intent.succeeded / .failed / .processing. Data: {intent_id,
    // amount, currency, reference, status}. Delivery is at-least-once, so
    // events are deduped by event id. Nothing is credited until the
    // signature passes AND the server-to-server retrieve below says
    // succeeded with a matching amount.
    // ═══════════════════════════════════════════════════════════════════════════
    private static final ConcurrentHashMap<String, Instant> SEEN_WEBHOOK_EVENTS = new ConcurrentHashMap<>();

    @PostMapping("/api/webhooks/duosend")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "X-DuoSend-Signature", required = false) String signature,
            HttpServletRequest request) {

        log.info("[DuoSend][Webhook] HIT — remote='{}'", request.getRemoteAddr());

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("[DuoSend][Webhook] Failed to read body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        if (signature == null || signature.isBlank()) {
            log.warn("[DuoSend][Webhook] REJECTED — missing X-DuoSend-Signature");
            return ResponseEntity.status(400).body("Missing signature");
        }

        // Resolve the signing secret for this payment: the reference tells
        // us whose branch it belongs to, so a branch that set its own
        // DuoSend keys verifies with that webhook secret; everyone else
        // uses the platform secret, then the env secret. When the
        // reference cannot be read from the payload, fall back to the env
        // secret.
        UUID refUserId = null;
        String refFromPayload = null;
        String intentIdFromPayload = null;
        String eventIdFromPayload = null;
        String eventTypeFromPayload = "";
        BigDecimal eventAmountFromPayload = null;
        try {
            @SuppressWarnings("unchecked")
            var peek = (Map<String, Object>) objectMapper
                    .readValue(new String(rawBody, StandardCharsets.UTF_8), Map.class);
            refFromPayload = extractReference(peek);
            intentIdFromPayload = extractIntentId(peek);
            eventIdFromPayload = extractEventId(peek);
            if (peek.get("type") != null) eventTypeFromPayload = String.valueOf(peek.get("type"));
            else if (peek.get("event") != null) eventTypeFromPayload = String.valueOf(peek.get("event"));
            eventAmountFromPayload = extractEventAmountGhs(peek);
            if (refFromPayload != null) {
                refUserId = parseUserIdFromReference(refFromPayload);
            }
        } catch (Exception ignored) { }
        var key = refUserId != null ? webhookSecretForUserId(refUserId) : webhookSecret;

        if (!verifySignature(rawBody, signature.trim(), key)) {
            log.warn("[DuoSend][Webhook] REJECTED — HMAC mismatch or stale timestamp (wrong webhook secret?)");
            return ResponseEntity.status(400).body("Invalid signature");
        }

        // At-least-once delivery: a redelivered event id is answered 200
        // without re-processing. The credit below is idempotent too
        // (duplicate ref 409 swallowed), so this is belt-and-braces.
        if (eventIdFromPayload != null && !eventIdFromPayload.isBlank()) {
            var prev = SEEN_WEBHOOK_EVENTS.putIfAbsent(eventIdFromPayload, Instant.now());
            if (prev != null) {
                log.info("[DuoSend][Webhook] Duplicate event id='{}' — ignoring", eventIdFromPayload);
                return ResponseEntity.ok("Duplicate");
            }
            if (SEEN_WEBHOOK_EVENTS.size() > 10000) {
                var cutoff = Instant.now().minus(Duration.ofHours(24));
                SEEN_WEBHOOK_EVENTS.entrySet().removeIf(e -> e.getValue().isBefore(cutoff));
            }
        }

        try {
            @SuppressWarnings("unchecked")
            var event = (Map<String, Object>) objectMapper
                    .readValue(new String(rawBody, StandardCharsets.UTF_8), Map.class);

            var eventType = eventTypeFromPayload;
            if (eventType.isBlank()) {
                eventType = event.get("type") != null ? String.valueOf(event.get("type"))
                        : (event.get("event") != null ? String.valueOf(event.get("event")) : "");
            }
            var isSuccess = eventType.toLowerCase().contains("succeed")
                    || eventType.toLowerCase().contains("success")
                    || eventType.toLowerCase().contains("completed");
            if (!isSuccess) {
                log.info("[DuoSend][Webhook] Ignored event='{}'", eventType);
                return ResponseEntity.ok("Ignored");
            }

            var ref = refFromPayload != null ? refFromPayload : extractReference(event);
            var intentId = intentIdFromPayload != null ? intentIdFromPayload : extractIntentId(event);
            if (intentId == null || intentId.isBlank()) {
                log.error("[DuoSend][Webhook] success event without an intent id");
                return ResponseEntity.status(400).body("Missing intent id");
            }
            if (ref == null || ref.isBlank()) {
                log.error("[DuoSend][Webhook] success event without a reference");
                return ResponseEntity.status(400).body("Missing reference");
            }

            var userId = parseUserIdFromReference(ref);
            if (userId == null) {
                log.error("[DuoSend][Webhook] UNRESOLVABLE userId from ref='{}'", ref);
                return ResponseEntity.ok("OK-NO-USER");
            }

            // Never credit from the webhook body — confirm with DuoSend server-to-server.
            var retrieved = duoSendRetrieve(intentId, secretKeyForUserId(userId));
            var result = verifyResult(retrieved, ref);
            var status = String.valueOf(result.get("status"));
            if (!"success".equals(status)) {
                log.warn("[DuoSend][Webhook] Retrieve says status='{}' for ref='{}' — NOT crediting", status, ref);
                return ResponseEntity.ok("OK-NOT-SUCCESS");
            }

            // Amount check: when the webhook carried an amount it must
            // match what retrieve returns, otherwise do not credit.
            var retrievedAmount = extractIntentAmountGhs(retrieved);
            if (eventAmountFromPayload != null && retrievedAmount != null
                    && eventAmountFromPayload.compareTo(retrievedAmount) != 0) {
                log.error("[DuoSend][Webhook] Amount mismatch for ref='{}' — webhook={} retrieved={} — NOT crediting",
                        ref, eventAmountFromPayload, retrievedAmount);
                return ResponseEntity.ok("OK-AMOUNT-MISMATCH");
            }

            creditFromVerified(userId, ref, retrieved);

        } catch (ApiException e) {
            log.error("[DuoSend][Webhook] ApiException — {}", e.getMessage(), e);
            return ResponseEntity.status(400).body("Bad request: " + e.getMessage());
        } catch (Exception e) {
            log.error("[DuoSend][Webhook] Unexpected error: {}", e.getMessage(), e);
            return ResponseEntity.status(500).body("Processing error");
        }

        log.info("[DuoSend][Webhook] COMPLETE — 200 OK");
        return ResponseEntity.ok("OK");
    }

    // ─── Diagnostics + key reveal ───────────────────────────────────────────
    // Diagnostics: what key is actually in effect (source + last4 only,
    // NEVER the value), whether this server can reach the DuoSend API
    // right now, whether the key is accepted (GET /v1/account — 401 = bad
    // key, 200 = key good, no money moves), and the last init failure on
    // this instance. Super-admin only, own branch.
    @GetMapping("/api/super-admin/gateway/duosend/diagnostics")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can run DuoSend diagnostics for their branch.");
        var out = new LinkedHashMap<String, Object>();
        var keyStatus = gatewayService.duoSendKeyStatus(actor.getId());
        var platformStatus = gatewayService.platformDuoSendKeyStatus();
        out.put("key", keyStatus);
        out.put("health", probeHealth());
        var account = probeAccount(actor);
        out.put("account", account);
        out.put("lastInitFailure", LAST_INIT_FAILURE.get());
        // v271: the SA tab renders keySource/keyLast4/
        // webhookSecretSource/webhookSecretLast4/baseUrl/verify — none
        // were ever sent, so Test connection always showed a blank key
        // and "unknown" check exactly when it was needed. Source follows
        // the real resolution: branch -> platform DB -> env.
        boolean branchKey = Boolean.TRUE.equals(keyStatus.get("secretKeySet"));
        boolean platformKey = Boolean.TRUE.equals(platformStatus.get("secretKeySet"));
        boolean envKey = Boolean.TRUE.equals(platformStatus.get("envSecretSet"));
        out.put("keySource", branchKey ? "branch" : platformKey ? "platform"
                : envKey ? "env" : "none");
        out.put("keyLast4", branchKey ? keyStatus.get("secretKeyLast4")
                : platformKey ? platformStatus.get("secretKeyLast4") : null);
        boolean branchWh = Boolean.TRUE.equals(keyStatus.get("webhookSecretSet"));
        boolean platformWh = Boolean.TRUE.equals(platformStatus.get("webhookSecretSet"));
        boolean envWh = Boolean.TRUE.equals(platformStatus.get("envWebhookSecretSet"));
        out.put("webhookSecretSource", branchWh ? "branch" : platformWh ? "platform"
                : envWh ? "env" : "none");
        out.put("webhookSecretLast4", branchWh ? keyStatus.get("webhookSecretLast4")
                : platformWh ? platformStatus.get("webhookSecretLast4") : null);
        out.put("baseUrl", baseUrl);
        out.put("verify", account);
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    @GetMapping("/api/super-admin/gateway/duosend-keys/reveal")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> revealKeys(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can view their branch DuoSend keys.");
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.revealDuoSendKeys(actor)));
    }

    private Map<String, Object> probeHealth() {
        var out = new LinkedHashMap<String, Object>();
        long start = System.currentTimeMillis();
        try {
            var res = webClientBuilder.build().get().uri(baseUrl + "/version")
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange().timeout(Duration.ofSeconds(5)).block();
            int status = res != null ? res.statusCode().value() : 0;
            String body = "";
            if (res != null) {
                try { body = res.bodyToMono(String.class).defaultIfEmpty("").block(); } catch (Exception ignored) { }
            }
            out.put("reachable", true);
            out.put("status", status);
            out.put("ms", System.currentTimeMillis() - start);
            out.put("error", null);
            out.put("version", body != null && body.length() < 200 ? body : null);
        } catch (Exception e) {
            log.warn("[DuoSend][diagnostics] health probe failed — {}", e.getMessage());
            out.put("reachable", false);
            out.put("status", null);
            out.put("ms", System.currentTimeMillis() - start);
            out.put("error", upstreamReason(e));
            out.put("version", null);
        }
        return out;
    }

    private Map<String, Object> probeAccount(User actor) {
        var out = new LinkedHashMap<String, Object>();
        var key = secretKeyFor(actor);
        if (key == null || key.isBlank()) {
            out.put("status", null);
            out.put("verdict", "no key configured");
            out.put("message", null);
            return out;
        }
        try {
            var res = webClientBuilder.build().get().uri(baseUrl + "/account")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange().timeout(Duration.ofSeconds(10)).block();
            int status = res != null ? res.statusCode().value() : 0;
            String body = "";
            if (res != null) {
                try { body = res.bodyToMono(String.class).defaultIfEmpty("").block(); } catch (Exception ignored) { }
            }
            out.put("status", status);
            if (status == 401) { out.put("verdict", "key rejected"); out.put("message", extractErrorMessage(body)); }
            else if (status == 200) {
                out.put("verdict", "key accepted");
                String mode = null;
                try {
                    @SuppressWarnings("unchecked")
                    var parsed = (Map<String, Object>) objectMapper.readValue(body, Map.class);
                    if (parsed.get("mode") != null) mode = String.valueOf(parsed.get("mode"));
                    if (parsed.get("merchant_id") != null) out.put("merchantId", String.valueOf(parsed.get("merchant_id")));
                } catch (Exception ignored) { }
                out.put("message", mode != null ? ("Key works — mode: " + mode) : "Key works.");
            }
            else { out.put("verdict", "upstream HTTP " + status); out.put("message", extractErrorMessage(body)); }
        } catch (Exception e) {
            log.warn("[DuoSend][diagnostics] account probe failed — {}", e.getMessage());
            out.put("status", null);
            out.put("verdict", "unreachable");
            out.put("message", upstreamReason(e));
        }
        return out;
    }

    // ─── DuoSend key resolution ─────────────────────────────────────────────
    // A super admin can set their OWN DuoSend secret key + webhook secret
    // for their branch (GatewayService.setDuoSendKeys). When set, deposits
    // from users on that branch run on the super admin's DuoSend account;
    // otherwise the platform keys (owner-set, else env) are used.
    private String secretKeyFor(User user) {
        if (user != null) {
            try {
                var saId = gatewayService.resolveBranchSuperAdmin(user);
                if (saId.isPresent()) {
                    var branch = gatewayService.branchDuoSendSecretKey(saId.get());
                    if (branch.isPresent()) return branch.get();
                }
            } catch (Exception e) {
                log.warn("DuoSend key resolution fell back to platform key: {}", e.getMessage());
            }
        }
        var platform = gatewayService.platformDuoSendSecretKey();
        if (platform.isPresent()) return platform.get();
        return secretKey;
    }

    private String secretKeyForUserId(UUID userId) {
        try {
            var saId = gatewayService.resolveBranchSuperAdminId(userId);
            if (saId.isPresent()) {
                var branch = gatewayService.branchDuoSendSecretKey(saId.get());
                if (branch.isPresent()) return branch.get();
            }
        } catch (Exception e) {
            log.warn("DuoSend webhook key resolution fell back to platform key: {}", e.getMessage());
        }
        var platform = gatewayService.platformDuoSendSecretKey();
        if (platform.isPresent()) return platform.get();
        return secretKey;
    }

    private String webhookSecretForUserId(UUID userId) {
        try {
            var saId = gatewayService.resolveBranchSuperAdminId(userId);
            if (saId.isPresent()) {
                var branch = gatewayService.branchDuoSendWebhookSecret(saId.get());
                if (branch.isPresent()) return branch.get();
            }
        } catch (Exception e) {
            log.warn("DuoSend webhook secret resolution fell back to platform secret: {}", e.getMessage());
        }
        var platform = gatewayService.platformDuoSendWebhookSecret();
        if (platform.isPresent()) return platform.get();
        return webhookSecret;
    }

    // ─── Wallet crediting ─────────────────────────────────────────────────────

    /**
     * v272: hosted-checkout URL from a create/retrieve response.
     * Evidenced shape is top-level checkout_url (class doc); the
     * camelCase and next_action-nested variants are handled
     * defensively. Only http(s) URLs pass — anything else is ignored
     * and the direct-prompt flow runs instead.
     */
    static String extractCheckoutUrl(Map<String, Object> response) {
        if (response == null) return null;
        Object direct = response.get("checkout_url");
        if (direct == null) direct = response.get("checkoutUrl");
        if (direct == null && response.get("data") instanceof Map<?, ?> dm) {
            direct = dm.get("checkout_url");
            if (direct == null) direct = dm.get("checkoutUrl");
        }
        if (direct == null && response.get("next_action") instanceof Map<?, ?> na) {
            direct = na.get("checkout_url");
            if (direct == null) direct = na.get("redirect_url");
            if (direct == null) direct = na.get("url");
        }
        if (direct == null) return null;
        String url = String.valueOf(direct).trim();
        return (url.startsWith("https://") || url.startsWith("http://")) ? url : null;
    }

    /**
     * Normalises a DuoSend retrieve response to our own status shape.
     * Retrieve data: { id, status, amount (minor), currency }.
     * Statuses: requires_action, processing, succeeded, failed, unknown.
     * "succeeded" is the only success. "failed" is a terminal failure.
     * next_action.type "submit_otp" means the customer must enter an OTP.
     * "unknown" is pending — NEVER re-charge, NEVER default to success.
     * Anything unrecognised stays pending — never defaults to success.
     */
    private Map<String, Object> verifyResult(Map<String, Object> response, String ref) {
        var raw = response.get("status") != null ? String.valueOf(response.get("status")) : null;
        if (raw == null && response.get("data") instanceof Map<?, ?> dm) {
            raw = ((Map<String, Object>) dm).get("status") != null
                    ? String.valueOf(((Map<String, Object>) dm).get("status")) : null;
        }
        String status;
        if ("succeeded".equalsIgnoreCase(raw) || "success".equalsIgnoreCase(raw) || "SUCCESS".equalsIgnoreCase(raw)) {
            status = "success";
        } else if ("failed".equalsIgnoreCase(raw) || "FAILED".equalsIgnoreCase(raw)
                || "canceled".equalsIgnoreCase(raw) || "cancelled".equalsIgnoreCase(raw)) {
            status = "failed";
        } else if (requiresOtp(response)) {
            status = "requires_otp";
        } else {
            status = "pending";
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("reference", ref);
        out.put("status", status);
        return out;
    }

    @SuppressWarnings("unchecked")
    private boolean requiresOtp(Map<String, Object> response) {
        Object na = response.get("next_action");
        if (na == null && response.get("data") instanceof Map<?, ?> dm) {
            na = ((Map<String, Object>) dm).get("next_action");
        }
        if (na instanceof Map<?, ?> nam) {
            var t = ((Map<String, Object>) nam).get("type");
            return t != null && "submit_otp".equalsIgnoreCase(String.valueOf(t));
        }
        return false;
    }

    private boolean creditFromVerified(UUID userId, String ref, Map<String, Object> retrieved) {
        var amount = extractIntentAmountGhs(retrieved);
        if (amount == null) {
            log.error("[DuoSend][credit] Retrieve response missing amount ref='{}'", ref);
            throw ApiException.badRequest("Invalid retrieve response from DuoSend.");
        }
        if (amount.signum() <= 0) {
            log.error("[DuoSend][credit] Non-positive amount={} ref='{}'", amount, ref);
            return false;
        }

        // Full requested amount is credited; the customer paid the 2%
        // fee on top, so the fee never comes out of the wallet.
        return handleDeposit(userId, ref, amount);
    }

    private boolean handleDeposit(UUID userId, String ref, BigDecimal amount) {
        log.info("[DuoSend][handleDeposit] START — userId='{}' amountGHS={} ref='{}'", userId, amount, ref);

        try {
            walletService.credit(userId, amount, TxKind.DEPOSIT, ref,
                    Map.of("provider", "duosend", "channel", "mobile_money", "reference", ref));
            log.info("[DuoSend][handleDeposit] CREDITED GHS {} — userId='{}' ref='{}'", amount, userId, ref);

        } catch (ApiException ex) {
            if (ex.getStatus().value() == 409) {
                log.info("[DuoSend][handleDeposit] Duplicate ref='{}' — already credited, skipping", ref);
                return false;
            }
            log.error("[DuoSend][handleDeposit] credit FAILED — userId='{}' ref='{}' — {}",
                    userId, ref, ex.getMessage(), ex);
            throw ex;
        }

        try {
            referralService.attributeCommission(userId, amount);
        } catch (Exception ex) {
            // Commission failure must NEVER roll back the deposit
            log.error("[DuoSend][handleDeposit] Commission FAILED (non-blocking) — userId='{}' — {}",
                    userId, ex.getMessage(), ex);
        }
        return true;
    }

    // ─── DuoSend API calls ────────────────────────────────────────────────────

    private Map<String, Object> duoSendRetrieve(String intentId, String key) {
        if (intentId == null || intentId.isBlank())
            throw ApiException.badRequest("Invalid intent id.");
        return callDuoSend(HttpMethod.GET, "/payment_intents/" + intentId, null, true, "retrieve", key, null);
    }

    private static class UpstreamException extends RuntimeException {
        final int status;
        final String body;
        UpstreamException(int status, String body) {
            super("DuoSend returned " + status + ": " + body);
            this.status = status;
            this.body = body;
        }
    }

    /** Bearer-auth call (server-to-server). Idempotency-Key only on POSTs that pass one. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> callDuoSend(HttpMethod method, String path, Object body,
                                            boolean auth, String tag, String key, String idempotencyKey) {
        if (auth && (key == null || key.isBlank())) {
            throw ApiException.badRequest("DuoSend is not set up for this branch yet — save your DuoSend secret key in the Gateways tab, or ask the platform owner to set the platform key.");
        }
        var spec = webClientBuilder.build()
                .method(method)
                .uri(baseUrl + path)
                .accept(MediaType.APPLICATION_JSON);

        if (auth) spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + key);
        if (idempotencyKey != null && !idempotencyKey.isBlank())
            spec = spec.header("Idempotency-Key", idempotencyKey);
        var withBody = body != null
                ? spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                : spec;

        var mono = withBody.retrieve()
                .onStatus(s -> s.isError(), r -> r.bodyToMono(String.class).defaultIfEmpty("")
                        .map(b -> {
                            log.error("[DuoSend][{}] HTTP error — path='{}' status={} body='{}'",
                                    tag, path, r.statusCode().value(), b);
                            return (Throwable) new UpstreamException(r.statusCode().value(), b);
                        }))
                .bodyToMono(Map.class)
                .timeout("retrieve".equals(tag) ? VERIFY_TIMEOUT : TIMEOUT);

        // Retry only idempotent GETs, and only on network/timeout/5xx. Never retry POSTs.
        if (method == HttpMethod.GET) {
            int maxRetries = "retrieve".equals(tag) ? 1 : 2; // v254: retrieve gets max 1 retry (was 0)
            mono = mono.retryWhen(Retry.backoff(maxRetries, Duration.ofMillis(300))
                    .filter(ex -> ex instanceof TimeoutException
                            || ex instanceof WebClientRequestException
                            || (ex instanceof UpstreamException u && u.status == 429)
                            || (ex instanceof UpstreamException u && u.status >= 500))
                    .onRetryExhaustedThrow((s, sig) -> sig.failure()));
        }

        Map<String, Object> result;
        try {
            result = (Map<String, Object>) mono.block();
        } catch (UpstreamException e) {
            if (e.status == 402) {
                // DuoSend answers a wrong OTP with 402 otp_invalid.
                throw new ApiException(extractErrorMessage(e.body), HttpStatus.PAYMENT_REQUIRED);
            }
            if (e.status == 429) {
                // 429 payment_in_progress: a prompt for this number is
                // already live. Preserve the status (and the provider's
                // named error) so the caller can reattach instead of
                // starting a second payment.
                throw new ApiException(extractErrorMessage(e.body), HttpStatus.TOO_MANY_REQUESTS);
            }
            if (e.status >= 400 && e.status < 500) throw ApiException.badRequest(extractErrorMessage(e.body));
            var detail = extractErrorMessage(e.body);
            throw new ApiException("DuoSend is currently unavailable (upstream HTTP " + e.status
                    + (detail == null || detail.isBlank() ? "" : ": " + detail) + "). Please try again.", HttpStatus.BAD_GATEWAY);
        } catch (Exception e) {
            log.error("[DuoSend][{}] call failed — {}", tag, e.getMessage(), e);
            throw upstreamUnavailable(e);
        }

        if (result == null) throw new ApiException("DuoSend returned an empty response. Please try again.", HttpStatus.BAD_GATEWAY);
        return result;
    }

    /**
     * v271: the provider's own failure reason from an intent body, as
     * "code: message" when both exist (same shape as extractErrorMessage
     * for HTTP errors). Looks at error{ code, message }, failure_reason,
     * failure_message, message, detail — top level and under data.
     * Null when the provider gave no reason.
     */
    @SuppressWarnings("unchecked")
    private String extractFailureReason(Map<String, Object> body) {
        if (body == null) return null;
        var scopes = new java.util.ArrayList<Map<String, Object>>();
        scopes.add(body);
        if (body.get("data") instanceof Map<?, ?> dm) scopes.add((Map<String, Object>) dm);
        for (var scope : scopes) {
            if (scope.get("error") instanceof Map<?, ?> em) {
                var emMap = (Map<String, Object>) em;
                var m = emMap.get("message");
                var code = emMap.get("code");
                if (m != null && code != null) return code + ": " + m;
                if (m != null && !String.valueOf(m).isBlank()) return String.valueOf(m);
                if (code != null && !String.valueOf(code).isBlank()) return String.valueOf(code);
            }
            if (scope.get("error") instanceof String es && !es.isBlank()) return es;
            for (var k : new String[]{"failure_reason", "failure_message", "message", "detail"}) {
                var v = scope.get(k);
                if (v != null && !String.valueOf(v).isBlank()) return String.valueOf(v);
            }
        }
        return null;
    }

    /** DuoSend errors look like { "error": { "code": "...", "message": "..." } }.
     *  The code is kept in the returned message ("code: message") so a
     *  failure names itself in the frontend error and in the SA
     *  diagnostics — the message alone is often vague. */
    @SuppressWarnings("unchecked")
    private String extractErrorMessage(String rawBody) {
        try {
            var parsed = (Map<String, Object>) objectMapper.readValue(rawBody, Map.class);
            if (parsed.get("error") instanceof Map<?, ?> em) {
                var emMap = (Map<String, Object>) em;
                var m = emMap.get("message");
                var code = emMap.get("code");
                if (m != null && code != null) return code + ": " + m;
                if (m != null) return m.toString();
                if (code != null) return code.toString();
            }
            if (parsed.get("error") instanceof String es && !es.isBlank()) return es;
            if (parsed.get("message") != null) return parsed.get("message").toString();
            if (parsed.get("detail") != null) return parsed.get("detail").toString();
        } catch (Exception ignored) { }
        if (rawBody != null && !rawBody.isBlank() && rawBody.length() < 200) return rawBody.trim();
        return "Payment request was rejected.";
    }

    // ─── Response-shape helpers (defensive) ───────────────────────────────────

    /** The intent's amount is in minor units (pesewas) — convert to GHS. */
    @SuppressWarnings("unchecked")
    private BigDecimal extractIntentAmountGhs(Map<String, Object> response) {
        Object raw = response.get("amount");
        if (raw == null && response.get("data") instanceof Map<?, ?> dm) {
            raw = ((Map<String, Object>) dm).get("amount");
        }
        if (raw == null) return null;
        try {
            return new BigDecimal(String.valueOf(raw))
                    .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        } catch (Exception e) {
            return null;
        }
    }

    /** The webhook event's amount (data.amount, minor units) — convert to GHS. Null when absent. */
    @SuppressWarnings("unchecked")
    private BigDecimal extractEventAmountGhs(Map<String, Object> payload) {
        if (payload == null) return null;
        Object raw = null;
        if (payload.get("data") instanceof Map<?, ?> dm) {
            raw = ((Map<String, Object>) dm).get("amount");
        }
        if (raw == null) raw = payload.get("amount");
        if (raw == null) return null;
        try {
            return new BigDecimal(String.valueOf(raw))
                    .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        } catch (Exception e) {
            return null;
        }
    }

    /** Our DEP_ reference, as stored on the DuoSend intent. */
    @SuppressWarnings("unchecked")
    private String extractIntentReference(Map<String, Object> response) {
        Object ref = response.get("reference");
        if (ref == null && response.get("data") instanceof Map<?, ?> dm) {
            ref = ((Map<String, Object>) dm).get("reference");
        }
        if (ref == null && response.get("metadata") instanceof Map<?, ?> mm) {
            ref = ((Map<String, Object>) mm).get("reference");
        }
        return ref != null ? String.valueOf(ref) : null;
    }

    // ─── Reference helpers ──────────────────────────────────────────────────

    private String buildReference(UUID userId) {
        var rand = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return "DEP_" + userId.toString().replace("-", "") + "_" + rand;
    }

    private UUID parseUserIdFromReference(String ref) {
        Matcher m = REF_PATTERN.matcher(ref);
        if (!m.matches()) return null;
        var h = m.group(1);
        try {
            return UUID.fromString(h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16)
                    + "-" + h.substring(16, 20) + "-" + h.substring(20));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void assertReferenceBelongsTo(User user, String reference) {
        var owner = parseUserIdFromReference(reference);
        if (owner == null || !owner.equals(user.getId()))
            throw ApiException.badRequest("Unknown reference.");
    }

    /**
     * Finds our DEP_ reference in a DuoSend webhook payload. Data:
     * {intent_id, amount, currency, reference, status} — so look at
     * data.reference first, then data.object.reference,
     * data.metadata.reference, then top-level reference.
     */
    @SuppressWarnings("unchecked")
    private String extractReference(Map<String, Object> payload) {
        if (payload == null) return null;
        if (payload.get("data") instanceof Map<?, ?> dm) {
            var data = (Map<String, Object>) dm;
            if (data.get("reference") != null && !data.get("reference").toString().isBlank())
                return data.get("reference").toString().trim();
            if (data.get("object") instanceof Map<?, ?> om) {
                var obj = (Map<String, Object>) om;
                if (obj.get("reference") != null && !obj.get("reference").toString().isBlank())
                    return obj.get("reference").toString().trim();
            }
            if (data.get("metadata") instanceof Map<?, ?> mm) {
                var meta = (Map<String, Object>) mm;
                if (meta.get("reference") != null && !meta.get("reference").toString().isBlank())
                    return meta.get("reference").toString().trim();
            }
        }
        if (payload.get("reference") != null && !payload.get("reference").toString().isBlank())
            return payload.get("reference").toString().trim();
        return null;
    }

    /**
     * Finds the DuoSend intent id (pi_...) in a webhook payload. Looks in
     * data.intent_id, data.id, data.payment_intent_id, data.object.id,
     * top-level id / intent_id. (data.id is checked AFTER data.intent_id:
     * in an event envelope data.id may be the event id, not the intent.)
     */
    @SuppressWarnings("unchecked")
    private String extractIntentId(Map<String, Object> payload) {
        if (payload == null) return null;
        if (payload.get("data") instanceof Map<?, ?> dm) {
            var data = (Map<String, Object>) dm;
            for (var k : new String[]{"intent_id", "payment_intent_id", "id"}) {
                if (data.get(k) != null && !data.get(k).toString().isBlank())
                    return data.get(k).toString().trim();
            }
            if (data.get("object") instanceof Map<?, ?> om) {
                var obj = (Map<String, Object>) om;
                if (obj.get("id") != null && !obj.get("id").toString().isBlank())
                    return obj.get("id").toString().trim();
            }
        }
        if (payload.get("intent_id") != null && !payload.get("intent_id").toString().isBlank())
            return payload.get("intent_id").toString().trim();
        return null;
    }

    /**
     * Finds the webhook event id for at-least-once dedup. The event id is
     * the envelope's top-level "id" (or "event_id"); data.id is NOT used
     * here — it may be the intent id, and deduping on it would swallow
     * distinct events for the same intent.
     */
    private String extractEventId(Map<String, Object> payload) {
        if (payload == null) return null;
        if (payload.get("id") != null && !payload.get("id").toString().isBlank())
            return payload.get("id").toString().trim();
        if (payload.get("event_id") != null && !payload.get("event_id").toString().isBlank())
            return payload.get("event_id").toString().trim();
        return null;
    }

    // ─── Validation helpers ─────────────────────────────────────────────────

    private BigDecimal extractValidAmount(Map<String, Object> req) {
        var raw = req.get("amount");
        if (raw == null) throw ApiException.badRequest("amount is required.");
        BigDecimal amount;
        try { amount = new BigDecimal(raw.toString()); }
        catch (NumberFormatException e) { throw ApiException.badRequest("amount must be a valid number."); }
        amount = amount.setScale(2, RoundingMode.HALF_UP);
        if (amount.compareTo(minDeposit) < 0)
            throw ApiException.badRequest("Minimum deposit is GHS " + minDeposit);
        return amount;
    }

    private String normalizeGhanaPhone(String raw) {
        var digits = raw.replaceAll("[\\s\\-]", "");
        if (digits.startsWith("+233"))                              digits = "0" + digits.substring(4);
        else if (digits.startsWith("233") && digits.length() == 12) digits = "0" + digits.substring(3);
        if (!digits.matches("^0\\d{9}$"))
            throw ApiException.badRequest("Invalid Ghana phone. Use 0XXXXXXXXX or +233XXXXXXXXX.");
        return digits;
    }

    private void warnIfUnknownPrefix(String phone) {
        var p = phone.substring(0, 3);
        if (!MTN_GH_PREFIXES.contains(p) && !ATL_GH_PREFIXES.contains(p) && !VOD_GH_PREFIXES.contains(p))
            log.warn("[DuoSend] phone prefix='{}' not in known Ghana MoMo ranges", p);
    }

    /** Maps a Ghana prefix to DuoSend's network enum; null = let DuoSend auto-detect. */
    private String networkForPrefix(String prefix) {
        if (MTN_GH_PREFIXES.contains(prefix)) return "MTN";
        if (VOD_GH_PREFIXES.contains(prefix)) return "TELECEL";
        if (ATL_GH_PREFIXES.contains(prefix)) return "AIRTELTIGO";
        return null;
    }

    /** Accepts MTN/TELECEL/AIRTELTIGO (and common aliases); null when unrecognised. */
    private String normalizeNetwork(String raw) {
        var v = raw.trim().toUpperCase();
        if (v.equals("MTN")) return "MTN";
        if (v.equals("TELECEL") || v.equals("VODAFONE") || v.equals("VOD")) return "TELECEL";
        if (v.equals("AIRTELTIGO") || v.equals("AIRTEL") || v.equals("TIGO") || v.equals("AT")) return "AIRTELTIGO";
        return null;
    }

    // ─── Signature ──────────────────────────────────────────────────────────

    /**
     * DuoSend webhook signature: header X-DuoSend-Signature is
     * "t=&lt;unix&gt;,v1=HMAC-SHA256(secret, t + '.' + raw body)".
     * Parses t and v1, rejects timestamps older than 300s, recomputes,
     * constant-time compares.
     */
    private boolean verifySignature(byte[] rawBody, String signature, String key) {
        if (key == null || key.isBlank()) return false;
        try {
            String t = null, v1 = null;
            for (var part : signature.split(",")) {
                var p = part.trim();
                if (p.startsWith("t=")) t = p.substring(2);
                else if (p.startsWith("v1=")) v1 = p.substring(3);
            }
            if (t == null || v1 == null) return false;
            long ts;
            try {
                ts = Long.parseLong(t.trim());
            } catch (NumberFormatException e) {
                return false;
            }
            long now = Instant.now().getEpochSecond();
            if (Math.abs(now - ts) > SIGNATURE_MAX_AGE_SECONDS) {
                log.warn("[DuoSend][verifySignature] REJECTED — stale timestamp t={} now={}", ts, now);
                return false;
            }
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            var payload = t + "." + new String(rawBody, StandardCharsets.UTF_8);
            var computed = HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
            return MessageDigest.isEqual(
                    computed.getBytes(StandardCharsets.UTF_8),
                    v1.toLowerCase().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.error("[DuoSend][verifySignature] HMAC error", e);
            return false;
        }
    }

    private String maskPhone(String phone) {
        if (phone == null || phone.length() < 7) return "***";
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 3);
    }
}
