package com.speedbet.api.payment.payaza;

import com.speedbet.api.audit.AuditService;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.gateway.GatewayService;
import com.speedbet.api.gateway.GatewayService.PayazaCredentials;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRole;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * SA Payaza payout (v276, Chuks correction): a SUPER ADMIN
 * withdrawal tool on the SA Payout tab — the SA pays out to a MoMo
 * number + amount of their choosing. NOT user-withdrawal
 * automation: general withdrawals stay on the manual queue with
 * their current debit rules untouched. From the guide exactly:
 * name enquiry, GHS account reference enquiry, then
 * POST /payout-receptor/payout (mobile_money). Accepted (09) means
 * queued, not delivered; success is NIP_SUCCESS / ESCROW_SUCCESS,
 * failure surfaces the provider reason verbatim in the SA history.
 * Unique reference per payout; status is checked server-to-server
 * before any outcome is claimed; never a blind auto-retry.
 * Tab/endpoints are SUPER_ADMIN only, matching the other SA tabs
 * (the site owner uses owner endpoints, never an SA branch tool).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PayazaPayoutService {

    private final GatewayService gatewayService;
    private final PayazaClient client;
    private final PayazaPayoutRepository payoutRepo;
    private final AuditService auditService;

    public PayazaPayout findByReference(String reference) {
        return reference == null ? null : payoutRepo.findByReference(reference).orElse(null);
    }

    public PayazaCredentials credentialsForPayout(PayazaPayout payout) {
        return gatewayService.payazaCredentialsForBranch(payout.getSuperAdminId());
    }

    private void requireSuperAdmin(User actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can use Payaza payout.");
        }
    }

    private PayazaCredentials requireReady(User actor) {
        requireSuperAdmin(actor);
        var readiness = gatewayService.payazaPayoutReadiness(actor.getId());
        if (!Boolean.TRUE.equals(readiness.get("ready"))) {
            throw ApiException.badRequest(String.valueOf(readiness.get("reason")));
        }
        return gatewayService.payazaCredentialsForBranch(actor.getId());
    }

    /**
     * Payout tab state: ready gate, GHS balance + post-no-debit from
     * the accounts enquiry, and this SA's payout history (queued
     * rows re-checked server-to-server first).
     */
    public Map<String, Object> tabState(User actor) {
        requireSuperAdmin(actor);
        var out = new LinkedHashMap<String, Object>(
                gatewayService.payazaPayoutReadiness(actor.getId()));
        out.put("history", history(actor));
        if (!Boolean.TRUE.equals(out.get("ready"))) return out;
        var creds = gatewayService.payazaCredentialsForBranch(actor.getId());
        try {
            var res = client.call(HttpMethod.GET, PayazaClient.ACCOUNTS_PATH, null,
                    creds, false, "payout-accounts");
            var account = PayazaClient.ghsAccount(res.body());
            if (res.status() >= 200 && res.status() < 300 && account != null) {
                out.put("ghsBalance", PayazaClient.decimal(account, "accountBalance", "balance"));
                var pnd = PayazaClient.field(account, "postNoDebit", "post_no_debit");
                out.put("postNoDebit", pnd != null && (Boolean.TRUE.equals(pnd)
                        || "true".equalsIgnoreCase(pnd.toString())));
            } else {
                var reason = PayazaClient.providerMessage(res.body(), res.rawBody());
                out.put("balanceError", reason != null ? reason
                        : "Payaza returned no GHS account — Ghana payouts may not be enabled yet.");
            }
        } catch (ApiException e) {
            out.put("balanceError", e.getMessage());
        }
        return out;
    }

    public List<Map<String, Object>> history(User actor) {
        requireSuperAdmin(actor);
        var rows = payoutRepo.findBySuperAdminIdOrderByCreatedAtDesc(actor.getId());
        for (var row : rows) {
            if ("QUEUED".equals(row.getStatus()) || "UNKNOWN".equals(row.getStatus())) {
                try { checkStatus(row); } catch (Exception ignored) { }
            }
        }
        return rows.stream().limit(50).map(this::row).toList();
    }

    private Map<String, Object> row(PayazaPayout p) {
        var out = new LinkedHashMap<String, Object>();
        out.put("reference", p.getReference());
        out.put("amount", p.getAmount());
        out.put("currency", "GHS");
        out.put("accountNumber", p.getAccountNumber());
        out.put("accountName", p.getAccountName());
        out.put("network", p.getNetwork());
        out.put("status", p.getStatus());
        out.put("providerStatus", p.getProviderStatus());
        out.put("failureReason", p.getFailureReason());
        out.put("createdAt", p.getCreatedAt() == null ? null : p.getCreatedAt().toString());
        return out;
    }

    /** Name enquiry preview — resolved name shown before confirm. */
    public Map<String, Object> preview(User actor, String phone, String networkRaw) {
        var creds = requireReady(actor);
        var account233 = PayazaClient.ghana233(phone);
        if (account233 == null) throw ApiException.badRequest("Enter the MoMo number.");
        var network = normalizeNetwork(networkRaw);
        var bankCode = creds.codeFor(network);
        if (bankCode == null) throw ApiException.badRequest(
                "Payaza network code for " + network + " is not saved.");
        var resolved = nameEnquiry(creds, bankCode, account233);
        var out = new LinkedHashMap<String, Object>();
        out.put("accountNumber", account233);
        out.put("resolvedName", resolved);
        out.put("network", network);
        return out;
    }

    /** Execute one SA payout. Name enquiry runs again server-side. */
    public Map<String, Object> execute(User actor, BigDecimal amountRaw,
                                       String phone, String networkRaw) {
        var creds = requireReady(actor);
        BigDecimal amount;
        try {
            amount = amountRaw.setScale(2, RoundingMode.UNNECESSARY);
        } catch (Exception e) {
            throw ApiException.badRequest("Enter an amount in cedis and pesewas, for example 50.50.");
        }
        if (amount.compareTo(BigDecimal.ZERO) <= 0)
            throw ApiException.badRequest("Enter an amount above GH₵ 0.");
        var account233 = PayazaClient.ghana233(phone);
        if (account233 == null) throw ApiException.badRequest("Enter the MoMo number.");
        var network = normalizeNetwork(networkRaw);
        var bankCode = creds.codeFor(network);
        if (bankCode == null) throw ApiException.badRequest(
                "Payaza network code for " + network + " is not saved.");

        var resolvedName = nameEnquiry(creds, bankCode, account233);
        var accountRef = accountReference(creds);

        var reference = "SAP" + actor.getId().toString().replace("-", "").substring(0, 16)
                + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        var payout = payoutRepo.save(PayazaPayout.builder()
                .superAdminId(actor.getId())
                .reference(reference)
                .amount(amount)
                .accountNumber(account233)
                .accountName(resolvedName)
                .network(network)
                .bankCode(bankCode)
                .status("QUEUED")
                .credentialSource(creds.source())
                .tenant(creds.tenant())
                .build());

        var sender = new LinkedHashMap<String, Object>();
        var actorName = ((actor.getFirstName() == null ? "" : actor.getFirstName()) + " "
                + (actor.getLastName() == null ? "" : actor.getLastName())).trim();
        sender.put("sender_name", actorName.isBlank() ? "7UP BET" : actorName);
        sender.put("sender_id", actor.getId().toString());
        var senderPhone = PayazaClient.ghana233(actor.getPhone());
        sender.put("sender_phone_number", senderPhone == null ? account233 : senderPhone);
        sender.put("sender_address", "Ghana");

        var beneficiary = new LinkedHashMap<String, Object>();
        beneficiary.put("credit_amount", amount);
        beneficiary.put("account_number", account233);
        beneficiary.put("account_name", resolvedName);
        beneficiary.put("bank_code", bankCode);
        beneficiary.put("narration", "7UP payout");
        beneficiary.put("transaction_reference", reference);
        beneficiary.put("sender", sender);

        var payload = new LinkedHashMap<String, Object>();
        payload.put("payout_amount", amount);
        payload.put("transaction_pin", Long.parseLong(creds.pin().trim()));
        payload.put("account_reference", accountRef);
        payload.put("currency", "GHS");
        payload.put("country", "GHA");
        payload.put("payout_beneficiaries", List.of(beneficiary));

        var body = new LinkedHashMap<String, Object>();
        body.put("transaction_type", "mobile_money");
        body.put("service_payload", payload);

        auditService.log(actor.getId(), "PAYAZA_PAYOUT_INITIATED", "payaza_payouts",
                payout.getId(), Map.of(),
                Map.of("reference", reference, "amount", amount.toPlainString(),
                        "network", network), null);

        PayazaClient.CallResult res;
        try {
            res = client.call(HttpMethod.POST, PayazaClient.PAYOUT_PATH, body,
                    creds, false, "payout");
        } catch (ApiException e) {
            payout.setStatus("UNKNOWN");
            payout.setFailureReason(truncate(e.getMessage()));
            payout.setUpdatedAt(Instant.now());
            payoutRepo.save(payout);
            log.error("[Payaza][payout] uncertain ref='{}' — {}", reference, e.getMessage());
            var out = row(payout);
            out.put("message", "Payaza did not answer yet — this payout is being checked. Do not pay again.");
            return out;
        }
        var code = PayazaClient.str(res.body(), "resp_code", "response_code");
        payout.setProviderStatus(PayazaClient.str(res.body(), "transaction_status", "status"));
        log.info("[Payaza][payout] ref='{}' http={} resp_code={} name='{}'",
                reference, res.status(), code, resolvedName);
        if ("09".equals(code) || "00".equals(code)) {
            payout.setUpdatedAt(Instant.now());
            payoutRepo.save(payout);
            var checked = checkStatus(payout);
            var out = row(checked);
            out.put("message", switch (checked.getStatus()) {
                case "SUCCESS" -> "Payout delivered to " + resolvedName + ".";
                case "FAILED" -> "Payout failed: " + checked.getFailureReason();
                default -> "Payout queued to " + resolvedName + " — checking delivery.";
            });
            return out;
        }
        var reason = PayazaClient.providerMessage(res.body(), res.rawBody());
        var message = reason != null ? reason : "Payaza rejected the payout.";
        payout.setStatus("FAILED");
        payout.setFailureReason(truncate(message));
        payout.setUpdatedAt(Instant.now());
        payoutRepo.save(payout);
        log.warn("[Payaza][payout] rejected ref='{}' code={} detail='{}'", reference, code, message);
        var out = row(payout);
        out.put("message", "Payout failed: " + message);
        return out;
    }

    String nameEnquiry(PayazaCredentials creds, String bankCode, String account233) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("currency", "GHS");
        payload.put("bank_code", bankCode);
        payload.put("account_number", account233);
        var body = new LinkedHashMap<String, Object>();
        body.put("service_payload", payload);
        var res = client.call(HttpMethod.POST, PayazaClient.NAME_ENQUIRY_PATH, body,
                creds, false, "name-enquiry");
        var name = PayazaClient.str(res.body(), "account_name", "accountName");
        if (res.status() >= 200 && res.status() < 300 && name != null && !name.isBlank())
            return name;
        var reason = PayazaClient.providerMessage(res.body(), res.rawBody());
        throw ApiException.badRequest(reason != null ? reason
                : "Payaza could not resolve the name on this number.");
    }

    String accountReference(PayazaCredentials creds) {
        var res = client.call(HttpMethod.GET, PayazaClient.ACCOUNTS_PATH, null,
                creds, false, "accounts");
        var account = PayazaClient.ghsAccount(res.body());
        var ref = account == null ? null : PayazaClient.str(account, "payazaAccountReference");
        if (res.status() >= 200 && res.status() < 300 && ref != null) return ref;
        var reason = PayazaClient.providerMessage(res.body(), res.rawBody());
        throw ApiException.badRequest(reason != null ? reason
                : "Payaza returned no GHS account reference — Ghana payouts may not be enabled yet.");
    }

    /**
     * Server-to-server payout status: GET .../transaction/{reference}
     * → data.transactionStatus.
     */
    public PayazaPayout checkStatus(PayazaPayout payout) {
        if ("SUCCESS".equals(payout.getStatus()) || "FAILED".equals(payout.getStatus()))
            return payout;
        var creds = credentialsForPayout(payout);
        if (!creds.usable()) return payout;
        var path = PayazaClient.PAYOUT_STATUS_PATH
                + URLEncoder.encode(payout.getReference(), StandardCharsets.UTF_8);
        PayazaClient.CallResult res;
        try {
            res = client.call(HttpMethod.GET, path, null, creds, false, "payout-status");
        } catch (ApiException e) {
            log.warn("[Payaza][payout-status] unreachable ref='{}' — {}",
                    payout.getReference(), e.getMessage());
            return payout;
        }
        if (res.status() < 200 || res.status() >= 300) return payout;
        return applyProviderStatus(payout,
                PayazaClient.str(res.body(), "transactionStatus", "transaction_status", "status"),
                PayazaClient.providerMessage(res.body(), res.rawBody()));
    }

    /** Webhook payout event (signature already verified by caller). */
    public void applyWebhook(PayazaPayout payout, Map<String, Object> payload) {
        var status = PayazaClient.str(payload, "transaction_status", "transactionStatus", "status");
        var reversed = PayazaClient.field(payload, "is_reversed");
        var reason = PayazaClient.providerMessage(payload, null);
        if (Boolean.TRUE.equals(reversed)
                || (reversed != null && "true".equalsIgnoreCase(reversed.toString()))) {
            applyProviderStatus(payout, "NIP_FAILURE",
                    reason != null ? reason : "Payaza reversed this payout.");
            return;
        }
        var checked = checkStatus(payout);
        if ("QUEUED".equals(checked.getStatus()) || "UNKNOWN".equals(checked.getStatus())) {
            applyProviderStatus(payout, status, reason);
        }
    }

    PayazaPayout applyProviderStatus(PayazaPayout payout, String providerStatus, String reason) {
        if (providerStatus != null) payout.setProviderStatus(providerStatus);
        var v = providerStatus == null ? "" : providerStatus.trim().toUpperCase();
        if (v.equals("NIP_SUCCESS") || v.equals("ESCROW_SUCCESS")) {
            payout.setStatus("SUCCESS");
            payout.setFailureReason(null);
            log.info("[Payaza][payout] DELIVERED ref='{}' status={}", payout.getReference(), v);
        } else if (v.equals("NIP_FAILURE")) {
            payout.setStatus("FAILED");
            payout.setFailureReason(truncate(reason != null ? reason
                    : "Payaza payout failed (NIP_FAILURE)."));
            log.warn("[Payaza][payout] FAILED ref='{}' reason='{}'",
                    payout.getReference(), payout.getFailureReason());
        }
        payout.setUpdatedAt(Instant.now());
        payoutRepo.save(payout);
        return payout;
    }

    /** Background delivery checks for queued/unknown payouts. */
    @Scheduled(fixedDelay = 15_000, initialDelay = 30_000)
    public void reconcilePayouts() {
        var cutoff = Instant.now().minus(Duration.ofHours(24));
        var rows = payoutRepo.findByStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
                List.of("QUEUED", "UNKNOWN"), cutoff);
        int checked = 0;
        for (var payout : rows) {
            if (checked >= 50) break;
            if (payout.getUpdatedAt() != null
                    && payout.getUpdatedAt().isAfter(Instant.now().minusSeconds(14))) continue;
            checked++;
            try {
                checkStatus(payout);
            } catch (Exception e) {
                log.warn("[Payaza][payout-reconcile] ref='{}' failed: {}",
                        payout.getReference(), e.getMessage());
            }
        }
        if (checked > 0) log.info("[Payaza][payout-reconcile] checked {} payout(s)", checked);
    }

    private String normalizeNetwork(String raw) {
        var v = raw == null ? "" : raw.trim().toUpperCase();
        return switch (v) {
            case "MTN" -> "MTN";
            case "TELECEL" -> "TELECEL";
            case "AT", "AIRTELTIGO" -> "AT";
            default -> throw ApiException.badRequest("Pick the network (MTN, Telecel or AirtelTigo).");
        };
    }

    private static String truncate(String v) {
        return v == null ? null : (v.length() > 500 ? v.substring(0, 500) : v);
    }
}
