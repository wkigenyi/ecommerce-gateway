-- Checkout sessions: a payment the merchant sets up without a phone number. The payer opens the session's
-- public link, enters their own number, and the gateway starts an ordinary payment (docs/merchant-integration.md).

-- The status is not stored: it follows from these facts, so nothing has to run when a session's time is up.
--   PAID       paid_payment_id is set (first successful payment; also when it succeeds late)
--   CANCELLED  cancelled_at is set
--   PENDING    the latest payment is still CREATED or PENDING
--   EXPIRED    expires_at has passed
--   OPEN       otherwise
CREATE TABLE checkout_sessions (
    id                  UUID          PRIMARY KEY,
    merchant_id         UUID          NOT NULL REFERENCES merchants (id),
    environment         VARCHAR(8)    NOT NULL,         -- TEST | LIVE (from the API key that created it)
    token               VARCHAR(64)   NOT NULL UNIQUE,  -- the payer's credential: 128 random bits, URL-safe
    amount              BIGINT        NOT NULL CHECK (amount > 0),
    currency            VARCHAR(3)    NOT NULL,
    merchant_reference  VARCHAR(120)  NOT NULL,         -- payments are <reference>-<attempt>, within their 128
    idempotency_key     VARCHAR(128)  NOT NULL,
    request_hash        VARCHAR(64)   NOT NULL,
    description         VARCHAR(255),
    callback_url        VARCHAR(1024),                  -- passed on to the session's payments
    expires_at          TIMESTAMPTZ   NOT NULL,         -- no new attempts from here on
    attempts            INT           NOT NULL DEFAULT 0,   -- payments started
    latest_payment_id   UUID          REFERENCES payments (id),
    paid_payment_id     UUID          REFERENCES payments (id),
    paid_at             TIMESTAMPTZ,
    cancelled_at        TIMESTAMPTZ,
    created_at          TIMESTAMPTZ   NOT NULL,
    updated_at          TIMESTAMPTZ   NOT NULL,
    UNIQUE (merchant_id, idempotency_key),
    UNIQUE (merchant_id, merchant_reference)
);

-- NULL for payments requested directly with a phone number.
ALTER TABLE payments ADD COLUMN checkout_session_id UUID REFERENCES checkout_sessions (id);

CREATE INDEX idx_payments_checkout_session ON payments (checkout_session_id)
    WHERE checkout_session_id IS NOT NULL;

-- One payment waiting for approval per session, whatever the code above it does.
CREATE UNIQUE INDEX uq_payments_checkout_in_flight ON payments (checkout_session_id)
    WHERE checkout_session_id IS NOT NULL AND status IN ('CREATED', 'PENDING');
