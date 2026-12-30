package com.mobilemoney.gateway.api.v1;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.CardDisputes;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentMethod;
import com.mobilemoney.gateway.payment.PaymentService;
import com.mobilemoney.gateway.security.CurrentMerchant;
import com.mobilemoney.gateway.security.MerchantPrincipal;

/**
 * Refunds of a merchant's own card payments (merchant request 0003): sent to the card processor, and taken out of the
 * merchant's card money. Mobile money payments cannot be refunded through the gateway yet ({@code 422
 * REFUND_NOT_SUPPORTED}).
 */
@RestController
@RequestMapping("/api/v1/payments/{id}/refunds")
class RefundController {

    /** {@code amount} omitted: all that is left of the payment. */
    record RefundRequest(@Min(1) Long amount, @Size(max = 500) String reason) {}

    /**
     * {@code state}: how the refund stands. {@code status}: the processor's own word for it (Flutterwave's "completed"
     * means started, not paid); null when simulated.
     */
    record RefundResponse(UUID id, UUID paymentId, long amount, String currency, String reason,
                          CardDisputes.RefundState state, String status, String processorReference, Instant createdAt) {
        static RefundResponse of(CardDisputes.Refund r) {
            return new RefundResponse(r.id(), r.paymentId(), r.amount(), r.currency(), r.reason(), r.state(),
                    r.processorStatus(), r.processorReference(), r.createdAt());
        }
    }

    record RefundList(List<RefundResponse> items, long refundable) {}

    private final PaymentService payments;
    private final CardDisputes refunds;

    RefundController(PaymentService payments, CardDisputes refunds) {
        this.payments = payments;
        this.refunds = refunds;
    }

    @PostMapping
    ResponseEntity<RefundResponse> create(@CurrentMerchant MerchantPrincipal merchant, @PathVariable UUID id,
                                          @RequestHeader(PaymentController.IDEMPOTENCY_KEY) String idempotencyKey,
                                          @Valid @RequestBody(required = false) RefundRequest req) {
        Payment p = refundable(merchant, id);
        String key = PaymentService.validateIdempotencyKey(idempotencyKey);
        CardDisputes.MerchantRefund made = refunds.merchantRefund(p.getId(), req == null ? null : req.amount(),
                req == null ? null : req.reason(), key, "merchant:" + merchant.merchantCode());
        return ResponseEntity.status(made.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header(PaymentController.REPLAYED, String.valueOf(made.replayed()))
                .body(RefundResponse.of(made.refund()));
    }

    /** The payment's refunds, newest first, and what can still be refunded. */
    @GetMapping
    RefundList list(@CurrentMerchant MerchantPrincipal merchant, @PathVariable UUID id) {
        Payment p = payments.get(merchant, id);
        if (p.getMethod() != PaymentMethod.CARD) {
            return new RefundList(List.of(), 0);
        }
        List<CardDisputes.Refund> made = refunds.refunds(id);
        long refundable = refunds.forPaymentIfSuccessful(id);
        return new RefundList(made.stream().map(RefundResponse::of).toList(), refundable);
    }

    private Payment refundable(MerchantPrincipal merchant, UUID id) {
        Payment p = payments.get(merchant, id); // 404 unless it is this merchant's, in this key's environment
        if (p.getMethod() != PaymentMethod.CARD) {
            throw new ApiException(ErrorCode.REFUND_NOT_SUPPORTED,
                    "Mobile money payments cannot be refunded through the gateway yet; refund the customer directly");
        }
        return p;
    }
}
