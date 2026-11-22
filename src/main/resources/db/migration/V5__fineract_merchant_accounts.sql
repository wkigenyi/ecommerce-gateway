-- Phase B (accounting): each merchant's accounts in Fineract, the accounting source of record.
-- A merchant has one account per product it has needed: MERCHANT_SETTLEMENT while it collects in AGGREGATOR
-- mode (what we owe it), MERCHANT_BILLING once it collects in DIRECT mode (what it owes us). Rows are queued
-- here in the same transaction as the merchant change and opened in Fineract by a background job.
CREATE TABLE fineract_merchant_accounts (
    id                  BIGSERIAL PRIMARY KEY,
    merchant_id         UUID         NOT NULL REFERENCES merchants (id),
    product             VARCHAR(32)  NOT NULL,              -- MERCHANT_SETTLEMENT | MERCHANT_BILLING
    status              VARCHAR(16)  NOT NULL,              -- PENDING | OPEN | FAILED
    fineract_client_id  BIGINT,
    fineract_account_id BIGINT,
    fineract_account_no VARCHAR(32),
    attempts            INT          NOT NULL DEFAULT 0,
    next_attempt_at     TIMESTAMPTZ  NOT NULL,
    last_error          VARCHAR(500),
    created_at          TIMESTAMPTZ  NOT NULL,
    opened_at           TIMESTAMPTZ,
    UNIQUE (merchant_id, product),
    CHECK (product IN ('MERCHANT_SETTLEMENT', 'MERCHANT_BILLING')),
    CHECK (status IN ('PENDING', 'OPEN', 'FAILED'))
);
CREATE INDEX idx_fineract_accounts_due ON fineract_merchant_accounts (next_attempt_at) WHERE status = 'PENDING';

-- Backfill: every existing merchant gets the account for its current mode, and any merchant the gateway already
-- owes money (ledger credits from AGGREGATOR payments) gets a settlement account even if it is DIRECT now.
INSERT INTO fineract_merchant_accounts (merchant_id, product, status, next_attempt_at, created_at)
SELECT id, CASE account_mode WHEN 'DIRECT' THEN 'MERCHANT_BILLING' ELSE 'MERCHANT_SETTLEMENT' END,
       'PENDING', now(), now()
FROM merchants;

INSERT INTO fineract_merchant_accounts (merchant_id, product, status, next_attempt_at, created_at)
SELECT DISTINCT merchant_id, 'MERCHANT_SETTLEMENT', 'PENDING', now(), now()
FROM ledger_entries
ON CONFLICT (merchant_id, product) DO NOTHING;
