package com.mobilemoney.gateway.checkout;

import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import com.mobilemoney.gateway.merchant.ApiEnvironment;

public interface CheckoutSessionRepository extends JpaRepository<CheckoutSession, UUID> {

    Optional<CheckoutSession> findByToken(String token);

    Optional<CheckoutSession> findByMerchantIdAndIdempotencyKey(UUID merchantId, String idempotencyKey);

    Optional<CheckoutSession> findByMerchantIdAndMerchantReference(UUID merchantId, String merchantReference);

    Optional<CheckoutSession> findByIdAndMerchantIdAndEnvironment(UUID id, UUID merchantId,
                                                                  ApiEnvironment environment);

    Optional<CheckoutSession> findByMerchantIdAndEnvironmentAndMerchantReference(UUID merchantId,
                                                                                 ApiEnvironment environment,
                                                                                 String merchantReference);

    /** Row lock: attempts, cancellation and a payment turning the session PAID happen one at a time. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from CheckoutSession s where s.token = :token")
    Optional<CheckoutSession> findByTokenForUpdate(String token);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from CheckoutSession s where s.id = :id and s.merchantId = :merchantId "
            + "and s.environment = :environment")
    Optional<CheckoutSession> findForUpdate(UUID id, UUID merchantId, ApiEnvironment environment);
}
