package com.mobilemoney.gateway.user;

public enum UserRole {
    /** Platform operator: manages all merchants. */
    ADMIN,
    /** Merchant portal user: sees only their own merchant's data. */
    MERCHANT
}
