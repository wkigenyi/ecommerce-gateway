package com.mobilemoney.gateway.admin.api;

import java.security.Principal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.fineract.FineractConnection;
import com.mobilemoney.gateway.accounting.fineract.FineractConnectionCheck;
import com.mobilemoney.gateway.accounting.fineract.FineractConnections;
import com.mobilemoney.gateway.accounting.fineract.FineractLedgerAccounts;
import com.mobilemoney.gateway.accounting.fineract.FineractSetup;
import com.mobilemoney.gateway.common.config.GatewayProperties;

/**
 * The Fineract connection under Settings: see it (the password only as set or not), test a candidate, save one,
 * or go back to the environment's. Saving and going back both re-run the test and are refused if anything fails,
 * above all if the connection reaches other books. Also served under {@code /api/ui/admin/settings/fineract}.
 */
@RestController
@RequestMapping({"/api/admin/settings/fineract", "/api/ui/admin/settings/fineract"})
class AdminFineractController {

    /** What changing each field means, for the console to show next to it. */
    record Field(String key, String label, boolean secret, String impact) {}

    static final List<Field> FIELDS = List.of(
            new Field("baseUrl", "Address", false, "Where the books are, e.g. https://books.example.com/"
                    + "fineract-provider/api/v1. Change it when Fineract moves. It must reach the same books: "
                    + "the gateway's merchant accounts are checked there, and other books are refused."),
            new Field("tenant", "Tenant", false, "Which set of books on that server. The same rule: another "
                    + "tenant is other books and is refused once merchant accounts exist."),
            new Field("username", "User name", false, "The service user the gateway signs in as. Without the "
                    + "permissions to read the chart of accounts, and to read and write savings accounts, journal "
                    + "entries and batches, bookings and "
                    + "new merchant accounts fail and queue until "
                    + "fixed; payments are not affected."),
            new Field("password", "Password", true, "Stored encrypted; never shown again. Leave it empty to keep "
                    + "the one in force. Change it here right after rotating it in Fineract, or bookings queue "
                    + "until you do."),
            new Field("connectTimeoutSeconds", "Connect timeout", false, "How long to wait for Fineract to "
                    + "answer at all (1 to 60 seconds). Too short fails calls on a slow network; they are retried."),
            new Field("readTimeoutSeconds", "Read timeout", false, "How long one call may take (5 to 300 "
                    + "seconds). Too short fails large bookings and retries them; too long lets a stuck call "
                    + "hold up the booking queue."));

    /** Applies to any change: what happens while it takes effect, and what doesn't change. */
    static final String GENERAL_IMPACT = "A change applies at once: set-up runs again against the new connection "
            + "and queued bookings are sent from there. Payments never wait for Fineract; while it can't be "
            + "reached, bookings, new merchant accounts and balance refreshes queue and catch up later. Other "
            + "gateway instances switch within 30 seconds.";

    record ConnectionView(String baseUrl, String tenant, String username, boolean passwordSet,
                          long connectTimeoutSeconds, long readTimeoutSeconds) {
        static ConnectionView of(FineractConnection c) {
            return new ConnectionView(c.baseUrl(), c.tenant(), c.username(),
                    c.password() != null && !c.password().isEmpty(), c.connectTimeout().toSeconds(),
                    c.readTimeout().toSeconds());
        }
    }

    /** {@code ready}: set-up has succeeded on this instance; null when Fineract is off. */
    record SetUpStatus(Boolean ready, String lastError) {}

    /**
     * @param enabled     FINERACT_ENABLED, a start-up setting: when false nothing is booked, whatever is saved here
     * @param source      CONSOLE: an admin's connection is in force; ENVIRONMENT: the FINERACT_* values
     * @param environment what "back to the environment" would use
     */
    record FineractSettings(boolean enabled, FineractConnections.Source source, ConnectionView connection,
                            Instant updatedAt, String updatedBy, ConnectionView environment, ZoneId tenantZone,
                            SetUpStatus setUp, List<Field> fields, String impact) {}

    record Applied(FineractSettings settings, FineractConnectionCheck.Report report) {}

    record ChangeView(UUID id, String action, Map<String, Object> changes, boolean passwordChanged,
                      String fineractVersion, String changedBy, Instant changedAt) {}

    private final FineractConnections connections;
    private final ObjectProvider<FineractSetup> setup;
    private final GatewayProperties props;
    private final FineractLedgerAccounts ledgerAccounts;

    AdminFineractController(FineractConnections connections, ObjectProvider<FineractSetup> setup,
                            GatewayProperties props, FineractLedgerAccounts ledgerAccounts) {
        this.connections = connections;
        this.setup = setup;
        this.props = props;
        this.ledgerAccounts = ledgerAccounts;
    }

    @GetMapping
    FineractSettings get() {
        FineractConnections.Current c = connections.state();
        FineractSetup s = setup.getIfAvailable();
        GatewayProperties.Fineract env = props.fineract();
        return new FineractSettings(connections.enabled(), c.source(), ConnectionView.of(c.connection()),
                c.updatedAt(), c.updatedBy(), ConnectionView.of(FineractConnection.of(env)),
                env == null || env.tenantZone() == null ? ZoneId.of("Africa/Kampala") : env.tenantZone(),
                s == null ? new SetUpStatus(null, null) : new SetUpStatus(s.catalog().isPresent(), s.lastError()),
                FIELDS, GENERAL_IMPACT);
    }

    /**
     * The ledger accounts the gateway needs, for the accountant, and whether Fineract has them: read from Fineract
     * now. Changes nothing, and does not hurry set-up, which looks again by itself every minute.
     */
    @GetMapping("/accounts")
    FineractLedgerAccounts.Report accounts() {
        return ledgerAccounts.read();
    }

    /** Tries the entries without saving them. An empty password means the one in force. */
    @PostMapping("/test")
    FineractConnectionCheck.Report test(@RequestBody FineractConnections.Candidate candidate) {
        return connections.test(candidate);
    }

    /** Tries the environment's connection, as going back to it would. */
    @PostMapping("/test-environment")
    FineractConnectionCheck.Report testEnvironment() {
        return connections.testEnvironment();
    }

    @PutMapping
    Applied save(@RequestBody FineractConnections.Candidate candidate, Principal who) {
        FineractConnections.Applied applied = connections.save(candidate, who.getName());
        return new Applied(get(), applied.report());
    }

    /** Back to the environment's connection. */
    @DeleteMapping
    Applied reset(Principal who) {
        FineractConnections.Applied applied = connections.reset(who.getName());
        return new Applied(get(), applied.report());
    }

    @GetMapping("/changes")
    List<ChangeView> changes(@RequestParam(defaultValue = "100") int limit) {
        return connections.changes(Math.clamp(limit, 1, 500)).stream()
                .map(c -> new ChangeView(c.id(), c.action(), c.changes(), c.passwordChanged(), c.fineractVersion(),
                        c.changedBy(), c.changedAt()))
                .toList();
    }
}
