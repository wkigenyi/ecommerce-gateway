-- The invoice as a document (PDF): who issues it, who it is for, how to pay it, and emailing it when issued.

-- Our own details on invoices, set by an admin. One row at most; without one, invoices show what is missing.
CREATE TABLE billing_issuer (
    id         INT          PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    details    TEXT         NOT NULL,   -- JSON: BillingIssuer.Details
    updated_at TIMESTAMPTZ  NOT NULL,
    updated_by VARCHAR(100) NOT NULL
);

-- Every change, since it decides which bank account merchants pay into.
CREATE TABLE billing_issuer_changes (
    id         UUID         PRIMARY KEY,
    old_value  TEXT,                    -- null: the first time
    new_value  TEXT         NOT NULL,
    changed_by VARCHAR(100) NOT NULL,
    changed_at TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_billing_issuer_changes_at ON billing_issuer_changes (changed_at DESC);

-- The merchant as it should appear on its invoices. Without a legal name, the merchant's name.
ALTER TABLE merchant_billing ADD COLUMN legal_name VARCHAR(200);
ALTER TABLE merchant_billing ADD COLUMN address VARCHAR(300);
ALTER TABLE merchant_billing ADD COLUMN tin VARCHAR(10);

-- Both sides' details as they were when the invoice was issued (or first sent), as JSON, so that an issued invoice
-- does not change when they do. Null: not fixed yet, shown with today's details.
ALTER TABLE invoices ADD COLUMN issuer_details TEXT;
ALTER TABLE invoices ADD COLUMN buyer_details TEXT;
ALTER TABLE invoices ADD CONSTRAINT invoices_details_together
    CHECK ((issuer_details IS NULL) = (buyer_details IS NULL));

-- An email that carries the invoice's PDF, made when it is sent.
ALTER TABLE notifications ADD COLUMN attach_invoice BOOLEAN NOT NULL DEFAULT FALSE;
