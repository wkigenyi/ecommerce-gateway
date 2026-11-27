package com.mobilemoney.gateway.accounting.fineract;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;

/**
 * GL journal entries in Fineract (not on a merchant's account): Flutterwave's settlements to our bank and its fees.
 *
 * <p>Fineract 1.16.1 does not keep a journal entry's reference number unique (a repeat is a second entry), so an
 * entry is sent with its reference as the {@code Idempotency-Key}: a repeat within Fineract's cache is answered
 * from it. Before a retry the caller looks the entry up by its date and reference ({@link #find}), which also
 * covers a repeat after the cache has expired.
 */
public class FineractJournal {

    public enum Side { DEBIT, CREDIT }

    public record Line(GlAccount account, Side side, long amount) {}

    /** One line of an entry as Fineract has it. */
    public record EntryLine(String glCode, Side side, long amount, boolean reversed) {}

    private static final DateTimeFormatter QUERY_DATE = DateTimeFormatter.ISO_LOCAL_DATE;

    private final FineractClient fineract;

    public FineractJournal(FineractClient fineract) {
        this.fineract = fineract;
    }

    /** Posts the entry; returns Fineract's transaction id for it. */
    public String post(String reference, LocalDate date, String currency, String comments, List<Line> lines,
                       FineractCatalog catalog) {
        long debits = lines.stream().filter(l -> l.side() == Side.DEBIT).mapToLong(Line::amount).sum();
        long credits = lines.stream().filter(l -> l.side() == Side.CREDIT).mapToLong(Line::amount).sum();
        if (debits != credits || debits <= 0) {
            throw new IllegalArgumentException("Journal entry " + reference + " does not balance: debits " + debits
                    + ", credits " + credits);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("officeId", catalog.headOfficeId());
        body.put("transactionDate", FineractClient.date(date));
        body.put("dateFormat", FineractClient.DATE_FORMAT);
        body.put("locale", FineractClient.LOCALE);
        body.put("currencyCode", currency);
        body.put("referenceNumber", reference);
        body.put("comments", comments);
        body.put("debits", side(lines, Side.DEBIT, catalog));
        body.put("credits", side(lines, Side.CREDIT, catalog));
        JsonNode res = fineract.post("/journalentries", body, reference);
        String tx = res.path("transactionId").asString("");
        if (tx.isBlank()) {
            throw new FineractException("Fineract created journal entry " + reference + " but sent no transaction id",
                    500, res.toString());
        }
        return tx;
    }

    /** The transaction id of the entry with this reference on this date that is not reversed, if any. */
    public Optional<String> find(String reference, LocalDate date) {
        String day = QUERY_DATE.format(date);
        JsonNode res = fineract.get("/journalentries?manualEntriesOnly=true&fromDate=" + day + "&toDate=" + day
                + "&dateFormat=yyyy-MM-dd&locale=en&limit=1000");
        for (JsonNode e : res.path("pageItems")) {
            if (reference.equals(e.path("referenceNumber").asString()) && !e.path("reversed").asBoolean(false)) {
                return Optional.of(e.path("transactionId").asString());
            }
        }
        return Optional.empty();
    }

    /** The lines of a posted entry, as Fineract has them; empty when it has none. */
    public List<EntryLine> lines(String transactionId) {
        JsonNode res = fineract.get("/journalentries?transactionId=" + transactionId + "&limit=100");
        List<EntryLine> out = new ArrayList<>();
        for (JsonNode e : res.path("pageItems")) {
            out.add(new EntryLine(e.path("glAccountCode").asString(),
                    "DEBIT".equalsIgnoreCase(e.path("entryType").path("value").asString()) ? Side.DEBIT : Side.CREDIT,
                    Math.round(e.path("amount").asDouble()), e.path("reversed").asBoolean(false)));
        }
        return out;
    }

    private static List<Map<String, Object>> side(List<Line> lines, Side side, FineractCatalog catalog) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Line l : lines) {
            if (l.side() == side && l.amount() > 0) {
                out.add(Map.of("glAccountId", catalog.glAccount(l.account()), "amount", l.amount()));
            }
        }
        return out;
    }
}
