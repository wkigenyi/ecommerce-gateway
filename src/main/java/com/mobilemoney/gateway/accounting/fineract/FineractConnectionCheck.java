package com.mobilemoney.gateway.accounting.fineract;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.provider.ProviderHttp;

/**
 * Tries a Fineract connection without changing anything, there or here: reads only. Answers whether the server
 * answers and which version it runs, whether it accepts the user, whether the gateway's chart of accounts is
 * there, and above all whether these are the same books: the merchant accounts the gateway has opened must be
 * there under the same numbers, or every posting and balance would go to the wrong place. Then, as warnings only,
 * whether Fineract is configured to let the gateway work ({@link FineractReadiness}).
 */
@Component
public class FineractConnectionCheck {

    /** The Fineract line the gateway is built and tested against. */
    static final String TESTED_VERSION = "1.16";

    public enum Status { OK, WARN, FAIL }

    public enum Item { SERVER, SIGN_IN, VERSION, CHART, SAME_BOOKS, PERMISSIONS, APPROVALS, SETTINGS }

    public record Check(Item item, Status status, String message) {}

    /** {@code passed}: nothing FAILed, so the connection may be saved. {@code version} null when not told. */
    public record Report(boolean passed, String version, List<Check> checks, Instant checkedAt) {}

    private final RestClient.Builder builder;
    private final JsonMapper json;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public FineractConnectionCheck(RestClient.Builder builder, JsonMapper json, JdbcTemplate jdbc, Clock clock) {
        this.builder = builder;
        this.json = json;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Report run(FineractConnection connection) {
        List<Check> checks = new ArrayList<>();
        if (!connection.complete()) {
            checks.add(new Check(Item.SERVER, Status.FAIL, "No address or user name is set."));
            return report(null, checks);
        }
        String version = version(connection, checks);
        FineractClient client = new FineractClient(builder, connection, json);

        JsonNode chart;
        try {
            chart = client.get("/glaccounts");
            if (checks.stream().noneMatch(c -> c.item() == Item.SERVER)) {
                checks.add(new Check(Item.SERVER, Status.OK, "The server answers"));
            }
            checks.add(new Check(Item.SIGN_IN, Status.OK,
                    "Signed in as " + connection.username() + " on tenant " + connection.tenant()));
        } catch (FineractException e) {
            boolean secondStep = e.status() == 403 && new FineractReadiness(client, connection).wantsSecondSignInStep();
            checks.add(new Check(Item.SIGN_IN, Status.FAIL, secondStep
                    ? "Fineract asks " + connection.username() + " for a second sign-in step (two-factor), which the "
                    + "gateway can't do. Give the user the permission BYPASS_TWOFACTOR."
                    : signInProblem(e, connection)));
            return report(version, checks);
        }

        if (version == null) {
            checks.add(new Check(Item.VERSION, Status.WARN, "Fineract didn't say which version it runs (its "
                    + "actuator/info page is hidden). The gateway is tested with " + TESTED_VERSION + "."));
        } else if (!version.startsWith(TESTED_VERSION + ".") && !version.equals(TESTED_VERSION)) {
            checks.add(new Check(Item.VERSION, Status.WARN, "This server runs Fineract " + version
                    + "; the gateway is tested with " + TESTED_VERSION + ". Bookings may fail if its API differs."));
        } else {
            checks.add(new Check(Item.VERSION, Status.OK, "Fineract " + version));
        }

        checks.add(chart(chart));
        checks.add(sameBooks(client));
        checks.addAll(new FineractReadiness(client, connection).run());
        return report(version, checks);
    }

    private Report report(String version, List<Check> checks) {
        boolean passed = checks.stream().noneMatch(c -> c.status() == Status.FAIL);
        return new Report(passed, version, List.copyOf(checks), clock.instant());
    }

    /** From actuator/info next to the API, which needs no sign-in. Also proves the address answers. */
    private String version(FineractConnection c, List<Check> checks) {
        String base = c.baseUrl().replaceAll("/+$", "");
        if (!base.endsWith("/api/v1")) {
            checks.add(new Check(Item.SERVER, Status.WARN, "The address usually ends in /fineract-provider/api/v1"));
            return null;
        }
        String root = base.substring(0, base.length() - "/api/v1".length());
        try {
            RestClient http = ProviderHttp.client(builder, root, c.connectTimeout(), c.readTimeout());
            ProviderHttp.Response res = ProviderHttp.exchange(http.get().uri("/actuator/info"));
            if (!res.is2xx()) {
                checks.add(new Check(Item.SERVER, Status.OK, "The server answers"));
                return null;
            }
            JsonNode info = ProviderHttp.parse(json, res.body());
            // Fineract 1.16 puts it under git.build; a standard Spring Boot build-info under build.
            String v = info == null ? "" : info.path("git").path("build").path("version")
                    .asString(info.path("build").path("version").asString(""));
            checks.add(new Check(Item.SERVER, Status.OK, "The server answers"));
            return v.isBlank() ? null : v;
        } catch (RuntimeException e) {
            // Sign-in below reports an unreachable server with the reason.
            return null;
        }
    }

    static String signInProblem(FineractException e, FineractConnection c) {
        if (e.notFineract() || e.status() == 400) {
            return e.getMessage();
        }
        return switch (e.status()) {
            case 0 -> "Couldn't reach Fineract at " + c.baseUrl() + ": " + e.getMessage();
            case 401 -> "Fineract refused the user name or password for " + c.username() + ".";
            case 403 -> "The user " + c.username() + " may not read the chart of accounts. Give the gateway's "
                    + "service user read access to the chart of accounts and savings accounts.";
            default -> e.getMessage();
        };
    }

    /** Never FAILs: accounts can be corrected in Fineract after the connection is saved; bookings wait until then. */
    private static Check chart(JsonNode glAccounts) {
        ChartOfAccounts chart = ChartOfAccounts.compare(glAccounts);
        if (chart.missing().isEmpty() && chart.wrongType().isEmpty()) {
            return new Check(Item.CHART, Status.OK,
                    "All " + chart.required() + " ledger accounts the gateway requires are there");
        }
        return new Check(Item.CHART, Status.WARN, chart.problem()
                + " The accountant corrects this in Fineract; bookings wait until then.");
    }

    /** Up to three opened merchant accounts must be there under the same account numbers. */
    private Check sameBooks(FineractClient client) {
        record Opened(long id, String number) {}
        List<Opened> opened = jdbc.query("select fineract_account_id, fineract_account_no from "
                + "fineract_merchant_accounts where fineract_account_id is not null order by id limit 3",
                (rs, n) -> new Opened(rs.getLong(1), rs.getString(2)));
        if (opened.isEmpty()) {
            return new Check(Item.SAME_BOOKS, Status.OK, "No merchant accounts are open yet, so any books will "
                    + "do. Accounts opened from now on live in these books.");
        }
        for (Opened account : opened) {
            String number = account.number();
            try {
                String found = client.get("/savingsaccounts/" + account.id()).path("accountNo").asString("");
                if (number != null && !number.equals(found)) {
                    return differentBooks(number, "it has account number " + found + " there");
                }
            } catch (FineractException e) {
                return e.status() == 404 ? differentBooks(number, "it isn't there")
                        : new Check(Item.SAME_BOOKS, Status.FAIL,
                        "Couldn't look up merchant account " + number + ": " + e.getMessage());
            }
        }
        return new Check(Item.SAME_BOOKS, Status.OK, "The same books: the merchant accounts the gateway opened "
                + "are there (" + opened.size() + " checked)");
    }

    private static Check differentBooks(String number, String why) {
        return new Check(Item.SAME_BOOKS, Status.FAIL, "These are different books: merchant account " + number
                + " is one the gateway opened, but " + why + ". Postings and balances would go to the wrong "
                + "accounts, so this connection can't be used. Moving the gateway to new books needs its "
                + "merchant accounts re-opened there, which the console can't do.");
    }
}
