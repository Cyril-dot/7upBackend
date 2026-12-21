package com.speedbet.api.gateway;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * The PLATFORM (general) gateway secret for one gateway, set by the site
 * owner in the app — no server access needed. One row per gateway name
 * ("DUOSEND", "VELORA", "MEGAPAY", "PAYAZA"). This is the platform fallback key: it is used
 * when a branch has NOT set its own key, and it sits between the branch
 * key and the Railway env key in the resolution order
 * (branch key -> platform DB key -> env key).
 *
 * The secret is encrypted with GatewaySecretCrypto (AES-GCM, key =
 * SHA-256 of GATEWAY_KEY_SECRET) before storage; only the last 4 are
 * ever returned. A decryption failure is treated as "no platform key"
 * and falls back to the env key — a bad stored value must never break
 * deposits. Deleting the row (clear) goes back to the env key.
 */
@Entity
@Table(name = "platform_gateway_keys")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class PlatformGatewayKey {

    @Id
    @Column(name = "gateway", nullable = false, length = 30)
    private String gateway;

    @Column(name = "encrypted_secret_key", length = 500)
    private String encryptedSecretKey;

    @Column(name = "secret_key_last4", length = 10)
    private String secretKeyLast4;

    // The second half: the webhook secret that verifies settlement
    // webhooks (HMAC). Used by the DUOSEND row; null for
    // other rows. Velora signs its callback with the merchant secret
    // itself, so the VELORA row leaves this null.
    @Column(name = "encrypted_webhook_secret", length = 500)
    private String encryptedWebhookSecret;

    @Column(name = "webhook_secret_last4", length = 10)
    private String webhookSecretLast4;

    // Velora only (v263): the platform APPROVED DOMAIN sent on every
    // initialize. Not a secret; null for other rows. Nullable column,
    // so ddl-auto=update adds it safely.
    @Column(name = "approved_domain", length = 200)
    private String approvedDomain;

    // MegaPay only (v267): TEST or LIVE, derived from the secret-key
    // prefix at save time so panels can show the mode without
    // decrypting. Null for other rows. Nullable column, so
    // ddl-auto=update adds it safely.
    @Column(name = "key_mode", length = 10)
    private String keyMode;

    // Payaza only (v276): public key + transaction PIN (both encrypted;
    // PIN never rendered back), tenant test|live, Ghana network bank
    // codes (SA-pasted from Payaza's sheet, never invented). The PAYAZA row stores its secret
    // key in encrypted_secret_key above. Nullable columns only.
    @Column(name = "payaza_public_key", length = 500)
    private String payazaPublicKey;

    @Column(name = "payaza_public_key_last4", length = 10)
    private String payazaPublicKeyLast4;

    @Column(name = "payaza_pin", length = 500)
    private String payazaPin;

    @Column(name = "payaza_tenant", length = 10)
    private String payazaTenant;

    @Column(name = "payaza_mtn_code", length = 30)
    private String payazaMtnCode;

    @Column(name = "payaza_telecel_code", length = 30)
    private String payazaTelecelCode;

    @Column(name = "payaza_at_code", length = 30)
    private String payazaAtCode;


    @Column(name = "updated_at")
    private Instant updatedAt;
}
