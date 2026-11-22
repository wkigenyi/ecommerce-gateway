package com.mobilemoney.gateway.admin.api;

import java.util.UUID;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.AccountingBookings;
import com.mobilemoney.gateway.accounting.AccountingEntries;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.payment.PaymentRepository;

/**
 * Re-queues the DEAD booking a payment is part of, once the cause is fixed. The booking holds the whole day for
 * that merchant account and provider, so this re-sends all of it. Also under {@code /api/ui/admin}.
 */
@RestController
@RequestMapping({"/api/admin/payments/{id}/accounting", "/api/ui/admin/payments/{id}/accounting"})
class AdminPaymentAccountingController {

    /** {@code status}: the booking's status after the call (PENDING when it was re-queued). */
    record RetryResponse(UUID paymentId, String key, AccountingBookings.Status status) {}

    private final PaymentRepository payments;
    private final AccountingEntries entries;
    private final AccountingBookings bookings;

    AdminPaymentAccountingController(PaymentRepository payments, AccountingEntries entries,
                                     AccountingBookings bookings) {
        this.payments = payments;
        this.entries = entries;
        this.bookings = bookings;
    }

    /** 404 for an unknown payment; 409 CONFLICT when nothing is booked for it, its day is open, or not DEAD. */
    @PostMapping("/retry")
    RetryResponse retry(@PathVariable UUID id) {
        payments.findById(id).orElseThrow(() -> ApiException.notFound("Payment"));
        AccountingEntries.Entry e = entries.forPayment(id)
                .orElseThrow(() -> new ApiException(ErrorCode.CONFLICT, "Nothing is booked for this payment"));
        AccountingBookings.Booking b = e.bookingId() == null ? null : bookings.byId(e.bookingId()).orElse(null);
        if (b == null) {
            throw new ApiException(ErrorCode.CONFLICT, "Not booked yet: the payment's day (" + e.valueDate()
                    + ") is booked after it ends");
        }
        if (!bookings.retryDead(b.id())) {
            throw new ApiException(ErrorCode.CONFLICT, "The booking is " + b.status() + ", not DEAD");
        }
        return new RetryResponse(id, b.key(), AccountingBookings.Status.PENDING);
    }
}
