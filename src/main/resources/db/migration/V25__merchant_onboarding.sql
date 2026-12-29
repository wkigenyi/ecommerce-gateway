-- Merchant onboarding: contact details, and an admin's approval before a merchant may have LIVE keys.

-- Required for new merchants (the application checks it). NULL only on merchants made before this migration.
ALTER TABLE merchants ADD COLUMN contact_email VARCHAR(254);
ALTER TABLE merchants ADD COLUMN contact_phone VARCHAR(16);

-- When and by whom the merchant was approved for LIVE. NULL: test mode, LIVE keys are refused.
ALTER TABLE merchants ADD COLUMN live_approved_at TIMESTAMPTZ;
ALTER TABLE merchants ADD COLUMN live_approved_by VARCHAR(128);

-- Merchants that already hold a working LIVE key stay live.
UPDATE merchants m SET live_approved_at = now(), live_approved_by = 'migration'
WHERE EXISTS (SELECT 1 FROM merchant_api_keys k
              WHERE k.merchant_id = m.id AND k.environment = 'LIVE' AND k.revoked_at IS NULL);
