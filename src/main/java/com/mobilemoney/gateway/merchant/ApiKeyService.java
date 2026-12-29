package com.mobilemoney.gateway.merchant;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.common.crypto.Hashing;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;

/**
 * Merchant API keys: {@code mk_test_<40 chars>} / {@code mk_live_<40 chars>}.
 * Only the SHA-256 hash is stored; the full key is shown once at issue time. LIVE keys need an admin's approval of
 * the merchant first. The merchant is told of every key created or revoked.
 */
@Service
public class ApiKeyService {

    private static final Duration LAST_USED_GRANULARITY = Duration.ofMinutes(1);

    private final MerchantApiKeyRepository keys;
    private final MerchantRepository merchants;
    private final MerchantNotices notices;
    private final Clock clock;

    public ApiKeyService(MerchantApiKeyRepository keys, MerchantRepository merchants, MerchantNotices notices,
                         Clock clock) {
        this.keys = keys;
        this.merchants = merchants;
        this.notices = notices;
        this.clock = clock;
    }

    public record Issued(MerchantApiKey key, String plaintext) {}

    public record Authenticated(MerchantApiKey key, Merchant merchant) {}

    @Transactional
    public Issued issue(UUID merchantId, ApiEnvironment environment) {
        Merchant merchant = merchants.findById(merchantId).orElseThrow(() -> ApiException.notFound("Merchant"));
        if (environment == ApiEnvironment.LIVE && !merchant.isLive()) {
            throw new ApiException(ErrorCode.LIVE_NOT_APPROVED,
                    "This merchant is in test mode. LIVE keys are available once an admin approves it for live payments");
        }
        Issued issued = create(merchantId, environment);
        notices.keyCreated(merchant, issued.key());
        return issued;
    }

    /** A new merchant's first key, always TEST. The welcome message tells the merchant of it. */
    Issued issueFirst(UUID merchantId) {
        return create(merchantId, ApiEnvironment.TEST);
    }

    private Issued create(UUID merchantId, ApiEnvironment environment) {
        String plaintext = environment.keyPrefix() + Ids.randomToken(30);
        String displayPrefix = plaintext.substring(0, environment.keyPrefix().length() + 4);
        MerchantApiKey key = new MerchantApiKey(merchantId, environment, displayPrefix,
                Hashing.sha256Hex(plaintext), clock.instant());
        return new Issued(keys.save(key), plaintext);
    }

    @Transactional
    public MerchantApiKey revoke(UUID merchantId, UUID keyId) {
        MerchantApiKey key = keys.findByIdAndMerchantId(keyId, merchantId)
                .orElseThrow(() -> ApiException.notFound("API key"));
        if (!key.isRevoked()) {
            key.revoke(clock.instant());
            merchants.findById(merchantId).ifPresent(m -> notices.keyRevoked(m, key));
        }
        return key;
    }

    @Transactional(readOnly = true)
    public List<MerchantApiKey> list(UUID merchantId) {
        return keys.findByMerchantIdOrderByCreatedAtDesc(merchantId);
    }

    /** Resolves a presented key; empty if unknown, malformed or revoked. Suspension is checked by the caller. */
    @Transactional
    public Optional<Authenticated> authenticate(String presented) {
        if (presented == null || !(presented.startsWith(ApiEnvironment.TEST.keyPrefix())
                || presented.startsWith(ApiEnvironment.LIVE.keyPrefix())) || presented.length() > 128) {
            return Optional.empty();
        }
        return keys.findByKeyHash(Hashing.sha256Hex(presented))
                .filter(k -> !k.isRevoked())
                .flatMap(k -> merchants.findById(k.getMerchantId()).map(m -> {
                    Instant now = clock.instant();
                    if (k.getLastUsedAt() == null || k.getLastUsedAt().plus(LAST_USED_GRANULARITY).isBefore(now)) {
                        keys.touchLastUsed(k.getId(), now);
                    }
                    return new Authenticated(k, m);
                }));
    }
}
