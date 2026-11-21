-- Phase 3: payment execution details.

-- TRUE when the payment was executed by the mock provider (TEST environment only).
-- payments.provider still records the network (MTN / AIRTEL) the number belongs to.
ALTER TABLE payments ADD COLUMN simulated BOOLEAN NOT NULL DEFAULT FALSE;

-- SHA-256 of the request fields, so an Idempotency-Key reused with a different body is rejected.
ALTER TABLE payments ADD COLUMN request_hash VARCHAR(64) NOT NULL DEFAULT '';

-- The provider's own transaction id once known (MTN financialTransactionId, Airtel airtel_money_id).
ALTER TABLE payments ADD COLUMN provider_transaction_id VARCHAR(128);

CREATE INDEX idx_payments_merchant_reference ON payments (merchant_id, merchant_reference);
