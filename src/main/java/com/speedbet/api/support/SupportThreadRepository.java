package com.speedbet.api.support;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SupportThreadRepository extends JpaRepository<SupportThread, UUID> {

    /** The player's currently open thread, if any (create-message appends here). */
    Optional<SupportThread> findFirstByUserIdAndStatusOrderByUpdatedAtDesc(UUID userId, String status);

    /** All of one player's threads, newest first (player thread list). */
    List<SupportThread> findByUserIdOrderByUpdatedAtDesc(UUID userId);

    /** One player's single thread — only when it belongs to them. */
    Optional<SupportThread> findByIdAndUserId(UUID id, UUID userId);

    /** All threads of one super admin's branch, newest first (SA thread list). */
    List<SupportThread> findBySuperAdminIdOrderByUpdatedAtDesc(UUID superAdminId);

    /** One thread — only when it belongs to this super admin's branch. */
    Optional<SupportThread> findByIdAndSuperAdminId(UUID id, UUID superAdminId);

    /** The thread linked to a Telegram chat (webhook routing). */
    Optional<SupportThread> findByTelegramChatId(Long telegramChatId);
}
