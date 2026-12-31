package com.mobilemoney.gateway.accounting;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.accounting.fineract.FineractAccounts.Transaction;

/**
 * Which booking made which line of a merchant's Fineract account. A deposit or withdrawal carries the booking's key
 * as its external id; fee and VAT lines carry nothing, so their transaction ids are kept on the booking.
 */
@Service
public class BookingLines {

    /** What a line is of its booking. */
    public enum Part { AMOUNT, FEE, VAT }

    public enum Origin {
        /** A booking of the gateway made it. */
        GATEWAY,
        /** It looks like the fee or VAT of a booking whose lines are not known yet, or could not be told apart. */
        UNCLEAR,
        /** Not from the gateway: entered in Fineract by hand, or by another system. */
        OTHER
    }

    /** {@code bookingKey}, {@code kind} and {@code part} are null unless the origin is GATEWAY. */
    public record Source(Origin origin, String bookingKey, AccountingEntries.Kind kind, Part part) {}

    /** A posted booking whose fee or VAT line is not known. */
    record Unlinked(long id, AccountingEntries.Kind kind, long fee, long vat, long transactionId, Long feeTransactionId,
                    Long vatTransactionId) {}

    record Account(UUID merchantId, SavingsProduct product) {}

    private record Known(String key, AccountingEntries.Kind kind, Long tx, Long feeTx, Long vatTx) {
        Source source(Part part) {
            return new Source(Origin.GATEWAY, key, kind, part);
        }
    }

    private static final String UNLINKED = """
            status = 'POSTED' and ((fee > 0 and fee_transaction_id is null)
                                   or (vat > 0 and vat_transaction_id is null))
            """;

    private final JdbcClient jdbc;

    public BookingLines(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Where each of these lines of one merchant account comes from, by transaction id. */
    @Transactional(readOnly = true)
    public Map<Long, Source> sources(UUID merchantId, SavingsProduct product, List<Transaction> lines) {
        Map<Long, Source> found = new HashMap<>();
        if (lines.isEmpty()) {
            return found;
        }
        Set<Long> ids = new HashSet<>();
        Set<String> keys = new HashSet<>(Set.of("")); // never empty: "in ()" is not SQL
        for (Transaction t : lines) {
            ids.add(t.id());
            if (t.externalId() != null) {
                keys.add(t.externalId());
            }
        }
        List<Known> known = jdbc.sql("""
                        select booking_key, kind, fineract_transaction_id, fee_transaction_id, vat_transaction_id
                        from accounting_bookings
                        where merchant_id = :m and product = :p
                          and (booking_key in (:keys) or fineract_transaction_id in (:ids)
                               or fee_transaction_id in (:ids) or vat_transaction_id in (:ids))
                        """)
                .param("m", merchantId).param("p", product.name()).param("keys", keys).param("ids", ids)
                .query((rs, n) -> new Known(rs.getString("booking_key"),
                        AccountingEntries.Kind.valueOf(rs.getString("kind")),
                        (Long) rs.getObject("fineract_transaction_id"), (Long) rs.getObject("fee_transaction_id"),
                        (Long) rs.getObject("vat_transaction_id")))
                .list();
        Map<String, Source> byKey = new HashMap<>();
        Map<Long, Source> byId = new HashMap<>();
        for (Known k : known) {
            if (!k.kind().feeOnly()) {
                byKey.put(k.key(), k.source(Part.AMOUNT));
                putIfKnown(byId, k.tx(), k.source(Part.AMOUNT));
            }
            putIfKnown(byId, k.feeTx(), k.source(Part.FEE));
            putIfKnown(byId, k.vatTx(), k.source(Part.VAT));
        }
        Set<Long> unlinkedAmounts = unlinkedAmounts(merchantId, product);
        for (Transaction t : lines) {
            Source s = t.externalId() == null ? null : byKey.get(t.externalId());
            if (s == null) {
                s = byId.get(t.id());
            }
            if (s == null) {
                boolean maybe = t.charge() && unlinkedAmounts.contains(-t.amount());
                s = new Source(maybe ? Origin.UNCLEAR : Origin.OTHER, null, null, null);
            }
            found.put(t.id(), s);
        }
        return found;
    }

    private static void putIfKnown(Map<Long, Source> byId, Long id, Source s) {
        if (id != null) {
            byId.put(id, s);
        }
    }

    private Set<Long> unlinkedAmounts(UUID merchantId, SavingsProduct product) {
        Set<Long> amounts = new HashSet<>();
        jdbc.sql("select * from accounting_bookings where merchant_id = :m and product = :p and " + UNLINKED)
                .param("m", merchantId).param("p", product.name())
                .query(rs -> {
                    if (rs.getLong("fee") > 0 && rs.getObject("fee_transaction_id") == null) {
                        amounts.add(rs.getLong("fee"));
                    }
                    if (rs.getLong("vat") > 0 && rs.getObject("vat_transaction_id") == null) {
                        amounts.add(rs.getLong("vat"));
                    }
                });
        return amounts;
    }

    // --- finding the lines of bookings whose ids were not kept (BookingLinesJob) ---

    /** Accounts with bookings whose fee or VAT line is still to be looked for. */
    @Transactional(readOnly = true)
    List<Account> accountsToLink() {
        return jdbc.sql("select distinct merchant_id, product from accounting_bookings where not lines_unclear "
                        + "and fineract_transaction_id is not null and " + UNLINKED)
                .query((rs, n) -> new Account(rs.getObject("merchant_id", UUID.class),
                        SavingsProduct.valueOf(rs.getString("product"))))
                .list();
    }

    @Transactional(readOnly = true)
    List<Unlinked> unlinked(Account a) {
        return jdbc.sql("select * from accounting_bookings where merchant_id = :m and product = :p "
                        + "and not lines_unclear and fineract_transaction_id is not null and " + UNLINKED
                        + " order by fineract_transaction_id")
                .param("m", a.merchantId()).param("p", a.product().name())
                .query((rs, n) -> new Unlinked(rs.getLong("id"), AccountingEntries.Kind.valueOf(rs.getString("kind")),
                        rs.getLong("fee"), rs.getLong("vat"), rs.getLong("fineract_transaction_id"),
                        (Long) rs.getObject("fee_transaction_id"), (Long) rs.getObject("vat_transaction_id")))
                .list();
    }

    /** Transaction ids on the account that are already known to be some booking's line. */
    @Transactional(readOnly = true)
    Set<Long> linkedIds(Account a) {
        Set<Long> ids = new HashSet<>();
        jdbc.sql("""
                        select fineract_transaction_id, fee_transaction_id, vat_transaction_id
                        from accounting_bookings where merchant_id = :m and product = :p and status = 'POSTED'
                        """)
                .param("m", a.merchantId()).param("p", a.product().name())
                .query(rs -> {
                    for (int i = 1; i <= 3; i++) {
                        ids.add((Long) rs.getObject(i));
                    }
                });
        ids.removeIf(Objects::isNull);
        return ids;
    }

    @Transactional
    void link(long bookingId, Long feeTransactionId, Long vatTransactionId) {
        jdbc.sql("""
                        update accounting_bookings set fee_transaction_id = :fee, vat_transaction_id = :vat
                        where id = :id
                        """)
                .param("fee", feeTransactionId).param("vat", vatTransactionId).param("id", bookingId)
                .update();
    }

    @Transactional
    void markUnclear(long bookingId) {
        jdbc.sql("update accounting_bookings set lines_unclear = true where id = :id").param("id", bookingId).update();
    }

    /** The lines of a booking: null ids where the booking has no such amount. */
    record Match(Long feeTransactionId, Long vatTransactionId) {}

    /**
     * Finds a booking's fee and VAT among its account's lines ({@code lines}: oldest first). A booking is one
     * Fineract database transaction, so its charges come right after its deposit, fee then VAT (or, fee-only, the fee
     * right before the VAT). Anything but exactly that, with the right amount and date, is empty: never guessed.
     */
    static Optional<Match> match(Unlinked b, List<Transaction> lines, Collection<Long> linked) {
        int at = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).id() == b.transactionId()) {
                at = i;
            }
        }
        if (at < 0) {
            return Optional.empty();
        }
        Transaction anchor = lines.get(at);
        if (b.kind().feeOnly()) {
            // The known id is the VAT's (without VAT it is the fee's, and nothing is missing).
            return b.vat() > 0 && isCharge(lines, at - 1, b.fee(), anchor, linked)
                    ? Optional.of(new Match(lines.get(at - 1).id(), b.transactionId())) : Optional.empty();
        }
        Long fee = b.feeTransactionId();
        Long vat = b.vatTransactionId();
        int next = at + 1;
        if (b.fee() > 0) {
            if (fee == null) {
                if (!isCharge(lines, next, b.fee(), anchor, linked)) {
                    return Optional.empty();
                }
                fee = lines.get(next).id();
            }
            next++;
        }
        if (b.vat() > 0 && vat == null) {
            if (!isCharge(lines, next, b.vat(), anchor, linked)) {
                return Optional.empty();
            }
            vat = lines.get(next).id();
        }
        return Optional.of(new Match(fee, vat));
    }

    private static boolean isCharge(List<Transaction> lines, int i, long amount, Transaction anchor,
                                    Collection<Long> linked) {
        if (i < 0 || i >= lines.size()) {
            return false;
        }
        Transaction t = lines.get(i);
        return t.charge() && t.amount() == -amount && Objects.equals(t.date(), anchor.date())
                && !linked.contains(t.id());
    }
}
