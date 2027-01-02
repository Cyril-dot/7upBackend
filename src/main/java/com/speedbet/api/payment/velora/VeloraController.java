package com.speedbet.api.payment.velora;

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
import jakarta.annotation.PostConstruct;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.netty.http.client.HttpClient;
import reactor.util.retry.Retry;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Velora collection integration — hosted OTP checkout, Ghana MoMo only
 * (GHS). Implemented from the Velora merchant docs exactly:
 *
 *  1. POST /api/wallet/deposit/velora/init {amount, phone, name?}
 *     The pending order (customer, expected amount, globally unique
 *     DEP_ reference) is SAVED FIRST, then the backend calls
 *     POST https://elsemat.marketpaygh.online/api/payments/initialize/
 *     with the merchant secret as Bearer auth. HTTP 200 answers
 *     status "otp_required", checkout_required true and a checkout_url;
 *     initialization sends only an SMS verification code, never a MoMo
 *     charge. The frontend redirects the customer's browser to the
 *     EXACT checkout_url, where they enter the 6-digit OTP, confirm,
 *     and authorize the MoMo prompt on their network. We never collect
 *     a MoMo PIN.
 *  2. GET /api/wallet/deposit/velora/status?ref=... — frontend poll
 *     after the customer returns; server-to-server
 *     GET /api/payments/verify/<reference>/.
 *  3. POST /api/webhooks/velora — signed success callback
 *     (X-AlphaPay-Signature: hex HMAC-SHA256 of the exact raw body,
 *     keyed with the merchant secret). Best effort only: even after
 *     the signature passes we verify through the authenticated
 *     endpoint before crediting.
 *
 * Crediting rule (docs): require verify status "success" AND match the
 * saved reference, exact gross amount and GHS currency. Credit exactly
 * once — the wallet credit is keyed by our reference (unique ledger
 * entry under the wallet lock) and the pending row flips to SUCCESS.
 * Accepted initialization, a correct OTP, a browser redirect or a
 * pending status is NOT payment success.
 *
 * Timeout rule (docs): initialize gets up to 60s (10s connect). If the
 * response is uncertain (timeout/5xx) we keep the ORIGINAL reference
 * and verify it — we NEVER re-POST a collection and never switch to
 * the alternative API base to repeat one. A duplicate reference (409)
 * likewise verifies the existing order instead of charging again.
 *
 * Credentials: branch secret + approved domain (SA-set in the Gateways
 * panel, encrypted at rest), else platform (owner-set), else env
 * POTPAY_SECRET_KEY + VELORA_APPROVED_DOMAIN. The secret never leaves
 * this backend. Money rule: wallet credited the FULL deposit amount,
 * no fee added on top (Velora's configured collection fee is the
 * merchant's side; rate to confirm with Velora admin).
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class VeloraController {

    // DEP_<32 hex userId without dashes>_<12 hex random> (same as the
    // other Ghana gateways, so the userId is recoverable from every
    // later call and callback).
    private static final Pattern REF_PATTERN = Pattern.compile("^DEP_([0-9a-f]{32})_[0-9a-f]{12}$");

    // Docs: include /api exactly once, trailing slash on each endpoint.
    private static final String BASE_URL = "https://elsemat.marketpaygh.online/api";
    private static final String INITIALIZE_PATH = "/payments/initialize/";
    private static final String VERIFY_PATH = "/payments/verify/";
    private static final String CONNECTIVITY_PATH = "/businesses/me/";

    // Docs: allow up to 60s for initialization; 10s connection timeout.
    private static final Duration INIT_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(15);
    private static final int CONNECT_TIMEOUT_MS = 10_000;

    // Background reconciliation window: OTP lives 10 minutes and prompt
    // attempts are capped inside ~10 minutes, so an hour of verifying a
    // pending order is generous; after that it is left for support.
    private static final Duration RECONCILE_WINDOW = Duration.ofMinutes(60);
    private static final int RECONCILE_BATCH = 50;

    private final WalletService    walletService;
    private final ReferralService  referralService;
    private final ObjectMapper     objectMapper;
    private final GatewayService   gatewayService;
    private final VeloraPendingPaymentRepository pendingRepo;

    // Env fallback credentials (docs name the secret POTPAY_SECRET_KEY).
    // Panel credentials (branch, then platform) win over these.
    @Value("${POTPAY_SECRET_KEY:}")
    private String envSecret;
    @Value("${VELORA_APPROVED_DOMAIN:}")
    private String envDomain;
    @Value("${app.velora.callback-url:https://sevenupbackend-v59c.onrender.com/api/webhooks/velora}")
    private String callbackUrl;

    // Where a customer's BROWSER lands after Velora checkout (v264):
    // Velora redirects the browser to the callback_url we supplied at
    // initialize, so non-POST hits on /api/webhooks/velora 302 here.
    // Env-overridable so the domain can change without a code push.
    // v265: default is the origin users actually use
    // (7up-six.vercel.app) — redirecting to 7upsport.com landed them
    // on the wrong origin with no session / pending reference.
    @Value("${SITE_BASE_URL:https://7up-six.vercel.app}")
    private String siteBaseUrl;

    /** Dedicated client: docs require a 10s connection timeout. */
    private WebClient veloraClient() {
        var http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MS);
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(http))
                .build();
    }

    @PostConstruct
    public void logVeloraHealthAtStartup() {
        try {
            var h = probeConnectivity(null);
            log.info("[Velora][startup] baseUrl='{}' reachable={} status={} error={}",
                    BASE_URL, h.get("reachable"), h.get("status"), h.get("error"));
        } catch (Exception e) {
            log.warn("[Velora][startup] connectivity check failed — {}", e.getMessage());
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

    /** Short plain-language reason for an upstream failure (no stack traces leave the server). */
    private String upstreamReason(Throwable e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof java.net.UnknownHostException)
                return "Could not reach Velora — could not resolve elsemat.marketpaygh.online";
            if (t instanceof ConnectException)
                return "Could not reach Velora — connection refused";
            if (t instanceof SocketTimeoutException || t instanceof TimeoutException)
                return "Velora did not answer in time";
            if (t instanceof SSLException)
                return "Could not reach Velora — secure connection failed";
            t = t.getCause();
        }
        if (e != null && (e.getClass().getSimpleName().contains("Decoding") || e.getClass().getSimpleName().contains("Json")))
            return "Velora returned an unexpected response";
        return "Velora is currently unavailable";
    }

    // ─── Credential resolution: branch -> platform DB -> env ─────────────
    // Secret and domain always come from the SAME source (both-or-neither
    // is enforced at save time), so a branch secret is never paired with
    // the platform domain or the reverse.

    private record Credentials(String secret, String domain, String source) {}

    private Credentials credentialsFor(User user) {
        if (user != null) {
            try {
                var saId = gatewayService.resolveBranchSuperAdmin(user);
                if (saId.isPresent()) {
                    var secret = gatewayService.branchVeloraSecretKey(saId.get());
                    var domain = gatewayService.branchVeloraDomain(saId.get());
                    if (secret.isPresent() && domain.isPresent())
                        return new Credentials(secret.get(), domain.get(), "branch");
                }
            } catch (Exception e) {
                log.warn("Velora credential resolution fell back to platform: {}", e.getMessage());
            }
        }
        return platformOrEnvCredentials();
    }

    private Credentials credentialsForUserId(UUID userId) {
        try {
            var saId = gatewayService.resolveBranchSuperAdminId(userId);
            if (saId.isPresent()) {
                var secret = gatewayService.branchVeloraSecretKey(saId.get());
                var domain = gatewayService.branchVeloraDomain(saId.get());
                if (secret.isPresent() && domain.isPresent())
                    return new Credentials(secret.get(), domain.get(), "branch");
            }
        } catch (Exception e) {
            log.warn("Velora credential resolution fell back to platform: {}", e.getMessage());
        }
        return platformOrEnvCredentials();
    }

    private Credentials platformOrEnvCredentials() {
        var secret = gatewayService.platformVeloraSecretKey();
        var domain = gatewayService.platformVeloraDomain();
        if (secret.isPresent() && domain.isPresent())
            return new Credentials(secret.get(), domain.get(), "platform");
        if (envSecret != null && !envSecret.isBlank()
                && envDomain != null && !envDomain.isBlank())
            return new Credentials(envSecret.trim(), envDomain.trim().toLowerCase(), "env");
        return new Credentials(null, null, "none");
    }

    private Credentials requireCredentials(User user) {
        var creds = credentialsFor(user);
        if (creds.secret() == null || creds.domain() == null) {
            throw ApiException.badRequest(
                    "Velora is not set up for this branch yet — save your Velora secret and approved domain in the Gateways tab, or ask the platform owner to set the platform credentials.");
        }
        return creds;
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Step 1 — Save the pending order, initialize, hand back checkout_url
    // Body: { "amount": 50, "phone": "0241234567", "name": "Full Name" }
    // ═══════════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/velora/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> init(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        gatewayService.requireDepositsEnabled(user);
        gatewayService.requireGhGatewayNotManual(user); // v297
        log.info("[Velora][init] START — userId='{}'", user.getId());

        var amount = extractValidAmount(user, req);

        String phone = null;
        var rawPhone = req.get("phone");
        if (rawPhone != null && !rawPhone.toString().isBlank()) {
            phone = normalizeGhanaPhone(rawPhone.toString().trim());
        }
        if (phone == null) {
            throw ApiException.badRequest("Enter your MoMo number.");
        }

        String name = null;
        var rawName = req.get("name");
        if (rawName != null && !rawName.toString().isBlank()) name = rawName.toString().trim();
        if (name == null) {
            var accountName = ((user.getFirstName() == null ? "" : user.getFirstName()) + " "
                    + (user.getLastName() == null ? "" : user.getLastName())).trim();
            if (!accountName.isBlank()) name = accountName;
        }
        if (name == null || name.isBlank()) {
            throw ApiException.badRequest("Enter your full name.");
        }
        if (name.length() > 120) name = name.substring(0, 120);

        var creds = requireCredentials(user);
        var reference = buildReference(user.getId());

        // Docs: save the pending order with its customer, expected amount
        // and globally unique reference BEFORE initialization.
        var pending = pendingRepo.save(VeloraPendingPayment.builder()
                .reference(reference)
                .userId(user.getId())
                .amount(amount)
                .currency("GHS")
                .phoneNumber(phone)
                .customerName(name)
                .status("PENDING")
                .build());

        var body = new LinkedHashMap<String, Object>();
        body.put("reference", reference);
        body.put("amount", amount.setScale(2, RoundingMode.HALF_UP).toPlainString());
        body.put("currency", "GHS");
        body.put("domain", creds.domain());
        body.put("phone_number", phone);
        body.put("customer_name", name);
        body.put("callback_url", callbackUrl);

        Map<String, Object> created;
        try {
            created = callVelora(HttpMethod.POST, INITIALIZE_PATH, body, creds.secret(), "initialize");
        } catch (UpstreamException e) {
            if (e.status == 409) {
                // Duplicate reference: verify the existing order, never
                // create another charge (docs).
                log.warn("[Velora][init] 409 duplicate reference='{}' — verifying existing order", reference);
                return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(user, pending, creds)));
            }
            if (e.status >= 400 && e.status < 500) {
                // Validation/auth/approval/cooldown rejection: no OTP was
                // sent and no charge can follow, so the order is failed.
                // The provider's message is surfaced verbatim.
                var detail = extractErrorMessage(e.body);
                markFailed(pending, detail);
                recordInitFailure("initialize-" + e.status, detail, maskPhone(phone));
                log.warn("[Velora][init] initialize rejected ref='{}' status={} detail='{}'",
                        reference, e.status, detail);
                throw new ApiException(detail, HttpStatus.valueOf(e.status));
            }
            // 5xx: the collection may or may not exist. Keep the original
            // reference and verify it — never re-POST (docs).
            recordInitFailure("initialize-" + e.status, extractErrorMessage(e.body), maskPhone(phone));
            log.error("[Velora][init] initialize uncertain ref='{}' status={} — verifying original reference",
                    reference, e.status);
            return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(user, pending, creds)));
        } catch (ApiException e) {
            // Timeout / network: same rule — preserve the reference and
            // verify it before anything else. No second POST, ever.
            recordInitFailure("initialize-uncertain", e.getMessage(), maskPhone(phone));
            log.error("[Velora][init] initialize uncertain ref='{}' — {} — verifying original reference",
                    reference, e.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(user, pending, creds)));
        }

        var status = stringField(created, "status");
        if (isTerminalFailure(status)) {
            // Initialize itself failed: record the provider reason
            // verbatim and answer failed — never redirect to checkout.
            var reason = extractErrorMessageFromMap(created);
            markFailed(pending, reason);
            recordInitFailure("initialize-failed", reason, maskPhone(phone));
            log.warn("[Velora][init] initialize status='{}' ref='{}' reason='{}'",
                    status, reference, reason);
            var out = new LinkedHashMap<String, Object>();
            out.put("reference", reference);
            out.put("credited", false);
            out.put("status", "failed");
            out.put("message", reason != null ? reason
                    : "Payment failed or was cancelled. No money left your account.");
            out.put("amount", amount);
            out.put("currency", "GHS");
            return ResponseEntity.ok(ApiResponse.ok(out));
        }
        var checkoutUrl = stringField(created, "checkout_url");
        if (checkoutUrl == null) checkoutUrl = stringField(created, "checkoutUrl");
        var returnedRef = stringField(created, "reference");
        if (returnedRef != null && !returnedRef.equals(reference)) {
            log.error("[Velora][init] initialize returned a different reference '{}' for ref='{}' — not redirecting",
                    returnedRef, reference);
            recordInitFailure("reference-mismatch", "Initialize returned a different reference", maskPhone(phone));
            return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(user, pending, creds)));
        }
        if (checkoutUrl == null || checkoutUrl.isBlank()) {
            // Docs: HTTP 200 carries checkout_url. Without it there is
            // nowhere to send the customer; the order stays PENDING and
            // reconciliation keeps verifying the original reference.
            log.error("[Velora][init] initialize 200 without checkout_url ref='{}' status='{}'", reference, status);
            recordInitFailure("no-checkout-url", "Initialize returned no checkout_url", maskPhone(phone));
            return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(user, pending, creds)));
        }

        pending.setCheckoutUrl(checkoutUrl);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[Velora][init] DONE — userId='{}' ref='{}' amountGHS={} status='{}' — redirecting to hosted checkout",
                user.getId(), reference, amount, status);

        var out = new LinkedHashMap<String, Object>();
        out.put("reference", reference);
        out.put("checkoutUrl", checkoutUrl);
        out.put("status", status != null ? status : "otp_required");
        out.put("amount", amount);
        out.put("currency", "GHS");
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Step 2 — Status poll (frontend, after returning from checkout)
    // GET /api/wallet/deposit/velora/status?ref=DEP_...
    // ═══════════════════════════════════════════════════════════════════════
    @GetMapping("/api/wallet/deposit/velora/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @RequestParam("ref") String ref) {

        if (ref == null || ref.isBlank()) {
            throw ApiException.badRequest("ref is required.");
        }
        assertReferenceBelongsTo(user, ref);
        log.info("[Velora][status] userId='{}' ref='{}'", user.getId(), ref);

        // DB short-circuit: this ref already has a DEPOSIT row, so the
        // wallet is credited and no provider verify is needed.
        var alreadyCredited = walletService.creditedDepositAmount(ref);
        if (alreadyCredited.isPresent()) {
            log.info("[Velora][status] SHORT-CIRCUIT — ref='{}' already credited", ref);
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
            var out = new LinkedHashMap<String, Object>();
            out.put("reference", ref);
            out.put("credited", false);
            out.put("status", "success");
            out.put("message", "Payment was already processed.");
            out.put("amount", pending.getAmount());
            out.put("currency", "GHS");
            return ResponseEntity.ok(ApiResponse.ok(out));
        }
        if ("FAILED".equals(pending.getStatus())) {
            var out = new LinkedHashMap<String, Object>();
            out.put("reference", ref);
            out.put("credited", false);
            out.put("status", "failed");
            out.put("message", pending.getFailureReason() != null
                    ? pending.getFailureReason()
                    : "Payment failed or was cancelled. No money left your account.");
            out.put("amount", pending.getAmount());
            out.put("currency", "GHS");
            return ResponseEntity.ok(ApiResponse.ok(out));
        }

        var creds = credentialsFor(user);
        if (creds.secret() == null) {
            // Credentials were removed mid-payment: the callback and the
            // background verifier cannot verify either. Stay pending —
            // never guess success or failure.
            var out = new LinkedHashMap<String, Object>();
            out.put("credited", false);
            out.put("status", "pending");
            out.put("message", "Payment is still pending.");
            out.put("amount", pending.getAmount());
            out.put("currency", "GHS");
            return ResponseEntity.ok(ApiResponse.ok(out));
        }
        return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(user, pending, creds)));
    }

    /**
     * Verifies the saved order through the authenticated endpoint and
     * shapes the frontend answer. Credits exactly once on a matching
     * success. A verify that cannot be reached answers pending (the
     * order may still settle; reconciliation keeps trying) — never a
     * guessed success or failure.
     */
    private Map<String, Object> verifyAndShape(User user, VeloraPendingPayment pending, Credentials creds) {
        var ref = pending.getReference();
        Map<String, Object> verified;
        try {
            verified = callVelora(HttpMethod.GET, VERIFY_PATH + ref + "/", null, creds.secret(), "verify");
        } catch (UpstreamException e) {
            if (e.status == 404) {
                // Not visible to Velora yet (initialize may not have
                // landed). Pending — the poll/reconciliation retries.
                log.info("[Velora][verify] ref='{}' not found yet — treating as pending", ref);
                return pendingShape(pending, "Payment is still pending.");
            }
            log.warn("[Velora][verify] ref='{}' verify HTTP {} — staying pending", ref, e.status);
            return pendingShape(pending, "Payment is still pending.");
        } catch (ApiException e) {
            log.warn("[Velora][verify] ref='{}' verify unreachable — {} — staying pending", ref, e.getMessage());
            return pendingShape(pending, "Payment is still pending.");
        }

        var rawStatus = stringField(verified, "status");
        if ("success".equalsIgnoreCase(rawStatus)) {
            boolean credited = creditFromVerified(pending, verified);
            var out = new LinkedHashMap<String, Object>();
            out.put("reference", ref);
            out.put("credited", credited);
            out.put("status", "success");
            out.put("message", credited
                    ? "Payment verified. Your wallet has been credited."
                    : "Payment was already processed.");
            out.put("amount", pending.getAmount());
            out.put("currency", "GHS");
            return out;
        }
        if (isTerminalFailure(rawStatus)) {
            var reason = extractErrorMessageFromMap(verified);
            log.warn("[Velora][verify] ref='{}' status='{}' reason='{}'",
                    ref, rawStatus, reason);
            markFailed(pending, reason);
            var out = new LinkedHashMap<String, Object>();
            out.put("reference", ref);
            out.put("credited", false);
            out.put("status", "failed");
            out.put("message", reason != null ? reason
                    : "Payment failed or was cancelled. No money left your account.");
            out.put("amount", pending.getAmount());
            out.put("currency", "GHS");
            return out;
        }
        // otp_required / pending / anything unrecognised: wait. Never
        // default to success, never re-charge.
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        var out = pendingShape(pending, "Payment is still pending.");
        if (pending.getCheckoutUrl() != null) out.put("checkoutUrl", pending.getCheckoutUrl());
        return out;
    }

    private Map<String, Object> pendingShape(VeloraPendingPayment pending, String message) {
        var out = new LinkedHashMap<String, Object>();
        out.put("reference", pending.getReference());
        out.put("credited", false);
        out.put("status", "pending");
        out.put("message", message);
        out.put("amount", pending.getAmount());
        out.put("currency", "GHS");
        return out;
    }
    // ═══════════════════════════════════════════════════════════════════════
    // BROWSER RETURN — non-POST /api/webhooks/velora (v264).
    // Velora's hosted checkout redirects the customer's browser to the
    // callback_url supplied at initialize. That URL is our signed
    // server-to-server webhook, so browsers used to land on a 403.
    // Any hit that is not the signed JSON POST now 302s to the 7UP
    // wallet page, where the frontend resume-polls the pending
    // reference and shows the credit land. Query params Velora may
    // append are ignored. The signed POST below is untouched: an
    // unsigned POST still never credits anything.
    // ═══════════════════════════════════════════════════════════════════════
    @RequestMapping(value = "/api/webhooks/velora",
            method = {RequestMethod.GET, RequestMethod.HEAD, RequestMethod.PUT,
                      RequestMethod.DELETE, RequestMethod.PATCH})
    public ResponseEntity<Void> webhookBrowserReturn(HttpServletRequest request) {
        String base = siteBaseUrl == null ? "" : siteBaseUrl.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.isEmpty()) base = "https://7up-six.vercel.app";
        String target = base + "/#/wallet";
        log.info("[Velora][Webhook] Browser return ({}) \u2014 redirecting to {}",
                request.getMethod(), target);
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, target)
                .build();
    }


    // ═══════════════════════════════════════════════════════════════════════
    // CALLBACK — POST /api/webhooks/velora (covered by POST /api/webhooks/**
    // permitAll). Header X-AlphaPay-Signature: hex HMAC-SHA256 of the exact
    // raw body, keyed with the merchant secret, constant-time compared.
    // Event payment.succeeded with data {reference, amount, currency,
    // status, paid_at}. Delivery is best effort and the callback is NOT
    // proof of payment: after the signature passes we verify through the
    // authenticated endpoint and apply the same once-only match checks.
    // ═══════════════════════════════════════════════════════════════════════
    @PostMapping("/api/webhooks/velora")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "X-AlphaPay-Signature", required = false) String signature,
            HttpServletRequest request) {

        log.info("[Velora][Webhook] HIT — remote='{}'", request.getRemoteAddr());

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("[Velora][Webhook] Failed to read body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        if (signature == null || signature.isBlank()) {
            log.warn("[Velora][Webhook] REJECTED — missing X-AlphaPay-Signature");
            return ResponseEntity.status(400).body("Missing signature");
        }

        // Peek (untrusted) only to learn whose secret signs this payment:
        // the reference embeds the userId, so a branch that set its own
        // Velora credentials verifies with that secret; everyone else
        // uses the platform secret, then the env secret.
        String refFromPayload = null;
        String eventType = "";
        try {
            @SuppressWarnings("unchecked")
            var peek = (Map<String, Object>) objectMapper
                    .readValue(new String(rawBody, StandardCharsets.UTF_8), Map.class);
            refFromPayload = extractReference(peek);
            if (peek.get("event") != null) eventType = String.valueOf(peek.get("event"));
            else if (peek.get("type") != null) eventType = String.valueOf(peek.get("type"));
        } catch (Exception ignored) { }

        var refUserId = refFromPayload != null ? parseUserIdFromReference(refFromPayload) : null;
        var creds = refUserId != null ? credentialsForUserId(refUserId) : platformOrEnvCredentials();
        if (creds.secret() == null) {
            log.warn("[Velora][Webhook] REJECTED — no Velora secret configured to verify against");
            return ResponseEntity.status(400).body("Not configured");
        }
        if (!verifySignature(rawBody, signature.trim(), creds.secret())) {
            log.warn("[Velora][Webhook] REJECTED — HMAC mismatch (wrong secret?)");
            return ResponseEntity.status(400).body("Invalid signature");
        }

        if (refFromPayload == null || refFromPayload.isBlank()) {
            // Signed but carries no reference: nothing to verify or
            // record. Acknowledge so Velora stops retrying.
            log.info("[Velora][Webhook] Ignored event='{}' (no reference)", eventType);
            return ResponseEntity.ok("Ignored");
        }
        var pending = pendingRepo.findByReference(refFromPayload).orElse(null);
        if (pending == null) {
            // Signed but unknown to us: nothing saved to match against,
            // so nothing can be credited. 200 so Velora stops retrying.
            log.warn("[Velora][Webhook] Unknown reference='{}' — not crediting", refFromPayload);
            return ResponseEntity.ok("OK-UNKNOWN-REFERENCE");
        }
        if ("SUCCESS".equals(pending.getStatus())) {
            return ResponseEntity.ok("OK-ALREADY-CREDITED");
        }

        // Never credit from the callback body — verify server-to-server.
        Map<String, Object> verified;
        try {
            verified = callVelora(HttpMethod.GET, VERIFY_PATH + refFromPayload + "/", null,
                    creds.secret(), "verify");
        } catch (Exception e) {
            // Best-effort delivery: answer 500 so Velora may retry, and
            // the background reconciliation keeps verifying meanwhile.
            log.error("[Velora][Webhook] Verify failed for ref='{}' — {}", refFromPayload, e.getMessage());
            return ResponseEntity.status(500).body("Verify failed");
        }
        var rawStatus = stringField(verified, "status");
        if (isTerminalFailure(rawStatus)) {
            // Record the provider reason so the status endpoint can
            // surface it verbatim when the customer returns.
            var reason = extractErrorMessageFromMap(verified);
            if (!"FAILED".equals(pending.getStatus())) markFailed(pending, reason);
            log.warn("[Velora][Webhook] ref='{}' status='{}' reason='{}' — marked failed",
                    refFromPayload, rawStatus, reason);
            return ResponseEntity.ok("OK-FAILED-RECORDED");
        }
        if (!"success".equalsIgnoreCase(rawStatus)) {
            log.warn("[Velora][Webhook] Verify says status='{}' for ref='{}' — NOT crediting",
                    rawStatus, refFromPayload);
            return ResponseEntity.ok("OK-NOT-SUCCESS");
        }
        try {
            creditFromVerified(pending, verified);
        } catch (ApiException e) {
            // Match failure (amount/currency/reference): do not credit,
            // do not ask for retries of a callback that can never pass.
            log.error("[Velora][Webhook] Credit refused for ref='{}' — {}", refFromPayload, e.getMessage());
            return ResponseEntity.ok("OK-NOT-CREDITED");
        }
        log.info("[Velora][Webhook] COMPLETE — ref='{}' 200 OK", refFromPayload);
        return ResponseEntity.ok("OK");
    }

    // ─── Background reconciliation ──────────────────────────────────────────
    // Docs: poll from the backend with backoff, initially around ten
    // seconds, and retain background reconciliation. DB-backed (not
    // in-memory) so a restart loses nothing: every 10s, pending orders
    // inside the window are verified oldest-first with age-based
    // backoff (10s fresh, 30s after 2 min, 60s after 10 min). Success
    // credits once, failed drops out. Never throws, never re-POSTs.
    @Scheduled(fixedDelay = 10_000)
    public void reconcilePendingPayments() {
        var now = Instant.now();
        var rows = pendingRepo.findByStatusAndCreatedAtAfterOrderByCreatedAtAsc(
                "PENDING", now.minus(RECONCILE_WINDOW));
        if (rows.isEmpty()) return;
        int checked = 0;
        for (var pending : rows) {
            if (checked >= RECONCILE_BATCH) break;
            long ageSec = Duration.between(pending.getCreatedAt(), now).getSeconds();
            long sinceUpdateSec = Duration.between(pending.getUpdatedAt(), now).getSeconds();
            long backoffSec = ageSec < 120 ? 10 : ageSec < 600 ? 30 : 60;
            if (sinceUpdateSec < backoffSec) continue;
            checked++;
            try {
                var creds = credentialsForUserId(pending.getUserId());
                if (creds.secret() == null) continue;
                var verified = callVelora(HttpMethod.GET,
                        VERIFY_PATH + pending.getReference() + "/", null, creds.secret(), "verify");
                var rawStatus = stringField(verified, "status");
                if ("success".equalsIgnoreCase(rawStatus)) {
                    boolean credited = creditFromVerified(pending, verified);
                    log.info("[Velora][reconcile] ref='{}' {} in background",
                            pending.getReference(), credited ? "credited" : "already credited");
                } else if (isTerminalFailure(rawStatus)) {
                    var reason = extractErrorMessageFromMap(verified);
                    markFailed(pending, reason);
                    log.info("[Velora][reconcile] ref='{}' status='{}' reason='{}' — dropping",
                            pending.getReference(), rawStatus, reason);
                } else {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                }
            } catch (ApiException e) {
                // Match failure on a success verify: creditFromVerified
                // already logged loudly. Touch updatedAt so the backoff
                // applies instead of hammering every 10s.
                pending.setUpdatedAt(Instant.now());
                pendingRepo.save(pending);
                log.warn("[Velora][reconcile] ref='{}' check refused — {}",
                        pending.getReference(), e.getMessage());
            } catch (Exception e) {
                pending.setUpdatedAt(Instant.now());
                pendingRepo.save(pending);
                log.warn("[Velora][reconcile] ref='{}' check failed — {} — retrying with backoff",
                        pending.getReference(), e.getMessage());
            }
        }
    }

    // ─── Diagnostics + key reveal ───────────────────────────────────────────
    // Diagnostics: what credentials are in effect (source + last4 +
    // domain, NEVER the secret), whether this server can reach Velora
    // (GET /api/businesses/me/ — 401 JSON = reachable, auth required;
    // 403 = approval/domain/collections need attention; 200 = key
    // accepted), and the last init failure. Super-admin only, own branch.
    @GetMapping("/api/super-admin/gateway/velora/diagnostics")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can run Velora diagnostics for their branch.");
        var creds = credentialsFor(actor);
        var out = new LinkedHashMap<String, Object>();
        out.put("key", gatewayService.veloraKeyStatus(actor.getId()));
        out.put("credentialSource", creds.source());
        out.put("domain", creds.domain());
        out.put("callbackUrl", callbackUrl);
        out.put("connectivity", probeConnectivity(creds.secret()));
        out.put("lastInitFailure", LAST_INIT_FAILURE.get());
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    @GetMapping("/api/super-admin/gateway/velora-keys/reveal")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> revealKeys(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can view their branch Velora secret.");
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.revealVeloraKeys(actor)));
    }

    /**
     * Docs connectivity check: GET /api/businesses/me/. With a secret:
     * 200 = key accepted; 401 = reachable, key rejected/auth required;
     * 403 = reached, but approval/domain/collections need attention.
     * Without a secret a 401 JSON still proves reachability.
     */
    private Map<String, Object> probeConnectivity(String secret) {
        var out = new LinkedHashMap<String, Object>();
        long start = System.currentTimeMillis();
        try {
            var spec = veloraClient().get().uri(BASE_URL + CONNECTIVITY_PATH)
                    .accept(MediaType.APPLICATION_JSON);
            if (secret != null && !secret.isBlank())
                spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + secret);
            var res = spec.exchange().timeout(Duration.ofSeconds(10)).block();
            int status = res != null ? res.statusCode().value() : 0;
            String body = "";
            if (res != null) {
                try { body = res.bodyToMono(String.class).defaultIfEmpty("").block(); } catch (Exception ignored) { }
            }
            out.put("reachable", true);
            out.put("status", status);
            out.put("ms", System.currentTimeMillis() - start);
            out.put("error", null);
            out.put("verdict", status == 200 ? "key accepted"
                    : status == 401 ? (secret == null || secret.isBlank()
                            ? "reachable — authentication required"
                            : "reachable — key rejected")
                    : status == 403 ? "reached — check approval, allowed domain and collections"
                    : "upstream HTTP " + status);
            out.put("message", extractErrorMessage(body));
        } catch (Exception e) {
            log.warn("[Velora][diagnostics] connectivity probe failed — {}", e.getMessage());
            out.put("reachable", false);
            out.put("status", null);
            out.put("ms", System.currentTimeMillis() - start);
            out.put("error", upstreamReason(e));
            out.put("verdict", "unreachable");
            out.put("message", null);
        }
        return out;
    }

    // ─── Wallet crediting ─────────────────────────────────────────────────────

    /**
     * Credits a verified success exactly once, after the docs match
     * checks against the SAVED order: same reference, exact gross
     * amount, GHS currency. A mismatch throws (nothing credited) so
     * every caller logs it loudly instead of paying the wrong amount.
     * Returns true when this call credited, false when the reference
     * was already credited by an earlier poll/callback/reconcile.
     */
    private boolean creditFromVerified(VeloraPendingPayment pending, Map<String, Object> verified) {
        var ref = pending.getReference();
        var verifiedRef = stringField(verified, "reference");
        if (verifiedRef != null && !verifiedRef.equals(ref)) {
            log.error("[Velora][credit] Reference mismatch — saved='{}' verified='{}' — NOT crediting",
                    ref, verifiedRef);
            throw ApiException.badRequest("Velora verify returned a different reference.");
        }
        var verifiedCurrency = stringField(verified, "currency");
        if (verifiedCurrency != null && !"GHS".equalsIgnoreCase(verifiedCurrency)) {
            log.error("[Velora][credit] Currency mismatch ref='{}' — saved GHS, verified '{}' — NOT crediting",
                    ref, verifiedCurrency);
            throw ApiException.badRequest("Velora verify returned a different currency.");
        }
        var verifiedAmount = amountField(verified);
        if (verifiedAmount == null) {
            log.error("[Velora][credit] Verify response missing amount ref='{}' — NOT crediting", ref);
            throw ApiException.badRequest("Invalid verify response from Velora.");
        }
        if (verifiedAmount.compareTo(pending.getAmount()) != 0) {
            log.error("[Velora][credit] Amount mismatch ref='{}' — saved {} verified {} — NOT crediting",
                    ref, pending.getAmount(), verifiedAmount);
            throw ApiException.badRequest("Velora verify amount does not match the saved order.");
        }
        return handleDeposit(pending);
    }

    private boolean handleDeposit(VeloraPendingPayment pending) {
        var ref = pending.getReference();
        var amount = pending.getAmount();
        log.info("[Velora][handleDeposit] START — userId='{}' amountGHS={} ref='{}'",
                pending.getUserId(), amount, ref);
        boolean credited;
        try {
            // Full deposit amount credited, no fee on top. The reference
            // is the unique ledger key: a duplicate credit 409s under
            // the wallet lock, so poll + callback + reconcile racing
            // can never double-credit.
            walletService.credit(pending.getUserId(), amount, TxKind.DEPOSIT, ref,
                    Map.of("provider", "velora", "channel", "mobile_money",
                            "reference", ref, "currency", "GHS"));
            credited = true;
            log.info("[Velora][handleDeposit] CREDITED GHS {} — userId='{}' ref='{}'",
                    amount, pending.getUserId(), ref);
        } catch (ApiException ex) {
            if (ex.getStatus().value() == 409) {
                log.info("[Velora][handleDeposit] Duplicate ref='{}' — already credited, skipping", ref);
                credited = false;
            } else {
                log.error("[Velora][handleDeposit] credit FAILED — userId='{}' ref='{}' — {}",
                        pending.getUserId(), ref, ex.getMessage(), ex);
                throw ex;
            }
        }
        pending.setStatus("SUCCESS");
        pending.setCreditedAt(Instant.now());
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        if (credited) {
            try {
                referralService.attributeCommission(pending.getUserId(), amount);
            } catch (Exception ex) {
                // Commission failure must NEVER roll back the deposit.
                log.error("[Velora][handleDeposit] Commission FAILED (non-blocking) — userId='{}' — {}",
                        pending.getUserId(), ex.getMessage(), ex);
            }
        }
        return credited;
    }

    private void markFailed(VeloraPendingPayment pending, String reason) {
        pending.setStatus("FAILED");
        if (reason != null && !reason.isBlank())
            pending.setFailureReason(reason.length() > 500 ? reason.substring(0, 500) : reason);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
    }

    // ─── Velora API calls ─────────────────────────────────────────────────────

    private static class UpstreamException extends RuntimeException {
        final int status;
        final String body;
        UpstreamException(int status, String body) {
            super("Velora returned " + status + ": " + body);
            this.status = status;
            this.body = body;
        }
    }

    /**
     * Bearer-auth call (server-to-server). Initialize is NEVER retried
     * (a repeated collection POST could double-charge); verify GETs get
     * bounded retries on network/timeout/5xx only.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> callVelora(HttpMethod method, String path, Object body,
                                           String secret, String tag) {
        if (secret == null || secret.isBlank()) {
            throw ApiException.badRequest("Velora is not set up for this branch yet — save your Velora secret and approved domain in the Gateways tab, or ask the platform owner to set the platform credentials.");
        }
        var spec = veloraClient()
                .method(method)
                .uri(BASE_URL + path)
                .accept(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + secret);
        var withBody = body != null
                ? spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                : spec;

        var mono = withBody.retrieve()
                .onStatus(s -> s.isError(), r -> r.bodyToMono(String.class).defaultIfEmpty("")
                        .map(b -> {
                            log.error("[Velora][{}] HTTP error — path='{}' status={} body='{}'",
                                    tag, path, r.statusCode().value(), b);
                            return (Throwable) new UpstreamException(r.statusCode().value(), b);
                        }))
                .bodyToMono(Map.class)
                .timeout("initialize".equals(tag) ? INIT_TIMEOUT : VERIFY_TIMEOUT);

        if (method == HttpMethod.GET) {
            mono = mono.retryWhen(Retry.backoff(2, Duration.ofMillis(500))
                    .filter(ex -> ex instanceof TimeoutException
                            || ex instanceof WebClientRequestException
                            || (ex instanceof UpstreamException u && u.status >= 500))
                    .onRetryExhaustedThrow((s, sig) -> sig.failure()));
        }

        Map<String, Object> result;
        try {
            result = (Map<String, Object>) mono.block();
        } catch (UpstreamException e) {
            throw e;
        } catch (Exception e) {
            log.error("[Velora][{}] call failed — {}", tag, e.getMessage(), e);
            throw new ApiException(upstreamReason(e) + ". Please try again.", HttpStatus.BAD_GATEWAY);
        }
        if (result == null)
            throw new ApiException("Velora returned an empty response. Please try again.", HttpStatus.BAD_GATEWAY);
        return result;
    }

    /** Provider errors surface verbatim: message / detail / error fields. */
    @SuppressWarnings("unchecked")
    private String extractErrorMessage(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) return null;
        try {
            var parsed = (Map<String, Object>) objectMapper.readValue(rawBody, Map.class);
            var msg = extractErrorMessageFromMap(parsed);
            if (msg != null) return msg;
        } catch (Exception ignored) { }
        if (rawBody.length() < 200) return rawBody.trim();
        return null;
    }

    /** Specific reason fields win over a generic message/detail. */
    private static final String[] REASON_KEYS = {
            "failure_reason", "failureReason", "failure_message",
            "provider_message", "reason", "status_message", "error_message" };
    private static final String[] GENERIC_KEYS = { "message", "detail", "code" };

    /**
     * The provider's exact failure reason, verbatim, from whichever
     * field carries it (top level, data.* or error.*). Null only when
     * the payload genuinely carries no reason — callers then fall back
     * to plain guidance, never an invented reason.
     */
    private String extractErrorMessageFromMap(Map<String, Object> map) {
        var specific = extractReasonKeys(map, REASON_KEYS);
        if (specific != null) return specific;
        if (map != null && map.get("error") instanceof String es && !es.isBlank()) return es;
        return extractReasonKeys(map, GENERIC_KEYS);
    }

    @SuppressWarnings("unchecked")
    private String extractReasonKeys(Map<String, Object> map, String[] keys) {
        if (map == null) return null;
        for (var key : keys) {
            var v = map.get(key);
            if (v != null && !v.toString().isBlank()) return v.toString().trim();
        }
        if (map.get("data") instanceof Map<?, ?> dm) {
            var nested = extractReasonKeys((Map<String, Object>) dm, keys);
            if (nested != null) return nested;
        }
        if (map.get("error") instanceof Map<?, ?> em) {
            return extractReasonKeys((Map<String, Object>) em, keys);
        }
        return null;
    }

    /** Statuses that end the payment with no credit (never pending). */
    private boolean isTerminalFailure(String status) {
        if (status == null) return false;
        return switch (status.trim().toLowerCase()) {
            case "failed", "cancelled", "canceled", "expired",
                 "declined", "rejected" -> true;
            default -> false;
        };
    }

    // ─── Response-shape helpers (defensive: top level or data.*) ─────────────

    @SuppressWarnings("unchecked")
    private String stringField(Map<String, Object> map, String key) {
        if (map == null) return null;
        Object v = map.get(key);
        if (v == null && map.get("data") instanceof Map<?, ?> dm) {
            v = ((Map<String, Object>) dm).get(key);
        }
        return v != null && !v.toString().isBlank() ? v.toString().trim() : null;
    }

    /** Gross amount in GHS (docs: verify against the gross amount). */
    @SuppressWarnings("unchecked")
    private BigDecimal amountField(Map<String, Object> map) {
        if (map == null) return null;
        Object raw = map.get("amount");
        if (raw == null && map.get("data") instanceof Map<?, ?> dm) {
            raw = ((Map<String, Object>) dm).get("amount");
        }
        if (raw == null) return null;
        try {
            return new BigDecimal(raw.toString()).setScale(2, RoundingMode.HALF_UP);
        } catch (Exception e) {
            return null;
        }
    }

    /** Our DEP_ reference in a callback payload: data.reference, then top level. */
    @SuppressWarnings("unchecked")
    private String extractReference(Map<String, Object> payload) {
        if (payload == null) return null;
        if (payload.get("data") instanceof Map<?, ?> dm) {
            var data = (Map<String, Object>) dm;
            if (data.get("reference") != null && !data.get("reference").toString().isBlank())
                return data.get("reference").toString().trim();
        }
        if (payload.get("reference") != null && !payload.get("reference").toString().isBlank())
            return payload.get("reference").toString().trim();
        return null;
    }

    // ─── Reference helpers ──────────────────────────────────────────────────

    private String buildReference(UUID userId) {
        var rand = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return "DEP_" + userId.toString().replace("-", "") + "_" + rand;
    }

    private UUID parseUserIdFromReference(String ref) {
        if (ref == null) return null;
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

    // ─── Validation helpers ─────────────────────────────────────────────────

    private BigDecimal extractValidAmount(User user, Map<String, Object> req) {
        var raw = req.get("amount");
        if (raw == null) throw ApiException.badRequest("amount is required.");
        BigDecimal amount;
        try { amount = new BigDecimal(raw.toString()); }
        catch (NumberFormatException e) { throw ApiException.badRequest("amount must be a valid number."); }
        // Docs: positive GHS amount with at most two decimal places.
        if (amount.scale() > 2)
            throw ApiException.badRequest("Amount must have at most two decimal places.");
        amount = amount.setScale(2, RoundingMode.HALF_UP);
        if (amount.signum() <= 0)
            throw ApiException.badRequest("Amount must be more than 0.");
        var limits = gatewayService.branchLimitsFor(user);
        var min = limits.get("ghMinDeposit") instanceof BigDecimal bd ? bd : new BigDecimal("50");
        if (amount.compareTo(min) < 0)
            throw ApiException.badRequest("Minimum deposit is GHS " + min.stripTrailingZeros().toPlainString());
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

    // ─── Signature ──────────────────────────────────────────────────────────

    /**
     * Velora callback signature: X-AlphaPay-Signature is the hexadecimal
     * HMAC-SHA256 of the exact raw request body, keyed with the merchant
     * secret. Constant-time comparison, per the docs.
     */
    private boolean verifySignature(byte[] rawBody, String signature, String secret) {
        if (secret == null || secret.isBlank()) return false;
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            var computed = HexFormat.of().formatHex(mac.doFinal(rawBody));
            return MessageDigest.isEqual(
                    computed.getBytes(StandardCharsets.UTF_8),
                    signature.trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.error("[Velora][verifySignature] HMAC error", e);
            return false;
        }
    }

    private String maskPhone(String phone) {
        if (phone == null || phone.length() < 7) return "***";
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 3);
    }
}
