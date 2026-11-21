-- Reconciliation scans unresolved payments (CREATED / PENDING / EXPIRED) by age.
CREATE INDEX idx_payments_unresolved ON payments (created_at)
    WHERE status IN ('CREATED', 'PENDING', 'EXPIRED');

-- Ledger balances are summed per merchant and currency.
CREATE INDEX idx_ledger_merchant_currency ON ledger_entries (merchant_id, currency);
