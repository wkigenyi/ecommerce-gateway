-- Phase G (accounting): paying aggregator merchants what we owe them, in settlement batches recorded by hand.

-- Where and how often a merchant is paid. Only admins change it; every change is recorded below.
CREATE TABLE merchant_payout_settings (
    merchant_id     UUID         PRIMARY KEY REFERENCES merchants (id),
    method          VARCHAR(16)  NOT NULL,              -- BANK | MTN_WALLET
    bank_name       VARCHAR(100),
    bank_branch     VARCHAR(100),
    account_name    VARCHAR(150) NOT NULL,              -- the name the bank or wallet has
    account_number  VARCHAR(40),                        -- BANK
    msisdn          VARCHAR(16),                        -- MTN_WALLET, 256XXXXXXXXX
    schedule        VARCHAR(16)  NOT NULL,              -- DAILY | WEEKLY | MONTHLY
    minimum_payout  BIGINT,                             -- NULL = platform default
    updated_at      TIMESTAMPTZ  NOT NULL,
    updated_by      VARCHAR(128) NOT NULL,
    CHECK (method IN ('BANK', 'MTN_WALLET')),
    CHECK (schedule IN ('DAILY', 'WEEKLY', 'MONTHLY')),
    CHECK (minimum_payout IS NULL OR minimum_payout >= 0),
    CHECK (method <> 'BANK' OR (bank_name IS NOT NULL AND account_number IS NOT NULL)),
    CHECK (method <> 'MTN_WALLET' OR msisdn IS NOT NULL)
);

CREATE TABLE merchant_payout_settings_history (
    id              BIGSERIAL    PRIMARY KEY,
    merchant_id     UUID         NOT NULL REFERENCES merchants (id),
    settings        TEXT         NOT NULL,              -- JSON of the settings as saved
    changed_at      TIMESTAMPTZ  NOT NULL,
    changed_by      VARCHAR(128) NOT NULL
);
CREATE INDEX idx_payout_settings_history ON merchant_payout_settings_history (merchant_id, id);

-- DRAFT (lines can be changed) -> APPROVED (pay them outside the gateway, then record each) -> COMPLETED once
-- every line is PAID or FAILED. CANCELLED before anything was paid.
CREATE TABLE settlement_batches (
    id            UUID         PRIMARY KEY,
    number        VARCHAR(20)  NOT NULL UNIQUE,         -- SB-YYYYMMDD-NN
    status        VARCHAR(16)  NOT NULL,
    created_by    VARCHAR(128) NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL,
    approved_by   VARCHAR(128),
    approved_at   TIMESTAMPTZ,
    completed_at  TIMESTAMPTZ,
    cancelled_by  VARCHAR(128),
    cancelled_at  TIMESTAMPTZ,
    CHECK (status IN ('DRAFT', 'APPROVED', 'COMPLETED', 'CANCELLED'))
);

-- One merchant's payout in a batch. The payout details are copied in, so later changes don't rewrite history.
CREATE TABLE payout_lines (
    id              UUID         PRIMARY KEY,
    batch_id        UUID         NOT NULL REFERENCES settlement_batches (id),
    merchant_id     UUID         NOT NULL REFERENCES merchants (id),
    amount          BIGINT       NOT NULL CHECK (amount > 0),
    currency        VARCHAR(3)   NOT NULL,
    status          VARCHAR(16)  NOT NULL,              -- PENDING | PAID | FAILED | CANCELLED
    method          VARCHAR(16)  NOT NULL,
    bank_name       VARCHAR(100),
    bank_branch     VARCHAR(100),
    account_name    VARCHAR(150) NOT NULL,
    account_number  VARCHAR(40),
    msisdn          VARCHAR(16),
    reference       VARCHAR(100),                       -- the bank or wallet reference, once paid
    paid_on         DATE,
    recorded_by     VARCHAR(128),
    failure_reason  VARCHAR(300),
    booking_id      BIGINT       REFERENCES accounting_bookings (id),
    created_at      TIMESTAMPTZ  NOT NULL,
    updated_at      TIMESTAMPTZ  NOT NULL,
    UNIQUE (batch_id, merchant_id),
    CHECK (status IN ('PENDING', 'PAID', 'FAILED', 'CANCELLED'))
);
-- A merchant is in at most one unpaid payout at a time, so the same money is never paid twice.
CREATE UNIQUE INDEX uq_payout_lines_open ON payout_lines (merchant_id) WHERE status = 'PENDING';
CREATE INDEX idx_payout_lines_batch ON payout_lines (batch_id);
CREATE INDEX idx_payout_lines_merchant ON payout_lines (merchant_id, created_at);

-- Bookings can now be a payout: a withdrawal from the settlement account.
ALTER TABLE accounting_bookings DROP CONSTRAINT accounting_bookings_kind_check;
ALTER TABLE accounting_bookings ADD CONSTRAINT accounting_bookings_kind_check
    CHECK (kind IN ('AGGREGATOR_PAYMENT', 'DIRECT_PAYMENT_FEE', 'INVOICE_PAYMENT', 'PAYOUT'));
