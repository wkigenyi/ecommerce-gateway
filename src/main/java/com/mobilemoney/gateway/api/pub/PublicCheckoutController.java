package com.mobilemoney.gateway.api.pub;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.api.pub.PublicCheckoutDtos.CheckoutResponse;
import com.mobilemoney.gateway.api.pub.PublicCheckoutDtos.PayRequest;
import com.mobilemoney.gateway.checkout.CheckoutService;

/**
 * The payer's side of a checkout session, behind the payer page. No login: the unguessable token in the path is
 * the credential. Rate limited per client IP (see {@code SecurityConfig}).
 */
@RestController
@RequestMapping("/api/public/checkout/{token}")
class PublicCheckoutController {

    private final CheckoutService checkout;

    PublicCheckoutController(CheckoutService checkout) {
        this.checkout = checkout;
    }

    /** What the page shows, and polls while a payment is waiting. */
    @GetMapping
    CheckoutResponse get(@PathVariable String token) {
        return CheckoutResponse.of(checkout.payerView(token));
    }

    /**
     * Starts a payment: to the number the payer entered, or by card, in which case the body carries the
     * {@code redirectUrl} of the card processor's page. Returns the same body as the GET.
     */
    @PostMapping("/pay")
    CheckoutResponse pay(@PathVariable String token, @Valid @RequestBody PayRequest req) {
        return CheckoutResponse.of(checkout.pay(token,
                new CheckoutService.PayCommand(req.method(), req.msisdn(), req.provider())));
    }

    /** The payer gives up a card payment that is still waiting, to pay another way. Returns the GET's body. */
    @PostMapping("/abandon")
    CheckoutResponse abandon(@PathVariable String token) {
        return CheckoutResponse.of(checkout.abandon(token));
    }
}
