package com.mobilemoney.gateway.accounting;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.MerchantBalances.AccountBalance;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.settlement.SettlementBatches;

/**
 * Card money held in a merchant's card account, and the daily release of what may be paid out to its settlement
 * account (docs/accounting-design.md 10.7):
 *
 * <pre>
 * must stay = net card money of payments of the last H days (today included)              holdback
 *           + R% of the net card money of the D days before those, as far back as D days     reserve
 * release   = card balance − must stay, when positive
 * </pre>
 * <i>Net</i> is gross less our card fee and VAT; the card balance is the live one ({@link MerchantBalances}:
 * booked plus pending, so a release not in Fineract yet is already counted). Chargebacks and refunds lower the
 * balance, so they shrink or stop releases on their own. When the card account is overdrawn, a <b>cover</b> moves
 * money back from the settlement account, at most what is available there for payout.
 *
 * <p>At most one release or cover per merchant and day ({@link AccountingBookings#queueCardTransfer}), queued by the
 * posting job once the days before are closed.
 */
@Service
public class CardReleases {

    private static final Logger log = LoggerFactory.getLogger(CardReleases.class);

    /**
     * {@code balance}: the card account, live. {@code holdback} and {@code reserve}: what must stay of it now.
     * {@code releasable}: what the next release would move (0 when the account is overdrawn: {@code owed} is then
     * what the merchant owes, covered from its settlement balance as it allows).
     */
    public record Summary(String currency, long balance, long holdback, long reserve, long releasable, long owed,
                          CardTerms.EffectiveTerms terms, List<Transfer> recent) {}

    /** A release (card to settlement) or cover (settlement to card) and how far it is in Fineract. */
    public record Transfer(String key, AccountingEntries.Kind kind, LocalDate valueDate, long amount, String status,
                           Instant postedAt) {}

    private final JdbcClient jdbc;
    private final AccountingBookings bookings;
    private final MerchantBalances balances;
    private final CardTerms terms;
    private final SettlementBatches settlement;
    private final GatewayProperties props;
    private final Clock clock;

    public CardReleases(JdbcClient jdbc, AccountingBookings bookings, MerchantBalances balances, CardTerms terms,
                        SettlementBatches settlement, GatewayProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.props = props;
        this.clock = clock;
        this.bookings = bookings;
        this.balances = balances;
        this.terms = terms;
        this.settlement = settlement;
    }

    /**
     * Queues today's release or cover for every merchant with an open card account that has none for today yet.
     * Returns how many were queued.
     */
    public int queueDue(LocalDate today) {
        List<UUID> merchants = jdbc.sql("""
                        select a.merchant_id from fineract_merchant_accounts a
                        where a.product = 'MERCHANT_CARD' and a.status = 'OPEN'
                          and not exists (select 1 from accounting_bookings b
                                          where b.merchant_id = a.merchant_id and b.value_date = :day
                                            and b.kind in ('CARD_RELEASE', 'CARD_COVER'))
                        order by a.merchant_id
                        """)
                .param("day", Date.valueOf(today))
                .query(UUID.class).list();
        int queued = 0;
        for (UUID m : merchants) {
            try {
                if (queue(m, today)) {
                    queued++;
                }
            } catch (RuntimeException e) {
                // One merchant's problem must not hold up the others' releases or anyone's bookings.
                log.error("Card release for merchant {} on {} not queued", m, today, e);
            }
        }
        return queued;
    }

    /** Not transactional itself: the release or cover is queued atomically by AccountingBookings. */
    boolean queue(UUID merchantId, LocalDate today) {
        Summary s = summary(merchantId, today, false);
        if (s.releasable() > 0) {
            return bookings.queueCardTransfer(merchantId, true, s.releasable(), s.currency(), today).isPresent();
        }
        if (s.owed() > 0) {
            long cover = Math.min(s.owed(), settlement.available(merchantId));
            if (cover > 0) {
                return bookings.queueCardTransfer(merchantId, false, cover, s.currency(), today).isPresent();
            }
        }
        return false;
    }

    /** Today in the Fineract tenant zone. */
    public LocalDate today() {
        return LocalDate.now(clock.withZone(AccountingEntries.tenantZone(props)));
    }

    /** The merchant's card money as of {@code today}, with its latest releases and covers. */
    @Transactional(readOnly = true)
    public Summary summary(UUID merchantId, LocalDate today) {
        return summary(merchantId, today, true);
    }

    private Summary summary(UUID merchantId, LocalDate today, boolean withRecent) {
        AccountBalance card = balances.forMerchant(merchantId).stream()
                .filter(b -> b.product() == SavingsProduct.MERCHANT_CARD)
                .findFirst().orElse(null);
        long balance = card == null ? 0 : card.balance();
        String currency = card == null ? "UGX" : card.currency();
        CardTerms.EffectiveTerms effective = terms.effective(merchantId);
        CardTerms.Terms t = effective.terms();
        LocalDate heldFrom = today.minusDays(t.holdbackDays() - 1L);
        LocalDate reserveFrom = today.minusDays(Math.max(t.reserveDays(), t.holdbackDays()) - 1L);
        var sums = jdbc.sql("""
                        select coalesce(sum(amount - fee - vat) filter (where value_date >= :heldFrom), 0) as held,
                               coalesce(sum(amount - fee - vat) filter (where value_date < :heldFrom
                                                                          and value_date >= :reserveFrom), 0) as base
                        from accounting_entries
                        where merchant_id = :m and kind = 'CARD_PAYMENT' and value_date >= :reserveFrom
                        """)
                .param("m", merchantId).param("heldFrom", Date.valueOf(heldFrom))
                .param("reserveFrom", Date.valueOf(reserveFrom))
                .query((rs, n) -> new long[] {rs.getLong("held"), rs.getLong("base")})
                .single();
        long holdback = sums[0];
        long reserve = t.reserveDays() < t.holdbackDays() ? 0 : percentOf(sums[1], t.reserveBps());
        long releasable = Math.max(0, balance - holdback - reserve);
        long owed = Math.max(0, -balance);
        List<Transfer> recent = withRecent ? recent(merchantId) : List.of();
        return new Summary(currency, balance, holdback, reserve, releasable, owed, effective, recent);
    }

    private List<Transfer> recent(UUID merchantId) {
        return jdbc.sql("""
                        select booking_key, kind, value_date, amount, status, posted_at from accounting_bookings
                        where merchant_id = :m and kind in ('CARD_RELEASE', 'CARD_COVER')
                        order by value_date desc, id desc limit 30
                        """)
                .param("m", merchantId)
                .query((rs, n) -> {
                    var posted = rs.getTimestamp("posted_at");
                    return new Transfer(rs.getString("booking_key"),
                            AccountingEntries.Kind.valueOf(rs.getString("kind")),
                            rs.getDate("value_date").toLocalDate(), rs.getLong("amount"),
                            transferStatus(rs.getString("booking_key"), rs.getString("status")),
                            posted == null ? null : posted.toInstant());
                })
                .list();
    }

    /** A transfer is done once its deposit half is posted too. */
    private String transferStatus(String key, String outStatus) {
        if (!"POSTED".equals(outStatus)) {
            return outStatus;
        }
        String in = jdbc.sql("select status from accounting_bookings where booking_key = :k")
                .param("k", key + "-in").query(String.class).optional().orElse("PENDING");
        return "POSTED".equals(in) ? "POSTED" : "DEAD".equals(in) ? "DEAD" : "HALF_WAY";
    }

    /** {@code bps} basis points of {@code value}, rounded half up to a whole shilling. */
    static long percentOf(long value, int bps) {
        return BigDecimal.valueOf(value).multiply(BigDecimal.valueOf(bps))
                .divide(BigDecimal.valueOf(10_000), 0, RoundingMode.HALF_UP).longValueExact();
    }
}
