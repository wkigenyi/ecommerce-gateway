package com.mobilemoney.gateway.merchant;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import com.mobilemoney.gateway.common.id.Ids;

@Entity
@Table(name = "merchant_api_keys")
public class MerchantApiKey {

    @Id
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private ApiEnvironment environment;

    @Column(name = "key_prefix", nullable = false, updatable = false)
    private String keyPrefix;

    @Column(name = "key_hash", nullable = false, updatable = false, unique = true)
    private String keyHash;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "last_used_at")
    private Instant lastUsedAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    protected MerchantApiKey() {}

    public MerchantApiKey(UUID merchantId, ApiEnvironment environment, String keyPrefix, String keyHash, Instant now) {
        this.id = Ids.newId();
        this.merchantId = merchantId;
        this.environment = environment;
        this.keyPrefix = keyPrefix;
        this.keyHash = keyHash;
        this.createdAt = now;
    }

    public boolean isRevoked() { return revokedAt != null; }
    public void revoke(Instant now) { if (revokedAt == null) revokedAt = now; }
    public void markUsed(Instant now) { this.lastUsedAt = now; }

    public UUID getId() { return id; }
    public UUID getMerchantId() { return merchantId; }
    public ApiEnvironment getEnvironment() { return environment; }
    public String getKeyPrefix() { return keyPrefix; }
    public String getKeyHash() { return keyHash; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getLastUsedAt() { return lastUsedAt; }
    public Instant getRevokedAt() { return revokedAt; }
}
