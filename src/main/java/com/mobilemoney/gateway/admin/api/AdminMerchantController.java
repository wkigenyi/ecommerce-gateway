package com.mobilemoney.gateway.admin.api;

import java.security.Principal;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.admin.api.AdminDtos.ApiKeyResponse;
import com.mobilemoney.gateway.admin.api.AdminDtos.CreateMerchantRequest;
import com.mobilemoney.gateway.admin.api.AdminDtos.CreatedMerchantResponse;
import com.mobilemoney.gateway.admin.api.AdminDtos.CredentialsRequest;
import com.mobilemoney.gateway.admin.api.AdminDtos.CredentialsResponse;
import com.mobilemoney.gateway.admin.api.AdminDtos.IssueApiKeyRequest;
import com.mobilemoney.gateway.admin.api.AdminDtos.IssuedApiKeyResponse;
import com.mobilemoney.gateway.admin.api.AdminDtos.MerchantResponse;
import com.mobilemoney.gateway.admin.api.AdminDtos.UpdateMerchantRequest;
import com.mobilemoney.gateway.admin.api.AdminDtos.WebhookSecretResponse;
import com.mobilemoney.gateway.common.web.PageResponse;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiKeyService;
import com.mobilemoney.gateway.merchant.MerchantCodes;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.merchant.MerchantStatus;
import com.mobilemoney.gateway.merchant.ProviderCredentialService;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * Merchant administration. Also served under {@code /api/ui/admin/merchants} for the web UI (UI client token
 * plus an ADMIN acting user, see SecurityConfig); each path keeps its own chain's authentication.
 */
@RestController
@RequestMapping({"/api/admin/merchants", "/api/ui/admin/merchants"})
class AdminMerchantController {

    private final MerchantService merchants;
    private final MerchantCodes codes;
    private final ApiKeyService apiKeys;
    private final ProviderCredentialService credentials;

    AdminMerchantController(MerchantService merchants, MerchantCodes codes, ApiKeyService apiKeys,
                            ProviderCredentialService credentials) {
        this.merchants = merchants;
        this.codes = codes;
        this.apiKeys = apiKeys;
        this.credentials = credentials;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    CreatedMerchantResponse create(@Valid @RequestBody CreateMerchantRequest req) {
        var created = merchants.create(new MerchantService.CreateCommand(
                req.code(), req.name(), req.contactEmail(), req.contactPhone(), req.accountMode(), req.webhookUrl(),
                req.maxAmount()));
        return new CreatedMerchantResponse(MerchantResponse.of(created.merchant()), created.webhookSecret(),
                IssuedApiKeyResponse.of(created.testKey()));
    }

    @GetMapping
    PageResponse<MerchantResponse> list(@RequestParam(defaultValue = "0") int page,
                                        @RequestParam(defaultValue = "50") int size,
                                        @RequestParam(required = false) String q,
                                        @RequestParam(required = false) MerchantStatus status,
                                        @RequestParam(required = false) AccountMode accountMode,
                                        @RequestParam(required = false) Boolean live,
                                        @RequestParam(required = false) Boolean contactMissing) {
        var pageable = PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, 200), Sort.by("createdAt").descending());
        var filter = new MerchantService.ListFilter(q, status, accountMode, live, contactMissing);
        return PageResponse.of(merchants.list(filter, pageable), MerchantResponse::of);
    }

    /** A free code for a new merchant's name, and merchants that may be the same business. Reserves nothing. */
    @GetMapping("/code-suggestion")
    MerchantCodes.Suggestion suggestCode(@RequestParam String name) {
        if (name.isBlank() || name.length() > 255) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "name must be 1-255 characters");
        }
        return codes.suggest(name);
    }

    /** Whether a code someone typed can be used. */
    @GetMapping("/code-check")
    MerchantCodes.Availability checkCode(@RequestParam String code) {
        return codes.check(code);
    }

    @GetMapping("/{id}")
    MerchantResponse get(@PathVariable UUID id) {
        return MerchantResponse.of(merchants.get(id));
    }

    @PatchMapping("/{id}")
    MerchantResponse update(@PathVariable UUID id, @Valid @RequestBody UpdateMerchantRequest req) {
        return MerchantResponse.of(merchants.update(id, new MerchantService.UpdateCommand(
                req.name(), req.accountMode(), req.webhookUrl(), req.maxAmount(), req.status(),
                req.rateLimitPerMinute(), req.cardsEnabled(), req.cardMaxAmount(), req.contactEmail(),
                req.contactPhone())));
    }

    /** Approves the merchant for LIVE payments: LIVE keys are refused before this. */
    @PostMapping("/{id}/go-live")
    MerchantResponse goLive(@PathVariable UUID id, Principal who) {
        return MerchantResponse.of(merchants.approveLive(id, who.getName()));
    }

    @PostMapping("/{id}/webhook-secret")
    WebhookSecretResponse rotateWebhookSecret(@PathVariable UUID id) {
        return new WebhookSecretResponse(merchants.rotateWebhookSecret(id).webhookSecret());
    }

    // --- API keys ---

    @PostMapping("/{id}/api-keys")
    @ResponseStatus(HttpStatus.CREATED)
    IssuedApiKeyResponse issueKey(@PathVariable UUID id, @Valid @RequestBody IssueApiKeyRequest req) {
        return IssuedApiKeyResponse.of(apiKeys.issue(id, req.environment()));
    }

    @GetMapping("/{id}/api-keys")
    List<ApiKeyResponse> listKeys(@PathVariable UUID id) {
        merchants.get(id);
        return apiKeys.list(id).stream().map(ApiKeyResponse::of).toList();
    }

    @DeleteMapping("/{id}/api-keys/{keyId}")
    ApiKeyResponse revokeKey(@PathVariable UUID id, @PathVariable UUID keyId) {
        return ApiKeyResponse.of(apiKeys.revoke(id, keyId));
    }

    // --- DIRECT-mode provider credentials ---

    @PutMapping("/{id}/credentials/{provider}")
    CredentialsResponse putCredentials(@PathVariable UUID id, @PathVariable ProviderCode provider,
                                       @Valid @RequestBody CredentialsRequest req) {
        return CredentialsResponse.of(credentials.put(id, provider, req.values()));
    }

    @GetMapping("/{id}/credentials")
    List<CredentialsResponse> listCredentials(@PathVariable UUID id) {
        merchants.get(id);
        return credentials.list(id).stream().map(CredentialsResponse::of).toList();
    }

    @DeleteMapping("/{id}/credentials/{provider}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteCredentials(@PathVariable UUID id, @PathVariable ProviderCode provider) {
        credentials.delete(id, provider);
    }
}
