package com.mobilemoney.gateway.checkout;

import java.sql.Timestamp;
import java.time.Clock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentFinalized;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.payment.PaymentStatus;

/**
 * Marks a checkout session paid when one of its payments succeeds, inside the transaction that changed the
 * payment's status. It applies whatever the session's state: a payment that succeeds after the session expired
 * or was cancelled (including a late result after the payment itself EXPIRED) still makes it PAID.
 */
@Component
public class CheckoutPayments {

    private static final Logger log = LoggerFactory.getLogger(CheckoutPayments.class);

    private final PaymentRepository payments;
    private final JdbcClient jdbc;
    private final Clock clock;

    public CheckoutPayments(PaymentRepository payments, JdbcClient jdbc, Clock clock) {
        this.payments = payments;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onPaymentFinalized(PaymentFinalized event) {
        if (event.status() != PaymentStatus.SUCCESSFUL) {
            return;
        }
        Payment p = payments.findById(event.paymentId()).orElseThrow();
        if (p.getCheckoutSessionId() == null) {
            return;
        }
        Timestamp now = Timestamp.from(clock.instant());
        int updated = jdbc.sql("""
                        update checkout_sessions set paid_payment_id = :payment, paid_at = :now, updated_at = :now
                        where id = :session and paid_payment_id is null
                        """)
                .param("payment", p.getId())
                .param("now", now)
                .param("session", p.getCheckoutSessionId())
                .update();
        if (updated == 0) {
            // Possible when an attempt EXPIRED, the payer paid with another, and the first then succeeded late.
            log.warn("Checkout session {} was already paid when payment {} succeeded: the payer has paid twice",
                    p.getCheckoutSessionId(), p.getId());
        }
    }
}
