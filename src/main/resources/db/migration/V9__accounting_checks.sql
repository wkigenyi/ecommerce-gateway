-- Phase E (accounting): checks that Fineract has what the gateway posted.

-- When a POSTED booking was found in Fineract as posted. NULL = not checked yet, or the last check found an issue
-- (then it is checked again on every run until it passes).
ALTER TABLE accounting_bookings ADD COLUMN verified_at TIMESTAMPTZ;
CREATE INDEX idx_accounting_bookings_unverified ON accounting_bookings (id)
    WHERE status = 'POSTED' AND verified_at IS NULL;

-- One run per day (Africa/Kampala; a re-run replaces it).
CREATE TABLE accounting_check_runs (
    id                BIGSERIAL PRIMARY KEY,
    check_date        DATE         NOT NULL UNIQUE,
    started_at        TIMESTAMPTZ  NOT NULL,
    finished_at       TIMESTAMPTZ,
    bookings_checked  INT          NOT NULL DEFAULT 0,
    accounts_checked  INT          NOT NULL DEFAULT 0,
    error             VARCHAR(500)                       -- the run stopped early (Fineract not answering)
);

CREATE TABLE accounting_check_issues (
    id           BIGSERIAL PRIMARY KEY,
    run_id       BIGINT       NOT NULL REFERENCES accounting_check_runs (id) ON DELETE CASCADE,
    kind         VARCHAR(32)  NOT NULL,  -- MISSING_IN_FINERACT | AMOUNT_MISMATCH | REVERSED_IN_FINERACT |
                                         -- TOTALS_MISMATCH | BALANCE_MISMATCH | NO_ACCOUNT
    merchant_id  UUID         NOT NULL REFERENCES merchants (id),
    product      VARCHAR(32)  NOT NULL,
    booking_key  VARCHAR(42),
    expected     BIGINT,
    actual       BIGINT,
    detail       VARCHAR(500) NOT NULL
);
CREATE INDEX idx_accounting_check_issues_run ON accounting_check_issues (run_id);
