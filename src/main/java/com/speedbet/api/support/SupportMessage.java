package com.speedbet.api.support;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * v251: one message inside a support thread.
 *
 * sender is "PLAYER" or "SUPPORT" (plain varchar — matches the API
 * contract strings exactly). imageUrl is an app-side attachment reference
 * only; the Telegram relay never carries the image, it just notes that a
 * photo is attached and the SA opens the panel thread to see it.
 */
@Entity
@Table(name = "support_messages")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class SupportMessage {

    public static final String SENDER_PLAYER = "PLAYER";
    public static final String SENDER_SUPPORT = "SUPPORT";

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "thread_id", nullable = false)
    private UUID threadId;

    @Column(name = "sender", nullable = false, length = 20)
    private String sender;

    @Column(name = "body", columnDefinition = "TEXT", nullable = false)
    private String body;

    @Column(name = "image_url", columnDefinition = "TEXT")
    private String imageUrl;

    /** Telegram message id of the relayed copy, when one was sent. */
    @Column(name = "telegram_message_id")
    private Long telegramMessageId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) createdAt = Instant.now();
    }
}
