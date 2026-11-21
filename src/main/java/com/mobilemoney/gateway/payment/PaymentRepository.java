package com.mobilemoney.gateway.payment;

import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.provider.ProviderCode;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByMerchantIdAndIdempotencyKey(UUID merchantId, String idempotencyKey);

    Optional<Payment> findByMerchantIdAndMerchantReference(UUID merchantId, String merchantReference);

    Optional<Payment> findByIdAndMerchantIdAndEnvironment(UUID id, UUID merchantId, ApiEnvironment environment);

    Optional<Payment> findByMerchantIdAndEnvironmentAndMerchantReference(UUID merchantId, ApiEnvironment environment,
                                                                         String merchantReference);

    Optional<Payment> findByProviderAndProviderRef(ProviderCode provider, String providerRef);

    /** Row lock so a callback and a reconciliation check can't apply results concurrently. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> findByIdForUpdate(UUID id);
}
