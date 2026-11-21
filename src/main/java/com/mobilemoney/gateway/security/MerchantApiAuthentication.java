package com.mobilemoney.gateway.security;

import java.util.List;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

public class MerchantApiAuthentication extends AbstractAuthenticationToken {

    public static final String ROLE = "ROLE_MERCHANT_API";

    private final MerchantPrincipal principal;

    public MerchantApiAuthentication(MerchantPrincipal principal) {
        super(List.of(new SimpleGrantedAuthority(ROLE)));
        this.principal = principal;
        setAuthenticated(true);
    }

    @Override
    public Object getCredentials() {
        return null;
    }

    @Override
    public MerchantPrincipal getPrincipal() {
        return principal;
    }
}
