package com.speedbet.api.payment.onewallet;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.gateway.GatewayService;
import com.speedbet.api.gateway.GatewayService.OneWalletCredentials;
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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * One Wallet deposits (v279) — guide-literal.
 * Ghana: POST /v1/payment_intents {amount (pesewas), currency GHS,
 * method mobile_money, network MTN|TELECEL|AIRTELTIGO,
 * customer:{phone}, reference, return_url} with Idempotency-Key.
 * The fee is charged ON TOP (response amount = total incl fee,
 * merchant_amount = exact wallet credit, fee_charged_to_customer);
 * the customer total shown comes from the response, never a
 * promise. next_action branches: await_prompt (wait + countdown +
 * ussdFallback), submit_otp (POST .../authorize {otp}).
 * v280: confirmation in background only — checkout is never opened
 * (embedded/modal/redirect next_action types poll like the rest);
 * Nigeria One Wallet removed (checkout-only in the guide).
 * v281: direct embed — init/status hand the browser only intentId,
 * clientSecret (next_action.client_secret ?? client_secret),
 * autoPrompt, promptSent, total/fee/credit, expiresAt; the page
 * confirms in place via embed.js OneWallet.confirm (prompt fires,
 * zero redirect).
 * v282: headless embed (revised guide) — checkout runs in a hidden
 * background frame, no popup/modal/redirect; page shows inline
 * status from onStatus. checkoutUrl is handed over ONLY as the
 * confirm() fallback parameter — never rendered, never opened
 * (fallback_needed shows Resend/Try again + keeps polling).
 * Fulfilment stays signed webhook + server re-read, never the
 * browser result alone. Client secret is intent-scoped, never
 * logged.
 * Credit ONLY on a re-queried
 * intent with status succeeded + our reference + currency +
 * merchant_amount (credited exactly, once only via the wallet
 * providerRef guard). Single Ghana payment max GH₵5,000; one live
 * prompt per number (429 payment_in_progress + retry_after_seconds
 * shown verbatim); unknown/processing = wait, never re-charge.
 * Webhook: Ed25519-verified, stale (>300s) rejected, event id
 * deduped, intent re-queried before acting, 200 fast.
 * Deposit only (Chuks, 23 Dec): payout events are acknowledged
 * and ignored — no payout creation anywhere.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class OneWalletController {

    private static final Pattern REF_PATTERN = Pattern.compile("^DEP_([0-9a-f]{32})_[0-9a-f]{12}$");
    private static final Set<String> NETWORKS = Set.of("MTN", "TELECEL", "AIRTELTIGO");
    private static final BigDecimal GH_MAX = new BigDecimal("5000");
    private static final Duration RECONCILE_WINDOW = Duration.ofMinutes(60);
    private static final Duration RECONCILE_LOOKBACK = Duration.ofMinutes(75);
    private static final int RECONCILE_BATCH = 50;

    private final WalletService walletService;
    private final ReferralService referralService;
    private final GatewayService gatewayService;
    private final OneWalletPendingPaymentRepository pendingRepo;
    private final OneWalletWebhookEventRepository webhookEventRepo;
    private final OneWalletClient client;

    // ═══════════════════════════════════════════════════════════════════
    // Ghana init — POST /api/wallet/deposit/onewallet/init
    // {amount, network, phone}
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/onewallet/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initGh(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        gatewayService.requireDepositsEnabled(user);
        gatewayService.requireGhGatewayNotManual(user); // v297
        var amount = extractValidAmount(user, req, true);
        if (amount.compareTo(GH_MAX) > 0) {
            throw ApiException.badRequest(
                    "At most GH₵ 5,000 at a time.");
        }
        var network = req.get("network") == null ? ""
                : req.get("network").toString().trim().toUpperCase();
        if (!NETWORKS.contains(network)) {
            throw ApiException.badRequest("Choose MTN, Telecel or AirtelTigo.");
        }
        var phone233 = OneWalletClient.ghana233(
                req.get("phone") == null ? user.getPhone() : req.get("phone").toString());
        if (phone233 == null) {
            throw ApiException.badRequest("Enter a valid Ghana MoMo number.");
        }
        var creds = requireCreds(user);
        log.info("[7UP-OW][init] request userId={} amount={} GHS network={} phone=***{} mode={} source={}",
                user.getId(), amount, network,
                phone233.substring(phone233.length() - 4),
                creds.mode(), creds.source());
        var pending = savePending(user, amount, "GHS", "mobile_money", network,
                phone233, null, creds);
        log.info("[7UP-OW][init] pending saved reference={} idempotencyKey={}",
                pending.getReference(), pending.getIdempotencyKey());
        var body = new LinkedHashMap<String, Object>();
        body.put("amount", OneWalletClient.toMinor(amount));
        body.put("currency", "GHS");
        body.put("method", "mobile_money");
        body.put("network", network);
        body.put("customer", Map.of("phone", phone233));
        body.put("reference", pending.getReference());
        body.put("return_url", OneWalletClient.RETURN_URL);
        return ResponseEntity.ok(ApiResponse.ok(createIntent(pending, creds, body)));
    }

    private OneWalletCredentials requireCreds(User user) {
        var creds = gatewayService.oneWalletCredentialsFor(user);
        if (!creds.usable()) {
            throw ApiException.badRequest(
                    "Deposits are not live yet.");
        }
        return creds;
    }

    private OneWalletPendingPayment savePending(User user, BigDecimal amount, String currency,
            String method, String network, String phone, String email,
            OneWalletCredentials creds) {
        return pendingRepo.save(OneWalletPendingPayment.builder()
                .reference(buildReference(user.getId()))
                .userId(user.getId())
                .amount(amount)
                .currency(currency)
                .method(method)
                .network(network)
                .phoneNumber(phone)
                .customerEmail(email)
                .idempotencyKey(UUID.randomUUID().toString())
                .status("PENDING")
                .credentialSource(creds.source())
                .mode(creds.mode())
                .build());
    }

    /**
     * POST /v1/payment_intents with the saved Idempotency-Key.
     * Definitive provider errors fail plainly with the message
     * verbatim (branch on code); a network failure is UNKNOWN —
     * the order stays pending and is never re-charged.
     */
    Map<String, Object> createIntent(OneWalletPendingPayment pending,
            OneWalletCredentials creds, Map<String, Object> body) {
        OneWalletClient.CallResult res;
        try {
            res = client.call(HttpMethod.POST, "/payment_intents", body,
                    creds.secretKey(), pending.getIdempotencyKey(), "create-intent");
        } catch (ApiException e) {
            log.warn("[7UP-OW][init] unknown outcome ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            return pendingShape(pending,
                    "Still confirming your payment. Do not pay again.");
        }
        if (res.status() < 200 || res.status() >= 300) {
            var code = OneWalletClient.errorCode(res.body());
            var message = OneWalletClient.errorMessage(res.body());
            if (message == null || message.isBlank())
                message = "Could not start the payment.";
            log.warn("[7UP-OW][init] HTTP {} code={} ref='{}'",
                    res.status(), code, pending.getReference());
            markFailed(pending, message);
            var out = failedShape(pending, message);
            out.put("errorCode", code);
            var retry = OneWalletClient.errorField(res.body(), "retry_after_seconds");
            if (retry != null) out.put("retryAfterSeconds", retry);
            return out;
        }
        applyIntentFigures(pending, res.body());
        var status = OneWalletClient.str(res.body(), "status");
        pending.setProviderStatus(status);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[7UP-OW][init] provider response HTTP {} ref='{}' intent='{}' status={} next_action={} auto_prompt={} prompt_sent={} totalMinor={} feeMinor={} merchantMinor={} checkoutUrlHost={}",
                res.status(), pending.getReference(), pending.getIntentId(), status,
                pending.getNextActionType(),
                OneWalletClient.promptFlag(res.body(), "auto_prompt"),
                OneWalletClient.promptFlag(res.body(), "prompt_sent"),
                pending.getTotalMinor(), pending.getFeeMinor(),
                pending.getMerchantMinor(),
                hostOf(OneWalletClient.str(res.body(), "checkout_url", "checkoutUrl")));
        if (status != null && status.equalsIgnoreCase("succeeded")) {
            return verifyAndShape(pending, creds);
        }
        if (isFailedStatus(status)) {
            var message = OneWalletClient.errorMessage(res.body());
            if (message == null || message.isBlank())
                message = "Payment failed or was cancelled.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        var out = pendingShape(pending, pendingMessage(pending));
        putNextAction(out, res.body());
        putEmbed(out, pending, res.body());
        return out;
    }

    /** Stores intent id + response figures (total/merchant/fee minor). */
    private void applyIntentFigures(OneWalletPendingPayment pending, Map<String, Object> body) {
        var intentId = OneWalletClient.str(body, "id", "payment_intent_id");
        if (intentId != null) pending.setIntentId(intentId);
        var total = OneWalletClient.minor(body, "amount");
        if (total != null) pending.setTotalMinor(total);
        var merchant = OneWalletClient.minor(body, "merchant_amount");
        if (merchant != null) pending.setMerchantMinor(merchant);
        var fee = OneWalletClient.minor(body, "fee_charged_to_customer");
        if (fee != null) pending.setFeeMinor(fee);
        var next = OneWalletClient.nextAction(body);
        if (next != null) {
            var type = OneWalletClient.str(next, "type");
            if (type != null) pending.setNextActionType(type);
        }
    }

    private void putNextAction(Map<String, Object> out, Map<String, Object> body) {
        var next = OneWalletClient.nextAction(body);
        if (next != null) {
            var na = new LinkedHashMap<String, Object>();
            na.put("type", OneWalletClient.str(next, "type"));
            na.put("expiresAt", OneWalletClient.str(next, "expiresAt", "expires_at"));
            na.put("ussdFallback", OneWalletClient.str(next, "ussdFallback", "ussd_fallback"));
            out.put("nextAction", na);
        }
    }

    /**
     * v282 headless-embed fields for the browser confirm: intentId,
     * clientSecret, checkoutUrl (fallback parameter for confirm()
     * only — the page never renders or opens it), autoPrompt,
     * promptSent, expiresAt (total/fee/credit already ride
     * baseShape). The client secret is never logged anywhere.
     */
    private void putEmbed(Map<String, Object> out,
            OneWalletPendingPayment pending, Map<String, Object> body) {
        if (pending.getIntentId() != null) out.put("intentId", pending.getIntentId());
        var secret = OneWalletClient.clientSecret(body);
        if (secret != null && !secret.isBlank()) out.put("clientSecret", secret);
        var checkoutUrl = OneWalletClient.str(body, "checkout_url", "checkoutUrl");
        if (checkoutUrl != null && !checkoutUrl.isBlank())
            out.put("checkoutUrl", checkoutUrl);
        var autoPrompt = OneWalletClient.promptFlag(body, "auto_prompt");
        out.put("autoPrompt", Boolean.TRUE.equals(autoPrompt));
        var promptSent = OneWalletClient.promptFlag(body, "prompt_sent");
        out.put("promptSent", Boolean.TRUE.equals(promptSent));
        var next = OneWalletClient.nextAction(body);
        var expiresAt = next == null ? null
                : OneWalletClient.str(next, "expiresAt", "expires_at");
        if (expiresAt == null)
            expiresAt = OneWalletClient.str(body, "expiresAt", "expires_at");
        if (expiresAt != null) out.put("expiresAt", expiresAt);
    }

    /** Host only for logs — checkout URL itself is never logged. */
    private static String hostOf(String url) {
        if (url == null || url.isBlank()) return "(none)";
        try {
            var host = java.net.URI.create(url).getHost();
            return host == null ? "(bad url)" : host;
        } catch (Exception e) {
            return "(bad url)";
        }
    }

    private String pendingMessage(OneWalletPendingPayment pending) {
        var type = pending.getNextActionType();
        if ("submit_otp".equals(type)) return "Enter the code sent to your phone.";
        return "Approve the prompt on your phone.";
    }

    // ═══════════════════════════════════════════════════════════════════
    // OTP — POST /api/wallet/deposit/onewallet/otp {ref, otp}
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/onewallet/otp")
    public ResponseEntity<ApiResponse<Map<String, Object>>> otp(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        var ref = req.get("ref") == null ? "" : req.get("ref").toString().trim();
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
        if (pending.getIntentId() == null) {
            return ResponseEntity.ok(ApiResponse.ok(
                    pendingShape(pending, "Still confirming your payment. Do not pay again.")));
        }
        var creds = credentialsForPending(pending);
        if (!creds.usable()) {
            return ResponseEntity.ok(ApiResponse.ok(
                    pendingShape(pending, "Payment is still pending.")));
        }
        OneWalletClient.CallResult res;
        try {
            res = client.call(HttpMethod.POST,
                    "/payment_intents/" + pending.getIntentId() + "/authorize",
                    Map.of("otp", otp), creds.secretKey(), null, "authorize");
        } catch (ApiException e) {
            log.warn("[7UP-OW][otp] unknown outcome ref='{}' — {}",
                    ref, e.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(
                    pendingShape(pending, "Still confirming your payment. Do not pay again.")));
        }
        if (res.status() < 200 || res.status() >= 300) {
            // Wrong/expired code: provider message verbatim, order
            // stays pending so the customer can retry the code.
            var message = OneWalletClient.errorMessage(res.body());
            if (message == null || message.isBlank())
                message = "That code was not accepted.";
            var out = pendingShape(pending, message);
            out.put("errorCode", OneWalletClient.errorCode(res.body()));
            out.put("otpError", true);
            return ResponseEntity.ok(ApiResponse.ok(out));
        }
        applyIntentFigures(pending, res.body());
        pending.setProviderStatus(OneWalletClient.str(res.body(), "status"));
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(pending, creds)));
    }

    // ═══════════════════════════════════════════════════════════════════
    // Status poll — GET /api/wallet/deposit/onewallet/status?ref=DEP_...
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping("/api/wallet/deposit/onewallet/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @RequestParam("ref") String ref) {
        if (ref == null || ref.isBlank()) throw ApiException.badRequest("ref is required.");
        assertReferenceBelongsTo(user, ref);
        var alreadyCredited = walletService.creditedDepositAmount(ref);
        if (alreadyCredited.isPresent()) {
            var out = new LinkedHashMap<String, Object>();
            out.put("reference", ref);
            out.put("credited", false);
            out.put("status", "success");
            out.put("message", "Payment was already processed.");
            out.put("amount", alreadyCredited.get());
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
        var creds = credentialsForPending(pending);
        if (!creds.usable() || pending.getIntentId() == null)
            return ResponseEntity.ok(ApiResponse.ok(pendingOrExpired(pending)));
        return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(pending, creds)));
    }

    /** Credentials matching the saved order's mode. */
    private OneWalletCredentials credentialsForPending(OneWalletPendingPayment pending) {
        var creds = gatewayService.oneWalletCredentialsForUserId(pending.getUserId());
        if (!creds.usable()) return creds;
        if (pending.getMode() != null && !pending.getMode().equals(creds.mode())) {
            log.warn("[7UP-OW] mode changed for ref='{}' ({} -> {}) — not verifying",
                    pending.getReference(), pending.getMode(), creds.mode());
            return new OneWalletCredentials(null, null, "none");
        }
        return creds;
    }

    /**
     * GET /v1/payment_intents/{id}, then credit only on succeeded +
     * reference + currency + merchant_amount exact (credited as
     * returned), once only. processing/unknown = wait.
     */
    Map<String, Object> verifyAndShape(OneWalletPendingPayment pending,
            OneWalletCredentials creds) {
        if ("SUCCESS".equals(pending.getStatus())) return successShape(pending, false);
        if ("FAILED".equals(pending.getStatus()))
            return failedShape(pending, pending.getFailureReason() != null
                    ? pending.getFailureReason()
                    : "Payment failed or was cancelled. No money left your account.");
        if (pending.getIntentId() == null) return pendingOrExpired(pending);
        OneWalletClient.CallResult res;
        try {
            res = client.call(HttpMethod.GET, "/payment_intents/" + pending.getIntentId(),
                    null, creds.secretKey(), null, "get-intent");
        } catch (ApiException e) {
            log.warn("[7UP-OW][verify] unreachable ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            return pendingOrExpired(pending);
        }
        if (res.status() < 200 || res.status() >= 300) {
            var message = OneWalletClient.errorMessage(res.body());
            log.warn("[7UP-OW][verify] HTTP {} ref='{}' detail='{}'",
                    res.status(), pending.getReference(), message);
            return pendingOrExpired(pending);
        }
        return applyIntent(pending, res.body());
    }

    /** Applies a re-queried intent: credit / fail / stay pending. */
    Map<String, Object> applyIntent(OneWalletPendingPayment pending, Map<String, Object> body) {
        var status = OneWalletClient.str(body, "status");
        applyIntentFigures(pending, body);
        pending.setProviderStatus(status);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[7UP-OW][verify] status re-read ref='{}' intent='{}' providerStatus={} next_action={} merchantMinor={}",
                pending.getReference(), pending.getIntentId(), status,
                pending.getNextActionType(),
                OneWalletClient.minor(body, "merchant_amount"));

        if (status != null && status.equalsIgnoreCase("succeeded")) {
            var reference = OneWalletClient.str(body, "reference");
            var currency = OneWalletClient.str(body, "currency");
            var merchantMinor = OneWalletClient.minor(body, "merchant_amount");
            long requestedMinor = OneWalletClient.toMinor(pending.getAmount());
            boolean refOk = reference == null || reference.equals(pending.getReference());
            boolean curOk = currency == null || currency.equalsIgnoreCase(pending.getCurrency());
            if (!refOk || !curOk || merchantMinor == null
                    || merchantMinor <= 0 || merchantMinor > requestedMinor) {
                var reason = "Confirmed amount differs for this deposit"
                        + " — not credited. Contact support.";
                log.error("[7UP-OW][credit] MISMATCH ref='{}' reference={} currency={} merchantMinor={} requestedMinor={} — NOT crediting",
                        pending.getReference(), reference, currency, merchantMinor, requestedMinor);
                markFailed(pending, reason);
                return failedShape(pending, reason);
            }
            // merchant_amount is the exact credit (full requested
            // amount, less only any excess-fee deduction).
            return creditOnce(pending, OneWalletClient.fromMinor(merchantMinor), body);
        }
        if (isFailedStatus(status)) {
            var message = OneWalletClient.errorMessage(body);
            if (message == null || message.isBlank())
                message = "Payment failed or was cancelled.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        // processing / requires_action / unknown: wait, never re-charge.
        var out = pendingOrExpired(pending);
        if ("pending".equals(out.get("status"))) {
            putNextAction(out, body);
            putEmbed(out, pending, body);
            var providerStatus = OneWalletClient.str(body, "status");
            if (providerStatus != null) out.put("providerStatus", providerStatus);
        }
        return out;
    }

    static boolean isFailedStatus(String status) {
        if (status == null) return false;
        var s = status.trim().toLowerCase();
        return s.equals("failed") || s.equals("cancelled") || s.equals("canceled")
                || s.equals("expired") || s.equals("declined");
    }

    /** Abandoned/unknown: pending for 60 minutes, then plain expiry. */
    Map<String, Object> pendingOrExpired(OneWalletPendingPayment pending) {
        if (pending.getCreatedAt() != null
                && pending.getCreatedAt().isBefore(Instant.now().minus(RECONCILE_WINDOW))) {
            var message = pending.getIntentId() == null
                    ? "We could not confirm this payment. If you were charged, contact support — do not pay again."
                    : "Payment expired — it was not completed. No money left your account.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        return pendingShape(pending, pendingMessage(pending));
    }

    private Map<String, Object> creditOnce(OneWalletPendingPayment pending,
            BigDecimal creditAmount, Map<String, Object> verified) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("provider", "onewallet");
        metadata.put("method", pending.getMethod());
        if (pending.getNetwork() != null) metadata.put("network", pending.getNetwork());
        metadata.put("reference", pending.getReference());
        metadata.put("currency", pending.getCurrency());
        metadata.put("mode", pending.getMode());
        if (pending.getIntentId() != null) metadata.put("intentId", pending.getIntentId());
        if (pending.getTotalMinor() != null)
            metadata.put("totalMinor", pending.getTotalMinor().toString());
        if (pending.getFeeMinor() != null)
            metadata.put("feeMinor", pending.getFeeMinor().toString());
        try {
            walletService.credit(pending.getUserId(), creditAmount,
                    TxKind.DEPOSIT, pending.getReference(), metadata);
        } catch (ApiException e) {
            if (e.getStatus() == HttpStatus.CONFLICT) {
                pending.setStatus("SUCCESS");
                if (pending.getCreditedAt() == null) pending.setCreditedAt(Instant.now());
                pending.setUpdatedAt(Instant.now());
                pendingRepo.save(pending);
                return successShape(pending, false, creditAmount);
            }
            throw e;
        }
        pending.setStatus("SUCCESS");
        pending.setCreditedAt(Instant.now());
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[7UP-OW][credit] CREDITED ref='{}' amount={} {} mode={}",
                pending.getReference(), creditAmount, pending.getCurrency(), pending.getMode());
        try {
            referralService.attributeCommission(pending.getUserId(), creditAmount);
        } catch (Exception e) {
            log.error("[7UP-OW] referral commission failed ref='{}': {}",
                    pending.getReference(), e.getMessage(), e);
        }
        return successShape(pending, true, creditAmount);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Webhook — POST /api/webhooks/onewallet
    // Ed25519 verified BEFORE processing, stale rejected, event id
    // deduped, intent re-queried before acting, 200 fast.
    // Payout events: acknowledged and ignored (deposit only).
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/webhooks/onewallet")
    public ResponseEntity<String> webhook(HttpServletRequest request,
                                          @RequestBody(required = false) String rawBody) {
        var eventId = request.getHeader("x-onewallet-event-id");
        var eventType = request.getHeader("x-onewallet-event-type");
        var timestamp = request.getHeader("x-onewallet-timestamp");
        var signature = request.getHeader("x-onewallet-signature");
        if (eventId == null || eventId.isBlank() || timestamp == null
                || signature == null || rawBody == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
        }
        long ts;
        try {
            ts = Long.parseLong(timestamp.trim());
            if (ts > 100_000_000_000L) ts = ts / 1000; // tolerate millis
        } catch (NumberFormatException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad timestamp");
        }
        if (Math.abs(Instant.now().getEpochSecond() - ts) > 300) {
            log.warn("[7UP-OW][webhook] STALE event='{}' type={}", eventId, eventType);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("stale");
        }
        log.info("[7UP-OW][webhook] received event='{}' type={} timestamp={}",
                eventId, eventType, timestamp);
        if (!client.webhookSignatureValid(signature, timestamp, eventId, rawBody)) {
            log.warn("[7UP-OW][webhook] BAD SIGNATURE event='{}' type={} — rejected",
                    eventId, eventType);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
        }
        if (webhookEventRepo.findByEventId(eventId).isPresent()) {
            return ResponseEntity.ok("duplicate");
        }
        try {
            webhookEventRepo.save(OneWalletWebhookEvent.builder()
                    .eventId(eventId).eventType(eventType).build());
        } catch (Exception e) {
            // Unique event id raced us — treat as the duplicate it is.
            return ResponseEntity.ok("duplicate");
        }
        log.info("[7UP-OW][webhook] signature VERIFIED event='{}' type={}",
                eventId, eventType);
        var payload = client.parseQuiet(rawBody);
        var type = eventType != null ? eventType
                : OneWalletClient.str(payload, "type", "event_type");
        log.info("[7UP-OW][webhook] event='{}' type={}", eventId, type);
        try {
            if (type != null && type.startsWith("payout.")) {
                // Deposit only — payout events are acknowledged, never acted on.
                log.info("[7UP-OW][webhook] payout event ignored type={}", type);
            } else {
                refreshIntentFromWebhook(payload);
            }
        } catch (Exception e) {
            // Event is recorded; reconciliation re-queries anyway.
            log.warn("[7UP-OW][webhook] re-query failed event='{}': {}",
                    eventId, e.getMessage());
        }
        return ResponseEntity.ok("ok");
    }

    /** Finds the pending order in a webhook payload and re-queries it. */
    void refreshIntentFromWebhook(Map<String, Object> payload) {
        var data = OneWalletClient.nested(payload, "data");
        var intentId = firstStr(payload, data, "payment_intent_id", "intent_id", "id");
        var reference = firstStr(payload, data, "reference");
        OneWalletPendingPayment pending = null;
        if (intentId != null)
            pending = pendingRepo.findByIntentId(intentId).orElse(null);
        if (pending == null && reference != null)
            pending = pendingRepo.findByReference(reference).orElse(null);
        if (pending == null) {
            log.warn("[7UP-OW][webhook] unknown intent='{}' reference='{}' — no credit",
                    intentId, reference);
            return;
        }
        if (pending.getIntentId() == null && intentId != null) {
            pending.setIntentId(intentId);
            pending.setUpdatedAt(Instant.now());
            pendingRepo.save(pending);
        }
        if ("SUCCESS".equals(pending.getStatus()) || "FAILED".equals(pending.getStatus()))
            return;
        var creds = credentialsForPending(pending);
        if (!creds.usable()) {
            log.error("[7UP-OW][webhook] no usable key ref='{}'", pending.getReference());
            return;
        }
        verifyAndShape(pending, creds);
    }

    static String firstStr(Map<String, Object> a, Map<String, Object> b, String... names) {
        var v = OneWalletClient.str(a, names);
        if (v != null) return v;
        return b == null ? null : OneWalletClient.str(b, names);
    }

    /** Background reconciliation for pending deposits. */
    @Scheduled(fixedDelay = 10_000, initialDelay = 25_000)
    public void reconcilePending() {
        var cutoff = Instant.now().minus(RECONCILE_LOOKBACK);
        var rows = pendingRepo.findByStatusAndCreatedAtAfterOrderByCreatedAtAsc("PENDING", cutoff);
        if (rows.isEmpty()) return;
        var now = Instant.now();
        int checked = 0;
        for (var pending : rows) {
            if (checked >= RECONCILE_BATCH) break;
            long ageSeconds = Math.max(0, Duration.between(pending.getCreatedAt(), now).getSeconds());
            long minGapSeconds = ageSeconds < 120 ? 9 : (ageSeconds < 600 ? 29 : 59);
            if (pending.getUpdatedAt() != null
                    && pending.getUpdatedAt().isAfter(now.minusSeconds(minGapSeconds))) continue;
            checked++;
            try {
                var creds = credentialsForPending(pending);
                if (!creds.usable() || pending.getIntentId() == null) {
                    pendingOrExpired(pending);
                    if ("PENDING".equals(pending.getStatus())) {
                        pending.setUpdatedAt(Instant.now());
                        pendingRepo.save(pending);
                    }
                    continue;
                }
                var shape = verifyAndShape(pending, creds);
                if ("pending".equals(shape.get("status"))) {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                }
            } catch (Exception e) {
                log.warn("[7UP-OW][reconcile] ref='{}' failed: {}",
                        pending.getReference(), e.getMessage());
                try {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                } catch (Exception ignored) { }
            }
        }
        if (checked > 0) log.info("[7UP-OW][reconcile] checked {} pending order(s)", checked);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Test connection — GET /v1/account: merchant_id + mode plainly,
    // auth errors verbatim (live_not_available, wallet_not_active,
    // account_not_approved...).
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping("/api/super-admin/gateway/onewallet/diagnostics")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can test the branch One Wallet connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.oneWalletCredentialsFor(actor),
                        gatewayService.oneWalletKeyStatus(actor.getId()),
                        gatewayService.platformOneWalletKeyStatus())));
    }

    @GetMapping("/api/site-owner/gateway/onewallet/diagnostics")
    @PreAuthorize("hasRole('SITE_OWNER')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> platformDiagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SITE_OWNER)
            throw ApiException.forbidden("Only the site owner can test the platform One Wallet connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.platformOneWalletCredentials(),
                        null, gatewayService.platformOneWalletKeyStatus())));
    }

    Map<String, Object> diagnose(OneWalletCredentials creds,
                                 Map<String, Object> branch,
                                 Map<String, Object> platform) {
        var out = new LinkedHashMap<String, Object>();
        if (branch != null) out.put("branchKeys", branch);
        out.put("platformKeys", platform);
        out.put("credentialSource", creds.source());
        out.put("mode", creds.mode());
        out.put("secretKeySet", creds.secretKey() != null);
        out.put("webhookUrl", OneWalletClient.WEBHOOK_URL);
        if (!creds.usable()) {
            out.put("verdict", "One Wallet is not set up yet — save the secret key below.");
            out.put("connectivity", "not tested (no key)");
            return out;
        }
        try {
            var res = client.call(HttpMethod.GET, "/account", null,
                    creds.secretKey(), null, "diagnostics");
            if (res.status() >= 200 && res.status() < 300) {
                var merchantId = OneWalletClient.str(res.body(), "merchant_id", "id");
                var mode = OneWalletClient.str(res.body(), "mode");
                out.put("merchantId", merchantId);
                if (mode != null) out.put("mode", mode);
                out.put("connectivity", "reachable (HTTP " + res.status() + ")");
                out.put("verdict", "One Wallet answered — merchant "
                        + (merchantId == null ? "confirmed" : merchantId)
                        + ", mode " + (mode == null ? creds.mode() : mode) + ".");
            } else {
                var code = OneWalletClient.errorCode(res.body());
                var message = OneWalletClient.errorMessage(res.body());
                out.put("errorCode", code);
                out.put("verdict", message != null ? message
                        : "One Wallet rejected this key (HTTP " + res.status() + ").");
                out.put("connectivity", "reachable, key rejected (HTTP " + res.status() + ")"
                        + (code != null ? ": " + code : ""));
            }
        } catch (ApiException e) {
            out.put("verdict", "Could not reach One Wallet from the server — check again shortly.");
            out.put("connectivity", e.getMessage());
        }
        return out;
    }

    // ─── Shapes + helpers ──────────────────────────────────────────────

    private void markFailed(OneWalletPendingPayment pending, String reason) {
        pending.setStatus("FAILED");
        pending.setFailureReason(reason == null ? null
                : (reason.length() > 500 ? reason.substring(0, 500) : reason));
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
    }

    private Map<String, Object> baseShape(OneWalletPendingPayment pending) {
        var out = new LinkedHashMap<String, Object>();
        out.put("reference", pending.getReference());
        out.put("amount", pending.getAmount());
        out.put("currency", pending.getCurrency());
        out.put("mode", pending.getMode());
        out.put("method", pending.getMethod());
        if (pending.getNetwork() != null) out.put("network", pending.getNetwork());
        // Response figures are truth: total incl fee, exact credit, fee.
        if (pending.getTotalMinor() != null)
            out.put("totalAmount", OneWalletClient.fromMinor(pending.getTotalMinor()));
        if (pending.getMerchantMinor() != null)
            out.put("merchantAmount", OneWalletClient.fromMinor(pending.getMerchantMinor()));
        if (pending.getFeeMinor() != null)
            out.put("feeAmount", OneWalletClient.fromMinor(pending.getFeeMinor()));
        return out;
    }

    private Map<String, Object> pendingShape(OneWalletPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("credited", false);
        out.put("status", "pending");
        out.put("message", message);
        return out;
    }

    private Map<String, Object> successShape(OneWalletPendingPayment pending, boolean creditedNow) {
        var credited = pending.getMerchantMinor() != null
                ? OneWalletClient.fromMinor(pending.getMerchantMinor())
                : pending.getAmount();
        return successShape(pending, creditedNow, credited);
    }

    private Map<String, Object> successShape(OneWalletPendingPayment pending,
            boolean creditedNow, BigDecimal creditedAmount) {
        var out = baseShape(pending);
        out.put("credited", creditedNow);
        out.put("status", "success");
        out.put("amount", creditedAmount);
        out.put("message", "Payment successful.");
        return out;
    }

    private Map<String, Object> failedShape(OneWalletPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("credited", false);
        out.put("status", "failed");
        out.put("message", message);
        return out;
    }

    private BigDecimal extractValidAmount(User user, Map<String, Object> req, boolean ghana) {
        var limits = gatewayService.branchLimitsFor(user);
        var key = ghana ? "ghMinDeposit" : "ngMinDeposit";
        var min = limits != null && limits.get(key) != null
                ? new BigDecimal(limits.get(key).toString())
                : new BigDecimal(ghana ? "10" : "10000");
        BigDecimal amount;
        try {
            amount = new BigDecimal(req.get("amount") == null ? "" : req.get("amount").toString());
        } catch (Exception e) {
            throw ApiException.badRequest("Enter a valid deposit amount.");
        }
        if (amount.compareTo(min) < 0) {
            throw ApiException.badRequest("Minimum deposit is " + (ghana ? "GH₵ " : "₦")
                    + min.setScale(0, RoundingMode.UP).toPlainString() + ".");
        }
        try {
            amount = amount.setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            throw ApiException.badRequest(ghana
                    ? "Enter an amount in cedis and pesewas, for example 50.50."
                    : "Enter an amount in naira and kobo, for example 10000.50.");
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
