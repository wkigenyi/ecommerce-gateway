package com.mobilemoney.gateway.merchant;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.mobilemoney.gateway.provider.ProviderCode;

public interface MerchantProviderCredentialRepository extends JpaRepository<MerchantProviderCredential, UUID> {

    Optional<MerchantProviderCredential> findByMerchantIdAndProvider(UUID merchantId, ProviderCode provider);

    List<MerchantProviderCredential> findByMerchantId(UUID merchantId);
}
