package com.mobilemoney.gateway.accounting.fineract;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlType;

/**
 * The GL accounts {@link AccountingSetup} declares next to the ones Fineract has, matched by code. The one place
 * that decides whether an account will do, for set-up, the connection test and the list under Settings.
 */
record ChartOfAccounts(List<Entry> entries) {

    enum Status {
        PRESENT,
        MISSING,
        /** The code is taken by an account of another type. */
        WRONG_TYPE,
        /** Fineract refuses journal entries to a disabled account. */
        DISABLED,
        /** A heading, meant to group accounts. Fineract still books to it, but its balance then has no account. */
        HEADER,
        /** The gateway sends journal entries to it, which Fineract refuses while manual entries are off. */
        NO_MANUAL_ENTRIES,
        /** Fineract could not be read. */
        UNKNOWN
    }

    /** The account Fineract has under a code. {@code type} null when Fineract names one we do not know. */
    record Found(long id, String name, GlType type, boolean header, boolean disabled, boolean manualEntriesAllowed) {}

    /** {@code found} null when MISSING or UNKNOWN. */
    record Entry(GlAccount account, Status status, Found found) {

        /** Fineract has it with the right type, so it can be used. */
        boolean usable() {
            return found != null && status != Status.WRONG_TYPE;
        }

        /**
         * Set-up waits for this one: a required account that is missing or of the wrong type. The other statuses
         * are warnings only: installations may already run with such an account, and stopping all their bookings
         * after an upgrade would be worse than the problem.
         */
        boolean stopsSetUp() {
            return account.required() && (status == Status.MISSING || status == Status.WRONG_TYPE);
        }
    }

    private static final int USAGE_HEADER = 2;

    /** @param glAccounts Fineract's {@code GET /glaccounts} */
    static ChartOfAccounts compare(JsonNode glAccounts) {
        Map<String, Found> byCode = new HashMap<>();
        for (JsonNode a : glAccounts) {
            byCode.put(a.path("glCode").asString(""), new Found(a.path("id").asLong(), a.path("name").asString(""),
                    type(a.path("type").path("id").asInt(0)), a.path("usage").path("id").asInt(0) == USAGE_HEADER,
                    a.path("disabled").asBoolean(false), a.path("manualEntriesAllowed").asBoolean(true)));
        }
        List<Entry> entries = new ArrayList<>();
        for (GlAccount a : GlAccount.values()) {
            Found found = byCode.get(a.code);
            entries.add(new Entry(a, status(a, found), found));
        }
        return new ChartOfAccounts(List.copyOf(entries));
    }

    static ChartOfAccounts unknown() {
        return new ChartOfAccounts(Arrays.stream(GlAccount.values())
                .map(a -> new Entry(a, Status.UNKNOWN, null)).toList());
    }

    private static Status status(GlAccount a, Found found) {
        if (found == null) {
            return Status.MISSING;
        }
        if (found.type() != a.type) {
            return Status.WRONG_TYPE;
        }
        if (found.disabled()) {
            return Status.DISABLED;
        }
        if (found.header()) {
            return Status.HEADER;
        }
        return a.journalEntries && !found.manualEntriesAllowed() ? Status.NO_MANUAL_ENTRIES : Status.PRESENT;
    }

    private static GlType type(int id) {
        return Arrays.stream(GlType.values()).filter(t -> t.id == id).findFirst().orElse(null);
    }

    /** Required accounts that are missing. */
    List<Entry> missing() {
        return stopping(Status.MISSING);
    }

    /** Required accounts of the wrong type. */
    List<Entry> wrongType() {
        return stopping(Status.WRONG_TYPE);
    }

    long required() {
        return entries.stream().filter(e -> e.account().required()).count();
    }

    private List<Entry> stopping(Status status) {
        return entries.stream().filter(e -> e.stopsSetUp() && e.status() == status).toList();
    }

    /** Which required accounts are missing or of the wrong type, in one or two sentences; "" when none is. */
    String problem() {
        List<String> parts = new ArrayList<>();
        if (!missing().isEmpty()) {
            parts.add(missing().size() + " of the gateway's " + required()
                    + " required ledger accounts are missing in Fineract (" + codes(missing()) + ").");
        }
        if (!wrongType().isEmpty()) {
            parts.add(wrongType().size() + " of the gateway's " + required()
                    + " required ledger accounts have the wrong type in Fineract (" + codes(wrongType()) + ").");
        }
        return String.join(" ", parts);
    }

    private static String codes(List<Entry> entries) {
        return entries.stream().map(e -> e.account().code).collect(Collectors.joining(", "));
    }
}
