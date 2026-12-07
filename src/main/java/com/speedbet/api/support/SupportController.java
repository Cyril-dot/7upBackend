package com.speedbet.api.support;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * v251: player customer-support endpoints (any authenticated USER).
 *
 * The player talks to their own super admin's Telegram bot. When that SA
 * has no bot configured, status reports configured=false and creating a
 * message answers 409 — the app then falls back to the support email.
 */
@Slf4j
@RestController
@RequestMapping("/api/support")
@RequiredArgsConstructor
public class SupportController {

    private final SupportTelegramService supportService;

    /** GET /api/support/status — bot link for this player's SA, or the email fallback. */
    @GetMapping("/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user) {
        return ResponseEntity.ok(ApiResponse.ok(supportService.statusForUser(user)));
    }

    /** GET /api/support/threads — the player's threads, newest first. */
    @GetMapping("/threads")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> threads(
            @AuthenticationPrincipal User user) {
        return ResponseEntity.ok(ApiResponse.ok(supportService.listThreadsForUser(user)));
    }

    /** GET /api/support/threads/{id} — thread + messages; marks the player's unread flag read. */
    @GetMapping("/threads/{id}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> thread(
            @PathVariable UUID id,
            @AuthenticationPrincipal User user) {
        return ResponseEntity.ok(ApiResponse.ok(supportService.threadDetailForUser(user, id)));
    }

    /** POST /api/support/threads — message on the open thread, or a new thread. 409 when no bot. */
    @PostMapping("/threads")
    public ResponseEntity<ApiResponse<Map<String, Object>>> create(
            @RequestBody Map<String, Object> body,
            @AuthenticationPrincipal User user) {
        String message = body.get("message") == null ? null : body.get("message").toString();
        String imageUrl = body.get("imageUrl") == null ? null : body.get("imageUrl").toString();
        return ResponseEntity.ok(ApiResponse.ok(
                supportService.createPlayerMessage(user, message, imageUrl)));
    }

    /** POST /api/support/threads/{id}/messages — append; reopens a CLOSED thread. */
    @PostMapping("/threads/{id}/messages")
    public ResponseEntity<ApiResponse<Map<String, Object>>> send(
            @PathVariable UUID id,
            @RequestBody Map<String, Object> body,
            @AuthenticationPrincipal User user) {
        String message = body.get("message") == null ? null : body.get("message").toString();
        String imageUrl = body.get("imageUrl") == null ? null : body.get("imageUrl").toString();
        return ResponseEntity.ok(ApiResponse.ok(
                supportService.sendToThread(user, id, message, imageUrl)));
    }
}
