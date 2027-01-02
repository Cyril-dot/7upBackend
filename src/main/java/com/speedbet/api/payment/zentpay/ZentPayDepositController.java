package com.speedbet.api.payment.zentpay;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.gateway.GatewayService;
import com.speedbet.api.gateway.GatewayService.ZentPayCredentials;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRole;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * ZentPay Ghana MoMo direct-push deposits (v284; v286 provider
 * reference: ZentPay assigns its own data.reference — verify-otp
 * and verify are addressed by that reference, captured and stored
 * as providerReference, never by our DEP_ reference, which
 * ZentPay answers "Transaction reference not found").
 * POST /api/wallet/deposit/zentpay/init {amount, network, phone}
 * fires the MoMo prompt straight to the phone
 * (POST /v1/charges/charge, Idempotency-Key stored per attempt);
 * next_action await_prompt = approve the prompt (ussd_fallback
 * shown on the wait screen), otp / requires_otp =
 * POST .../otp {reference, otp} ->
 * POST /v1/charges/:reference/verify-otp. Status poll and the
 * signed webhook both re-verify server-to-server
 * (GET /v1/charges/verify/:reference) and credit ONLY on SUCCESS
 * + exact decimal amount + our reference, once only via the
 * wallet providerRef guard, referral commission after. Wallet
 * credited the FULL requested amount — the house absorbs the
 * provider fee (verify fee/net_amount logged + in metadata;
 * fee: 0 in every response shape). No hosted checkout, no inline
 * SDK, no gateway label or explanation user-side; not-live is
 * plain ("Deposits are not live yet."). Unknown outcome stays
 * pending — never re-charged.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class ZentPayDepositController {

    private static final Pattern REF_PATTERN = Pattern.compile("^DEP_([0-9a-f]{32})_[0-9a-f]{12}$");
    private static final Set<String> NETWORKS = Set.of("MTN", "TELECEL", "AIRTELTIGO");
    /** No documented prompt window; hard expiry after 10 minutes. */
    private static final Duration EXPIRY_WINDOW = Duration.ofSeconds(600);
    private static final Duration RECONCILE_LOOKBACK = Duration.ofMinutes(20);
    private static final int RECONCILE_BATCH = 50;

    private final WalletService walletService;
    private final ReferralService referralService;
    private final GatewayService gatewayService;
    private final ZentPayPendingPaymentRepository pendingRepo;
    private final ZentPayClient client;

    // ═══════════════════════════════════════════════════════════════════
    // Init — POST /api/wallet/deposit/zentpay/init
    // {amount, network: MTN|TELECEL|AIRTELTIGO, phone}
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/zentpay/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> init(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        gatewayService.requireDepositsEnabled(user);
        gatewayService.requireGhGatewayNotManual(user); // v297
        var amount = extractValidAmount(user, req);
        var network = req.get("network") == null ? ""
                : req.get("network").toString().trim().toUpperCase();
        if (!NETWORKS.contains(network)) {
            throw ApiException.badRequest("Choose MTN, Telecel or AirtelTigo.");
        }
        var phone0 = ZentPayClient.ghana0(
                req.get("phone") == null ? user.getPhone() : req.get("phone").toString());
        if (phone0 == null) {
            throw ApiException.badRequest("Enter a valid Ghana MoMo number.");
        }
        var email = user.getEmail() == null ? null : user.getEmail().trim();
        if (!ZentPayClient.validEmail(email)) {
            throw ApiException.badRequest(
                    "Add a valid email to your account to deposit.");
        }
        var creds = gatewayService.zentPayCredentialsFor(user);
        if (!creds.usable()) {
            throw ApiException.badRequest("Deposits are not live yet.");
        }
        var pending = pendingRepo.save(ZentPayPendingPayment.builder()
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
                .build());
        log.info("[7UP-ZP][init] request userId={} ref='{}' amount={} GHS network={} providerNetwork={} phone=***{} source={} mode={} idempotencyKey={}…",
                user.getId(), pending.getReference(), amount, network,
                ZentPayClient.networkCode(network),
                phone0.substring(phone0.length() - 4), creds.source(), creds.mode(),
                pending.getIdempotencyKey().substring(0, 8));
        var body = ZentPayClient.chargeBody(amount, email, phone0, network,
                pending.getReference());
        ZentPayClient.CallResult res;
        try {
            res = client.call(HttpMethod.POST, "/v1/charges/charge", body,
                    creds.secretKey(), pending.getIdempotencyKey(), "charge");
        } catch (ApiException e) {
            // Unknown outcome — the prompt may still land. Stay
            // pending; status/reconcile/webhook settle it. Never
            // re-charge.
            log.warn("[7UP-ZP][init] unknown outcome ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(pendingShape(pending,
                    "Still confirming your payment. Do not pay again.")));
        }
        return ResponseEntity.ok(ApiResponse.ok(applyCharge(pending, creds, res, "init")));
    }

    /**
     * Applies a charge / verify-otp response. A definitive
     * rejection fails plainly with the provider message verbatim
     * (OTP rejections stay pending so the code can be retried);
     * SUCCESS is never trusted from here — it re-verifies first.
     */
    Map<String, Object> applyCharge(ZentPayPendingPayment pending,
            ZentPayCredentials creds, ZentPayClient.CallResult res, String tag) {
        var data = ZentPayClient.nested(res.body(), "data");
        var providerStatus = data == null ? null : ZentPayClient.str(data, "status");
        var ussd = ZentPayClient.ussdFallback(res.body());
        // v286: ZentPay's own reference — capture BEFORE any branch
        // (incl. OTP rejection) so verify-otp/verify can address it.
        if (captureProviderReference(pending, res.body(), tag))
            pendingRepo.save(pending);
        log.info("[7UP-ZP][{}] HTTP {} ref='{}' providerReference='{}' data.status={} next_action={} requires_otp={} ussd_fallback={}",
                tag, res.status(), pending.getReference(),
                pending.getProviderReference(), providerStatus,
                ZentPayClient.nextActionType(res.body()),
                ZentPayClient.bool(res.body(), "requires_otp"),
                ussd != null ? "present" : "none");
        if (res.status() < 200 || res.status() >= 300
                || ZentPayClient.callRejected(res.body())) {
            var message = ZentPayClient.providerMessage(res.body());
            if (message == null || message.isBlank())
                message = "Could not start the payment.";
            if ("otp".equals(tag)) {
                var out = otpShape(pending, message);
                out.put("errorCode", ZentPayClient.errorCode(res.body()));
                out.put("otpError", true);
                return out;
            }
            markFailed(pending, message);
            var out = failedShape(pending, message);
            out.put("errorCode", ZentPayClient.errorCode(res.body()));
            return out;
        }
        if (providerStatus != null) pending.setProviderStatus(providerStatus);
        if (ussd != null) pending.setUssdFallback(ussd);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        var s = providerStatus == null ? "" : providerStatus.trim().toUpperCase();
        if (s.equals("SUCCESS")) return verifyAndShape(pending, creds);
        if (s.equals("FAILED")) {
            var message = ZentPayClient.providerMessage(res.body());
            if (message == null || message.isBlank())
                message = "Payment failed or was cancelled. No money left your account.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        if (ZentPayClient.requiresOtp(res.body()))
            return otpShape(pending, "Enter the code sent to your phone.");
        // PENDING / await_prompt / unknown: wait, never re-charge.
        return pendingShape(pending, "Approve the prompt on your phone.");
    }

    // ═══════════════════════════════════════════════════════════════════
    // OTP — POST /api/wallet/deposit/zentpay/otp {reference, otp}
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/zentpay/otp")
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
            return ResponseEntity.ok(ApiResponse.ok(successShape(pending, false)));
        if ("FAILED".equals(pending.getStatus()))
            return ResponseEntity.ok(ApiResponse.ok(failedShape(pending,
                    pending.getFailureReason() != null ? pending.getFailureReason()
                            : "Payment failed or was cancelled. No money left your account.")));
        var creds = gatewayService.zentPayCredentialsForUserId(pending.getUserId());
        if (!creds.usable())
            return ResponseEntity.ok(ApiResponse.ok(
                    pendingShape(pending, "Payment is still pending.")));
        var effective = effectiveReference(pending);
        log.info("[7UP-ZP][otp] submit ref='{}' providerReference='{}' effective='{}' (code not logged)",
                ref, pending.getProviderReference(), effective);
        ZentPayClient.CallResult res;
        try {
            res = client.call(HttpMethod.POST, verifyOtpPath(effective),
                    Map.of("otp", otp), creds.secretKey(),
                    UUID.randomUUID().toString(), "verify-otp");
        } catch (ApiException e) {
            log.warn("[7UP-ZP][otp] unknown outcome ref='{}' providerReference='{}' — {}",
                    ref, pending.getProviderReference(), e.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(pendingShape(pending,
                    "Still confirming your payment. Do not pay again.")));
        }
        return ResponseEntity.ok(ApiResponse.ok(applyCharge(pending, creds, res, "otp")));
    }

    // ═══════════════════════════════════════════════════════════════════
    // Status — GET /api/wallet/deposit/zentpay/status?reference=DEP_...
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping("/api/wallet/deposit/zentpay/status")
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
            var out = baseShape(ref, alreadyCredited.get());
            pendingRepo.findByReference(ref).ifPresent(p ->
                    out.put("providerReference", p.getProviderReference()));
            out.put("status", "success");
            out.put("credited", false);
            out.put("message", "Payment was already processed.");
            return ResponseEntity.ok(ApiResponse.ok(out));
        }
        var pending = pendingRepo.findByReference(ref).orElse(null);
        if (pending == null) throw ApiException.badRequest("Unknown reference.");
        if ("SUCCESS".equals(pending.getStatus()))
            return ResponseEntity.ok(ApiResponse.ok(successShape(pending, false)));
        if ("FAILED".equals(pending.getStatus()))
            return ResponseEntity.ok(ApiResponse.ok(failedShape(pending,
                    pending.getFailureReason() != null ? pending.getFailureReason()
                            : "Payment failed or was cancelled. No money left your account.")));
        var creds = gatewayService.zentPayCredentialsForUserId(pending.getUserId());
        if (!creds.usable())
            return ResponseEntity.ok(ApiResponse.ok(pendingOrExpired(pending)));
        return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(pending, creds)));
    }

    /**
     * GET /v1/charges/verify/:reference, then credit only on the
     * exact verified SUCCESS, once only. FAILED fails plainly;
     * PENDING/unknown waits until the expiry window.
     */
    Map<String, Object> verifyAndShape(ZentPayPendingPayment pending,
            ZentPayCredentials creds) {
        if ("SUCCESS".equals(pending.getStatus())) return successShape(pending, false);
        var effective = effectiveReference(pending);
        ZentPayClient.CallResult res;
        try {
            res = client.call(HttpMethod.GET, verifyPath(effective),
                    null, creds.secretKey(), null, "verify");
        } catch (ApiException e) {
            log.warn("[7UP-ZP][verify] unreachable ref='{}' providerReference='{}' — {}",
                    pending.getReference(), pending.getProviderReference(),
                    e.getMessage());
            return pendingOrExpired(pending);
        }
        if (res.status() < 200 || res.status() >= 300
                || ZentPayClient.callRejected(res.body())) {
            log.warn("[7UP-ZP][verify] HTTP {} ref='{}' providerReference='{}' detail='{}'",
                    res.status(), pending.getReference(),
                    pending.getProviderReference(),
                    ZentPayClient.providerMessage(res.body()));
            return pendingOrExpired(pending);
        }
        return applyVerify(pending, res.body());
    }

    /** Applies a verify body: credit / fail / stay pending. */
    Map<String, Object> applyVerify(ZentPayPendingPayment pending,
            Map<String, Object> body) {
        var data = ZentPayClient.nested(body, "data");
        var providerStatus = data == null ? null : ZentPayClient.str(data, "status");
        // v286 legacy rows: queried by DEP_ (no provider reference
        // stored yet) — capture data.reference here so the credit
        // rule below checks against the captured reference.
        captureProviderReference(pending, body, "verify");
        if (providerStatus != null) pending.setProviderStatus(providerStatus);
        var ussd = ZentPayClient.ussdFallback(body);
        if (ussd != null) pending.setUssdFallback(ussd);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[7UP-ZP][verify] ref='{}' providerReference='{}' data.status={} amount={} fee={} net_amount={} currency={}",
                pending.getReference(), pending.getProviderReference(), providerStatus,
                data == null ? null : ZentPayClient.decimal(data, "amount"),
                data == null ? null : ZentPayClient.decimal(data, "fee"),
                data == null ? null : ZentPayClient.decimal(data, "net_amount"),
                data == null ? null : ZentPayClient.str(data, "currency"));

        var s = providerStatus == null ? "" : providerStatus.trim().toUpperCase();
        if (s.equals("SUCCESS")) {
            if (ZentPayClient.verifyCreditable(body, pending.getAmount(),
                    effectiveReference(pending))) {
                return creditOnce(pending, body);
            }
            // Success but not the exact amount/reference — never
            // credit; fail plainly for support reconciliation.
            var reason = "Confirmed amount differs for this deposit"
                    + " — not credited. Contact support.";
            log.error("[7UP-ZP][credit] MISMATCH ref='{}' providerReference='{}' received={} expected={} currency={} reference={} — NOT crediting",
                    pending.getReference(), pending.getProviderReference(),
                    data == null ? null : ZentPayClient.decimal(data, "amount"),
                    pending.getAmount(),
                    data == null ? null : ZentPayClient.str(data, "currency"),
                    data == null ? null : ZentPayClient.str(data, "reference"));
            markFailed(pending, reason);
            return failedShape(pending, reason);
        }
        if (s.equals("FAILED")) {
            var message = ZentPayClient.providerMessage(body);
            if (message == null || message.isBlank())
                message = "Payment failed or was cancelled. No money left your account.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        if (ZentPayClient.requiresOtp(body)) {
            var out = pendingOrExpired(pending);
            if ("pending".equals(out.get("status"))) {
                out.put("status", "otp");
                out.put("message", "Enter the code sent to your phone.");
            }
            return out;
        }
        // PENDING / unknown: wait.
        return pendingOrExpired(pending);
    }

    /** Window passed with no verified success: plain expiry. */
    Map<String, Object> pendingOrExpired(ZentPayPendingPayment pending) {
        if ("FAILED".equals(pending.getStatus()))
            return failedShape(pending, pending.getFailureReason() != null
                    ? pending.getFailureReason()
                    : "Payment failed or was cancelled. No money left your account.");
        if (pending.getCreatedAt() != null
                && pending.getCreatedAt().isBefore(Instant.now().minus(EXPIRY_WINDOW))) {
            var message = "Payment expired — it was not completed. No money left your account.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        return pendingShape(pending, "Approve the prompt on your phone.");
    }

    private Map<String, Object> creditOnce(ZentPayPendingPayment pending,
            Map<String, Object> verified) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("provider", "zentpay");
        metadata.put("channel", "mobile_money");
        if (pending.getNetwork() != null) metadata.put("network", pending.getNetwork());
        metadata.put("reference", pending.getReference());
        if (pending.getProviderReference() != null
                && !pending.getProviderReference().isBlank())
            metadata.put("providerReference", pending.getProviderReference());
        metadata.put("currency", "GHS");
        metadata.put("source", pending.getCredentialSource());
        var data = ZentPayClient.nested(verified, "data");
        var fee = data == null ? null : ZentPayClient.decimal(data, "fee");
        var net = data == null ? null : ZentPayClient.decimal(data, "net_amount");
        if (fee != null) metadata.put("providerFee", fee.toPlainString());
        if (net != null) metadata.put("providerNetAmount", net.toPlainString());
        try {
            walletService.credit(pending.getUserId(), pending.getAmount(),
                    TxKind.DEPOSIT, pending.getReference(), metadata);
        } catch (ApiException e) {
            if (e.getStatus() == HttpStatus.CONFLICT) {
                pending.setStatus("SUCCESS");
                if (pending.getCreditedAt() == null) pending.setCreditedAt(Instant.now());
                pending.setUpdatedAt(Instant.now());
                pendingRepo.save(pending);
                return successShape(pending, false);
            }
            throw e;
        }
        pending.setStatus("SUCCESS");
        pending.setCreditedAt(Instant.now());
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[7UP-ZP][credit] CREDITED ref='{}' providerReference='{}' amount={} GHS fee={} net_amount={} source={} (full amount, house absorbs fee)",
                pending.getReference(), pending.getProviderReference(),
                pending.getAmount(), fee, net,
                pending.getCredentialSource());
        try {
            referralService.attributeCommission(pending.getUserId(), pending.getAmount());
        } catch (Exception e) {
            log.error("[7UP-ZP] referral commission failed ref='{}': {}",
                    pending.getReference(), e.getMessage(), e);
        }
        return successShape(pending, true);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Webhook — POST /api/webhooks/zentpay (raw body)
    // x-zentpay-signature = HMAC-SHA256 hex of the raw body with
    // the webhook signing secret, verified BEFORE processing
    // (branch/platform bundle resolved from the pending
    // reference). Payload shape is not fully documented, so the
    // event and reference are read defensively (event/type,
    // data.reference and variants) and charge.success /
    // charge.failed both re-verify server-to-server before any
    // credit. 200 fast, 401 bad signature, duplicates deduped by
    // the SUCCESS row + wallet providerRef guard.
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/webhooks/zentpay")
    public ResponseEntity<String> webhook(HttpServletRequest request,
                                          @RequestBody(required = false) String rawBody) {
        var signature = request.getHeader("x-zentpay-signature");
        var payload = client.parseQuiet(rawBody);
        var event = webhookEvent(payload);
        // v286: the payload may carry ZentPay's own reference, our
        // DEP_ reference, or both in different variants — collect
        // every candidate and match by either.
        var refCandidates = webhookReferences(payload);
        var reference = refCandidates.isEmpty() ? null : refCandidates.get(0);
        log.info("[7UP-ZP][webhook] event={} refs={}", event, refCandidates);
        if (signature == null || signature.isBlank())
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
        if (reference == null) return ResponseEntity.ok("ignored");
        ZentPayPendingPayment pending = null;
        for (var candidate : refCandidates) {
            pending = pendingRepo
                    .findByReferenceOrProviderReference(candidate, candidate)
                    .orElse(null);
            if (pending != null) break;
        }
        if (pending == null) {
            log.warn("[7UP-ZP][webhook] unknown references {} — no credit", refCandidates);
            return ResponseEntity.ok("unknown");
        }
        // Candidate bundles: the one that owns this order, plus the
        // platform bundle when it differs.
        var candidates = new ArrayList<ZentPayCredentials>();
        var owner = gatewayService.zentPayCredentialsForUserId(pending.getUserId());
        if (owner.usable()) candidates.add(owner);
        var platform = gatewayService.platformZentPayCredentials();
        if (platform.usable() && candidates.stream()
                .noneMatch(c -> c.secretKey().equals(platform.secretKey()))) {
            candidates.add(platform);
        }
        ZentPayCredentials verifiedWith = null;
        for (var creds : candidates) {
            if (ZentPayClient.signatureValid(rawBody, creds.webhookSecret(), signature)) {
                verifiedWith = creds;
                break;
            }
        }
        if (verifiedWith == null) {
            log.warn("[7UP-ZP][webhook] BAD SIGNATURE ref='{}' — rejected "
                    + "(no saved webhook signing secret matches; poll/reconcile still settle)",
                    reference);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
        }
        if (!"charge.success".equals(event) && !"charge.failed".equals(event))
            return ResponseEntity.ok("ignored");
        if ("SUCCESS".equals(pending.getStatus())) return ResponseEntity.ok("already-credited");
        // Signature verified: persist ZentPay's reference from the
        // payload (when we matched by DEP_ and none is stored yet)
        // BEFORE re-verifying, so verify addresses the provider ref.
        if (pending.getProviderReference() == null
                || pending.getProviderReference().isBlank()) {
            for (var candidate : refCandidates) {
                if (!candidate.equals(pending.getReference())) {
                    pending.setProviderReference(candidate);
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                    log.info("[7UP-ZP][webhook] ref='{}' providerReference='{}' captured from payload",
                            pending.getReference(), candidate);
                    break;
                }
            }
        }
        // A FAILED row (e.g. expired) still re-verifies on a signed
        // charge.success: a late real success credits exactly once;
        // a mismatch/failed verify simply stays failed.
        try {
            var shape = verifyAndShape(pending, verifiedWith);
            log.info("[7UP-ZP][webhook] verified ref='{}' providerReference='{}' outcome='{}'",
                    pending.getReference(), pending.getProviderReference(),
                    shape.get("status"));
            return ResponseEntity.ok("ok");
        } catch (ApiException e) {
            log.error("[7UP-ZP][webhook] verification failed ref='{}' providerReference='{}': {}",
                    pending.getReference(), pending.getProviderReference(),
                    e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("retry");
        }
    }

    /** Defensive event read: event, else type (top level or data). */
    static String webhookEvent(Map<String, Object> payload) {
        var event = ZentPayClient.str(payload, "event", "type");
        return event == null ? null : event.trim().toLowerCase();
    }

    /** Defensive reference read across documented-shape variants. */
    static String webhookReference(Map<String, Object> payload) {
        var refs = webhookReferences(payload);
        return refs.isEmpty() ? null : refs.get(0);
    }

    /**
     * Every candidate reference in the payload, in variant order
     * (top level, data, data.charge, charge; reference /
     * provider_reference / providerReference at each level),
     * de-duplicated. The payload may carry our DEP_ reference,
     * ZentPay's own reference, or both (v286).
     */
    static List<String> webhookReferences(Map<String, Object> payload) {
        var out = new LinkedHashSet<String>();
        if (payload == null) return List.of();
        var levels = new ArrayList<Map<String, Object>>();
        levels.add(payload);
        var data = ZentPayClient.nested(payload, "data");
        if (data != null) {
            levels.add(data);
            var dataCharge = ZentPayClient.nested(data, "charge");
            if (dataCharge != null) levels.add(dataCharge);
        }
        var charge = ZentPayClient.nested(payload, "charge");
        if (charge != null) levels.add(charge);
        for (var level : levels) {
            for (var key : List.of("reference", "provider_reference",
                    "providerReference")) {
                var v = level.get(key);
                if (v != null && !v.toString().isBlank())
                    out.add(v.toString().trim());
            }
        }
        return List.copyOf(out);
    }

    /**
     * ZentPay's own reference from a charge / verify-otp / verify
     * response: exact data.reference; the top-level reference is
     * used ONLY when there is no data object at all (v286).
     */
    static String providerReferenceFrom(Map<String, Object> body) {
        if (body == null) return null;
        var data = ZentPayClient.nested(body, "data");
        var v = data != null ? data.get("reference") : body.get("reference");
        if (v == null || v.toString().isBlank()) return null;
        return v.toString().trim();
    }

    /**
     * Stores the provider reference when present. Never overwrites
     * a different stored one silently — logs the mismatch and
     * keeps the first. Returns true when newly stored.
     */
    private boolean captureProviderReference(ZentPayPendingPayment pending,
            Map<String, Object> body, String tag) {
        var incoming = providerReferenceFrom(body);
        if (incoming == null) return false;
        if (incoming.length() > 128) incoming = incoming.substring(0, 128);
        var stored = pending.getProviderReference();
        if (stored == null || stored.isBlank()) {
            pending.setProviderReference(incoming);
            pending.setUpdatedAt(Instant.now());
            log.info("[7UP-ZP][{}] ref='{}' providerReference='{}' captured",
                    tag, pending.getReference(), incoming);
            return true;
        }
        if (!stored.equals(incoming)) {
            log.warn("[7UP-ZP][{}] ref='{}' providerReference MISMATCH stored='{}' incoming='{}' — keeping first",
                    tag, pending.getReference(), stored, incoming);
        }
        return false;
    }

    /** Reference ZentPay knows: providerReference, else our DEP_. */
    static String effectiveReference(ZentPayPendingPayment pending) {
        var pr = pending.getProviderReference();
        return pr != null && !pr.isBlank() ? pr : pending.getReference();
    }

    /** POST /v1/charges/:reference/verify-otp (path-segment encoded). */
    static String verifyOtpPath(String effectiveReference) {
        return "/v1/charges/"
                + UriUtils.encodePathSegment(effectiveReference, StandardCharsets.UTF_8)
                + "/verify-otp";
    }

    /** GET /v1/charges/verify/:reference (path-segment encoded). */
    static String verifyPath(String effectiveReference) {
        return "/v1/charges/verify/"
                + UriUtils.encodePathSegment(effectiveReference, StandardCharsets.UTF_8);
    }

    /** Background reconciliation for pending prompts (also marks expiry). */
    @Scheduled(fixedDelay = 10_000, initialDelay = 25_000)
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
            long minGapSeconds = ageSeconds < 120 ? 9 : 29;
            if (pending.getUpdatedAt() != null
                    && pending.getUpdatedAt().isAfter(now.minusSeconds(minGapSeconds))) continue;
            checked++;
            try {
                var creds = gatewayService.zentPayCredentialsForUserId(pending.getUserId());
                if (!creds.usable()) {
                    pendingOrExpired(pending);
                    if ("PENDING".equals(pending.getStatus())) {
                        pending.setUpdatedAt(Instant.now());
                        pendingRepo.save(pending);
                    }
                    continue;
                }
                var shape = verifyAndShape(pending, creds);
                if ("pending".equals(shape.get("status"))
                        || "otp".equals(shape.get("status"))) {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                }
            } catch (Exception e) {
                log.warn("[7UP-ZP][reconcile] ref='{}' failed: {}",
                        pending.getReference(), e.getMessage());
                try {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                } catch (Exception ignored) { }
            }
        }
        if (checked > 0) log.info("[7UP-ZP][reconcile] checked {} pending order(s)", checked);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Test connection — GET /health (unauthenticated) proves
    // reachability only. The docs have no key-check endpoint, so
    // key validity is proven on the first charge — stated plainly
    // in the verdict, never invented. (SA/owner messages name
    // ZentPay.)
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping("/api/super-admin/gateway/zentpay/diagnostics")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can test the branch ZentPay connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.zentPayCredentialsFor(actor),
                        gatewayService.zentPayKeyStatus(actor.getId()),
                        gatewayService.platformZentPayKeyStatus())));
    }

    @GetMapping("/api/site-owner/gateway/zentpay/diagnostics")
    @PreAuthorize("hasRole('SITE_OWNER')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> platformDiagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SITE_OWNER)
            throw ApiException.forbidden("Only the site owner can test the platform ZentPay connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.platformZentPayCredentials(),
                        null, gatewayService.platformZentPayKeyStatus())));
    }

    Map<String, Object> diagnose(ZentPayCredentials creds,
                                 Map<String, Object> branch,
                                 Map<String, Object> platform) {
        var out = new LinkedHashMap<String, Object>();
        if (branch != null) out.put("branchKeys", branch);
        out.put("platformKeys", platform);
        out.put("credentialSource", creds.source());
        out.put("mode", creds.mode());
        out.put("secretKeySet", creds.secretKey() != null);
        out.put("webhookSecretSet", creds.webhookSecret() != null);
        out.put("webhookUrl", ZentPayClient.WEBHOOK_URL);
        if (!creds.usable()) {
            out.put("verdict", "ZentPay is not set up yet — save the secret key below.");
            out.put("connectivity", "not tested (no key)");
            return out;
        }
        try {
            var res = client.health();
            if (res.status() >= 200 && res.status() < 300) {
                out.put("connectivity", "reachable (HTTP " + res.status() + ")");
                out.put("verdict", "ZentPay is reachable (" + creds.mode()
                        + " mode, " + creds.source() + " keys). "
                        + "Key validity is proven on the first charge.");
            } else {
                out.put("verdict", "ZentPay answered with an unexpected status — see the detail below.");
                out.put("connectivity", "HTTP " + res.status());
            }
        } catch (ApiException e) {
            out.put("verdict", "Could not reach ZentPay from the server — check again shortly.");
            out.put("connectivity", e.getMessage());
        }
        return out;
    }

    // ─── Shapes + helpers ──────────────────────────────────────────────
    // One shape everywhere: {status, reference, amount, total, fee: 0,
    // credit, message, displayText, ussdFallback, errorCode}
    // (+ credited, currency, network). House absorbs the fee:
    // total = credit = amount.

    private Map<String, Object> baseShape(String reference, BigDecimal amount) {
        var out = new LinkedHashMap<String, Object>();
        out.put("reference", reference);
        out.put("providerReference", null);
        out.put("amount", amount);
        out.put("total", amount);
        out.put("fee", BigDecimal.ZERO);
        out.put("credit", amount);
        out.put("currency", "GHS");
        out.put("displayText", null);
        out.put("ussdFallback", null);
        out.put("errorCode", null);
        return out;
    }

    private Map<String, Object> baseShape(ZentPayPendingPayment pending) {
        var out = baseShape(pending.getReference(), pending.getAmount());
        out.put("providerReference", pending.getProviderReference());
        out.put("ussdFallback", pending.getUssdFallback());
        if (pending.getNetwork() != null) out.put("network", pending.getNetwork());
        return out;
    }

    private Map<String, Object> pendingShape(ZentPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "pending");
        out.put("credited", false);
        out.put("message", message);
        out.put("displayText", message);
        return out;
    }

    private Map<String, Object> otpShape(ZentPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "otp");
        out.put("credited", false);
        out.put("message", message);
        out.put("displayText", message);
        return out;
    }

    private Map<String, Object> successShape(ZentPayPendingPayment pending, boolean creditedNow) {
        var out = baseShape(pending);
        out.put("status", "success");
        out.put("credited", creditedNow);
        out.put("message", "Payment successful.");
        return out;
    }

    private Map<String, Object> failedShape(ZentPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "failed");
        out.put("credited", false);
        out.put("message", message);
        return out;
    }

    private void markFailed(ZentPayPendingPayment pending, String reason) {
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
