package com.speedbet.api.support;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface SupportTelegramSettingRepository extends JpaRepository<SupportTelegramSetting, UUID> {

    Optional<SupportTelegramSetting> findBySuperAdminId(UUID superAdminId);
}
