package com.speedbet.api.payment.kevpay;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.gateway.GatewaySecretCrypto;
import com.speedbet.api.gateway.GatewayService;
import com.speedbet.api.gateway.GatewayService.KevPayCredentials;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRole;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * kevPay Ghana MoMo direct-push deposits (v289), own UI — no hosted
 * checkout, no gateway label user-side. Frontend contract:
 *   POST /api/deposits/kevpay/init   {amount, phone, network}
 *     -> {reference, status: prompt|otp|failed, amount, totalAmount,
 *         fee, accountName, message, errorCode, credited}
 *   POST /api/deposits/kevpay/otp    {reference, otp}
 *     -> {reference, status: prompt|otp|failed, message verbatim, ...}
 *   GET  /api/deposits/kevpay/status?reference=
 *     -> {reference, status: pending|succeeded|failed, message, ...}
 * (The /api/wallet/deposit/kevpay/* aliases mirror the other Ghana
 * gateways.) Init runs create-intent (pesewas, Bearer,
 * Idempotency-Key) -> prepare (account name, may be null) -> momo
 * (prompt; next_action submit_otp collects the code first).
 * Selected = active: init only when the branch's selected Ghana
 * gateway is KEVPAY, never substituted; status/OTP stay open
 * mid-payment if the SA switches. Credit once only on a verified
 * succeeded checkout read + our reference + merchant_amount ==
 * requested pesewas + GHS; the wallet credits the requested amount
 * in full (customer fee on top, shown as totalAmount/fee).
 * unknown/processing = pending, never failed, never re-charged;
 * background reconcile polls like ZentPay. The client secret is
 * stored encrypted server-side and never sent to the browser.
 * Webhook POST /api/webhooks/kevpay verifies X-KevPay-Signature
 * (HMAC-SHA256 whsec_, "t.rawBody", 300s window, constant-time),
 * dedupes event.id, discards lower sequences, and re-queries the
 * checkout status before any credit.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class KevPayDepositController {

    private static final Pattern REF_PATTERN = Pattern.compile("^DEP_([0-9a-f]{32})_[0-9a-f]{12}$");
    private static final Set<String> NETWORKS = Set.of("MTN", "TELECEL", "AIRTELTIGO");
    /** A created-but-never-prompted intent older than this is dead. */
    private static final Duration CREATED_EXPIRY = Duration.ofMinutes(15);
    private static final Duration RECONCILE_LOOKBACK = Duration.ofHours(24);
    private static final int RECONCILE_BATCH = 50;
    /** v293: wait before the ONE same-key create replay. */
    private static final long CREATE_RECOVERY_WAIT_MS = 2_500;
    /** v293: min gap between status-poll create-resume replays. */
    private static final long RESUME_MIN_GAP_MS = 5_000;
    private final java.util.concurrent.ConcurrentHashMap<String, Long>
            resumeAttempts = new java.util.concurrent.ConcurrentHashMap<>();

    private final WalletService walletService;
    private final ReferralService referralService;
    private final GatewayService gatewayService;
    private final KevPayPendingPaymentRepository pendingRepo;
    private final KevPayClient client;

    // Same env secret that encrypts gateway credentials; encrypts
    // the stored client secret at rest.
    @Value("${GATEWAY_KEY_SECRET:}")
    private String gatewayKeySecret;

    // ═══════════════════════════════════════════════════════════════════
    // Init — POST /api/deposits/kevpay/init {amount, phone, network}
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping({"/api/deposits/kevpay/init", "/api/wallet/deposit/kevpay/init"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> init(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        long initT0 = System.nanoTime();
        gatewayService.requireDepositsEnabled(user);
        gatewayService.requireGhGatewayNotManual(user); // v297
        // Selected = active: kevPay only starts a deposit when it is
        // the branch's selected Ghana gateway — never substituted.
        var selectedGh = gatewayService.selectedGhGatewayFor(user);
        if (!"KEVPAY".equals(selectedGh)) {
            log.warn("[7UP-KP][init] rejected userId={} selectedGh={} — not the selected gateway",
                    user.getId(), selectedGh);
            throw ApiException.badRequest("Deposits are not live yet.");
        }
        var amount = extractValidAmount(user, req);
        var network = req.get("network") == null ? ""
                : req.get("network").toString().trim().toUpperCase();
        if (!NETWORKS.contains(network)) {
            throw ApiException.badRequest("Choose MTN, Telecel or AirtelTigo.");
        }
        var phone0 = KevPayClient.ghana0(
                req.get("phone") == null ? user.getPhone() : req.get("phone").toString());
        if (phone0 == null) {
            throw ApiException.badRequest("Enter a valid Ghana MoMo number.");
        }
        var email = user.getEmail() == null ? null : user.getEmail().trim();
        if (!KevPayClient.validEmail(email)) {
            throw ApiException.badRequest(
                    "Add a valid email to your account to deposit.");
        }
        var creds = gatewayService.kevPayCredentialsFor(user);
        if (!creds.usable()) {
            throw ApiException.badRequest("Deposits are not live yet.");
        }
        var pending = pendingRepo.save(KevPayPendingPayment.builder()
                .reference(buildReference(user.getId()))
                .userId(user.getId())
                .amount(amount)
                .currency("GHS")
                .network(network)
                .phoneNumber(phone0)
                .customerEmail(email)
                .idempotencyKey(UUID.randomUUID().toString())
                .status("PENDING")
                .credentialSource(creds.source())
                .apiUrl(creds.apiUrl())
                .build());
        long pesewas = KevPayClient.pesewas(amount);
        log.info("[7UP-KP][init] request userId={} ref='{}' amount={} GHS pesewas={} network={} phone=***{} source={} mode={} apiUrl={} freshIdempotencyKey={}",
                user.getId(), pending.getReference(), amount, pesewas, network,
                phone0.substring(phone0.length() - 4), creds.source(), creds.mode(),
                creds.apiUrl(), KevPayClient.keySuffix(pending.getIdempotencyKey()));

        // 1. Create the intent (idempotent: one retry on a network
        // failure with the SAME key+body returns the stored intent).
        var intentBody = KevPayClient.intentBody(pesewas, pending.getReference(),
                phone0, email, network);
        KevPayClient.CallResult created;
        try {
            created = createIntent(creds, intentBody, pending);
        } catch (ApiException e) {
            // No prompt can exist yet (prepare/momo not called), so a
            // plain failure is safe — nothing was charged.
            log.warn("[7UP-KP][init] create unreachable ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            markFailed(pending, "Could not start the payment. Try again.");
            return ResponseEntity.ok(ApiResponse.ok(
                    failedShape(pending, "Could not start the payment. Try again.")));
        }
        if (!is2xx(created.status())) {
            if (KevPayClient.stillProcessing(created)) {
                // v293: create still processing at the provider even
                // after the recovery replay — NOT a failure, no
                // prompt exists yet and nothing was charged. The
                // wait card polls; status resume replays the same
                // key+body (stored response) then sends the prompt.
                log.warn("[7UP-KP][create] still-processing after recovery ref='{}' key={} — wait card polls, status resume will replay",
                        pending.getReference(),
                        KevPayClient.keySuffix(pending.getIdempotencyKey()));
                return ResponseEntity.ok(ApiResponse.ok(promptShape(pending,
                        "Still confirming your payment. Do not pay again.")));
            }
            return ResponseEntity.ok(ApiResponse.ok(
                    providerFailed(pending, created, "Could not start the payment.")));
        }
        var intentId = KevPayClient.str(created.body(), "id");
        var clientSecret = KevPayClient.str(created.body(), "client_secret");
        var merchantAmount = KevPayClient.decimal(created.body(), "merchant_amount");
        var totalPesewas = KevPayClient.decimal(created.body(), "amount");
        var feePesewas = KevPayClient.decimal(created.body(), "fee_charged_to_customer");
        log.info("[7UP-KP][create] ref='{}' intentId='{}' status={} amount={} merchant_amount={} fee_charged_to_customer={}",
                pending.getReference(), intentId, KevPayClient.statusOf(created.body()),
                totalPesewas, merchantAmount, feePesewas);
        log.info("[7UP-KP][create] intent created ref={} httpStatus={} status={} elapsedMs={} (since init request)",
                maskRef(pending.getReference()), created.status(),
                KevPayClient.statusOf(created.body()), msSince(initT0));
        if (intentId == null || clientSecret == null) {
            markFailed(pending, "Could not start the payment. Try again.");
            return ResponseEntity.ok(ApiResponse.ok(
                    failedShape(pending, "Could not start the payment. Try again.")));
        }
        if (merchantAmount != null
                && merchantAmount.compareTo(BigDecimal.valueOf(pesewas)) != 0) {
            var reason = "Confirmed amount differs for this deposit"
                    + " — not started. Contact support.";
            log.error("[7UP-KP][create] MISMATCH ref='{}' merchant_amount={} expectedPesewas={} — not prompting",
                    pending.getReference(), merchantAmount, pesewas);
            markFailed(pending, reason);
            return ResponseEntity.ok(ApiResponse.ok(failedShape(pending, reason)));
        }
        pending.setProviderIntentId(intentId);
        try {
            pending.setClientSecretEncrypted(encryptClientSecret(clientSecret));
        } catch (Exception e) {
            log.error("[7UP-KP][init] could not store client secret ref='{}'", pending.getReference());
            markFailed(pending, "Deposits are not live yet.");
            return ResponseEntity.ok(ApiResponse.ok(
                    failedShape(pending, "Deposits are not live yet.")));
        }
        if (totalPesewas != null) {
            pending.setTotalAmount(KevPayClient.cedis(totalPesewas.longValue()));
            pending.setFeeAmount(pending.getTotalAmount().subtract(amount));
        } else if (feePesewas != null) {
            pending.setFeeAmount(KevPayClient.cedis(feePesewas.longValue()));
            pending.setTotalAmount(amount.add(pending.getFeeAmount()));
        }
        pending.setProviderStatus(KevPayClient.statusOf(created.body()));
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);

        // 2. Momo — send the prompt DIRECTLY (v292 speed). The
        // intent already carries phone+network and the momo body
        // carries both, so the prepare account-name lookup round
        // trip is skipped (doc: both POSTs fall back to the intent
        // number; prepare never refuses and the prompt is the final
        // check). Network failure = unknown: the prompt may be out;
        // stay pending, poll settles, never resend.
        var checkoutBody = Map.<String, Object>of("phone", phone0, "network", network);
        KevPayClient.CallResult momo;
        try {
            momo = checkoutCall(pending, HttpMethod.POST, "/momo",
                    checkoutBody, "momo");
        } catch (ApiException e) {
            log.warn("[7UP-KP][momo] unknown outcome ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(promptShape(pending,
                    "Still confirming your payment. Do not pay again.")));
        }
        // Definitive rejection that names the missing account check
        // (no prompt was sent): run prepare once, then momo once.
        // Any other rejection stays verbatim in applyMomo.
        if (!is2xx(momo.status()) && momo.status() != 409 && momo.status() != 410) {
            var code = KevPayClient.errorCode(momo.body());
            var msg = KevPayClient.errorMessage(momo.body());
            var hint = ((code == null ? "" : code) + " "
                    + (msg == null ? "" : msg)).toLowerCase();
            if (hint.contains("prepare") || hint.contains("phone_required")
                    || hint.contains("consent") || hint.contains("account check")) {
                log.warn("[7UP-KP][momo] rejected ref='{}' HTTP {} code={} — prepare fallback once",
                        pending.getReference(), momo.status(), code);
                try {
                    var prepared = checkoutCall(pending, HttpMethod.POST,
                            "/prepare", checkoutBody, "prepare");
                    var accountName = KevPayClient.str(prepared.body(), "account_name");
                    if (accountName != null) pending.setAccountName(accountName);
                    if (is2xx(prepared.status())) {
                        momo = checkoutCall(pending, HttpMethod.POST, "/momo",
                                checkoutBody, "momo");
                    }
                } catch (ApiException e) {
                    log.warn("[7UP-KP][prepare-fallback] unknown outcome ref='{}' — {}",
                            pending.getReference(), e.getMessage());
                    return ResponseEntity.ok(ApiResponse.ok(promptShape(pending,
                            "Still confirming your payment. Do not pay again.")));
                }
            }
        }
        log.info("[7UP-KP][init] click->prompt answer ref='{}' in {}ms (create+momo, prepare skipped)",
                pending.getReference(), (System.nanoTime() - initT0) / 1_000_000);
        log.info("[7UP-KP][momo] prompt answer ref={} httpStatus={} status={} next_action={} elapsedMs={} (waiting for PIN approval / OTP)",
                maskRef(pending.getReference()), momo.status(),
                KevPayClient.statusOf(momo.body()),
                KevPayClient.nextActionType(momo.body()), msSince(initT0));
        return ResponseEntity.ok(ApiResponse.ok(applyMomo(pending, momo, "init")));
    }

    /**
     * Create the intent. v293: on a network/timeout failure OR a
     * still-processing answer, wait briefly then replay ONCE with
     * the SAME Idempotency-Key + SAME body — the doc guarantees the
     * stored response back, never a second intent/charge. (Before:
     * the replay fired immediately, so a first create still
     * processing at kevPay answered "still being processed" and the
     * user saw Payment failed.) A brand-new deposit attempt always
     * carries a brand-new random key (init), never a reused one.
     */
    private KevPayClient.CallResult createIntent(KevPayCredentials creds,
            Map<String, Object> body, KevPayPendingPayment pending) {
        long t0 = System.nanoTime();
        KevPayClient.CallResult first = null;
        ApiException failure = null;
        try {
            first = client.call(HttpMethod.POST, creds.apiUrl(), "/v1/payment_intents",
                    body, creds.secretKey(), pending.getIdempotencyKey(), "create");
        } catch (ApiException e) {
            failure = e;
        }
        if (failure == null && !KevPayClient.stillProcessing(first)) return first;
        log.warn("[7UP-KP][create] {} ref='{}' key={} after {}ms — waiting {}ms, replaying ONCE same key+body",
                failure != null ? "unreachable (" + failure.getMessage() + ")"
                        : "still-processing",
                pending.getReference(),
                KevPayClient.keySuffix(pending.getIdempotencyKey()),
                (System.nanoTime() - t0) / 1_000_000, CREATE_RECOVERY_WAIT_MS);
        sleepQuiet(CREATE_RECOVERY_WAIT_MS);
        var replay = client.call(HttpMethod.POST, creds.apiUrl(), "/v1/payment_intents",
                body, creds.secretKey(), pending.getIdempotencyKey(), "create");
        log.info("[7UP-KP][create] recovery replay ref='{}' key={} -> HTTP {} stillProcessing={} total {}ms",
                pending.getReference(),
                KevPayClient.keySuffix(pending.getIdempotencyKey()),
                replay.status(), KevPayClient.stillProcessing(replay),
                (System.nanoTime() - t0) / 1_000_000);
        return replay;
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Applies a momo/validate response to the init/otp contract. */
    Map<String, Object> applyMomo(KevPayPendingPayment pending,
            KevPayClient.CallResult res, String tag) {
        var status = KevPayClient.statusOf(res.body());
        var nextAction = KevPayClient.nextActionType(res.body());
        log.info("[7UP-KP][{}] HTTP {} ref='{}' intentId='{}' status={} next_action={} errorCode={}",
                tag, res.status(), pending.getReference(),
                pending.getProviderIntentId(), status, nextAction,
                KevPayClient.errorCode(res.body()));
        if (!is2xx(res.status())) {
            if (KevPayClient.stillProcessing(res)) {
                // v293: an earlier request with this key is still
                // processing — the prompt may be on its way. Wait
                // and poll, never Payment failed, never re-prompt.
                log.warn("[7UP-KP][{}] still-processing ref='{}' HTTP {} — wait card polls",
                        tag, pending.getReference(), res.status());
                return promptShape(pending,
                        "Still confirming your payment. Do not pay again.");
            }
            var code = KevPayClient.errorCode(res.body());
            var message = KevPayClient.errorMessage(res.body());
            if (message == null || message.isBlank())
                message = "Could not start the payment.";
            if (res.status() == 409 || "already_submitted".equals(code)
                    || "payment_in_progress".equals(code)) {
                // A prompt is already out — poll, never a second charge.
                return promptShape(pending, "Approve the prompt on your phone.");
            }
            if ("otp".equals(tag) && res.status() != 410) {
                // OTP rejection (402 otp_invalid and friends): stay on
                // the code screen, provider message verbatim.
                var out = otpShape(pending, message);
                out.put("errorCode", code);
                out.put("otpError", true);
                return out;
            }
            markFailed(pending, message);
            var out = failedShape(pending, message);
            out.put("errorCode", code);
            return out;
        }
        if (status != null) pending.setProviderStatus(status);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        if ("succeeded".equals(status)) {
            // Never trust it from here — re-query and credit, then
            // the status poll reports succeeded.
            verifyAndCredit(pending);
            return promptShape(pending, "Approve the prompt on your phone.");
        }
        if ("failed".equals(status)) {
            var message = KevPayClient.errorMessage(res.body());
            if (message == null || message.isBlank())
                message = "Payment failed or was cancelled. No money left your account.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        if ("submit_otp".equals(nextAction))
            return otpShape(pending, "Enter the code sent to your phone.");
        // processing / await_prompt / unknown: wait, never re-charge.
        return promptShape(pending, "Approve the prompt on your phone.");
    }

    // ═══════════════════════════════════════════════════════════════════
    // OTP — POST /api/deposits/kevpay/otp {reference, otp}
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping({"/api/deposits/kevpay/otp", "/api/wallet/deposit/kevpay/otp"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> otp(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        var ref = req.get("reference") != null ? req.get("reference").toString().trim()
                : (req.get("ref") == null ? "" : req.get("ref").toString().trim());
        assertReferenceBelongsTo(user, ref);
        var otp = req.get("otp") == null ? "" : req.get("otp").toString().trim();
        if (otp.isBlank()) throw ApiException.badRequest("Enter the code sent to your phone.");
        var pending = pendingRepo.findByReference(ref)
                .orElseThrow(() -> ApiException.badRequest("Unknown reference."));
        if ("SUCCESS".equals(pending.getStatus()))
            return ResponseEntity.ok(ApiResponse.ok(promptShape(pending, "Payment successful.")));
        if ("FAILED".equals(pending.getStatus()))
            return ResponseEntity.ok(ApiResponse.ok(failedShape(pending,
                    pending.getFailureReason() != null ? pending.getFailureReason()
                            : "Payment failed or was cancelled. No money left your account.")));
        long otpT0 = System.nanoTime();
        log.info("[7UP-KP][otp] submit ref='{}' intentId='{}' (code not logged)",
                ref, pending.getProviderIntentId());
        log.info("[7UP-KP][otp] OTP submitted ref={} (code not logged) — validating",
                maskRef(ref));
        KevPayClient.CallResult res;
        try {
            res = checkoutCall(pending, HttpMethod.POST, "/validate",
                    Map.of("otp", otp), "validate");
        } catch (ApiException e) {
            log.warn("[7UP-KP][otp] unknown outcome ref='{}' — {}", ref, e.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(promptShape(pending,
                    "Still confirming your payment. Do not pay again.")));
        }
        log.info("[7UP-KP][otp] validate answer ref={} httpStatus={} status={} next_action={} elapsedMs={}",
                maskRef(ref), res.status(), KevPayClient.statusOf(res.body()),
                KevPayClient.nextActionType(res.body()), msSince(otpT0));
        return ResponseEntity.ok(ApiResponse.ok(applyMomo(pending, res, "otp")));
    }

    // ═══════════════════════════════════════════════════════════════════
    // Status — GET /api/deposits/kevpay/status?reference=DEP_...
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping({"/api/deposits/kevpay/status", "/api/wallet/deposit/kevpay/status"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @RequestParam(value = "reference", required = false) String reference,
            @RequestParam(value = "ref", required = false) String refAlias) {
        var ref = reference != null && !reference.isBlank() ? reference.trim()
                : (refAlias == null ? "" : refAlias.trim());
        if (ref.isBlank()) throw ApiException.badRequest("reference is required.");
        assertReferenceBelongsTo(user, ref);
        var alreadyCredited = walletService.creditedDepositAmount(ref);
        if (alreadyCredited.isPresent()) {
            var pending = pendingRepo.findByReference(ref).orElse(null);
            var out = pending != null ? baseShape(pending)
                    : baseShape(ref, alreadyCredited.get());
            out.put("status", "succeeded");
            out.put("credited", false);
            out.put("message", "Payment was already processed.");
            return ResponseEntity.ok(ApiResponse.ok(out));
        }
        var pending = pendingRepo.findByReference(ref).orElse(null);
        if (pending == null) throw ApiException.badRequest("Unknown reference.");
        if ("SUCCESS".equals(pending.getStatus()))
            return ResponseEntity.ok(ApiResponse.ok(succeededShape(pending, false)));
        if ("FAILED".equals(pending.getStatus()))
            return ResponseEntity.ok(ApiResponse.ok(failedShape(pending,
                    pending.getFailureReason() != null ? pending.getFailureReason()
                            : "Payment failed or was cancelled. No money left your account.")));
        if (pending.getProviderIntentId() == null) {
            var resumed = resumeCreateIfNeeded(user, pending);
            if (resumed != null)
                return ResponseEntity.ok(ApiResponse.ok(resumed));
        }
        return ResponseEntity.ok(ApiResponse.ok(verifyAndCredit(pending)));
    }

    /**
     * v293 status resume: init answered the wait card because the
     * create was still processing (no intent stored yet). Replay
     * the create with the SAME key + SAME body (doc: stored
     * response, never a second intent), store the intent, then send
     * the prompt once. Throttled per reference; still-processing
     * stays on the wait card. Returns null to fall through to the
     * normal pending/expired handling.
     */
    Map<String, Object> resumeCreateIfNeeded(User user,
            KevPayPendingPayment pending) {
        long now = System.currentTimeMillis();
        var last = resumeAttempts.get(pending.getReference());
        if (last != null && now - last < RESUME_MIN_GAP_MS)
            return pendingShape(pending,
                    "Still confirming your payment. Do not pay again.");
        resumeAttempts.put(pending.getReference(), now);
        var creds = gatewayService.kevPayCredentialsFor(user);
        if (!creds.usable()) return null;
        long pesewas = KevPayClient.pesewas(pending.getAmount());
        var body = KevPayClient.intentBody(pesewas, pending.getReference(),
                pending.getPhoneNumber(), pending.getCustomerEmail(),
                pending.getNetwork());
        log.info("[7UP-KP][resume] replaying create ref='{}' key={}",
                pending.getReference(),
                KevPayClient.keySuffix(pending.getIdempotencyKey()));
        KevPayClient.CallResult created;
        try {
            created = createIntent(creds, body, pending);
        } catch (ApiException e) {
            log.warn("[7UP-KP][resume] create unreachable ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            return pendingShape(pending,
                    "Still confirming your payment. Do not pay again.");
        }
        if (KevPayClient.stillProcessing(created)) {
            log.warn("[7UP-KP][resume] still-processing ref='{}' — wait card keeps polling",
                    pending.getReference());
            return pendingShape(pending,
                    "Still confirming your payment. Do not pay again.");
        }
        if (!is2xx(created.status()))
            return providerFailed(pending, created, "Could not start the payment.");
        var intentId = KevPayClient.str(created.body(), "id");
        var clientSecret = KevPayClient.str(created.body(), "client_secret");
        var merchantAmount = KevPayClient.decimal(created.body(), "merchant_amount");
        if (intentId == null || clientSecret == null
                || (merchantAmount != null
                    && merchantAmount.compareTo(BigDecimal.valueOf(pesewas)) != 0)) {
            var reason = "Could not start the payment. Try again.";
            log.error("[7UP-KP][resume] bad create answer ref='{}' intentId={} merchant_amount={} expectedPesewas={}",
                    pending.getReference(), intentId, merchantAmount, pesewas);
            markFailed(pending, reason);
            return failedShape(pending, reason);
        }
        pending.setProviderIntentId(intentId);
        try {
            pending.setClientSecretEncrypted(encryptClientSecret(clientSecret));
        } catch (Exception e) {
            log.error("[7UP-KP][resume] could not store client secret ref='{}'",
                    pending.getReference());
            return pendingShape(pending,
                    "Still confirming your payment. Do not pay again.");
        }
        var totalPesewas = KevPayClient.decimal(created.body(), "amount");
        var feePesewas = KevPayClient.decimal(created.body(), "fee_charged_to_customer");
        if (totalPesewas != null) {
            pending.setTotalAmount(KevPayClient.cedis(totalPesewas.longValue()));
            pending.setFeeAmount(pending.getTotalAmount().subtract(pending.getAmount()));
        } else if (feePesewas != null) {
            pending.setFeeAmount(KevPayClient.cedis(feePesewas.longValue()));
            pending.setTotalAmount(pending.getAmount().add(pending.getFeeAmount()));
        }
        pending.setProviderStatus(KevPayClient.statusOf(created.body()));
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[7UP-KP][resume] intent stored ref='{}' intentId='{}' — sending prompt",
                pending.getReference(), intentId);
        log.info("[7UP-KP][resume] still-processing recovery: intent stored ref={} — sending momo prompt now",
                maskRef(pending.getReference()));
        var checkoutBody = Map.<String, Object>of(
                "phone", pending.getPhoneNumber(),
                "network", pending.getNetwork());
        try {
            var momo = checkoutCall(pending, HttpMethod.POST, "/momo",
                    checkoutBody, "momo");
            return applyMomo(pending, momo, "resume");
        } catch (ApiException e) {
            log.warn("[7UP-KP][resume] momo unknown outcome ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            return promptShape(pending,
                    "Still confirming your payment. Do not pay again.");
        }
    }

    /**
     * GET /v1/checkout/{id}?cs=, then credit only on the exact
     * verified succeeded, once only. failed fails plainly;
     * created/requires_action/processing/unknown stay pending
     * (unknown is never a failure and never re-charged).
     */
    Map<String, Object> verifyAndCredit(KevPayPendingPayment pending) {
        if ("SUCCESS".equals(pending.getStatus())) return succeededShape(pending, false);
        if (pending.getProviderIntentId() == null
                || pending.getClientSecretEncrypted() == null) {
            return pendingOrExpired(pending);
        }
        long statusT0 = System.nanoTime();
        KevPayClient.CallResult res;
        try {
            res = checkoutCall(pending, HttpMethod.GET, "", null, "status");
        } catch (ApiException e) {
            log.warn("[7UP-KP][status] unreachable ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            return pendingOrExpired(pending);
        }
        if (!is2xx(res.status())) {
            log.warn("[7UP-KP][status] HTTP {} ref='{}' errorCode={} detail='{}'",
                    res.status(), pending.getReference(),
                    KevPayClient.errorCode(res.body()),
                    KevPayClient.errorMessage(res.body()));
            if (res.status() == 410) {
                var message = KevPayClient.errorMessage(res.body());
                if (message == null || message.isBlank())
                    message = "Payment expired — it was not completed. No money left your account.";
                markFailed(pending, message);
                return failedShape(pending, message);
            }
            return pendingOrExpired(pending);
        }
        log.info("[7UP-KP][status] check ref={} httpStatus={} status={} next_action={} elapsedMs={}",
                maskRef(pending.getReference()), res.status(),
                KevPayClient.statusOf(res.body()),
                KevPayClient.nextActionType(res.body()), msSince(statusT0));
        return applyCheckoutStatus(pending, res.body());
    }

    /** Applies a checkout-status body: credit / fail / stay pending. */
    Map<String, Object> applyCheckoutStatus(KevPayPendingPayment pending,
            Map<String, Object> body) {
        var status = KevPayClient.statusOf(body);
        boolean dirty = status != null
                && !status.equals(pending.getProviderStatus());
        if (status != null) pending.setProviderStatus(status);
        var amountMinor = KevPayClient.decimal(body, "amount_minor");
        if (amountMinor != null && pending.getTotalAmount() == null) {
            pending.setTotalAmount(KevPayClient.cedis(amountMinor.longValue()));
            pending.setFeeAmount(pending.getTotalAmount().subtract(pending.getAmount()));
            dirty = true;
        }
        // v292: fast polls must not write the DB when nothing
        // changed (terminal paths save in creditOnce/markFailed).
        if (dirty) {
            pending.setUpdatedAt(Instant.now());
            pendingRepo.save(pending);
        }
        log.info("[7UP-KP][status] ref='{}' intentId='{}' status={} next_action={} amount_minor={} merchant_amount={} fee_charged_to_customer={}",
                pending.getReference(), pending.getProviderIntentId(), status,
                KevPayClient.nextActionType(body), amountMinor,
                KevPayClient.decimal(body, "merchant_amount"),
                KevPayClient.decimal(body, "fee_charged_to_customer"));

        if ("succeeded".equals(status)) {
            long pesewas = KevPayClient.pesewas(pending.getAmount());
            if (KevPayClient.checkoutCreditable(body, pesewas, pending.getReference())) {
                return creditOnce(pending, body);
            }
            var reason = "Confirmed amount differs for this deposit"
                    + " — not credited. Contact support.";
            log.error("[7UP-KP][credit] MISMATCH ref='{}' intentId='{}' merchant_amount={} expectedPesewas={} currency={} reference={} — NOT crediting",
                    pending.getReference(), pending.getProviderIntentId(),
                    KevPayClient.decimal(body, "merchant_amount"), pesewas,
                    KevPayClient.str(body, "currency"),
                    KevPayClient.str(body, "reference"));
            markFailed(pending, reason);
            return failedShape(pending, reason);
        }
        if ("failed".equals(status)) {
            var message = KevPayClient.errorMessage(body);
            if (message == null || message.isBlank())
                message = "Payment failed or was cancelled. No money left your account.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        // created / requires_action / processing / unknown: pending.
        return pendingOrExpired(pending);
    }

    /**
     * Only a never-prompted created intent expires locally.
     * processing/unknown/requires_action wait for the provider —
     * money may still move, so they are never failed here.
     */
    Map<String, Object> pendingOrExpired(KevPayPendingPayment pending) {
        if ("FAILED".equals(pending.getStatus()))
            return failedShape(pending, pending.getFailureReason() != null
                    ? pending.getFailureReason()
                    : "Payment failed or was cancelled. No money left your account.");
        var providerStatus = pending.getProviderStatus();
        boolean neverPrompted = pending.getProviderIntentId() == null
                || "created".equalsIgnoreCase(providerStatus == null ? "" : providerStatus);
        if (neverPrompted && pending.getCreatedAt() != null
                && pending.getCreatedAt().isBefore(Instant.now().minus(CREATED_EXPIRY))) {
            var message = "Payment expired — it was not completed. No money left your account.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        return pendingShape(pending, "Approve the prompt on your phone.");
    }

    private Map<String, Object> creditOnce(KevPayPendingPayment pending,
            Map<String, Object> verified) {
        long creditT0 = System.nanoTime();
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("provider", "kevpay");
        metadata.put("channel", "mobile_money");
        if (pending.getNetwork() != null) metadata.put("network", pending.getNetwork());
        metadata.put("reference", pending.getReference());
        if (pending.getProviderIntentId() != null)
            metadata.put("providerIntentId", pending.getProviderIntentId());
        metadata.put("currency", "GHS");
        metadata.put("source", pending.getCredentialSource());
        if (pending.getTotalAmount() != null)
            metadata.put("totalAmount", pending.getTotalAmount().toPlainString());
        if (pending.getFeeAmount() != null)
            metadata.put("customerFee", pending.getFeeAmount().toPlainString());
        try {
            walletService.credit(pending.getUserId(), pending.getAmount(),
                    TxKind.DEPOSIT, pending.getReference(), metadata);
        } catch (ApiException e) {
            if (e.getStatus() == HttpStatus.CONFLICT) {
                pending.setStatus("SUCCESS");
                if (pending.getCreditedAt() == null) pending.setCreditedAt(Instant.now());
                pending.setUpdatedAt(Instant.now());
                pendingRepo.save(pending);
                return succeededShape(pending, false);
            }
            throw e;
        }
        pending.setStatus("SUCCESS");
        pending.setCreditedAt(Instant.now());
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[7UP-KP][credit] CREDITED ref='{}' intentId='{}' amount={} GHS total={} fee={} source={} (requested in full, customer fee on top)",
                pending.getReference(), pending.getProviderIntentId(),
                pending.getAmount(), pending.getTotalAmount(),
                pending.getFeeAmount(), pending.getCredentialSource());
        log.info("[7UP-KP][credit] credit applied ref={} creditedAmount={} GHS total={} fee={} elapsedMs={}",
                maskRef(pending.getReference()), pending.getAmount(),
                pending.getTotalAmount(), pending.getFeeAmount(),
                msSince(creditT0));
        try {
            referralService.attributeCommission(pending.getUserId(), pending.getAmount());
        } catch (Exception e) {
            log.error("[7UP-KP] referral commission failed ref='{}': {}",
                    pending.getReference(), e.getMessage(), e);
        }
        return succeededShape(pending, true);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Webhook — POST /api/webhooks/kevpay (raw body)
    // X-KevPay-Signature: t=..,v1=hex HMAC-SHA256(whsec_, "t.rawBody"),
    // >300s rejected, constant-time, verified BEFORE processing
    // (branch/platform bundle resolved from the pending row).
    // X-KevPay-Event-Type: payment_intent.succeeded|failed. Body
    // {id evt_, type, sequence, data{intent_id, amount (requested
    // pesewas), amount_charged?, customer_fee?, currency, reference,
    // status}}. Dedupe on event.id, discard lower sequences, and
    // re-query the checkout status before any credit. 200 fast,
    // 401 bad signature.
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/webhooks/kevpay")
    public ResponseEntity<String> webhook(HttpServletRequest request,
                                          @RequestBody(required = false) String rawBody) {
        long webhookT0 = System.nanoTime();
        var signature = request.getHeader("X-KevPay-Signature");
        var payload = client.parseQuiet(rawBody);
        var eventId = KevPayClient.str(payload, "id");
        var eventType = KevPayClient.str(payload, "type");
        if (eventType == null) eventType = request.getHeader("X-KevPay-Event-Type");
        var data = KevPayClient.nested(payload, "data");
        var reference = data == null ? null : KevPayClient.str(data, "reference");
        var intentId = data == null ? null : KevPayClient.str(data, "intent_id");
        var sequence = KevPayClient.decimal(payload, "sequence");
        log.info("[7UP-KP][webhook] event={} eventId='{}' ref='{}' intentId='{}' sequence={}",
                eventType, eventId, reference, intentId, sequence);
        log.info("[7UP-KP][webhook] received ref={} event={} sequence={} signaturePresent={} elapsedMs={}",
                maskRef(reference), eventType, sequence,
                signature != null && !signature.isBlank(), msSince(webhookT0));
        if (signature == null || signature.isBlank())
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
        if (reference == null && intentId == null) return ResponseEntity.ok("ignored");
        var pending = pendingRepo.findByReferenceOrProviderIntentId(
                reference == null ? "" : reference,
                intentId == null ? "" : intentId).orElse(null);
        if (pending == null) {
            log.warn("[7UP-KP][webhook] unknown ref='{}' intentId='{}' — no credit",
                    reference, intentId);
            return ResponseEntity.ok("unknown");
        }
        // Candidate bundles: the one that owns this order, plus the
        // platform bundle when it differs.
        var candidates = new ArrayList<KevPayCredentials>();
        var owner = gatewayService.kevPayCredentialsForUserId(pending.getUserId());
        if (owner.usable()) candidates.add(owner);
        var platform = gatewayService.platformKevPayCredentials();
        if (platform.usable() && candidates.stream()
                .noneMatch(c -> c.secretKey().equals(platform.secretKey()))) {
            candidates.add(platform);
        }
        long nowSeconds = Instant.now().getEpochSecond();
        boolean verified = candidates.stream().anyMatch(creds ->
                KevPayClient.signatureValid(rawBody, creds.webhookSecret(),
                        signature, nowSeconds));
        if (!verified) {
            log.warn("[7UP-KP][webhook] BAD SIGNATURE ref='{}' — rejected "
                    + "(no saved webhook secret matches; poll/reconcile still settle)",
                    pending.getReference());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
        }
        if (!"payment_intent.succeeded".equals(eventType)
                && !"payment_intent.failed".equals(eventType))
            return ResponseEntity.ok("ignored");
        // Dedupe: same event already taken to a terminal outcome.
        if (eventId != null && eventId.equals(pending.getWebhookEventId())
                && ("SUCCESS".equals(pending.getStatus())
                        || "FAILED".equals(pending.getStatus())))
            return ResponseEntity.ok("duplicate");
        if (sequence != null && pending.getWebhookSequence() != null
                && sequence.longValue() < pending.getWebhookSequence())
            return ResponseEntity.ok("stale");
        if ("SUCCESS".equals(pending.getStatus()))
            return ResponseEntity.ok("already-credited");
        // Cross-check the signed payload against the pending row
        // before trusting it enough to re-query.
        if (reference != null && !reference.equals(pending.getReference())) {
            log.error("[7UP-KP][webhook] reference MISMATCH payload='{}' pending='{}' — no credit",
                    reference, pending.getReference());
            return ResponseEntity.ok("mismatch");
        }
        var dataAmount = data == null ? null : KevPayClient.decimal(data, "amount");
        long pesewas = KevPayClient.pesewas(pending.getAmount());
        if (dataAmount != null
                && dataAmount.compareTo(BigDecimal.valueOf(pesewas)) != 0) {
            log.error("[7UP-KP][webhook] amount MISMATCH ref='{}' data.amount={} expectedPesewas={} — no credit",
                    pending.getReference(), dataAmount, pesewas);
            return ResponseEntity.ok("mismatch");
        }
        var dataCurrency = data == null ? null : KevPayClient.str(data, "currency");
        if (dataCurrency != null && !"GHS".equalsIgnoreCase(dataCurrency)) {
            log.error("[7UP-KP][webhook] currency MISMATCH ref='{}' currency={} — no credit",
                    pending.getReference(), dataCurrency);
            return ResponseEntity.ok("mismatch");
        }
        if (pending.getProviderIntentId() == null && intentId != null) {
            pending.setProviderIntentId(intentId);
            pending.setUpdatedAt(Instant.now());
            pendingRepo.save(pending);
        }
        // Re-query provider truth before credit/fail — the event
        // alone never credits, and a late failed event never
        // un-credits a succeeded checkout read.
        try {
            var shape = verifyAndCredit(pending);
            if ("succeeded".equals(shape.get("status"))
                    || "failed".equals(shape.get("status"))) {
                if (eventId != null) pending.setWebhookEventId(eventId);
                if (sequence != null) pending.setWebhookSequence(sequence.longValue());
                pending.setUpdatedAt(Instant.now());
                pendingRepo.save(pending);
            }
            log.info("[7UP-KP][webhook] verified ref='{}' intentId='{}' outcome='{}'",
                    pending.getReference(), pending.getProviderIntentId(),
                    shape.get("status"));
            log.info("[7UP-KP][webhook] processed ref={} event={} outcome={} elapsedMs={}",
                    maskRef(pending.getReference()), eventType,
                    shape.get("status"), msSince(webhookT0));
            return ResponseEntity.ok("ok");
        } catch (ApiException e) {
            log.error("[7UP-KP][webhook] verification failed ref='{}': {}",
                    pending.getReference(), e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("retry");
        }
    }

    /** Background reconciliation for pending prompts (unknown waits). */
    @Scheduled(fixedDelay = 2_000, initialDelay = 15_000)
    public void reconcilePending() {
        var cutoff = Instant.now().minus(RECONCILE_LOOKBACK);
        var rows = pendingRepo.findByStatusAndCreatedAtAfterOrderByCreatedAtAsc("PENDING", cutoff);
        if (rows.isEmpty()) return;
        var now = Instant.now();
        int checked = 0;
        for (var pending : rows) {
            if (checked >= RECONCILE_BATCH) break;
            long ageSeconds = Math.max(0,
                    Duration.between(pending.getCreatedAt(), now).getSeconds());
            long minGapSeconds = ageSeconds < 120 ? 3 : (ageSeconds < 1200 ? 14 : 119);
            if (pending.getUpdatedAt() != null
                    && pending.getUpdatedAt().isAfter(now.minusSeconds(minGapSeconds))) continue;
            checked++;
            try {
                var shape = verifyAndCredit(pending);
                if ("pending".equals(shape.get("status"))) {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                }
            } catch (Exception e) {
                log.warn("[7UP-KP][reconcile] ref='{}' failed: {}",
                        pending.getReference(), e.getMessage());
                try {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                } catch (Exception ignored) { }
            }
        }
        if (checked > 0) log.info("[7UP-KP][reconcile] checked {} pending order(s)", checked);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Test connection — GET /v1/account (Bearer) -> {merchant_id,
    // mode}; provider errors verbatim. (SA/owner messages name
    // kevPay; bettor screens never do.)
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping("/api/super-admin/gateway/kevpay/diagnostics")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can test the branch kevPay connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.kevPayCredentialsFor(actor),
                        gatewayService.kevPayKeyStatus(actor.getId()),
                        gatewayService.platformKevPayKeyStatus())));
    }

    @GetMapping("/api/site-owner/gateway/kevpay/diagnostics")
    @PreAuthorize("hasRole('SITE_OWNER')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> platformDiagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SITE_OWNER)
            throw ApiException.forbidden("Only the site owner can test the platform kevPay connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.platformKevPayCredentials(),
                        null, gatewayService.platformKevPayKeyStatus())));
    }

    Map<String, Object> diagnose(KevPayCredentials creds,
                                 Map<String, Object> branch,
                                 Map<String, Object> platform) {
        var out = new LinkedHashMap<String, Object>();
        if (branch != null) out.put("branchKeys", branch);
        out.put("platformKeys", platform);
        out.put("credentialSource", creds.source());
        out.put("mode", creds.mode());
        out.put("apiUrl", creds.apiUrl());
        out.put("secretKeySet", creds.secretKey() != null);
        out.put("webhookSecretSet", creds.webhookSecret() != null
                && !creds.webhookSecret().isBlank());
        out.put("webhookUrl", GatewayService.KEVPAY_WEBHOOK_URL);
        if (!creds.usable()) {
            out.put("verdict", "kevPay is not set up yet — save the secret key below.");
            out.put("connectivity", "not tested (no key)");
            return out;
        }
        try {
            var res = client.call(HttpMethod.GET, creds.apiUrl(), "/v1/account",
                    null, creds.secretKey(), null, "account");
            if (is2xx(res.status())) {
                var merchantId = KevPayClient.str(res.body(), "merchant_id");
                var accountMode = KevPayClient.str(res.body(), "mode");
                out.put("merchantId", merchantId);
                out.put("accountMode", accountMode);
                out.put("connectivity", "reachable (HTTP " + res.status() + ")");
                out.put("verdict", "kevPay connected — merchant " + merchantId
                        + ", " + accountMode + " mode (" + creds.source() + " keys).");
            } else {
                var message = KevPayClient.errorMessage(res.body());
                out.put("errorCode", KevPayClient.errorCode(res.body()));
                out.put("connectivity", "HTTP " + res.status());
                out.put("verdict", message != null && !message.isBlank() ? message
                        : "kevPay answered HTTP " + res.status() + " — check the secret key and API URL.");
            }
        } catch (ApiException e) {
            out.put("verdict", "Could not reach kevPay from the server — check the API URL and try again shortly.");
            out.put("connectivity", e.getMessage());
        }
        return out;
    }

    // ─── Checkout plumbing ─────────────────────────────────────────────

    /** One checkout call: /v1/checkout/{id}{suffix}?cs=, no secret key. */
    private KevPayClient.CallResult checkoutCall(KevPayPendingPayment pending,
            HttpMethod method, String suffix, Map<String, Object> body, String tag) {
        var clientSecret = decryptClientSecret(pending);
        if (clientSecret == null || pending.getProviderIntentId() == null)
            throw new ApiException("Deposits are currently unavailable",
                    HttpStatus.BAD_GATEWAY);
        var apiUrl = GatewayService.normalizeKevPayApiUrl(pending.getApiUrl());
        if (apiUrl == null) apiUrl = GatewayService.KEVPAY_DEFAULT_API_URL;
        var path = "/v1/checkout/"
                + UriUtils.encodePathSegment(pending.getProviderIntentId(),
                        StandardCharsets.UTF_8)
                + suffix
                + "?cs=" + UriUtils.encodeQueryParam(clientSecret, StandardCharsets.UTF_8);
        // Fresh random key per mutating checkout call (momo /
        // prepare / validate each get their own), never derived
        // from user/amount/phone, never reused across attempts.
        var idempotencyKey = method == HttpMethod.GET ? null
                : UUID.randomUUID().toString();
        if (idempotencyKey != null)
            log.info("[7UP-KP][{}] fresh idempotency key={} ref='{}'",
                    tag, KevPayClient.keySuffix(idempotencyKey),
                    pending.getReference());
        return client.call(method, apiUrl, path, body, null, idempotencyKey, tag);
    }

    private String encryptClientSecret(String clientSecret) throws Exception {
        if (gatewayKeySecret == null || gatewayKeySecret.isBlank())
            throw new IllegalStateException("GATEWAY_KEY_SECRET not set");
        return GatewaySecretCrypto.encrypt(clientSecret, gatewayKeySecret);
    }

    private String decryptClientSecret(KevPayPendingPayment pending) {
        try {
            if (pending.getClientSecretEncrypted() == null
                    || gatewayKeySecret == null || gatewayKeySecret.isBlank())
                return null;
            return GatewaySecretCrypto.decrypt(
                    pending.getClientSecretEncrypted(), gatewayKeySecret);
        } catch (Exception e) {
            log.error("[7UP-KP] client secret decrypt failed ref='{}'",
                    pending.getReference());
            return null;
        }
    }

    /** v294: masked reference for logs — suffix only, never full. */
    private static String maskRef(String ref) {
        return ref == null || ref.length() < 6 ? "***??????"
                : "***" + ref.substring(ref.length() - 6);
    }

    private static long msSince(long t0Nanos) {
        return (System.nanoTime() - t0Nanos) / 1_000_000;
    }

    private static boolean is2xx(int status) {
        return status >= 200 && status < 300;
    }

    /** Definitive provider rejection before any prompt: fail verbatim. */
    private Map<String, Object> providerFailed(KevPayPendingPayment pending,
            KevPayClient.CallResult res, String fallback) {
        var message = KevPayClient.errorMessage(res.body());
        if (message == null || message.isBlank()) message = fallback;
        log.warn("[7UP-KP][init] provider rejected ref='{}' HTTP {} errorCode={} message='{}'",
                pending.getReference(), res.status(),
                KevPayClient.errorCode(res.body()), message);
        markFailed(pending, message);
        var out = failedShape(pending, message);
        out.put("errorCode", KevPayClient.errorCode(res.body()));
        return out;
    }

    // ─── Shapes + helpers ──────────────────────────────────────────────
    // One shape everywhere: {reference, status, amount, totalAmount,
    // total, fee, accountName, message, displayText, errorCode,
    // credited, currency, network}. Wallet credits amount in full;
    // totalAmount = amount + fee (customer fee on top). The client
    // secret is never in any shape.

    private Map<String, Object> baseShape(String reference, BigDecimal amount) {
        var out = new LinkedHashMap<String, Object>();
        out.put("reference", reference);
        out.put("providerReference", null);
        out.put("amount", amount);
        out.put("totalAmount", amount);
        out.put("total", amount);
        out.put("fee", BigDecimal.ZERO);
        out.put("credit", amount);
        out.put("accountName", null);
        out.put("currency", "GHS");
        out.put("displayText", null);
        out.put("errorCode", null);
        return out;
    }

    private Map<String, Object> baseShape(KevPayPendingPayment pending) {
        var out = baseShape(pending.getReference(), pending.getAmount());
        out.put("providerReference", pending.getProviderIntentId());
        if (pending.getTotalAmount() != null) {
            out.put("totalAmount", pending.getTotalAmount());
            out.put("total", pending.getTotalAmount());
        }
        if (pending.getFeeAmount() != null) out.put("fee", pending.getFeeAmount());
        out.put("accountName", pending.getAccountName());
        if (pending.getNetwork() != null) out.put("network", pending.getNetwork());
        return out;
    }

    private Map<String, Object> promptShape(KevPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "prompt");
        out.put("credited", false);
        out.put("message", message);
        out.put("displayText", message);
        return out;
    }

    private Map<String, Object> pendingShape(KevPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "pending");
        out.put("credited", false);
        out.put("message", message);
        out.put("displayText", message);
        return out;
    }

    private Map<String, Object> otpShape(KevPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "otp");
        out.put("credited", false);
        out.put("message", message);
        out.put("displayText", message);
        return out;
    }

    private Map<String, Object> succeededShape(KevPayPendingPayment pending, boolean creditedNow) {
        var out = baseShape(pending);
        out.put("status", "succeeded");
        out.put("credited", creditedNow);
        out.put("message", "Payment successful.");
        return out;
    }

    private Map<String, Object> failedShape(KevPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "failed");
        out.put("credited", false);
        out.put("message", message);
        out.put("displayText", message);
        return out;
    }

    private void markFailed(KevPayPendingPayment pending, String reason) {
        if ("SUCCESS".equals(pending.getStatus())) return;
        pending.setStatus("FAILED");
        pending.setFailureReason(reason == null ? null
                : (reason.length() > 500 ? reason.substring(0, 500) : reason));
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
    }

    private BigDecimal extractValidAmount(User user, Map<String, Object> req) {
        var limits = gatewayService.branchLimitsFor(user);
        var min = limits != null && limits.get("ghMinDeposit") != null
                ? new BigDecimal(limits.get("ghMinDeposit").toString())
                : new BigDecimal("10");
        BigDecimal amount;
        try {
            amount = new BigDecimal(req.get("amount") == null ? "" : req.get("amount").toString());
        } catch (Exception e) {
            throw ApiException.badRequest("Enter a valid deposit amount.");
        }
        if (amount.compareTo(min) < 0) {
            throw ApiException.badRequest("Minimum deposit is GH₵ "
                    + min.setScale(0, RoundingMode.UP).toPlainString() + ".");
        }
        try {
            amount = amount.setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            throw ApiException.badRequest("Enter an amount in cedis and pesewas, for example 50.50.");
        }
        return amount;
    }

    private String buildReference(UUID userId) {
        return "DEP_" + userId.toString().replace("-", "")
                + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private void assertReferenceBelongsTo(User user, String ref) {
        var matcher = REF_PATTERN.matcher(ref == null ? "" : ref);
        if (!matcher.matches()
                || !matcher.group(1).equals(user.getId().toString().replace("-", ""))) {
            throw ApiException.badRequest("Unknown reference.");
        }
    }
}
