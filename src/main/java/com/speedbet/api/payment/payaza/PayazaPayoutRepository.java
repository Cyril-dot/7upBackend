package com.speedbet.api.payment.payaza;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PayazaPayoutRepository extends JpaRepository<PayazaPayout, UUID> {

    Optional<PayazaPayout> findByReference(String reference);

    List<PayazaPayout> findBySuperAdminIdOrderByCreatedAtDesc(UUID superAdminId);

    List<PayazaPayout> findByStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
            List<String> statuses, Instant after);
}
