-- Mobile money gateway: initial schema.
-- Money is stored as BIGINT minor units (UGX has no minor unit, so 1 = 1 UGX).

CREATE TABLE merchants (
    id                  UUID PRIMARY KEY,
    code                VARCHAR(64)  NOT NULL UNIQUE,
    name                VARCHAR(255) NOT NULL,
    status              VARCHAR(16)  NOT NULL,          -- ACTIVE | SUSPENDED
    account_mode        VARCHAR(16)  NOT NULL,          -- AGGREGATOR | DIRECT
    webhook_url         VARCHAR(1024),
    webhook_secret_enc  TEXT,                           -- AES-GCM encrypted HMAC secret
    max_amount          BIGINT,                         -- per-payment limit, null = no limit
    created_at          TIMESTAMPTZ  NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL,
    version             BIGINT       NOT NULL DEFAULT 0
);

CREATE TABLE merchant_api_keys (
    id            UUID PRIMARY KEY,
    merchant_id   UUID        NOT NULL REFERENCES merchants (id),
    environment   VARCHAR(8)  NOT NULL,                 -- TEST | LIVE
    key_prefix    VARCHAR(24) NOT NULL,                 -- shown in UI, e.g. mk_test_ab12
    key_hash      VARCHAR(64)    NOT NULL UNIQUE,          -- SHA-256 hex of full key
    created_at    TIMESTAMPTZ NOT NULL,
    last_used_at  TIMESTAMPTZ,
    revoked_at    TIMESTAMPTZ
);
CREATE INDEX idx_api_keys_merchant ON merchant_api_keys (merchant_id);

-- Provider credentials for DIRECT-mode merchants (encrypted JSON blob).
CREATE TABLE merchant_provider_credentials (
    id               UUID PRIMARY KEY,
    merchant_id      UUID        NOT NULL REFERENCES merchants (id),
    provider         VARCHAR(16) NOT NULL,              -- MTN | AIRTEL
    credentials_enc  TEXT        NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL,
    updated_at       TIMESTAMPTZ NOT NULL,
    UNIQUE (merchant_id, provider)
);

-- MSISDN prefix routing (Uganda national significant number prefixes).
CREATE TABLE msisdn_prefixes (
    country_code  VARCHAR(2)  NOT NULL,
    prefix        VARCHAR(8)  NOT NULL,                 -- after country code, e.g. '77'
    provider      VARCHAR(16) NOT NULL,
    PRIMARY KEY (country_code, prefix)
);
-- NOTE: verify against current UCC numbering plan before go-live.
INSERT INTO msisdn_prefixes (country_code, prefix, provider) VALUES
    ('UG', '76', 'MTN'), ('UG', '77', 'MTN'), ('UG', '78', 'MTN'),
    ('UG', '70', 'AIRTEL'), ('UG', '74', 'AIRTEL'), ('UG', '75', 'AIRTEL');

CREATE TABLE payments (
    id                  UUID PRIMARY KEY,
    merchant_id         UUID         NOT NULL REFERENCES merchants (id),
    environment         VARCHAR(8)   NOT NULL,          -- TEST | LIVE (from API key)
    account_mode        VARCHAR(16)  NOT NULL,          -- snapshot of merchant mode at creation
    provider            VARCHAR(16)  NOT NULL,
    provider_ref        VARCHAR(128),                   -- reference used with the provider
    provider_status     VARCHAR(64),                    -- raw provider status / code
    status              VARCHAR(16)  NOT NULL,          -- CREATED | PENDING | SUCCESSFUL | FAILED | EXPIRED
    amount              BIGINT       NOT NULL CHECK (amount > 0),
    currency            VARCHAR(3)      NOT NULL,
    msisdn              VARCHAR(16)  NOT NULL,          -- E.164 without '+', e.g. 256772123456
    merchant_reference  VARCHAR(128) NOT NULL,
    idempotency_key     VARCHAR(128) NOT NULL,
    description         VARCHAR(255),
    callback_url        VARCHAR(1024),                  -- overrides merchant webhook_url
    failure_reason      VARCHAR(512),
    check_count         INT          NOT NULL DEFAULT 0,
    last_checked_at     TIMESTAMPTZ,
    completed_at        TIMESTAMPTZ,
    created_at          TIMESTAMPTZ  NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL,
    version             BIGINT       NOT NULL DEFAULT 0,
    UNIQUE (merchant_id, idempotency_key),
    UNIQUE (merchant_id, merchant_reference),
    UNIQUE (provider, provider_ref)
);
CREATE INDEX idx_payments_status_created ON payments (status, created_at);
CREATE INDEX idx_payments_merchant_created ON payments (merchant_id, created_at DESC);

-- Append-only audit trail.
CREATE TABLE payment_events (
    id           BIGSERIAL PRIMARY KEY,
    payment_id   UUID        NOT NULL REFERENCES payments (id),
    type         VARCHAR(32) NOT NULL,                  -- STATE_CHANGE | PROVIDER_CALL | CALLBACK_RECEIVED | ...
    from_status  VARCHAR(16),
    to_status    VARCHAR(16),
    detail       JSONB,
    created_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_payment_events_payment ON payment_events (payment_id, id);

CREATE TABLE webhook_outbox (
    id                  UUID PRIMARY KEY,
    merchant_id         UUID          NOT NULL REFERENCES merchants (id),
    payment_id          UUID          REFERENCES payments (id),
    event_type          VARCHAR(64)   NOT NULL,         -- payment.succeeded | payment.failed | ...
    target_url          VARCHAR(1024) NOT NULL,
    payload             TEXT          NOT NULL,         -- exact bytes that get signed
    status              VARCHAR(16)   NOT NULL,         -- PENDING | DELIVERED | DEAD
    attempts            INT           NOT NULL DEFAULT 0,
    next_attempt_at     TIMESTAMPTZ   NOT NULL,
    last_response_code  INT,
    last_error          VARCHAR(1024),
    created_at          TIMESTAMPTZ   NOT NULL,
    delivered_at        TIMESTAMPTZ
);
CREATE INDEX idx_webhook_due ON webhook_outbox (status, next_attempt_at);

-- Aggregator-mode balances: one CREDIT per successful payment.
CREATE TABLE ledger_entries (
    id           BIGSERIAL PRIMARY KEY,
    merchant_id  UUID        NOT NULL REFERENCES merchants (id),
    payment_id   UUID        UNIQUE REFERENCES payments (id),
    entry_type   VARCHAR(16) NOT NULL,                  -- CREDIT | DEBIT (settlement, future)
    amount       BIGINT      NOT NULL,
    currency     VARCHAR(3)     NOT NULL,
    description  VARCHAR(255),
    created_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_ledger_merchant ON ledger_entries (merchant_id);

-- Dashboard logins.
CREATE TABLE users (
    id             UUID PRIMARY KEY,
    username       VARCHAR(128) NOT NULL UNIQUE,
    password_hash  VARCHAR(255) NOT NULL,
    role           VARCHAR(16)  NOT NULL,               -- ADMIN | MERCHANT
    merchant_id    UUID REFERENCES merchants (id),
    enabled        BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMPTZ  NOT NULL,
    CHECK (role <> 'MERCHANT' OR merchant_id IS NOT NULL)
);

-- ShedLock (scheduled job locking across instances).
CREATE TABLE shedlock (
    name        VARCHAR(64)  PRIMARY KEY,
    lock_until  TIMESTAMPTZ  NOT NULL,
    locked_at   TIMESTAMPTZ  NOT NULL,
    locked_by   VARCHAR(255) NOT NULL
);
