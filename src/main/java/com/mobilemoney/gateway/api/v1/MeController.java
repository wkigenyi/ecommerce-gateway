package com.mobilemoney.gateway.api.v1;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.security.CurrentMerchant;
import com.mobilemoney.gateway.security.MerchantPrincipal;

/** Lets merchants verify their API key and see which merchant/environment it maps to. */
@RestController
@RequestMapping("/api/v1/me")
class MeController {

    @GetMapping
    MerchantPrincipal me(@CurrentMerchant MerchantPrincipal merchant) {
        return merchant;
    }
}
