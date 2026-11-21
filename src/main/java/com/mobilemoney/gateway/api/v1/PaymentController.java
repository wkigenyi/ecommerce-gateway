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

import com.mobilemoney.gateway.api.v1.PaymentDtos.CreatePaymentRequest;
import com.mobilemoney.gateway.api.v1.PaymentDtos.PaymentResponse;
import com.mobilemoney.gateway.payment.PaymentService;
import com.mobilemoney.gateway.security.CurrentMerchant;
import com.mobilemoney.gateway.security.MerchantPrincipal;

@RestController
@RequestMapping("/api/v1/payments")
class PaymentController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String REPLAYED = "Idempotent-Replayed";

    private final PaymentService payments;

    PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    /**
     * Request a payment from a customer's wallet. Returns 202 with status PENDING while the customer approves
     * on their phone (or FAILED if the provider refused outright). The final result arrives by webhook and via
     * GET. Retrying with the same Idempotency-Key returns the original payment.
     */
    @PostMapping
    ResponseEntity<PaymentResponse> create(@CurrentMerchant MerchantPrincipal merchant,
                                           @RequestHeader(IDEMPOTENCY_KEY) String idempotencyKey,
                                           @Valid @RequestBody CreatePaymentRequest req) {
        var created = payments.create(merchant, idempotencyKey, new PaymentService.CreateCommand(
                req.amount(), req.currency(), req.msisdn(), req.provider(), req.merchantReference(),
                req.description(), req.callbackUrl()));
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header(REPLAYED, String.valueOf(created.replayed()))
                .body(PaymentResponse.of(created.payment()));
    }

    @GetMapping("/{id}")
    PaymentResponse get(@CurrentMerchant MerchantPrincipal merchant, @PathVariable UUID id) {
        return PaymentResponse.of(payments.get(merchant, id));
    }

    @GetMapping
    PaymentResponse findByReference(@CurrentMerchant MerchantPrincipal merchant,
                                    @RequestParam String merchantReference) {
        return PaymentResponse.of(payments.getByReference(merchant, merchantReference));
    }
}
