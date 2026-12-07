package com.speedbet.api.support;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * v251: per-super-admin Telegram customer-support bot settings.
 *
 * One row per super admin. The bot token is stored AES-GCM encrypted
 * (GatewaySecretCrypto, key = GATEWAY_KEY_SECRET) — never in plain text,
 * never logged (last-4 hint only). The webhookSecret is a per-SA random
 * token sent to Telegram as setWebhook secret_token and verified on every
 * incoming update via the X-Telegram-Bot-Api-Secret-Token header.
 */
@Entity
@Table(name = "support_telegram_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class SupportTelegramSetting {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** The super admin who owns this bot. Unique — one bot per SA. */
    @Column(name = "super_admin_id", nullable = false, unique = true)
    private UUID superAdminId;

    /** AES-GCM encrypted bot token (BotFather). TEXT — Base64 IV + ciphertext. */
    @Column(name = "bot_token_encrypted", columnDefinition = "TEXT", nullable = false)
    private String botTokenEncrypted;

    /** Bot @username from Telegram getMe (no leading @). */
    @Column(name = "bot_username", length = 100)
    private String botUsername;

    /** Bot display name from Telegram getMe. */
    @Column(name = "bot_name", length = 200)
    private String botName;

    /** Telegram chat id the SA talks to the bot from (support inbox). */
    @Column(name = "support_chat_id")
    private Long supportChatId;

    /** Random per-SA secret sent as setWebhook secret_token. */
    @Column(name = "webhook_secret", length = 100)
    private String webhookSecret;

    /** True once setWebhook has succeeded for this bot. */
    @Column(name = "webhook_set", nullable = false)
    @Builder.Default
    private boolean webhookSet = false;

    @Column(name = "enabled", nullable = false)
    @Builder.Default
    private boolean enabled = true;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    protected void onCreate() {
        var now = Instant.now();
        if (createdAt == null) createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }
}
