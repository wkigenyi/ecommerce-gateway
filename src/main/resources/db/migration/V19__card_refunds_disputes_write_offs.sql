-- Phase J (card money, docs/accounting-design.md 10.6): refunds, chargebacks and write-offs of card receivables.
-- All are recorded by an admin for now (the money is real, so a person confirms it): a refund once it was made at
-- Flutterwave, a chargeback when Flutterwave reports it. Each books on the merchant's card account; a LIVE
-- payment's only (TEST and simulated payments are recorded and never booked).

-- Money given back to the payer, at Flutterwave.
CREATE TABLE card_refunds (
    id                  UUID         PRIMARY KEY,
    payment_id          UUID         NOT NULL REFERENCES payments (id),
    merchant_id         UUID         NOT NULL REFERENCES merchants (id),
    amount              BIGINT       NOT NULL CHECK (amount > 0),
    currency            VARCHAR(3)   NOT NULL,
    reason              VARCHAR(500) NOT NULL,
    processor_reference VARCHAR(128),
    booking_id          BIGINT       REFERENCES accounting_bookings (id),   -- null when not booked (TEST)
    created_by          VARCHAR(100) NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_card_refunds_payment ON card_refunds (payment_id);
CREATE INDEX idx_card_refunds_merchant ON card_refunds (merchant_id, created_at);

-- A cardholder's dispute. OPEN takes the amount out of the card account at once (Flutterwave holds it from us);
-- WON puts it back; LOST and ACCEPTED leave it out. The chargeback fee, if any, is the merchant's and is never
-- returned.
CREATE TABLE card_disputes (
    id                  UUID         PRIMARY KEY,
    payment_id          UUID         NOT NULL REFERENCES payments (id),
    merchant_id         UUID         NOT NULL REFERENCES merchants (id),
    amount              BIGINT       NOT NULL CHECK (amount > 0),
    chargeback_fee      BIGINT       NOT NULL DEFAULT 0 CHECK (chargeback_fee >= 0),
    currency            VARCHAR(3)   NOT NULL,
    reason              VARCHAR(500) NOT NULL,
    processor_reference VARCHAR(128),
    respond_by          DATE,                                               -- Flutterwave's deadline for evidence
    status              VARCHAR(16)  NOT NULL CHECK (status IN ('OPEN', 'WON', 'LOST', 'ACCEPTED')),
    note                VARCHAR(500),
    booking_id          BIGINT       REFERENCES accounting_bookings (id),
    fee_booking_id      BIGINT       REFERENCES accounting_bookings (id),
    reversal_booking_id BIGINT       REFERENCES accounting_bookings (id),
    opened_by           VARCHAR(100) NOT NULL,
    opened_at           TIMESTAMPTZ  NOT NULL,
    resolved_by         VARCHAR(100),
    resolved_at         TIMESTAMPTZ
);
CREATE INDEX idx_card_disputes_payment ON card_disputes (payment_id);
CREATE INDEX idx_card_disputes_status ON card_disputes (status, opened_at);
CREATE INDEX idx_card_disputes_merchant ON card_disputes (merchant_id, opened_at);

-- What an overdrawn card account owes us and will not be recovered, written off with a second admin's approval:
-- a deposit to the card account with payment type "Card write-off" (Dr 5900, Cr 1310).
CREATE TABLE card_write_offs (
    id           UUID         PRIMARY KEY,
    merchant_id  UUID         NOT NULL REFERENCES merchants (id),
    amount       BIGINT       NOT NULL CHECK (amount > 0),
    currency     VARCHAR(3)   NOT NULL,
    reason       VARCHAR(500) NOT NULL,
    status       VARCHAR(16)  NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED')),
    booking_id   BIGINT       REFERENCES accounting_bookings (id),
    requested_by VARCHAR(100) NOT NULL,
    requested_at TIMESTAMPTZ  NOT NULL,
    decided_by   VARCHAR(100),
    decided_at   TIMESTAMPTZ
);
CREATE INDEX idx_card_write_offs_merchant ON card_write_offs (merchant_id, requested_at);
-- One write-off waiting at a time per merchant, so the same debt is never put up twice.
CREATE UNIQUE INDEX uq_card_write_offs_pending ON card_write_offs (merchant_id) WHERE status = 'PENDING';

ALTER TABLE accounting_bookings DROP CONSTRAINT accounting_bookings_kind_check;
ALTER TABLE accounting_bookings ADD CONSTRAINT accounting_bookings_kind_check
    CHECK (kind IN ('AGGREGATOR_PAYMENT', 'DIRECT_PAYMENT_FEE', 'INVOICE_PAYMENT', 'PAYOUT', 'CARD_PAYMENT',
                    'CARD_RELEASE', 'CARD_RELEASE_IN', 'CARD_COVER', 'CARD_COVER_IN', 'CARD_REFUND', 'CHARGEBACK',
                    'CHARGEBACK_FEE', 'CHARGEBACK_REVERSAL', 'CARD_WRITE_OFF'));
