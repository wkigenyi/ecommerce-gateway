-- Gap 3: payouts the gateway sends itself (MTN Disbursements), Airtel wallets as a payout method, and payout fees
-- passed on to the merchant.

-- Airtel wallets can be paid out to (by hand for now: Airtel's disbursement API is not wired yet).
ALTER TABLE merchant_payout_settings DROP CONSTRAINT merchant_payout_settings_method_check;
ALTER TABLE merchant_payout_settings ADD CONSTRAINT merchant_payout_settings_method_check
    CHECK (method IN ('BANK', 'MTN_WALLET', 'AIRTEL_WALLET'));
ALTER TABLE merchant_payout_settings DROP CONSTRAINT merchant_payout_settings_check1;
ALTER TABLE merchant_payout_settings ADD CONSTRAINT ck_payout_settings_wallet
    CHECK (method = 'BANK' OR msisdn IS NOT NULL);

-- The payout fee, passed on to the merchant: the line's amount leaves the settlement account; amount - fee is
-- what the merchant receives. Fixed when the batch is proposed, from the method's fee (gateway.settlement.payout-fees).
ALTER TABLE payout_lines ADD COLUMN fee BIGINT NOT NULL DEFAULT 0 CHECK (fee >= 0);
ALTER TABLE payout_lines ADD CONSTRAINT ck_payout_lines_fee CHECK (fee < amount);
ALTER TABLE payout_lines ADD COLUMN fee_booking_id BIGINT REFERENCES accounting_bookings (id);

-- Sending by the gateway (MTN wallets when MTN Disbursements is on). NULL: paid by hand, as before.
--   QUEUED  approved, not sent yet
--   SENT    MTN has it; waiting for its final status
--   UNKNOWN the send's answer was lost; the status check decides (and only resends what MTN never received)
--   DONE    MTN gave a final answer: the line is PAID or FAILED
-- disbursement_ref is fixed before the first send, so a resend can never pay twice: MTN refuses a reference it
-- already has.
ALTER TABLE payout_lines ADD COLUMN send_status VARCHAR(16)
    CHECK (send_status IS NULL OR send_status IN ('QUEUED', 'SENT', 'UNKNOWN', 'DONE'));
ALTER TABLE payout_lines ADD COLUMN disbursement_ref UUID UNIQUE;
ALTER TABLE payout_lines ADD COLUMN send_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE payout_lines ADD COLUMN next_send_at TIMESTAMPTZ;
ALTER TABLE payout_lines ADD COLUMN provider_status VARCHAR(100);
ALTER TABLE payout_lines ADD COLUMN last_send_error VARCHAR(300);
CREATE INDEX idx_payout_lines_sending ON payout_lines (next_send_at)
    WHERE send_status IN ('QUEUED', 'SENT', 'UNKNOWN');

-- The payout fee is its own booking after the withdrawal (Fineract does not roll back a withdrawal in a batch).
ALTER TABLE accounting_bookings DROP CONSTRAINT accounting_bookings_kind_check;
ALTER TABLE accounting_bookings ADD CONSTRAINT accounting_bookings_kind_check
    CHECK (kind IN ('AGGREGATOR_PAYMENT', 'DIRECT_PAYMENT_FEE', 'INVOICE_PAYMENT', 'PAYOUT', 'CARD_PAYMENT',
                    'CARD_RELEASE', 'CARD_RELEASE_IN', 'CARD_COVER', 'CARD_COVER_IN', 'CARD_REFUND', 'CHARGEBACK',
                    'CHARGEBACK_FEE', 'CHARGEBACK_REVERSAL', 'CARD_WRITE_OFF', 'PAYOUT_FEE'));
