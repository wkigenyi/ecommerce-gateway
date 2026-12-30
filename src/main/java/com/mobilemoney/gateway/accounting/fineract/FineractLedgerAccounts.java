package com.mobilemoney.gateway.accounting.fineract;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlType;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.Use;
import com.mobilemoney.gateway.common.config.GatewayProperties;

/**
 * The ledger accounts the gateway needs, described for the accountant who creates them, next to what Fineract has
 * now. Reads only. When Fineract cannot be read the list is still given, each account with status UNKNOWN.
 */
@Component
public class FineractLedgerAccounts {

    /** Whether Fineract could be read. */
    public enum State { READ, OFF, NOT_CONFIGURED, UNREACHABLE, SIGN_IN_REFUSED, NOT_ALLOWED, ERROR }

    /**
     * @param required   accounts the gateway cannot work without; the others are optional
     * @param stopsSetUp required accounts missing or of the wrong type: bookings wait while this is not 0
     * @param warnings   DISABLED, HEADER and NO_MANUAL_ENTRIES
     */
    public record Counts(int total, int required, int present, int missing, int wrongType, int warnings, int unknown,
                         int stopsSetUp) {}

    /** What the account is in Fineract. {@code type} null when Fineract names one the gateway does not know. */
    public record InFineract(String name, GlType type, String usage, boolean disabled,
                             boolean manualEntriesAllowed) {}

    /**
     * @param usage                what to choose in Fineract, always DETAIL
     * @param manualEntriesNeeded  the gateway sends journal entries to it, so Fineract must allow manual entries
     * @param statusMessage        what is wrong and what to do; null when PRESENT or UNKNOWN
     * @param nameDiffers          Fineract has another name for the code: perhaps the code was already in use
     * @param inFineract           null when MISSING or UNKNOWN
     */
    public record Account(String code, String name, GlType type, String purpose, Use use, boolean required,
                          List<String> usedBy, String usage, boolean manualEntriesNeeded, String status, String statusMessage,
                          boolean nameDiffers, InFineract inFineract) {}

    /**
     * @param message               why Fineract could not be read; null when READ
     * @param gatewayCreatesMissing local development: set-up creates missing accounts itself
     */
    public record Report(State state, String message, Instant checkedAt, boolean gatewayCreatesMissing,
                         Counts counts, List<Account> accounts) {}

    private static final String DETAIL = "DETAIL";
    private static final String HEADER = "HEADER";

    private final FineractConnections connections;
    private final RestClient.Builder builder;
    private final JsonMapper json;
    private final GatewayProperties props;
    private final Clock clock;

    public FineractLedgerAccounts(FineractConnections connections, RestClient.Builder builder, JsonMapper json,
                                  GatewayProperties props, Clock clock) {
        this.connections = connections;
        this.builder = builder;
        this.json = json;
        this.props = props;
        this.clock = clock;
    }

    public Report read() {
        if (!connections.enabled()) {
            return report(State.OFF, "Fineract is off (FINERACT_ENABLED), so the accounts were not checked.",
                    ChartOfAccounts.unknown());
        }
        return read(connections.current());
    }

    Report read(FineractConnection connection) {
        if (!connection.complete()) {
            return report(State.NOT_CONFIGURED, "No Fineract address or user name is set.",
                    ChartOfAccounts.unknown());
        }
        try {
            return report(State.READ, null, ChartOfAccounts.compare(
                    new FineractClient(builder, connection, json).get("/glaccounts")));
        } catch (FineractException e) {
            State state = e.notFineract() ? State.ERROR : switch (e.status()) {
                case 0 -> State.UNREACHABLE;
                case 401 -> State.SIGN_IN_REFUSED;
                case 403 -> State.NOT_ALLOWED;
                default -> State.ERROR;
            };
            return report(state, FineractConnectionCheck.signInProblem(e, connection), ChartOfAccounts.unknown());
        }
    }

    private Report report(State state, String message, ChartOfAccounts chart) {
        int present = 0;
        int missing = 0;
        int wrongType = 0;
        int warnings = 0;
        int unknown = 0;
        for (ChartOfAccounts.Entry e : chart.entries()) {
            switch (e.status()) {
                case PRESENT -> present++;
                case MISSING -> missing++;
                case WRONG_TYPE -> wrongType++;
                case DISABLED, HEADER, NO_MANUAL_ENTRIES -> warnings++;
                case UNKNOWN -> unknown++;
            }
        }
        int stops = (int) chart.entries().stream().filter(ChartOfAccounts.Entry::stopsSetUp).count();
        return new Report(state, message, clock.instant(),
                props.fineract() != null && props.fineract().createGlAccounts(),
                new Counts(chart.entries().size(), (int) chart.required(), present, missing, wrongType, warnings, unknown, stops),
                chart.entries().stream().map(FineractLedgerAccounts::account).toList());
    }

    private static Account account(ChartOfAccounts.Entry e) {
        GlAccount a = e.account();
        ChartOfAccounts.Found f = e.found();
        return new Account(a.code, a.title, a.type, a.purpose, a.use, a.required(), a.usedBy, DETAIL, a.journalEntries,
                e.status().name(), statusMessage(e), f != null && !a.title.equalsIgnoreCase(f.name().strip()),
                f == null ? null : new InFineract(f.name(), f.type(), f.header() ? HEADER : DETAIL, f.disabled(),
                        f.manualEntriesAllowed()));
    }

    private static String statusMessage(ChartOfAccounts.Entry e) {
        GlAccount a = e.account();
        return switch (e.status()) {
            case PRESENT, UNKNOWN -> null;
            case MISSING -> a.required() ? "Not in Fineract yet. Create it with this code and type."
                    : "Not in Fineract. Optional: nothing is booked to it yet.";
            case WRONG_TYPE -> "Fineract has this code as " + (e.found().type() == null ? "another type"
                    : e.found().type()) + "; the gateway "
                    + (a.required() ? "needs " : "would use it as ") + a.type + ".";
            case DISABLED -> "This account is disabled in Fineract. Enable it"
                    + (a.journalEntries ? ": Fineract refuses the gateway's journal entries to it." : ".");
            case HEADER -> "This account is a header in Fineract. The gateway needs a detail account.";
            case NO_MANUAL_ENTRIES -> "Allow manual entries on this account: Fineract refuses the gateway's "
                    + "journal entries to it.";
        };
    }
}
