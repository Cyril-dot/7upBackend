package com.speedbet.api.payment.payaza;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.gateway.GatewayService;
import com.speedbet.api.gateway.GatewayService.PayazaCredentials;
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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Payaza Ghana MoMo collections (v276), from the guide exactly:
 * POST /subsidiary/collections/v1/process-collection sends the MoMo
 * prompt (response_code 09 = PENDING, prompt sent, NOT paid);
 * GET /subsidiary/collections/v1/check-status settles it — credit
 * only on 00 + Completed + exact amount + GHS, once only via the
 * wallet providerRef guard. The webhook (x-payaza-signature =
 * HMAC-SHA512 raw body, Base64) is signature-verified constant-time,
 * then re-verified server-to-server before any credit; payout events
 * on the same endpoint go to PayazaPayoutService. Wallet credited
 * the FULL amount, no fee on top (fee rate not stated in the guide —
 * to confirm with Payaza). Collections outside Nigeria are enabled
 * on request only (go-live gate, stated in the SA panel).
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class PayazaController {

    private static final Pattern REF_PATTERN = Pattern.compile("^DEP_([0-9a-f]{32})_[0-9a-f]{12}$");
    private static final Duration RECONCILE_WINDOW = Duration.ofMinutes(60);
    private static final int RECONCILE_BATCH = 50;
    private static final String WEBHOOK_URL =
            "https://sevenupbackend-v59c.onrender.com/api/webhooks/payaza";

    private final WalletService walletService;
    private final ReferralService referralService;
    private final GatewayService gatewayService;
    private final PayazaPendingPaymentRepository pendingRepo;
    private final PayazaClient client;
    private final PayazaPayoutService payoutService;

    // ═══════════════════════════════════════════════════════════════════
    // Step 1 — Save the pending order, send the MoMo prompt
    // POST /api/wallet/deposit/payaza/init {amount, phone, network, name}
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/payaza/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> init(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        gatewayService.requireDepositsEnabled(user);
        var amount = extractValidAmount(user, req);
        var phone233 = PayazaClient.ghana233(
                req.get("phone") == null ? null : req.get("phone").toString());
        if (phone233 == null) throw ApiException.badRequest("Enter your MoMo number.");
        var network = normalizeNetwork(req.get("network") == null
                ? (req.get("channel") == null ? null : req.get("channel").toString())
                : req.get("network").toString());

        String name = req.get("name") == null ? null : req.get("name").toString().trim();
        if (name == null || name.isBlank()) {
            name = ((user.getFirstName() == null ? "" : user.getFirstName()) + " "
                    + (user.getLastName() == null ? "" : user.getLastName())).trim();
        }
        if (name.isBlank()) throw ApiException.badRequest("Enter the name on the MoMo account.");
        if (name.length() > 120) name = name.substring(0, 120);

        var creds = gatewayService.payazaCredentialsFor(user);
        if (!creds.usable()) {
            throw ApiException.badRequest(
                    "Payaza is not set up for this branch yet — save the Payaza keys in the Gateways tab.");
        }
        var bankCode = creds.codeFor(network);
        if (bankCode == null) {
            throw ApiException.badRequest(
                    "Payaza network codes are not saved yet — ask your super admin to paste them in Gateways.");
        }

        String email = req.get("email") == null ? null : req.get("email").toString().trim();
        if ((email == null || email.isBlank()) && user.getEmail() != null
                && !user.getEmail().isBlank()) email = user.getEmail().trim();
        if (email == null || email.isBlank()) email = phone233 + "@7upbet.local";
        if (email.length() > 200) email = email.substring(0, 200);

        var reference = buildReference(user.getId());
        var pending = pendingRepo.save(PayazaPendingPayment.builder()
                .reference(reference)
                .userId(user.getId())
                .amount(amount)
                .currency("GHS")
                .phoneNumber(phone233)
                .network(network)
                .bankCode(bankCode)
                .customerName(name)
                .customerEmail(email)
                .status("PENDING")
                .credentialSource(creds.source())
                .tenant(creds.tenant())
                .build());
        log.info("[Payaza][init] ref='{}' amount={} network={} tenant={} source={}",
                reference, amount, network, creds.tenant(), creds.source());
        return ResponseEntity.ok(ApiResponse.ok(processCollection(pending, creds)));
    }

    /** The process-collection call, body exactly per the guide. */
    Map<String, Object> processCollection(PayazaPendingPayment pending, PayazaCredentials creds) {
        var name = pending.getCustomerName() == null ? "" : pending.getCustomerName().trim();
        int split = name.indexOf(' ');
        var first = split > 0 ? name.substring(0, split) : name;
        var last = split > 0 ? name.substring(split + 1).trim() : name;
        if (last.isBlank()) last = first;

        var body = new LinkedHashMap<String, Object>();
        body.put("amount", pending.getAmount());
        body.put("customer_number", pending.getPhoneNumber());
        body.put("transaction_reference", pending.getReference());
        body.put("transaction_description", "7UP BET deposit");
        body.put("customer_bank_code", pending.getBankCode());
        body.put("currency_code", "GHS");
        body.put("customer_email", pending.getCustomerEmail());
        body.put("customer_first_name", first);
        body.put("customer_last_name", last);
        body.put("customer_phone_number", pending.getPhoneNumber());
        body.put("country_code", "GH");

        PayazaClient.CallResult res;
        try {
            res = client.call(HttpMethod.POST, PayazaClient.COLLECTION_PATH, body,
                    creds, true, "collection");
        } catch (ApiException e) {
            // Uncertain: the prompt may still land. Stay pending and let
            // status polls / reconciliation settle the SAME reference —
            // never a second collection for this order.
            log.error("[Payaza][collection] uncertain ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            return pendingShape(pending,
                    "Payaza did not answer yet. This page keeps checking — do not pay again.");
        }
        var code = PayazaClient.str(res.body(), "response_code", "resp_code");
        pending.setResponseCode(code);
        pending.setProviderStatus(PayazaClient.str(res.body(), "transaction_status", "status"));
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[Payaza][collection] ref='{}' http={} response_code={}",
                pending.getReference(), res.status(), code);

        if ("09".equals(code)) {
            // Prompt sent, NOT paid. Poll check-status.
            return pendingShape(pending, "Check your phone and approve the MoMo prompt.");
        }
        if ("00".equals(code)) {
            // Claimed success at init — still verify server-to-server.
            return verifyAndShape(pending, creds);
        }
        // 06 / 96 / anything else: failed, provider reason verbatim.
        var reason = PayazaClient.providerMessage(res.body(), res.rawBody());
        var message = reason != null ? reason : "Payaza could not start the payment.";
        markFailed(pending, message);
        log.warn("[Payaza][collection] rejected ref='{}' code={} detail='{}'",
                pending.getReference(), code, message);
        throw new ApiException(message,
                res.status() >= 400 && res.status() < 600
                        ? HttpStatus.valueOf(res.status()) : HttpStatus.BAD_REQUEST);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Step 2 — Status poll
    // GET /api/wallet/deposit/payaza/status?ref=DEP_...
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping("/api/wallet/deposit/payaza/status")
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
            out.put("currency", "GHS");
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
        if (!creds.usable())
            return ResponseEntity.ok(ApiResponse.ok(
                    pendingShape(pending, "Payment is still pending.")));
        return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(pending, creds)));
    }

    /** Credentials matching the saved order's source + tenant. */
    private PayazaCredentials credentialsForPending(PayazaPendingPayment pending) {
        var creds = gatewayService.payazaCredentialsForUserId(pending.getUserId());
        if (!creds.usable()) return creds;
        if (pending.getTenant() != null && !pending.getTenant().equals(creds.tenant())) {
            log.warn("[Payaza] tenant changed for ref='{}' ({} -> {}) — not verifying",
                    pending.getReference(), pending.getTenant(), creds.tenant());
            return new PayazaCredentials(null, null, null, creds.tenant(),
                    null, null, null, "none");
        }
        return creds;
    }

    /** check-status, then credit only on the exact verified success. */
    Map<String, Object> verifyAndShape(PayazaPendingPayment pending, PayazaCredentials creds) {
        if ("SUCCESS".equals(pending.getStatus())) return successShape(pending, false);
        if ("FAILED".equals(pending.getStatus()))
            return failedShape(pending, pending.getFailureReason() != null
                    ? pending.getFailureReason()
                    : "Payment failed or was cancelled. No money left your account.");
        var path = PayazaClient.COLLECTION_STATUS_PATH
                + "?transaction_reference=" + URLEncoder.encode(pending.getReference(), StandardCharsets.UTF_8)
                + "&country_code=GH";
        PayazaClient.CallResult res;
        try {
            res = client.call(HttpMethod.GET, path, null, creds, true, "check-status");
        } catch (ApiException e) {
            log.warn("[Payaza][check-status] unreachable ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            return pendingShape(pending, "Payment is still pending.");
        }
        if (res.status() < 200 || res.status() >= 300) {
            log.warn("[Payaza][check-status] HTTP {} ref='{}'", res.status(), pending.getReference());
            return pendingShape(pending, "Payment is still pending.");
        }
        return applyStatus(pending, res.body());
    }

    /** Applies a check-status body: credit / fail / stay pending. */
    Map<String, Object> applyStatus(PayazaPendingPayment pending, Map<String, Object> body) {
        var code = PayazaClient.str(body, "response_code", "resp_code");
        var txStatus = PayazaClient.str(body, "transaction_status", "status");
        pending.setResponseCode(code);
        pending.setProviderStatus(txStatus);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[Payaza][verify] ref='{}' response_code={} transaction_status={}",
                pending.getReference(), code, txStatus);

        if (PayazaClient.collectionCreditable(body, pending.getAmount())) {
            return creditOnce(pending, body);
        }
        boolean completed = txStatus != null && txStatus.equalsIgnoreCase("Completed");
        if (completed || "00".equals(code)) {
            // Completed but not creditable = amount/currency mismatch
            // (underpayment / overpayment). Never credit; fail plainly
            // so support can reconcile the partial money.
            var validation = PayazaClient.str(body, "amount_validation");
            var received = PayazaClient.decimal(body, "amount_received", "transaction_amount", "amount");
            var reason = "Payaza received " + (received == null ? "a different amount"
                    : "GH₵ " + received.toPlainString())
                    + " for a GH₵ " + pending.getAmount().toPlainString() + " deposit"
                    + (validation != null ? " (" + validation + ")" : "")
                    + " — not credited. Contact support.";
            log.error("[Payaza][credit] MISMATCH ref='{}' received={} expected={} validation={} — NOT crediting",
                    pending.getReference(), received, pending.getAmount(), validation);
            markFailed(pending, reason);
            return failedShape(pending, reason);
        }
        if ("06".equals(code) || "96".equals(code)
                || (txStatus != null && (txStatus.equalsIgnoreCase("Failed")
                        || txStatus.equalsIgnoreCase("Transaction Failed")))) {
            var reason = PayazaClient.providerMessage(body, null);
            var message = reason != null ? reason
                    : "Payment failed or was cancelled. No money left your account.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        // 09 / pending / unknown: prompt still in flight.
        return pendingShape(pending, "Payment is still pending.");
    }

    private Map<String, Object> creditOnce(PayazaPendingPayment pending, Map<String, Object> verified) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("provider", "payaza");
        metadata.put("channel", "mobile_money");
        metadata.put("network", pending.getNetwork());
        metadata.put("reference", pending.getReference());
        metadata.put("currency", "GHS");
        metadata.put("tenant", pending.getTenant());
        var fee = PayazaClient.decimal(verified, "transaction_fee", "fee");
        if (fee != null) metadata.put("providerFee", fee.toPlainString());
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
        log.info("[Payaza][credit] CREDITED ref='{}' amount={} tenant={}",
                pending.getReference(), pending.getAmount(), pending.getTenant());
        try {
            referralService.attributeCommission(pending.getUserId(), pending.getAmount());
        } catch (Exception e) {
            log.error("[Payaza] referral commission failed ref='{}': {}",
                    pending.getReference(), e.getMessage(), e);
        }
        return successShape(pending, true);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Webhook — POST /api/webhooks/payaza
    // Signature verified constant-time BEFORE processing, then the
    // collection is re-verified server-to-server before credit.
    // Idempotent on transaction_reference.
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/webhooks/payaza")
    public ResponseEntity<String> webhook(HttpServletRequest request,
                                          @RequestBody(required = false) String rawBody) {
        var signature = request.getHeader("x-payaza-signature");
        var payload = client.parseQuiet(rawBody);
        var reference = PayazaClient.str(payload, "transaction_reference", "reference");
        var txStatus = PayazaClient.str(payload, "transaction_status", "status");
        log.info("[Payaza][webhook] ref='{}' transaction_status={}", reference, txStatus);
        if (reference == null) return ResponseEntity.ok("ignored");

        var pending = pendingRepo.findByReference(reference).orElse(null);
        var payout = pending == null ? payoutService.findByReference(reference) : null;
        if (pending == null && payout == null) {
            log.warn("[Payaza][webhook] unknown reference '{}' — no credit", reference);
            return ResponseEntity.ok("unknown");
        }

        // Candidate secrets: the bundle that owns this order. A bad
        // signature is rejected before anything is processed.
        var secrets = new java.util.ArrayList<String>();
        if (pending != null) {
            var creds = gatewayService.payazaCredentialsForUserId(pending.getUserId());
            if (creds.secretKey() != null) secrets.add(creds.secretKey());
        } else {
            var creds = payoutService.credentialsForPayout(payout);
            if (creds.secretKey() != null) secrets.add(creds.secretKey());
        }
        var platform = gatewayService.platformPayazaCredentials();
        if (platform.secretKey() != null && !secrets.contains(platform.secretKey()))
            secrets.add(platform.secretKey());
        boolean valid = secrets.stream().anyMatch(
                secret -> PayazaClient.signatureValid(rawBody, secret, signature));
        if (!valid) {
            log.warn("[Payaza][webhook] BAD SIGNATURE ref='{}' — rejected", reference);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
        }

        if (payout != null) {
            payoutService.applyWebhook(payout, payload);
            return ResponseEntity.ok("ok");
        }
        if ("SUCCESS".equals(pending.getStatus())) return ResponseEntity.ok("already-credited");
        if ("FAILED".equals(pending.getStatus())) return ResponseEntity.ok("already-failed");

        // Underpayment in the webhook itself never credits, even
        // before the server-to-server check.
        var validation = PayazaClient.str(payload, "amount_validation");
        if (validation != null && !validation.equalsIgnoreCase("EXACT")
                && txStatus != null && (txStatus.equalsIgnoreCase("Funds Received")
                        || txStatus.equalsIgnoreCase("Completed"))) {
            var received = PayazaClient.decimal(payload, "amount_received", "amount");
            var reason = "Payaza received " + (received == null ? "a different amount"
                    : "GH₵ " + received.toPlainString())
                    + " for a GH₵ " + pending.getAmount().toPlainString() + " deposit ("
                    + validation + ") — not credited. Contact support.";
            markFailed(pending, reason);
            return ResponseEntity.ok("underpayment-recorded");
        }

        var creds = credentialsForPending(pending);
        if (!creds.usable()) {
            log.error("[Payaza][webhook] no usable credentials ref='{}' — asking for retry", reference);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("retry");
        }
        try {
            var shape = verifyAndShape(pending, creds);
            log.info("[Payaza][webhook] verified ref='{}' outcome='{}'",
                    reference, shape.get("status"));
            return ResponseEntity.ok("ok");
        } catch (ApiException e) {
            log.error("[Payaza][webhook] verification failed ref='{}': {}",
                    reference, e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("retry");
        }
    }

    /** Background reconciliation for pending collections. */
    @Scheduled(fixedDelay = 10_000, initialDelay = 25_000)
    public void reconcilePending() {
        var cutoff = Instant.now().minus(RECONCILE_WINDOW);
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
                if (!creds.usable()) {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                    continue;
                }
                var shape = verifyAndShape(pending, creds);
                if ("pending".equals(shape.get("status"))) {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                }
            } catch (Exception e) {
                log.warn("[Payaza][reconcile] ref='{}' failed: {}",
                        pending.getReference(), e.getMessage());
                try {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                } catch (Exception ignored) { }
            }
        }
        if (checked > 0) log.info("[Payaza][reconcile] checked {} pending order(s)", checked);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Test connection — accounts enquiry proves key + tenant, shows
    // the GHS balance and post-no-debit (PND) state plainly.
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping("/api/super-admin/gateway/payaza/diagnostics")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can test the branch Payaza connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.payazaCredentialsFor(actor),
                        gatewayService.payazaKeyStatus(actor.getId()),
                        gatewayService.platformPayazaKeyStatus())));
    }

    @GetMapping("/api/site-owner/gateway/payaza/diagnostics")
    @PreAuthorize("hasRole('SITE_OWNER')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> platformDiagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SITE_OWNER)
            throw ApiException.forbidden("Only the site owner can test the platform Payaza connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.platformPayazaCredentials(),
                        null, gatewayService.platformPayazaKeyStatus())));
    }

    private Map<String, Object> diagnose(PayazaCredentials creds,
                                         Map<String, Object> branch,
                                         Map<String, Object> platform) {
        var out = new LinkedHashMap<String, Object>();
        if (branch != null) out.put("branchKeys", branch);
        out.put("platformKeys", platform);
        out.put("credentialSource", creds.source());
        out.put("tenant", creds.tenant());
        out.put("publicKeySet", creds.publicKey() != null);
        out.put("secretKeySet", creds.secretKey() != null);
        out.put("pinSet", creds.pin() != null && !creds.pin().isBlank());
        out.put("codesSet", creds.allCodesPresent());
        out.put("webhookUrl", WEBHOOK_URL);
        if (!creds.usable()) {
            out.put("verdict", "Payaza is not set up yet — save the public and secret keys below.");
            out.put("connectivity", "not tested (no keys)");
            return out;
        }
        try {
            var res = client.call(HttpMethod.GET, PayazaClient.ACCOUNTS_PATH, null,
                    creds, false, "diagnostics");
            var detail = PayazaClient.providerMessage(res.body(), res.rawBody());
            if (res.status() >= 200 && res.status() < 300) {
                var account = PayazaClient.ghsAccount(res.body());
                out.put("connectivity", "reachable (HTTP " + res.status() + ")");
                if (account != null) {
                    var balance = PayazaClient.decimal(account, "accountBalance", "balance");
                    var pnd = PayazaClient.field(account, "postNoDebit", "post_no_debit");
                    out.put("ghsBalance", balance);
                    out.put("postNoDebit", pnd);
                    boolean blocked = pnd != null && (Boolean.TRUE.equals(pnd)
                            || "true".equalsIgnoreCase(pnd.toString()));
                    out.put("verdict", "Payaza answered — key and tenant (" + creds.tenant()
                            + ") accepted. GHS balance: "
                            + (balance == null ? "not shown" : "GH₵ " + balance.toPlainString())
                            + ". " + (blocked
                                    ? "Post-no-debit is ON — payouts are blocked until Payaza lifts it."
                                    : "Post-no-debit is off."));
                } else {
                    out.put("verdict", "Payaza answered — key and tenant (" + creds.tenant()
                            + ") accepted, but no GHS account was returned. "
                            + "Ghana collections/payouts may not be enabled yet — ask Payaza support.");
                }
            } else if (res.status() == 401 || res.status() == 403) {
                out.put("verdict", "Payaza rejected these keys for tenant " + creds.tenant()
                        + " — check the public key and tenant.");
                out.put("connectivity", "reachable, keys rejected (HTTP " + res.status() + ")"
                        + (detail != null ? ": " + detail : ""));
            } else {
                out.put("verdict", "Payaza answered with an unexpected status — see the detail below.");
                out.put("connectivity", "HTTP " + res.status()
                        + (detail != null ? ": " + detail : ""));
            }
        } catch (ApiException e) {
            out.put("verdict", "Could not reach Payaza from the server — check again shortly.");
            out.put("connectivity", e.getMessage());
        }
        if (!creds.allCodesPresent()) {
            out.put("codesVerdict",
                    "Network codes missing — paste MTN / Telecel / AT codes from the Payaza bank-code sheet.");
        }
        return out;
    }

    // ─── Shapes + helpers ──────────────────────────────────────────────

    private void markFailed(PayazaPendingPayment pending, String reason) {
        pending.setStatus("FAILED");
        pending.setFailureReason(reason == null ? null
                : (reason.length() > 500 ? reason.substring(0, 500) : reason));
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
    }

    private Map<String, Object> baseShape(PayazaPendingPayment pending) {
        var out = new LinkedHashMap<String, Object>();
        out.put("reference", pending.getReference());
        out.put("amount", pending.getAmount());
        out.put("currency", "GHS");
        out.put("tenant", pending.getTenant());
        return out;
    }

    private Map<String, Object> pendingShape(PayazaPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("credited", false);
        out.put("status", "pending");
        out.put("message", message);
        return out;
    }

    private Map<String, Object> successShape(PayazaPendingPayment pending, boolean creditedNow) {
        var out = baseShape(pending);
        out.put("credited", creditedNow);
        out.put("status", "success");
        out.put("message", "Payment successful.");
        return out;
    }

    private Map<String, Object> failedShape(PayazaPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("credited", false);
        out.put("status", "failed");
        out.put("message", message);
        return out;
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

    private String normalizeNetwork(String raw) {
        var v = raw == null ? "" : raw.trim().toUpperCase();
        return switch (v) {
            case "MTN" -> "MTN";
            case "TELECEL" -> "TELECEL";
            case "AT", "AIRTELTIGO" -> "AT";
            default -> throw ApiException.badRequest("Pick your network (MTN, Telecel or AirtelTigo).");
        };
    }

    private String buildReference(UUID userId) {
        return "DEP_" + userId.toString().replace("-", "")
                + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private void assertReferenceBelongsTo(User user, String ref) {
        var matcher = REF_PATTERN.matcher(ref);
        if (!matcher.matches()
                || !matcher.group(1).equals(user.getId().toString().replace("-", ""))) {
            throw ApiException.badRequest("Unknown reference.");
        }
    }
}
