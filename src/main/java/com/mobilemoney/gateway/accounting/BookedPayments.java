package com.mobilemoney.gateway.accounting;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.Payment;

/**
 * Which payments count as money: in the books, balances, statements, invoices and reconciliation. Normally real
 * LIVE ones only.
 *
 * <p>On a test installation {@code gateway.accounting.book-test-payments} (BOOK_TEST_PAYMENTS) counts TEST and
 * simulated payments as well, so that everything after a payment can be tried before go-live. TEST payments made
 * before it was turned on are entered in the books at the next start. The balances are then not real money, so the
 * gateway refuses to start with it while a provider that moves real money is configured. Going live needs a new
 * gateway database and new books: turning the setting off does not take test money out of them.
 */
@Component
public class BookedPayments implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BookedPayments.class);

    private final boolean testPayments;
    private final GatewayProperties props;
    private final JdbcClient jdbc;

    public BookedPayments(@Value("${gateway.accounting.book-test-payments:false}") boolean testPayments,
                          GatewayProperties props, JdbcClient jdbc) {
        this.testPayments = testPayments;
        this.props = props;
        this.jdbc = jdbc;
        List<String> real = testPayments ? realMoney(props.providers()) : List.of();
        if (!real.isEmpty()) {
            throw new IllegalStateException("BOOK_TEST_PAYMENTS=true is for test installations only, but this gateway "
                    + "can move real money: " + String.join(", ", real) + ". Set it to false, and go live with a new "
                    + "gateway database and new books");
        }
    }

    /** Whether TEST payments are booked like LIVE ones (a test installation). */
    public boolean testPayments() {
        return testPayments;
    }

    public boolean includes(ApiEnvironment environment, boolean simulated) {
        return testPayments || environment == ApiEnvironment.LIVE && !simulated;
    }

    public boolean includes(Payment p) {
        return includes(p.getEnvironment(), p.isSimulated());
    }

    /** Whether what a merchant owes us stops new payments of this environment. */
    public boolean billingApplies(ApiEnvironment environment) {
        return testPayments || environment == ApiEnvironment.LIVE;
    }

    /** The same as {@link #includes(Payment)}, as an SQL condition on the payments table's alias. */
    public String sql(String alias) {
        return testPayments ? "(true)" : "(" + alias + ".environment = 'LIVE' and not " + alias + ".simulated)";
    }

    @Override
    public void run(ApplicationArguments args) {
        if (testPayments) {
            log.warn("BOOK_TEST_PAYMENTS is on: TEST payments are booked and count in balances, statements and "
                    + "payouts. For test installations only");
            int added = enterEarlierTestPayments();
            if (added > 0) {
                log.info("Entered {} earlier TEST payment(s) in the books", added);
            }
        } else if (jdbc.sql("""
                        select exists (select 1 from accounting_entries e join payments p on p.id = e.payment_id
                                       where p.environment = 'TEST' or p.simulated)
                        """).query(Boolean.class).single() && !realMoney(props.providers()).isEmpty()) {
            log.error("This gateway can move real money, but TEST payments are in its balances. Do not pay merchants "
                    + "from it: go live with a new gateway database and new books");
        }
    }

    /**
     * Entries for the successful TEST payments without one, as {@link AccountingEntries} records them, dated the day
     * they completed. A card payment refunded or disputed before is left out: that was recorded as not booked, so
     * the payment alone would leave the merchant too much.
     */
    int enterEarlierTestPayments() {
        return jdbc.sql("""
                        insert into accounting_entries (kind, merchant_id, product, payment_id, provider, provider_ref,
                                                        amount, fee, vat, currency, value_date, created_at)
                        select case when p.method = 'CARD' then 'CARD_PAYMENT'
                                    when p.account_mode = 'AGGREGATOR' then 'AGGREGATOR_PAYMENT'
                                    else 'DIRECT_PAYMENT_FEE' end,
                               p.merchant_id,
                               case when p.method = 'CARD' then 'MERCHANT_CARD'
                                    when p.account_mode = 'AGGREGATOR' then 'MERCHANT_SETTLEMENT'
                                    else 'MERCHANT_BILLING' end,
                               p.id, p.provider, p.provider_ref,
                               case when p.method = 'CARD' or p.account_mode = 'AGGREGATOR' then p.amount else 0 end,
                               coalesce(p.fee_amount, 0), coalesce(p.vat_amount, 0), p.currency,
                               (p.completed_at at time zone :zone)::date, now()
                        from payments p
                        where p.status = 'SUCCESSFUL' and p.completed_at is not null
                          and (p.environment = 'TEST' or p.simulated)
                          and (p.method = 'CARD' or p.account_mode = 'AGGREGATOR'
                               or coalesce(p.fee_amount, 0) + coalesce(p.vat_amount, 0) > 0)
                          and not exists (select 1 from card_refunds r where r.payment_id = p.id)
                          and not exists (select 1 from card_disputes d where d.payment_id = p.id)
                        order by p.completed_at
                        on conflict (payment_id) do nothing
                        """)
                .param("zone", AccountingEntries.tenantZone(props).getId())
                .update();
    }

    /** The configured providers that move real money, by their settings' names. */
    static List<String> realMoney(GatewayProperties.Providers providers) {
        List<String> real = new ArrayList<>();
        if (providers == null) {
            return real;
        }
        var mtn = providers.mtn();
        boolean payouts = providers.mtnDisbursement() != null && providers.mtnDisbursement().enabled();
        if (mtn != null && (mtn.enabled() || payouts) && !"sandbox".equalsIgnoreCase(mtn.targetEnvironment())) {
            real.add("MTN_TARGET_ENVIRONMENT=" + mtn.targetEnvironment());
        }
        var airtel = providers.airtel();
        if (airtel != null && airtel.enabled() && airtel.baseUrl() != null
                && !airtel.baseUrl().contains("openapiuat.airtel.")) {
            real.add("AIRTEL_BASE_URL=" + airtel.baseUrl());
        }
        var cards = providers.flutterwave();
        if (cards != null && cards.enabled() && cards.liveSecretKey() != null && !cards.liveSecretKey().isBlank()) {
            real.add("FLUTTERWAVE_LIVE_SECRET_KEY");
        }
        return real;
    }
}
