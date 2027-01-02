package com.speedbet.api.payment.megapay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.gateway.GatewayService;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRole;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import io.netty.channel.ChannelOption;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import javax.net.ssl.SSLException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MegaPay collection integration — direct MoMo prompt with a hosted
 * OTP fallback, Ghana only (GHS). Implemented from the MegaPay docs
 * exactly:
 *
 *  1. POST /api/wallet/deposit/megapay/init {amount, phone, channel}
 *     The pending order is SAVED FIRST, then the backend calls
 *     POST https://megapaymerchant.com/api/v1/payments with
 *     direct:true, the amount in pesewas, a unique reference and the
 *     same value as the Idempotency-Key. Stage
 *     "awaiting_authorization" keeps the customer in the app checking
 *     their wallet; stage "otp_required" sends the browser to the
 *     returned checkout_url for SMS verification, with callback_url
 *     pointing back at the 7UP wallet page. We never collect a PIN.
 *  2. GET /api/wallet/deposit/megapay/status?ref=... — frontend poll;
 *     server-to-server GET /api/v1/payments/:id.
 *  3. POST /api/wallet/deposit/megapay/cancel — cancels only when
 *     MegaPay last said can_cancel; a 409 re-checks the payment.
 *  4. POST /api/webhooks/megapay — payment.successful /
 *     payment.failed. The docs supplied do not state a signature
 *     scheme, so none is invented: every event is re-verified through
 *     the authenticated GET endpoint before anything credits, which
 *     means a forged webhook can never credit a wallet.
 *
 * Crediting rule (docs): check the signed webhook or
 * GET /payments/:id, match reference, exact pesewas amount, currency
 * and mode, and credit only once when status is successful. The
 * browser redirect alone never credits.
 *
 * Retry rule (docs): network errors, 500s and rate limits retry the
 * create with the SAME body and Idempotency-Key, so MegaPay replays
 * the original payment instead of creating a second one. A previous
 * pending payment never blocks an unrelated new order.
 *
 * Credentials: branch secret (SA-set in the Gateways panel, encrypted
 * at rest), else platform (owner-set), else env MEGAPAY_SECRET_KEY.
 * The secret prefix decides TEST/LIVE mode. Money rule: wallet
 * credited the FULL deposit amount, no fee added on top (no fee rate
 * is stated in the docs; rate to confirm with MegaPay).
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class MegaPayController {

    // DEP_<32 hex userId without dashes>_<12 hex random> (49 chars,
    // inside MegaPay's 64-char reference limit; letters/digits/_ only).
    private static final Pattern REF_PATTERN = Pattern.compile("^DEP_([0-9a-f]{32})_[0-9a-f]{12}$");

    private static final String BASE_URL = "https://megapaymerchant.com/api/v1";
    private static final String CREATE_PATH = "/payments";
    private static final String PAYMENT_PATH = "/payments/";

    private static final Duration CREATE_TIMEOUT = Duration.ofSeconds(25);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(15);
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int MAX_CREATE_ATTEMPTS = 3;
    private static final int MAX_VERIFY_ATTEMPTS = 3;

    // Background reconciliation window: an hour of verifying a pending
    // order is generous for a MoMo prompt / OTP checkout; after that it
    // is left for support. Idempotent create recovery is only replayed
    // inside MegaPay's 24h idempotency window, well inside this hour.
    private static final Duration RECONCILE_WINDOW = Duration.ofMinutes(60);
    private static final int RECONCILE_BATCH = 50;

    private final WalletService    walletService;
    private final ReferralService  referralService;
    private final ObjectMapper     objectMapper;
    private final GatewayService   gatewayService;
    private final MegaPayPendingPaymentRepository pendingRepo;

    // Env fallback secret. Panel credentials (branch, then platform)
    // win over this.
    @Value("${MEGAPAY_SECRET_KEY:}")
    private String envSecret;
    @Value("${app.megapay.webhook-url:https://sevenupbackend-v59c.onrender.com/api/webhooks/megapay}")
    private String webhookUrl;

    // Where the customer's BROWSER returns after MegaPay checkout:
    // callback_url is a browser return for MegaPay (unlike Velora).
    // Env-overridable so the domain can change without a code push.
    @Value("${SITE_BASE_URL:https://7up-six.vercel.app}")
    private String siteBaseUrl;

    /** Dedicated client: 10s connection timeout, like the other gateways. */
    private WebClient megaPayClient() {
        var http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MS);
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(http))
                .build();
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

    /** Short plain-language reason for an upstream failure (no stack traces leave the server). */
    private String upstreamReason(Throwable e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof java.net.UnknownHostException)
                return "Could not reach MegaPay — could not resolve megapaymerchant.com";
            if (t instanceof ConnectException)
                return "Could not reach MegaPay — connection refused";
            if (t instanceof SocketTimeoutException || t instanceof TimeoutException)
                return "MegaPay did not answer in time";
            if (t instanceof SSLException)
                return "Could not reach MegaPay — secure connection failed";
            t = t.getCause();
        }
        if (e != null && (e.getClass().getSimpleName().contains("Decoding") || e.getClass().getSimpleName().contains("Json")))
            return "MegaPay returned an unexpected response";
        return "MegaPay is currently unavailable";
    }

    // ─── Credential resolution: branch -> platform DB -> env ─────────────
    // The mode always comes from the secret prefix itself, so a stored
    // mode can never disagree with the key actually used.

    record Credentials(String secret, String mode, String source) {}

    private Credentials credentialsFor(User user) {
        if (user != null) {
            try {
                var saId = gatewayService.resolveBranchSuperAdmin(user);
                if (saId.isPresent()) {
                    var secret = gatewayService.branchMegaPaySecretKey(saId.get());
                    if (secret.isPresent() && GatewayService.megaPayModeForSecret(secret.get()) != null)
                        return new Credentials(secret.get(),
                                GatewayService.megaPayModeForSecret(secret.get()), "branch");
                }
            } catch (Exception e) {
                log.warn("MegaPay credential resolution fell back to platform: {}", e.getMessage());
            }
        }
        return platformOrEnvCredentials();
    }

    private Credentials credentialsForUserId(UUID userId) {
        try {
            var saId = gatewayService.resolveBranchSuperAdminId(userId);
            if (saId.isPresent()) {
                var secret = gatewayService.branchMegaPaySecretKey(saId.get());
                if (secret.isPresent() && GatewayService.megaPayModeForSecret(secret.get()) != null)
                    return new Credentials(secret.get(),
                            GatewayService.megaPayModeForSecret(secret.get()), "branch");
            }
        } catch (Exception e) {
            log.warn("MegaPay credential resolution fell back to platform: {}", e.getMessage());
        }
        return platformOrEnvCredentials();
    }

    private Credentials platformOrEnvCredentials() {
        var secret = gatewayService.platformMegaPaySecretKey();
        if (secret.isPresent() && GatewayService.megaPayModeForSecret(secret.get()) != null)
            return new Credentials(secret.get(),
                    GatewayService.megaPayModeForSecret(secret.get()), "platform");
        if (envSecret != null && GatewayService.megaPayModeForSecret(envSecret.trim()) != null)
            return new Credentials(envSecret.trim(),
                    GatewayService.megaPayModeForSecret(envSecret.trim()), "env");
        return new Credentials(null, null, "none");
    }

    /**
     * Credentials for verifying a saved order: the SAME source and mode
     * used at create. If that source's secret is gone or its mode has
     * changed (test swapped for live mid-payment), verification waits
     * instead of checking the wrong account/mode and guessing.
     */
    private Credentials credentialsForPending(MegaPayPendingPayment pending) {
        Credentials creds;
        String source = pending.getCredentialSource();
        if ("branch".equals(source)) {
            creds = null;
            try {
                var saId = gatewayService.resolveBranchSuperAdminId(pending.getUserId());
                if (saId.isPresent()) {
                    var secret = gatewayService.branchMegaPaySecretKey(saId.get());
                    if (secret.isPresent())
                        creds = new Credentials(secret.get(),
                                GatewayService.megaPayModeForSecret(secret.get()), "branch");
                }
            } catch (Exception e) {
                log.warn("MegaPay branch credential lookup failed: {}", e.getMessage());
            }
            if (creds == null) return new Credentials(null, null, "none");
        } else if ("platform".equals(source)) {
            var secret = gatewayService.platformMegaPaySecretKey();
            if (secret.isEmpty()) return new Credentials(null, null, "none");
            creds = new Credentials(secret.get(),
                    GatewayService.megaPayModeForSecret(secret.get()), "platform");
        } else if ("env".equals(source)) {
            if (envSecret == null || envSecret.isBlank())
                return new Credentials(null, null, "none");
            creds = new Credentials(envSecret.trim(),
                    GatewayService.megaPayModeForSecret(envSecret.trim()), "env");
        } else {
            creds = credentialsForUserId(pending.getUserId());
        }
        if (creds.secret() == null || creds.mode() == null) return new Credentials(null, null, "none");
        if (pending.getKeyMode() != null && !pending.getKeyMode().equals(creds.mode())) {
            log.warn("[MegaPay] credential mode changed for ref='{}' ({} -> {}) — not verifying",
                    pending.getReference(), pending.getKeyMode(), creds.mode());
            return new Credentials(null, null, "none");
        }
        return creds;
    }

    private Credentials requireCredentials(User user) {
        var creds = credentialsFor(user);
        if (creds.secret() == null) {
            throw ApiException.badRequest(
                    "MegaPay is not set up for this branch yet — save your MegaPay secret key in the Gateways tab, or ask the platform owner to set the platform secret.");
        }
        return creds;
    }

    private String walletCallbackUrl() {
        String base = siteBaseUrl == null ? "" : siteBaseUrl.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.isEmpty()) base = "https://7up-six.vercel.app";
        return base + "/#/wallet";
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Step 1 — Save the pending order, create the direct payment
    // Body: { "amount": 50, "phone": "0241234567", "channel": "MTN" }
    // ═══════════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/megapay/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> init(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        gatewayService.requireDepositsEnabled(user);
        gatewayService.requireGhGatewayNotManual(user); // v297
        log.info("[MegaPay][init] START — userId='{}'", user.getId());

        var amount = extractValidAmount(user, req);
        long amountPesewas = amount.movePointRight(2).longValueExact();

        String phone = null;
        var rawPhone = req.get("phone");
        if (rawPhone != null && !rawPhone.toString().isBlank()) {
            phone = normalizeGhanaPhone(rawPhone.toString().trim());
        }
        if (phone == null) {
            throw ApiException.badRequest("Enter your MoMo number.");
        }
        String channel = normalizeChannel(req.get("channel") == null
                ? (req.get("network") == null ? null : req.get("network").toString())
                : req.get("channel").toString());

        String name = null;
        var rawName = req.get("name");
        if (rawName != null && !rawName.toString().isBlank()) name = rawName.toString().trim();
        if (name == null) {
            var accountName = ((user.getFirstName() == null ? "" : user.getFirstName()) + " "
                    + (user.getLastName() == null ? "" : user.getLastName())).trim();
            if (!accountName.isBlank()) name = accountName;
        }
        if (name != null && name.length() > 120) name = name.substring(0, 120);

        String email = null;
        var rawEmail = req.get("email");
        if (rawEmail != null && !rawEmail.toString().isBlank()) email = rawEmail.toString().trim();
        if (email == null && user.getEmail() != null && !user.getEmail().isBlank())
            email = user.getEmail().trim();
        if (email != null && email.length() > 200) email = email.substring(0, 200);

        var creds = requireCredentials(user);
        var reference = buildReference(user.getId());

        // Docs: save the order first, with a unique reference, so any
        // uncertain create can be retried/reconciled as the SAME order.
        var pending = pendingRepo.save(MegaPayPendingPayment.builder()
                .reference(reference)
                .userId(user.getId())
                .amount(amount)
                .amountPesewas(amountPesewas)
                .currency("GHS")
                .phoneNumber(phone)
                .channel(channel)
                .customerName(name)
                .customerEmail(email)
                .status("PENDING")
                .credentialSource(creds.source())
                .keyMode(creds.mode())
                .callbackUrl(walletCallbackUrl())
                .build());

        log.info("[MegaPay][init] ref='{}' amountPesewas={} channel={} mode={} source={}",
                reference, amountPesewas, channel, creds.mode(), creds.source());
        return ResponseEntity.ok(ApiResponse.ok(createWithRetries(pending, creds)));
    }

    /**
     * The create body, rebuilt identically from the saved order on every
     * retry — the docs replay the original response only for the same
     * Idempotency-Key AND the same body.
     */
    private Map<String, Object> createBody(MegaPayPendingPayment pending) {
        var customer = new LinkedHashMap<String, Object>();
        customer.put("phone", pending.getPhoneNumber());
        if (pending.getCustomerName() != null && !pending.getCustomerName().isBlank())
            customer.put("name", pending.getCustomerName());
        if (pending.getCustomerEmail() != null && !pending.getCustomerEmail().isBlank())
            customer.put("email", pending.getCustomerEmail());

        var body = new LinkedHashMap<String, Object>();
        body.put("direct", true);
        body.put("reference", pending.getReference());
        body.put("amount", pending.getAmountPesewas());
        body.put("currency", "GHS");
        body.put("channel", pending.getChannel());
        body.put("description", "7UP BET deposit");
        body.put("customer", customer);
        body.put("callback_url", pending.getCallbackUrl());
        body.put("metadata", Map.of("reference", pending.getReference()));
        return body;
    }

    /**
     * One create call site, bounded retries with the SAME body and
     * Idempotency-Key (the reference) on network errors, 429, 409
     * in-progress/duplicate and 5xx — MegaPay replays the original
     * payment instead of creating a second one. Definitive 4xx
     * rejections fail the order and surface the provider message
     * verbatim. Exhausted transient failures answer pending: the
     * order is saved, and status polls / reconciliation recover it.
     */
    Map<String, Object> createWithRetries(MegaPayPendingPayment pending, Credentials creds) {
        var body = createBody(pending);
        for (int attempt = 1; attempt <= MAX_CREATE_ATTEMPTS; attempt++) {
            CallResult res;
            try {
                res = callMegaPay(HttpMethod.POST, CREATE_PATH, body, creds.secret(),
                        pending.getReference(), "create");
            } catch (ApiException e) {
                // Network/timeout: the payment may or may not exist.
                // Retry the same key+body; never a fresh reference.
                recordInitFailure("create-uncertain", e.getMessage(), maskPhone(pending.getPhoneNumber()));
                log.error("[MegaPay][create] uncertain ref='{}' attempt={} — {}",
                        pending.getReference(), attempt, e.getMessage());
                if (attempt < MAX_CREATE_ATTEMPTS) { sleepQuietly(600L * attempt); continue; }
                return pendingShape(pending,
                        "MegaPay did not answer yet. This page keeps checking — do not pay again.");
            }

            if (res.status() >= 200 && res.status() < 300) {
                return handleCreateResponse(pending, creds, res.body());
            }

            var detail = extractErrorMessage(res.body(), res.rawBody());
            var code = extractErrorCode(res.body());
            if (res.status() == 409) {
                // duplicate_reference / idempotency conflict: if the
                // error carries the existing payment, verify THAT one;
                // otherwise replay the same key+body for the original.
                var existingId = paymentIdField(res.body());
                var existingRef = stringField(res.body(), "reference");
                if (existingId != null && (existingRef == null || existingRef.equals(pending.getReference()))) {
                    pending.setPaymentId(existingId);
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                    return verifyAndShape(pending, creds);
                }
                log.warn("[MegaPay][create] 409 ref='{}' code='{}' attempt={} — replaying same key",
                        pending.getReference(), code, attempt);
                if (attempt < MAX_CREATE_ATTEMPTS) { sleepQuietly(700L * attempt); continue; }
                return pendingShape(pending,
                        "MegaPay is still confirming this payment. This page keeps checking — do not pay again.");
            }
            if (res.status() == 429) {
                recordInitFailure("create-429", detail, maskPhone(pending.getPhoneNumber()));
                if (attempt < MAX_CREATE_ATTEMPTS) {
                    sleepQuietly(retryAfterMillis(res, 1000L * attempt));
                    continue;
                }
                return pendingShape(pending,
                        "MegaPay is busy right now. This page keeps checking — do not pay again.");
            }
            if (res.status() >= 500) {
                // Docs: retry a 500 with the same idempotency key.
                recordInitFailure("create-" + res.status(), detail, maskPhone(pending.getPhoneNumber()));
                log.error("[MegaPay][create] HTTP {} ref='{}' attempt={} detail='{}'",
                        res.status(), pending.getReference(), attempt, detail);
                if (attempt < MAX_CREATE_ATTEMPTS) { sleepQuietly(600L * attempt); continue; }
                return pendingShape(pending,
                        "MegaPay did not answer yet. This page keeps checking — do not pay again.");
            }
            // Definitive 4xx (validation/auth/approval): no prompt was
            // sent and none can follow for this order. Fail it and
            // surface the provider's message verbatim.
            var message = detail != null ? detail : "MegaPay could not start the payment.";
            markFailed(pending, message);
            recordInitFailure("create-" + res.status(), message, maskPhone(pending.getPhoneNumber()));
            log.warn("[MegaPay][create] rejected ref='{}' status={} code='{}' detail='{}'",
                    pending.getReference(), res.status(), code, message);
            throw new ApiException(message, HttpStatus.valueOf(res.status()));
        }
        return pendingShape(pending, "Payment is still pending.");
    }

    /**
     * Shapes a successful create response. awaiting_authorization keeps
     * the customer in the app; otp_required hands back the exact
     * checkout_url; an already-successful payment is still verified
     * through GET /payments/:id before crediting (docs).
     */
    private Map<String, Object> handleCreateResponse(MegaPayPendingPayment pending,
                                                     Credentials creds,
                                                     Map<String, Object> created) {
        var returnedRef = stringField(created, "reference");
        if (returnedRef != null && !returnedRef.equals(pending.getReference())) {
            log.error("[MegaPay][create] returned a different reference '{}' for ref='{}' — not redirecting",
                    returnedRef, pending.getReference());
            recordInitFailure("reference-mismatch", "Create returned a different reference",
                    maskPhone(pending.getPhoneNumber()));
            return pendingShape(pending,
                    "MegaPay is still confirming this payment. This page keeps checking — do not pay again.");
        }
        updateFromPayment(pending, created);
        var providerStatus = lower(pending.getProviderStatus());
        var stage = lower(pending.getStage());
        log.info("[MegaPay][create] DONE ref='{}' paymentId='{}' status='{}' stage='{}'",
                pending.getReference(), pending.getPaymentId(), providerStatus, stage);

        if ("successful".equals(providerStatus)) {
            if (pending.getPaymentId() != null) return verifyAndShape(pending, creds);
            return pendingShape(pending, "Payment is still pending.");
        }
        if (isTerminalFailure(providerStatus)) {
            var reason = extractErrorMessage(created, null);
            var message = reason != null ? reason : failureMessage(providerStatus);
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        if ("otp_required".equals(stage)) {
            if (pending.getCheckoutUrl() != null && !pending.getCheckoutUrl().isBlank()) {
                var out = pendingShape(pending,
                        "Enter the SMS verification code on the MegaPay checkout page.");
                out.put("status", "otp_required");
                out.put("stage", "otp_required");
                out.put("checkoutUrl", pending.getCheckoutUrl());
                return out;
            }
            log.error("[MegaPay][create] otp_required without checkout_url ref='{}'", pending.getReference());
            recordInitFailure("no-checkout-url", "otp_required returned no checkout_url",
                    maskPhone(pending.getPhoneNumber()));
            return pendingShape(pending,
                    "MegaPay is still confirming this payment. This page keeps checking — do not pay again.");
        }
        // awaiting_authorization / initiated / pending: prompt is on
        // its way (a pending response does not guarantee delivery, so
        // the page polls and never tells the user to pay again).
        var out = pendingShape(pending, "Approve the MoMo prompt to complete your deposit.");
        if (pending.getStage() != null) out.put("stage", pending.getStage());
        if (pending.getCheckoutUrl() != null) out.put("checkoutUrl", pending.getCheckoutUrl());
        return out;
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Step 2 — Status poll (frontend, while waiting / after returning)
    // GET /api/wallet/deposit/megapay/status?ref=DEP_...
    // ═══════════════════════════════════════════════════════════════════════
    @GetMapping("/api/wallet/deposit/megapay/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @RequestParam("ref") String ref) {

        if (ref == null || ref.isBlank()) {
            throw ApiException.badRequest("ref is required.");
        }
        assertReferenceBelongsTo(user, ref);
        log.info("[MegaPay][status] userId='{}' ref='{}'", user.getId(), ref);

        // DB short-circuit: this ref already has a DEPOSIT row, so the
        // wallet is credited and no provider verify is needed.
        var alreadyCredited = walletService.creditedDepositAmount(ref);
        if (alreadyCredited.isPresent()) {
            log.info("[MegaPay][status] SHORT-CIRCUIT — ref='{}' already credited", ref);
            var out = new LinkedHashMap<String, Object>();
            out.put("reference", ref);
            out.put("credited", false);
            out.put("status", "success");
            out.put("message", "Payment was already processed.");
            out.put("amount", alreadyCredited.get());
            out.put("currency", "GHS");
            return ResponseEntity.ok(ApiResponse.ok(out));
        }

        var pending = pendingRepo.findByReference(ref).orElse(null);
        if (pending == null) throw ApiException.badRequest("Unknown reference.");
        if ("SUCCESS".equals(pending.getStatus())) {
            return ResponseEntity.ok(ApiResponse.ok(successShape(pending, false)));
        }
        if ("FAILED".equals(pending.getStatus())) {
            return ResponseEntity.ok(ApiResponse.ok(failedShape(pending,
                    pending.getFailureReason() != null ? pending.getFailureReason()
                            : "Payment failed or was cancelled. No money left your account.")));
        }

        var creds = credentialsForPending(pending);
        if (creds.secret() == null) {
            // Credentials removed/changed mid-payment: stay pending —
            // never guess success or failure.
            return ResponseEntity.ok(ApiResponse.ok(pendingShape(pending, "Payment is still pending.")));
        }
        return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(pending, creds)));
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Cancel an abandoned payment — only when MegaPay said can_cancel.
    // POST /api/wallet/deposit/megapay/cancel { "ref": "DEP_..." }
    // A 409 means the outcome moved on: check the existing payment
    // instead. A prompt may still complete, so anything short of a
    // verified terminal status keeps polling.
    // ═══════════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/megapay/cancel")
    public ResponseEntity<ApiResponse<Map<String, Object>>> cancel(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        var ref = req.get("ref") == null ? null : req.get("ref").toString();
        if (ref == null || ref.isBlank()) throw ApiException.badRequest("ref is required.");
        assertReferenceBelongsTo(user, ref);
        var pending = pendingRepo.findByReference(ref).orElse(null);
        if (pending == null) throw ApiException.badRequest("Unknown reference.");
        if ("SUCCESS".equals(pending.getStatus()))
            return ResponseEntity.ok(ApiResponse.ok(successShape(pending, false)));
        if ("FAILED".equals(pending.getStatus()))
            return ResponseEntity.ok(ApiResponse.ok(failedShape(pending,
                    pending.getFailureReason() != null ? pending.getFailureReason()
                            : "Payment failed or was cancelled. No money left your account.")));

        var creds = credentialsForPending(pending);
        if (creds.secret() == null || pending.getPaymentId() == null) {
            return ResponseEntity.ok(ApiResponse.ok(pendingShape(pending,
                    "This payment cannot be cancelled yet. This page keeps checking — do not pay again.")));
        }

        // Refresh first: can_cancel and status may have moved.
        var current = verifyAndShape(pending, creds);
        if (!"pending".equals(current.get("status")) && !"otp_required".equals(current.get("status")))
            return ResponseEntity.ok(ApiResponse.ok(current));
        if (!Boolean.TRUE.equals(pending.getCanCancel())) {
            return ResponseEntity.ok(ApiResponse.ok(pendingShape(pending,
                    "This payment cannot be cancelled yet. This page keeps checking — do not pay again.")));
        }

        CallResult res;
        try {
            res = callMegaPay(HttpMethod.POST,
                    PAYMENT_PATH + encodePath(pending.getPaymentId()) + "/cancel",
                    null, creds.secret(), pending.getReference() + "-cancel", "cancel");
        } catch (ApiException e) {
            log.warn("[MegaPay][cancel] uncertain ref='{}' — {}", ref, e.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(pendingShape(pending,
                    "MegaPay did not answer yet. This page keeps checking — do not pay again.")));
        }
        if (res.status() >= 200 && res.status() < 300) {
            updateFromPayment(pending, res.body());
            var providerStatus = lower(pending.getProviderStatus());
            if ("cancelled".equals(providerStatus) || "expired".equals(providerStatus)) {
                var message = "Payment cancelled. No money left your account.";
                markFailed(pending, message);
                return ResponseEntity.ok(ApiResponse.ok(failedShape(pending, message)));
            }
            // Cancel accepted but not terminal yet: verify for truth.
            return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(pending, creds)));
        }
        // 409 or any other rejection: check the existing payment.
        log.warn("[MegaPay][cancel] HTTP {} ref='{}' — verifying existing payment", res.status(), ref);
        return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(pending, creds)));
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Webhook — POST /api/webhooks/megapay
    // Events: payment.successful / payment.failed. The docs state the
    // webhooks are signed but do not give the scheme, so no signature
    // is invented or trusted: the event only tells us WHICH saved
    // order to re-verify through the authenticated GET endpoint.
    // Crediting still requires verified successful + exact reference,
    // pesewas amount, currency and mode, once only — a forged event
    // can never credit, and a forged failure can never kill a payment.
    // ═══════════════════════════════════════════════════════════════════════
    @PostMapping("/api/webhooks/megapay")
    public ResponseEntity<String> webhook(HttpServletRequest request,
                                          @RequestBody(required = false) String rawBody) {
        var hasSignatureHeader = request.getHeaderNames() != null
                && java.util.Collections.list(request.getHeaderNames()).stream()
                        .anyMatch(h -> h != null && h.toLowerCase().contains("signature"));
        Map<String, Object> payload;
        try {
            payload = rawBody == null || rawBody.isBlank() ? Map.of() : parseJsonMap(rawBody);
        } catch (Exception e) {
            log.warn("[MegaPay][webhook] unparseable body — ignoring");
            return ResponseEntity.ok("ignored");
        }
        var event = stringField(payload, "event", "type", "event_type");
        var reference = stringField(payload, "reference");
        var paymentId = paymentIdField(payload);
        log.info("[MegaPay][webhook] event='{}' ref='{}' paymentId='{}' signatureHeader={}",
                event, reference, paymentId, hasSignatureHeader);

        if (!"payment.successful".equals(event) && !"payment.failed".equals(event)) {
            return ResponseEntity.ok("ignored");
        }

        MegaPayPendingPayment pending = null;
        if (reference != null) pending = pendingRepo.findByReference(reference).orElse(null);
        if (pending == null && paymentId != null)
            pending = pendingRepo.findByPaymentId(paymentId).orElse(null);
        if (pending == null) {
            log.warn("[MegaPay][webhook] unknown order ref='{}' paymentId='{}' — no credit",
                    reference, paymentId);
            return ResponseEntity.ok("unknown");
        }
        if ("SUCCESS".equals(pending.getStatus())) {
            return ResponseEntity.ok("already-credited");
        }
        if ("FAILED".equals(pending.getStatus())) {
            return ResponseEntity.ok("already-failed");
        }

        var creds = credentialsForPending(pending);
        if (creds.secret() == null) {
            log.error("[MegaPay][webhook] no usable credentials for ref='{}' — asking for retry",
                    pending.getReference());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("retry");
        }

        try {
            Map<String, Object> shape;
            if (pending.getPaymentId() != null) {
                // Verify the SAVED id; a webhook-supplied id that
                // disagrees is ignored.
                shape = verifyAndShape(pending, creds);
            } else if (paymentId != null) {
                // No saved id yet (uncertain create): the supplied id
                // is only associated after the authenticated GET proves
                // it carries this exact reference.
                shape = verifyCandidatePayment(pending, creds, paymentId);
            } else {
                log.error("[MegaPay][webhook] no payment id to verify ref='{}' — asking for retry",
                        pending.getReference());
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("retry");
            }
            log.info("[MegaPay][webhook] verified ref='{}' outcome='{}'",
                    pending.getReference(), shape.get("status"));
            return ResponseEntity.ok("ok");
        } catch (ApiException e) {
            // Verification itself unreachable: 500 so MegaPay retries;
            // background reconciliation keeps trying either way.
            log.error("[MegaPay][webhook] verification failed ref='{}': {}",
                    pending.getReference(), e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("retry");
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Verify + credit — the only crediting path.
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Verifies the saved payment through GET /payments/:id and shapes
     * the outcome. When no payment id was ever saved (uncertain
     * create), the same reference + Idempotency-Key is replayed to
     * recover the original payment — never a second payment.
     */
    private Map<String, Object> verifyAndShape(MegaPayPendingPayment pending, Credentials creds) {
        if ("SUCCESS".equals(pending.getStatus())) return successShape(pending, false);
        if ("FAILED".equals(pending.getStatus())) {
            return failedShape(pending, pending.getFailureReason() != null
                    ? pending.getFailureReason()
                    : "Payment failed or was cancelled. No money left your account.");
        }
        if (pending.getPaymentId() == null) {
            // Give an in-flight create a moment before replaying it.
            if (pending.getUpdatedAt() != null
                    && pending.getUpdatedAt().isAfter(Instant.now().minusSeconds(15))) {
                return pendingShape(pending, "Payment is still pending.");
            }
            return createWithRetries(pending, creds);
        }
        var verified = getPaymentWithRetries(pending.getPaymentId(), creds, pending.getReference());
        if (verified == null) {
            return pendingShape(pending, "Payment is still pending.");
        }
        return applyVerifiedPayment(pending, verified, false);
    }

    /**
     * Verifies a webhook-supplied payment id against a saved order
     * whose create never returned an id. The id is associated only
     * when the authenticated response carries the exact reference.
     */
    private Map<String, Object> verifyCandidatePayment(MegaPayPendingPayment pending,
                                                       Credentials creds,
                                                       String candidateId) {
        var verified = getPaymentWithRetries(candidateId, creds, pending.getReference());
        if (verified == null) return pendingShape(pending, "Payment is still pending.");
        var verifiedRef = stringField(verified, "reference");
        if (verifiedRef == null || !verifiedRef.equals(pending.getReference())) {
            log.error("[MegaPay] candidate payment '{}' does not carry ref='{}' — not associating",
                    candidateId, pending.getReference());
            return pendingShape(pending, "Payment is still pending.");
        }
        var clash = pendingRepo.findByPaymentId(candidateId).orElse(null);
        if (clash != null && !clash.getReference().equals(pending.getReference())) {
            log.error("[MegaPay] candidate payment '{}' already belongs to ref='{}' — not associating",
                    candidateId, clash.getReference());
            return pendingShape(pending, "Payment is still pending.");
        }
        return applyVerifiedPayment(pending, verified, true);
    }

    /**
     * Applies an authenticated GET /payments/:id result: credit once
     * on successful with exact matches, fail on verified terminal
     * failure, stay pending otherwise.
     */
    private Map<String, Object> applyVerifiedPayment(MegaPayPendingPayment pending,
                                                     Map<String, Object> verified,
                                                     boolean associatePaymentId) {
        if ("SUCCESS".equals(pending.getStatus())) return successShape(pending, false);
        if ("FAILED".equals(pending.getStatus())) {
            return failedShape(pending, pending.getFailureReason() != null
                    ? pending.getFailureReason()
                    : "Payment failed or was cancelled. No money left your account.");
        }
        updateFromPayment(pending, verified, associatePaymentId);
        var providerStatus = lower(pending.getProviderStatus());
        log.info("[MegaPay][verify] ref='{}' paymentId='{}' status='{}' stage='{}'",
                pending.getReference(), pending.getPaymentId(), providerStatus, pending.getStage());

        if ("successful".equals(providerStatus)) {
            return creditFromVerified(pending, verified);
        }
        if (isTerminalFailure(providerStatus)) {
            var reason = extractErrorMessage(verified, null);
            var message = reason != null ? reason : failureMessage(providerStatus);
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        // initiated / pending / unknown: still in flight. If MegaPay
        // now wants the SMS code, hand the checkout back to the page.
        if ("otp_required".equals(lower(pending.getStage()))
                && pending.getCheckoutUrl() != null && !pending.getCheckoutUrl().isBlank()) {
            var out = pendingShape(pending,
                    "Enter the SMS verification code on the MegaPay checkout page.");
            out.put("status", "otp_required");
            out.put("stage", "otp_required");
            out.put("checkoutUrl", pending.getCheckoutUrl());
            return out;
        }
        var out = pendingShape(pending, "Payment is still pending.");
        if (pending.getStage() != null) out.put("stage", pending.getStage());
        if (pending.getCheckoutUrl() != null) out.put("checkoutUrl", pending.getCheckoutUrl());
        return out;
    }

    /**
     * Credits only on a verified successful payment whose reference,
     * exact pesewas amount, currency and mode match the saved order.
     * Mode: when MegaPay reports one it must match; when it does not,
     * the authenticated key is itself mode-scoped (test keys only see
     * test payments, live keys only live), and credentialsForPending
     * already refused a mode change — so the verified payment is in
     * the saved mode by construction. Once-only via the wallet
     * providerRef guard; referral commission after, non-blocking.
     */
    private Map<String, Object> creditFromVerified(MegaPayPendingPayment pending,
                                                   Map<String, Object> verified) {
        var verifiedRef = stringField(verified, "reference");
        var verifiedId = paymentIdField(verified);
        var verifiedPesewas = amountPesewasField(verified);
        var verifiedCurrency = stringField(verified, "currency");
        var verifiedMode = modeField(verified);

        String mismatch = null;
        if (verifiedRef == null || !verifiedRef.equals(pending.getReference()))
            mismatch = "reference";
        else if (verifiedId != null && pending.getPaymentId() != null
                && !verifiedId.equals(pending.getPaymentId()))
            mismatch = "payment id";
        else if (verifiedPesewas == null || verifiedPesewas.longValue() != pending.getAmountPesewas().longValue())
            mismatch = "amount";
        else if (verifiedCurrency == null || !"GHS".equalsIgnoreCase(verifiedCurrency))
            mismatch = "currency";
        else if (verifiedMode != null && pending.getKeyMode() != null
                && !verifiedMode.equals(pending.getKeyMode()))
            mismatch = "mode";

        if (mismatch != null) {
            log.error("[MegaPay][credit] MISMATCH ({}) ref='{}' verifiedRef='{}' verifiedPesewas={} expectedPesewas={} currency='{}' mode='{}' expectedMode='{}' — NOT crediting",
                    mismatch, pending.getReference(), verifiedRef, verifiedPesewas,
                    pending.getAmountPesewas(), verifiedCurrency, verifiedMode, pending.getKeyMode());
            recordInitFailure("credit-mismatch", "Verified payment " + mismatch + " mismatch",
                    maskPhone(pending.getPhoneNumber()));
            pending.setUpdatedAt(Instant.now());
            pendingRepo.save(pending);
            return pendingShape(pending, "Payment is still pending.");
        }

        if (pending.getPaymentId() == null && verifiedId != null) {
            pending.setPaymentId(verifiedId);
        }

        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("provider", "megapay");
        metadata.put("channel", "mobile_money");
        metadata.put("network", pending.getChannel());
        metadata.put("reference", pending.getReference());
        metadata.put("currency", "GHS");
        metadata.put("mode", pending.getKeyMode());
        if (pending.getPaymentId() != null) metadata.put("paymentId", pending.getPaymentId());

        try {
            walletService.credit(pending.getUserId(), pending.getAmount(),
                    TxKind.DEPOSIT, pending.getReference(), metadata);
        } catch (ApiException e) {
            if (e.getStatus() == HttpStatus.CONFLICT) {
                // Already credited by an earlier webhook/poll/reconcile.
                pending.setStatus("SUCCESS");
                if (pending.getCreditedAt() == null) pending.setCreditedAt(Instant.now());
                pending.setUpdatedAt(Instant.now());
                pendingRepo.save(pending);
                log.info("[MegaPay][credit] already credited ref='{}'", pending.getReference());
                return successShape(pending, false);
            }
            throw e;
        }

        pending.setStatus("SUCCESS");
        pending.setCreditedAt(Instant.now());
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[MegaPay][credit] CREDITED ref='{}' amount={} mode={}",
                pending.getReference(), pending.getAmount(), pending.getKeyMode());

        try {
            referralService.attributeCommission(pending.getUserId(), pending.getAmount());
        } catch (Exception e) {
            log.error("[MegaPay] referral commission failed ref='{}': {}",
                    pending.getReference(), e.getMessage(), e);
        }
        return successShape(pending, true);
    }

    /**
     * GET /payments/:id with bounded retries on network errors, 429
     * and 5xx. Returns null when the payment cannot be read right now
     * (404 = not visible to this key/mode, 401/403 = credential
     * problem, exhausted transient failure) — the order stays pending
     * and reconciliation keeps trying; nothing is guessed.
     */
    private Map<String, Object> getPaymentWithRetries(String paymentId, Credentials creds, String reference) {
        for (int attempt = 1; attempt <= MAX_VERIFY_ATTEMPTS; attempt++) {
            CallResult res;
            try {
                res = callMegaPay(HttpMethod.GET, PAYMENT_PATH + encodePath(paymentId),
                        null, creds.secret(), null, "verify");
            } catch (ApiException e) {
                log.warn("[MegaPay][verify] unreachable ref='{}' paymentId='{}' attempt={} — {}",
                        reference, paymentId, attempt, e.getMessage());
                if (attempt < MAX_VERIFY_ATTEMPTS) { sleepQuietly(500L * attempt); continue; }
                return null;
            }
            if (res.status() >= 200 && res.status() < 300) return res.body();
            var detail = extractErrorMessage(res.body(), res.rawBody());
            log.warn("[MegaPay][verify] HTTP {} ref='{}' paymentId='{}' attempt={} detail='{}'",
                    res.status(), reference, paymentId, attempt, detail);
            if (res.status() == 429 && attempt < MAX_VERIFY_ATTEMPTS) {
                sleepQuietly(retryAfterMillis(res, 800L * attempt));
                continue;
            }
            if (res.status() >= 500 && attempt < MAX_VERIFY_ATTEMPTS) {
                sleepQuietly(500L * attempt);
                continue;
            }
            return null;
        }
        return null;
    }

    /**
     * Background reconciliation: re-verify PENDING orders with
     * backoff, so a payment completes even if the user closed the app
     * and the webhook never arrived. DB-backed (survives restarts).
     */
    @Scheduled(fixedDelay = 10_000, initialDelay = 20_000)
    public void reconcilePending() {
        var cutoff = Instant.now().minus(RECONCILE_WINDOW);
        var rows = pendingRepo.findByStatusAndCreatedAtAfterOrderByCreatedAtAsc("PENDING", cutoff);
        if (rows.isEmpty()) return;
        var now = Instant.now();
        int checked = 0;
        for (var pending : rows) {
            if (checked >= RECONCILE_BATCH) break;
            // Backoff by age: fresh orders every ~10s, older ones
            // 30s, then 60s — updatedAt is touched on every check.
            long ageSeconds = Math.max(0, Duration.between(pending.getCreatedAt(), now).getSeconds());
            long minGapSeconds = ageSeconds < 120 ? 9 : (ageSeconds < 600 ? 29 : 59);
            if (pending.getUpdatedAt() != null
                    && pending.getUpdatedAt().isAfter(now.minusSeconds(minGapSeconds))) {
                continue;
            }
            checked++;
            try {
                var creds = credentialsForPending(pending);
                if (creds.secret() == null) {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                    continue;
                }
                var shape = verifyAndShape(pending, creds);
                if ("pending".equals(shape.get("status")) || "otp_required".equals(shape.get("status"))) {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                }
            } catch (Exception e) {
                log.warn("[MegaPay][reconcile] ref='{}' failed: {}",
                        pending.getReference(), e.getMessage());
                try {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                } catch (Exception ignored) { }
            }
        }
        if (checked > 0) log.info("[MegaPay][reconcile] checked {} pending order(s)", checked);
    }

    // ═══════════════════════════════════════════════════════════════════════
    // SA diagnostics + reveal (Gateways tab)
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Test connection for the SA Gateways tab. MegaPay documents no
     * account endpoint, and creating a real payment just to test would
     * prompt a phone — so this reads a deliberately nonexistent
     * payment id: 404 means the API is reachable and the secret was
     * accepted enough to scope the lookup; 401 means the key was
     * rejected; 403 surfaces MegaPay's approval/suspension message.
     */
    @GetMapping("/api/super-admin/gateway/megapay/diagnostics")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnostics(
            @AuthenticationPrincipal User actor) {
        var out = new LinkedHashMap<String, Object>();
        var branch = gatewayService.megaPayKeyStatus(actor.getId());
        var platform = gatewayService.platformMegaPayKeyStatus();
        var creds = credentialsFor(actor);
        out.put("branchKeys", branch);
        out.put("platformKeys", platform);
        out.put("credentialSource", creds.source());
        out.put("mode", creds.mode());
        out.put("secretKeySet", creds.secret() != null);
        out.put("secretKeyLast4", creds.secret() == null ? null
                : creds.secret().substring(Math.max(0, creds.secret().length() - 4)));
        out.put("webhookUrl", webhookUrl);
        out.put("callbackUrl", walletCallbackUrl());
        var lastFailure = LAST_INIT_FAILURE.get();
        out.put("lastInitFailure", lastFailure == null ? null
                : lastFailure.get("kind") + ": " + lastFailure.get("detail") + " at " + lastFailure.get("at"));

        if (creds.secret() == null) {
            out.put("verdict", "MegaPay is not set up yet — save your secret key below, or ask the platform owner to set the platform secret.");
            out.put("connectivity", "not tested (no secret)");
            return ResponseEntity.ok(ApiResponse.ok(out));
        }

        try {
            var res = callMegaPay(HttpMethod.GET, PAYMENT_PATH + "txn_connection_test",
                    null, creds.secret(), null, "diagnostics");
            var detail = extractErrorMessage(res.body(), res.rawBody());
            switch (res.status()) {
                case 200 -> {
                    out.put("verdict", "MegaPay answered and the secret was accepted.");
                    out.put("connectivity", "reachable (HTTP 200)");
                }
                case 404 -> {
                    out.put("verdict", "MegaPay answered and the secret was accepted (the test payment id does not exist, as expected).");
                    out.put("connectivity", "reachable (HTTP 404 for the test id)");
                }
                case 401 -> {
                    out.put("verdict", "MegaPay rejected this secret key — check the key and paste it again.");
                    out.put("connectivity", "reachable, key rejected (HTTP 401)"
                            + (detail != null ? ": " + detail : ""));
                }
                case 403 -> {
                    out.put("verdict", "MegaPay refused this account — it may not be approved yet, or it is suspended.");
                    out.put("connectivity", "reachable, refused (HTTP 403)"
                            + (detail != null ? ": " + detail : ""));
                }
                case 429 -> {
                    out.put("verdict", "MegaPay is rate-limiting requests right now — wait a moment and test again.");
                    out.put("connectivity", "reachable, rate limited (HTTP 429)");
                }
                case 503 -> {
                    out.put("verdict", "MegaPay's processor is unavailable right now — try again shortly.");
                    out.put("connectivity", "processor unavailable (HTTP 503)"
                            + (detail != null ? ": " + detail : ""));
                }
                default -> {
                    out.put("verdict", "MegaPay answered with an unexpected status — see the detail below.");
                    out.put("connectivity", "HTTP " + res.status() + (detail != null ? ": " + detail : ""));
                }
            }
        } catch (ApiException e) {
            out.put("verdict", "Could not reach MegaPay from the server — check again shortly.");
            out.put("connectivity", e.getMessage());
        }
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    /** Decrypted branch secret for the eye toggle (SA-only, audit-logged). */
    @GetMapping("/api/super-admin/gateway/megapay-keys/reveal")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> revealKeys(
            @AuthenticationPrincipal User actor) {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.revealMegaPayKeys(actor)));
    }

    // ═══════════════════════════════════════════════════════════════════════
    // MegaPay HTTP call — every provider call goes through here.
    // HTTP statuses are returned for the caller to interpret; only
    // network/timeout failures throw (as a plain-language 502).
    // ═══════════════════════════════════════════════════════════════════════

    record CallResult(int status, Map<String, Object> body, String rawBody, HttpHeaders headers) {}

    CallResult callMegaPay(HttpMethod method, String path, Map<String, Object> body,
                                   String secret, String idempotencyKey, String tag) {
        var timeout = "create".equals(tag) ? CREATE_TIMEOUT : VERIFY_TIMEOUT;
        try {
            var spec = megaPayClient().method(method)
                    .uri(BASE_URL + path)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + secret)
                    .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
            if (idempotencyKey != null) spec = spec.header("Idempotency-Key", idempotencyKey);
            WebClient.RequestHeadersSpec<?> request = body == null
                    ? spec
                    : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body);
            var result = request.exchangeToMono(response ->
                    response.bodyToMono(String.class).defaultIfEmpty("")
                            .map(raw -> new CallResult(response.statusCode().value(),
                                    parseJsonMapQuiet(raw), raw, response.headers().asHttpHeaders())))
                    .timeout(timeout)
                    .block();
            if (result == null) throw ApiException.internal("MegaPay is currently unavailable");
            log.info("[MegaPay][{}] {} {} -> HTTP {}", tag, method, path, result.status());
            return result;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            var reason = upstreamReason(e);
            log.error("[MegaPay][{}] call failed {} {}: {}", tag, method, path, reason, e);
            throw new ApiException(reason, HttpStatus.BAD_GATEWAY);
        }
    }

    private long retryAfterMillis(CallResult res, long fallbackMillis) {
        try {
            var header = res.headers() == null ? null : res.headers().getFirst("Retry-After");
            if (header != null && !header.isBlank()) {
                long seconds = Long.parseLong(header.trim());
                return Math.min(Math.max(seconds, 0) * 1000L, 3000L);
            }
        } catch (Exception ignored) { }
        return fallbackMillis;
    }

    private void sleepQuietly(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Saved-order updates + response shapes
    // ═══════════════════════════════════════════════════════════════════════

    private void updateFromPayment(MegaPayPendingPayment pending, Map<String, Object> payment) {
        updateFromPayment(pending, payment, true);
    }

    private void updateFromPayment(MegaPayPendingPayment pending,
                                   Map<String, Object> payment,
                                   boolean associatePaymentId) {
        if (payment == null) return;
        var paymentId = paymentIdField(payment);
        if (associatePaymentId && paymentId != null) pending.setPaymentId(paymentId);
        var checkoutUrl = stringField(payment, "checkout_url", "checkoutUrl");
        if (checkoutUrl != null) pending.setCheckoutUrl(checkoutUrl);
        var stage = stringField(payment, "stage");
        if (stage != null) pending.setStage(stage);
        var providerStatus = stringField(payment, "status");
        if (providerStatus != null) pending.setProviderStatus(providerStatus);
        var canCancel = booleanField(payment, "can_cancel", "canCancel");
        if (canCancel != null) pending.setCanCancel(canCancel);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
    }

    private void markFailed(MegaPayPendingPayment pending, String reason) {
        pending.setStatus("FAILED");
        pending.setFailureReason(reason == null ? null
                : (reason.length() > 500 ? reason.substring(0, 500) : reason));
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
    }

    private Map<String, Object> baseShape(MegaPayPendingPayment pending) {
        var out = new LinkedHashMap<String, Object>();
        out.put("reference", pending.getReference());
        out.put("paymentId", pending.getPaymentId());
        out.put("amount", pending.getAmount());
        out.put("amountPesewas", pending.getAmountPesewas());
        out.put("currency", "GHS");
        out.put("mode", pending.getKeyMode());
        out.put("canCancel", Boolean.TRUE.equals(pending.getCanCancel()));
        return out;
    }

    private Map<String, Object> pendingShape(MegaPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("credited", false);
        out.put("status", "pending");
        out.put("message", message);
        return out;
    }

    private Map<String, Object> successShape(MegaPayPendingPayment pending, boolean creditedNow) {
        var out = baseShape(pending);
        out.put("credited", creditedNow);
        out.put("status", "success");
        out.put("message", "Payment successful.");
        return out;
    }

    private Map<String, Object> failedShape(MegaPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("credited", false);
        out.put("status", "failed");
        out.put("message", message);
        return out;
    }

    private boolean isTerminalFailure(String providerStatus) {
        return "failed".equals(providerStatus)
                || "expired".equals(providerStatus)
                || "cancelled".equals(providerStatus)
                || "refunded".equals(providerStatus)
                || "partially_refunded".equals(providerStatus);
    }

    private String failureMessage(String providerStatus) {
        return switch (providerStatus == null ? "" : providerStatus) {
            case "expired" -> "This payment expired before it was completed. No money left your account.";
            case "cancelled" -> "Payment cancelled. No money left your account.";
            case "refunded", "partially_refunded" -> "This payment was refunded and was not credited.";
            default -> "Payment failed or was cancelled. No money left your account.";
        };
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Validation + parsing helpers
    // ═══════════════════════════════════════════════════════════════════════

    private BigDecimal extractValidAmount(User user, Map<String, Object> req) {
        var limits = gatewayService.branchLimitsFor(user);
        var min = limits != null && limits.get("depositMin") != null
                ? new BigDecimal(limits.get("depositMin").toString())
                : new BigDecimal("10");
        var raw = req.get("amount");
        BigDecimal amount;
        try {
            amount = new BigDecimal(raw == null ? "" : raw.toString());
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

    private String normalizeGhanaPhone(String raw) {
        if (raw == null) return null;
        var digits = raw.replaceAll("\\D", "");
        if (digits.startsWith("233") && digits.length() == 12) digits = "0" + digits.substring(3);
        return digits.length() == 10 && digits.startsWith("0") ? digits : null;
    }

    private String normalizeChannel(String raw) {
        var v = raw == null ? "" : raw.trim().toUpperCase();
        return switch (v) {
            case "MTN" -> "MTN";
            case "TELECEL" -> "TELECEL";
            case "AT", "AIRTELTIGO", "AIRTEL_TIGO", "TIGO" -> "AT";
            default -> throw ApiException.badRequest("Choose your network: MTN, Telecel or AT.");
        };
    }

    private String buildReference(UUID userId) {
        return "DEP_" + userId.toString().replace("-", "")
                + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private void assertReferenceBelongsTo(User user, String reference) {
        if (user.getRole() == UserRole.SITE_OWNER) return;
        Matcher m = REF_PATTERN.matcher(reference == null ? "" : reference);
        if (!m.matches()) throw ApiException.badRequest("Invalid reference.");
        var hex = m.group(1);
        var ownerId = UUID.fromString(hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-"
                + hex.substring(12, 16) + "-" + hex.substring(16, 20) + "-" + hex.substring(20));
        if (!ownerId.equals(user.getId())) throw ApiException.forbidden("Reference does not belong to you.");
    }

    private String encodePath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String maskPhone(String phone) {
        if (phone == null || phone.length() < 7) return "***";
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 3);
    }

    private String lower(String value) {
        return value == null ? null : value.trim().toLowerCase();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJsonMap(String raw) throws Exception {
        return objectMapper.readValue(raw, Map.class);
    }

    private Map<String, Object> parseJsonMapQuiet(String raw) {
        try {
            if (raw == null || raw.isBlank()) return Map.of();
            return parseJsonMap(raw);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** The payment object inside a response: top level, data, or payment. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> paymentObject(Map<String, Object> map) {
        if (map == null) return Map.of();
        var nested = map.get("payment");
        if (nested instanceof Map) return (Map<String, Object>) nested;
        var data = map.get("data");
        if (data instanceof Map) {
            var dataMap = (Map<String, Object>) data;
            var inner = dataMap.get("payment");
            if (inner instanceof Map) return (Map<String, Object>) inner;
            return dataMap;
        }
        return map;
    }

    private Object field(Map<String, Object> map, String... names) {
        if (map == null) return null;
        var payment = paymentObject(map);
        for (var name : names) {
            var value = payment.get(name);
            if (value != null) return value;
        }
        for (var name : names) {
            var value = map.get(name);
            if (value != null) return value;
        }
        return null;
    }

    private String stringField(Map<String, Object> map, String... names) {
        var value = field(map, names);
        if (value == null) return null;
        var text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    private String paymentIdField(Map<String, Object> map) {
        return stringField(map, "id", "payment_id", "paymentId");
    }

    private Boolean booleanField(Map<String, Object> map, String... names) {
        var value = field(map, names);
        if (value instanceof Boolean b) return b;
        if (value != null) {
            var text = value.toString().trim();
            if ("true".equalsIgnoreCase(text)) return Boolean.TRUE;
            if ("false".equalsIgnoreCase(text)) return Boolean.FALSE;
        }
        return null;
    }

    private Long amountPesewasField(Map<String, Object> map) {
        var value = field(map, "amount");
        if (value instanceof Map) {
            @SuppressWarnings("unchecked")
            var amountMap = (Map<String, Object>) value;
            value = amountMap.get("amount");
            if (value == null) value = amountMap.get("pesewas");
        }
        if (value == null) return null;
        try {
            return new BigDecimal(value.toString()).longValueExact();
        } catch (Exception e) {
            return null;
        }
    }

    /** TEST/LIVE when MegaPay reports a mode, else null (key-scoped). */
    private String modeField(Map<String, Object> map) {
        var text = stringField(map, "mode", "environment", "key_mode", "keyMode");
        if (text != null) {
            var v = text.trim().toUpperCase();
            if (v.contains("TEST")) return "TEST";
            if (v.contains("LIVE") || v.contains("PROD")) return "LIVE";
            return v;
        }
        var live = booleanField(map, "livemode", "live_mode", "liveMode");
        if (live != null) return live ? "LIVE" : "TEST";
        return null;
    }

    @SuppressWarnings("unchecked")
    private String extractErrorMessage(Map<String, Object> body, String rawBody) {
        if (body != null) {
            var error = body.get("error");
            if (error instanceof Map) {
                var errorMap = (Map<String, Object>) error;
                var message = errorMap.get("message");
                if (message != null && !message.toString().isBlank())
                    return message.toString().trim();
                var fields = errorMap.get("fields");
                if (fields instanceof Map) {
                    for (var value : ((Map<String, Object>) fields).values()) {
                        if (value != null && !value.toString().isBlank())
                            return value.toString().trim();
                    }
                }
            }
            var message = stringField(body, "message", "failure_reason", "failureReason", "reason");
            if (message != null) return message;
        }
        if (rawBody != null && !rawBody.isBlank() && rawBody.length() <= 300
                && !rawBody.trim().startsWith("<")) {
            return rawBody.trim();
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private String extractErrorCode(Map<String, Object> body) {
        if (body == null) return null;
        var error = body.get("error");
        if (error instanceof Map) {
            var code = ((Map<String, Object>) error).get("code");
            if (code != null) return code.toString();
        }
        return stringField(body, "code");
    }
}
