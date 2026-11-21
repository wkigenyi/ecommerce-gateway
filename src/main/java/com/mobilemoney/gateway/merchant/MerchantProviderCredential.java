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
import com.mobilemoney.gateway.provider.ProviderCode;

/** A DIRECT-mode merchant's own provider credentials, stored as AES-GCM encrypted JSON. */
@Entity
@Table(name = "merchant_provider_credentials")
public class MerchantProviderCredential {

    @Id
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private ProviderCode provider;

    @Column(name = "credentials_enc", nullable = false)
    private String credentialsEnc;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected MerchantProviderCredential() {}

    public MerchantProviderCredential(UUID merchantId, ProviderCode provider, String credentialsEnc, Instant now) {
        this.id = Ids.newId();
        this.merchantId = merchantId;
        this.provider = provider;
        this.credentialsEnc = credentialsEnc;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public void replace(String credentialsEnc, Instant now) {
        this.credentialsEnc = credentialsEnc;
        this.updatedAt = now;
    }

    public UUID getId() { return id; }
    public UUID getMerchantId() { return merchantId; }
    public ProviderCode getProvider() { return provider; }
    public String getCredentialsEnc() { return credentialsEnc; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
