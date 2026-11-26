package com.mobilemoney.gateway.api.v1;

import java.util.UUID;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.api.v1.CheckoutSessionDtos.CheckoutSessionResponse;
import com.mobilemoney.gateway.api.v1.CheckoutSessionDtos.CreateCheckoutSessionRequest;
import com.mobilemoney.gateway.checkout.CheckoutService;
import com.mobilemoney.gateway.security.CurrentMerchant;
import com.mobilemoney.gateway.security.MerchantPrincipal;

@RestController
@RequestMapping("/api/v1/checkout-sessions")
class CheckoutSessionController {

    private final CheckoutService checkout;

    CheckoutSessionController(CheckoutService checkout) {
        this.checkout = checkout;
    }

    /**
     * Set up a payment without a phone number. Returns 201 with the public {@code url} the payer finishes it
     * from. Retrying with the same Idempotency-Key returns the original session.
     */
    @PostMapping
    ResponseEntity<CheckoutSessionResponse> create(@CurrentMerchant MerchantPrincipal merchant,
                                                   @RequestHeader(PaymentController.IDEMPOTENCY_KEY)
                                                   String idempotencyKey,
                                                   @Valid @RequestBody CreateCheckoutSessionRequest req) {
        var created = checkout.create(merchant, idempotencyKey, new CheckoutService.CreateCommand(
                req.amount(), req.currency(), req.merchantReference(), req.description(), req.expiresInSeconds(),
                req.callbackUrl(), req.paymentMethods(), req.returnUrl()));
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(PaymentController.REPLAYED, String.valueOf(created.replayed()))
                .body(CheckoutSessionResponse.of(created.view()));
    }

    @GetMapping("/{id}")
    CheckoutSessionResponse get(@CurrentMerchant MerchantPrincipal merchant, @PathVariable UUID id) {
        return CheckoutSessionResponse.of(checkout.get(merchant, id));
    }

    @GetMapping
    CheckoutSessionResponse findByReference(@CurrentMerchant MerchantPrincipal merchant,
                                            @RequestParam String merchantReference) {
        return CheckoutSessionResponse.of(checkout.getByReference(merchant, merchantReference));
    }

    /** Closes the session to new attempts (the customer paid another way). Safe to repeat. */
    @PostMapping("/{id}/cancel")
    CheckoutSessionResponse cancel(@CurrentMerchant MerchantPrincipal merchant, @PathVariable UUID id) {
        return CheckoutSessionResponse.of(checkout.cancel(merchant, id));
    }
}
