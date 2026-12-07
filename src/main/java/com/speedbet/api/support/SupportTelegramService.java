package com.speedbet.api.support;

import com.speedbet.api.audit.AuditService;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.gateway.GatewaySecretCrypto;
import com.speedbet.api.referral.ReferralLinkRepository;
import com.speedbet.api.support.TelegramApiClient.TelegramApiException;
import com.speedbet.api.user.HierarchyService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRepository;
import com.speedbet.api.user.UserRole;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * v251: per-super-admin Telegram customer support.
 *
 * Owns the settings (bot token encrypted with GatewaySecretCrypto, key =
 * GATEWAY_KEY_SECRET), the threads/messages, the player→SA relay, the
 * SA→player reply delivery, the inbound Telegram webhook handling and the
 * player rate limit (1 per 5s, 20 per hour — SA replies and the webhook
 * are never rate-limited).
 *
 * Safety: the bot never accepts commands that change money; no balances,
 * passwords or other users' data ever go into a Telegram message; bot
 * tokens are never logged (last-4 hint only) and never appear in any
 * exception message. A failed Telegram relay never fails the in-app
 * message — the app thread is the source of truth.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SupportTelegramService {

    public static final String SUPPORT_EMAIL = "support@7upbet.com";
    public static final String WEBHOOK_BASE_URL = "https://sevenupbackend-v59c.onrender.com";
    public static final String TEST_MESSAGE =
            "7UP Support test — your Telegram bot is connected. Replies from here go to your players in the app.";

    private static final String RATE_LIMIT_MESSAGE =
            "You're sending messages too fast — please wait a moment and try again.";
    private static final String NO_BOT_MESSAGE = "No support bot is configured for your account yet.";

    @Value("${GATEWAY_KEY_SECRET:}")
    private String gatewayKeySecret;

    private final SupportTelegramSettingRepository settingRepo;
    private final SupportThreadRepository threadRepo;
    private final SupportMessageRepository messageRepo;
    private final UserRepository userRepo;
    private final ReferralLinkRepository linkRepo;
    private final HierarchyService hierarchy;
    private final AuditService auditService;
    private final TelegramApiClient telegram;

    // ─── SA resolution ─────────────────────────────────────────────────

    /**
     * The super admin owning this user's branch. Direct creator first
     * (a SUPER_ADMIN creator IS the SA; an ADMIN creator resolves up),
     * then the referral-link owner. Empty when the user belongs to no
     * branch (owner-direct users, admins, SAs themselves).
     */
    public Optional<UUID> resolveSuperAdminForUser(User user) {
        if (user == null) return Optional.empty();
        if (user.getRole() == UserRole.SUPER_ADMIN) return Optional.of(user.getId());
        if (user.getCreatedByAdminId() != null) {
            var creator = userRepo.findById(user.getCreatedByAdminId()).orElse(null);
            if (creator != null) {
                if (creator.getRole() == UserRole.SUPER_ADMIN) return Optional.of(creator.getId());
                if (creator.getRole() == UserRole.ADMIN) {
                    var sa = hierarchy.superAdminOfAdmin(creator.getId());
                    if (sa.isPresent()) return sa;
                }
            }
        }
        if (user.getReferredViaLinkId() != null) {
            var link = linkRepo.findById(user.getReferredViaLinkId()).orElse(null);
            if (link != null) {
                var sa = hierarchy.superAdminOfAdmin(link.getAdminId());
                if (sa.isPresent()) return sa;
            }
        }
        return Optional.empty();
    }

    // ─── Settings (SA) ─────────────────────────────────────────────────

    public String webhookUrl(UUID superAdminId) {
        return WEBHOOK_BASE_URL + "/api/webhooks/telegram/" + superAdminId;
    }

    /** GET shape for the SA settings panel. configured=false when no row / disabled. */
    @Transactional(readOnly = true)
    public Map<String, Object> settingRow(UUID superAdminId) {
        var row = new LinkedHashMap<String, Object>();
        var setting = settingRepo.findBySuperAdminId(superAdminId).orElse(null);
        if (setting == null || !setting.isEnabled()) {
            row.put("configured", false);
            row.put("botUsername", null);
            row.put("botName", null);
            row.put("botTokenLast4", null);
            row.put("supportChatId", null);
            row.put("webhookSet", false);
            row.put("webhookUrl", webhookUrl(superAdminId));
            return row;
        }
        row.put("configured", true);
        row.put("botUsername", setting.getBotUsername());
        row.put("botName", setting.getBotName());
        row.put("botTokenLast4", last4(decryptTokenOrThrow(setting)));
        row.put("supportChatId", setting.getSupportChatId());
        row.put("webhookSet", setting.isWebhookSet());
        row.put("webhookUrl", webhookUrl(superAdminId));
        return row;
    }

    /**
     * PUT: validate the token with getMe, resolve the support chat, set the
     * webhook, then store everything encrypted. 400 when the token is bad
     * or when no /start chat can be found and none was supplied.
     */
    @Transactional
    public Map<String, Object> connect(UUID superAdminId, String botToken, Long supportChatId) {
        if (botToken == null || botToken.isBlank()) {
            throw ApiException.badRequest("Paste your bot token from BotFather first.");
        }
        var token = botToken.trim();
        TelegramApiClient.BotInfo bot;
        try {
            bot = telegram.getMe(token);
        } catch (TelegramApiException e) {
            throw ApiException.badRequest("That bot token did not work — check it in BotFather and try again");
        }

        Long chatId = supportChatId;
        if (chatId == null) {
            chatId = findStartChatId(token, bot.username());
            if (chatId == null) {
                throw ApiException.badRequest(
                        "Open t.me/" + bot.username() + " and tap Start first, then tap Connect again");
            }
        }

        var secret = UUID.randomUUID().toString().replace("-", "");
        try {
            telegram.setWebhook(token, webhookUrl(superAdminId), secret);
        } catch (TelegramApiException e) {
            throw ApiException.badRequest("Could not set the Telegram webhook — check the bot token and try again");
        }

        var setting = settingRepo.findBySuperAdminId(superAdminId)
                .orElseGet(() -> SupportTelegramSetting.builder().superAdminId(superAdminId).build());
        setting.setBotTokenEncrypted(encryptToken(token));
        setting.setBotUsername(bot.username());
        setting.setBotName(bot.firstName());
        setting.setSupportChatId(chatId);
        setting.setWebhookSecret(secret);
        setting.setWebhookSet(true);
        setting.setEnabled(true);
        var saved = settingRepo.save(setting);

        auditService.log(superAdminId, "SET_SUPPORT_TELEGRAM", "support_telegram_settings",
                saved.getId(), null,
                Map.of("botUsername", bot.username(), "supportChatId", chatId, "webhookSet", true),
                null);
        log.info("Support Telegram connected for SA {} bot @{} (last4 {})",
                superAdminId, bot.username(), last4(token));
        return settingRow(superAdminId);
    }

    /** POST test: one message to the SA's support chat. 400 when not configured. */
    @Transactional(readOnly = true)
    public void sendTest(UUID superAdminId) {
        var setting = requireConfiguredSetting(superAdminId);
        if (setting.getSupportChatId() == null) {
            throw ApiException.badRequest("Connect your Telegram bot first.");
        }
        var token = decryptTokenOrThrow(setting);
        try {
            telegram.sendMessage(token, setting.getSupportChatId(), TEST_MESSAGE);
        } catch (TelegramApiException e) {
            throw ApiException.badRequest("Telegram send failed: " + e.getMessage());
        }
    }

    /** DELETE: drop the webhook on Telegram, then remove the setting. */
    @Transactional
    public void disconnect(UUID superAdminId) {
        var setting = settingRepo.findBySuperAdminId(superAdminId).orElse(null);
        if (setting == null) return;
        try {
            telegram.deleteWebhook(decryptTokenOrThrow(setting));
        } catch (Exception e) {
            // Best-effort: the row is still removed even if Telegram is unreachable.
            log.warn("Support Telegram deleteWebhook failed for SA {}", superAdminId);
        }
        settingRepo.delete(setting);
        auditService.log(superAdminId, "DELETE_SUPPORT_TELEGRAM", "support_telegram_settings",
                setting.getId(), null, Map.of("configured", false), null);
        log.info("Support Telegram disconnected for SA {}", superAdminId);
    }

    // ─── Player endpoints ──────────────────────────────────────────────

    /** GET /api/support/status — what the player sees (bot link or fallback). */
    @Transactional(readOnly = true)
    public Map<String, Object> statusForUser(User user) {
        var row = new LinkedHashMap<String, Object>();
        row.put("supportEmail", SUPPORT_EMAIL);
        var saId = resolveSuperAdminForUser(user).orElse(null);
        var setting = saId == null ? null : settingRepo.findBySuperAdminId(saId).orElse(null);
        if (setting == null || !setting.isEnabled() || setting.getBotUsername() == null) {
            row.put("configured", false);
            row.put("botUsername", null);
            row.put("botName", null);
            row.put("deepLink", null);
            return row;
        }
        row.put("configured", true);
        row.put("botUsername", setting.getBotUsername());
        row.put("botName", setting.getBotName());
        row.put("deepLink", "https://t.me/" + setting.getBotUsername() + "?start=u_" + user.getId());
        return row;
    }

    /** GET /api/support/threads — the player's threads, newest first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> listThreadsForUser(User user) {
        var out = new ArrayList<Map<String, Object>>();
        for (var thread : threadRepo.findByUserIdOrderByUpdatedAtDesc(user.getId())) {
            out.add(playerThreadRow(thread));
        }
        return out;
    }

    /** GET /api/support/threads/{id} — thread + messages; clears the player's unread flag. */
    @Transactional
    public Map<String, Object> threadDetailForUser(User user, UUID threadId) {
        var thread = threadRepo.findByIdAndUserId(threadId, user.getId())
                .orElseThrow(() -> ApiException.notFound("Support thread not found."));
        if (thread.isPlayerUnread()) {
            thread.setPlayerUnread(false);
            threadRepo.save(thread);
        }
        return detailRow(thread, threadRow(thread));
    }

    /** POST /api/support/threads — new message on the open thread, or a new thread. 409 when no bot. */
    @Transactional
    public Map<String, Object> createPlayerMessage(User user, String message, String imageUrl) {
        var body = requireMessageBody(message, imageUrl);
        checkRateLimit(user);
        var saId = resolveSuperAdminForUser(user)
                .orElseThrow(() -> new ApiException(NO_BOT_MESSAGE, HttpStatus.CONFLICT));
        var setting = settingRepo.findBySuperAdminId(saId).orElse(null);
        if (setting == null || !setting.isEnabled()) {
            throw new ApiException(NO_BOT_MESSAGE, HttpStatus.CONFLICT);
        }
        var thread = threadRepo
                .findFirstByUserIdAndStatusOrderByUpdatedAtDesc(user.getId(), SupportThread.STATUS_OPEN)
                .orElseGet(() -> threadRepo.save(SupportThread.builder()
                        .userId(user.getId()).superAdminId(saId).build()));
        var saved = appendPlayerMessage(thread, body, imageUrl);
        relayToSupportChat(setting, user, thread, saved);
        return Map.of("threadId", thread.getId().toString(), "messageId", saved.getId().toString());
    }

    /** POST /api/support/threads/{id}/messages — append; reopens a CLOSED thread. */
    @Transactional
    public Map<String, Object> sendToThread(User user, UUID threadId, String message, String imageUrl) {
        var body = requireMessageBody(message, imageUrl);
        checkRateLimit(user);
        var thread = threadRepo.findByIdAndUserId(threadId, user.getId())
                .orElseThrow(() -> ApiException.notFound("Support thread not found."));
        var setting = settingRepo.findBySuperAdminId(thread.getSuperAdminId()).orElse(null);
        if (setting == null || !setting.isEnabled()) {
            throw new ApiException(NO_BOT_MESSAGE, HttpStatus.CONFLICT);
        }
        if (SupportThread.STATUS_CLOSED.equals(thread.getStatus())) {
            thread.setStatus(SupportThread.STATUS_OPEN);
        }
        var saved = appendPlayerMessage(thread, body, imageUrl);
        relayToSupportChat(setting, user, thread, saved);
        return Map.of("messageId", saved.getId().toString());
    }

    // ─── SA thread endpoints ───────────────────────────────────────────

    /** GET /api/super-admin/support/threads — this SA's threads, newest first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> listThreadsForSa(UUID superAdminId) {
        var out = new ArrayList<Map<String, Object>>();
        for (var thread : threadRepo.findBySuperAdminIdOrderByUpdatedAtDesc(superAdminId)) {
            out.add(saThreadRow(thread));
        }
        return out;
    }

    /** GET /api/super-admin/support/threads/{id} — thread + messages; clears the SA unread flag. */
    @Transactional
    public Map<String, Object> threadDetailForSa(UUID superAdminId, UUID threadId) {
        var thread = threadRepo.findByIdAndSuperAdminId(threadId, superAdminId)
                .orElseThrow(() -> ApiException.notFound("Support thread not found."));
        if (thread.isSaUnread()) {
            thread.setSaUnread(false);
            threadRepo.save(thread);
        }
        return detailRow(thread, saThreadRow(thread));
    }

    /** POST .../reply — SUPPORT message in-app AND to the player's linked Telegram chat. */
    @Transactional
    public Map<String, Object> replyToThread(UUID superAdminId, UUID threadId, String message) {
        if (message == null || message.isBlank()) {
            throw ApiException.badRequest("Write a reply first.");
        }
        var thread = threadRepo.findByIdAndSuperAdminId(threadId, superAdminId)
                .orElseThrow(() -> ApiException.notFound("Support thread not found."));
        if (SupportThread.STATUS_CLOSED.equals(thread.getStatus())) {
            thread.setStatus(SupportThread.STATUS_OPEN);
        }
        thread.setPlayerUnread(true);
        threadRepo.save(thread);
        var saved = messageRepo.save(SupportMessage.builder()
                .threadId(thread.getId())
                .sender(SupportMessage.SENDER_SUPPORT)
                .body(message.trim())
                .build());
        deliverReplyToTelegram(thread, saved);
        return Map.of("messageId", saved.getId().toString());
    }

    /** POST .../close — status CLOSED. */
    @Transactional
    public void closeThread(UUID superAdminId, UUID threadId) {
        var thread = threadRepo.findByIdAndSuperAdminId(threadId, superAdminId)
                .orElseThrow(() -> ApiException.notFound("Support thread not found."));
        thread.setStatus(SupportThread.STATUS_CLOSED);
        threadRepo.save(thread);
    }

    // ─── Webhook (Telegram → us) ───────────────────────────────────────

    /**
     * Handles one Telegram Update for one SA. Never throws — the controller
     * always answers 200 so Telegram stops retrying. A secret mismatch is
     * logged and the update ignored.
     */
    @Transactional
    public void handleUpdate(UUID superAdminId, String secretHeader, Map<String, Object> update) {
        try {
            handleUpdateInner(superAdminId, secretHeader, update);
        } catch (Exception e) {
            log.error("Support Telegram webhook failed for SA {}", superAdminId, e);
        }
    }

    private void handleUpdateInner(UUID superAdminId, String secretHeader, Map<String, Object> update) {
        var setting = settingRepo.findBySuperAdminId(superAdminId).orElse(null);
        if (setting == null || !setting.isEnabled() || !secretMatches(setting.getWebhookSecret(), secretHeader)) {
            log.warn("Support Telegram webhook ignored for SA {}: unknown bot or secret mismatch", superAdminId);
            return;
        }
        if (update == null) return;
        Object messageObj = update.get("message");
        if (!(messageObj instanceof Map<?, ?> message)) return; // non-message updates ignored
        Map<?, ?> chat = asMap(message.get("chat"));
        Map<?, ?> from = asMap(message.get("from"));
        if (chat == null || from == null) return;
        Object chatIdObj = chat.get("id");
        Object fromIdObj = from.get("id");
        if (!(chatIdObj instanceof Number) || !(fromIdObj instanceof Number)) return;
        long chatId = ((Number) chatIdObj).longValue();
        long fromId = ((Number) fromIdObj).longValue();
        Object firstNameObj = from.get("first_name");
        String firstName = firstNameObj == null ? null : firstNameObj.toString();
        Object textObj = message.get("text");
        if (textObj == null) return; // photos / stickers / voice: plain text only
        String text = textObj.toString();

        // The SA's own messages to the bot are NOT player messages.
        if (setting.getSupportChatId() != null && chatId == setting.getSupportChatId()) return;

        var token = decryptTokenLenient(setting);
        if (token == null) {
            log.warn("Support Telegram webhook for SA {}: stored bot token unreadable, update ignored", superAdminId);
            return;
        }

        if (text.startsWith("/start")) {
            handleStart(superAdminId, setting, token, chatId, fromId, firstName, text);
            return;
        }
        if (text.startsWith("/")) return; // any other command is ignored

        var thread = threadRepo.findByTelegramChatId(chatId).orElse(null);
        if (thread == null) {
            // Unlinked player: keep the thread, say nothing about other users.
            thread = threadRepo.save(SupportThread.builder()
                    .superAdminId(superAdminId)
                    .telegramChatId(chatId)
                    .telegramUserId(fromId)
                    .telegramFirstName(firstName)
                    .telegramLinked(false)
                    .saUnread(true)
                    .build());
            messageRepo.save(SupportMessage.builder()
                    .threadId(thread.getId())
                    .sender(SupportMessage.SENDER_PLAYER)
                    .body(text)
                    .build());
            sendBestEffort(token, chatId,
                    "Thanks — your message reached 7UP Support. To link your app account, open Support in the app and tap Chat on Telegram.");
            return;
        }
        appendPlayerMessage(thread, text, null);
    }

    private void handleStart(UUID superAdminId, SupportTelegramSetting setting, String token,
                             long chatId, long fromId, String firstName, String text) {
        String payload = text.length() > 6 ? text.substring(6).trim() : "";
        if (payload.startsWith("u_")) {
            UUID userId = parseUuid(payload.substring(2));
            var user = userId == null ? null : userRepo.findById(userId).orElse(null);
            if (user == null) {
                sendBestEffort(token, chatId,
                        "Hi! To link your 7UP account, open Support in the 7UP app and tap Chat on Telegram.");
                return;
            }
            var thread = threadRepo
                    .findFirstByUserIdAndStatusOrderByUpdatedAtDesc(user.getId(), SupportThread.STATUS_OPEN)
                    .orElseGet(() -> threadRepo.save(SupportThread.builder()
                            .userId(user.getId()).superAdminId(superAdminId).build()));
            linkThreadToChat(thread, chatId, fromId, firstName);
            sendBestEffort(token, chatId,
                    "You're connected to 7UP Support. Type your message and a support agent will reply here and in the app.");
            return;
        }
        if (payload.startsWith("t_")) {
            UUID threadId = parseUuid(payload.substring(2));
            var thread = threadId == null ? null
                    : threadRepo.findByIdAndSuperAdminId(threadId, superAdminId).orElse(null);
            if (thread == null) {
                sendBestEffort(token, chatId,
                        "Hi! To link your 7UP account, open Support in the 7UP app and tap Chat on Telegram.");
                return;
            }
            linkThreadToChat(thread, chatId, fromId, firstName);
            sendBestEffort(token, chatId,
                    "You're connected to 7UP Support. Type your message and a support agent will reply here and in the app.");
            return;
        }
        sendBestEffort(token, chatId,
                "Hi! To link your 7UP account, open Support in the 7UP app and tap Chat on Telegram.");
    }

    private void linkThreadToChat(SupportThread thread, long chatId, long fromId, String firstName) {
        thread.setTelegramChatId(chatId);
        thread.setTelegramUserId(fromId);
        thread.setTelegramFirstName(firstName);
        thread.setTelegramLinked(true);
        threadRepo.save(thread);
    }

    // ─── Relay helpers ─────────────────────────────────────────────────

    /** Player → SA support chat. Best-effort: a Telegram failure never fails the in-app message. */
    private void relayToSupportChat(SupportTelegramSetting setting, User user,
                                    SupportThread thread, SupportMessage saved) {
        if (setting.getSupportChatId() == null) return;
        var token = decryptTokenLenient(setting);
        if (token == null) return;
        String name = displayName(user);
        var text = new StringBuilder()
                .append("7UP Support — new message\n")
                .append("From: ").append(name).append(" (").append(user.getEmail()).append(")\n")
                .append(saved.getBody());
        if (saved.getImageUrl() != null && !saved.getImageUrl().isBlank()) {
            text.append("\n[Photo attached — see the app thread]");
        }
        try {
            Long telegramId = telegram.sendMessage(token, setting.getSupportChatId(), text.toString());
            if (telegramId != null) {
                saved.setTelegramMessageId(telegramId);
                messageRepo.save(saved);
            }
        } catch (TelegramApiException e) {
            log.warn("Support Telegram relay failed for SA {} thread {}: {}",
                    thread.getSuperAdminId(), thread.getId(), e.getMessage());
        }
    }

    /** SA reply → player's linked Telegram chat, when linked. Best-effort. */
    private void deliverReplyToTelegram(SupportThread thread, SupportMessage saved) {
        if (!thread.isTelegramLinked() || thread.getTelegramChatId() == null) return;
        var setting = settingRepo.findBySuperAdminId(thread.getSuperAdminId()).orElse(null);
        if (setting == null || !setting.isEnabled()) return;
        var token = decryptTokenLenient(setting);
        if (token == null) return;
        try {
            Long telegramId = telegram.sendMessage(token, thread.getTelegramChatId(),
                    "7UP Support reply:\n\n" + saved.getBody());
            if (telegramId != null) {
                saved.setTelegramMessageId(telegramId);
                messageRepo.save(saved);
            }
        } catch (TelegramApiException e) {
            log.warn("Support Telegram reply delivery failed for thread {}: {}",
                    thread.getId(), e.getMessage());
        }
    }

    private void sendBestEffort(String token, long chatId, String text) {
        try {
            telegram.sendMessage(token, chatId, text);
        } catch (TelegramApiException e) {
            log.warn("Support Telegram send failed for chat {}: {}", chatId, e.getMessage());
        }
    }

    /** Appends a PLAYER message; reopens a CLOSED thread and flags it unread for the SA. */
    private SupportMessage appendPlayerMessage(SupportThread thread, String body, String imageUrl) {
        if (SupportThread.STATUS_CLOSED.equals(thread.getStatus())) {
            thread.setStatus(SupportThread.STATUS_OPEN);
        }
        thread.setSaUnread(true);
        threadRepo.save(thread);
        return messageRepo.save(SupportMessage.builder()
                .threadId(thread.getId())
                .sender(SupportMessage.SENDER_PLAYER)
                .body(body)
                .imageUrl(imageUrl)
                .build());
    }

    // ─── Rate limit (player → SA only) ─────────────────────────────────

    private void checkRateLimit(User user) {
        var now = Instant.now();
        if (messageRepo.countPlayerMessagesByUserSince(user.getId(), now.minus(5, ChronoUnit.SECONDS)) >= 1) {
            throw new ApiException(RATE_LIMIT_MESSAGE, HttpStatus.TOO_MANY_REQUESTS);
        }
        if (messageRepo.countPlayerMessagesByUserSince(user.getId(), now.minus(1, ChronoUnit.HOURS)) >= 20) {
            throw new ApiException(RATE_LIMIT_MESSAGE, HttpStatus.TOO_MANY_REQUESTS);
        }
    }

    // ─── Helpers ───────────────────────────────────────────────────────

    private String requireMessageBody(String message, String imageUrl) {
        if (message != null && !message.isBlank()) return message.trim();
        if (imageUrl != null && !imageUrl.isBlank()) return "[Photo attached]";
        throw ApiException.badRequest("Write a message first.");
    }

    private SupportTelegramSetting requireConfiguredSetting(UUID superAdminId) {
        var setting = settingRepo.findBySuperAdminId(superAdminId).orElse(null);
        if (setting == null || !setting.isEnabled()) {
            throw ApiException.badRequest("Connect your Telegram bot first.");
        }
        return setting;
    }

    /** Most recent chat that sent /start (scanned newest-first). Null when none. */
    private Long findStartChatId(String token, String botUsername) {
        List<TelegramApiClient.IncomingMessage> updates;
        try {
            updates = telegram.getUpdates(token);
        } catch (TelegramApiException e) {
            log.warn("Support Telegram getUpdates failed while connecting bot @{}: {}", botUsername, e.getMessage());
            return null;
        }
        for (int i = updates.size() - 1; i >= 0; i--) {
            var update = updates.get(i);
            if (update.text() != null && update.text().startsWith("/start")) {
                return update.chatId();
            }
        }
        return null;
    }

    private String encryptToken(String token) {
        if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) {
            throw ApiException.internal(
                    "Gateway key encryption is not configured on the server (GATEWAY_KEY_SECRET).");
        }
        try {
            return GatewaySecretCrypto.encrypt(token, gatewayKeySecret);
        } catch (Exception e) {
            throw ApiException.internal("Could not encrypt the bot token.");
        }
    }

    /** Decrypt, or throw when the SA is actively managing the bot (connect/test). */
    private String decryptTokenOrThrow(SupportTelegramSetting setting) {
        if (gatewayKeySecret == null || gatewayKeySecret.isBlank()) {
            throw ApiException.internal(
                    "Gateway key encryption is not configured on the server (GATEWAY_KEY_SECRET).");
        }
        try {
            return GatewaySecretCrypto.decrypt(setting.getBotTokenEncrypted(), gatewayKeySecret);
        } catch (Exception e) {
            throw ApiException.badRequest("The stored bot token could not be read — reconnect the bot.");
        }
    }

    /** Decrypt, or null when the stored value is unreadable (relay path: skip quietly). */
    private String decryptTokenLenient(SupportTelegramSetting setting) {
        try {
            return decryptTokenOrThrow(setting);
        } catch (ApiException e) {
            log.warn("Support Telegram stored bot token unreadable for SA {}", setting.getSuperAdminId());
            return null;
        }
    }

    private static String last4(String token) {
        if (token == null || token.length() < 4) return "****";
        return token.substring(token.length() - 4);
    }

    private static boolean secretMatches(String stored, String supplied) {
        if (stored == null || supplied == null) return false;
        return MessageDigest.isEqual(
                stored.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<?, ?> asMap(Object o) {
        return o instanceof Map<?, ?> m ? m : null;
    }

    private static String displayName(User user) {
        String first = user.getFirstName() == null ? "" : user.getFirstName().trim();
        String last = user.getLastName() == null ? "" : user.getLastName().trim();
        String name = (first + " " + last).trim();
        return name.isBlank() ? user.getEmail() : name;
    }

    // ─── Response shapes (exact contract field names) ──────────────────

    private Map<String, Object> playerThreadRow(SupportThread thread) {
        var row = new LinkedHashMap<String, Object>();
        row.put("id", thread.getId().toString());
        row.put("status", thread.getStatus());
        row.put("createdAt", thread.getCreatedAt());
        row.put("updatedAt", thread.getUpdatedAt());
        row.put("lastMessage", lastMessageBody(thread.getId()));
        row.put("unread", thread.isPlayerUnread());
        return row;
    }

    private Map<String, Object> saThreadRow(SupportThread thread) {
        var row = new LinkedHashMap<String, Object>();
        row.put("id", thread.getId().toString());
        row.put("userId", thread.getUserId() == null ? null : thread.getUserId().toString());
        var user = thread.getUserId() == null ? null : userRepo.findById(thread.getUserId()).orElse(null);
        row.put("userEmail", user == null ? null : user.getEmail());
        row.put("userName", user == null
                ? (thread.getTelegramFirstName() == null ? null : thread.getTelegramFirstName())
                : displayName(user));
        row.put("status", thread.getStatus());
        row.put("telegramLinked", thread.isTelegramLinked());
        row.put("createdAt", thread.getCreatedAt());
        row.put("updatedAt", thread.getUpdatedAt());
        row.put("lastMessage", lastMessageBody(thread.getId()));
        row.put("unread", thread.isSaUnread());
        return row;
    }

    private Map<String, Object> threadRow(SupportThread thread) {
        var row = new LinkedHashMap<String, Object>();
        row.put("id", thread.getId().toString());
        row.put("status", thread.getStatus());
        row.put("createdAt", thread.getCreatedAt());
        return row;
    }

    private Map<String, Object> detailRow(SupportThread thread, Map<String, Object> threadMap) {
        var row = new LinkedHashMap<String, Object>();
        row.put("thread", threadMap);
        var messages = new ArrayList<Map<String, Object>>();
        for (var m : messageRepo.findByThreadIdOrderByCreatedAtAsc(thread.getId())) {
            var mr = new LinkedHashMap<String, Object>();
            mr.put("id", m.getId().toString());
            mr.put("sender", m.getSender());
            mr.put("body", m.getBody());
            mr.put("imageUrl", m.getImageUrl());
            mr.put("createdAt", m.getCreatedAt());
            messages.add(mr);
        }
        row.put("messages", messages);
        return row;
    }

    private String lastMessageBody(UUID threadId) {
        return messageRepo.findFirstByThreadIdOrderByCreatedAtDesc(threadId)
                .map(SupportMessage::getBody)
                .orElse(null);
    }
}
