package com.mobilemoney.gateway.merchant;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.crypto.SecretCipher;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;

/** Stores and resolves DIRECT-mode merchants' own provider credentials (encrypted at rest). */
@Service
public class ProviderCredentialService {

    private static final TypeReference<Map<String, String>> MAP = new TypeReference<>() {};

    private final MerchantProviderCredentialRepository repo;
    private final MerchantRepository merchants;
    private final SecretCipher cipher;
    private final JsonMapper json;
    private final Clock clock;

    public ProviderCredentialService(MerchantProviderCredentialRepository repo, MerchantRepository merchants,
                                     SecretCipher cipher, JsonMapper json, Clock clock) {
        this.repo = repo;
        this.merchants = merchants;
        this.cipher = cipher;
        this.json = json;
        this.clock = clock;
    }

    @Transactional
    public MerchantProviderCredential put(UUID merchantId, ProviderCode provider, Map<String, String> values) {
        if (!merchants.existsById(merchantId)) {
            throw ApiException.notFound("Merchant");
        }
        ProviderCredentials creds = ProviderCredentials.fromMap(provider, values);
        String enc = cipher.encrypt(json.writeValueAsString(creds.toMap()));
        return repo.findByMerchantIdAndProvider(merchantId, provider)
                .map(existing -> {
                    existing.replace(enc, clock.instant());
                    return existing;
                })
                .orElseGet(() -> repo.save(new MerchantProviderCredential(merchantId, provider, enc, clock.instant())));
    }

    @Transactional
    public void delete(UUID merchantId, ProviderCode provider) {
        MerchantProviderCredential c = repo.findByMerchantIdAndProvider(merchantId, provider)
                .orElseThrow(() -> ApiException.notFound("Credentials"));
        repo.delete(c);
    }

    @Transactional(readOnly = true)
    public List<MerchantProviderCredential> list(UUID merchantId) {
        return repo.findByMerchantId(merchantId);
    }

    @Transactional(readOnly = true)
    public Optional<ProviderCredentials> resolve(UUID merchantId, ProviderCode provider) {
        return repo.findByMerchantIdAndProvider(merchantId, provider)
                .map(c -> ProviderCredentials.fromMap(provider,
                        json.readValue(cipher.decrypt(c.getCredentialsEnc()), MAP)));
    }
}
