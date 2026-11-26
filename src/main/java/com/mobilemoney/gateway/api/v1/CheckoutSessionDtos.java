package com.mobilemoney.gateway.api.v1;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import com.mobilemoney.gateway.api.v1.PaymentDtos.PaymentResponse;
import com.mobilemoney.gateway.checkout.CheckoutService;
import com.mobilemoney.gateway.checkout.CheckoutSession;
import com.mobilemoney.gateway.checkout.CheckoutStatus;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.PaymentMethod;

public final class CheckoutSessionDtos {

    private CheckoutSessionDtos() {}

    public record CreateCheckoutSessionRequest(
            /* Whole UGX; the same limits as a payment, checked now. */
            @NotNull @Positive Long amount,
            @Size(min = 3, max = 3) String currency,
            /* Your order reference, unique among your checkout sessions. Its payments are <reference>-1, -2... */
            @NotBlank @Size(max = 120) String merchantReference,
            /* Shown to the payer on the page, and passed on to the payments. */
            @Size(max = 160) String description,
            /* How long the payer may start attempts. Default 900. */
            @Min(60) @Max(86400) Integer expiresInSeconds,
            /* Sends the webhooks of the session's payments here instead of your merchant webhook URL. */
            @Size(max = 1024) String callbackUrl,
            /* MOBILE_MONEY, CARD or both. Omitted: every method your account can take this amount by. */
            @Size(min = 1, max = 4) List<@NotNull PaymentMethod> paymentMethods,
            /* Your page to send the customer back to once the session is paid or closed. Absolute http(s). */
            @Size(max = 1024) String returnUrl) {}

    public record CheckoutSessionResponse(
            UUID id,
            CheckoutStatus status,
            long amount,
            String currency,
            String merchantReference,
            String description,
            /* The payer's link; show it as a QR code. */
            String url,
            ApiEnvironment environment,
            /* The methods the payer may choose from. */
            List<PaymentMethod> paymentMethods,
            /* As sent; absent when none was. */
            String returnUrl,
            Instant expiresAt,
            /* Payments started so far, and how many more the payer may start. */
            int attempts,
            int attemptsRemaining,
            Instant createdAt,
            Instant paidAt,
            Instant cancelledAt,
            /* The payment that paid the session, else its latest payment; absent before the first attempt. */
            PaymentResponse payment) {

        public static CheckoutSessionResponse of(CheckoutService.View v) {
            CheckoutSession s = v.session();
            return new CheckoutSessionResponse(s.getId(), v.status(), s.getAmount(), s.getCurrency(),
                    s.getMerchantReference(), s.getDescription(), v.url(), s.getEnvironment(),
                    s.getPaymentMethods(), s.getReturnUrl(), s.getExpiresAt(),
                    s.getAttempts(), v.attemptsRemaining(), s.getCreatedAt(), s.getPaidAt(), s.getCancelledAt(),
                    v.payment() == null ? null : PaymentResponse.of(v.payment()));
        }
    }
}
