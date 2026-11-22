package com.mobilemoney.gateway.ui.api;

import jakarta.validation.Valid;

import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantRepository;
import com.mobilemoney.gateway.ui.api.UiDtos.LoginRequest;
import com.mobilemoney.gateway.ui.api.UiDtos.SessionUserResponse;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.user.PasswordAuthenticator;

/**
 * Sign-in for the web UI (mobile-money-ui). Only the UI's server calls this, with the UI client token. The UI
 * keeps its own session cookie, so nothing here creates a server session.
 */
@RestController
@RequestMapping("/api/ui/session")
class UiSessionController {

    private final PasswordAuthenticator authenticator;
    private final MerchantRepository merchants;

    UiSessionController(PasswordAuthenticator authenticator, MerchantRepository merchants) {
        this.authenticator = authenticator;
        this.merchants = merchants;
    }

    /** 200 with the user, or 401 {@code INVALID_CREDENTIALS}. Failures count towards the login lockout. */
    @PostMapping
    @Transactional(readOnly = true)
    SessionUserResponse signIn(@Valid @RequestBody LoginRequest req) {
        AppUserDetails user = authenticator.authenticate(req.username(), req.password());
        Merchant merchant = user.merchantId() == null ? null : merchants.findById(user.merchantId()).orElse(null);
        return SessionUserResponse.of(user, merchant);
    }
}
