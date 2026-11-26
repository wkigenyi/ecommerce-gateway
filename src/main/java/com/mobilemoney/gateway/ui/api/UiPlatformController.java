package com.mobilemoney.gateway.ui.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.settings.PlatformSettings;
import com.mobilemoney.gateway.provider.card.CardProcessorRegistry;

/** Platform defaults the admin screens show next to per-merchant overrides. */
@RestController
class UiPlatformController {

    private final GatewayProperties props;
    private final PlatformSettings settings;
    private final CardProcessorRegistry cardProcessors;

    UiPlatformController(GatewayProperties props, PlatformSettings settings, CardProcessorRegistry cardProcessors) {
        this.props = props;
        this.settings = settings;
        this.cardProcessors = cardProcessors;
    }

    /** The values in force, including any an admin set under Settings. */
    @GetMapping("/api/ui/admin/platform")
    PlatformDefaults platform() {
        var payments = props.payments();
        return new PlatformDefaults(settings.merchantApiPerMinute(),
                payments == null ? "UGX" : payments.currency(),
                settings.paymentMinAmount(), settings.paymentMaxAmount(),
                settings.cardMinAmount(), settings.cardMaxAmount(),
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
