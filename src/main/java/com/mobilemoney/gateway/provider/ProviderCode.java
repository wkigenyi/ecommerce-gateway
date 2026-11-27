package com.mobilemoney.gateway.provider;

public enum ProviderCode {
    MTN,
    AIRTEL,
    /**
     * The card processor (hosted checkout). Its adapter is not built yet; the code exists so card money can be
     * booked (docs/accounting-design.md section 10). Card processors only use the platform's credentials.
     */
    FLUTTERWAVE,
    /** Local simulator for development and tests; never enabled in production. */
    MOCK
}
