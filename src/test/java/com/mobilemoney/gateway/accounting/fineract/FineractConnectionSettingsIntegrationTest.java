package com.mobilemoney.gateway.accounting.fineract;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;

/**
 * The Fineract connection under Settings, against a stub Fineract. The test context has Fineract off, so these
 * test the check, the store and the refusals; repointing a live client is covered by FineractClient itself.
 */
class FineractConnectionSettingsIntegrationTest extends IntegrationTest {

    static final WireMockServer books = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        books.start();
    }

    @AfterAll
    static void stop() {
        books.stop();
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    FineractConnections connections;

    @Autowired
    FineractLedgerAccounts ledgerAccounts;

    /** The merchant accounts the "same books" check will look up, as the gateway has them. */
    List<Opened> opened;

    record Opened(long id, String number) {}

    @BeforeEach
    void stubTheBooks() throws Exception {
        books.resetAll();
        opened = openedAccounts();
        books.stubFor(get(urlEqualTo("/fineract-provider/actuator/info"))
                .willReturn(okJson("{\"git\":{\"build\":{\"version\":\"1.16.1\"}}}")));
        String gl = Arrays.stream(AccountingSetup.GlAccount.values())
                .map(a -> "{\"glCode\":\"" + a.code + "\",\"name\":\"" + a.title + "\",\"type\":{\"id\":" + a.type.id
                        + "}}").collect(Collectors.joining(",", "[", "]"));
        books.stubFor(get(urlPathEqualTo("/fineract-provider/api/v1/glaccounts"))
                .withBasicAuth("svc", "right").withHeader("Fineract-Platform-TenantId", equalTo("default"))
                .willReturn(okJson(gl)));
        books.stubFor(get(urlPathEqualTo("/fineract-provider/api/v1/glaccounts"))
                .withBasicAuth("svc", "wrong").willReturn(aResponse().withStatus(401)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"developerMessage\":\"Invalid authentication details were passed\"}")));
        for (Opened a : opened) {
            books.stubFor(get(urlEqualTo("/fineract-provider/api/v1/savingsaccounts/" + a.id()))
                    .willReturn(okJson("{\"id\":" + a.id() + ",\"accountNo\":\"" + a.number() + "\"}")));
        }
    }

    @AfterEach
    void backToTheEnvironment() {
        jdbc.update("delete from fineract_connection");
        connections.refresh();
    }

    @Test
    void showsTheConnectionInForceWithoutThePassword() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/admin/settings/fineract").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.source").value("ENVIRONMENT"))
                .andExpect(jsonPath("$.connection.passwordSet").isBoolean())
                .andExpect(jsonPath("$.connection.password").doesNotExist())
                .andExpect(jsonPath("$.tenantZone").value("Africa/Kampala"))
                .andExpect(jsonPath("$.fields.length()").value(6))
                .andExpect(jsonPath("$.fields[0].impact").isString())
                .andExpect(jsonPath("$.impact").isString());
    }

    @Test
    void testsAConnectionWithoutSavingIt() throws Exception {
        JsonNode report = parse(test(candidate("right")).andExpect(status().isOk())
                .andExpect(jsonPath("$.passed").value(true))
                .andExpect(jsonPath("$.version").value("1.16.1"))
                .andReturn().getResponse().getContentAsString());
        assertThat(statusOf(report, "SERVER")).isEqualTo("OK");
        assertThat(statusOf(report, "SIGN_IN")).isEqualTo("OK");
        assertThat(statusOf(report, "VERSION")).isEqualTo("OK");
        assertThat(statusOf(report, "CHART")).isEqualTo("OK");
        assertThat(statusOf(report, "SAME_BOOKS")).isEqualTo("OK");
        assertThat(jdbc.queryForObject("select count(*) from fineract_connection", Integer.class)).isZero();
        if (!opened.isEmpty()) {
            books.verify(getRequestedFor(urlEqualTo("/fineract-provider/api/v1/savingsaccounts/"
                    + opened.getFirst().id())));
        }
    }

    // --- how Fineract is configured (warnings only) ---

    private void stubConfiguration(String permissions, String held, String settingsOn) {
        String api = "/fineract-provider/api/v1";
        books.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo(api + "/authentication"))
                .willReturn(okJson("{\"authenticated\":true,\"permissions\":[" + quoted(permissions)
                        + "],\"isTwoFactorAuthenticationRequired\":false}")));
        books.stubFor(get(urlEqualTo(api + "/permissions?makerCheckerable=true")).willReturn(okJson(
                java.util.stream.Stream.concat(FineractReadiness.WRITES.stream(),
                                java.util.stream.Stream.of("SUBMIT_CLIENT"))
                        .map(p -> "{\"code\":\"" + p + "\",\"selected\":" + held.contains(p) + "}")
                        .collect(Collectors.joining(",", "[", "]")))));
        books.stubFor(get(urlEqualTo(api + "/configurations")).willReturn(okJson("{\"globalConfiguration\":["
                + "{\"name\":\"structured-gl-code-length\",\"enabled\":true,\"value\":6},"
                + java.util.stream.Stream.of("maker-checker", "require-prohibited-industry-approval",
                                "enable-require-department-on-manual-journal-pl-lines", "enforce-structured-gl-codes")
                        .map(s -> "{\"name\":\"" + s + "\",\"enabled\":" + settingsOn.contains(s) + ",\"value\":0}")
                        .collect(Collectors.joining(",")) + "]}")));
    }

    private static String quoted(String names) {
        return Arrays.stream(names.split(" ")).map(n -> "\"" + n + "\"").collect(Collectors.joining(","));
    }

    private JsonNode passedReport() throws Exception {
        return parse(test(candidate("right")).andExpect(jsonPath("$.passed").value(true))
                .andReturn().getResponse().getContentAsString());
    }

    @Test
    void aFineractConfiguredForTheGatewayHasNoWarnings() throws Exception {
        // Maker-checker on, but only for something the gateway does not do.
        stubConfiguration("ALL_FUNCTIONS", "", "maker-checker");
        JsonNode report = passedReport();
        for (String item : List.of("PERMISSIONS", "APPROVALS", "SETTINGS")) {
            assertThat(statusOf(report, item)).as(item).isEqualTo("OK");
        }
    }

    @Test
    void warnsAboutMissingPermissionsHeldRequestsAndBlockingSettings() throws Exception {
        stubConfiguration("ALL_FUNCTIONS_READ CREATE_CLIENT ACTIVATE_CLIENT", "DEPOSIT_SAVINGSACCOUNT CREATE_CLIENT",
                "maker-checker require-prohibited-industry-approval enforce-structured-gl-codes");
        JsonNode report = passedReport();

        assertThat(statusOf(report, "PERMISSIONS")).isEqualTo("WARN");
        assertThat(messageOf(report, "PERMISSIONS")).contains("DEPOSIT_SAVINGSACCOUNT", "SUBMIT_CLIENT")
                .doesNotContain("READ_", "ACTIVATE_CLIENT");
        assertThat(statusOf(report, "APPROVALS")).isEqualTo("WARN");
        assertThat(messageOf(report, "APPROVALS")).contains("CREATE_CLIENT, DEPOSIT_SAVINGSACCOUNT.");
        assertThat(statusOf(report, "SETTINGS")).isEqualTo("WARN");
        assertThat(messageOf(report, "SETTINGS")).contains("require-prohibited-industry-approval",
                "enforce-structured-gl-codes").doesNotContain("require-department");
    }

    /** As Micropay's Fineract answers a user without BYPASS_TWOFACTOR: a bare 403 to everything but signing in. */
    @Test
    void saysWhenFineractWantsASecondSignInStep() throws Exception {
        stubChart(403, "{\"status\":403,\"error\":\"Forbidden\",\"path\":\"/fineract-provider/api/v1/glaccounts\"}");
        books.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(
                urlEqualTo("/fineract-provider/api/v1/authentication")).willReturn(okJson(
                "{\"authenticated\":true,\"permissions\":[],\"isTwoFactorAuthenticationRequired\":true}")));

        JsonNode report = parse(test(candidate("right")).andExpect(jsonPath("$.passed").value(false))
                .andReturn().getResponse().getContentAsString());
        assertThat(messageOf(report, "SIGN_IN")).contains("BYPASS_TWOFACTOR");
    }

    @Test
    void whatCannotBeReadIsAWarningNotAFailure() throws Exception {
        JsonNode report = passedReport();
        for (String item : List.of("PERMISSIONS", "APPROVALS", "SETTINGS")) {
            assertThat(statusOf(report, item)).as(item).isEqualTo("WARN");
            assertThat(messageOf(report, item)).contains("Couldn't");
        }
    }

    /** 1100 fine under another name, 1110 an expense, 1200 without manual entries, 1210 likewise (allowed: the
     *  gateway sends it no journal entries), 1900 disabled, 2100 a header; the rest missing. */
    private static final String MIXED_CHART = "["
            + gl("1100", "Cash at MTN", 1, 1, false, true) + "," + gl("1110", "Rent", 5, 1, false, true) + ","
            + gl("1200", "Settlement bank account", 1, 1, false, false) + ","
            + gl("1210", "MTN MoMo disbursement wallet", 1, 1, false, false) + ","
            + gl("1900", "Accounting suspense", 1, 1, true, true) + ","
            + gl("2100", "Merchant settlement payable", 2, 2, false, true) + "]";

    private static String gl(String code, String name, int type, int usage, boolean disabled, boolean manual) {
        return "{\"id\":1,\"glCode\":\"" + code + "\",\"name\":\"" + name + "\",\"type\":{\"id\":" + type
                + "},\"usage\":{\"id\":" + usage + "},\"disabled\":" + disabled + ",\"manualEntriesAllowed\":"
                + manual + "}";
    }

    private void stubChart(int httpStatus, String body) {
        books.stubFor(get(urlPathEqualTo("/fineract-provider/api/v1/glaccounts")).withBasicAuth("svc", "right")
                .willReturn(aResponse().withStatus(httpStatus).withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    private static FineractConnection connection(String baseUrl, String password) {
        return new FineractConnection(baseUrl, "default", "svc", password, java.time.Duration.ofSeconds(2),
                java.time.Duration.ofSeconds(5));
    }

    @Test
    void theTestCountsAccountsOfTheWrongTypeAsAProblemButStillPasses() throws Exception {
        stubChart(200, MIXED_CHART);

        JsonNode report = parse(test(candidate("right")).andExpect(jsonPath("$.passed").value(true))
                .andReturn().getResponse().getContentAsString());

        assertThat(statusOf(report, "CHART")).isEqualTo("WARN");
        assertThat(messageOf(report, "CHART")).contains("20 of the gateway's 26 required", "wrong type in Fineract (1110)")
                .doesNotContain("Set-up creates");
    }

    @Test
    void listsTheLedgerAccountsNextToWhatFineractHas() {
        stubChart(200, MIXED_CHART);

        FineractLedgerAccounts.Report report = ledgerAccounts.read(connection(base(), "right"));

        assertThat(report.state()).isEqualTo(FineractLedgerAccounts.State.READ);
        assertThat(report.message()).isNull();
        assertThat(report.counts()).isEqualTo(new FineractLedgerAccounts.Counts(29, 26, 2, 23, 1, 3, 0, 21));
        assertThat(account(report, "1100").status()).isEqualTo("PRESENT");
        assertThat(account(report, "1100").nameDiffers()).isTrue();
        assertThat(account(report, "1100").inFineract().name()).isEqualTo("Cash at MTN");
        assertThat(account(report, "1110").status()).isEqualTo("WRONG_TYPE");
        assertThat(account(report, "1110").statusMessage()).contains("EXPENSE").contains("ASSET");
        assertThat(account(report, "1200").status()).isEqualTo("NO_MANUAL_ENTRIES");
        assertThat(account(report, "1210").status()).isEqualTo("PRESENT");
        assertThat(account(report, "1210").nameDiffers()).isFalse();
        assertThat(account(report, "1900").status()).isEqualTo("DISABLED");
        assertThat(account(report, "2100").status()).isEqualTo("HEADER");
        assertThat(account(report, "2210").status()).isEqualTo("MISSING");
        assertThat(account(report, "2210").inFineract()).isNull();
        assertThat(account(report, "2210").required()).isFalse();
        assertThat(account(report, "2210").statusMessage()).contains("Optional");
        assertThat(account(report, "4900").required()).isTrue();
        // Only accounts something books to say what does.
        assertThat(report.accounts()).allSatisfy(a -> assertThat(a.usedBy().isEmpty())
                .isEqualTo(a.use() != AccountingSetup.Use.BOOKED));
    }

    @Test
    void theListSaysWhyFineractCouldNotBeRead() {
        assertUnread(connection(base(), "wrong"), FineractLedgerAccounts.State.SIGN_IN_REFUSED);
        assertUnread(connection("http://localhost:1/fineract-provider/api/v1", "right"),
                FineractLedgerAccounts.State.UNREACHABLE);
        assertUnread(connection("", "right"), FineractLedgerAccounts.State.NOT_CONFIGURED);
        stubChart(403, "{\"developerMessage\":\"User has no authority to view glaccounts\"}");
        assertUnread(connection(base(), "right"), FineractLedgerAccounts.State.NOT_ALLOWED);
        stubChart(500, "{}");
        assertUnread(connection(base(), "right"), FineractLedgerAccounts.State.ERROR);
    }

    private void assertUnread(FineractConnection c, FineractLedgerAccounts.State state) {
        FineractLedgerAccounts.Report report = ledgerAccounts.read(c);
        assertThat(report.state()).isEqualTo(state);
        assertThat(report.message()).isNotBlank();
        assertThat(report.counts().unknown()).isEqualTo(29);
        assertThat(report.counts().stopsSetUp()).isZero();
    }

    private static FineractLedgerAccounts.Account account(FineractLedgerAccounts.Report report, String code) {
        return report.accounts().stream().filter(a -> a.code().equals(code)).findFirst().orElseThrow();
    }

    @Test
    void theListIsServedToAdminsEvenWithFineractOff() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/admin/settings/fineract/accounts").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("OFF"))
                .andExpect(jsonPath("$.checkedAt").exists())
                .andExpect(jsonPath("$.gatewayCreatesMissing").value(false))
                .andExpect(jsonPath("$.counts.unknown").value(29))
                .andExpect(jsonPath("$.accounts.length()").value(29))
                .andExpect(jsonPath("$.accounts[0].code").value("1100"))
                .andExpect(jsonPath("$.accounts[0].type").value("ASSET"))
                .andExpect(jsonPath("$.accounts[0].use").value("BOOKED"))
                .andExpect(jsonPath("$.accounts[0].usage").value("DETAIL"))
                .andExpect(jsonPath("$.accounts[0].manualEntriesNeeded").value(true))
                .andExpect(jsonPath("$.accounts[0].status").value("UNKNOWN"))
                .andExpect(jsonPath("$.accounts[0].purpose").isNotEmpty());
        TestMerchant merchant = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/admin/settings/fineract/accounts").header("Authorization", merchant.bearer()))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void aWrongPasswordFailsTheTestAndCannotBeSaved() throws Exception {
        JsonNode report = parse(test(candidate("wrong")).andExpect(status().isOk())
                .andExpect(jsonPath("$.passed").value(false))
                .andReturn().getResponse().getContentAsString());
        assertThat(statusOf(report, "SIGN_IN")).isEqualTo("FAIL");

        save(candidate("wrong"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("CONNECTION_CHECK_FAILED"));
        assertThat(jdbc.queryForObject("select count(*) from fineract_connection", Integer.class)).isZero();
    }

    @Test
    void anotherWebsiteFailsTheTestAndCannotBeSaved() throws Exception {
        // A mistyped domain often lands on a page that answers 200: not an empty chart of accounts.
        stubChart(200, "<!doctype html><html><body>Welcome</body></html>");
        test(candidate("right")).andExpect(status().isOk())
                .andExpect(jsonPath("$.passed").value(false))
                .andExpect(jsonPath("$.checks[?(@.item == 'SIGN_IN')].message").value(org.hamcrest.Matchers.hasItem(
                        org.hamcrest.Matchers.containsString("it isn't Fineract"))));
        save(candidate("right")).andExpect(status().isUnprocessableContent());
        assertUnread(connection(base(), "right"), FineractLedgerAccounts.State.ERROR);
    }

    @Test
    void otherBooksAreRefused() throws Exception {
        if (opened.isEmpty()) {
            opened = List.of(openOne());
        }
        Opened first = opened.getFirst();
        books.stubFor(get(urlEqualTo("/fineract-provider/api/v1/savingsaccounts/" + first.id()))
                .willReturn(aResponse().withStatus(404).withHeader("Content-Type", "application/json")
                        .withBody("{\"developerMessage\":\"Savings account not found\"}")));

        JsonNode report = parse(test(candidate("right")).andExpect(jsonPath("$.passed").value(false))
                .andReturn().getResponse().getContentAsString());
        assertThat(statusOf(report, "SAME_BOOKS")).isEqualTo("FAIL");
        assertThat(messageOf(report, "SAME_BOOKS")).contains("different books").contains(first.number());

        save(candidate("right")).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("different books")));
    }

    @Test
    void savesAWorkingConnectionAndKeepsTheHistoryWithoutThePassword() throws Exception {
        save(candidate("right"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.settings.source").value("CONSOLE"))
                .andExpect(jsonPath("$.settings.connection.baseUrl").value(base()))
                .andExpect(jsonPath("$.settings.connection.username").value("svc"))
                .andExpect(jsonPath("$.settings.connection.passwordSet").value(true))
                .andExpect(jsonPath("$.settings.updatedBy").value(ADMIN_USER))
                .andExpect(jsonPath("$.report.passed").value(true));

        String stored = jdbc.queryForObject("select password_encrypted from fineract_connection", String.class);
        assertThat(stored).isNotBlank().doesNotContain("right");
        assertThat(connections.current().password()).isEqualTo("right");

        // An empty password keeps the one in force.
        save("{\"baseUrl\":\"" + base() + "\",\"tenant\":\"default\",\"username\":\"svc\",\"password\":\"\","
                + "\"connectTimeoutSeconds\":5,\"readTimeoutSeconds\":45}").andExpect(status().isOk())
                .andExpect(jsonPath("$.settings.connection.readTimeoutSeconds").value(45));
        assertThat(connections.current().password()).isEqualTo("right");

        String history = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/admin/settings/fineract/changes").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].action").value("SAVED"))
                .andExpect(jsonPath("$[0].changes.readTimeoutSeconds[1]").value(45))
                .andExpect(jsonPath("$[0].passwordChanged").value(false))
                .andExpect(jsonPath("$[1].passwordChanged").value(true))
                .andExpect(jsonPath("$[1].fineractVersion").value("1.16.1"))
                .andReturn().getResponse().getContentAsString();
        assertThat(history).doesNotContain("right");
    }

    @Test
    void goingBackToAnEmptyEnvironmentIsRefused() throws Exception {
        save(candidate("right")).andExpect(status().isOk());
        // The test environment has no Fineract address.
        mvc.perform(delete("/api/admin/settings/fineract").with(admin()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("CONNECTION_CHECK_FAILED"));
        assertThat(connections.state().source()).isEqualTo(FineractConnections.Source.CONSOLE);
    }

    @Test
    void validatesTheEntries() throws Exception {
        test("{\"baseUrl\":\"ftp://x\",\"tenant\":\"default\",\"username\":\"svc\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.baseUrl").exists());
        test("{\"baseUrl\":\"" + base() + "\",\"tenant\":\"bad tenant\",\"username\":\"svc\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.tenant").exists());
        test("{\"baseUrl\":\"" + base() + "\",\"tenant\":\"default\",\"username\":\"\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.username").exists());
        test("{\"baseUrl\":\"" + base() + "\",\"tenant\":\"default\",\"username\":\"svc\",\"readTimeoutSeconds\":1}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.readTimeoutSeconds").exists());
    }

    @Test
    void onlyAdmins() throws Exception {
        TestMerchant merchant = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(post("/api/admin/settings/fineract/test").header("Authorization", merchant.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content(candidate("right")))
                .andExpect(status().is4xxClientError());
        assertThat(books.findAll(getRequestedFor(urlPathEqualTo("/fineract-provider/api/v1/glaccounts")))).isEmpty();
    }

    private static String base() {
        return books.baseUrl() + "/fineract-provider/api/v1";
    }

    private static String candidate(String password) {
        return "{\"baseUrl\":\"" + base() + "\",\"tenant\":\"default\",\"username\":\"svc\",\"password\":\""
                + password + "\",\"connectTimeoutSeconds\":5,\"readTimeoutSeconds\":30}";
    }

    private ResultActions test(String body) throws Exception {
        return mvc.perform(post("/api/admin/settings/fineract/test").with(admin())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions save(String body) throws Exception {
        return mvc.perform(put("/api/admin/settings/fineract").with(admin())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private List<Opened> openedAccounts() {
        return jdbc.query("select fineract_account_id, fineract_account_no from fineract_merchant_accounts "
                        + "where fineract_account_id is not null order by id limit 3",
                (rs, n) -> new Opened(rs.getLong(1), rs.getString(2)));
    }

    /** An opened merchant account, as if the gateway had opened it in the real books. */
    private Opened openOne() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "TEST");
        long accountId = 900_000 + (UUID.randomUUID().hashCode() & 0xffff);
        jdbc.update("update fineract_merchant_accounts set status = 'OPEN', fineract_account_id = ?, "
                + "fineract_account_no = ?, opened_at = now() where merchant_id = ?::uuid "
                + "and product = 'MERCHANT_SETTLEMENT'", accountId, "SA" + accountId, m.id());
        return openedAccounts().getFirst();
    }

    private static String statusOf(JsonNode report, String item) {
        return find(report, item).at("/status").asString();
    }

    private static String messageOf(JsonNode report, String item) {
        return find(report, item).at("/message").asString();
    }

    private static JsonNode find(JsonNode report, String item) {
        for (JsonNode c : report.at("/checks")) {
            if (c.at("/item").asString().equals(item)) {
                return c;
            }
        }
        throw new AssertionError("No check " + item + " in " + report);
    }
}
