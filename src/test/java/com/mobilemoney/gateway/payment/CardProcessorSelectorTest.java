package com.mobilemoney.gateway.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.card.CardNotification;
import com.mobilemoney.gateway.provider.card.CardPaymentStatus;
import com.mobilemoney.gateway.provider.card.CardProcessor;
import com.mobilemoney.gateway.provider.card.CardProcessorRegistry;
import com.mobilemoney.gateway.provider.card.HostedPayment;
import com.mobilemoney.gateway.provider.card.HostedPaymentRequest;
import com.mobilemoney.gateway.provider.card.InboundNotification;

/**
 * Which processor and whose credentials a card payment gets. No real processor exists yet, so one is faked
 * here under a code borrowed from mobile money; a real one will have its own.
 */
class CardProcessorSelectorTest {

    private static final ProviderCode REAL = ProviderCode.AIRTEL;
    private static final UUID MERCHANT = UUID.randomUUID();
    private static final ProviderCredentials PLATFORM = new ProviderCredentials.Airtel("platform", "secret", null);

    @Test
    void testKeysUseTheMockWhenItIsEnabled() {
        var selection = selector(processor(ProviderCode.MOCK, null), processor(REAL, PLATFORM))
                .select(ApiEnvironment.TEST);
        assertThat(selection.simulated()).isTrue();
        assertThat(selection.adapter().code()).isEqualTo(ProviderCode.MOCK);
        assertThat(selection.credentials()).isEqualTo(new ProviderCredentials.None(ProviderCode.MOCK));
    }

    @Test
    void testKeysUseTheRealProcessorWhenAskedTo() {
        var both = new CardProcessorRegistry(List.of(processor(ProviderCode.MOCK, null), processor(REAL, PLATFORM)));
        var selector = new CardProcessorSelector(both, true);
        assertThat(selector.select(ApiEnvironment.TEST).adapter().code()).isEqualTo(REAL);
        assertThat(selector.select(ApiEnvironment.TEST).simulated()).isFalse();
        // Payments already started with the mock stay with it.
        assertThat(selector.selectFor(card(ProviderCode.MOCK, true)).adapter().code()).isEqualTo(ProviderCode.MOCK);

        var mockOnly = new CardProcessorRegistry(List.of(processor(ProviderCode.MOCK, null)));
        assertThatThrownBy(() -> new CardProcessorSelector(mockOnly, true))
                .hasMessageContaining("FLUTTERWAVE_ENABLED=true");
    }

    @Test
    void withoutAnyProcessorThereAreNoCardPayments() {
        assertThatThrownBy(() -> selector().select(ApiEnvironment.TEST))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.PROVIDER_UNAVAILABLE));
        // The mock never stands in for a real processor.
        assertThatThrownBy(() -> selector(processor(ProviderCode.MOCK, null))
                .select(ApiEnvironment.LIVE))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.PROVIDER_UNAVAILABLE));
    }

    @Test
    void everyMerchantUsesThePlatformsCredentials() {
        // Card money is always aggregated: no merchant brings its own processor account, whatever its mode.
        var selection = selector(processor(REAL, PLATFORM)).select(ApiEnvironment.TEST);
        assertThat(selection.simulated()).isFalse();
        assertThat(selection.adapter().code()).isEqualTo(REAL);
        assertThat(selection.credentials()).isSameAs(PLATFORM);

        assertThatThrownBy(() -> selector(processor(REAL, null)).select(ApiEnvironment.TEST))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.PROVIDER_NOT_CONFIGURED));
    }

    @Test
    void anExistingPaymentKeepsTheProcessorItWasMadeWith() {
        Payment simulated = card(ProviderCode.MOCK, true);
        assertThat(selector(processor(ProviderCode.MOCK, null), processor(REAL, PLATFORM)).selectFor(simulated)
                .adapter().code()).isEqualTo(ProviderCode.MOCK);

        Payment real = card(REAL, false);
        var selection = selector(processor(ProviderCode.MOCK, null), processor(REAL, PLATFORM)).selectFor(real);
        assertThat(selection.adapter().code()).isEqualTo(REAL);
        assertThat(selection.credentials()).isSameAs(PLATFORM);
    }

    private CardProcessorSelector selector(CardProcessor... processors) {
        return new CardProcessorSelector(new CardProcessorRegistry(List.of(processors)), false);
    }

    private static Payment card(ProviderCode processor, boolean simulated) {
        return Payment.createCard(new Payment.NewCardPayment(MERCHANT, ApiEnvironment.TEST, AccountMode.AGGREGATOR,
                processor, simulated, 1000, "UGX", "ref", "key", "hash", null, null, null), Instant.now());
    }

    private static CardProcessor processor(ProviderCode code, ProviderCredentials platform) {
        return new CardProcessor() {
            @Override
            public ProviderCode code() {
                return code;
            }

            @Override
            public Optional<ProviderCredentials> platformCredentials() {
                return Optional.ofNullable(platform);
            }

            @Override
            public HostedPayment createHostedPayment(HostedPaymentRequest request, ProviderCredentials credentials) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CardPaymentStatus checkStatus(String reference, ProviderCredentials credentials) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<CardNotification> readNotification(InboundNotification inbound) {
                return Optional.empty();
            }

            @Override
            public boolean isAuthentic(InboundNotification inbound, ProviderCredentials credentials) {
                return false;
            }
        };
    }
}
