package com.mobilemoney.gateway.merchant;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface MerchantApiKeyRepository extends JpaRepository<MerchantApiKey, UUID> {

    Optional<MerchantApiKey> findByKeyHash(String keyHash);

    List<MerchantApiKey> findByMerchantIdOrderByCreatedAtDesc(UUID merchantId);

    Optional<MerchantApiKey> findByIdAndMerchantId(UUID id, UUID merchantId);

    @Modifying
    @Query("update MerchantApiKey k set k.lastUsedAt = :now where k.id = :id")
    void touchLastUsed(UUID id, Instant now);
}
