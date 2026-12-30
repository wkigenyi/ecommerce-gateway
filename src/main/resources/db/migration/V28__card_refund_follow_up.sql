-- A processor accepting a refund is not the customer being paid: Flutterwave takes days, and can still fail it.
-- Refunds sent to a processor are followed until they are PAID or FAILED; one that failed is put back.
ALTER TABLE card_refunds ADD COLUMN state VARCHAR(16) NOT NULL DEFAULT 'RECORDED'
    CHECK (state IN ('RECORDED', 'IN_PROGRESS', 'PAID', 'FAILED'));
ALTER TABLE card_refunds ADD COLUMN processor_refund_id VARCHAR(64);   -- the reference may be one an admin typed
ALTER TABLE card_refunds ADD COLUMN next_check_at TIMESTAMPTZ;
ALTER TABLE card_refunds ADD COLUMN check_note VARCHAR(300);           -- why the last check could not tell
ALTER TABLE card_refunds ADD COLUMN finished_at TIMESTAMPTZ;           -- when we learnt it was PAID or FAILED
ALTER TABLE card_refunds ADD COLUMN reversal_booking_id BIGINT REFERENCES accounting_bookings (id);

-- Refunds sent before this: only those have a processor status. They are checked at once.
UPDATE card_refunds
SET state = 'IN_PROGRESS', next_check_at = now(),
    processor_refund_id = CASE WHEN processor_reference ~ '^[0-9]+$' THEN processor_reference END
WHERE processor_status IS NOT NULL;

CREATE INDEX idx_card_refunds_to_check ON card_refunds (next_check_at) WHERE state = 'IN_PROGRESS';

ALTER TABLE accounting_bookings DROP CONSTRAINT accounting_bookings_kind_check;
ALTER TABLE accounting_bookings ADD CONSTRAINT accounting_bookings_kind_check
    CHECK (kind IN ('AGGREGATOR_PAYMENT', 'DIRECT_PAYMENT_FEE', 'INVOICE_PAYMENT', 'PAYOUT', 'CARD_PAYMENT',
                    'CARD_RELEASE', 'CARD_RELEASE_IN', 'CARD_COVER', 'CARD_COVER_IN', 'CARD_REFUND',
                    'CARD_REFUND_REVERSAL', 'CHARGEBACK', 'CHARGEBACK_FEE', 'CHARGEBACK_REVERSAL', 'CARD_WRITE_OFF',
                    'PAYOUT_FEE'));
