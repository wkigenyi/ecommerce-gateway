package com.mobilemoney.gateway.accounting;

import java.nio.ByteBuffer;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.AccountingEntries.Kind;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.accounting.fineract.FineractPoster;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * The outbox of bookings to send to Fineract (table {@code accounting_bookings}): each one is a day of
 * {@link AccountingEntries} for one merchant account and provider, sent as one batch (deposit, fee, VAT).
 *
 * <p>Booking per day rather than per payment keeps Fineract fast: it re-reads an account's whole history on every
 * new transaction, so one transaction per payment slows each booking down as the account grows
 * (docs/accounting-design.md, Q3).
 */
@Service
public class AccountingBookings {

    private static final Logger log = LoggerFactory.getLogger(AccountingBookings.class);
    private static final int MAX_ERROR = 500;
    private static final DateTimeFormatter KEY_DATE = DateTimeFormatter.BASIC_ISO_DATE;

    public enum Status { PENDING, POSTED, DEAD }

    public record Booking(long id, String key, Kind kind, UUID merchantId, SavingsProduct product,
                          ProviderCode provider, LocalDate valueDate, int seq, int paymentCount, long amount, long fee,
                          long vat, String currency, Status status, int attempts, Instant nextAttemptAt,
                          String lastError, Long fineractTransactionId, Instant createdAt, Instant postedAt,
                          PaymentChannel channel, String receipt) {}

    private record Group(UUID merchantId, String product, String kind, String channel, LocalDate valueDate,
                         String currency) {}

    private final JdbcClient jdbc;
    private final Clock clock;

    public AccountingBookings(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Groups the entries of every day before {@code before} that are not booked yet into bookings, one per merchant
     * account, provider (fee-only bookings have none) and day. A payment that arrives after its day was closed
     * goes into a further booking for that day ({@code seq} 2, 3, ...). Returns how many bookings were created.
     */
    @Transactional
    public int closeDays(LocalDate before) {
        List<Group> groups = jdbc.sql("""
                        select merchant_id, product, kind,
                               case when kind in ('AGGREGATOR_PAYMENT', 'CARD_PAYMENT') then provider else '' end
                                   as channel,
                               value_date, currency
                        from accounting_entries
                        where booking_id is null and value_date < :before
                        group by 1, 2, 3, 4, 5, 6
                        order by value_date, merchant_id, product, channel, currency
                        """)
                .param("before", Date.valueOf(before))
                .query((rs, n) -> new Group(rs.getObject("merchant_id", UUID.class), rs.getString("product"),
                        rs.getString("kind"), rs.getString("channel"), rs.getDate("value_date").toLocalDate(),
                        rs.getString("currency")))
                .list();
        Timestamp now = Timestamp.from(clock.instant());
        for (Group g : groups) {
            int seq = jdbc.sql("""
                            select coalesce(max(seq), 0) + 1 from accounting_bookings
                            where merchant_id = :m and product = :product and kind = :kind
                              and coalesce(provider, '') = :channel and value_date = :day
                            """)
                    .param("m", g.merchantId()).param("product", g.product()).param("kind", g.kind())
                    .param("channel", g.channel()).param("day", Date.valueOf(g.valueDate()))
                    .query(Integer.class).single();
            String key = key(g.merchantId(), SavingsProduct.valueOf(g.product()), g.channel(), g.valueDate(), seq);
            long id = jdbc.sql("""
                            insert into accounting_bookings (booking_key, kind, merchant_id, product, provider,
                                                             value_date, seq, payment_count, amount, fee, vat,
                                                             currency, status, next_attempt_at, created_at)
                            values (:key, :kind, :m, :product, nullif(:channel, ''), :day, :seq, 0, 0, 0, 0,
                                    :currency, 'PENDING', :now, :now)
                            returning id
                            """)
                    .param("key", key).param("kind", g.kind()).param("m", g.merchantId())
                    .param("product", g.product()).param("channel", g.channel())
                    .param("day", Date.valueOf(g.valueDate())).param("seq", seq).param("currency", g.currency())
                    .param("now", now)
                    .query(Long.class).single();
            jdbc.sql("""
                            update accounting_entries set booking_id = :id
                            where booking_id is null and merchant_id = :m and product = :product and kind = :kind
                              and (case when kind in ('AGGREGATOR_PAYMENT', 'CARD_PAYMENT') then provider else '' end)
                                  = :channel
                              and value_date = :day and currency = :currency
                            """)
                    .param("id", id).param("m", g.merchantId()).param("product", g.product())
                    .param("kind", g.kind()).param("channel", g.channel()).param("day", Date.valueOf(g.valueDate()))
                    .param("currency", g.currency())
                    .update();
            jdbc.sql("""
                            update accounting_bookings b
                            set payment_count = t.n, amount = t.amount, fee = t.fee, vat = t.vat
                            from (select count(*) as n, sum(amount) as amount, sum(fee) as fee, sum(vat) as vat
                                  from accounting_entries where booking_id = :id) t
                            where b.id = :id
                            """)
                    .param("id", id)
                    .update();
            log.info("Closed {}: {} for Fineract", key, byId(id).map(b -> b.paymentCount() + " payment(s), amount "
                    + b.amount() + ", fee " + b.fee() + ", VAT " + b.vat()).orElse("?"));
        }
        return groups.size();
    }

    /**
     * Queues money a merchant paid towards its fees: a deposit to its billing account, due now. The key is
     * {@code ip-<payment id, base64url>}. Returns the booking id.
     */
    @Transactional
    public long queueInvoicePayment(UUID invoicePaymentId, UUID merchantId, long amount, String currency,
                                    PaymentChannel channel, String receipt, LocalDate day) {
        Timestamp now = Timestamp.from(clock.instant());
        return jdbc.sql("""
                        insert into accounting_bookings (booking_key, kind, merchant_id, product, value_date, seq,
                                                         payment_count, amount, fee, vat, currency, status,
                                                         next_attempt_at, created_at, channel, receipt)
                        values (:key, 'INVOICE_PAYMENT', :m, 'MERCHANT_BILLING', :day, 1, 0, :amount, 0, 0,
                                :currency, 'PENDING', :now, :now, :channel, :receipt)
                        returning id
                        """)
                .param("key", "ip-" + base64(invoicePaymentId)).param("m", merchantId).param("day", Date.valueOf(day))
                .param("amount", amount).param("currency", currency).param("now", now)
                .param("channel", channel.name()).param("receipt", receipt)
                .query(Long.class).single();
    }

    /**
     * Queues a payout to an AGGREGATOR merchant: a withdrawal from its settlement account, due now. The key is
     * {@code po-<payout line id, base64url>}. Returns the booking id.
     */
    @Transactional
    public long queuePayout(UUID payoutLineId, UUID merchantId, long amount, String currency, PaymentChannel channel,
                            String receipt, LocalDate day) {
        Timestamp now = Timestamp.from(clock.instant());
        return jdbc.sql("""
                        insert into accounting_bookings (booking_key, kind, merchant_id, product, value_date, seq,
                                                         payment_count, amount, fee, vat, currency, status,
                                                         next_attempt_at, created_at, channel, receipt)
                        values (:key, 'PAYOUT', :m, 'MERCHANT_SETTLEMENT', :day, 1, 0, :amount, 0, 0,
                                :currency, 'PENDING', :now, :now, :channel, :receipt)
                        returning id
                        """)
                .param("key", "po-" + base64(payoutLineId)).param("m", merchantId).param("day", Date.valueOf(day))
                .param("amount", amount).param("currency", currency).param("now", now)
                .param("channel", channel.name()).param("receipt", receipt)
                .query(Long.class).single();
    }

    /**
     * Queues a card release (card account to settlement account, {@code rl-<yyyymmdd>-<merchant>}) or a cover (the
     * other way, {@code cv-...}): a withdrawal, then a deposit of the same amount that is only sent once the
     * withdrawal is POSTED (Fineract does not roll back a withdrawal in a batch, so they cannot be one). At most one
     * of each per merchant and day; returns the withdrawal's id, or empty when there already is one for the day.
     */
    @Transactional
    public Optional<Long> queueCardTransfer(UUID merchantId, boolean release, long amount, String currency,
                                            LocalDate day) {
        String key = (release ? "rl-" : "cv-") + KEY_DATE.format(day) + "-" + base64(merchantId);
        SavingsProduct from = release ? SavingsProduct.MERCHANT_CARD : SavingsProduct.MERCHANT_SETTLEMENT;
        SavingsProduct to = release ? SavingsProduct.MERCHANT_SETTLEMENT : SavingsProduct.MERCHANT_CARD;
        Kind out = release ? Kind.CARD_RELEASE : Kind.CARD_COVER;
        Kind in = release ? Kind.CARD_RELEASE_IN : Kind.CARD_COVER_IN;
        Timestamp now = Timestamp.from(clock.instant());
        Long outId = jdbc.sql("""
                        insert into accounting_bookings (booking_key, kind, merchant_id, product, value_date, seq,
                                                         payment_count, amount, fee, vat, currency, status,
                                                         next_attempt_at, created_at, channel, receipt)
                        values (:key, :kind, :m, :product, :day, 1, 0, :amount, 0, 0, :currency, 'PENDING', :now,
                                :now, 'CARD_RELEASE', :receipt)
                        on conflict (booking_key) do nothing
                        returning id
                        """)
                .param("key", key).param("kind", out.name()).param("m", merchantId).param("product", from.name())
                .param("day", Date.valueOf(day)).param("amount", amount).param("currency", currency)
                .param("now", now).param("receipt", release ? "Card release" : "Card cover")
                .query(Long.class).optional().orElse(null);
        if (outId == null) {
            return Optional.empty();
        }
        jdbc.sql("""
                        insert into accounting_bookings (booking_key, kind, merchant_id, product, value_date, seq,
                                                         payment_count, amount, fee, vat, currency, status,
                                                         next_attempt_at, created_at, channel, receipt,
                                                         after_booking_id)
                        values (:key, :kind, :m, :product, :day, 1, 0, :amount, 0, 0, :currency, 'PENDING', :now,
                                :now, 'CARD_RELEASE', :receipt, :after)
                        """)
                .param("key", key + "-in").param("kind", in.name()).param("m", merchantId)
                .param("product", to.name()).param("day", Date.valueOf(day)).param("amount", amount)
                .param("currency", currency).param("now", now)
                .param("receipt", release ? "Card release" : "Card cover").param("after", outId)
                .update();
        log.info("Queued {} of {} for merchant {}", key, amount, merchantId);
        return Optional.of(outId);
    }

    /**
     * Queues one booking that has no payments behind it (a refund, a chargeback and its fee or reversal, a
     * write-off), due now. {@code after}: a booking that must be POSTED first, or null. Returns its id.
     */
    @Transactional
    public long queueSingle(String key, Kind kind, UUID merchantId, SavingsProduct product, long amount, long fee,
                            String currency, PaymentChannel channel, String receipt, LocalDate day, Long after) {
        Timestamp now = Timestamp.from(clock.instant());
        long id = jdbc.sql("""
                        insert into accounting_bookings (booking_key, kind, merchant_id, product, value_date, seq,
                                                         payment_count, amount, fee, vat, currency, status,
                                                         next_attempt_at, created_at, channel, receipt,
                                                         after_booking_id)
                        values (:key, :kind, :m, :product, :day, 1, 0, :amount, :fee, 0, :currency, 'PENDING', :now,
                                :now, :channel, :receipt, :after)
                        returning id
                        """)
                .param("key", key).param("kind", kind.name()).param("m", merchantId)
                .param("product", product.name()).param("day", Date.valueOf(day)).param("amount", amount)
                .param("fee", fee).param("currency", currency).param("now", now)
                .param("channel", channel == null ? null : channel.name()).param("receipt", receipt)
                .param("after", after)
                .query(Long.class).single();
        log.info("Queued {} ({}, amount {}, fee {}) for merchant {}", key, kind, amount, fee, merchantId);
        return id;
    }

    /** A short key part for an id: base64url of its 16 bytes (22 characters). */
    public static String shortId(UUID id) {
        return base64(id);
    }

    /**
     * The booking's key: {@code <yyyymmdd>-<S|B|C><M|A|W|F><seq>-<merchant id, base64url>}, e.g.
     * {@code 20261121-SM1-AaIC_We3ffKmQqy-WeoY5Q} (settlement, MTN, first booking of the day). Product: settlement,
     * billing or card. Provider: MTN, Airtel, Flutterwave (W, since F is fee-only). Short because Fineract keeps an
     * {@code Idempotency-Key} (this key plus a step such as {@code :deposit}) in 50 characters.
     */
    public static String key(UUID merchantId, SavingsProduct product, String provider, LocalDate day, int seq) {
        String p = switch (product) {
            case MERCHANT_SETTLEMENT -> "S";
            case MERCHANT_BILLING -> "B";
            case MERCHANT_CARD -> "C";
        };
        String channel = provider == null || provider.isEmpty() ? "F"
                : provider.equals(ProviderCode.FLUTTERWAVE.name()) ? "W" : provider.substring(0, 1);
        return KEY_DATE.format(day) + "-" + p + channel + seq + "-" + base64(merchantId);
    }

    private static String base64(UUID id) {
        ByteBuffer bytes = ByteBuffer.allocate(16).putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.array());
    }

    @Transactional(readOnly = true)
    public List<Booking> due(int limit) {
        return jdbc.sql("""
                        select b.* from accounting_bookings b
                        where b.status = 'PENDING' and b.next_attempt_at <= :now
                          -- in order per account: not while an older booking for it waits for a retry
                          and not exists (select 1 from accounting_bookings o
                                          where o.merchant_id = b.merchant_id and o.product = b.product
                                            and o.status = 'PENDING' and o.id < b.id and o.next_attempt_at > :now)
                          -- the deposit half of a release or cover: only once its withdrawal is in Fineract
                          and (b.after_booking_id is null
                               or exists (select 1 from accounting_bookings w
                                          where w.id = b.after_booking_id and w.status = 'POSTED'))
                        order by b.id limit :limit
                        """)
                .param("now", Timestamp.from(clock.instant()))
                .param("limit", limit)
                .query(AccountingBookings::row)
                .list();
    }

    @Transactional(readOnly = true)
    public Optional<Booking> byId(long id) {
        return jdbc.sql("select * from accounting_bookings where id = :id")
                .param("id", id)
                .query(AccountingBookings::row)
                .optional();
    }

    @Transactional(readOnly = true)
    public long countByStatus(Status status) {
        return jdbc.sql("select count(*) from accounting_bookings where status = :s")
                .param("s", status.name())
                .query(Long.class)
                .single();
    }

    @Transactional
    public void markPosted(long id, FineractPoster.Posted tx) {
        jdbc.sql("""
                        update accounting_bookings
                        set status = 'POSTED', attempts = attempts + 1, last_error = null,
                            fineract_transaction_id = :tx, fee_transaction_id = :feeTx,
                            vat_transaction_id = :vatTx, posted_at = :now
                        where id = :id
                        """)
                .param("tx", tx.transactionId())
                .param("feeTx", tx.feeTransactionId())
                .param("vatTx", tx.vatTransactionId())
                .param("now", Timestamp.from(clock.instant()))
                .param("id", id)
                .update();
    }

    /** Not sent yet for a reason that is not the booking's fault (e.g. the account is still opening). */
    @Transactional
    public void defer(long id, String reason, Instant nextAttemptAt) {
        jdbc.sql("update accounting_bookings set last_error = :reason, next_attempt_at = :next where id = :id")
                .param("reason", truncate(reason))
                .param("next", Timestamp.from(nextAttemptAt))
                .param("id", id)
                .update();
    }

    /** A failed attempt: retried at {@code nextAttemptAt}, or given up (DEAD) when that is null. */
    @Transactional
    public void markAttemptFailed(long id, String error, Instant nextAttemptAt) {
        jdbc.sql("""
                        update accounting_bookings
                        set status = :status, attempts = attempts + 1, last_error = :error,
                            next_attempt_at = coalesce(:next, next_attempt_at)
                        where id = :id
                        """)
                .param("status", nextAttemptAt == null ? Status.DEAD.name() : Status.PENDING.name())
                .param("error", truncate(error))
                .param("next", nextAttemptAt == null ? null : Timestamp.from(nextAttemptAt))
                .param("id", id)
                .update();
    }

    /** Puts a DEAD booking back in the queue, due now. Returns whether it was DEAD. */
    @Transactional
    public boolean retryDead(long id) {
        return jdbc.sql("""
                        update accounting_bookings set status = 'PENDING', attempts = 0, next_attempt_at = :now
                        where id = :id and status = 'DEAD'
                        """)
                .param("now", Timestamp.from(clock.instant()))
                .param("id", id)
                .update() > 0;
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= MAX_ERROR ? s : s.substring(0, MAX_ERROR);
    }

    static Booking row(ResultSet rs, int n) throws SQLException {
        Timestamp posted = rs.getTimestamp("posted_at");
        String provider = rs.getString("provider");
        String channel = rs.getString("channel");
        return new Booking(rs.getLong("id"), rs.getString("booking_key"), Kind.valueOf(rs.getString("kind")),
                rs.getObject("merchant_id", UUID.class), SavingsProduct.valueOf(rs.getString("product")),
                provider == null ? null : ProviderCode.valueOf(provider), rs.getDate("value_date").toLocalDate(),
                rs.getInt("seq"), rs.getInt("payment_count"), rs.getLong("amount"), rs.getLong("fee"),
                rs.getLong("vat"), rs.getString("currency"), Status.valueOf(rs.getString("status")),
                rs.getInt("attempts"), rs.getTimestamp("next_attempt_at").toInstant(), rs.getString("last_error"),
                (Long) rs.getObject("fineract_transaction_id"), rs.getTimestamp("created_at").toInstant(),
                posted == null ? null : posted.toInstant(), channel == null ? null : PaymentChannel.valueOf(channel),
                rs.getString("receipt"));
    }
}
