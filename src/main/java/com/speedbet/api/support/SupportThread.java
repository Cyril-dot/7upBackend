package com.speedbet.api.support;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * v251: one customer-support conversation.
 *
 * A thread belongs to one super admin's branch. userId is null for
 * Telegram-first threads (a player who messaged the bot before linking
 * their app account) — those are linked later via /start u_&lt;userId&gt;.
 * telegramChatId is the player's Telegram chat once linked; the SA's own
 * support chat is never stored here (it lives on the setting).
 *
 * Status is "OPEN" or "CLOSED" (plain varchar, not an enum — matches the
 * API contract strings exactly). saUnread / playerUnread drive the badges
 * on each side; opening a thread clears that side's flag.
 */
@Entity
@Table(name = "support_threads")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class SupportThread {

    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_CLOSED = "CLOSED";

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** The player, when the thread is linked to an app account. */
    @Column(name = "user_id")
    private UUID userId;

    /** The super admin whose branch (and bot) owns this thread. */
    @Column(name = "super_admin_id", nullable = false)
    private UUID superAdminId;

    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private String status = STATUS_OPEN;

    /** Player's Telegram chat id, once linked via /start. */
    @Column(name = "telegram_chat_id")
    private Long telegramChatId;

    /** Player's Telegram user id (from the /start or message sender). */
    @Column(name = "telegram_user_id")
    private Long telegramUserId;

    /** Player's Telegram first name, for the SA panel display. */
    @Column(name = "telegram_first_name", length = 200)
    private String telegramFirstName;

    /** True once the player has linked this thread to Telegram. */
    @Column(name = "telegram_linked", nullable = false)
    @Builder.Default
    private boolean telegramLinked = false;

    /** Unread PLAYER message(s) waiting for the super admin. */
    @Column(name = "sa_unread", nullable = false)
    @Builder.Default
    private boolean saUnread = false;

    /** Unread SUPPORT reply waiting for the player. */
    @Column(name = "player_unread", nullable = false)
    @Builder.Default
    private boolean playerUnread = false;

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
