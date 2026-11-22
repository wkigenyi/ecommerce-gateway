-- Phase C (accounting): fees, and what is booked in Fineract.

-- Per-merchant fee overrides. Without a row, the platform default for the mode applies (gateway.billing.*).
CREATE TABLE merchant_fee_plans (
    merchant_id   UUID        NOT NULL REFERENCES merchants (id),
    account_mode  VARCHAR(16) NOT NULL,
    percent_bps   INT         NOT NULL,                 -- basis points of the gross amount: 50 = 0.50%
    min_fee       BIGINT      NOT NULL,
    max_fee       BIGINT,                               -- NULL = no cap
    updated_at    TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (merchant_id, account_mode),
    CHECK (account_mode IN ('AGGREGATOR', 'DIRECT')),
    CHECK (percent_bps BETWEEN 0 AND 1000),
    CHECK (min_fee >= 0),
    CHECK (max_fee IS NULL OR max_fee >= min_fee)
);

-- Computed once, when the payment succeeds, from the plan in force then (NULL for payments before fees).
ALTER TABLE payments ADD COLUMN fee_amount BIGINT, ADD COLUMN vat_amount BIGINT;

-- Fineract slows down with every transaction on a savings account (docs/accounting-design.md, Q3), so payments
-- are not booked one by one. Each day (Africa/Kampala) is booked as one transaction set per merchant account and
-- provider: an accounting_bookings row. The detail stays here, one accounting_entries row per payment.

-- What is (or will be) booked in Fineract as one batch. booking_key is its idempotency key and the deposit's
-- externalId there: day-<merchantId>-<MSET|MBIL>-<provider|FEES>-<yyyymmdd>-<seq>. seq > 1 holds payments that
-- arrived after their day was already closed.
CREATE TABLE accounting_bookings (
    id                      BIGSERIAL PRIMARY KEY,
    booking_key             VARCHAR(100) NOT NULL UNIQUE,
    kind                    VARCHAR(32)  NOT NULL,      -- AGGREGATOR_PAYMENT | DIRECT_PAYMENT_FEE
    merchant_id             UUID         NOT NULL REFERENCES merchants (id),
    product                 VARCHAR(32)  NOT NULL,      -- Fineract account it posts to
    provider                VARCHAR(16),                -- the channel of the deposit; NULL for fee-only bookings
    value_date              DATE         NOT NULL,
    seq                     INT          NOT NULL,
    payment_count           INT          NOT NULL,
    amount                  BIGINT       NOT NULL,      -- gross money moved (0 for fee-only bookings)
    fee                     BIGINT       NOT NULL,
    vat                     BIGINT       NOT NULL,
    currency                VARCHAR(3)   NOT NULL,
    status                  VARCHAR(16)  NOT NULL,      -- PENDING | POSTED | DEAD
    attempts                INT          NOT NULL DEFAULT 0,
    next_attempt_at         TIMESTAMPTZ  NOT NULL,
    last_error              VARCHAR(500),
    fineract_transaction_id BIGINT,
    created_at              TIMESTAMPTZ  NOT NULL,
    posted_at               TIMESTAMPTZ,
    CHECK (kind IN ('AGGREGATOR_PAYMENT', 'DIRECT_PAYMENT_FEE')),
    CHECK (status IN ('PENDING', 'POSTED', 'DEAD')),
    CHECK (amount >= 0 AND fee >= 0 AND vat >= 0)
);
CREATE INDEX idx_accounting_bookings_due ON accounting_bookings (next_attempt_at, id) WHERE status = 'PENDING';
CREATE INDEX idx_accounting_bookings_account ON accounting_bookings (merchant_id, product, id) WHERE status = 'PENDING';

-- One row per payment to book. booking_id is NULL until the payment's day is closed.
CREATE TABLE accounting_entries (
    id            BIGSERIAL PRIMARY KEY,
    kind          VARCHAR(32)  NOT NULL,                -- AGGREGATOR_PAYMENT | DIRECT_PAYMENT_FEE
    merchant_id   UUID         NOT NULL REFERENCES merchants (id),
    product       VARCHAR(32)  NOT NULL,
    payment_id    UUID         NOT NULL UNIQUE REFERENCES payments (id),
    provider      VARCHAR(16)  NOT NULL,
    provider_ref  VARCHAR(128),
    amount        BIGINT       NOT NULL,                -- gross money moved (0 for fee-only entries)
    fee           BIGINT       NOT NULL,
    vat           BIGINT       NOT NULL,
    currency      VARCHAR(3)   NOT NULL,
    value_date    DATE         NOT NULL,                -- day the money moved, in the Fineract tenant zone
    booking_id    BIGINT       REFERENCES accounting_bookings (id),
    created_at    TIMESTAMPTZ  NOT NULL,
    CHECK (kind IN ('AGGREGATOR_PAYMENT', 'DIRECT_PAYMENT_FEE')),
    CHECK (amount >= 0 AND fee >= 0 AND vat >= 0)
);
CREATE INDEX idx_accounting_entries_unbooked ON accounting_entries (value_date) WHERE booking_id IS NULL;
CREATE INDEX idx_accounting_entries_booking ON accounting_entries (booking_id);

-- What the gateway already owes (ledger credits from LIVE aggregator payments) is booked too. Those payments
-- predate fees, so they post at their gross amount with no fee.
INSERT INTO accounting_entries (kind, merchant_id, product, payment_id, provider, provider_ref, amount, fee, vat,
                                currency, value_date, created_at)
SELECT 'AGGREGATOR_PAYMENT', p.merchant_id, 'MERCHANT_SETTLEMENT', p.id, p.provider, p.provider_ref, p.amount, 0, 0,
       p.currency, (coalesce(p.completed_at, l.created_at) AT TIME ZONE 'Africa/Kampala')::date, now()
FROM ledger_entries l
JOIN payments p ON p.id = l.payment_id
WHERE l.entry_type = 'CREDIT';
