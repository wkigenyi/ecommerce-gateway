package com.mobilemoney.gateway.merchant;

import java.util.UUID;

/**
 * Published inside the transaction that creates a merchant or changes its account mode, so listeners (the
 * accounting set-up) can queue work atomically with the change.
 */
public record MerchantModeAssigned(UUID merchantId, AccountMode accountMode) {}
