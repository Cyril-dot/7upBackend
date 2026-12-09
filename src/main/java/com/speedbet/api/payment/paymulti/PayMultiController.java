package com.speedbet.api.payment.paymulti;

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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PayMultiGateway (https://paymultigateway.com/api/v1) deposit
 * integration — Ghana direct MoMo (GHS) + Nigeria bank transfer (NGN),
 * v252. One gateway, two countries, one secret key per branch (or the
 * platform key) — the key decides test vs live mode (sk_test_ /
 * sk_live_; live keys only work after business verification).
 *
 * Flow — Ghana (direct MoMo charge, no checkout page):
 *  1. POST /api/wallet/deposit/paymulti/init {amount, phone, network}
 *     -> POST /api/v1/payments {amount (minor units), currency: "GHS",
 *        payment_method: {type: "mobile_money", network:
 *        "mtn|telecel|airteltigo|gmoney", phone}, reference, customer,
 *        description: "Deposit", metadata, return_url} with an
 *        Idempotency-Key = our DEP_ reference. The prompt goes straight
 *        to the customer's phone; they approve with their MoMo PIN.
 *        201 {status: "processing", next_action: null} — or
 *        next_action {type: "otp"} when the wallet first wants an SMS
 *        code (see /otp below). The wallet name is checked by
 *        PayMultiGateway before any debit.
 *  2. Customer approves on the phone; PayMultiGateway POSTs
 *     payment.succeeded to /api/webhooks/paymulti, and the frontend
 *     polls GET /api/wallet/deposit/paymulti/status.
 *
 * Flow — Nigeria (bank transfer):
 *  1. POST /api/wallet/deposit/paymulti/init {amount} (no phone) ->
 *     POST /api/v1/payments {currency: "NGN", payment_method:
 *     {type: "bank_transfer"}}. Response is already "processing" and
 *     next_action holds {type: "bank_transfer", bank, account_number,
 *     account_name, expires_at, url} — shown to the user with the exact
 *     amount and expiry (~40 min). customer.name appears on the
 *     account name. On transfer_expired the frontend calls /confirm
 *     for a fresh account.
 *  2. Customer transfers the exact total; payment.succeeded webhook
 *     (or the status poll) settles it.
 *
 * OTP: when create (or a later retrieve) answers next_action.type
 * "otp", the frontend shows an OTP input and POSTs
 * /api/wallet/deposit/paymulti/otp {paymentId, otp} — or
 * {paymentId, resend: true} for a new code — which calls
 * POST /api/v1/payments/:id/otp.
 *
 * Hosted checkout fallback (v257): a checkout_url is passed through
 * to the frontend ONLY when the payment genuinely requires it (status
 * requires_payment_method). A direct MoMo charge answers "processing"
 * with the prompt already on the phone AND still carries a
 * checkout_url — handing that through used to open the checkout page
 * instead of waiting for the prompt. Fulfilment NEVER trusts the
 * redirect alone — credit only happens from a payment.succeeded
 * webhook or a retrieve that says succeeded.
 *
 * Money rule (v252 decision — customer pays the fee on top, same as
 * CediLink/DuoSend): the confirm card shows principal + fee + total,
 * the customer pays the TOTAL, and the wallet is credited the FULL
 * principal. PayMultiGateway's fee is 13% GHS / 22% NGN of the
 * payment amount, rounded to the nearest minor unit. The fee shown
 * is 13% / 22% OF THE PRINCIPAL (GH₵100 → fee GH₵13, total
 * GH₵113; ₦10,000 → fee ₦2,200, total ₦12,200) and the payment is
 * created for the total, so PayMultiGateway deducts 13% / 22% of the
 * TOTAL (GH₵14.69 / ₦2,684) and the house absorbs the difference
 * (GH₵1.69 per GH₵100; ₦484 per ₦10,000) — the same pattern as
 * CediLink, where the house absorbs 1%. The principal is stored in
 * the payment metadata at create time (metadata.principal), so the
 * credit never depends on re-deriving it from the charged total.
 *
 * Security model (same as CediLink/DuoSend):
 *  - Webhook identity = HMAC-SHA256 over "t.<raw body>", keyed with
 *    the endpoint secret (header PayMulti-Signature:
 *    t=<unix>,v1=<hex>). Timestamps older than 5 minutes are rejected.
 *    The secret is resolved per payment from the reference: branch
 *    key, else platform key, else env.
 *  - Even after the signature passes, we NEVER trust the payload: we
 *    call PayMultiGateway's retrieve API and credit only the
 *    amount/status it returns server-to-server.
 *  - Delivery is at-least-once: events are deduped by event id.
 *  - Late confirmations: a payment.succeeded that arrives AFTER an
 *    earlier payment.failed (network confirms late, up to 7 days) is
 *    still a real success — the webhook credits on retrieve=succeeded
 *    regardless of any earlier failure, and the credit is idempotent
 *    on the DEP_ reference, so it can never double-credit.
 *  - The reference embeds the userId, and the status endpoint asserts
 *    it belongs to the authenticated user, so one user can't trigger
 *    or inspect another user's deposit.
 *  - No phone guard: PayMultiGateway has its own 5-attempts-per-
 *    payment limit; CediLink's phone guard is NOT applied here.
 *
 * Errors are surfaced verbatim: the provider's {error: {code,
 * message}} becomes "code: message" in the ApiException, never a
 * generic 400.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class PayMultiController {

    // DEP_<32 hex userId without dashes>_<12 hex random> (same as CediLink/DuoSend)
    private static final Pattern REF_PATTERN = Pattern.compile("^DEP_([0-9a-f]{32})_[0-9a-f]{12}$");

    private static final Set<String> MTN_GH_PREFIXES = Set.of("024", "025", "053", "054", "055", "059");
    private static final Set<String> ATL_GH_PREFIXES = Set.of("026", "027", "056", "057");
    private static final Set<String> VOD_GH_PREFIXES = Set.of("020", "050");

    // PayMultiGateway all-in fees, of the PRINCIPAL (see the money rule
    // above): 13% GHS, 22% NGN. Rounded to the nearest minor unit.
    private static final BigDecimal FEE_RATE_GHS = new BigDecimal("0.13");
    private static final BigDecimal FEE_RATE_NGN = new BigDecimal("0.22");

    // Live NGN minimum (doc: amount_too_small, live NGN min ₦500).
    // The branch ngMinDeposit (default ₦10,000) is enforced by the
    // frontend on top of this floor.
    private static final BigDecimal MIN_NGN = new BigDecimal("500");

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(5); // v254: was 2s — a slow provider retrieve failed outright instead of answering

    // Webhook signature timestamps older than this are rejected (doc: 5 min).
    private static final long SIGNATURE_MAX_AGE_SECONDS = 300;

    private final WalletService    walletService;
    private final ReferralService  referralService;
    private final WebClient.Builder webClientBuilder;
    private final ObjectMapper     objectMapper;
    private final GatewayService   gatewayService;

    @Value("${app.paymulti.secret-key:}")
    private String secretKey;
    @Value("${app.paymulti.webhook-secret:}")
    private String webhookSecret;
    // PayMultiGateway production base (doc: https://paymultigateway.com/api/v1).
    private final String baseUrl = "https://paymultigateway.com/api/v1";
    @Value("${app.platform.min-deposit-amount:1}")
    private BigDecimal minDepositGh;

    // Charge email fallback (owner's order, 21 Nov 2026): one known-good
    // address for all intents, so a bad/blank player email can never get
    // a charge rejected. The user's own email is used when present.
    private static final String CHARGE_EMAIL = "kbaah299@gmail.com";

    @PostConstruct
    public void logPayMultiHealthAtStartup() {
        try {
            var h = probeHealth();
            log.info("[PayMulti][startup] baseUrl='{}' reachable={} status={} error={}",
                    baseUrl, h.get("reachable"), h.get("status"), h.get("error"));
        } catch (Exception e) {
            log.warn("[PayMulti][startup] health check failed — {}", e.getMessage());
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
        try { return URI.create(baseUrl).getHost(); } catch (Exception e) { return "the PayMultiGateway API"; }
    }

    /** Short plain-language reason for an upstream failure (no stack traces leave the server). */
    private String upstreamReason(Throwable e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof UnknownHostException)
                return "Could not reach PayMultiGateway — could not resolve " + apiHost();
            if (t instanceof ConnectException)
                return "Could not reach PayMultiGateway — connection refused";
            if (t instanceof SocketTimeoutException || t instanceof TimeoutException)
                return "PayMultiGateway did not answer in time (30s timeout)";
            if (t instanceof SSLException)
                return "Could not reach PayMultiGateway — secure connection failed";
            t = t.getCause();
        }
        if (e != null && (e.getClass().getSimpleName().contains("Decoding") || e.getClass().getSimpleName().contains("Json")))
            return "PayMultiGateway returned an unexpected response";
        return "PayMultiGateway is currently unavailable";
    }

    private ApiException upstreamUnavailable(Throwable e) {
        return new ApiException(upstreamReason(e) + ". Please try again.", HttpStatus.BAD_GATEWAY);
    }

    private static boolean isNigeria(User user) {
        if (user == null || user.getCountry() == null) return false;
        var c = user.getCountry().trim().toUpperCase();
        return "NG".equals(c) || c.contains("NIGERIA");
    }

    private static BigDecimal feeRateFor(String currency) {
        return "NGN".equalsIgnoreCase(currency) ? FEE_RATE_NGN : FEE_RATE_GHS;
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Step 1 — Create payment (GH direct MoMo charge / NG bank transfer)
    // Body: { "amount": 50, "phone": "0241234567", "network": "MTN" (GH only) }
    // Currency comes from the user's country, never the body: GH -> GHS
    // MoMo, NG -> NGN bank transfer. The amount is the PRINCIPAL the
    // wallet will be credited; the fee is added on top and the payment
    // is created for principal + fee (see the money rule above).
    // ═══════════════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/paymulti/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> init(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        gatewayService.requireDepositsEnabled(user);
        boolean ng = isNigeria(user);
        String currency = ng ? "NGN" : "GHS";
        log.info("[PayMulti][init] START — userId='{}' currency='{}'", user.getId(), currency);

        var amount = extractValidAmount(req, ng);

        String phone = null;
        String network = null;
        if (!ng) {
            var rawPhone = req.get("phone");
            if (rawPhone != null && !rawPhone.toString().isBlank()) {
                phone = normalizeGhanaPhone(rawPhone.toString().trim());
                warnIfUnknownPrefix(phone);
            }
            if (phone == null) {
                throw ApiException.badRequest("Enter your MoMo number.");
            }
            var rawNet = req.get("network");
            if (rawNet != null && !rawNet.toString().isBlank()) {
                network = normalizeNetwork(rawNet.toString().trim());
            }
            if (network == null) {
                network = networkForPrefix(phone.substring(0, 3));
            }
            if (network == null) {
                throw ApiException.badRequest("Pick your network (MTN, Telecel, AirtelTigo or G-Money).");
            }
        }

        var reference = buildReference(user.getId());
        var key = secretKeyFor(user);
        // Customer pays principal + fee (fee = rate x principal, rounded
        // to the nearest minor unit); the payment is created for the
        // total. The wallet is credited the principal (see money rule).
        var feeRate = feeRateFor(currency);
        var fee = amount.multiply(feeRate).setScale(2, RoundingMode.HALF_UP);
        var total = amount.add(fee).setScale(2, RoundingMode.HALF_UP);
        // Amount in minor units (pesewas/kobo) — PayMultiGateway takes integers.
        long totalMinor = total.multiply(BigDecimal.valueOf(100))
                .setScale(0, RoundingMode.HALF_UP).longValueExact();

        var customerName = customerNameOf(user);
        var customerEmail = user.getEmail() != null && !user.getEmail().isBlank()
                ? user.getEmail().trim() : CHARGE_EMAIL;
        var customer = new LinkedHashMap<String, Object>();
        customer.put("email", customerEmail);
        customer.put("name", customerName);
        if (phone != null) customer.put("phone", phone);

        // payment_method: GH direct MoMo charge; NG bank transfer.
        // The description the customer sees from the network is always
        // "Deposit" (doc). Metadata carries the principal so the credit
        // never has to re-derive it from the charged total.
        var paymentMethod = new LinkedHashMap<String, Object>();
        if (ng) {
            paymentMethod.put("type", "bank_transfer");
        } else {
            paymentMethod.put("type", "mobile_money");
            paymentMethod.put("network", network.toLowerCase());
            paymentMethod.put("phone", phone);
        }
        var createBody = new LinkedHashMap<String, Object>();
        createBody.put("amount", totalMinor);
        createBody.put("currency", currency);
        createBody.put("description", "Deposit");
        createBody.put("reference", reference);
        createBody.put("customer", customer);
        createBody.put("payment_method", paymentMethod);
        createBody.put("metadata", Map.of(
                "user_id", user.getId().toString(),
                "reference", reference,
                "principal", amount.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                "fee_rate", feeRate.toPlainString()));

        Map<String, Object> created;
        try {
            // Idempotency-Key = our DEP_ reference, so a retried create
            // can never double-charge; same key + same body replays the
            // original response, same key + different body 409s.
            created = callPayMulti(HttpMethod.POST, "/payments", createBody, true, "create-payment", key, reference);
        } catch (ApiException e) {
            if (e.getStatus().value() >= 500) recordInitFailure("upstream", e.getMessage(), maskPhone(phone));
            else recordInitFailure("create-failed", e.getMessage(), maskPhone(phone));
            throw e;
        }
        var paymentId = created.get("id") != null ? String.valueOf(created.get("id")) : null;
        if (paymentId == null || paymentId.isBlank()) {
            recordInitFailure("bad-payment", "Create payment returned no id", maskPhone(phone));
            throw new ApiException("PayMultiGateway did not start the payment. Please try again.", HttpStatus.BAD_GATEWAY);
        }
        var rawStatus = created.get("status") != null ? String.valueOf(created.get("status")) : "processing";
        var nextAction = nextActionOf(created);
        var checkoutUrl = created.get("checkout_url") != null ? String.valueOf(created.get("checkout_url"))
                : (created.get("checkoutUrl") != null ? String.valueOf(created.get("checkoutUrl")) : null);
        log.info("[PayMulti][init] payment created — userId='{}' ref='{}' paymentId='{}' currency='{}' principal={} total={} status='{}' next_action='{}'",
                user.getId(), reference, paymentId, currency, amount, total, rawStatus,
                nextAction == null ? null : nextAction.get("type"));

        // Background verifier: a PENDING payment is checked server-side
        // and credited on succeeded even if the user leaves the page or
        // the webhook never arrives. Failed payments are never registered.
        PENDING.put(reference, new PendingPayment(user.getId(), paymentId, currency,
                amount, paymentMethod, Instant.now()));
        log.info("[PayMulti][init] DONE — userId='{}' ref='{}' paymentId='{}'", user.getId(), reference, paymentId);

        var out = new LinkedHashMap<String, Object>();
        out.put("reference", reference);
        out.put("paymentId", paymentId);
        // v257: pass requires_payment_method through (was collapsed to
        // PENDING) — the frontend must be able to tell a payment that
        // genuinely needs the hosted checkout apart from a processing
        // direct charge whose prompt is already on the phone.
        out.put("status", requiresOtp(created) ? "requires_otp"
                : ("failed".equalsIgnoreCase(rawStatus) ? "failed"
                : ("requires_payment_method".equalsIgnoreCase(rawStatus) ? "requires_payment_method" : "PENDING")));
        out.put("amount", amount);
        out.put("fee", fee);
        out.put("total", total);
        out.put("currency", currency);
        if (network != null) out.put("network", network);
        if (nextAction != null) out.put("next_action", nextAction);
        // v257: hand the hosted checkout to the frontend ONLY when the
        // payment genuinely requires it (requires_payment_method — no
        // payment_method was accepted). A direct MoMo charge answers
        // "processing" with the prompt already on the phone AND still
        // carries a checkout_url; passing that through made the
        // frontend open the checkout page instead of waiting for the
        // prompt, and the payment sat pending there forever (9 Dec 2026).
        if (checkoutUrl != null && "requires_payment_method".equalsIgnoreCase(rawStatus)) out.put("checkout_url", checkoutUrl);
        // NG bank transfer details live in next_action — surface them
        // top-level too, so the frontend can render them without digging.
        if (ng) {
            var bt = bankTransferOf(nextAction);
            if (bt != null) out.put("bankTransfer", bt);
        }
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    // ─── Background verifier ────────────────────────────────────────────────
    // Same shape as CediLink/DuoSend: once init returns PENDING the
    // payment is registered here; every 0.5s the verifier asks
    // PayMultiGateway itself and credits on succeeded (same idempotent
    // creditFromVerified the poll + webhook use — a duplicate 409 is
    // swallowed, so it can never double-credit). Failed drops out,
    // still-pending stays until the 5-minute cap (same window as the
    // frontend poll), then drops. In-memory only: a restart loses the
    // pending list, and those payments fall back to the webhook +
    // frontend poll. Never throws. A late payment.succeeded webhook
    // (up to 7 days) still credits — the webhook does not consult this map.
    private record PendingPayment(UUID userId, String paymentId, String currency,
                                  BigDecimal principal, Map<String, Object> paymentMethod,
                                  Instant createdAt) {}

    private static final ConcurrentHashMap<String, PendingPayment> PENDING = new ConcurrentHashMap<>();

    // v255: last provider retrieve per paymentId, so the status poll can
    // answer from the background verifier's freshest retrieve instead of
    // firing its own blocking provider call on every poll. GH polls at
    // 4 GETs/sec/user and the provider allows 100 req/10s/key, so the
    // poll storm 429'd under load and users saw "still pending" long
    // after paying. Freshness window 1s; the DB short-circuit still runs
    // first and wins after credit. Updated by every payMultiRetrieve
    // (status, verifier, webhook) — one write site, no extra calls.
    private record LastKnown(Map<String, Object> retrieved, Instant at) {}
    private static final ConcurrentHashMap<String, LastKnown> LAST_KNOWN = new ConcurrentHashMap<>();
    private static final Duration LAST_KNOWN_FRESH = Duration.ofSeconds(1);

    // v255: bounded pool for the background verifier — one slow retrieve
    // (VERIFY_TIMEOUT 5s + 1 retry = up to ~10.3s) must not block every
    // payment behind it in a serial for-loop. Fire-and-forget per pass;
    // VERIFYING stops two passes retrieving the same payment at once.
    private static final ExecutorService VERIFY_EXECUTOR = Executors.newFixedThreadPool(8, r -> {
        var t = new Thread(r, "paymulti-verify");
        t.setDaemon(true);
        return t;
    });
    private static final Set<String> VERIFYING = ConcurrentHashMap.newKeySet();

    @Scheduled(fixedDelay = 500)
    public void verifyPendingPayments() {
        if (PENDING.isEmpty()) return;
        var now = Instant.now();
        // Snapshot: entries are removed/added concurrently by the pool.
        for (var entry : List.copyOf(PENDING.entrySet())) {
            var ref = entry.getKey();
            var pp = entry.getValue();
            if (Duration.between(pp.createdAt(), now).toMinutes() >= 5) {
                PENDING.remove(ref);
                log.info("[PayMulti][verify-bg] Giving up on ref='{}' after 5 min (still pending)", ref);
                continue;
            }
            if (!VERIFYING.add(ref)) continue; // an earlier pass is already checking this payment
            VERIFY_EXECUTOR.submit(() -> {
                try {
                    verifyOnePending(ref, pp);
                } finally {
                    VERIFYING.remove(ref);
                }
            });
        }
    }

    // One verifier entry, run on the v255 pool. Per-entry exceptions are
    // swallowed (same behaviour as the old serial loop) — a failed check
    // retries on the next pass until the 5-min cap.
    private void verifyOnePending(String ref, PendingPayment pp) {
        try {
            var retrieved = payMultiRetrieve(pp.paymentId(), secretKeyForUserId(pp.userId()));
            var result = verifyResult(retrieved, ref);
            var status = String.valueOf(result.get("status"));
            if ("success".equals(status)) {
                boolean credited;
                try {
                    credited = creditFromVerified(pp.userId(), ref, retrieved);
                } catch (ApiException ce) {
                    log.error("[PayMulti][verify-bg] credit FAILED for ref='{}' — {} — retrying until the 5-min cap", ref, ce.getMessage());
                    return;
                }
                PENDING.remove(ref);
                log.info("[PayMulti][verify-bg] ref='{}' {} in background", ref, credited ? "credited" : "already credited");
            } else if ("failed".equals(status)) {
                PENDING.remove(ref);
                log.info("[PayMulti][verify-bg] ref='{}' failed — dropping", ref);
            }
        } catch (Exception e) {
            log.warn("[PayMulti][verify-bg] ref='{}' check failed — {} — retrying", ref, e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Step 2 — Status poll (frontend; GH every 0.25s up to 5 min, NG every
    // 5s up to 10 min). GET /api/wallet/deposit/paymulti/status?ref=DEP_...&paymentId=pay_...
    // ═══════════════════════════════════════════════════════════════════════════
    @GetMapping("/api/wallet/deposit/paymulti/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @RequestParam("ref") String ref,
            @RequestParam(value = "paymentId", required = false) String paymentId) {

        if (ref == null || ref.isBlank()) {
            throw ApiException.badRequest("ref is required.");
        }
        assertReferenceBelongsTo(user, ref);
        log.info("[PayMulti][status] userId='{}' ref='{}' paymentId='{}'", user.getId(), ref, paymentId);

        // v254: DB short-circuit — this ref already has a DEPOSIT row, so the
        // wallet is credited and no provider retrieve (and no gateway-key
        // resolution / AES decrypt) is needed. The amount is our own credited
        // amount, in the same major units this endpoint normally returns, so
        // the frontend sees exactly what the normal already-credited path
        // returns. Same semantics as the credit-path idempotency check.
        var alreadyCredited = walletService.creditedDepositAmount(ref);
        if (alreadyCredited.isPresent()) {
            log.info("[PayMulti][status] SHORT-CIRCUIT — ref='{}' already credited, no provider retrieve", ref);
            var out = new LinkedHashMap<String, Object>();
            out.put("credited", false);
            out.put("status", "success");
            out.put("message", "Payment was already processed.");
            out.put("amount", alreadyCredited.get());
            return ResponseEntity.ok(ApiResponse.ok(out));
        }

        String pid = paymentId;
        if ((pid == null || pid.isBlank()) && PENDING.get(ref) != null) {
            pid = PENDING.get(ref).paymentId();
        }
        if (pid == null || pid.isBlank()) {
            throw ApiException.badRequest("paymentId is required.");
        }

        Map<String, Object> retrieved;
        // v255: answer from the verifier's freshest retrieve when it is
        // <1s old — no provider call. And when a verifier check is
        // currently in flight for this ref, answer from last-known at
        // ANY age: a blocking retrieve here would only duplicate the
        // verifier's in-flight call AND pin the frontend's sequential
        // poll loop for a full retrieve (up to ~10s) while the verifier
        // already learns the outcome first — measured v255-regression
        // (GH slow-retrieve detection 2.9s vs 1.85s) without this rule.
        // Worst-case extra detection lag is one verifier cycle (a slow
        // retrieve + 500ms), not the poll interval. Stale/absent with
        // no check in flight falls through to the blocking retrieve.
        var known = LAST_KNOWN.get(pid);
        boolean verifierChecking = VERIFYING.contains(ref);
        if (known != null && (Duration.between(known.at(), Instant.now()).compareTo(LAST_KNOWN_FRESH) < 0 || verifierChecking)) {
            log.info("[PayMulti][status] CACHED — paymentId='{}' age={}ms verifierChecking={} — no provider retrieve", pid,
                    Duration.between(known.at(), Instant.now()).toMillis(), verifierChecking);
            retrieved = known.retrieved();
        } else {
            try {
                retrieved = payMultiRetrieve(pid, secretKeyFor(user));
            } catch (ApiException e) {
                // A freshly created payment may not be visible to retrieve yet
                // (404 "not found"). Treat it as PENDING so the frontend poll
                // keeps waiting instead of 400ing on every attempt.
                if (e.getStatus() == HttpStatus.BAD_REQUEST
                        && e.getMessage() != null
                        && e.getMessage().toLowerCase().contains("not found")) {
                    log.info("[PayMulti][status] retrieve 404 for paymentId='{}' — treating as PENDING", pid);
                    var out = new LinkedHashMap<String, Object>();
                    out.put("credited", false);
                    out.put("status", "pending");
                    out.put("message", "Payment is still pending.");
                    return ResponseEntity.ok(ApiResponse.ok(out));
                }
                throw e;
            }
        }
        // The payment must be ours: its reference has to match the ref the
        // user asked about, so one user can't inspect another's payment.
        var paymentRef = extractPaymentReference(retrieved);
        if (paymentRef != null && !paymentRef.equals(ref)) {
            throw ApiException.badRequest("Unknown reference.");
        }
        var result = verifyResult(retrieved, ref);
        var status = String.valueOf(result.get("status"));

        boolean credited = false;
        if ("success".equals(status)) {
            credited = creditFromVerified(user.getId(), ref, retrieved);
        }

        log.info("[PayMulti][status] DONE — ref='{}' status='{}' credited={}", ref, status, credited);
        var out = new LinkedHashMap<String, Object>();
        out.put("credited", credited);
        out.put("status", status);
        out.put("message", "success".equals(status)
                ? (credited ? "Payment verified. Your wallet has been credited."
                            : "Payment was already processed.")
                : "failed".equals(status)
                        ? failureMessage(retrieved)
                        : "requires_otp".equals(status)
                                ? "Enter the OTP sent to your phone to approve this payment."
                                : "Payment is still pending.");
        var principal = extractPrincipal(retrieved);
        if (principal != null) out.put("amount", principal);
        var cur = extractCurrency(retrieved);
        if (cur != null) out.put("currency", cur);
        var na = nextActionOf(retrieved);
        if (na != null) out.put("next_action", na);
        var bt = bankTransferOf(na);
        if (bt != null) out.put("bankTransfer", bt);
        var fc = extractFailureCode(retrieved);
        if (fc != null) out.put("failureCode", fc);
        // v257: same rule as init — the hosted checkout is only handed
        // out when the payment genuinely requires it. A processing
        // direct charge still carries a checkout_url; the poll must
        // never be told to open it.
        var rawRetrievedStatus = retrieved.get("status") != null ? String.valueOf(retrieved.get("status")) : null;
        if (rawRetrievedStatus == null && retrieved.get("data") instanceof Map<?, ?> dmStatus) {
            rawRetrievedStatus = ((Map<String, Object>) dmStatus).get("status") != null ? String.valueOf(((Map<String, Object>) dmStatus).get("status")) : null;
        }
        var checkoutUrl = retrieved.get("checkout_url") != null ? String.valueOf(retrieved.get("checkout_url")) : null;
        if (checkoutUrl != null && "requires_payment_method".equalsIgnoreCase(rawRetrievedStatus)) out.put("checkout_url", checkoutUrl);
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Step 2b — OTP submit / resend (only when next_action.type is "otp").
    // POST /api/wallet/deposit/paymulti/otp
    // Body: { "paymentId": "pay_...", "otp": "482913" } or
    //       { "paymentId": "pay_...", "resend": true }
    // Calls POST /api/v1/payments/:id/otp. A wrong code answers
    // otp_rejected (400) — surfaced verbatim.
    // ═══════════════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/paymulti/otp")
    public ResponseEntity<ApiResponse<Map<String, Object>>> otp(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        var ref = req == null || req.get("ref") == null ? "" : String.valueOf(req.get("ref")).trim();
        var paymentId = req == null || req.get("paymentId") == null ? "" : String.valueOf(req.get("paymentId")).trim();
        var otp = req == null || req.get("otp") == null ? "" : String.valueOf(req.get("otp")).trim();
        boolean resend = req != null && Boolean.TRUE.equals(req.get("resend"));
        if (paymentId.isBlank()) throw ApiException.badRequest("paymentId is required.");
        if (!resend && otp.isBlank()) throw ApiException.badRequest("Enter the OTP code.");
        if (!ref.isBlank()) assertReferenceBelongsTo(user, ref);
        log.info("[PayMulti][otp] userId='{}' ref='{}' paymentId='{}' resend={}", user.getId(), ref, paymentId, resend);

        var body = resend ? Map.of("resend", true) : Map.of("otp", otp);
        Map<String, Object> result;
        try {
            result = callPayMulti(HttpMethod.POST, "/payments/" + paymentId + "/otp",
                    body, true, "submit-otp", secretKeyFor(user), null);
        } catch (ApiException e) {
            // A wrong code answers otp_rejected — surfaced verbatim so
            // the frontend can say exactly that, not a generic failure.
            throw e;
        }
        var out = new LinkedHashMap<String, Object>();
        if (!ref.isBlank()) out.put("reference", ref);
        out.put("paymentId", paymentId);
        var rawStatus = result.get("status") != null ? String.valueOf(result.get("status")) : "processing";
        out.put("status", requiresOtp(result) ? "requires_otp"
                : ("succeeded".equalsIgnoreCase(rawStatus) ? "success"
                : ("failed".equalsIgnoreCase(rawStatus) ? "failed" : "pending")));
        var na = nextActionOf(result);
        if (na != null) out.put("next_action", na);
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Charge / retry an existing payment + fresh NG bank account.
    // POST /api/wallet/deposit/paymulti/confirm
    // Body: { "paymentId": "pay_...", "ref": "DEP_..." (optional),
    //         "phone": "024...", "network": "MTN" (GH re-charge only) }
    // Calls POST /api/v1/payments/:id/confirm with the original
    // payment_method (from the background-verifier map, else the body's
    // phone/network for GH, else bank_transfer for NG). At most 5
    // attempts within 24h; a payment already processing 409s
    // invalid_state — surfaced verbatim. Used by the frontend when a
    // NG transfer expires (transfer_expired) to get a new account.
    // ═══════════════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/paymulti/confirm")
    public ResponseEntity<ApiResponse<Map<String, Object>>> confirm(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        var ref = req == null || req.get("ref") == null ? "" : String.valueOf(req.get("ref")).trim();
        var paymentId = req == null || req.get("paymentId") == null ? "" : String.valueOf(req.get("paymentId")).trim();
        if (paymentId.isBlank()) throw ApiException.badRequest("paymentId is required.");
        if (!ref.isBlank()) assertReferenceBelongsTo(user, ref);
        boolean ng = isNigeria(user);

        Map<String, Object> paymentMethod = null;
        if (!ref.isBlank() && PENDING.get(ref) != null) {
            paymentMethod = PENDING.get(ref).paymentMethod();
        }
        if (paymentMethod == null) {
            paymentMethod = new LinkedHashMap<String, Object>();
            if (ng) {
                paymentMethod.put("type", "bank_transfer");
            } else {
                var rawPhone = req.get("phone");
                var phone = rawPhone != null && !rawPhone.toString().isBlank()
                        ? normalizeGhanaPhone(rawPhone.toString().trim()) : null;
                if (phone == null) throw ApiException.badRequest("Enter your MoMo number.");
                var rawNet = req.get("network");
                var network = rawNet != null && !rawNet.toString().isBlank()
                        ? normalizeNetwork(rawNet.toString().trim()) : networkForPrefix(phone.substring(0, 3));
                if (network == null) throw ApiException.badRequest("Pick your network (MTN, Telecel, AirtelTigo or G-Money).");
                paymentMethod.put("type", "mobile_money");
                paymentMethod.put("network", network.toLowerCase());
                paymentMethod.put("phone", phone);
            }
        }
        log.info("[PayMulti][confirm] userId='{}' ref='{}' paymentId='{}'", user.getId(), ref, paymentId);
        Map<String, Object> result;
        try {
            result = callPayMulti(HttpMethod.POST, "/payments/" + paymentId + "/confirm",
                    Map.of("payment_method", paymentMethod), true, "confirm-payment",
                    secretKeyFor(user), ref.isBlank() ? null : ref + "-confirm");
        } catch (ApiException e) {
            throw e;
        }
        var out = new LinkedHashMap<String, Object>();
        if (!ref.isBlank()) out.put("reference", ref);
        out.put("paymentId", paymentId);
        var rawStatus = result.get("status") != null ? String.valueOf(result.get("status")) : "processing";
        out.put("status", requiresOtp(result) ? "requires_otp"
                : ("succeeded".equalsIgnoreCase(rawStatus) ? "success"
                : ("failed".equalsIgnoreCase(rawStatus) ? "failed" : "PENDING")));
        var na = nextActionOf(result);
        if (na != null) out.put("next_action", na);
        var bt = bankTransferOf(na);
        if (bt != null) out.put("bankTransfer", bt);
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Cancel a payment. POST /api/wallet/deposit/paymulti/cancel
    // Body: { "paymentId": "pay_...", "ref": "DEP_..." (optional) }
    // ═══════════════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/paymulti/cancel")
    public ResponseEntity<ApiResponse<Map<String, Object>>> cancel(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        var ref = req == null || req.get("ref") == null ? "" : String.valueOf(req.get("ref")).trim();
        var paymentId = req == null || req.get("paymentId") == null ? "" : String.valueOf(req.get("paymentId")).trim();
        if (paymentId.isBlank()) throw ApiException.badRequest("paymentId is required.");
        if (!ref.isBlank()) assertReferenceBelongsTo(user, ref);
        log.info("[PayMulti][cancel] userId='{}' ref='{}' paymentId='{}'", user.getId(), ref, paymentId);
        Map<String, Object> result;
        try {
            result = callPayMulti(HttpMethod.POST, "/payments/" + paymentId + "/cancel",
                    Map.of(), true, "cancel-payment", secretKeyFor(user), null);
        } catch (ApiException e) {
            throw e;
        }
        if (!ref.isBlank()) PENDING.remove(ref);
        var out = new LinkedHashMap<String, Object>();
        if (!ref.isBlank()) out.put("reference", ref);
        out.put("paymentId", paymentId);
        out.put("status", result.get("status") != null ? String.valueOf(result.get("status")) : "canceled");
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // WEBHOOK — POST /api/webhooks/paymulti   (covered by POST /api/webhooks/** permitAll)
    // Headers: PayMulti-Signature: t=<unix>,v1=HMAC-SHA256(secret, t + '.' + raw body)
    //          PayMulti-Event-Id, PayMulti-Event-Type, PayMulti-Delivery-Id
    // Timestamps older than 5 minutes are rejected. Events are deduped
    // on the event id; a payment.succeeded that follows an earlier
    // payment.failed (late confirmation) still credits — the credit is
    // idempotent on the DEP_ reference. Nothing is credited until the
    // signature passes AND the server-to-server retrieve says succeeded.
    // ═══════════════════════════════════════════════════════════════════════════
    private static final ConcurrentHashMap<String, Instant> SEEN_WEBHOOK_EVENTS = new ConcurrentHashMap<>();

    @PostMapping("/api/webhooks/paymulti")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "PayMulti-Signature", required = false) String signature,
            @RequestHeader(value = "PayMulti-Event-Id", required = false) String eventIdHeader,
            @RequestHeader(value = "PayMulti-Event-Type", required = false) String eventTypeHeader,
            HttpServletRequest request) {

        log.info("[PayMulti][Webhook] HIT — remote='{}' eventType='{}'", request.getRemoteAddr(), eventTypeHeader);

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("[PayMulti][Webhook] Failed to read body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        if (signature == null || signature.isBlank()) {
            log.warn("[PayMulti][Webhook] REJECTED — missing PayMulti-Signature");
            return ResponseEntity.status(400).body("Missing signature");
        }

        // Resolve the signing secret for this payment: the reference tells
        // us whose branch it belongs to, so a branch that set its own
        // PayMulti keys verifies with that webhook secret; everyone else
        // uses the platform secret, then the env secret. When the
        // reference cannot be read from the payload, fall back to the env
        // secret.
        UUID refUserId = null;
        String refFromPayload = null;
        String paymentIdFromPayload = null;
        String eventIdFromPayload = eventIdHeader;
        String eventTypeFromPayload = eventTypeHeader != null ? eventTypeHeader : "";
        try {
            @SuppressWarnings("unchecked")
            var peek = (Map<String, Object>) objectMapper
                    .readValue(new String(rawBody, StandardCharsets.UTF_8), Map.class);
            refFromPayload = extractReference(peek);
            paymentIdFromPayload = extractPaymentId(peek);
            if (eventIdFromPayload == null || eventIdFromPayload.isBlank()) {
                eventIdFromPayload = extractEventId(peek);
            }
            if (eventTypeFromPayload.isBlank()) {
                if (peek.get("type") != null) eventTypeFromPayload = String.valueOf(peek.get("type"));
                else if (peek.get("event") != null) eventTypeFromPayload = String.valueOf(peek.get("event"));
            }
            if (refFromPayload != null) {
                refUserId = parseUserIdFromReference(refFromPayload);
            }
        } catch (Exception ignored) { }
        var key = refUserId != null ? webhookSecretForUserId(refUserId) : webhookSecret;

        if (!verifySignature(rawBody, signature.trim(), key)) {
            log.warn("[PayMulti][Webhook] REJECTED — HMAC mismatch or stale timestamp (wrong webhook secret?)");
            return ResponseEntity.status(400).body("Invalid signature");
        }

        // At-least-once delivery: a redelivered event id is answered 200
        // without re-processing. The credit below is idempotent too
        // (duplicate ref 409 swallowed), so this is belt-and-braces.
        if (eventIdFromPayload != null && !eventIdFromPayload.isBlank()) {
            var prev = SEEN_WEBHOOK_EVENTS.putIfAbsent(eventIdFromPayload, Instant.now());
            if (prev != null) {
                log.info("[PayMulti][Webhook] Duplicate event id='{}' — ignoring", eventIdFromPayload);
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
            var isSuccess = "payment.succeeded".equalsIgnoreCase(eventType)
                    || eventType.toLowerCase().contains("succeed")
                    || eventType.toLowerCase().contains("success")
                    || eventType.toLowerCase().contains("completed");
            if (!isSuccess) {
                // payment.failed / canceled / refunded / test.webhook and
                // the rest: acknowledged, nothing to credit. A later
                // payment.succeeded for the same payment (late
                // confirmation) is a NEW event id and still credits.
                log.info("[PayMulti][Webhook] Ignored event='{}'", eventType);
                return ResponseEntity.ok("Ignored");
            }

            var ref = refFromPayload != null ? refFromPayload : extractReference(event);
            var paymentId = paymentIdFromPayload != null ? paymentIdFromPayload : extractPaymentId(event);
            if (paymentId == null || paymentId.isBlank()) {
                log.error("[PayMulti][Webhook] success event without a payment id");
                return ResponseEntity.status(400).body("Missing payment id");
            }
            if (ref == null || ref.isBlank()) {
                log.error("[PayMulti][Webhook] success event without a reference");
                return ResponseEntity.status(400).body("Missing reference");
            }

            var userId = parseUserIdFromReference(ref);
            if (userId == null) {
                log.error("[PayMulti][Webhook] UNRESOLVABLE userId from ref='{}'", ref);
                return ResponseEntity.ok("OK-NO-USER");
            }

            // v255: DB short-circuit — the poll/verifier already credited
            // this ref, so no re-verify GET is needed. HMAC verification
            // and event-id dedupe above are unchanged.
            var alreadyCredited = walletService.creditedDepositAmount(ref);
            if (alreadyCredited.isPresent()) {
                log.info("[PayMulti][Webhook] SHORT-CIRCUIT — ref='{}' already credited, no provider retrieve", ref);
                return ResponseEntity.ok("OK-ALREADY-CREDITED");
            }

            // Never credit from the webhook body — confirm with
            // PayMultiGateway server-to-server.
            var retrieved = payMultiRetrieve(paymentId, secretKeyForUserId(userId));
            var result = verifyResult(retrieved, ref);
            var status = String.valueOf(result.get("status"));
            if (!"success".equals(status)) {
                log.warn("[PayMulti][Webhook] Retrieve says status='{}' for ref='{}' — NOT crediting", status, ref);
                return ResponseEntity.ok("OK-NOT-SUCCESS");
            }

            // Amount check: the principal stored in the payment metadata
            // must match what retrieve returns, otherwise do not credit.
            var retrievedPrincipal = extractPrincipal(retrieved);
            var paymentPrincipal = extractPrincipalFromPayload(event);
            if (paymentPrincipal != null && retrievedPrincipal != null
                    && paymentPrincipal.compareTo(retrievedPrincipal) != 0) {
                log.error("[PayMulti][Webhook] Principal mismatch for ref='{}' — webhook={} retrieved={} — NOT crediting",
                        ref, paymentPrincipal, retrievedPrincipal);
                return ResponseEntity.ok("OK-AMOUNT-MISMATCH");
            }

            creditFromVerified(userId, ref, retrieved);

        } catch (ApiException e) {
            log.error("[PayMulti][Webhook] ApiException — {}", e.getMessage(), e);
            return ResponseEntity.status(400).body("Bad request: " + e.getMessage());
        } catch (Exception e) {
            log.error("[PayMulti][Webhook] Unexpected error: {}", e.getMessage(), e);
            return ResponseEntity.status(500).body("Processing error");
        }

        log.info("[PayMulti][Webhook] COMPLETE — 200 OK");
        return ResponseEntity.ok("OK");
    }

    // ─── Diagnostics + key reveal + refund ──────────────────────────────────
    // Diagnostics: what key is actually in effect (source + last4 only,
    // NEVER the value), whether this server can reach the PayMultiGateway
    // API right now, whether the key is accepted (GET /api/v1/balance —
    // 401 = bad key, 200 = key good, no money moves), and the last init
    // failure on this instance. Super-admin only, own branch.
    @GetMapping("/api/super-admin/gateway/paymulti/diagnostics")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can run PayMultiGateway diagnostics for their branch.");
        var out = new LinkedHashMap<String, Object>();
        out.put("key", gatewayService.payMultiKeyStatus(actor.getId()));
        out.put("health", probeHealth());
        out.put("account", probeAccount(actor));
        out.put("lastInitFailure", LAST_INIT_FAILURE.get());
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    @GetMapping("/api/super-admin/gateway/paymulti-keys/reveal")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> revealKeys(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can view their branch PayMultiGateway keys.");
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.revealPayMultiKeys(actor)));
    }

    /**
     * Refund a PayMultiGateway payment (doc: POST /api/v1/payments/:id/
     * refunds; omit amount for a full refund; reason:
     * requested_by_customer, duplicate, fraudulent, other). The refund
     * comes out of the available balance in that currency (fees aren't
     * returned); too low a balance answers 400 insufficient_balance.
     * Super-admin only, own branch — the payment must belong to a user
     * on their branch (checked via the DEP_ reference in the payment).
     * The wallet is NOT debited here: a refund is a PayMultiGateway-side
     * money movement the SA triggers deliberately, and the player's
     * wallet balance is the owner's call.
     */
    @PostMapping("/api/super-admin/gateway/paymulti/refund")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> refund(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can refund a PayMultiGateway payment.");
        var paymentId = req == null || req.get("paymentId") == null ? "" : String.valueOf(req.get("paymentId")).trim();
        if (paymentId.isBlank()) throw ApiException.badRequest("paymentId is required.");
        var body = new LinkedHashMap<String, Object>();
        if (req.get("amount") != null) {
            BigDecimal amt;
            try { amt = new BigDecimal(req.get("amount").toString()); }
            catch (NumberFormatException e) { throw ApiException.badRequest("amount must be a valid number."); }
            if (amt.signum() <= 0) throw ApiException.badRequest("amount must be more than 0.");
            // Refund amounts are minor units, like create.
            body.put("amount", amt.multiply(BigDecimal.valueOf(100))
                    .setScale(0, RoundingMode.HALF_UP).longValueExact());
        }
        var reason = req.get("reason") == null ? null : String.valueOf(req.get("reason")).trim();
        if (reason != null && !reason.isBlank()) body.put("reason", reason);
        log.info("[PayMulti][refund] actor='{}' paymentId='{}' reason='{}'", actor.getId(), paymentId, reason);
        var result = callPayMulti(HttpMethod.POST, "/payments/" + paymentId + "/refunds",
                body, true, "create-refund", secretKeyFor(actor), null);
        var out = new LinkedHashMap<String, Object>();
        out.put("paymentId", paymentId);
        out.put("refund", result);
        return ResponseEntity.ok(ApiResponse.ok(out, "Refund submitted to PayMultiGateway."));
    }

    private Map<String, Object> probeHealth() {
        var out = new LinkedHashMap<String, Object>();
        long start = System.currentTimeMillis();
        try {
            // PayMultiGateway publishes no /version endpoint; a plain GET
            // to the API root answers (404) when the host is reachable.
            var res = webClientBuilder.build().get().uri(baseUrl)
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange().timeout(Duration.ofSeconds(5)).block();
            int status = res != null ? res.statusCode().value() : 0;
            out.put("reachable", true);
            out.put("status", status);
            out.put("ms", System.currentTimeMillis() - start);
            out.put("error", null);
            out.put("version", null);
        } catch (Exception e) {
            log.warn("[PayMulti][diagnostics] health probe failed — {}", e.getMessage());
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
            // GET /api/v1/balance is the live key check: 401 = bad key,
            // 200 = key good, no money moves. It also proves which
            // currencies the account holds.
            var res = webClientBuilder.build().get().uri(baseUrl + "/balance")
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
                try {
                    @SuppressWarnings("unchecked")
                    var parsed = (Map<String, Object>) objectMapper.readValue(body, Map.class);
                    if (parsed.get("available") != null) out.put("available", parsed.get("available"));
                    if (parsed.get("currencies") != null) out.put("currencies", parsed.get("currencies"));
                    // v257: the balance answers livemode — the one field
                    // that says whether this key is TEST or LIVE without
                    // ever showing the key. Surfaced so SA diagnostics
                    // can name the mode (test keys never send a real
                    // MoMo prompt, so a stuck-pending payment is
                    // explained at a glance).
                    if (parsed.get("livemode") != null) out.put("livemode", parsed.get("livemode"));
                } catch (Exception ignored) { }
                out.put("message", "Key works — balance endpoint answered.");
            }
            else { out.put("verdict", "upstream HTTP " + status); out.put("message", extractErrorMessage(body)); }
        } catch (Exception e) {
            log.warn("[PayMulti][diagnostics] balance probe failed — {}", e.getMessage());
            out.put("status", null);
            out.put("verdict", "unreachable");
            out.put("message", upstreamReason(e));
        }
        return out;
    }

    // ─── PayMultiGateway key resolution ─────────────────────────────────────
    // A super admin can set their OWN PayMultiGateway secret key +
    // webhook secret for their branch (GatewayService.setPayMultiKeys).
    // One key pair serves BOTH countries (the key decides test/live).
    // When set, deposits from users on that branch run on the super
    // admin's PayMultiGateway account; otherwise the platform keys
    // (owner-set, else env) are used.
    private String secretKeyFor(User user) {
        if (user != null) {
            try {
                var saId = gatewayService.resolveBranchSuperAdmin(user);
                if (saId.isPresent()) {
                    var branch = gatewayService.branchPayMultiSecretKey(saId.get());
                    if (branch.isPresent()) return branch.get();
                }
            } catch (Exception e) {
                log.warn("PayMulti key resolution fell back to platform key: {}", e.getMessage());
            }
        }
        var platform = gatewayService.platformPayMultiSecretKey();
        if (platform.isPresent()) return platform.get();
        return secretKey;
    }

    private String secretKeyForUserId(UUID userId) {
        try {
            var saId = gatewayService.resolveBranchSuperAdminId(userId);
            if (saId.isPresent()) {
                var branch = gatewayService.branchPayMultiSecretKey(saId.get());
                if (branch.isPresent()) return branch.get();
            }
        } catch (Exception e) {
            log.warn("PayMulti webhook key resolution fell back to platform key: {}", e.getMessage());
        }
        var platform = gatewayService.platformPayMultiSecretKey();
        if (platform.isPresent()) return platform.get();
        return secretKey;
    }

    private String webhookSecretForUserId(UUID userId) {
        try {
            var saId = gatewayService.resolveBranchSuperAdminId(userId);
            if (saId.isPresent()) {
                var branch = gatewayService.branchPayMultiWebhookSecret(saId.get());
                if (branch.isPresent()) return branch.get();
            }
        } catch (Exception e) {
            log.warn("PayMulti webhook secret resolution fell back to platform secret: {}", e.getMessage());
        }
        var platform = gatewayService.platformPayMultiWebhookSecret();
        if (platform.isPresent()) return platform.get();
        return webhookSecret;
    }

    // ─── Wallet crediting ─────────────────────────────────────────────────────

    /**
     * Normalises a PayMultiGateway retrieve response to our own status
     * shape. Statuses: requires_payment_method, processing, succeeded,
     * failed, canceled, partially_refunded, refunded. "succeeded" (and
     * the refund-after-success states) is the only success. "failed" /
     * "canceled" are terminal failures. next_action.type "otp" means
     * the customer must enter an SMS code. Anything unrecognised stays
     * pending — never defaults to success.
     */
    private Map<String, Object> verifyResult(Map<String, Object> response, String ref) {
        var raw = response.get("status") != null ? String.valueOf(response.get("status")) : null;
        if (raw == null && response.get("data") instanceof Map<?, ?> dm) {
            raw = ((Map<String, Object>) dm).get("status") != null
                    ? String.valueOf(((Map<String, Object>) dm).get("status")) : null;
        }
        String status;
        if ("succeeded".equalsIgnoreCase(raw) || "success".equalsIgnoreCase(raw) || "SUCCESS".equalsIgnoreCase(raw)
                || "partially_refunded".equalsIgnoreCase(raw) || "refunded".equalsIgnoreCase(raw)) {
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
            return t != null && "otp".equalsIgnoreCase(String.valueOf(t));
        }
        return false;
    }

    /**
     * The PRINCIPAL the wallet is credited — read from the payment
     * metadata stored at create time (metadata.principal). The charged
     * total (response amount) is principal + fee, so crediting it
     * would over-credit. Fallback: derive principal = total /
     * (1 + fee rate) for the currency, rounded to the minor unit.
     */
    private BigDecimal extractPrincipal(Map<String, Object> response) {
        var meta = metadataOf(response);
        if (meta != null && meta.get("principal") != null) {
            try {
                return new BigDecimal(String.valueOf(meta.get("principal")))
                        .setScale(2, RoundingMode.HALF_UP);
            } catch (Exception ignored) { }
        }
        // Fallback: derive from the charged total.
        Object raw = response.get("amount");
        if (raw == null && response.get("data") instanceof Map<?, ?> dm) {
            raw = ((Map<String, Object>) dm).get("amount");
        }
        if (raw == null) return null;
        try {
            var total = new BigDecimal(String.valueOf(raw))
                    .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
            var rate = feeRateFor(extractCurrency(response));
            return total.divide(BigDecimal.ONE.add(rate), 2, RoundingMode.HALF_UP);
        } catch (Exception e) {
            return null;
        }
    }

    private boolean creditFromVerified(UUID userId, String ref, Map<String, Object> retrieved) {
        var principal = extractPrincipal(retrieved);
        if (principal == null) {
            log.error("[PayMulti][credit] Retrieve response missing principal ref='{}'", ref);
            throw ApiException.badRequest("Invalid retrieve response from PayMultiGateway.");
        }
        if (principal.signum() <= 0) {
            log.error("[PayMulti][credit] Non-positive principal={} ref='{}'", principal, ref);
            return false;
        }

        // Full principal is credited; the customer paid the fee on top,
        // so the fee never comes out of the wallet.
        return handleDeposit(userId, ref, principal, extractCurrency(retrieved), retrieved);
    }

    private boolean handleDeposit(UUID userId, String ref, BigDecimal amount, String currency,
                                  Map<String, Object> retrieved) {
        log.info("[PayMulti][handleDeposit] START — userId='{}' amount={} currency='{}' ref='{}'",
                userId, amount, currency, ref);

        // Recorded exactly as the API returns it, in the payment's own
        // currency: principal is the credited amount; fee / net / the
        // fee_details split ride in the transaction metadata so Ghana and
        // Nigeria rows carry the same record. Minor units (kobo/pesewas)
        // are converted once, here — never silently re-based.
        var meta = new LinkedHashMap<String, Object>();
        meta.put("provider", "paymulti");
        meta.put("channel", "NGN".equalsIgnoreCase(currency) ? "bank_transfer" : "mobile_money");
        meta.put("reference", ref);
        meta.put("currency", currency == null ? "GHS" : currency);
        var fee = extractMinorMoney(retrieved, "fee");
        if (fee != null) meta.put("fee", fee);
        var net = extractMinorMoney(retrieved, "net");
        if (net != null) meta.put("net", net);
        var feeDetails = feeDetailsOf(retrieved);
        if (feeDetails != null) meta.put("fee_details", feeDetails);

        try {
            walletService.credit(userId, amount, TxKind.DEPOSIT, ref, meta);
            log.info("[PayMulti][handleDeposit] CREDITED {} {} — userId='{}' ref='{}'",
                    currency, amount, userId, ref);

        } catch (ApiException ex) {
            if (ex.getStatus().value() == 409) {
                log.info("[PayMulti][handleDeposit] Duplicate ref='{}' — already credited, skipping", ref);
                return false;
            }
            log.error("[PayMulti][handleDeposit] credit FAILED — userId='{}' ref='{}' — {}",
                    userId, ref, ex.getMessage(), ex);
            throw ex;
        }

        try {
            referralService.attributeCommission(userId, amount);
        } catch (Exception ex) {
            // Commission failure must NEVER roll back the deposit
            log.error("[PayMulti][handleDeposit] Commission FAILED (non-blocking) — userId='{}' — {}",
                    userId, ex.getMessage(), ex);
        }
        return true;
    }

    // ─── PayMultiGateway API calls ────────────────────────────────────────────

    private Map<String, Object> payMultiRetrieve(String paymentId, String key) {
        if (paymentId == null || paymentId.isBlank())
            throw ApiException.badRequest("Invalid payment id.");
        // v255: every retrieve refreshes the last-known state the status
        // poll answers from — one write site for status, verifier and webhook.
        var result = callPayMulti(HttpMethod.GET, "/payments/" + paymentId, null, true, "retrieve", key, null);
        LAST_KNOWN.put(paymentId, new LastKnown(result, Instant.now()));
        return result;
    }

    private static class UpstreamException extends RuntimeException {
        final int status;
        final String body;
        UpstreamException(int status, String body) {
            super("PayMultiGateway returned " + status + ": " + body);
            this.status = status;
            this.body = body;
        }
    }

    /** Bearer-auth call (server-to-server). Idempotency-Key only on POSTs that pass one. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> callPayMulti(HttpMethod method, String path, Object body,
                                             boolean auth, String tag, String key, String idempotencyKey) {
        if (auth && (key == null || key.isBlank())) {
            throw ApiException.badRequest("PayMultiGateway is not set up for this branch yet — save your PayMultiGateway secret key in the Gateways tab, or ask the platform owner to set the platform key.");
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
                            log.error("[PayMulti][{}] HTTP error — path='{}' status={} body='{}'",
                                    tag, path, r.statusCode().value(), b);
                            return (Throwable) new UpstreamException(r.statusCode().value(), b);
                        }))
                .bodyToMono(Map.class)
                .timeout("retrieve".equals(tag) ? VERIFY_TIMEOUT : TIMEOUT);

        // Retry only idempotent GETs, and only on network/timeout/5xx/429.
        // Never retry POSTs (a retried create would need the same
        // Idempotency-Key; the frontend retries instead).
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
                // 402 card_error / otp_rejected — keep the provider's
                // named error verbatim.
                throw new ApiException(extractErrorMessage(e.body), HttpStatus.PAYMENT_REQUIRED);
            }
            if (e.status == 409) {
                // 409 invalid_state (already processing) /
                // idempotency_key_reused — verbatim, so the frontend can
                // tell "already processing" apart from a validation error.
                throw new ApiException(extractErrorMessage(e.body), HttpStatus.CONFLICT);
            }
            if (e.status == 429) {
                // 429 rate_limited — 100 requests per 10s per key.
                throw new ApiException(extractErrorMessage(e.body), HttpStatus.TOO_MANY_REQUESTS);
            }
            if (e.status >= 400 && e.status < 500) throw ApiException.badRequest(extractErrorMessage(e.body));
            var detail = extractErrorMessage(e.body);
            throw new ApiException("PayMultiGateway is currently unavailable (upstream HTTP " + e.status
                    + (detail == null || detail.isBlank() ? "" : ": " + detail) + "). Please try again.", HttpStatus.BAD_GATEWAY);
        } catch (Exception e) {
            log.error("[PayMulti][{}] call failed — {}", tag, e.getMessage(), e);
            throw upstreamUnavailable(e);
        }

        if (result == null) throw new ApiException("PayMultiGateway returned an empty response. Please try again.", HttpStatus.BAD_GATEWAY);
        return result;
    }

    /** PayMultiGateway errors look like { "error": { "type": "...",
     *  "code": "...", "message": "..." } }. The code is kept in the
     *  returned message ("code: message") so a failure names itself in
     *  the frontend error and in the SA diagnostics — the message alone
     *  is often vague. Never flattened to a generic 400. */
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
            if (parsed.get("message") != null) return parsed.get("message").toString();
            if (parsed.get("detail") != null) return parsed.get("detail").toString();
        } catch (Exception ignored) { }
        if (rawBody != null && !rawBody.isBlank() && rawBody.length() < 200) return rawBody.trim();
        return "Payment request was rejected.";
    }

    // ─── Response-shape helpers (defensive: shapes per the PayMultiGateway docs) ─

    @SuppressWarnings("unchecked")
    private Map<String, Object> metadataOf(Map<String, Object> response) {
        Object meta = response.get("metadata");
        if (meta == null && response.get("data") instanceof Map<?, ?> dm) {
            meta = ((Map<String, Object>) dm).get("metadata");
        }
        if (meta instanceof Map<?, ?> mm) return (Map<String, Object>) mm;
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> nextActionOf(Map<String, Object> response) {
        Object na = response.get("next_action");
        if (na == null && response.get("data") instanceof Map<?, ?> dm) {
            na = ((Map<String, Object>) dm).get("next_action");
        }
        if (na instanceof Map<?, ?> nam) return (Map<String, Object>) nam;
        return null;
    }

    /**
     * The NG bank-transfer details from a next_action:
     * {type: "bank_transfer", bank, account_number, account_name,
     * expires_at, url}. Null unless the action really is a transfer.
     */
    private Map<String, Object> bankTransferOf(Map<String, Object> nextAction) {
        if (nextAction == null) return null;
        var t = nextAction.get("type");
        if (t == null || !"bank_transfer".equalsIgnoreCase(String.valueOf(t))) return null;
        var out = new LinkedHashMap<String, Object>();
        out.put("type", "bank_transfer");
        if (nextAction.get("bank") != null) out.put("bank", String.valueOf(nextAction.get("bank")));
        if (nextAction.get("account_number") != null) out.put("account_number", String.valueOf(nextAction.get("account_number")));
        if (nextAction.get("account_name") != null) out.put("account_name", String.valueOf(nextAction.get("account_name")));
        if (nextAction.get("expires_at") != null) out.put("expires_at", String.valueOf(nextAction.get("expires_at")));
        if (nextAction.get("url") != null) out.put("url", String.valueOf(nextAction.get("url")));
        return out;
    }

    /** Our DEP_ reference, as stored on the PayMultiGateway payment. */
    @SuppressWarnings("unchecked")
    private String extractPaymentReference(Map<String, Object> response) {
        Object ref = response.get("reference");
        if (ref == null && response.get("data") instanceof Map<?, ?> dm) {
            ref = ((Map<String, Object>) dm).get("reference");
        }
        var meta = metadataOf(response);
        if (ref == null && meta != null) ref = meta.get("reference");
        return ref != null ? String.valueOf(ref) : null;
    }

    /** Minor-unit money field (kobo/pesewas) → major units, or null when absent. */
    @SuppressWarnings("unchecked")
    private BigDecimal extractMinorMoney(Map<String, Object> response, String key) {
        Object raw = response.get(key);
        if (raw == null && response.get("data") instanceof Map<?, ?> dm) {
            raw = ((Map<String, Object>) dm).get(key);
        }
        if (raw == null) return null;
        try {
            return new BigDecimal(String.valueOf(raw))
                    .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        } catch (Exception e) {
            return null;
        }
    }

    /** The provider's fee split (network / platform) exactly as returned, or null. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> feeDetailsOf(Map<String, Object> response) {
        Object fd = response.get("fee_details");
        if (fd == null && response.get("data") instanceof Map<?, ?> dm) {
            fd = ((Map<String, Object>) dm).get("fee_details");
        }
        return fd instanceof Map<?, ?> ? (Map<String, Object>) fd : null;
    }

    private String extractCurrency(Map<String, Object> response) {
        Object cur = response.get("currency");
        if (cur == null && response.get("data") instanceof Map<?, ?> dm) {
            cur = ((Map<String, Object>) dm).get("currency");
        }
        return cur != null ? String.valueOf(cur) : null;
    }

    @SuppressWarnings("unchecked")
    private String extractFailureCode(Map<String, Object> response) {
        Object fc = response.get("failure_code");
        if (fc == null) fc = response.get("failureCode");
        if (fc == null && response.get("data") instanceof Map<?, ?> dm) {
            var d = (Map<String, Object>) dm;
            fc = d.get("failure_code");
            if (fc == null) fc = d.get("failureCode");
        }
        if (fc == null && response.get("last_payment_error") instanceof Map<?, ?> lpe) {
            fc = ((Map<String, Object>) lpe).get("code");
        }
        return fc != null ? String.valueOf(fc) : null;
    }

    /** User-facing failure line: the provider's named failure code first, verbatim. */
    private String failureMessage(Map<String, Object> retrieved) {
        var fc = extractFailureCode(retrieved);
        if (fc != null && !fc.isBlank()) {
            if ("transfer_expired".equalsIgnoreCase(fc)) {
                return "transfer_expired: This bank account has expired. Get a new account below — no money left your account.";
            }
            return fc + ": Payment failed or was cancelled. No money left your account.";
        }
        return "Payment failed or was cancelled. No money left your account.";
    }

    /** The principal stored in a webhook payload's payment metadata (for the amount check). */
    @SuppressWarnings("unchecked")
    private BigDecimal extractPrincipalFromPayload(Map<String, Object> payload) {
        Map<String, Object> payment = null;
        if (payload.get("data") instanceof Map<?, ?> dm) {
            var data = (Map<String, Object>) dm;
            if (data.get("object") instanceof Map<?, ?> om) payment = (Map<String, Object>) om;
            else payment = data;
        }
        if (payment == null) return null;
        var meta = payment.get("metadata");
        if (meta instanceof Map<?, ?> mm) {
            var p = ((Map<String, Object>) mm).get("principal");
            if (p != null) {
                try { return new BigDecimal(String.valueOf(p)).setScale(2, RoundingMode.HALF_UP); }
                catch (Exception ignored) { }
            }
        }
        return null;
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
     * Finds our DEP_ reference in a PayMultiGateway webhook payload.
     * Looks in data.object.reference, data.object.metadata.reference,
     * data.reference, data.metadata.reference, top-level reference.
     */
    @SuppressWarnings("unchecked")
    private String extractReference(Map<String, Object> payload) {
        if (payload == null) return null;
        if (payload.get("data") instanceof Map<?, ?> dm) {
            var data = (Map<String, Object>) dm;
            if (data.get("object") instanceof Map<?, ?> om) {
                var obj = (Map<String, Object>) om;
                if (obj.get("reference") != null && !obj.get("reference").toString().isBlank())
                    return obj.get("reference").toString().trim();
                if (obj.get("metadata") instanceof Map<?, ?> mm) {
                    var meta = (Map<String, Object>) mm;
                    if (meta.get("reference") != null && !meta.get("reference").toString().isBlank())
                        return meta.get("reference").toString().trim();
                }
            }
            if (data.get("reference") != null && !data.get("reference").toString().isBlank())
                return data.get("reference").toString().trim();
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
     * Finds the PayMultiGateway payment id (pay_...) in a webhook
     * payload. Looks in data.object.id, data.id, top-level id.
     */
    @SuppressWarnings("unchecked")
    private String extractPaymentId(Map<String, Object> payload) {
        if (payload == null) return null;
        if (payload.get("data") instanceof Map<?, ?> dm) {
            var data = (Map<String, Object>) dm;
            if (data.get("object") instanceof Map<?, ?> om) {
                var obj = (Map<String, Object>) om;
                if (obj.get("id") != null && !obj.get("id").toString().isBlank())
                    return obj.get("id").toString().trim();
            }
            if (data.get("id") != null && !data.get("id").toString().isBlank())
                return data.get("id").toString().trim();
        }
        if (payload.get("id") != null && !payload.get("id").toString().isBlank())
            return payload.get("id").toString().trim();
        return null;
    }

    /** The webhook event id, for at-least-once dedupe. */
    @SuppressWarnings("unchecked")
    private String extractEventId(Map<String, Object> payload) {
        if (payload == null) return null;
        if (payload.get("id") != null && !payload.get("id").toString().isBlank()
                && !payload.get("id").toString().startsWith("pay_"))
            return payload.get("id").toString().trim();
        if (payload.get("event_id") != null && !payload.get("event_id").toString().isBlank())
            return payload.get("event_id").toString().trim();
        return null;
    }

    // ─── Validation helpers ─────────────────────────────────────────────────

    private BigDecimal extractValidAmount(Map<String, Object> req, boolean ng) {
        var raw = req.get("amount");
        if (raw == null) throw ApiException.badRequest("amount is required.");
        BigDecimal amount;
        try { amount = new BigDecimal(raw.toString()); }
        catch (NumberFormatException e) { throw ApiException.badRequest("amount must be a valid number."); }
        amount = amount.setScale(2, RoundingMode.HALF_UP);
        if (ng) {
            if (amount.compareTo(MIN_NGN) < 0)
                throw ApiException.badRequest("Minimum deposit is ₦" + MIN_NGN.stripTrailingZeros().toPlainString());
        } else {
            if (amount.compareTo(minDepositGh) < 0)
                throw ApiException.badRequest("Minimum deposit is GH₵ " + minDepositGh);
        }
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
            log.warn("[PayMulti] phone prefix='{}' not in known Ghana MoMo ranges", p);
    }

    /** Maps a Ghana prefix to PayMultiGateway's network enum; null = caller must pick. */
    private String networkForPrefix(String prefix) {
        if (MTN_GH_PREFIXES.contains(prefix)) return "MTN";
        if (VOD_GH_PREFIXES.contains(prefix)) return "TELECEL";
        if (ATL_GH_PREFIXES.contains(prefix)) return "AIRTELTIGO";
        return null;
    }

    /** Accepts MTN/TELECEL/AIRTELTIGO/GMONEY (and common aliases); null when unrecognised. */
    private String normalizeNetwork(String raw) {
        var v = raw.trim().toUpperCase().replace("-", "").replace(" ", "");
        if (v.equals("MTN")) return "MTN";
        if (v.equals("TELECEL") || v.equals("VODAFONE") || v.equals("VOD")) return "TELECEL";
        if (v.equals("AIRTELTIGO") || v.equals("AIRTEL") || v.equals("TIGO") || v.equals("AT")) return "AIRTELTIGO";
        if (v.equals("GMONEY") || v.equals("G") || v.equals("GTBANKMONEY")) return "GMONEY";
        return null;
    }

    private String customerNameOf(User user) {
        var name = ((user.getFirstName() == null ? "" : user.getFirstName().trim()) + " "
                + (user.getLastName() == null ? "" : user.getLastName().trim())).trim();
        if (!name.isBlank()) return name;
        if (user.getEmail() != null && !user.getEmail().isBlank()) return user.getEmail().trim();
        return "7UP BET User";
    }

    // ─── Signature ──────────────────────────────────────────────────────────

    /**
     * PayMultiGateway webhook signature: header PayMulti-Signature is
     * "t=<unix>,v1=HMAC-SHA256(secret, t + '.' + raw body)". Parses t
     * and v1, rejects timestamps older than 5 minutes, recomputes,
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
            long ageSeconds = Instant.now().getEpochSecond() - ts;
            if (ageSeconds < 0) ageSeconds = -ageSeconds;
            if (ageSeconds > SIGNATURE_MAX_AGE_SECONDS) return false;
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            var payload = t + "." + new String(rawBody, StandardCharsets.UTF_8);
            var computed = HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
            return MessageDigest.isEqual(
                    computed.getBytes(StandardCharsets.UTF_8),
                    v1.toLowerCase().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.error("[PayMulti][verifySignature] HMAC error", e);
            return false;
        }
    }

    private String maskPhone(String phone) {
        if (phone == null || phone.length() < 7) return "***";
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 3);
    }
}
