package com.mobilemoney.gateway.merchant;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import jakarta.persistence.criteria.Predicate;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.common.crypto.SecretCipher;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;

@Service
public class MerchantService {

    private static final Pattern CODE = Pattern.compile("^[a-z0-9][a-z0-9-]{2,63}$");

    private final MerchantRepository merchants;
    private final SecretCipher cipher;
    private final Clock clock;
    private final ApplicationEventPublisher events;

    public MerchantService(MerchantRepository merchants, SecretCipher cipher, Clock clock,
                           ApplicationEventPublisher events) {
        this.merchants = merchants;
        this.cipher = cipher;
        this.clock = clock;
        this.events = events;
    }

    public record CreateCommand(String code, String name, AccountMode accountMode, String webhookUrl, Long maxAmount) {}

    /**
     * Null fields are left unchanged. {@code rateLimitPerMinute} 0 resets to the platform default;
     * {@code cardMaxAmount} 0 clears it, like {@code maxAmount}.
     */
    public record UpdateCommand(String name, AccountMode accountMode, String webhookUrl, Long maxAmount,
                                MerchantStatus status, Integer rateLimitPerMinute, Boolean cardsEnabled,
                                Long cardMaxAmount) {

        public UpdateCommand(String name, AccountMode accountMode, String webhookUrl, Long maxAmount,
                             MerchantStatus status, Integer rateLimitPerMinute) {
            this(name, accountMode, webhookUrl, maxAmount, status, rateLimitPerMinute, null, null);
        }

        public UpdateCommand(String name, AccountMode accountMode, String webhookUrl, Long maxAmount,
                             MerchantStatus status) {
            this(name, accountMode, webhookUrl, maxAmount, status, null);
        }

        public static UpdateCommand webhookUrl(String webhookUrl) {
            return new UpdateCommand(null, null, webhookUrl, null, null, null);
        }
    }

    /** The webhook secret is returned in plaintext exactly once, at creation or rotation. */
    public record WithSecret(Merchant merchant, String webhookSecret) {}

    @Transactional
    public WithSecret create(CreateCommand cmd) {
        String code = cmd.code() == null ? "" : cmd.code().trim().toLowerCase();
        if (!CODE.matcher(code).matches()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "Merchant code must be 3-64 chars of lowercase letters, digits and '-'");
        }
        if (merchants.existsByCode(code)) {
            throw new ApiException(ErrorCode.CONFLICT, "Merchant code already exists: " + code);
        }
        validateMaxAmount(cmd.maxAmount());
        Instant now = clock.instant();
        Merchant m = new Merchant(code, cmd.name().trim(),
                cmd.accountMode() == null ? AccountMode.AGGREGATOR : cmd.accountMode(), now);
        m.setWebhookUrl(WebhookUrls.normalize(cmd.webhookUrl()));
        m.setMaxAmount(cmd.maxAmount());
        String secret = newWebhookSecret();
        m.setWebhookSecretEnc(cipher.encrypt(secret));
        // Flushed so listeners writing with plain SQL (and foreign keys to merchants) see the row.
        Merchant saved = merchants.saveAndFlush(m);
        events.publishEvent(new MerchantModeAssigned(saved.getId(), saved.getAccountMode()));
        return new WithSecret(saved, secret);
    }

    @Transactional
    public Merchant update(UUID id, UpdateCommand cmd) {
        Merchant m = get(id);
        if (cmd.name() != null && !cmd.name().isBlank()) {
            m.setName(cmd.name().trim());
        }
        if (cmd.accountMode() != null && cmd.accountMode() != m.getAccountMode()) {
            m.setAccountMode(cmd.accountMode());
            events.publishEvent(new MerchantModeAssigned(m.getId(), m.getAccountMode()));
        }
        if (cmd.webhookUrl() != null) {
            // Empty string clears the URL.
            m.setWebhookUrl(WebhookUrls.normalize(cmd.webhookUrl()));
        }
        if (cmd.maxAmount() != null) {
            validateMaxAmount(cmd.maxAmount());
            m.setMaxAmount(cmd.maxAmount() == 0 ? null : cmd.maxAmount());
        }
        if (cmd.status() != null) {
            m.setStatus(cmd.status());
        }
        if (cmd.rateLimitPerMinute() != null) {
            if (cmd.rateLimitPerMinute() < 0 || cmd.rateLimitPerMinute() > 100_000) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED,
                        "rateLimitPerMinute must be between 1 and 100000 (0 resets to the default)");
            }
            m.setRateLimitPerMinute(cmd.rateLimitPerMinute() == 0 ? null : cmd.rateLimitPerMinute());
        }
        if (cmd.cardsEnabled() != null) {
            if (cmd.cardsEnabled() && !m.isCardsEnabled()) {
                events.publishEvent(new MerchantCardsEnabled(m.getId()));
            }
            m.setCardsEnabled(cmd.cardsEnabled());
        }
        if (cmd.cardMaxAmount() != null) {
            if (cmd.cardMaxAmount() < 0) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "cardMaxAmount must be positive (0 clears it)");
            }
            m.setCardMaxAmount(cmd.cardMaxAmount() == 0 ? null : cmd.cardMaxAmount());
        }
        m.touch(clock.instant());
        return m;
    }

    @Transactional
    public WithSecret rotateWebhookSecret(UUID id) {
        Merchant m = get(id);
        String secret = newWebhookSecret();
        m.setWebhookSecretEnc(cipher.encrypt(secret));
        m.touch(clock.instant());
        return new WithSecret(m, secret);
    }

    @Transactional(readOnly = true)
    public Merchant get(UUID id) {
        return merchants.findById(id).orElseThrow(() -> ApiException.notFound("Merchant"));
    }

    @Transactional(readOnly = true)
    public Page<Merchant> list(Pageable pageable) {
        return merchants.findAll(pageable);
    }

    /** Merchant list filters; every field is optional. {@code q} matches part of the code or name, any case. */
    public record ListFilter(String q, MerchantStatus status, AccountMode accountMode) {}

    @Transactional(readOnly = true)
    public Page<Merchant> list(ListFilter filter, Pageable pageable) {
        Specification<Merchant> spec = (root, query, cb) -> {
            List<Predicate> where = new ArrayList<>();
            if (filter.status() != null) where.add(cb.equal(root.get("status"), filter.status()));
            if (filter.accountMode() != null) where.add(cb.equal(root.get("accountMode"), filter.accountMode()));
            String q = filter.q() == null ? "" : filter.q().strip().toLowerCase(Locale.ROOT);
            if (!q.isEmpty()) {
                String like = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                where.add(cb.or(
                        cb.like(cb.lower(root.get("code")), like, '\\'),
                        cb.like(cb.lower(root.get("name")), like, '\\')));
            }
            return cb.and(where.toArray(Predicate[]::new));
        };
        return merchants.findAll(spec, pageable);
    }

    /** Plaintext webhook signing secret, for the webhook dispatcher. */
    public String webhookSecret(Merchant m) {
        return m.getWebhookSecretEnc() == null ? null : cipher.decrypt(m.getWebhookSecretEnc());
    }

    private static String newWebhookSecret() {
        return "whsec_" + Ids.randomToken(32);
    }

    private static void validateMaxAmount(Long maxAmount) {
        if (maxAmount != null && maxAmount < 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "maxAmount must be positive (0 clears it)");
        }
    }
}
