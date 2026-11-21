package com.mobilemoney.gateway.ledger;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentFinalized;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.payment.PaymentStatus;

/**
 * What the platform owes each AGGREGATOR merchant: money collected into the platform's provider accounts on
 * their behalf. DIRECT merchants are paid straight into their own accounts, so they have no ledger.
 *
 * <p>A CREDIT is written for each successful LIVE aggregator payment, in the same transaction as the status
 * change; {@code payment_id} is unique, so a payment is credited at most once. DEBITs (settlements, refunds)
 * are reserved for later.
 */
@Service
public class LedgerService {

    private static final Logger log = LoggerFactory.getLogger(LedgerService.class);

    public enum EntryType { CREDIT, DEBIT }

    public record Entry(long id, UUID merchantId, UUID paymentId, EntryType entryType, long amount,
                        String currency, String description, Instant createdAt) {}

    /** {@code balance} = credits - debits, in whole currency units. */
    public record Balance(String currency, long credits, long debits, long balance) {}

    private final JdbcClient jdbc;
    private final PaymentRepository payments;
    private final Clock clock;

    public LedgerService(JdbcClient jdbc, PaymentRepository payments, Clock clock) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.clock = clock;
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onPaymentFinalized(PaymentFinalized event) {
        if (event.status() != PaymentStatus.SUCCESSFUL) {
            return;
        }
        Payment p = payments.findById(event.paymentId()).orElseThrow();
        if (!creditable(p)) {
            return;
        }
        int inserted = jdbc.sql("""
                        insert into ledger_entries (merchant_id, payment_id, entry_type, amount, currency, description,
                                                    created_at)
                        values (:merchantId, :paymentId, 'CREDIT', :amount, :currency, :description, :createdAt)
                        on conflict (payment_id) do nothing
                        """)
                .param("merchantId", p.getMerchantId())
                .param("paymentId", p.getId())
                .param("amount", p.getAmount())
                .param("currency", p.getCurrency())
                .param("description", truncate("Payment " + p.getMerchantReference()))
                .param("createdAt", Timestamp.from(clock.instant()))
                .update();
        if (inserted == 1) {
            log.info("Ledger CREDIT {} {} for merchant {} (payment {})", p.getAmount(), p.getCurrency(),
                    p.getMerchantId(), p.getId());
        }
    }

    /** Only real money collected into platform accounts is owed to the merchant. */
    public static boolean creditable(Payment p) {
        return p.getAccountMode() == AccountMode.AGGREGATOR && p.getEnvironment() == ApiEnvironment.LIVE
                && !p.isSimulated();
    }

    public List<Balance> balances(UUID merchantId) {
        return jdbc.sql("""
                        select currency,
                               coalesce(sum(amount) filter (where entry_type = 'CREDIT'), 0) as credits,
                               coalesce(sum(amount) filter (where entry_type = 'DEBIT'), 0)  as debits
                        from ledger_entries where merchant_id = :merchantId
                        group by currency order by currency
                        """)
                .param("merchantId", merchantId)
                .query((rs, i) -> {
                    long credits = rs.getLong("credits");
                    long debits = rs.getLong("debits");
                    return new Balance(rs.getString("currency"), credits, debits, credits - debits);
                })
                .list();
    }

    public List<Entry> entries(UUID merchantId, int limit, int offset) {
        return jdbc.sql("""
                        select id, merchant_id, payment_id, entry_type, amount, currency, description, created_at
                        from ledger_entries where merchant_id = :merchantId
                        order by id desc limit :limit offset :offset
                        """)
                .param("merchantId", merchantId)
                .param("limit", limit)
                .param("offset", offset)
                .query((rs, i) -> new Entry(rs.getLong("id"), rs.getObject("merchant_id", UUID.class),
                        rs.getObject("payment_id", UUID.class), EntryType.valueOf(rs.getString("entry_type")),
                        rs.getLong("amount"), rs.getString("currency"), rs.getString("description"),
                        rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    private static String truncate(String s) {
        return s.length() <= 255 ? s : s.substring(0, 255);
    }
}
