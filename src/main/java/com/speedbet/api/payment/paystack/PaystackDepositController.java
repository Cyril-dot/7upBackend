package com.speedbet.api.payment.paystack;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.gateway.GatewayService;
import com.speedbet.api.gateway.GatewayService.PaystackCredentials;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Paystack Ghana MoMo direct-push deposits (v283, v288 OTP window).
 * POST /api/wallet/deposit/paystack/init {amount, network, phone}
 * fires the MoMo prompt straight to the phone (POST /charge);
 * pay_offline = approve the prompt (display_text shown, 180s),
 * send_otp = POST .../otp {reference, otp}. Status poll and the
 * signed webhook both re-verify server-to-server
 * (GET /transaction/verify/:reference) and credit ONLY on success
 * + exact pesewas + GHS + our reference, once only via the wallet
 * providerRef guard, referral commission after. Wallet credited
 * the FULL requested amount — the house absorbs the provider fee
 * (fee: 0 in every response shape). No gateway label or checkout
 * user-side; not-live is plain ("Deposits are not live yet.").
 *
 * This controller owns POST /api/wallet/deposit/paystack/init and
 * POST /api/webhooks/paystack (the legacy hosted-checkout deposit
 * init in PaystackController was replaced by this direct push).
 * Webhook references that are not our DEP_ pending orders fall
 * through to the legacy handler (admin-upgrade + old hosted
 * deposits, env secret) so that flow keeps working.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class PaystackDepositController {

    private static final Pattern REF_PATTERN = Pattern.compile("^DEP_([0-9a-f]{32})_[0-9a-f]{12}$");
    private static final Set<String> NETWORKS = Set.of("MTN", "TELECEL", "AIRTELTIGO");
    /** Prompt completes within 180s; hard expiry after 2x that window. */
    private static final Duration EXPIRY_WINDOW = Duration.ofSeconds(360);
    private static final Duration RECONCILE_LOOKBACK = Duration.ofMinutes(20);
    private static final int RECONCILE_BATCH = 50;

    private final WalletService walletService;
    private final ReferralService referralService;
    private final GatewayService gatewayService;
    private final PaystackPendingPaymentRepository pendingRepo;
    private final PaystackClient client;
    private final PaystackController legacyController;

    // ═══════════════════════════════════════════════════════════════════
    // Init — POST /api/wallet/deposit/paystack/init
    // {amount, network: MTN|TELECEL|AIRTELTIGO, phone}
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/paystack/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> init(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        gatewayService.requireDepositsEnabled(user);
        // v287 selected = active: Paystack only starts a deposit when
        // it is the branch's selected Ghana gateway — never substituted
        // for another gateway, and no other gateway substitutes for it.
        // (Status/OTP for an in-flight order stay open if the SA
        // switches mid-payment, so a paid prompt still credits.)
        var selectedGh = gatewayService.selectedGhGatewayFor(user);
        if (!"PAYSTACK".equals(selectedGh)) {
            log.warn("[7UP-PS][init] rejected userId={} selectedGh={} — not the selected gateway",
                    user.getId(), selectedGh);
            throw ApiException.badRequest("Deposits are not live yet.");
        }
        var amount = extractValidAmount(user, req);
        var network = req.get("network") == null ? ""
                : req.get("network").toString().trim().toUpperCase();
        if (!NETWORKS.contains(network)) {
            throw ApiException.badRequest("Choose MTN, Telecel or AirtelTigo.");
        }
        var phone0 = PaystackClient.ghana0(
                req.get("phone") == null ? user.getPhone() : req.get("phone").toString());
        if (phone0 == null) {
            throw ApiException.badRequest("Enter a valid Ghana MoMo number.");
        }
        var email = user.getEmail() == null ? null : user.getEmail().trim();
        if (!PaystackClient.validEmail(email)) {
            throw ApiException.badRequest(
                    "Add a valid email to your account to deposit.");
        }
        var creds = gatewayService.paystackCredentialsFor(user);
        if (!creds.usable()) {
            throw ApiException.badRequest("Deposits are not live yet.");
        }
        var pending = pendingRepo.save(PaystackPendingPayment.builder()
                .reference(buildReference(user.getId()))
                .userId(user.getId())
                .amount(amount)
                .currency("GHS")
                .network(network)
                .phoneNumber(phone0)
                .customerEmail(email)
                .status("PENDING")
                .credentialSource(creds.source())
                .build());
        log.info("[7UP-PS][init] request userId={} ref='{}' amount={} GHS network={} phone=***{} source={} mode={}",
                user.getId(), pending.getReference(), amount, network,
                phone0.substring(phone0.length() - 4), creds.source(), creds.mode());
        var body = PaystackClient.chargeBody(email, amount, phone0, network,
                pending.getReference(), user.getId().toString());
        PaystackClient.CallResult res;
        try {
            res = client.call(HttpMethod.POST, "/charge", body,
                    creds.secretKey(), "charge");
        } catch (ApiException e) {
            // Unknown outcome — the prompt may still land. Stay
            // pending; status/reconcile/webhook settle it. Never
            // re-charge.
            log.warn("[7UP-PS][init] unknown outcome ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(pendingShape(pending,
                    "Still confirming your payment. Do not pay again.")));
        }
        return ResponseEntity.ok(ApiResponse.ok(applyCharge(pending, creds, res, "init")));
    }

    /**
     * Applies a /charge or /charge/submit_otp response. A definitive
     * rejection fails plainly with the provider message verbatim
     * (OTP rejections stay pending so the code can be retried);
     * success is never trusted from here — it re-verifies first.
     */
    Map<String, Object> applyCharge(PaystackPendingPayment pending,
            PaystackCredentials creds, PaystackClient.CallResult res, String tag) {
        var data = PaystackClient.nested(res.body(), "data");
        var providerStatus = data == null ? null : PaystackClient.str(data, "status");
        var displayText = data == null ? null : PaystackClient.str(data, "display_text");
        var providerText = firstText(displayText,
                data == null ? null : PaystackClient.str(data, "gateway_response"),
                data == null ? null : PaystackClient.str(data, "message"),
                PaystackClient.providerMessage(res.body()));
        log.info("[7UP-PS][{}] HTTP {} ref='{}' data.status={} message='{}'",
                tag, res.status(), pending.getReference(), providerStatus, providerText);
        if (res.status() < 200 || res.status() >= 300
                || PaystackClient.callRejected(res.body())) {
            var message = PaystackClient.providerMessage(res.body());
            if (message == null || message.isBlank())
                message = "Could not start the payment.";
            if ("otp".equals(tag)) {
                var out = otpShape(pending, message);
                out.put("errorCode", PaystackClient.errorCode(res.body()));
                out.put("otpError", true);
                return out;
            }
            markFailed(pending, message);
            var out = failedShape(pending, message);
            out.put("errorCode", PaystackClient.errorCode(res.body()));
            return out;
        }
        if (providerStatus != null) pending.setProviderStatus(providerStatus);
        if (displayText != null) pending.setDisplayText(displayText);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        var s = providerStatus == null ? "" : providerStatus.trim().toLowerCase();
        switch (s) {
            case "success":
                return verifyAndShape(pending, creds);
            case "send_otp":
                return otpShape(pending, providerText != null ? providerText
                        : "Enter the code sent to your phone.");
            case "failed": {
                var message = providerText != null ? providerText
                        : "Payment failed or was cancelled. No money left your account.";
                markFailed(pending, message);
                return failedShape(pending, message);
            }
            case "pay_offline":
                return pendingShape(pending, providerText != null ? providerText
                        : "Approve the prompt on your phone.");
            case "timeout":
                // v288: prompt timed out at the provider — outcome is
                // not proven either way, so wait verbatim and let the
                // status poll / reconcile verify settle it. Never a
                // generic failure while provider text exists.
                log.warn("[7UP-PS][{}] data.status=timeout ref='{}' — waiting for verify, not failing",
                        tag, pending.getReference());
                return pendingShape(pending, providerText != null ? providerText
                        : "Approve the prompt on your phone.");
            case "open_url":
            case "send_pin":
            case "send_address":
            case "send_birthday":
            case "send_phone": {
                // v287: documented charge states a Ghana MoMo direct
                // push cannot complete on our page (open_url is a
                // hosted page — never opened). Fail plainly with the
                // provider text verbatim instead of hanging to expiry.
                var message = providerText != null ? providerText
                        : "Payment could not be completed. No money left your account.";
                log.warn("[7UP-PS][{}] unsupported data.status={} ref='{}' — failing plainly, no redirect",
                        tag, s, pending.getReference());
                markFailed(pending, message);
                return failedShape(pending, message);
            }
            default: // pending / ongoing / unknown: wait verbatim, never re-charge
                if (!s.isBlank() && !s.equals("pending") && !s.equals("ongoing"))
                    log.warn("[7UP-PS][{}] unhandled data.status={} ref='{}' — waiting verbatim for verify",
                            tag, s, pending.getReference());
                return pendingShape(pending, providerText != null ? providerText
                        : "Approve the prompt on your phone.");
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // OTP — POST /api/wallet/deposit/paystack/otp {reference, otp}
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/wallet/deposit/paystack/otp")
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
        if ("FAILED".equals(pending.getStatus()) && !reviveIfOtpWindow(pending))
            return ResponseEntity.ok(ApiResponse.ok(failedShape(pending,
                    pending.getFailureReason() != null ? pending.getFailureReason()
                            : "Payment failed or was cancelled. No money left your account.")));
        var creds = gatewayService.paystackCredentialsForUserId(pending.getUserId());
        if (!creds.usable())
            return ResponseEntity.ok(ApiResponse.ok(
                    pendingShape(pending, "Payment is still pending.")));
        log.info("[7UP-PS][otp] submit ref='{}' otpLength={}", ref, otp.length());
        PaystackClient.CallResult res;
        try {
            res = client.call(HttpMethod.POST, "/charge/submit_otp",
                    Map.of("otp", otp, "reference", ref), creds.secretKey(), "submit-otp");
        } catch (ApiException e) {
            log.warn("[7UP-PS][otp] unknown outcome ref='{}' — {}", ref, e.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(pendingShape(pending,
                    "Still confirming your payment. Do not pay again.")));
        }
        return ResponseEntity.ok(ApiResponse.ok(applyCharge(pending, creds, res, "otp")));
    }

    // ═══════════════════════════════════════════════════════════════════
    // Status — GET /api/wallet/deposit/paystack/status?reference=DEP_...
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping("/api/wallet/deposit/paystack/status")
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
        if ("FAILED".equals(pending.getStatus())) {
            // v288: a row the old verify-abandoned bug killed inside
            // the OTP window revives — the code card stays alive and
            // the next poll verifies for real.
            if (reviveIfOtpWindow(pending))
                return ResponseEntity.ok(ApiResponse.ok(otpShape(pending,
                        pending.getDisplayText() != null ? pending.getDisplayText()
                                : "Enter the code sent to your phone.")));
            return ResponseEntity.ok(ApiResponse.ok(failedShape(pending,
                    pending.getFailureReason() != null ? pending.getFailureReason()
                            : "Payment failed or was cancelled. No money left your account.")));
        }
        var creds = gatewayService.paystackCredentialsForUserId(pending.getUserId());
        if (!creds.usable())
            return ResponseEntity.ok(ApiResponse.ok(pendingOrExpired(pending)));
        return ResponseEntity.ok(ApiResponse.ok(verifyAndShape(pending, creds)));
    }

    /**
     * GET /transaction/verify/:reference, then credit only on the
     * exact verified success, once only. failed/abandoned fails
     * plainly; ongoing/unknown waits until the expiry window.
     */
    Map<String, Object> verifyAndShape(PaystackPendingPayment pending,
            PaystackCredentials creds) {
        if ("SUCCESS".equals(pending.getStatus())) return successShape(pending, false);
        PaystackClient.CallResult res;
        try {
            res = client.call(HttpMethod.GET,
                    "/transaction/verify/" + URLEncoder.encode(
                            pending.getReference(), StandardCharsets.UTF_8),
                    null, creds.secretKey(), "verify");
        } catch (ApiException e) {
            log.warn("[7UP-PS][verify] unreachable ref='{}' — {}",
                    pending.getReference(), e.getMessage());
            return pendingOrExpired(pending);
        }
        if (res.status() < 200 || res.status() >= 300
                || PaystackClient.callRejected(res.body())) {
            log.warn("[7UP-PS][verify] HTTP {} ref='{}' detail='{}'",
                    res.status(), pending.getReference(),
                    PaystackClient.providerMessage(res.body()));
            return pendingOrExpired(pending);
        }
        return applyVerify(pending, res.body());
    }

    /**
     * Applies a verify body: credit / fail / stay pending.
     * v288 root-cause fix: during the send_otp window (and while a
     * prompt is outstanding) Paystack verify answers abandoned /
     * ongoing with gateway_response "The transaction was not
     * completed" — that is NOT a terminal failure, the customer
     * simply has not finished yet. The old code markFailed() there,
     * so the status poll / reconcile killed the order while the OTP
     * card was showing and submit_otp was never called. Now only an
     * explicit verify failed/reversed terminal-fails (verbatim);
     * abandoned terminal-fails only after the 360s expiry window
     * (verbatim). providerStatus send_otp is preserved across
     * non-terminal verify answers so the OTP state is never lost.
     */
    Map<String, Object> applyVerify(PaystackPendingPayment pending,
            Map<String, Object> body) {
        var data = PaystackClient.nested(body, "data");
        var providerStatus = data == null ? null : PaystackClient.str(data, "status");
        var priorStatus = pending.getProviderStatus();
        var gatewayResponse = data == null ? null
                : PaystackClient.str(data, "gateway_response");
        var dataMessage = data == null ? null : PaystackClient.str(data, "message");
        var s = providerStatus == null ? "" : providerStatus.trim().toLowerCase();
        boolean otpPending = "send_otp".equalsIgnoreCase(
                priorStatus == null ? "" : priorStatus.trim())
                || s.equals("send_otp");
        boolean terminal = s.equals("success") || s.equals("failed")
                || s.equals("reversed")
                || (s.equals("abandoned") && !withinExpiryWindow(pending));
        if (providerStatus != null && (terminal || !otpPending))
            pending.setProviderStatus(providerStatus);
        else if (otpPending)
            pending.setProviderStatus("send_otp");
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        log.info("[7UP-PS][verify] ref='{}' data.status={} gateway_response='{}' priorProviderStatus={} otpPending={} amountPesewas={} currency={}",
                pending.getReference(), providerStatus, gatewayResponse,
                priorStatus, otpPending,
                data == null ? null : PaystackClient.minor(data, "amount"),
                data == null ? null : PaystackClient.str(data, "currency"));

        if (s.equals("success")) {
            if (PaystackClient.verifyCreditable(body, pending.getAmount(),
                    pending.getReference())) {
                return creditOnce(pending, body);
            }
            // Success but not the exact amount/currency/reference —
            // never credit; fail plainly for support reconciliation.
            var received = data == null ? null : PaystackClient.minor(data, "amount");
            var reason = "Confirmed amount differs for this deposit"
                    + " — not credited. Contact support.";
            log.error("[7UP-PS][credit] MISMATCH ref='{}' receivedPesewas={} expectedPesewas={} currency={} reference={} — NOT crediting",
                    pending.getReference(), received,
                    PaystackClient.toPesewas(pending.getAmount()),
                    data == null ? null : PaystackClient.str(data, "currency"),
                    data == null ? null : PaystackClient.str(data, "reference"));
            markFailed(pending, reason);
            return failedShape(pending, reason);
        }
        if (s.equals("failed") || s.equals("reversed")) {
            // Explicit provider failure — terminal at any age, verbatim.
            var message = firstText(gatewayResponse, dataMessage);
            if (message == null)
                message = "Payment failed or was cancelled. No money left your account.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        if (s.equals("abandoned") && !withinExpiryWindow(pending)) {
            // Abandoned only terminal-fails after the expiry window,
            // with the provider reason verbatim when present.
            var message = firstText(gatewayResponse, dataMessage);
            if (message == null)
                message = "Payment expired — it was not completed. No money left your account.";
            markFailed(pending, message);
            return failedShape(pending, message);
        }
        // abandoned / ongoing / pending / send_otp / pay_offline /
        // unknown inside the window: not finished yet — wait. A row
        // wrongly FAILED by the old bug revives here too (webhook /
        // reconcile path).
        if ("FAILED".equals(pending.getStatus()) && !reviveIfOtpWindow(pending))
            return failedShape(pending, pending.getFailureReason() != null
                    ? pending.getFailureReason()
                    : "Payment failed or was cancelled. No money left your account.");
        if (!withinExpiryWindow(pending)) return pendingOrExpired(pending);
        if (otpPending) {
            log.info("[7UP-PS][verify] ref='{}' verify {} during OTP window — staying on OTP card, not failing",
                    pending.getReference(), s);
            return otpShape(pending, pending.getDisplayText() != null
                    ? pending.getDisplayText()
                    : "Enter the code sent to your phone.");
        }
        return pendingShape(pending, pending.getDisplayText() != null
                ? pending.getDisplayText()
                : "Approve the prompt on your phone.");
    }

    /** Inside the 360s prompt/OTP window (unknown age counts as inside). */
    private boolean withinExpiryWindow(PaystackPendingPayment pending) {
        return pending.getCreatedAt() == null
                || pending.getCreatedAt().isAfter(Instant.now().minus(EXPIRY_WINDOW));
    }

    /**
     * v288 revive: a FAILED row whose provider state was send_otp /
     * abandoned / ongoing inside the window was killed by the old
     * verify-abandoned bug, not by an explicit provider failure
     * (those leave providerStatus failed/reversed/open_url/...).
     * Restore it to PENDING + send_otp so the code can still submit.
     */
    private boolean reviveIfOtpWindow(PaystackPendingPayment pending) {
        if (!"FAILED".equals(pending.getStatus())) return false;
        var ps = pending.getProviderStatus() == null ? ""
                : pending.getProviderStatus().trim().toLowerCase();
        if (!ps.equals("send_otp") && !ps.equals("abandoned") && !ps.equals("ongoing"))
            return false;
        if (!withinExpiryWindow(pending)) return false;
        log.warn("[7UP-PS][revive] ref='{}' FAILED providerStatus={} inside OTP window — reviving to PENDING/send_otp",
                pending.getReference(), ps);
        pending.setStatus("PENDING");
        pending.setProviderStatus("send_otp");
        pending.setFailureReason(null);
        pending.setUpdatedAt(Instant.now());
        pendingRepo.save(pending);
        return true;
    }

    /** First non-blank provider text, verbatim. */
    private static String firstText(String... values) {
        for (var v : values)
            if (v != null && !v.isBlank()) return v;
        return null;
    }

    /** Prompt window passed with no verified success: plain expiry. */
    Map<String, Object> pendingOrExpired(PaystackPendingPayment pending) {
        if (reviveIfOtpWindow(pending))
            return otpShape(pending, pending.getDisplayText() != null
                    ? pending.getDisplayText()
                    : "Enter the code sent to your phone.");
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
        return pendingShape(pending, pending.getDisplayText() != null
                ? pending.getDisplayText()
                : "Approve the prompt on your phone.");
    }

    private Map<String, Object> creditOnce(PaystackPendingPayment pending,
            Map<String, Object> verified) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("provider", "paystack");
        metadata.put("channel", "mobile_money");
        if (pending.getNetwork() != null) metadata.put("network", pending.getNetwork());
        metadata.put("reference", pending.getReference());
        metadata.put("currency", "GHS");
        metadata.put("source", pending.getCredentialSource());
        var data = PaystackClient.nested(verified, "data");
        var fees = data == null ? null : PaystackClient.minor(data, "fees");
        if (fees != null) metadata.put("providerFeePesewas", fees.toString());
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
        log.info("[7UP-PS][credit] CREDITED ref='{}' amount={} GHS source={}",
                pending.getReference(), pending.getAmount(),
                pending.getCredentialSource());
        try {
            referralService.attributeCommission(pending.getUserId(), pending.getAmount());
        } catch (Exception e) {
            log.error("[7UP-PS] referral commission failed ref='{}': {}",
                    pending.getReference(), e.getMessage(), e);
        }
        return successShape(pending, true);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Webhook — POST /api/webhooks/paystack (raw body)
    // Signature verified BEFORE processing: x-paystack-signature
    // (HMAC-SHA512 hex, branch/platform secret resolved from the
    // pending reference) and/or Paystack-Signature (whsec_ signing
    // secret, when saved). charge.success re-verifies before
    // credit. 200 fast, 401 bad signature.
    // ═══════════════════════════════════════════════════════════════════
    @PostMapping("/api/webhooks/paystack")
    public ResponseEntity<String> webhook(HttpServletRequest request,
                                          @RequestBody(required = false) String rawBody) {
        var xSignature = request.getHeader("x-paystack-signature");
        var signingHeader = request.getHeader("Paystack-Signature");
        var payload = client.parseQuiet(rawBody);
        var event = PaystackClient.str(payload, "event");
        var data = PaystackClient.nested(payload, "data");
        var reference = data == null ? null : PaystackClient.str(data, "reference");
        log.info("[7UP-PS][webhook] event={} ref='{}'", event, reference);
        if (reference == null) {
            if ((xSignature == null || xSignature.isBlank())
                    && (signingHeader == null || signingHeader.isBlank())) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
            }
            return ResponseEntity.ok("ignored");
        }
        var pending = pendingRepo.findByReference(reference).orElse(null);
        if (pending == null) {
            if (REF_PATTERN.matcher(reference).matches()) {
                // v287: unsigned = rejected even for an unknown order;
                // signed-but-unknown stays 200 (no credit, no retry storm).
                if ((xSignature == null || xSignature.isBlank())
                        && (signingHeader == null || signingHeader.isBlank())) {
                    log.warn("[7UP-PS][webhook] unsigned unknown reference '{}' — rejected", reference);
                    return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
                }
                log.warn("[7UP-PS][webhook] unknown reference '{}' — no credit", reference);
                return ResponseEntity.ok("unknown");
            }
            // Not a direct-push order: legacy hosted checkout /
            // admin upgrade, verified with the env secret there.
            return legacyController.handleLegacyWebhook(rawBody, xSignature);
        }
        // Candidate bundles: the one that owns this order, plus the
        // platform bundle when it differs.
        var candidates = new ArrayList<PaystackCredentials>();
        var owner = gatewayService.paystackCredentialsForUserId(pending.getUserId());
        if (owner.usable()) candidates.add(owner);
        var platform = gatewayService.platformPaystackCredentials();
        if (platform.usable() && candidates.stream()
                .noneMatch(c -> c.secretKey().equals(platform.secretKey()))) {
            candidates.add(platform);
        }
        PaystackCredentials verifiedWith = null;
        for (var creds : candidates) {
            if (PaystackClient.signatureValid(rawBody, creds.secretKey(), xSignature)
                    || PaystackClient.signingSecretValid(rawBody, creds.webhookSecret(),
                            signingHeader, Instant.now().getEpochSecond())) {
                verifiedWith = creds;
                break;
            }
        }
        if (verifiedWith == null) {
            log.warn("[7UP-PS][webhook] BAD SIGNATURE ref='{}' — rejected", reference);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
        }
        if (!"charge.success".equals(event)) return ResponseEntity.ok("ignored");
        if ("SUCCESS".equals(pending.getStatus())) return ResponseEntity.ok("already-credited");
        // A FAILED row (e.g. expired) still re-verifies on a signed
        // charge.success: a late real success credits exactly once;
        // a mismatch/failed verify simply stays failed.
        try {
            var shape = verifyAndShape(pending, verifiedWith);
            log.info("[7UP-PS][webhook] verified ref='{}' outcome='{}'",
                    reference, shape.get("status"));
            return ResponseEntity.ok("ok");
        } catch (ApiException e) {
            log.error("[7UP-PS][webhook] verification failed ref='{}': {}",
                    reference, e.getMessage());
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
                var creds = gatewayService.paystackCredentialsForUserId(pending.getUserId());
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
                log.warn("[7UP-PS][reconcile] ref='{}' failed: {}",
                        pending.getReference(), e.getMessage());
                try {
                    pending.setUpdatedAt(Instant.now());
                    pendingRepo.save(pending);
                } catch (Exception ignored) { }
            }
        }
        if (checked > 0) log.info("[7UP-PS][reconcile] checked {} pending order(s)", checked);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Test connection — GET /balance proves the secret key and shows
    // the GHS balance plainly (SA/owner messages name Paystack).
    // ═══════════════════════════════════════════════════════════════════
    @GetMapping("/api/super-admin/gateway/paystack/diagnostics")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN)
            throw ApiException.forbidden("Only a super admin can test the branch Paystack connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.paystackCredentialsFor(actor),
                        gatewayService.paystackKeyStatus(actor.getId()),
                        gatewayService.platformPaystackKeyStatus())));
    }

    @GetMapping("/api/site-owner/gateway/paystack/diagnostics")
    @PreAuthorize("hasRole('SITE_OWNER')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> platformDiagnostics(
            @AuthenticationPrincipal User actor) {
        if (actor == null || actor.getRole() != UserRole.SITE_OWNER)
            throw ApiException.forbidden("Only the site owner can test the platform Paystack connection.");
        return ResponseEntity.ok(ApiResponse.ok(
                diagnose(gatewayService.platformPaystackCredentials(),
                        null, gatewayService.platformPaystackKeyStatus())));
    }

    Map<String, Object> diagnose(PaystackCredentials creds,
                                 Map<String, Object> branch,
                                 Map<String, Object> platform) {
        var out = new LinkedHashMap<String, Object>();
        if (branch != null) out.put("branchKeys", branch);
        out.put("platformKeys", platform);
        out.put("credentialSource", creds.source());
        out.put("mode", creds.mode());
        out.put("secretKeySet", creds.secretKey() != null);
        out.put("webhookSecretSet", creds.webhookSecret() != null);
        out.put("webhookUrl", PaystackClient.WEBHOOK_URL);
        if (!creds.usable()) {
            out.put("verdict", "Paystack is not set up yet — save the secret key below.");
            out.put("connectivity", "not tested (no key)");
            return out;
        }
        try {
            var res = client.call(HttpMethod.GET, "/balance", null,
                    creds.secretKey(), "diagnostics");
            var detail = PaystackClient.providerMessage(res.body());
            if (res.status() >= 200 && res.status() < 300
                    && !PaystackClient.callRejected(res.body())) {
                var balance = ghsBalance(res.body());
                out.put("connectivity", "reachable (HTTP " + res.status() + ")");
                if (balance != null) out.put("ghsBalance", balance);
                out.put("verdict", "Paystack answered — secret key accepted ("
                        + creds.mode() + " mode, " + creds.source() + " keys)."
                        + (balance == null ? ""
                                : " GHS balance: GH₵ " + balance.toPlainString() + "."));
            } else if (res.status() == 401 || res.status() == 403) {
                out.put("verdict", "Paystack rejected this secret key — check it and try again.");
                out.put("connectivity", "reachable, key rejected (HTTP " + res.status() + ")"
                        + (detail != null ? ": " + detail : ""));
            } else {
                out.put("verdict", "Paystack answered with an unexpected status — see the detail below.");
                out.put("connectivity", "HTTP " + res.status()
                        + (detail != null ? ": " + detail : ""));
            }
        } catch (ApiException e) {
            out.put("verdict", "Could not reach Paystack from the server — check again shortly.");
            out.put("connectivity", e.getMessage());
        }
        return out;
    }

    /** GHS balance (cedis) from a /balance body, or null. */
    @SuppressWarnings("unchecked")
    static BigDecimal ghsBalance(Map<String, Object> body) {
        if (body == null) return null;
        var data = body.get("data");
        if (data instanceof List<?> list) {
            for (var item : list) {
                if (item instanceof Map<?, ?> map) {
                    var m = (Map<String, Object>) map;
                    if ("GHS".equalsIgnoreCase(PaystackClient.str(m, "currency"))) {
                        var bal = PaystackClient.minor(m, "balance");
                        return bal == null ? null : PaystackClient.fromPesewas(bal);
                    }
                }
            }
        }
        return null;
    }

    // ─── Shapes + helpers ──────────────────────────────────────────────
    // One shape everywhere: {status, reference, amount, total, fee: 0,
    // credit, message, displayText, errorCode} (+ credited, currency,
    // network). House absorbs the fee: total = credit = amount.

    private Map<String, Object> baseShape(String reference, BigDecimal amount) {
        var out = new LinkedHashMap<String, Object>();
        out.put("reference", reference);
        out.put("amount", amount);
        out.put("total", amount);
        out.put("fee", BigDecimal.ZERO);
        out.put("credit", amount);
        out.put("currency", "GHS");
        out.put("displayText", null);
        out.put("errorCode", null);
        return out;
    }

    private Map<String, Object> baseShape(PaystackPendingPayment pending) {
        var out = baseShape(pending.getReference(), pending.getAmount());
        out.put("displayText", pending.getDisplayText());
        if (pending.getNetwork() != null) out.put("network", pending.getNetwork());
        return out;
    }

    private Map<String, Object> pendingShape(PaystackPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "pending");
        out.put("credited", false);
        out.put("message", message);
        return out;
    }

    private Map<String, Object> otpShape(PaystackPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "otp");
        out.put("credited", false);
        out.put("message", message);
        return out;
    }

    private Map<String, Object> successShape(PaystackPendingPayment pending, boolean creditedNow) {
        var out = baseShape(pending);
        out.put("status", "success");
        out.put("credited", creditedNow);
        out.put("message", "Payment successful.");
        return out;
    }

    private Map<String, Object> failedShape(PaystackPendingPayment pending, String message) {
        var out = baseShape(pending);
        out.put("status", "failed");
        out.put("credited", false);
        out.put("message", message);
        return out;
    }

    private void markFailed(PaystackPendingPayment pending, String reason) {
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
