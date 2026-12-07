package com.speedbet.api.support;

import com.speedbet.api.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/**
 * v251: inbound Telegram webhook — public (Telegram's servers have no JWT).
 *
 * Covered by the POST /api/webhooks/** permitAll rule in SecurityConfig;
 * identity is proven inside the service by the per-SA secret_token sent
 * as the X-Telegram-Bot-Api-Secret-Token header. This controller ALWAYS
 * answers 200 — even for a bad secret or a malformed update — so Telegram
 * stops retrying; the service logs and ignores anything it cannot trust.
 */
@Slf4j
@RestController
@RequestMapping("/api/webhooks/telegram")
@RequiredArgsConstructor
public class TelegramWebhookController {

    private final SupportTelegramService supportService;

    /** POST /api/webhooks/telegram/{superAdminId} — one Telegram Update. */
    @PostMapping("/{superAdminId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> webhook(
            @PathVariable UUID superAdminId,
            @RequestHeader(value = "X-Telegram-Bot-Api-Secret-Token", required = false) String secretToken,
            @RequestBody(required = false) Map<String, Object> update) {
        supportService.handleUpdate(superAdminId, secretToken, update);
        return ResponseEntity.ok(ApiResponse.ok(Map.of("ok", true)));
    }
}
