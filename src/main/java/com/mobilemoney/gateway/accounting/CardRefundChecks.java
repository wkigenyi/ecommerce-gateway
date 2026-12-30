package com.mobilemoney.gateway.accounting;

import java.time.Clock;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.payment.CardProcessorSelector;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.card.CardProcessor;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

/**
 * Follows the refunds a card processor accepted until it paid or failed them ({@link CardDisputes#concludeRefund}).
 * The processor is asked outside any transaction. A check that cannot tell changes nothing but its note, and is
 * repeated: a refund is only put back on the processor's word that it failed.
 */
@Component
public class CardRefundChecks {

    private static final Logger log = LoggerFactory.getLogger(CardRefundChecks.class);
    private static final int BATCH = 50;

    private final CardDisputes refunds;
    private final PaymentRepository payments;
    private final CardProcessorSelector processors;
    private final Clock clock;

    public CardRefundChecks(CardDisputes refunds, PaymentRepository payments, CardProcessorSelector processors,
                            Clock clock) {
        this.refunds = refunds;
        this.payments = payments;
        this.processors = processors;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${gateway.cards.refund-check-interval:5m}", initialDelayString = "55s")
    @SchedulerLock(name = "card-refund-checks", lockAtMostFor = "30m")
    public void checkDue() {
        List<CardDisputes.OpenRefund> due = refunds.refundsToCheck(clock.instant(), BATCH);
        for (CardDisputes.OpenRefund r : due) {
            try {
                check(r);
            } catch (RuntimeException e) {
                log.error("Card refund {} could not be checked", r.id(), e);
            }
        }
    }

    private void check(CardDisputes.OpenRefund r) {
        if (r.processorRefundId() == null) {
            refunds.refundNotConcluded(r.id(), null, "The processor's refund id is not known; check its dashboard");
            return;
        }
        CardProcessor.RefundCheck found;
        try {
            Payment payment = payments.findById(r.paymentId()).orElseThrow();
            CardProcessorSelector.Selection s = processors.selectFor(payment);
            found = s.adapter().checkRefund(r.processorRefundId(), s.credentials());
        } catch (ProviderException | com.mobilemoney.gateway.common.error.ApiException
                 | UnsupportedOperationException e) {
            log.warn("Card refund {} could not be checked: {}", r.id(), e.getMessage());
            refunds.refundNotConcluded(r.id(), null, e.getMessage());
            return;
        }
        if (found.amount() != r.amount()) {
            log.error("Card refund {} is of {}, but the processor's refund {} is of {}", r.id(), r.amount(),
                    r.processorRefundId(), found.amount());
            refunds.refundNotConcluded(r.id(), null, "The processor's refund " + r.processorRefundId() + " is of "
                    + found.amount() + ", not " + r.amount() + "; check its dashboard");
            return;
        }
        switch (found.result()) {
            case IN_PROGRESS -> refunds.refundNotConcluded(r.id(), found.status(), null);
            case PAID, FAILED -> refunds.concludeRefund(r.id(), r.paymentId(),
                    found.result() == CardProcessor.RefundResult.PAID, found.status());
        }
    }
}
