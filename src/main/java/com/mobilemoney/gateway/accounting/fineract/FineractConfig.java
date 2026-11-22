package com.mobilemoney.gateway.accounting.fineract;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;

/** Fineract beans, only when {@code gateway.fineract.enabled=true}. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "gateway.fineract.enabled", havingValue = "true")
class FineractConfig {

    @Bean
    FineractClient fineractClient(RestClient.Builder builder, GatewayProperties props, JsonMapper json) {
        GatewayProperties.Fineract config = props.fineract();
        if (config.baseUrl() == null || config.baseUrl().isBlank()
                || config.username() == null || config.username().isBlank()) {
            throw new IllegalStateException(
                    "gateway.fineract.enabled is true but base-url or username is not set (FINERACT_BASE_URL, "
                            + "FINERACT_USERNAME, FINERACT_PASSWORD)");
        }
        return new FineractClient(builder, config, json);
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
    FineractAccounts fineractAccounts(FineractClient client) {
        return new FineractAccounts(client);
    }

    @Bean
    FineractSetup fineractSetup(FineractClient client, MeterRegistry meters) {
        return new FineractSetup(new FineractBootstrap(client), meters);
    }
}
