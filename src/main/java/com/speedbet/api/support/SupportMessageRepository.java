package com.speedbet.api.support;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SupportMessageRepository extends JpaRepository<SupportMessage, UUID> {

    /** Full history of one thread, oldest first. */
    List<SupportMessage> findByThreadIdOrderByCreatedAtAsc(UUID threadId);

    /** Newest message of a thread (drives the "lastMessage" preview). */
    Optional<SupportMessage> findFirstByThreadIdOrderByCreatedAtDesc(UUID threadId);

    /**
     * Rate-limit counter: how many PLAYER messages this user sent (across
     * all their threads) since {@code since}. The 5-second rule and the
     * hourly cap are both enforced off this one count.
     */
    @Query("SELECT COUNT(m) FROM SupportMessage m JOIN SupportThread t ON m.threadId = t.id "
            + "WHERE t.userId = :userId AND m.sender = 'PLAYER' AND m.createdAt >= :since")
    long countPlayerMessagesByUserSince(@Param("userId") UUID userId, @Param("since") Instant since);
}
