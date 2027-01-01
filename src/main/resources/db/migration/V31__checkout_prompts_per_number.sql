-- How often a phone number was asked to pay from checkout links lately, whichever merchant's they were.
CREATE INDEX idx_payments_checkout_msisdn ON payments (msisdn, created_at DESC)
    WHERE checkout_session_id IS NOT NULL AND msisdn IS NOT NULL AND NOT simulated;
