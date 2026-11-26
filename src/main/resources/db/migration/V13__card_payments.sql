-- Card payments on checkout sessions (docs/merchant-integration.md, "Paying by card").
-- The payer enters the card on a card processor's hosted page, never here: the gateway keeps the brand and the
-- last four digits the processor reports, and nothing else about a card.

-- MOBILE_MONEY (everything so far) or CARD.
ALTER TABLE payments ADD COLUMN method VARCHAR(16) NOT NULL DEFAULT 'MOBILE_MONEY';

-- A card payment has no phone number. For a card payment, payments.provider names the card processor.
ALTER TABLE payments ALTER COLUMN msisdn DROP NOT NULL;

ALTER TABLE payments ADD COLUMN card_brand VARCHAR(32);     -- as the processor reports it, e.g. VISA
ALTER TABLE payments ADD COLUMN card_last4 VARCHAR(4);
-- The processor's hosted page for this payment, where the payer is sent.
ALTER TABLE payments ADD COLUMN redirect_url VARCHAR(2048);

ALTER TABLE payments ADD CONSTRAINT ck_payments_method_fields CHECK (
    (method = 'MOBILE_MONEY' AND msisdn IS NOT NULL AND card_brand IS NULL AND card_last4 IS NULL
        AND redirect_url IS NULL)
    OR (method = 'CARD' AND msisdn IS NULL)
);

-- Four digits is all of a card number this table can hold.
ALTER TABLE payments ADD CONSTRAINT ck_payments_card_last4 CHECK (card_last4 IS NULL OR card_last4 ~ '^[0-9]{4}$');

-- The books for card money (fee rates per method, the processor settling days later, chargebacks, a payout
-- holdback) do not exist yet, so a card payment can only ever be a TEST payment. The code refuses LIVE card
-- payments before it gets here; this makes sure. Drop it in the migration that adds card accounting.
ALTER TABLE payments ADD CONSTRAINT ck_payments_card_test_only CHECK (method <> 'CARD' OR environment = 'TEST');

-- Cards are off until an admin enables them for the merchant. card_max_amount lowers the platform's card
-- maximum for this merchant (null = the platform's), separately from max_amount for mobile money.
ALTER TABLE merchants ADD COLUMN cards_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE merchants ADD COLUMN card_max_amount BIGINT CHECK (card_max_amount > 0);

-- The methods a session offers the payer, fixed when it is created: MOBILE_MONEY, CARD or both, comma separated.
ALTER TABLE checkout_sessions ADD COLUMN payment_methods VARCHAR(64) NOT NULL DEFAULT 'MOBILE_MONEY';
