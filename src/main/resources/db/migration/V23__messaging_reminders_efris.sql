-- Gap 5: email and SMS through providers chosen under Settings, invoice reminders, and EFRIS submission.

-- Where a DIRECT merchant's invoices and reminders go.
ALTER TABLE merchant_billing ADD COLUMN contact_email VARCHAR(254);
ALTER TABLE merchant_billing ADD COLUMN contact_phone VARCHAR(16);

-- The email or SMS provider an admin set in the console, per channel. Without a row the environment's
-- (gateway.messaging.*) applies. settings: the provider's non-secret settings as JSON; the secret (SMTP password,
-- Africa's Talking API key) is encrypted with ENCRYPTION_KEY.
CREATE TABLE messaging_settings (
    channel          VARCHAR(8)   PRIMARY KEY CHECK (channel IN ('EMAIL', 'SMS')),
    provider         VARCHAR(32)  NOT NULL,
    settings         TEXT         NOT NULL,
    secret_encrypted TEXT,
    updated_at       TIMESTAMPTZ  NOT NULL,
    updated_by       VARCHAR(100) NOT NULL
);

-- Every save and return to the environment. Never holds the secret: only whether it changed.
CREATE TABLE messaging_settings_changes (
    id             UUID         PRIMARY KEY,
    channel        VARCHAR(8)   NOT NULL,
    action         VARCHAR(16)  NOT NULL,   -- SAVED or RESET
    provider       VARCHAR(32)  NOT NULL,
    changes        TEXT         NOT NULL,   -- JSON: field -> {old, new}
    secret_changed BOOLEAN      NOT NULL,
    changed_by     VARCHAR(100) NOT NULL,
    changed_at     TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_messaging_settings_changes_at ON messaging_settings_changes (changed_at DESC);

-- The outbox of emails and SMS. dedupe_key makes each message once (e.g. an invoice's reminder stage per channel).
-- SKIPPED: nothing to send it with (no provider, or no contact), kept so it is visible.
CREATE TABLE notifications (
    id                  BIGSERIAL    PRIMARY KEY,
    channel             VARCHAR(8)   NOT NULL CHECK (channel IN ('EMAIL', 'SMS')),
    purpose             VARCHAR(32)  NOT NULL,
    dedupe_key          VARCHAR(150) NOT NULL UNIQUE,
    merchant_id         UUID         REFERENCES merchants (id),
    invoice_id          UUID         REFERENCES invoices (id),
    recipient           VARCHAR(254),
    subject             VARCHAR(200),
    body                TEXT         NOT NULL,
    status              VARCHAR(16)  NOT NULL CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'SKIPPED')),
    attempts            INT          NOT NULL DEFAULT 0,
    next_attempt_at     TIMESTAMPTZ  NOT NULL,
    last_error          VARCHAR(500),
    provider            VARCHAR(32),
    provider_message_id VARCHAR(200),
    created_at          TIMESTAMPTZ  NOT NULL,
    sent_at             TIMESTAMPTZ
);
CREATE INDEX idx_notifications_due ON notifications (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX idx_notifications_merchant ON notifications (merchant_id, created_at);

-- EFRIS submission of each invoice (when gateway.efris.mode is not OFF): PENDING until URA gives the fiscal
-- document number and verification code; FAILED after URA refused it (visible, retried by an admin). NULL: not
-- submitted by the gateway (EFRIS off, or numbers entered by hand).
ALTER TABLE invoices ADD COLUMN efris_status VARCHAR(16)
    CHECK (efris_status IS NULL OR efris_status IN ('PENDING', 'SUBMITTED', 'FAILED'));
ALTER TABLE invoices ADD COLUMN efris_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE invoices ADD COLUMN efris_next_attempt_at TIMESTAMPTZ;
ALTER TABLE invoices ADD COLUMN efris_last_error VARCHAR(500);
ALTER TABLE invoices ADD COLUMN efris_submitted_at TIMESTAMPTZ;
CREATE INDEX idx_invoices_efris_due ON invoices (efris_next_attempt_at) WHERE efris_status = 'PENDING';
