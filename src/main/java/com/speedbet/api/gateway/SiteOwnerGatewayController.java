package com.speedbet.api.gateway;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRepository;
import com.speedbet.api.user.UserRole;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Site owner side of the gateway workflow: the owner SETS.
 * Approving a request, rejecting it, or setting a branch directly
 * are the only writes that ever change a branch's active gateways.
 */
@RestController
@RequestMapping("/api/site-owner/gateway")
@PreAuthorize("hasRole('SITE_OWNER')")
@RequiredArgsConstructor
public class SiteOwnerGatewayController {

    private final GatewayService gatewayService;
    private final UserRepository userRepo;
    private final BranchGatewaySettingRepository settingRepo;
    private final GatewayRequestRepository requestRepo;

    @GetMapping("/requests")
    public ResponseEntity<ApiResponse<Object>> requests(
            @RequestParam(defaultValue = "PENDING") String status) {
        var list = requestRepo.findByStatusOrderByRequestedAtAsc(status.trim().toUpperCase())
                .stream().map(gatewayService::requestRow).toList();
        return ResponseEntity.ok(ApiResponse.ok(list));
    }

    @PostMapping("/requests/{id}/approve")
    public ResponseEntity<ApiResponse<Map<String, Object>>> approve(
            @AuthenticationPrincipal User owner,
            @PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.approveRequest(owner, id),
                "Gateway request approved — the branch's gateways are now live."));
    }

    @PostMapping("/requests/{id}/reject")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reject(
            @AuthenticationPrincipal User owner,
            @PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.rejectRequest(owner, id),
                "Gateway request rejected — the branch keeps its current gateways."));
    }

    @GetMapping("/branches")
    public ResponseEntity<ApiResponse<Object>> branches() {
        var rows = userRepo.findAllByRole(UserRole.SUPER_ADMIN).stream().map(sa -> {
            var setting = settingRepo.findBySuperAdminId(sa.getId()).orElse(null);
            var row = new LinkedHashMap<String, Object>();
            row.put("superAdminId", sa.getId().toString());
            row.put("superAdminEmail", sa.getEmail());
            row.put("status", sa.getStatus() == null ? null : sa.getStatus().name());
            // v263: heal a stored gateway that is no longer allowed (the
            // removed gateway) to the platform default for display, the
            // same heal activeFor() applies for deposits.
            String gh = setting == null ? gatewayService.platformDefaultGh() : setting.getGhGateway();
            if (!GatewayService.ALLOWED_GH.contains(gh)) gh = gatewayService.platformDefaultGh();
            String ng = setting == null ? gatewayService.platformDefaultNg() : setting.getNgGateway();
            if (!GatewayService.ALLOWED_NG.contains(ng)) ng = gatewayService.platformDefaultNg();
            row.put("ghGateway", gh);
            row.put("ngGateway", ng);
            row.put("isBranchDefault", setting == null);
            return row;
        }).toList();
        return ResponseEntity.ok(ApiResponse.ok(rows));
    }

    @PutMapping("/branches/{saId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setBranch(
            @AuthenticationPrincipal User owner,
            @PathVariable UUID saId,
            @RequestBody Map<String, String> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                gatewayService.setDirect(owner, saId, req.get("ghGateway"), req.get("ngGateway")),
                "Branch gateways set. Any pending request for this branch was superseded."));
    }

    /** Current platform default gateways (the fallback for branches with no explicit setting). */
    @GetMapping("/platform-default")
    public ResponseEntity<ApiResponse<Map<String, Object>>> platformDefault() {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.platformDefault()));
    }

    /**
     * Site owner sets the platform default gateways (v216).
     * Body: {"ghGateway": "AKWAPAY", "ngGateway": "GMP"} — either may be
     * omitted (leave as-is). Branches with no explicit setting pick the
     * new default up immediately; branches with their own setting are
     * untouched, and an SA can still override their own branch.
     */
    @PutMapping("/platform-default")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setPlatformDefault(
            @AuthenticationPrincipal User owner,
            @RequestBody Map<String, String> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                gatewayService.setPlatformDefault(owner, req.get("ghGateway"), req.get("ngGateway")),
                "Platform default gateways set. Branches without their own setting now use them."));
    }

    @GetMapping("/platform-keys")
    public ResponseEntity<ApiResponse<Map<String, Object>>> platformKeys() {
        var out = new LinkedHashMap<String, Object>();
        out.put("duoSendKeys", gatewayService.platformDuoSendKeyStatus());
        out.put("veloraKeys", gatewayService.platformVeloraKeyStatus());
        out.put("megaPayKeys", gatewayService.platformMegaPayKeyStatus());
        out.put("kevPayKeys", gatewayService.platformKevPayKeyStatus());
        out.put("zentPayKeys", gatewayService.platformZentPayKeyStatus());
        out.put("instantPayKeys", gatewayService.platformInstantPayKeyStatus());
        out.put("oneWalletKeys", gatewayService.platformOneWalletKeyStatus());
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    /**
     * Site-owner write of the PLATFORM (general) DuoSend secret key +
     * webhook secret. Body: {"secretKey": "sk_live_...", "webhookSecret":
     * "..."} to set, or {"clear": true} to remove them and go back to the
     * env keys. These are the keys used when a branch has NOT set its own
     * — the general keys for the whole platform, set from the app with no
     * server access needed.
     */
    @PutMapping("/platform-keys/duosend")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setPlatformDuoSendKey(
            @AuthenticationPrincipal User owner,
            @RequestBody Map<String, Object> req) {
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        String secretKey = req.get("secretKey") == null ? null : String.valueOf(req.get("secretKey"));
        String webhookSecret = req.get("webhookSecret") == null ? null : String.valueOf(req.get("webhookSecret"));
        return ResponseEntity.ok(ApiResponse.ok(
                gatewayService.setPlatformDuoSendKey(owner, secretKey, webhookSecret, clear),
                clear ? "Platform DuoSend keys removed — deposits now use the env keys."
                        : "Platform DuoSend keys saved."));
    }

    /**
     * Decrypted platform DuoSend keys for the eye toggle in the owner
     * panel. Site-owner only, audit-logged in the service.
     */
    @GetMapping("/platform-keys/duosend/reveal")
    public ResponseEntity<ApiResponse<Map<String, Object>>> revealPlatformDuoSendKeys(
            @AuthenticationPrincipal User owner) {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.revealPlatformDuoSendKeys(owner)));
    }

    /**
     * Site-owner write of the PLATFORM (general) Velora secret +
     * approved domain. Body: {"secretKey": "...", "domain":
     * "www.7upsport.com"} to set, or {"clear": true} to remove them and
     * go back to the env credentials. These are the credentials used
     * when a branch has NOT set its own — the general credentials for
     * the whole platform, set from the app with no server access needed.
     */
    @PutMapping("/platform-keys/velora")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setPlatformVeloraKey(
            @AuthenticationPrincipal User owner,
            @RequestBody Map<String, Object> req) {
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        String secretKey = req.get("secretKey") == null ? null : String.valueOf(req.get("secretKey"));
        String domain = req.get("domain") == null ? null : String.valueOf(req.get("domain"));
        return ResponseEntity.ok(ApiResponse.ok(
                gatewayService.setPlatformVeloraKey(owner, secretKey, domain, clear),
                clear ? "Platform Velora credentials removed — deposits now use the env credentials."
                        : "Platform Velora credentials saved."));
    }

    /**
     * Decrypted platform Velora secret for the eye toggle in the owner
     * panel. Site-owner only, audit-logged in the service.
     */
    @GetMapping("/platform-keys/velora/reveal")
    public ResponseEntity<ApiResponse<Map<String, Object>>> revealPlatformVeloraKeys(
            @AuthenticationPrincipal User owner) {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.revealPlatformVeloraKeys(owner)));
    }

    /**
     * Site-owner write of the PLATFORM (general) MegaPay secret.
     * Body: {"secretKey": "mp_live_sk_..."} to set, or {"clear": true}
     * to remove it and go back to the env secret. This is the secret
     * used when a branch has NOT set its own — the general secret for
     * the whole platform, set from the app with no server access needed.
     */
    @PutMapping("/platform-keys/megapay")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setPlatformMegaPayKey(
            @AuthenticationPrincipal User owner,
            @RequestBody Map<String, Object> req) {
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        String secretKey = req.get("secretKey") == null ? null : String.valueOf(req.get("secretKey"));
        return ResponseEntity.ok(ApiResponse.ok(
                gatewayService.setPlatformMegaPayKey(owner, secretKey, clear),
                clear ? "Platform MegaPay secret removed — deposits now use the env secret."
                        : "Platform MegaPay secret saved."));
    }

    /**
     * Decrypted platform MegaPay secret for the eye toggle in the owner
     * panel. Site-owner only, audit-logged in the service.
     */
    @GetMapping("/platform-keys/megapay/reveal")
    public ResponseEntity<ApiResponse<Map<String, Object>>> revealPlatformMegaPayKeys(
            @AuthenticationPrincipal User owner) {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.revealPlatformMegaPayKeys(owner)));
    }

    /**
     * Site-owner write of the PLATFORM kevPay bundle (v289): secret
     * key (required) + webhook signing secret (whsec_) + API URL. Blank fields
     * keep the saved value; clear=true removes the row.
     */
    @PutMapping({"/platform-keys/kevpay", "/platform-keys/kevPay"}) // v290: camelCase alias for cached v289 bundles
    public ResponseEntity<ApiResponse<Map<String, Object>>> setPlatformKevPayKey(
            @AuthenticationPrincipal User owner,
            @RequestBody Map<String, Object> req) {
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        java.util.function.Function<String, String> str = k ->
                req.get(k) == null ? null : req.get(k).toString();
        return ResponseEntity.ok(ApiResponse.ok(
                gatewayService.setPlatformKevPayKey(owner, str.apply("secretKey"),
                        str.apply("webhookSecret"), str.apply("apiUrl"), clear),
                clear ? "Platform kevPay credentials removed."
                        : "Platform kevPay credentials saved."));
    }

    /**
     * Site-owner write of the PLATFORM ZentPay bundle (v284): secret
     * key (required) + webhook signing secret. Blank fields keep
     * the saved value; clear=true removes the row.
     */
    @PutMapping("/platform-keys/zentpay")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setPlatformZentPayKey(
            @AuthenticationPrincipal User owner,
            @RequestBody Map<String, Object> req) {
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        java.util.function.Function<String, String> str = k ->
                req.get(k) == null ? null : req.get(k).toString();
        return ResponseEntity.ok(ApiResponse.ok(
                gatewayService.setPlatformZentPayKey(owner, str.apply("secretKey"),
                        str.apply("webhookSecret"), clear),
                clear ? "Platform ZentPay credentials removed."
                        : "Platform ZentPay credentials saved."));
    }

    /**
     * Site-owner write of the PLATFORM InstantPay key (v296, no webhook secret): ip_
     * key (required) + webhook signing secret. Blank fields keep
     * the saved value; clear=true removes the row.
     */
    @PutMapping("/platform-keys/instantpay")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setPlatformInstantPayKey(
            @AuthenticationPrincipal User owner,
            @RequestBody Map<String, Object> req) {
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        java.util.function.Function<String, String> str = k ->
                req.get(k) == null ? null : req.get(k).toString();
        return ResponseEntity.ok(ApiResponse.ok(
                gatewayService.setPlatformInstantPayKey(owner, str.apply("secretKey"),
                        str.apply("webhookSecret"), clear),
                clear ? "Platform InstantPay credentials removed."
                        : "Platform InstantPay credentials saved."));
    }

    /**
     * Site-owner write of the PLATFORM One Wallet secret (v279):
     * ok_test_.../ok_live_.... clear=true removes the row.
     */
    @PutMapping("/platform-keys/onewallet")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setPlatformOneWalletKey(
            @AuthenticationPrincipal User owner,
            @RequestBody Map<String, Object> req) {
        boolean clear = Boolean.TRUE.equals(req.get("clear"));
        String secretKey = req.get("secretKey") == null ? null : String.valueOf(req.get("secretKey"));
        return ResponseEntity.ok(ApiResponse.ok(
                gatewayService.setPlatformOneWalletKey(owner, secretKey, clear),
                clear ? "Platform One Wallet key removed."
                        : "Platform One Wallet key saved."));
    }

}
