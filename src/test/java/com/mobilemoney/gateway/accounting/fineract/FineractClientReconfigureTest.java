package com.mobilemoney.gateway.accounting.fineract;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

/** A connection change from the console repoints the one client every Fineract bean shares. */
class FineractClientReconfigureTest {

    WireMockServer oldHost = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    WireMockServer newHost = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    @BeforeEach
    void start() {
        oldHost.start();
        newHost.start();
        for (WireMockServer s : new WireMockServer[] {oldHost, newHost}) {
            s.stubFor(get(urlEqualTo("/api/v1/offices")).willReturn(okJson("[]")));
        }
    }

    @AfterEach
    void stop() {
        oldHost.stop();
        newHost.stop();
    }

    @Test
    void callsGoToTheNewServerOnceReconfigured() {
        FineractClient client = new FineractClient(RestClient.builder(), connection(oldHost, "old-user"),
                JsonMapper.builder().build());
        client.get("/offices");
        client.configure(connection(newHost, "new-user"));
        client.get("/offices");

        oldHost.verify(1, getRequestedFor(urlEqualTo("/api/v1/offices")));
        newHost.verify(1, getRequestedFor(urlEqualTo("/api/v1/offices")));
        assertThat(newHost.getAllServeEvents().getFirst().getRequest().getHeader("Authorization"))
                .isEqualTo("Basic " + java.util.Base64.getEncoder().encodeToString("new-user:pw".getBytes()));
    }

    @Test
    void anIncompleteConnectionFailsCallsAsRetryable() {
        FineractClient client = new FineractClient(RestClient.builder(),
                new FineractConnection(null, null, null, null, null, null), JsonMapper.builder().build());
        assertThatThrownBy(() -> client.get("/offices"))
                .isInstanceOf(FineractException.class)
                .hasMessageContaining("not configured")
                .satisfies(e -> assertThat(((FineractException) e).retryable()).isTrue());
    }

    private static FineractConnection connection(WireMockServer server, String user) {
        return new FineractConnection(server.baseUrl() + "/api/v1", "default", user, "pw", Duration.ofSeconds(2),
                Duration.ofSeconds(5));
    }
}
