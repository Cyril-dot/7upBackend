package com.speedbet.api.gateway;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRole;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Super admin side of the gateway workflow: the admin sets their OWN
 * branch gateways directly (Ghana AkwaPay/DuoSend/Velora/MegaPay,
 * Nigeria manual bank transfer or Flutterwave) via /direct below — no
 * site-owner approval, and the direct set supersedes any pending
 * request (v270). The legacy /request endpoint still creates a PENDING
 * request for the owner to approve or reject, and the owner can still
 * override any branch directly (see SiteOwnerGatewayController).
 */
@RestController
@RequestMapping("/api/super-admin/gateway")
@PreAuthorize("hasRole('SUPER_ADMIN')")
@RequiredArgsConstructor
public class SuperAdminGatewayController {

    private final GatewayService gatewayService;

    private void requireSuperAdmin(User actor) {
        // The role hierarchy lets SITE_OWNER pass a SUPER_ADMIN guard;
        // the owner must use the owner endpoints, never request for a
        // branch as if they were its super admin.
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN) {
            throw ApiException.forbidden("Only a super admin can manage gateways for their branch.");
        }
    }

    @GetMapping
    public ResponseEntity<ApiResponse<Map<String, Object>>> myGateway(
            @AuthenticationPrincipal User actor) {
        requireSuperAdmin(actor);
        var active = new LinkedHashMap<String, Object>(gatewayService.activeFor(actor));
        // The SA tab needs saved manual details + both switches even when
        // an option is off; activeFor() alone is the user-facing gated view.
        active.putAll(gatewayService.saManualMomoSettings(actor));
        var pending = gatewayService.requestRowOrNull(actor.getId());
        var out = new LinkedHashMap<String, Object>();
        out.put("active", active);
        out.put("ghanaKeys", gatewayService.ghanaKeyStatus(actor.getId()));
        out.put("duoSendKeys", gatewayService.duoSendKeyStatus(actor.getId()));
        out.put("veloraKeys", gatewayService.veloraKeyStatus(actor.getId()));
        out.put("megaPayKeys", gatewayService.megaPayKeyStatus(actor.getId()));
        out.put("kevPayKeys", gatewayService.kevPayKeyStatus(actor.getId()));
        out.put("kevPayPlatformKeys", gatewayService.platformKevPayKeyStatus());
        out.put("zentPayKeys", gatewayService.zentPayKeyStatus(actor.getId()));
        out.put("zentPayPlatformKeys", gatewayService.platformZentPayKeyStatus());
        out.put("instantPayKeys", gatewayService.instantPayKeyStatus(actor.getId()));
        out.put("instantPayPlatformKeys", gatewayService.platformInstantPayKeyStatus());
        out.put("oneWalletKeys", gatewayService.oneWalletKeyStatus(actor.getId()));
        out.put("oneWalletPlatformKeys", gatewayService.platformOneWalletKeyStatus());
        out.put("megaPayPlatformKeys", gatewayService.platformMegaPayKeyStatus());
        // v270: platform credential status for every Ghana gateway, so
        // the SA tab can tell yours / platform / none and mark a
        // selected gateway with no keys anywhere NOT LIVE instead of
        // claiming platform keys unchecked. Masked presence only.
        out.put("ghanaPlatformKeys", gatewayService.platformGhanaKeyStatus());
        out.put("duoSendPlatformKeys", gatewayService.platformDuoSendKeyStatus());
        out.put("veloraPlatformKeys", gatewayService.platformVeloraKeyStatus());
        out.put("depositsEnabled", gatewayService.depositsEnabledFor(actor));
        out.put("pendingRequest", pending);
        out.put("allowedGh", GatewayService.ALLOWED_GH);
        out.put("allowedNg", GatewayService.ALLOWED_NG);
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    @PostMapping("/request")
    public ResponseEntity<ApiResponse<Map<String, Object>>> requestGateway(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, String> req) {
        requireSuperAdmin(actor);
        var saved = gatewayService.requestGateway(actor, req.get("ghGateway"), req.get("ngGateway"));
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.requestRow(saved),
                "Gateway request sent to the site owner. Your current gateways stay live until the owner sets them."));
    }

    /**
     * Direct set of the branch's OWN gateways — Ghana
     * AkwaPay/DuoSend/Velora/MegaPay and/or Nigeria manual bank
     * transfer or Flutterwave. Goes live immediately for every user
     * on this super admin's branch. Plain ADMINs and the site owner are
     * refused by requireSuperAdmin.
     */
    @PutMapping("/direct")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setOwnGateways(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, String> req) {
        requireSuperAdmin(actor);
        var saved = gatewayService.setOwnGateways(actor, req.get("ghGateway"), req.get("ngGateway"));
        return ResponseEntity.ok(ApiResponse.ok(saved,
                "Branch gateways saved. They are live now for users on your branch."));
    }

    /**
     * v230: pick this branch's withdrawal gate — THREE_TIME (the old
     * v210 3-time deposit gate, the default) or BAR (the current bar
     * gate). Direct set, no owner approval: it goes live immediately
     * for every user on this super admin's branch, and the deposit page
     * reads it back from GET /api/wallet/deposit/gateway. Any value
     * other than THREE_TIME / BAR is refused with 400. Plain ADMINs
     * and the site owner are refused by requireSuperAdmin.
     */
    @PutMapping("/withdrawal-gate")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setWithdrawalGate(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, String> req) {
        requireSuperAdmin(actor);
        var saved = gatewayService.setWithdrawalGate(actor, req.get("withdrawalGate"));
        return ResponseEntity.ok(ApiResponse.ok(saved,
                "Withdrawal gate saved. It is live now for users on your branch."));
    }

    /**
     * Direct set of the branch's OWN AkwaPay credentials for Ghana
     * deposits. Blank fields keep their current value; clear=true wipes
     * both halves back to the platform key. Values are stored encrypted
     * and never returned — the response carries set/unset + last4 only.
     */
    @PutMapping("/ghana-keys")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setGhanaKeys(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        var saved = gatewayService.setGhanaKeys(actor,
                req.get("secretKey") == null ? null : req.get("secretKey").toString(),
                req.get("webhookSecret") == null ? null : req.get("webhookSecret").toString(),
                clear);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                clear ? "Your own AkwaPay keys were removed. Ghana deposits on your branch now use the platform key."
                        : "Your own AkwaPay keys were saved. Ghana deposits on your branch now run on your AkwaPay account."));
    }

    /**
     * Direct set of the branch's OWN DuoSend credentials for Ghana
     * deposits. Blank fields keep their current value; clear=true wipes
     * both halves back to the platform keys. Values are stored encrypted
     * and never returned — the response carries set/unset + last4 only.
     * DuoSend needs both halves (secret key + webhook secret) together.
     */
    @PutMapping("/duosend-keys")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setDuoSendKeys(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        var saved = gatewayService.setDuoSendKeys(actor,
                req.get("secretKey") == null ? null : req.get("secretKey").toString(),
                req.get("webhookSecret") == null ? null : req.get("webhookSecret").toString(),
                clear);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                clear ? "Your own DuoSend keys were removed. Ghana deposits on your branch now use the platform keys."
                        : "Your own DuoSend keys were saved. Ghana deposits on your branch now run on your DuoSend account."));
    }

    /**
     * Direct set of the branch's OWN Velora credentials for Ghana
     * deposits: the merchant secret (Bearer auth + callback HMAC key)
     * and the approved domain sent on every initialize. Blank fields
     * keep their current value; clear=true wipes both halves back to
     * the platform credentials. The secret is stored encrypted and
     * never returned — the response carries set/unset + last4 + domain
     * only. Secret and domain are both-or-neither.
     */
    @PutMapping("/velora-keys")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setVeloraKeys(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        var saved = gatewayService.setVeloraKeys(actor,
                req.get("secretKey") == null ? null : req.get("secretKey").toString(),
                req.get("domain") == null ? null : req.get("domain").toString(),
                clear);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                clear ? "Your own Velora credentials were removed. Ghana deposits on your branch now use the platform credentials."
                        : "Your own Velora credentials were saved. Ghana deposits on your branch now run on your Velora account."));
    }

    /**
     * Direct set of the branch's OWN MegaPay secret for Ghana deposits.
     * The secret (mp_test_sk_... or mp_live_sk_...) is stored encrypted
     * and never returned — the response carries set/unset + last4 +
     * TEST/LIVE mode only. clear=true wipes it back to the platform
     * secret.
     */
    @PutMapping("/megapay-keys")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setMegaPayKeys(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        var saved = gatewayService.setMegaPayKeys(actor,
                req.get("secretKey") == null ? null : req.get("secretKey").toString(),
                clear);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                clear ? "Your own MegaPay secret was removed. Ghana deposits on your branch now use the platform secret."
                        : "Your own MegaPay secret was saved. Ghana deposits on your branch now run on your MegaPay account."));
    }

    /**
     * Direct set of the branch's OWN kevPay bundle (v289): secret
     * key (required) + webhook signing secret (whsec_) + API URL. Blank fields
     * keep the saved value; clear=true wipes back to platform.
     * Stored encrypted, never returned.
     */
    @PutMapping({"/kevpay-keys", "/kevPay-keys"}) // v290: camelCase alias for cached v289 bundles
    public ResponseEntity<ApiResponse<Map<String, Object>>> setKevPayKeys(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        java.util.function.Function<String, String> str = k ->
                req.get(k) == null ? null : req.get(k).toString();
        var saved = gatewayService.setKevPayKeys(actor, str.apply("secretKey"),
                str.apply("webhookSecret"), str.apply("apiUrl"), clear);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                clear ? "Your own kevPay credentials were removed. Ghana deposits on your branch now use the platform credentials."
                        : "Your own kevPay credentials were saved."));
    }

    /**
     * Direct set of the branch's OWN ZentPay bundle (v284): secret
     * key (required) + webhook signing secret. Blank fields keep
     * the saved value; clear=true wipes back to platform. Stored
     * encrypted, never returned.
     */
    @PutMapping("/zentpay-keys")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setZentPayKeys(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        java.util.function.Function<String, String> str = k ->
                req.get(k) == null ? null : req.get(k).toString();
        var saved = gatewayService.setZentPayKeys(actor, str.apply("secretKey"),
                str.apply("webhookSecret"), clear);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                clear ? "Your own ZentPay credentials were removed. Ghana deposits on your branch now use the platform credentials."
                        : "Your own ZentPay credentials were saved."));
    }

    /**
     * Direct set of the branch's OWN InstantPay key (v296, no webhook secret): ip_
     * key (required) + webhook signing secret. Blank fields keep
     * the saved value; clear=true wipes back to platform. Stored
     * encrypted, never returned.
     */
    @PutMapping("/instantpay-keys")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setInstantPayKeys(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        java.util.function.Function<String, String> str = k ->
                req.get(k) == null ? null : req.get(k).toString();
        var saved = gatewayService.setInstantPayKeys(actor, str.apply("secretKey"),
                str.apply("webhookSecret"), clear);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                clear ? "Your own InstantPay credentials were removed. Ghana deposits on your branch now use the platform credentials."
                        : "Your own InstantPay credentials were saved."));
    }

    /**
     * Direct set of the branch's OWN One Wallet secret (v279):
     * ok_test_.../ok_live_..., one key for Ghana, Nigeria and
     * deposits. Blank keeps the saved value; clear=true wipes back
     * to platform. Stored encrypted, never returned.
     */
    @PutMapping("/onewallet-keys")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setOneWalletKeys(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        var saved = gatewayService.setOneWalletKeys(actor,
                req.get("secretKey") == null ? null : req.get("secretKey").toString(),
                clear);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                clear ? "Your own One Wallet key was removed. Your branch now uses the platform key."
                        : "Your own One Wallet key was saved."));
    }

    /**
     * Pause / resume ALL deposits for this super admin's branch. When
     * paused, users on the branch see the deposit page in maintenance
     * mode and the Ghana deposit inits refuse to start (400). Plain
     * ADMINs and the site owner are refused by requireSuperAdmin.
     */
    @PutMapping("/deposits-enabled")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setDepositsEnabled(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        if (req.get("enabled") == null) {
            throw ApiException.badRequest("enabled is required.");
        }
        boolean enabled = Boolean.TRUE.equals(req.get("enabled"));
        var saved = gatewayService.setDepositsEnabled(actor, enabled);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                enabled ? "Deposits are back on for your branch."
                        : "Deposits are paused for your branch. Your users now see maintenance mode on the deposit page."));
    }

    /**
     * Direct set of the branch's Nigeria MANUAL bank details (bank name,
     * account number, account name). Unlike the gateway request above, this
     * is NOT owner-approved: the details are the super admin's own receiving
     * account, and they go live on the Nigerian deposit page immediately.
     * Plain ADMINs and the site owner are refused by requireSuperAdmin.
     */
    /**
     * Branch platform settings: the limits this super admin's users
     * actually face. "set" is what the branch saved (null = default),
     * "effective" is what users see, "defaults" is the platform set.
     */
    @GetMapping("/branch-settings")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getBranchSettings(
            @AuthenticationPrincipal User actor) {
        requireSuperAdmin(actor);
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.branchSettingsForSa(actor.getId())));
    }

    @PutMapping("/branch-settings")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setBranchSettings(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        var saved = gatewayService.setBranchLimits(actor, req, clear);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                clear ? "Branch limits reset to platform defaults. They are live now for users on your branch."
                        : "Branch limits saved. They are live now for users on your branch."));
    }

    @PutMapping("/ng-manual-bank")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setNgManualBank(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, String> req) {
        requireSuperAdmin(actor);
        var saved = gatewayService.setNgManualBank(actor,
                req.get("bankName"), req.get("accountNumber"), req.get("accountName"));
        var out = new LinkedHashMap<String, Object>();
        out.put("ngManualBank", saved);
        return ResponseEntity.ok(ApiResponse.ok(out,
                "Nigeria manual bank details saved. Nigerian users on your branch now see them as the manual bank transfer option."));
    }

    /**
     * Direct set of the branch's Ghana MANUAL MoMo receiving details
     * (v258: MoMo number, name, network). Unlike the gateway request
     * above, this is NOT owner-approved: the details are the super
     * admin's own receiving number, and they go live on the Ghanaian
     * deposit page immediately as an extra deposit option next to the
     * gateway checkout. Plain ADMINs and the site owner are refused by
     * requireSuperAdmin.
     */
    @PutMapping("/gh-manual-momo")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setGhManualMomo(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, String> req) {
        requireSuperAdmin(actor);
        var saved = gatewayService.setGhManualMomo(actor,
                req.get("number"), req.get("name"), req.get("network"));
        var out = new LinkedHashMap<String, Object>();
        out.put("ghManualMomo", saved);
        return ResponseEntity.ok(ApiResponse.ok(out,
                "Ghana manual MoMo details saved. Ghanaian users on your branch now see them as the manual MoMo deposit option."));
    }

    /**
     * On/off switch for the branch's Ghana manual MoMo NUMBER option. Off
     * hides that option from Ghanaian users; the saved receiving details
     * stay in place, so flipping it back on needs no re-typing.
     */
    /**
     * Direct set of the branch's Ghana merchant-code details (merchant ID
     * + name). Independent of the number option and its switch.
     */
    @PutMapping("/gh-manual-momo-merchant")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setGhManualMomoMerchant(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, String> req) {
        requireSuperAdmin(actor);
        var name = req.get("name");
        if (name == null || name.isBlank()) name = req.get("merchantName");
        if (name == null || name.isBlank()) name = req.get("accountName");
        var saved = gatewayService.setGhManualMomoMerchant(actor, req.get("merchantId"), name);
        var out = new LinkedHashMap<String, Object>();
        out.put("ghManualMomoMerchant", saved);
        return ResponseEntity.ok(ApiResponse.ok(out,
                "Merchant-code details saved. Ghanaian users on your branch now see the merchant-code deposit option."));
    }

    /**
     * Independent on/off switch for the merchant-code option. Off hides
     * only that option; saved details and the number option stay as-is.
     */
    @PutMapping("/gh-manual-momo-merchant/toggle")
    public ResponseEntity<ApiResponse<Map<String, Object>>> toggleGhManualMomoMerchant(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        boolean enabled = Boolean.TRUE.equals(req.get("enabled"));
        var saved = gatewayService.setGhManualMomoMerchantEnabled(actor, enabled);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                enabled ? "Merchant code is ON for your branch — Ghanaian users see it as a deposit option."
                        : "Merchant code is OFF for your branch — Ghanaian users no longer see it. Your merchant details are saved."));
    }

    @PutMapping("/gh-manual-momo/toggle")
    public ResponseEntity<ApiResponse<Map<String, Object>>> toggleGhManualMomo(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        requireSuperAdmin(actor);
        boolean enabled = Boolean.TRUE.equals(req.get("enabled"));
        var saved = gatewayService.setGhManualMomoEnabled(actor, enabled);
        return ResponseEntity.ok(ApiResponse.ok(saved,
                enabled ? "Manual MoMo is ON for your branch — Ghanaian users see it as an extra deposit option."
                        : "Manual MoMo is OFF for your branch — Ghanaian users no longer see it. Your MoMo details are saved."));
    }
}
