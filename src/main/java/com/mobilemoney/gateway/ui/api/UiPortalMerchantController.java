package com.mobilemoney.gateway.ui.api;

import java.time.Instant;
import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.BookedPayments;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.user.AppUserDetails;

/** The signed-in merchant's own account: its contact details, and whether it is live or still in test mode. */
@RestController
class UiPortalMerchantController {

    private final MerchantService merchants;
    private final BookedPayments booked;

    UiPortalMerchantController(MerchantService merchants, BookedPayments booked) {
        this.booked = booked;
        this.merchants = merchants;
    }

    @GetMapping("/api/ui/portal/merchant")
    PortalMerchant merchant(@AuthenticationPrincipal AppUserDetails user) {
        Merchant m = merchants.get(user.merchantId());
        return new PortalMerchant(m.getId(), m.getCode(), m.getName(), m.getContactEmail(), m.getContactPhone(),
                m.isLive(), m.getLiveApprovedAt(), booked.testPayments());
    }

    /** {@code live} false: test mode, LIVE keys are refused. {@code testPaymentsBooked}: TEST payments count in the balance. */
    record PortalMerchant(UUID id, String code, String name, String contactEmail, String contactPhone, boolean live,
                          Instant liveApprovedAt, boolean testPaymentsBooked) {}
}
