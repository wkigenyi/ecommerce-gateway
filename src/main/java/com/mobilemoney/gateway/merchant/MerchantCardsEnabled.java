package com.mobilemoney.gateway.merchant;

import java.util.UUID;

/**
 * Published inside the transaction that turns cards on for a merchant, so the accounting set-up can queue its card
 * account (and the settlement account card money is released to) atomically with the change.
 */
public record MerchantCardsEnabled(UUID merchantId) {}
