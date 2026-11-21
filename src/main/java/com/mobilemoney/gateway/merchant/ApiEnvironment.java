package com.mobilemoney.gateway.merchant;

/** Which environment an API key (and the payments made with it) belongs to. */
public enum ApiEnvironment {
    TEST("mk_test_"),
    LIVE("mk_live_");

    private final String keyPrefix;

    ApiEnvironment(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public String keyPrefix() {
        return keyPrefix;
    }
}
