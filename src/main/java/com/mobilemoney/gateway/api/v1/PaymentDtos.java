package com.mobilemoney.gateway.api.v1;

import java.time.Instant;
import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.provider.ProviderCode;

public final class PaymentDtos {

    private PaymentDtos() {}

    public record CreatePaymentRequest(
            /* Whole UGX. */
            @NotNull @Positive Long amount,
            @Size(min = 3, max = 3) String currency,
            /* Customer's number: 0772123456, 772123456 or 256772123456. */
            @NotBlank @Size(max = 20) String msisdn,
            /* Optional: MTN or AIRTEL. Detected from the number when omitted. */
            ProviderCode provider,
            /* Your unique order/invoice reference. */
            @NotBlank @Size(max = 128) String merchantReference,
            /* Shown to the customer where the provider supports it. */
            @Size(max = 160) String description,
            /* Overrides your merchant webhook URL for this payment. */
            @Size(max = 1024) String callbackUrl) {}

    public record PaymentResponse(
            UUID id,
            PaymentStatus status,
            long amount,
            String currency,
            String msisdn,
            ProviderCode provider,
            String merchantReference,
            String description,
            String failureReason,
            String providerTransactionId,
            ApiEnvironment environment,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt) {

        public static PaymentResponse of(Payment p) {
            return new PaymentResponse(p.getId(), p.getStatus(), p.getAmount(), p.getCurrency(), p.getMsisdn(),
                    p.getProvider(), p.getMerchantReference(), p.getDescription(), p.getFailureReason(),
                    p.getProviderTransactionId(), p.getEnvironment(), p.getCreatedAt(), p.getUpdatedAt(),
                    p.getCompletedAt());
        }
    }
}
