-- Phase H (card money, docs/accounting-design.md section 10): card fee plans and the "Merchant card" account.

-- A fee plan is per merchant, mode and payment method. Every card payment is aggregated (decision C1), so a card
-- plan only ever exists for AGGREGATOR.
ALTER TABLE merchant_fee_plans ADD COLUMN method VARCHAR(16) NOT NULL DEFAULT 'MOBILE_MONEY';
ALTER TABLE merchant_fee_plans DROP CONSTRAINT merchant_fee_plans_pkey;
ALTER TABLE merchant_fee_plans ADD PRIMARY KEY (merchant_id, account_mode, method);
ALTER TABLE merchant_fee_plans ADD CONSTRAINT ck_fee_plans_method
    CHECK (method = 'MOBILE_MONEY' OR (method = 'CARD' AND account_mode = 'AGGREGATOR'));

-- Card money is held in its own savings account per merchant (MERCHANT_CARD) before it is released to the
-- settlement account.
ALTER TABLE fineract_merchant_accounts DROP CONSTRAINT fineract_merchant_accounts_product_check;
ALTER TABLE fineract_merchant_accounts ADD CONSTRAINT fineract_merchant_accounts_product_check
    CHECK (product IN ('MERCHANT_SETTLEMENT', 'MERCHANT_BILLING', 'MERCHANT_CARD'));

-- Merchants already taking cards need the card account, and the settlement account its money is released to.
INSERT INTO fineract_merchant_accounts (merchant_id, product, status, next_attempt_at, created_at)
SELECT m.id, p.product, 'PENDING', now(), now()
FROM merchants m
CROSS JOIN (VALUES ('MERCHANT_CARD'), ('MERCHANT_SETTLEMENT')) AS p (product)
WHERE m.cards_enabled
ON CONFLICT (merchant_id, product) DO NOTHING;
