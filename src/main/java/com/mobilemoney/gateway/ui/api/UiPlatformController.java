package com.mobilemoney.gateway.ui.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.common.config.GatewayProperties;

/** Platform defaults the admin screens show next to per-merchant overrides. */
@RestController
class UiPlatformController {

    private final GatewayProperties props;

    UiPlatformController(GatewayProperties props) {
        this.props = props;
    }

    @GetMapping("/api/ui/admin/platform")
    PlatformDefaults platform() {
        int rateLimit = props.rateLimits() == null ? 600 : props.rateLimits().merchantApiPerMinute();
        var payments = props.payments();
        return new PlatformDefaults(rateLimit,
                payments == null ? "UGX" : payments.currency(),
                payments == null ? 500 : payments.minAmount(),
                payments == null ? 5_000_000 : payments.maxAmount());
    }

    /** {@code maxAmount}: the platform ceiling; a merchant's own maximum can only be lower. */
    record PlatformDefaults(int merchantApiPerMinute, String currency, long minAmount, long maxAmount) {}
}
