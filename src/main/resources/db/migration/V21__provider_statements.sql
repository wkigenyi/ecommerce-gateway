-- Gap 4 (docs/accounting-design.md section 7): MTN and Airtel statements of the platform's collection wallets, the
-- third leg of reconciliation. Imported by an admin (JSON, or CSV in a configured column layout); each line is
-- matched to the payment it is; what the books lack is booked as one journal entry per statement.

CREATE TABLE provider_statements (
    id                 UUID         PRIMARY KEY,
    provider           VARCHAR(16)  NOT NULL CHECK (provider IN ('MTN', 'AIRTEL')),
    period_from        DATE         NOT NULL,
    period_to          DATE         NOT NULL,
    currency           VARCHAR(3)   NOT NULL,
    opening_balance    BIGINT       NOT NULL,
    closing_balance    BIGINT       NOT NULL,
    source             VARCHAR(16)  NOT NULL CHECK (source IN ('JSON', 'CSV')),
    file_name          VARCHAR(200),
    journal_posting_id BIGINT       REFERENCES journal_postings (id),
    imported_by        VARCHAR(100) NOT NULL,
    imported_at        TIMESTAMPTZ  NOT NULL,
    CHECK (period_to >= period_from)
);
CREATE INDEX idx_provider_statements_provider ON provider_statements (provider, period_to);

-- One line of a statement. A provider's transaction id is unique across statements, so an overlapping statement
-- does not count a line twice (it is skipped). kind: CREDIT (money in), DEBIT (money out, unexplained),
-- TRANSFER_OUT (a sweep to the settlement bank account), FEE (the provider's charge on its own line).
CREATE TABLE provider_statement_lines (
    id             BIGSERIAL    PRIMARY KEY,
    statement_id   UUID         NOT NULL REFERENCES provider_statements (id),
    provider       VARCHAR(16)  NOT NULL,
    transaction_id VARCHAR(128) NOT NULL,
    external_id    VARCHAR(128),
    kind           VARCHAR(16)  NOT NULL CHECK (kind IN ('CREDIT', 'DEBIT', 'TRANSFER_OUT', 'FEE')),
    amount         BIGINT       NOT NULL CHECK (amount >= 0),
    fee            BIGINT       NOT NULL DEFAULT 0 CHECK (fee >= 0),
    occurred_at    TIMESTAMPTZ  NOT NULL,
    description    VARCHAR(300),
    payment_id     UUID         REFERENCES payments (id),
    -- MATCHED, AMOUNT_DIFFERS (a payment, another amount), UNMATCHED (a credit or debit the gateway does not know:
    -- booked to suspense 1900), or BOOKED (a fee or a transfer, booked as such)
    status         VARCHAR(16)  NOT NULL CHECK (status IN ('MATCHED', 'AMOUNT_DIFFERS', 'UNMATCHED', 'BOOKED')),
    UNIQUE (provider, transaction_id)
);
CREATE INDEX idx_provider_statement_lines_statement ON provider_statement_lines (statement_id);
CREATE INDEX idx_provider_statement_lines_payment ON provider_statement_lines (payment_id);

ALTER TABLE journal_postings DROP CONSTRAINT journal_postings_kind_check;
ALTER TABLE journal_postings ADD CONSTRAINT journal_postings_kind_check
    CHECK (kind IN ('CARD_SETTLEMENT', 'PROVIDER_STATEMENT'));
