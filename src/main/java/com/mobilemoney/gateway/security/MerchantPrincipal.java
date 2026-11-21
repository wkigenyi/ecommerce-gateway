package com.mobilemoney.gateway.security;

import java.util.UUID;

import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;

/** The merchant behind an authenticated API-key request. */
public record MerchantPrincipal(UUID merchantId, String merchantCode, AccountMode accountMode,
                                ApiEnvironment environment, UUID apiKeyId) {}
