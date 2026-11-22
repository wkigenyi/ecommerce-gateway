-- Phase F (accounting): invoices for DIRECT merchants' fees, their payments, and blocking new payments when a
-- merchant does not pay.

-- Per-merchant billing settings and state. Without a row the platform defaults apply and nothing is blocked.
CREATE TABLE merchant_billing (
    merchant_id     UUID         PRIMARY KEY REFERENCES merchants (id),
    credit_limit    BIGINT,                               -- NULL = platform default; 0 = prepaid
    blocked_reason  VARCHAR(300),                         -- NULL = not blocked
    blocked_at      TIMESTAMPTZ,
    updated_at      TIMESTAMPTZ  NOT NULL,
    CHECK (credit_limit IS NULL OR credit_limit >= 0)
);

-- One per merchant and calendar month (Africa/Kampala) with fees. Totals are fixed when issued, from the
-- month's accounting entries; the detail is the merchant's statement for the period.
CREATE TABLE invoices (
    id                      UUID         PRIMARY KEY,
    number                  VARCHAR(20)  NOT NULL UNIQUE,  -- INV-YYYYMM-NNNN
    merchant_id             UUID         NOT NULL REFERENCES merchants (id),
    period_start            DATE         NOT NULL,
    period_end              DATE         NOT NULL,        -- inclusive
    currency                VARCHAR(3)   NOT NULL,
    payment_count           INT          NOT NULL,
    fee                     BIGINT       NOT NULL,
    vat                     BIGINT       NOT NULL,
    total                   BIGINT       NOT NULL,
    amount_paid             BIGINT       NOT NULL DEFAULT 0,
    status                  VARCHAR(16)  NOT NULL,        -- ISSUED | PAID
    issued_on               DATE         NOT NULL,
    due_on                  DATE         NOT NULL,
    grace_until             DATE         NOT NULL,        -- unpaid after this day blocks new payments
    paid_at                 TIMESTAMPTZ,
    efris_fdn               VARCHAR(64),                  -- URA EFRIS fiscal document number, once integrated
    efris_verification_code VARCHAR(64),
    created_at              TIMESTAMPTZ  NOT NULL,
    UNIQUE (merchant_id, period_start),
    CHECK (status IN ('ISSUED', 'PAID')),
    CHECK (total = fee + vat AND total > 0 AND amount_paid >= 0)
);
CREATE INDEX idx_invoices_unpaid ON invoices (grace_until) WHERE status = 'ISSUED';

-- Money a merchant paid towards an invoice. Booked in Fineract as a deposit to the billing account.
CREATE TABLE invoice_payments (
    id           UUID         PRIMARY KEY,
    invoice_id   UUID         NOT NULL REFERENCES invoices (id),
    amount       BIGINT       NOT NULL CHECK (amount > 0),
    channel      VARCHAR(32)  NOT NULL,                   -- BANK_TRANSFER | MTN_COLLECTION | AIRTEL_COLLECTION
    reference    VARCHAR(100) NOT NULL,                   -- bank or wallet reference
    paid_on      DATE         NOT NULL,
    recorded_by  VARCHAR(128) NOT NULL,
    booking_id   BIGINT       REFERENCES accounting_bookings (id),
    created_at   TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_invoice_payments_invoice ON invoice_payments (invoice_id);

-- Bookings can now also be a payment received on the billing account (a deposit, no payments behind it).
ALTER TABLE accounting_bookings DROP CONSTRAINT accounting_bookings_kind_check;
ALTER TABLE accounting_bookings ADD CONSTRAINT accounting_bookings_kind_check
    CHECK (kind IN ('AGGREGATOR_PAYMENT', 'DIRECT_PAYMENT_FEE', 'INVOICE_PAYMENT'));
ALTER TABLE accounting_bookings
    ADD COLUMN channel VARCHAR(32),  -- the deposit's channel when it is not a provider's (PaymentChannel)
    ADD COLUMN receipt VARCHAR(100); -- the deposit's receipt number when it is not a payment count
