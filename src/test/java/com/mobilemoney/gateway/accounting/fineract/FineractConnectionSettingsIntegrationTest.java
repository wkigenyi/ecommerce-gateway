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
                .map(a -> "{\"glCode\":\"" + a.code + "\"}").collect(Collectors.joining(",", "[", "]"));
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
