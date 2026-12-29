package com.mobilemoney.gateway.accounting.fineract;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;

/**
 * Fineract beans, only when {@code gateway.fineract.enabled=true}. The connection comes from
 * {@link FineractConnections}: the console's, else the environment's. A missing one no longer stops start-up:
 * accounting work queues and set-up keeps failing, visibly, until an admin sets it.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "gateway.fineract.enabled", havingValue = "true")
class FineractConfig {

    private static final Logger log = LoggerFactory.getLogger(FineractConfig.class);

    @Bean
    FineractClient fineractClient(RestClient.Builder builder, FineractConnections connections, JsonMapper json) {
        FineractConnection connection = connections.current();
        if (!connection.complete()) {
            log.error("Fineract is enabled but has no address or user name. Set them under Settings in the console, "
                    + "or FINERACT_BASE_URL and FINERACT_USERNAME. Accounting work queues until then.");
        }
        FineractClient client = new FineractClient(builder, connection, json);
        connections.onChange(client::configure);
        return client;
    }

    @Bean
    FineractAccountOpener fineractAccountOpener(FineractClient client) {
        return new FineractAccountOpener(client);
    }

    @Bean
    FineractPoster fineractPoster(FineractClient client) {
        return new FineractPoster(client);
    }

    @Bean
    FineractJournal fineractJournal(FineractClient client) {
        return new FineractJournal(client);
    }

    @Bean
    FineractAccounts fineractAccounts(FineractClient client) {
        return new FineractAccounts(client);
    }

    @Bean
    FineractSetup fineractSetup(FineractClient client, MeterRegistry meters, FineractConnections connections,
                                GatewayProperties props) {
        FineractSetup setup = new FineractSetup(
                new FineractBootstrap(client, props.fineract().createGlAccounts()), meters);
        // Registered after the client's listener, so set-up runs against the new connection.
        connections.onChange(c -> setup.reset());
        return setup;
    }
}
