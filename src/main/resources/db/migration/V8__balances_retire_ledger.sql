-- Phase D (accounting): balances come from Fineract; the gateway ledger is retired.

-- The last balance read from each Fineract account, and when. A merchant's balance is this plus the payments not
-- booked in it yet (accounting_entries whose booking was not posted before the read).
ALTER TABLE fineract_merchant_accounts
    ADD COLUMN fineract_balance  BIGINT,
    ADD COLUMN balance_synced_at TIMESTAMPTZ;

-- Every ledger credit has an accounting entry (V6 copied them, and both were written together since). Copy any
-- that slipped through before the table goes.
INSERT INTO accounting_entries (kind, merchant_id, product, payment_id, provider, provider_ref, amount, fee, vat,
                                currency, value_date, created_at)
SELECT 'AGGREGATOR_PAYMENT', p.merchant_id, 'MERCHANT_SETTLEMENT', p.id, p.provider, p.provider_ref, p.amount,
       coalesce(p.fee_amount, 0), coalesce(p.vat_amount, 0), p.currency,
       (coalesce(p.completed_at, l.created_at) AT TIME ZONE 'Africa/Kampala')::date, now()
FROM ledger_entries l
JOIN payments p ON p.id = l.payment_id
WHERE l.entry_type = 'CREDIT'
ON CONFLICT (payment_id) DO NOTHING;

DROP TABLE ledger_entries;
