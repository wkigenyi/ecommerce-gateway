-- Gap 6 (merchant request 0003): merchants refund card payments through the API. A merchant's request carries an
-- Idempotency-Key, so a retry returns the refund already made instead of refunding twice.
ALTER TABLE card_refunds ADD COLUMN idempotency_key VARCHAR(100);
ALTER TABLE card_refunds ADD COLUMN processor_status VARCHAR(40);   -- the processor's status for the refund
CREATE UNIQUE INDEX uq_card_refunds_idempotency ON card_refunds (payment_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
