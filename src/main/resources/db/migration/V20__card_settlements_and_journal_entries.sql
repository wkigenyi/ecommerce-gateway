-- Phase K (card money, docs/accounting-design.md 10.9): Flutterwave's settlements to our bank, the journal entries
-- for them, and what card reconciliation needs.

-- What the gateway sends to Fineract as GL journal entries (not on a merchant account). Fineract does not keep the
-- reference number unique (checked on 1.16.1), so each entry is sent with its reference as the Idempotency-Key,
-- and before a retry the gateway looks it up by date and reference.
CREATE TABLE journal_postings (
    id                      BIGSERIAL    PRIMARY KEY,
    reference               VARCHAR(50)  NOT NULL UNIQUE,
    kind                    VARCHAR(32)  NOT NULL CHECK (kind IN ('CARD_SETTLEMENT')),
    value_date              DATE         NOT NULL,
    currency                VARCHAR(3)   NOT NULL,
    amount                  BIGINT       NOT NULL CHECK (amount > 0),   -- total of the debits (= the credits)
    lines                   TEXT         NOT NULL,                     -- JSON: [{"gl":"1200","side":"DEBIT","amount":950}]
    comments                VARCHAR(500) NOT NULL,
    status                  VARCHAR(16)  NOT NULL CHECK (status IN ('PENDING', 'POSTED', 'DEAD')),
    attempts                INT          NOT NULL DEFAULT 0,
    next_attempt_at         TIMESTAMPTZ  NOT NULL,
    last_error              VARCHAR(500),
    fineract_transaction_id VARCHAR(64),
    created_at              TIMESTAMPTZ  NOT NULL,
    posted_at               TIMESTAMPTZ,
    verified_at             TIMESTAMPTZ
);
CREATE INDEX idx_journal_postings_due ON journal_postings (next_attempt_at, id) WHERE status = 'PENDING';

-- A settlement: Flutterwave paid us, into the settlement bank account, the card money of some payments less its
-- fees and what it held back for refunds and chargebacks. gross - processor_fees - chargeback_fees - refunds -
-- chargebacks = net. The refunds and chargebacks were already booked on the merchants' card accounts (Cr 1120), so
-- the journal entry is Dr 1200 net, Dr 5120 fees, Cr 1120 net + fees.
CREATE TABLE card_settlements (
    id                      UUID         PRIMARY KEY,
    processor               VARCHAR(16)  NOT NULL,
    processor_settlement_id VARCHAR(128) NOT NULL,
    settled_on              DATE         NOT NULL,
    currency                VARCHAR(3)   NOT NULL,
    gross                   BIGINT       NOT NULL CHECK (gross >= 0),
    processor_fees          BIGINT       NOT NULL CHECK (processor_fees >= 0),
    chargeback_fees         BIGINT       NOT NULL CHECK (chargeback_fees >= 0),
    refunds                 BIGINT       NOT NULL CHECK (refunds >= 0),
    chargebacks             BIGINT       NOT NULL CHECK (chargebacks >= 0),
    net                     BIGINT       NOT NULL CHECK (net >= 0),
    bank_reference          VARCHAR(128),
    unsettled_balance       BIGINT,      -- what Flutterwave said it still held for us after this settlement, if given
    journal_posting_id      BIGINT       REFERENCES journal_postings (id),
    recorded_by             VARCHAR(100) NOT NULL,
    recorded_at             TIMESTAMPTZ  NOT NULL,
    UNIQUE (processor, processor_settlement_id),
    CHECK (gross - processor_fees - chargeback_fees - refunds - chargebacks = net)
);

-- The payments a settlement paid, as Flutterwave lists them (its tx_ref is our payments.provider_ref).
CREATE TABLE card_settlement_lines (
    id                       BIGSERIAL    PRIMARY KEY,
    settlement_id            UUID         NOT NULL REFERENCES card_settlements (id),
    reference                VARCHAR(128) NOT NULL,
    processor_transaction_id VARCHAR(128),
    amount                   BIGINT       NOT NULL CHECK (amount > 0),
    fee                      BIGINT       NOT NULL CHECK (fee >= 0),
    payment_id               UUID         REFERENCES payments (id)   -- null when no payment has this reference
);
CREATE INDEX idx_card_settlement_lines_settlement ON card_settlement_lines (settlement_id);
CREATE INDEX idx_card_settlement_lines_payment ON card_settlement_lines (payment_id);
CREATE INDEX idx_card_settlement_lines_reference ON card_settlement_lines (reference);

-- The daily check also checks journal entries, which are not on a merchant's account.
ALTER TABLE accounting_check_issues ALTER COLUMN merchant_id DROP NOT NULL;
ALTER TABLE accounting_check_issues ALTER COLUMN product DROP NOT NULL;
