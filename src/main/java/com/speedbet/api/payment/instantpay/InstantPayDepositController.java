package com.speedbet.api.payment.instantpay;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.gateway.GatewaySecretCrypto;
import com.speedbet.api.gateway.GatewayService;
import com.speedbet.api.gateway.GatewayService.InstantPayCredentials;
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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * InstantPay Ghana MoMo direct-push deposits (v295), beside every
 * existing gateway — nothing removed. Selected = active: init
 * only starts when INSTANTPAY is the branch's selected Ghana
 * gateway, never substituted; no key anywhere = plain
 * "Deposits are not live yet." (the deposit page disables Deposit
 * first via ghGatewayLive).
 *
 * POST /api/deposits/instantpay/init {amount, network, phone}
 * fires the prompt straight to the phone (POST /api/payments
 * {amount, phone, network MTN|Telecel|AirtelTigo, reference},
 * fresh Idempotency-Key per attempt, Bearer ip_live_/ip_test_).
 * prompt_sent/await_prompt = approve on the handset;
 * otp_required/submit_otp = POST .../otp {reference, otp} ->
 * POST /api/payments {intentId, intentToken, otp} (402
 * otp_invalid stays on the code card). intentId + intentToken
 * stay server-side only (token encrypted at rest). Status poll
 * (GET /api/payments?intentId=&intentToken=), the signed webhook
 * (x-signature hex HMAC-SHA256; payment_intent.succeeded
 * data{intent_id, reference, merchant_amount/amount pesewas})
 * and the reconciler all re-query server-to-server and credit
 * ONLY on succeeded + exact reference/amount, once only via the
 * wallet providerRef guard, referral commission after. Wallet
 * credited the FULL requested amount — the house absorbs the
 * provider commission (fee/net logged + in metadata; fee: 0 in
 * every response shape). Provider errors verbatim (incl. 503
 * provider_not_configured). processing/unknown stays pending —
 * never re-charged. No hosted checkout, no gateway label
 * user-side, NO payout code.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class InstantPayDepositController {

    private static final Pattern REF_PATTERN = Pattern.compile("^DEP_([0-9a-f]{32})_[0-9a-f]{12}$");
    private static final Set<String> NETWORKS = Set.of("MTN", "TELECEL", "AIRTELTIGO");
    /** No documented prompt window; hard expiry after 10 minutes. */
    private static final Duration EXPIRY_WINDOW = Duration.ofSeconds(600);
    private static final Duration RECONCILE_LOOKBACK = Duration.ofMinutes(20);
    private static final int RECONCILE_BATCH = 50;

    private final WalletService walletService;
    private final ReferralService referralService;
    private final GatewayService gatewayService;
    private final InstantPayPendingPaymentRepository pendingRepo;
    private final InstantPayClient client;

    // Same env secret that encrypts gateway credentials; encrypts
    // the stored intentToken at rest.
    @Value("${GATEWAY_KEY_SECRET:}")
    private String gatewayKeySecret;

    // ═══════════════════════════════════════════════════════════════════
    // Init — POST /api/deposits/instantpay/init {amount, network, phone}
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping({"/api/deposits/instantpay/init", "/api/wallet/deposit/instantpay/init"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> init(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        long initT0 = System.nanoTime();
        gatewayService.requireDepositsEnabled(user);
        gatewayService.requireGhGatewayNotManual(user); // v297
        var selectedGh = gatewayService.selectedGhGatewayFor(user);
        if (!"INSTANTPAY".equals(selectedGh)) {
            log.warn("[7UP-IP][init] rejected userId={} selectedGh={} — not the selected gateway",
                    user.getId(), selectedGh);
            throw ApiException.badRequest("Deposits are not live yet.");
        }
        var amount = extractValidAmount(user, req);
        var network = req.get("network") == null ? ""
                : req.get("network").toString().trim().toUpperCase();
        if (!NETWORKS.contains(network)) {
            throw ApiException.badRequest("Choose MTN, Telecel or AirtelTigo.");
        }
        var phone0 = InstantPayClient.ghana0(
                req.get("phone") == null ? user.getPhone() : req.get("phone").toString());
        if (phone0 == null) {
            throw ApiException.badRequest("Enter a valid Ghana MoMo number.");
        }
        var creds = gatewayService.instantPayCredentialsFor(user);
        if (!creds.usable()) {
            throw ApiException.badRequest("Deposits are not live yet.");
        }
        var pending = pendingRepo.save(InstantPayPendingPayment.builder()
                .reference(buildReference(user.getId()))
                .userId(user.getId())
                .amount(amount)
                .currency("GHS")
                .network(network)
                .phoneNumber(phone0)
                .idempotencyKey(UUID.randomUUID().toString())
                .status("PENDING")
                .credentialSource(creds.source())
                .build());
        log.info("[7UP-IP][init] request userId={} ref={} amount={} GHS network={} providerNetwork={} phone=***{} source={} mode={} idempotencyKey={}…",
                user.getId(), maskRef(pending.getReference()), amount, network,
                InstantPayClient.networkLabel(network),
                phone0.substring(phone0.length() - 4), creds.source(), creds.mode(),
                pending.getIdempotencyKey().substring(0, 8));
        var body = InstantPayClient.paymentBody(amount, phone0, network,
                pending.getReference());
        InstantPayClient.CallResult res;
        try {
            res = client.call(HttpMethod.POST, "/payments", body,
                    creds.secretKey(), pending.getIdempotencyKey(), "create");
        } catch (ApiException e) {
            // Unknown outcome — the prompt may still land. Stay
            // pending; status/reconcile/webhook settle it. Never
            // re-charge with a new key.
            log.warn("[7UP-IP][init] unknown outcome ref={} elapsedMs={} — {}",
                    maskRef(pending.getReference()), msSince(initT0), e.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(pendingShape(pending,
                    "Still confirming your payment. Do not pay again.")));
        }
        log.info("[7UP-IP][create] payment answer ref={} httpStatus={} status={} next_action={} elapsedMs={}",
                maskRef(pending.getReference()), res.status(),
                InstantPayClient.statusOf(res.body()),
                InstantPayClient.nextActionType(res.body()), msSince(initT0));
        return ResponseEntity.ok(ApiResponse.ok(applyPayment(pending, creds, res, "init")));
    }

    /**
     * Applies a create / OTP response. intentId + intentToken are
     * captured before any branch (token encrypted, server-only).
     * A definitive rejection fails plainly with the provider
     * message verbatim (OTP rejections — 402 otp_invalid — stay
     * pending on the code card); succeeded is never trusted from
     * here without the exact-figure credit rule.
     */
    Map<String, Object> applyPayment(InstantPayPendingPayment pending,
            InstantPayCredentials creds, InstantPayClient.CallResult res, String tag) {
        captureIntent(pending, res.body(), tag);
        var status = InstantPayClient.statusOf(res.body());
        var fee = InstantPayClient.decimal(res.body(), "fee");
        var net = InstantPayClient.decimal(res.body(), "net");
        if (fee != null) pending.setFeeAmount(fee);
        if (net != null) pending.setNetAmount(net);
        if (status != null) pending.setProviderStatus(status);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[7UP-IP][{}] HTTP {} ref={} status={} next_action={} fee={} net={} intentStored={}",
                tag, res.status(), maskRef(pending.getReference()), status,
                InstantPayClient.nextActionType(res.body()), fee, net,
                pending.getIntentId() != null);
        if (res.status() < 200 || res.status() >= 300) {
            var message = InstantPayClient.providerMessage(res.body());
            if (message == null || message.isBlank())
                message = "Could not start the payment.";
            var code = InstantPayClient.errorCode(res.body());
            // 402 otp_invalid (and any OTP-step rejection): stay on
            // the code card, re-enter in place — never terminal.
            if ("otp".equals(tag)) {
                var out = otpShape(pending, message);
                out.put("errorCode", code);
                out.put("otpError", true);
                log.info("[7UP-IP][otp] not accepted ref={} httpStatus={} code={} — staying on code entry",
                        maskRef(pending.getReference()), res.status(), code);
                return out;
            }
            // 503 provider_not_configured and every other definitive
            // rejection: provider message verbatim, plain failure.
            markFailed(pending, message);
            var out = failedShape(pending, message);
            out.put("errorCode", code);
            return out;
        }
        if ("succeeded".equals(status)) return applyStatusBody(pending, res.body());
        if (InstantPayClient.failedStatus(res.body())) {
            var message = InstantPayClient.providerMessage(res.body());
            if (message == null || message.isBlank())
                message = "Payment failed or was cancelled. No money left your account.";
            if ("otp".equals(tag)) {
                var out = otpShape(pending, message);
                out.put("otpError", true);
                return out;
            }
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        if (InstantPayClient.requiresOtp(res.body()))
            return otpShape(pending, "Enter the code sent to your phone.");
        // prompt_sent / await_prompt / processing / unknown: wait.
        return pendingShape(pending, "Approve the prompt on your phone.");
    }

    /** Stores intentId + encrypted intentToken; never overwrites
     *  a different stored pair silently. */
    private void captureIntent(InstantPayPendingPayment pending,
            Map<String, Object> body, String tag) {
        var intentId = InstantPayClient.str(body, "intentId");
        var intentToken = InstantPayClient.str(body, "intentToken");
        if (intentId != null && pending.getIntentId() == null) {
            pending.setIntentId(intentId.length() > 128
                    ? intentId.substring(0, 128) : intentId);
        } else if (intentId != null && !intentId.equals(pending.getIntentId())) {
            log.warn("[7UP-IP][{}] ref={} intentId MISMATCH — keeping first",
                    tag, maskRef(pending.getReference()));
        }
        if (intentToken != null && pending.getIntentTokenEncrypted() == null) {
            try {
                pending.setIntentTokenEncrypted(encryptToken(intentToken));
            } catch (Exception e) {
                log.error("[7UP-IP][{}] ref={} intentToken encrypt failed — status poll cannot run",
                        tag, maskRef(pending.getReference()));
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // OTP — POST /api/deposits/instantpay/otp {reference, otp}
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping({"/api/deposits/instantpay/otp", "/api/wallet/deposit/instantpay/otp"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> otp(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        long otpT0 = System.nanoTime();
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
        var creds = gatewayService.instantPayCredentialsForUserId(pending.getUserId());
        var token = decryptToken(pending);
        if (!creds.usable() || pending.getIntentId() == null || token == null)
            return ResponseEntity.ok(ApiResponse.ok(
                    pendingShape(pending, "Payment is still pending.")));
        log.info("[7UP-IP][otp] submit ref={} (code not logged) — validating",
                maskRef(ref));
        InstantPayClient.CallResult res;
        try {
            res = client.call(HttpMethod.POST, "/payments",
                    InstantPayClient.otpBody(pending.getIntentId(), token, otp),
                    creds.secretKey(), UUID.randomUUID().toString(), "otp");
        } catch (ApiException e) {
            log.warn("[7UP-IP][otp] unknown outcome ref={} elapsedMs={} — {}",
                    maskRef(ref), msSince(otpT0), e.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(pendingShape(pending,
                    "Still confirming your payment. Do not pay again.")));
        }
        log.info("[7UP-IP][otp] validate answer ref={} httpStatus={} status={} next_action={} elapsedMs={}",
                maskRef(ref), res.status(), InstantPayClient.statusOf(res.body()),
                InstantPayClient.nextActionType(res.body()), msSince(otpT0));
        return ResponseEntity.ok(ApiResponse.ok(applyPayment(pending, creds, res, "otp")));
    }

    // ═══════════════════════════════════════════════════════════════════
    // Status — GET /api/deposits/instantpay/status?reference=DEP_…
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping({"/api/deposits/instantpay/status", "/api/wallet/deposit/instantpay/status"})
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
        var creds = gatewayService.instantPayCredentialsForUserId(pending.getUserId());
        if (!creds.usable())
            return ResponseEntity.ok(ApiResponse.ok(pendingOrExpired(pending)));
        return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(pending, creds)));
    }

    /**
     * GET /api/payments?intentId=&intentToken=, then credit only
     * on the exact verified succeeded, once only. Failed fails
     * plainly; processing/unknown waits until the expiry window.
     * No intent stored yet (init answer lost) = pending/expired,
     * never a re-charge.
     */
    Map<String, Object> verifyAndShape(InstantPayPendingPayment pending,
            InstantPayCredentials creds) {
        if ("SUCCESS".equals(pending.getStatus())) return successShape(pending, false);
        var token = decryptToken(pending);
        if (pending.getIntentId() == null || token == null)
            return pendingOrExpired(pending);
        long statusT0 = System.nanoTime();
        InstantPayClient.CallResult res;
        try {
            res = client.call(HttpMethod.GET,
                    InstantPayClient.statusPath(pending.getIntentId(), token),
                    null, creds.secretKey(), null, "status");
        } catch (ApiException e) {
            log.warn("[7UP-IP][status] unreachable ref={} elapsedMs={} — {}",
                    maskRef(pending.getReference()), msSince(statusT0), e.getMessage());
            return pendingOrExpired(pending);
        }
        log.info("[7UP-IP][status] check ref={} httpStatus={} status={} next_action={} elapsedMs={}",
                maskRef(pending.getReference()), res.status(),
                InstantPayClient.statusOf(res.body()),
                InstantPayClient.nextActionType(res.body()), msSince(statusT0));
        if (res.status() < 200 || res.status() >= 300) {
            log.warn("[7UP-IP][status] HTTP {} ref={} detail='{}' — staying pending",
                    res.status(), maskRef(pending.getReference()),
                    InstantPayClient.providerMessage(res.body()));
            return pendingOrExpired(pending);
        }
        return applyStatusBody(pending, res.body());
    }

    /** Applies a status body: credit / fail / stay pending. */
    Map<String, Object> applyStatusBody(InstantPayPendingPayment pending,
            Map<String, Object> body) {
        captureIntent(pending, body, "status");
        var status = InstantPayClient.statusOf(body);
        var fee = InstantPayClient.decimal(body, "fee");
        var net = InstantPayClient.decimal(body, "net");
        if (fee != null) pending.setFeeAmount(fee);
        if (net != null) pending.setNetAmount(net);
        if (status != null) pending.setProviderStatus(status);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[7UP-IP][verify] ref={} status={} amount={} merchant_amount={} fee={} net={}",
                maskRef(pending.getReference()), status,
                InstantPayClient.decimal(body, "amount"),
                InstantPayClient.decimal(body, "merchant_amount"), fee, net);
        if ("succeeded".equals(status)) {
            if (InstantPayClient.creditable(body, pending.getAmount(),
                    pending.getReference())) {
                return creditOnce(pending, body);
            }
            var reason = "Confirmed amount differs for this deposit"
                    + " — not credited. Contact support.";
            log.error("[7UP-IP][credit] MISMATCH ref={} expected={} amount={} merchant_amount={} reference={} — NOT crediting",
                    maskRef(pending.getReference()), pending.getAmount(),
                    InstantPayClient.decimal(body, "amount"),
                    InstantPayClient.decimal(body, "merchant_amount"),
                    InstantPayClient.str(body, "reference"));
            markFailed(pending, reason);
            return failedShape(pending, reason);
        }
        if (InstantPayClient.failedStatus(body)) {
            var message = InstantPayClient.providerMessage(body);
            if (message == null || message.isBlank())
                message = "Payment failed or was cancelled. No money left your account.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        if (InstantPayClient.requiresOtp(body)) {
            var out = pendingOrExpired(pending);
            if ("pending".equals(out.get("status"))) {
                out.put("status", "otp");
                out.put("message", "Enter the code sent to your phone.");
            }
            return out;
        }
        // prompt_sent / processing / unknown: wait, never re-charge.
        return pendingOrExpired(pending);
    }

    /** Window passed with no verified success: plain expiry. */
    Map<String, Object> pendingOrExpired(InstantPayPendingPayment pending) {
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

    private Map<String, Object> creditOnce(InstantPayPendingPayment pending,
            Map<String, Object> verified) {
        long creditT0 = System.nanoTime();
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("provider", "instantpay");
        metadata.put("channel", "mobile_money");
        if (pending.getNetwork() != null) metadata.put("network", pending.getNetwork());
        metadata.put("reference", pending.getReference());
        metadata.put("currency", "GHS");
        metadata.put("source", pending.getCredentialSource());
        var fee = InstantPayClient.decimal(verified, "fee");
        if (fee == null) fee = pending.getFeeAmount();
        var net = InstantPayClient.decimal(verified, "net");
        if (net == null) net = pending.getNetAmount();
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
        log.info("[7UP-IP][credit] CREDITED ref={} amount={} GHS fee={} net={} source={} (requested in full, house absorbs commission)",
                maskRef(pending.getReference()), pending.getAmount(), fee, net,
                pending.getCredentialSource());
        log.info("[7UP-IP][credit] credit applied ref={} creditedAmount={} GHS elapsedMs={}",
                maskRef(pending.getReference()), pending.getAmount(), msSince(creditT0));
        try {
            referralService.attributeCommission(pending.getUserId(), pending.getAmount());
        } catch (Exception e) {
            log.error("[7UP-IP] referral commission failed ref={}: {}",
                    maskRef(pending.getReference()), e.getMessage(), e);
        }
        return successShape(pending, true);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Webhook — POST /api/webhooks/instantpay (raw body) (v296)
    // InstantPay provides NO webhook secret: register the URL
    // only. With no secret saved the delivery is accepted as a
    // trigger ONLY — the body is never trusted; the status is
    // re-queried server-to-server with the ip_ key and exact
    // reference/amount checked before any credit, once. A forged
    // succeeded body whose re-query does not confirm succeeded
    // with exact figures credits nothing. If a legacy secret IS
    // saved, x-signature = hex HMAC-SHA256 of the raw body is
    // verified as before: unsigned/bad = 401. Poll/reconcile
    // stay primary; this only accelerates. Duplicates deduped
    // by the SUCCESS row + wallet providerRef guard.
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/webhooks/instantpay")
    public ResponseEntity<String> webhook(HttpServletRequest request,
                                          @RequestBody(required = false) String rawBody) {
        long webhookT0 = System.nanoTime();
        var signature = request.getHeader("x-signature");
        var payload = client.parseQuiet(rawBody);
        var event = InstantPayClient.str(payload, "event", "type");
        var data = InstantPayClient.nested(payload, "data");
        var reference = data == null ? null : InstantPayClient.str(data, "reference");
        var intentId = data == null ? null : InstantPayClient.str(data, "intent_id");
        log.info("[7UP-IP][webhook] received ref={} event={} signaturePresent={} elapsedMs={}",
                maskRef(reference), event,
                signature != null && !signature.isBlank(), msSince(webhookT0));
        if (reference == null && intentId == null) return ResponseEntity.ok("ignored");
        var pending = pendingRepo.findByReferenceOrIntentId(
                reference == null ? "" : reference,
                intentId == null ? "" : intentId).orElse(null);
        if (pending == null) {
            log.warn("[7UP-IP][webhook] unknown ref={} — no credit", maskRef(reference));
            return ResponseEntity.ok("unknown");
        }
        var candidates = new ArrayList<InstantPayCredentials>();
        var owner = gatewayService.instantPayCredentialsForUserId(pending.getUserId());
        if (owner.usable()) candidates.add(owner);
        var platform = gatewayService.platformInstantPayCredentials();
        if (platform.usable() && candidates.stream()
                .noneMatch(c -> c.secretKey().equals(platform.secretKey()))) {
            candidates.add(platform);
        }
        InstantPayCredentials verifiedWith = null;
        boolean signed = false;
        for (var creds : candidates) {
            if (creds.webhookSecret() != null && !creds.webhookSecret().isBlank()
                    && InstantPayClient.signatureValid(rawBody, creds.webhookSecret(), signature)) {
                verifiedWith = creds;
                signed = true;
                break;
            }
        }
        if (verifiedWith == null) {
            boolean legacySecret = owner.usable()
                    && owner.webhookSecret() != null
                    && !owner.webhookSecret().isBlank();
            if (legacySecret) {
                log.warn("[7UP-IP][webhook] BAD SIGNATURE ref={} — rejected "
                        + "(legacy signing secret saved; unsigned/bad signature; "
                        + "poll/reconcile still settle)",
                        maskRef(reference));
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
            }
            if (!owner.usable()) {
                log.warn("[7UP-IP][webhook] no ip_ key saved ref={} — "
                        + "cannot re-query, no credit", maskRef(reference));
                return ResponseEntity.ok("ignored");
            }
            // No secret saved (InstantPay provides none): accept as
            // a trigger only. Credit comes solely from the re-query
            // below with the ip_ key — never from this body.
            verifiedWith = owner;
            log.info("[7UP-IP][webhook] no-secret delivery ref={} — "
                    + "body not trusted, re-querying status with ip_ key",
                    maskRef(reference));
        }
        if (!"payment_intent.succeeded".equals(event))
            return ResponseEntity.ok("ignored");
        if ("SUCCESS".equals(pending.getStatus()))
            return ResponseEntity.ok("already-credited");
        // Exact reference + merchant_amount (pesewas) before credit.
        if (reference != null && !reference.equals(pending.getReference())) {
            log.warn("[7UP-IP][webhook] reference MISMATCH ref={} — no credit",
                    maskRef(reference));
            return ResponseEntity.ok("ignored");
        }
        var merchantPesewas = data == null ? null
                : InstantPayClient.decimal(data, "merchant_amount");
        if (merchantPesewas != null && merchantPesewas.compareTo(
                pending.getAmount().movePointRight(2)) != 0) {
            log.error("[7UP-IP][webhook] merchant_amount MISMATCH ref={} received={} pesewas expected={} — NOT crediting",
                    maskRef(pending.getReference()), merchantPesewas,
                    pending.getAmount().movePointRight(2));
            return ResponseEntity.ok("ignored");
        }
        // Only a signed (legacy-secret) delivery may supply the
        // intent id; a no-secret body is never trusted for it.
        if (signed && pending.getIntentId() == null && intentId != null) {
            pending.setIntentId(intentId.length() > 128
                    ? intentId.substring(0, 128) : intentId);
        }
        pending.setWebhookEvent(event);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        // A FAILED row (e.g. expired) still re-queries on a
        // succeeded event: a late real success credits exactly
        // once; anything else simply stays failed.
        try {
            var shape = verifyAndShape(pending, verifiedWith);
            log.info("[7UP-IP][webhook] processed ref={} event={} outcome={} elapsedMs={}",
                    maskRef(pending.getReference()), event, shape.get("status"),
                    msSince(webhookT0));
            return ResponseEntity.ok("ok");
        } catch (ApiException e) {
            log.error("[7UP-IP][webhook] verification failed ref={}: {}",
                    maskRef(pending.getReference()), e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("retry");
        }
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
                var creds = gatewayService.instantPayCredentialsForUserId(pending.getUserId());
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
                log.warn("[7UP-IP][reconcile] ref={} failed: {}",
                        maskRef(pending.getReference()), e.getMessage());
                try {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                } catch (Exception ignored) { }
            }
        }
        if (checked > 0) log.info("[7UP-IP][reconcile] checked {} pending order(s)", checked);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Test connection — GET /api/settings with the saved Bearer
    // key. Its flag does not prove the key is valid — stated
    // plainly in the verdict, never invented. (SA/owner messages
    // name InstantPay.)
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping("/api/super-admin/gateway/instantpay/diagnostics")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can test the branch InstantPay connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.instantPayCredentialsFor(actor),
                        gatewayService.instantPayKeyStatus(actor.getId()),
                        gatewayService.platformInstantPayKeyStatus())));
    }

    @GetMapping("/api/site-owner/gateway/instantpay/diagnostics")
    @PreAuthorize("hasRole('SITE_OWNER')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> platformDiagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SITE_OWNER)
            throw ApiException.forbidden("Only the site owner can test the platform InstantPay connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.platformInstantPayCredentials(),
                        null, gatewayService.platformInstantPayKeyStatus())));
    }

    Map<String, Object> diagnose(InstantPayCredentials creds,
                                 Map<String, Object> branch,
                                 Map<String, Object> platform) {
        var out = new LinkedHashMap<String, Object>();
        if (branch != null) out.put("branchKeys", branch);
        out.put("platformKeys", platform);
        out.put("credentialSource", creds.source());
        out.put("mode", creds.mode());
        out.put("secretKeySet", creds.secretKey() != null);
        out.put("webhookUrl", InstantPayClient.WEBHOOK_URL);
        if (!creds.usable()) {
            out.put("verdict", "InstantPay is not set up yet — save the ip_ key below.");
            out.put("connectivity", "not tested (no key)");
            return out;
        }
        try {
            var res = client.call(HttpMethod.GET, "/settings", null,
                    creds.secretKey(), null, "settings");
            if (res.status() >= 200 && res.status() < 300) {
                out.put("connectivity", "reachable (HTTP " + res.status() + ")");
                out.put("verdict", "InstantPay settings answered (" + creds.mode()
                        + " mode, " + creds.source() + " keys). "
                        + "That flag does not prove the key — key validity is proven on the first deposit.");
            } else {
                var message = InstantPayClient.providerMessage(res.body());
                out.put("verdict", "InstantPay answered HTTP " + res.status()
                        + (message != null ? ": " + message : " — see the detail below."));
                out.put("connectivity", "HTTP " + res.status());
            }
        } catch (ApiException e) {
            out.put("verdict", "Could not reach InstantPay from the server — check again shortly.");
            out.put("connectivity", e.getMessage());
        }
        return out;
    }

    // ─── Shapes + helpers ─────────────────────────────────────────────
    // One shape everywhere: {status, reference, amount, total,
    // fee: 0, credit, message, errorCode} (+ credited, currency,
    // network). House absorbs the commission: total = credit =
    // amount. intentId/intentToken NEVER appear here.

    private Map<String, Object> baseShape(String reference, BigDecimal amount) {
        var out = new LinkedHashMap<String, Object>();
        out.put("reference", reference);
        out.put("amount", amount);
        out.put("total", amount);
        out.put("totalAmount", amount);
        out.put("fee", BigDecimal.ZERO);
        out.put("credit", amount);
        out.put("currency", "GHS");
        out.put("errorCode", null);
        return out;
    }

    private Map<String, Object> baseShape(InstantPayPendingPayment pending) {
        var out = baseShape(pending.getReference(), pending.getAmount());
        if (pending.getNetwork() != null) out.put("network", pending.getNetwork());
        return out;
    }

    private Map<String, Object> pendingShape(InstantPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "pending");
        out.put("credited", false);
        out.put("message", message);
        return out;
    }

    private Map<String, Object> otpShape(InstantPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "otp");
        out.put("credited", false);
        out.put("message", message);
        return out;
    }

    private Map<String, Object> successShape(InstantPayPendingPayment pending, boolean creditedNow) {
        var out = baseShape(pending);
        out.put("status", "success");
        out.put("credited", creditedNow);
        out.put("message", "Payment successful.");
        return out;
    }

    private Map<String, Object> failedShape(InstantPayPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "failed");
        out.put("credited", false);
        out.put("message", message);
        return out;
    }

    private void markFailed(InstantPayPendingPayment pending, String reason) {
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

    private String encryptToken(String token) throws Exception {
        if (gatewayKeySecret == null || gatewayKeySecret.isBlank())
            throw new IllegalStateException("GATEWAY_KEY_SECRET not set");
        return GatewaySecretCrypto.encrypt(token, gatewayKeySecret);
    }

    private String decryptToken(InstantPayPendingPayment pending) {
        try {
            if (pending.getIntentTokenEncrypted() == null
                    || gatewayKeySecret == null || gatewayKeySecret.isBlank())
                return null;
            return GatewaySecretCrypto.decrypt(
                    pending.getIntentTokenEncrypted(), gatewayKeySecret);
        } catch (Exception e) {
            log.error("[7UP-IP] intentToken decrypt failed ref={}",
                    maskRef(pending.getReference()));
            return null;
        }
    }

    /** Masked reference for logs — suffix only, never full. */
    private static String maskRef(String ref) {
        return ref == null || ref.length() < 6 ? "***??????"
                : "***" + ref.substring(ref.length() - 6);
    }

    private static long msSince(long t0Nanos) {
        return (System.nanoTime() - t0Nanos) / 1_000_000;
    }
}
