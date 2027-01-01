package com.mobilemoney.gateway.checkout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.payment.Payment;

/**
 * Keeps checkout links from being used to send PIN prompts to a stranger's phone again and again. Whoever holds a
 * link types any number, and in a public shop anyone gets as many links as they like, so the limits per link and
 * per address are not enough. Counted from the payments themselves, for all merchants together: it holds across
 * restarts and with several gateways. A payment that was approved doesn't count, for its payer wanted the prompt;
 * nor does a simulated one, which reaches no phone.
 */
@Component
class PromptLimit {

    private static final Logger log = LoggerFactory.getLogger(PromptLimit.class);

    private final JdbcClient jdbc;
    private final Clock clock;
    private final int most;
    private final Duration window;

    PromptLimit(JdbcClient jdbc, Clock clock, GatewayProperties props) {
        this.jdbc = jdbc;
        this.clock = clock;
        GatewayProperties.Checkout config = Objects.requireNonNull(props.checkout(),
                "gateway.checkout is not configured");
        this.most = config.promptsPerNumber();
        this.window = config.promptsWindow();
        if (most < 1) {
            throw new IllegalStateException("gateway.checkout.prompts-per-number must be at least 1");
        }
    }

    /**
     * Refuses a mobile money payment that was saved in this transaction, and whose prompt is not sent yet, when its
     * number was asked too often. The caller rolls back.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void check(Payment payment) {
        if (payment.isSimulated()) {
            return;
        }
        // Held until the payment is committed, so that links opened together are counted one after the other.
        jdbc.sql("select pg_advisory_xact_lock(hashtext('checkout-prompts'), hashtext(:msisdn))")
                .param("msisdn", payment.getMsisdn()).query().listOfRows();
        Instant now = clock.instant();
        // The oldest of the last so many: once it leaves the window, there is room for one more.
        jdbc.sql("""
                select created_at from payments
                where msisdn = :msisdn and checkout_session_id is not null and not simulated
                  and status <> 'SUCCESSFUL' and id <> :id and created_at > :since
                order by created_at desc offset :before limit 1
                """)
                .param("msisdn", payment.getMsisdn())
                .param("id", payment.getId())
                .param("since", OffsetDateTime.ofInstant(now.minus(window), ZoneOffset.UTC))
                .param("before", most - 1)
                .query(OffsetDateTime.class)
                .optional()
                .ifPresent(oldest -> {
                    log.warn("Checkout session {}: prompt refused, its number was asked {} times within {}",
                            payment.getCheckoutSessionId(), most, window);
                    throw ApiException.forField(ErrorCode.CHECKOUT_NUMBER_LIMITED, "msisdn",
                            "This number was asked to pay too many times. Try again in "
                                    + wait(Duration.between(now, oldest.toInstant().plus(window)))
                                    + ", or use another number.");
                });
    }

    private static String wait(Duration left) {
        long minutes = Math.max(1, left.plusSeconds(59).toMinutes());
        return minutes == 1 ? "a minute" : minutes + " minutes";
    }
}
