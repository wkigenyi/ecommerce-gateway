package com.mobilemoney.gateway.merchant;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import com.mobilemoney.gateway.common.id.Ids;

@Entity
@Table(name = "merchants")
public class Merchant {

    @Id
    private UUID id;

    @Column(nullable = false, unique = true, updatable = false)
    private String code;

    @Column(nullable = false)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private MerchantStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "account_mode", nullable = false)
    private AccountMode accountMode;

    @Column(name = "webhook_url")
    private String webhookUrl;

    @Column(name = "webhook_secret_enc")
    private String webhookSecretEnc;

    @Column(name = "max_amount")
    private Long maxAmount;

    /** Merchant API requests per minute; null means the platform default. */
    @Column(name = "rate_limit_per_minute")
    private Integer rateLimitPerMinute;

    /** Whether the merchant's checkout sessions may offer card payments. Off until an admin enables it. */
    @Column(name = "cards_enabled", nullable = false)
    private boolean cardsEnabled;

    /** Per-payment limit for card payments, separate from {@link #maxAmount}; null means the platform's. */
    @Column(name = "card_max_amount")
    private Long cardMaxAmount;

    /** Where the merchant's notices go. Null only on merchants made before contacts were required. */
    @Column(name = "contact_email")
    private String contactEmail;

    /** As 256XXXXXXXXX. */
    @Column(name = "contact_phone")
    private String contactPhone;

    /** When an admin approved the merchant for LIVE; null while it is in test mode and LIVE keys are refused. */
    @Column(name = "live_approved_at")
    private Instant liveApprovedAt;

    @Column(name = "live_approved_by")
    private String liveApprovedBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private long version;

    protected Merchant() {}

    public Merchant(String code, String name, AccountMode accountMode, Instant now) {
        this.id = Ids.newId();
        this.code = code;
        this.name = name;
        this.accountMode = accountMode;
        this.status = MerchantStatus.ACTIVE;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public boolean isActive() {
        return status == MerchantStatus.ACTIVE;
    }

    public boolean isLive() {
        return liveApprovedAt != null;
    }

    public void approveLive(String by, Instant now) {
        this.liveApprovedAt = now;
        this.liveApprovedBy = by;
    }

    public void touch(Instant now) { this.updatedAt = now; }

    public UUID getId() { return id; }
    public String getCode() { return code; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public MerchantStatus getStatus() { return status; }
    public void setStatus(MerchantStatus status) { this.status = status; }
    public AccountMode getAccountMode() { return accountMode; }
    public void setAccountMode(AccountMode accountMode) { this.accountMode = accountMode; }
    public String getWebhookUrl() { return webhookUrl; }
    public void setWebhookUrl(String webhookUrl) { this.webhookUrl = webhookUrl; }
    public String getWebhookSecretEnc() { return webhookSecretEnc; }
    public void setWebhookSecretEnc(String webhookSecretEnc) { this.webhookSecretEnc = webhookSecretEnc; }
    public Long getMaxAmount() { return maxAmount; }
    public void setMaxAmount(Long maxAmount) { this.maxAmount = maxAmount; }
    public Integer getRateLimitPerMinute() { return rateLimitPerMinute; }
    public void setRateLimitPerMinute(Integer rateLimitPerMinute) { this.rateLimitPerMinute = rateLimitPerMinute; }
    public boolean isCardsEnabled() { return cardsEnabled; }
    public void setCardsEnabled(boolean cardsEnabled) { this.cardsEnabled = cardsEnabled; }
    public Long getCardMaxAmount() { return cardMaxAmount; }
    public void setCardMaxAmount(Long cardMaxAmount) { this.cardMaxAmount = cardMaxAmount; }
    public String getContactEmail() { return contactEmail; }
    public void setContactEmail(String contactEmail) { this.contactEmail = contactEmail; }
    public String getContactPhone() { return contactPhone; }
    public void setContactPhone(String contactPhone) { this.contactPhone = contactPhone; }
    public Instant getLiveApprovedAt() { return liveApprovedAt; }
    public String getLiveApprovedBy() { return liveApprovedBy; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public long getVersion() { return version; }
}
