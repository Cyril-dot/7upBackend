package com.speedbet.api.payment.payaza;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.Map;

/**
 * SA Payout tab endpoints (v276): SUPER_ADMIN only, matching the
 * other SA tabs. The tab itself only appears when Payaza is the
 * selected Ghana gateway and set up; these endpoints enforce the
 * same gate server-side on preview/execute.
 */
@RestController
@RequestMapping("/api/super-admin/payaza/payout")
@PreAuthorize("hasRole('SUPER_ADMIN')")
@RequiredArgsConstructor
public class PayazaPayoutController {

    private final PayazaPayoutService payoutService;

    @GetMapping("/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User actor) {
        return ResponseEntity.ok(ApiResponse.ok(payoutService.tabState(actor)));
    }

    @PostMapping("/preview")
    public ResponseEntity<ApiResponse<Map<String, Object>>> preview(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(payoutService.preview(actor,
                req.get("phone") == null ? null : req.get("phone").toString(),
                req.get("network") == null ? null : req.get("network").toString())));
    }

    @PostMapping("/execute")
    public ResponseEntity<ApiResponse<Map<String, Object>>> execute(
            @AuthenticationPrincipal User actor,
            @RequestBody Map<String, Object> req) {
        BigDecimal amount;
        try {
            amount = new BigDecimal(req.get("amount") == null ? "" : req.get("amount").toString());
        } catch (Exception e) {
            throw ApiException.badRequest("Enter a valid amount.");
        }
        var out = payoutService.execute(actor, amount,
                req.get("phone") == null ? null : req.get("phone").toString(),
                req.get("network") == null ? null : req.get("network").toString());
        return ResponseEntity.ok(ApiResponse.ok(out, String.valueOf(out.get("message"))));
    }
}
