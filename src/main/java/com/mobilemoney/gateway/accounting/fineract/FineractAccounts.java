package com.mobilemoney.gateway.accounting.fineract;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import tools.jackson.databind.JsonNode;

/** Reads merchant savings accounts in Fineract: the balance, and the transactions for admins. */
public class FineractAccounts {

    /** One Fineract savings transaction. {@code amount} is signed: credits positive, debits negative. */
    public record Transaction(long id, LocalDate date, String type, long amount, long runningBalance,
                              String externalId, String paymentType, String receiptNumber, boolean reversed) {}

    public record TransactionPage(long total, List<Transaction> items) {}

    private final FineractClient fineract;

    public FineractAccounts(FineractClient fineract) {
        this.fineract = fineract;
    }

    /** The account balance (negative when overdrawn: fees a DIRECT merchant owes). */
    public long balance(long accountId) {
        JsonNode summary = fineract.get("/savingsaccounts/" + accountId).path("summary");
        if (!summary.has("accountBalance")) {
            throw new FineractException("Fineract account " + accountId + " has no balance in its summary", 500, "");
        }
        return whole(summary.path("accountBalance"));
    }

    /** Newest first. */
    public TransactionPage transactions(long accountId, int offset, int limit) {
        JsonNode page = fineract.get("/savingsaccounts/" + accountId + "/transactions/search?offset=" + offset
                + "&limit=" + limit + "&orderBy=id&sortOrder=DESC");
        List<Transaction> items = new ArrayList<>();
        for (JsonNode t : page.path("content")) {
            JsonNode d = t.path("date");
            LocalDate date = d.isArray() && d.size() == 3
                    ? LocalDate.of(d.get(0).asInt(), d.get(1).asInt(), d.get(2).asInt()) : null;
            long amount = whole(t.path("amount"));
            boolean debit = "DEBIT".equals(t.path("entryType").asString(""));
            JsonNode payment = t.path("paymentDetailData");
            items.add(new Transaction(t.path("id").asLong(), date, t.path("transactionType").path("value").asString(""),
                    debit ? -amount : amount, whole(t.path("runningBalance")), text(t.path("externalId")),
                    text(payment.path("paymentType").path("name")), text(payment.path("receiptNumber")),
                    t.path("reversed").asBoolean(false)));
        }
        return new TransactionPage(page.path("total").asLong(items.size()), items);
    }

    /** UGX has no decimals; Fineract still sends {@code 97000.000000}. */
    private static long whole(JsonNode n) {
        return n.isNumber() ? n.decimalValue().longValue() : 0;
    }

    private static String text(JsonNode n) {
        return n.isMissingNode() || n.isNull() ? null : n.asString();
    }
}
