-- Tracing a Fineract line to the payments behind it: every line a booking made there, not only its main one.
-- Fineract gives fee and VAT lines no external id, so they can only be recognised by their transaction id.
ALTER TABLE accounting_bookings
    ADD COLUMN fee_transaction_id BIGINT,
    ADD COLUMN vat_transaction_id BIGINT,
    -- the fee and VAT lines were looked for in Fineract and could not be told apart from others: not guessed
    ADD COLUMN lines_unclear BOOLEAN NOT NULL DEFAULT false;

-- A fee-only booking's transaction id is its last charge: the VAT when there is VAT, else the fee. The other lines
-- of bookings posted before this are looked up in Fineract by BookingLinesJob.
UPDATE accounting_bookings SET vat_transaction_id = fineract_transaction_id
WHERE status = 'POSTED' AND kind IN ('DIRECT_PAYMENT_FEE', 'CHARGEBACK_FEE', 'PAYOUT_FEE') AND vat > 0;
UPDATE accounting_bookings SET fee_transaction_id = fineract_transaction_id
WHERE status = 'POSTED' AND kind IN ('DIRECT_PAYMENT_FEE', 'CHARGEBACK_FEE', 'PAYOUT_FEE') AND vat = 0;

CREATE INDEX idx_accounting_bookings_tx ON accounting_bookings (fineract_transaction_id);
CREATE INDEX idx_accounting_bookings_fee_tx ON accounting_bookings (fee_transaction_id);
CREATE INDEX idx_accounting_bookings_vat_tx ON accounting_bookings (vat_transaction_id);
CREATE INDEX idx_accounting_bookings_unlinked ON accounting_bookings (merchant_id, product)
    WHERE status = 'POSTED' AND ((fee > 0 AND fee_transaction_id IS NULL) OR (vat > 0 AND vat_transaction_id IS NULL));
