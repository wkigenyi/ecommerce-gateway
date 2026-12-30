package com.mobilemoney.gateway.admin.api;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.ApiKeyService;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantApiKey;
import com.mobilemoney.gateway.merchant.MerchantProviderCredential;
import com.mobilemoney.gateway.merchant.MerchantStatus;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.user.AppUser;
import com.mobilemoney.gateway.user.UserRole;

/** Request/response bodies for the admin API. */
public final class AdminDtos {

    private AdminDtos() {}

    public record CreateMerchantRequest(
            /* Made from the name when absent or empty. */
            @Size(max = 64) String code,
            @NotBlank @Size(max = 255) String name,
            @NotBlank @Size(max = 254) String contactEmail,
            /* A Ugandan mobile number. */
            @NotBlank @Size(max = 20) String contactPhone,
            AccountMode accountMode,
            @Size(max = 1024) String webhookUrl,
            @PositiveOrZero Long maxAmount) {}

    public record UpdateMerchantRequest(
            @Size(max = 255) String name,
            AccountMode accountMode,
            @Size(max = 1024) String webhookUrl,
            @PositiveOrZero Long maxAmount,
            MerchantStatus status,
            /* Requests per minute; 0 resets to the platform default. */
            @PositiveOrZero Integer rateLimitPerMinute,
            /* Whether the merchant's checkout sessions may offer card payments. */
            Boolean cardsEnabled,
            /* Per-payment limit for card payments (UGX), separate from maxAmount; 0 clears it. */
            @PositiveOrZero Long cardMaxAmount,
            /* The contact details can be changed, not cleared. */
            @Size(max = 254) String contactEmail,
            @Size(max = 20) String contactPhone) {}

    /**
     * {@code rateLimitPerMinute} is null when the merchant uses the platform default, {@code cardMaxAmount} when
     * card payments have the platform's limit. {@code live} false: test mode, LIVE keys are refused. The contact
     * details are null only on merchants made before they were required.
     */
    public record MerchantResponse(UUID id, String code, String name, MerchantStatus status, AccountMode accountMode,
                                   String webhookUrl, Long maxAmount, Integer rateLimitPerMinute,
                                   boolean cardsEnabled, Long cardMaxAmount, String contactEmail,
                                   String contactPhone, boolean live, Instant liveApprovedAt, String liveApprovedBy,
                                   Instant createdAt, Instant updatedAt) {
        static MerchantResponse of(Merchant m) {
            return new MerchantResponse(m.getId(), m.getCode(), m.getName(), m.getStatus(), m.getAccountMode(),
                    m.getWebhookUrl(), m.getMaxAmount(), m.getRateLimitPerMinute(), m.isCardsEnabled(),
                    m.getCardMaxAmount(), m.getContactEmail(), m.getContactPhone(), m.isLive(), m.getLiveApprovedAt(),
                    m.getLiveApprovedBy(), m.getCreatedAt(), m.getUpdatedAt());
        }
    }

    /** Returned on create only: neither the secret nor the merchant's first key (a TEST key) is retrievable afterwards. */
    public record CreatedMerchantResponse(MerchantResponse merchant, String webhookSecret,
                                          IssuedApiKeyResponse testKey) {}

    public record WebhookSecretResponse(String webhookSecret) {}

    public record IssueApiKeyRequest(@NotNull ApiEnvironment environment) {}

    public record ApiKeyResponse(UUID id, ApiEnvironment environment, String keyPrefix, Instant createdAt,
                                 Instant lastUsedAt, Instant revokedAt) {
        static ApiKeyResponse of(MerchantApiKey k) {
            return new ApiKeyResponse(k.getId(), k.getEnvironment(), k.getKeyPrefix(), k.getCreatedAt(),
                    k.getLastUsedAt(), k.getRevokedAt());
        }
    }

    /** Returned at issue time only: the full key is not retrievable afterwards. */
    public record IssuedApiKeyResponse(ApiKeyResponse apiKey, String key) {
        static IssuedApiKeyResponse of(ApiKeyService.Issued issued) {
            return new IssuedApiKeyResponse(ApiKeyResponse.of(issued.key()), issued.plaintext());
        }
    }

    public record CredentialsRequest(@NotNull Map<String, String> values) {}

    /** Never includes secret values. */
    public record CredentialsResponse(ProviderCode provider, Instant createdAt, Instant updatedAt) {
        static CredentialsResponse of(MerchantProviderCredential c) {
            return new CredentialsResponse(c.getProvider(), c.getCreatedAt(), c.getUpdatedAt());
        }
    }

    public record CreateUserRequest(@NotBlank @Size(max = 128) String username,
                                    @NotBlank @Size(max = 128) String password,
                                    @NotNull UserRole role,
                                    UUID merchantId) {}

    public record UpdateUserRequest(@NotNull Boolean enabled) {}

    public record UserResponse(UUID id, String username, UserRole role, UUID merchantId, boolean enabled,
                               Instant createdAt) {
        static UserResponse of(AppUser u) {
            return new UserResponse(u.getId(), u.getUsername(), u.getRole(), u.getMerchantId(), u.isEnabled(),
                    u.getCreatedAt());
        }
    }
}
