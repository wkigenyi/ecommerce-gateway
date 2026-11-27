-- Phase I (card money, docs/accounting-design.md 10.6 and 10.7): card payments are booked, and card money is
-- released from the card account to the settlement account after a holdback and a reserve.

-- Card money now has its books, so a card payment may be a LIVE one. The code still refuses LIVE card payments
-- until the Flutterwave adapter exists (CardPaymentService, Payment.createCard, session creation).
ALTER TABLE payments DROP CONSTRAINT ck_payments_card_test_only;

-- A day of LIVE card payments for one merchant is one booking on its card account.
ALTER TABLE accounting_entries DROP CONSTRAINT accounting_entries_kind_check;
ALTER TABLE accounting_entries ADD CONSTRAINT accounting_entries_kind_check
    CHECK (kind IN ('AGGREGATOR_PAYMENT', 'DIRECT_PAYMENT_FEE', 'CARD_PAYMENT'));

-- A release (card -> settlement) and a cover (settlement -> card) are two bookings each, a withdrawal and then a
-- deposit: Fineract does not roll back a withdrawal in a batch (Q9), so they cannot be one. The deposit names the
-- withdrawal it follows (after_booking_id) and is not sent until that is POSTED.
ALTER TABLE accounting_bookings DROP CONSTRAINT accounting_bookings_kind_check;
ALTER TABLE accounting_bookings ADD CONSTRAINT accounting_bookings_kind_check
    CHECK (kind IN ('AGGREGATOR_PAYMENT', 'DIRECT_PAYMENT_FEE', 'INVOICE_PAYMENT', 'PAYOUT', 'CARD_PAYMENT',
                    'CARD_RELEASE', 'CARD_RELEASE_IN', 'CARD_COVER', 'CARD_COVER_IN'));
ALTER TABLE accounting_bookings ADD COLUMN after_booking_id BIGINT REFERENCES accounting_bookings (id);

-- Per-merchant holdback and reserve (null column = the platform's, gateway.cards.*).
CREATE TABLE merchant_card_terms (
    merchant_id   UUID        PRIMARY KEY REFERENCES merchants (id),
    holdback_days INT,
    reserve_bps   INT,
    reserve_days  INT,
    updated_at    TIMESTAMPTZ NOT NULL,
    CHECK (holdback_days IS NULL OR holdback_days BETWEEN 1 AND 60),
    CHECK (reserve_bps IS NULL OR reserve_bps BETWEEN 0 AND 5000),
    CHECK (reserve_days IS NULL OR reserve_days BETWEEN 0 AND 365)
);
