package com.mobilemoney.gateway.ui.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.ApiKeyService;
import com.mobilemoney.gateway.merchant.MerchantApiKey;
import com.mobilemoney.gateway.user.AppUserDetails;

/**
 * A merchant user's own API keys (the portal's "API keys" page). Same shapes as the admin API's
 * /api/admin/merchants/{id}/api-keys; the merchant is always the acting user's, and another merchant's key is a
 * 404.
 */
@RestController
@RequestMapping("/api/ui/portal/api-keys")
class UiPortalApiKeysController {

    private final ApiKeyService apiKeys;

    UiPortalApiKeysController(ApiKeyService apiKeys) {
        this.apiKeys = apiKeys;
    }

    @GetMapping
    List<KeyItem> list(@AuthenticationPrincipal AppUserDetails user) {
        return apiKeys.list(user.merchantId()).stream().map(KeyItem::of).toList();
    }

    /** The full key is in this response only; it is stored as a hash. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    IssuedKey issue(@AuthenticationPrincipal AppUserDetails user, @Valid @RequestBody IssueRequest req) {
        var issued = apiKeys.issue(user.merchantId(), req.environment());
        return new IssuedKey(KeyItem.of(issued.key()), issued.plaintext());
    }

    @DeleteMapping("/{keyId}")
    KeyItem revoke(@AuthenticationPrincipal AppUserDetails user, @PathVariable UUID keyId) {
        return KeyItem.of(apiKeys.revoke(user.merchantId(), keyId));
    }

    record IssueRequest(@NotNull ApiEnvironment environment) {}

    record KeyItem(UUID id, ApiEnvironment environment, String keyPrefix, Instant createdAt, Instant lastUsedAt,
                   Instant revokedAt) {
        static KeyItem of(MerchantApiKey k) {
            return new KeyItem(k.getId(), k.getEnvironment(), k.getKeyPrefix(), k.getCreatedAt(), k.getLastUsedAt(),
                    k.getRevokedAt());
        }
    }

    record IssuedKey(KeyItem apiKey, String key) {}
}
