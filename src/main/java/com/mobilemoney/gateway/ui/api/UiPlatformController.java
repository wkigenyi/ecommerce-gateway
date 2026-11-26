package com.mobilemoney.gateway.ui.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.provider.card.CardProcessorRegistry;

/** Platform defaults the admin screens show next to per-merchant overrides. */
@RestController
class UiPlatformController {

    private final GatewayProperties props;
    private final CardProcessorRegistry cardProcessors;

    UiPlatformController(GatewayProperties props, CardProcessorRegistry cardProcessors) {
        this.props = props;
        this.cardProcessors = cardProcessors;
    }

    @GetMapping("/api/ui/admin/platform")
    PlatformDefaults platform() {
        int rateLimit = props.rateLimits() == null ? 600 : props.rateLimits().merchantApiPerMinute();
        var payments = props.payments();
        var cards = props.cardSettings();
        return new PlatformDefaults(rateLimit,
                payments == null ? "UGX" : payments.currency(),
                payments == null ? 500 : payments.minAmount(),
                payments == null ? 5_000_000 : payments.maxAmount(),
                cards.minAmount(), cards.maxAmount(),
                cardProcessors.mock().isPresent() || cardProcessors.real().isPresent());
    }

    /**
     * {@code maxAmount}: the platform ceiling for mobile money; a merchant's own maximum can only be lower.
     * {@code cardMinAmount} / {@code cardMaxAmount}: the same for card payments, which have their own limits.
     * {@code cardsAvailable}: whether this gateway has a card processor at all (only the mock one so far, for
     * TEST keys); when false, enabling cards for a merchant has no effect.
     */
    record PlatformDefaults(int merchantApiPerMinute, String currency, long minAmount, long maxAmount,
                            long cardMinAmount, long cardMaxAmount, boolean cardsAvailable) {}
}
