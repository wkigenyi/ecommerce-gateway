package com.mobilemoney.gateway.api.pub;

import java.time.Instant;
import java.util.List;

import jakarta.validation.constraints.Size;

import com.mobilemoney.gateway.api.v1.PaymentDtos.CardView;
import com.mobilemoney.gateway.checkout.CheckoutService;
import com.mobilemoney.gateway.checkout.CheckoutSession;
import com.mobilemoney.gateway.checkout.CheckoutStatus;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentMethod;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * What anyone holding a checkout link may send and see. Deliberately small: no ids, no merchant reference, no
 * full phone number, nothing about the merchant's account beyond its name. Nothing about a card is ever sent
 * here: a card is entered on the processor's page.
 */
public final class PublicCheckoutDtos {

    private PublicCheckoutDtos() {}

    public record PayRequest(
            /* MOBILE_MONEY or CARD. Omitted means MOBILE_MONEY. */
            PaymentMethod method,
            /* Mobile money: the payer's number, 0772123456, 772123456 or 256772123456. Required for it. */
            @Size(max = 20) String msisdn,
            /* Mobile money, optional: MTN or AIRTEL. Detected from the number when omitted. */
            ProviderCode provider) {}

    public record CheckoutResponse(
            String merchantName,
            long amount,
            String currency,
            String description,
            CheckoutStatus status,
            /* TEST: no money moves. */
            ApiEnvironment environment,
            /* The methods the payer may choose from. */
            List<PaymentMethod> paymentMethods,
            Instant expiresAt,
            /* Payments the payer may still start; 0 once the link takes no more. */
            int attemptsRemaining,
            /* While a card payment waits for the payer: the card processor's page to send them to. */
            String redirectUrl,
            /* The shop's page to send the payer back to; absent when the shop gave none. */
            String returnUrl,
            /* The latest payment (the successful one once PAID); absent before the first attempt. */
            Attempt attempt) {

        public static CheckoutResponse of(CheckoutService.PayerView payer) {
            CheckoutService.View v = payer.view();
            CheckoutSession s = v.session();
            Payment p = v.payment();
            // Not once the shop has cancelled: the payer should not be sent to pay for a closed sale.
            String redirectUrl = p != null && v.status() == CheckoutStatus.PENDING
                    && p.getMethod() == PaymentMethod.CARD ? p.getRedirectUrl() : null;
            return new CheckoutResponse(payer.merchantName(), s.getAmount(), s.getCurrency(), s.getDescription(),
                    v.status(), s.getEnvironment(), s.getPaymentMethods(), s.getExpiresAt(), v.attemptsRemaining(),
                    redirectUrl, s.getReturnUrl(), p == null ? null : Attempt.of(p));
        }
    }

    /**
     * @param status   PENDING, SUCCESSFUL, FAILED or EXPIRED
     * @param provider mobile money only: MTN or AIRTEL
     * @param msisdn   mobile money only, masked, e.g. {@code 256772***456}
     * @param card     a card attempt only, once the processor has reported the card: brand and last four digits
     */
    public record Attempt(PaymentStatus status, PaymentMethod method, ProviderCode provider, String msisdn,
                          CardView card, String failureReason) {

        static Attempt of(Payment p) {
            PaymentStatus status = p.getStatus() == PaymentStatus.CREATED ? PaymentStatus.PENDING : p.getStatus();
            boolean card = p.getMethod() == PaymentMethod.CARD;
            return new Attempt(status, p.getMethod(), card ? null : p.getProvider(),
                    card ? null : p.msisdn().masked(), CardView.of(p), p.getFailureReason());
        }
    }
}
