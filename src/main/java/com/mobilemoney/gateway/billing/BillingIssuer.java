package com.mobilemoney.gateway.billing;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.accounting.BookedPayments;
import com.mobilemoney.gateway.common.contact.ContactDetails;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.id.Ids;

/** Our own business and bank details, as printed on merchants' invoices. An admin sets them; each change is kept. */
@Service
public class BillingIssuer {

    private static final Logger log = LoggerFactory.getLogger(BillingIssuer.class);

    /** Any may be null until it is known. {@code paymentNote}: other ways to pay, such as a mobile money number. */
    public record Details(String legalName, String address, String tin, String email, String phone, String bankName,
                          String bankBranch, String accountName, String accountNumber, String paymentNote) {

        static final Details NONE = new Details(null, null, null, null, null, null, null, null, null, null);

        /**
         * What an invoice cannot go out without: names of fields, {@code payment} for a way to pay. A masked TIN
         * counts as missing, but on a test installation ({@code test}).
         */
        @JsonIgnore
        public List<String> missing(boolean test) {
            List<String> missing = new ArrayList<>();
            if (legalName == null) {
                missing.add("legalName");
            }
            if (address == null) {
                missing.add("address");
            }
            if (tin == null || !test && !tin.matches("\\d{10}")) {
                missing.add("tin");
            }
            if (!hasBank() && paymentNote == null) {
                missing.add("payment");
            }
            return missing;
        }

        @JsonIgnore
        public boolean hasBank() {
            return bankName != null && accountName != null && accountNumber != null;
        }
    }

    public record View(Details details, List<String> missing, Instant updatedAt, String updatedBy) {}

    /** {@code before} is null for the first one. */
    public record Change(UUID id, Details before, Details after, String changedBy, Instant changedAt) {}

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;
    private final BookedPayments booked;

    public BillingIssuer(JdbcClient jdbc, JsonMapper json, Clock clock, BookedPayments booked) {
        this.booked = booked;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public View view() {
        return jdbc.sql("select details, updated_at, updated_by from billing_issuer")
                .query((rs, n) -> {
                    Details d = json.readValue(rs.getString("details"), Details.class);
                    return new View(d, missing(d), rs.getTimestamp("updated_at").toInstant(),
                            rs.getString("updated_by"));
                })
                .optional().orElse(new View(Details.NONE, missing(Details.NONE), null, null));
    }

    List<String> missing(Details d) {
        return d.missing(booked.testPayments());
    }

    public Details details() {
        return view().details();
    }

    /** Replaces them all; a blank one is cleared. Invoices whose details are fixed keep the old ones. */
    @Transactional
    public View set(Details d, String who) {
        Details next = new Details(text(d.legalName()), text(d.address()), ownTin(d.tin()),
                ContactDetails.email("email", d.email()), text(d.phone()), text(d.bankName()), text(d.bankBranch()),
                text(d.accountName()), text(d.accountNumber()), text(d.paymentNote()));
        boolean anyBank = next.bankName() != null || next.accountName() != null || next.accountNumber() != null
                || next.bankBranch() != null;
        if (anyBank && !next.hasBank()) {
            throw ApiException.invalidField(next.bankName() == null ? "bankName" : next.accountName() == null
                    ? "accountName" : "accountNumber", "is needed for merchants to pay by bank");
        }
        jdbc.sql("select pg_advisory_xact_lock(hashtext('billing-issuer'))").query().listOfRows();
        View before = view();
        if (next.equals(before.details())) {
            return before;
        }
        Timestamp now = Timestamp.from(clock.instant());
        String value = json.writeValueAsString(next);
        jdbc.sql("""
                        insert into billing_issuer (id, details, updated_at, updated_by) values (1, :d, :now, :who)
                        on conflict (id) do update set details = excluded.details, updated_at = excluded.updated_at,
                            updated_by = excluded.updated_by
                        """)
                .param("d", value).param("now", now).param("who", who).update();
        jdbc.sql("""
                        insert into billing_issuer_changes (id, old_value, new_value, changed_by, changed_at)
                        values (:id, :old, :new, :who, :now)
                        """)
                .param("id", Ids.newId())
                .param("old", before.updatedAt() == null ? null : json.writeValueAsString(before.details()))
                .param("new", value).param("who", who).param("now", now).update();
        log.info("Our details on invoices were changed by {}", who);
        return view();
    }

    /** Newest first. */
    @Transactional(readOnly = true)
    public List<Change> changes(int limit) {
        return jdbc.sql("select * from billing_issuer_changes order by changed_at desc, id desc limit :limit")
                .param("limit", limit)
                .query((rs, n) -> {
                    String old = rs.getString("old_value");
                    return new Change(rs.getObject("id", UUID.class),
                            old == null ? null : json.readValue(old, Details.class),
                            json.readValue(rs.getString("new_value"), Details.class), rs.getString("changed_by"),
                            rs.getTimestamp("changed_at").toInstant());
                })
                .list();
    }

    /** Trimmed, or null when blank. */
    static String text(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    /** Ours may be masked (X or * for digits) until the real one is entered. */
    private static String ownTin(String raw) {
        String tin = raw == null ? "" : raw.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        return tin.matches("[\\dX*]{10}") ? tin : tin("tin", raw);
    }

    /** A Ugandan taxpayer number, 10 digits, or null when blank. */
    static String tin(String field, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String tin = raw.replaceAll("[\\s-]", "");
        if (!tin.matches("\\d{10}")) {
            throw ApiException.invalidField(field, "must be a TIN of 10 digits");
        }
        return tin;
    }
}
