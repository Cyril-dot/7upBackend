package com.speedbet.api.support;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * v251: super-admin customer-support endpoints.
 *
 * URL guard in SecurityConfig (/api/super-admin/** requires SUPER_ADMIN)
 * plus the class-level @PreAuthorize below. Every thread operation is
 * scoped to the calling SA's own branch — a thread from another SA
 * answers 404, never 403, so branch membership is not leaked.
 */
@Slf4j
@RestController
@RequestMapping("/api/super-admin/support")
@PreAuthorize("hasRole('SUPER_ADMIN')")
@RequiredArgsConstructor
public class SuperAdminSupportController {

    private final SupportTelegramService supportService;

    /** GET /api/super-admin/support/telegram — this SA's bot settings. */
    @GetMapping("/telegram")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getSettings(
            @AuthenticationPrincipal User user) {
        return ResponseEntity.ok(ApiResponse.ok(supportService.settingRow(user.getId())));
    }

    /** PUT /api/super-admin/support/telegram — connect/reconnect the bot. */
    @PutMapping("/telegram")
    public ResponseEntity<ApiResponse<Map<String, Object>>> connect(
            @RequestBody Map<String, Object> body,
            @AuthenticationPrincipal User user) {
        String botToken = body.get("botToken") == null ? null : body.get("botToken").toString();
        Long supportChatId = parseChatId(body.get("supportChatId"));
        return ResponseEntity.ok(ApiResponse.ok(
                supportService.connect(user.getId(), botToken, supportChatId)));
    }

    /** POST /api/super-admin/support/telegram/test — one test message to the support chat. */
    @PostMapping("/telegram/test")
    public ResponseEntity<ApiResponse<Map<String, Object>>> test(
            @AuthenticationPrincipal User user) {
        supportService.sendTest(user.getId());
        return ResponseEntity.ok(ApiResponse.ok(Map.of("ok", true)));
    }

    /** DELETE /api/super-admin/support/telegram — remove the bot (and its webhook). */
    @DeleteMapping("/telegram")
    public ResponseEntity<ApiResponse<Map<String, Object>>> disconnect(
            @AuthenticationPrincipal User user) {
        supportService.disconnect(user.getId());
        return ResponseEntity.ok(ApiResponse.ok(Map.of("ok", true)));
    }

    /** GET /api/super-admin/support/threads — this SA's threads, newest first. */
    @GetMapping("/threads")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> threads(
            @AuthenticationPrincipal User user) {
        return ResponseEntity.ok(ApiResponse.ok(supportService.listThreadsForSa(user.getId())));
    }

    /** GET /api/super-admin/support/threads/{id} — thread + messages; marks the SA unread flag read. */
    @GetMapping("/threads/{id}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> thread(
            @PathVariable UUID id,
            @AuthenticationPrincipal User user) {
        return ResponseEntity.ok(ApiResponse.ok(supportService.threadDetailForSa(user.getId(), id)));
    }

    /** POST /api/super-admin/support/threads/{id}/reply — reply in-app AND to the player's Telegram. */
    @PostMapping("/threads/{id}/reply")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reply(
            @PathVariable UUID id,
            @RequestBody Map<String, Object> body,
            @AuthenticationPrincipal User user) {
        String message = body.get("message") == null ? null : body.get("message").toString();
        return ResponseEntity.ok(ApiResponse.ok(
                supportService.replyToThread(user.getId(), id, message)));
    }

    /** POST /api/super-admin/support/threads/{id}/close — status CLOSED. */
    @PostMapping("/threads/{id}/close")
    public ResponseEntity<ApiResponse<Map<String, Object>>> close(
            @PathVariable UUID id,
            @AuthenticationPrincipal User user) {
        supportService.closeThread(user.getId(), id);
        return ResponseEntity.ok(ApiResponse.ok(Map.of("ok", true)));
    }

    /** supportChatId may arrive as a JSON number or a string — accept both. */
    private static Long parseChatId(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(raw.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
