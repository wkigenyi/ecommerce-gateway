-- The Fineract connection an admin set in the console (README.md, "Fineract connection"). At most one row; when
-- there is none, the environment's FINERACT_* values apply. The password is encrypted with ENCRYPTION_KEY.
CREATE TABLE fineract_connection (
    id                  SMALLINT PRIMARY KEY CHECK (id = 1),
    base_url            VARCHAR(1024) NOT NULL,
    tenant              VARCHAR(100)  NOT NULL,
    username            VARCHAR(200)  NOT NULL,
    password_encrypted  TEXT,
    connect_timeout_s   INTEGER       NOT NULL,
    read_timeout_s      INTEGER       NOT NULL,
    updated_at          TIMESTAMPTZ   NOT NULL,
    updated_by          VARCHAR(100)  NOT NULL
);

-- Every save and every return to the environment, kept for good. Never holds the password: only whether it
-- changed. "changes" lists the changed fields with old and new values.
CREATE TABLE fineract_connection_changes (
    id                  UUID PRIMARY KEY,
    action              VARCHAR(16)   NOT NULL,   -- SAVED or RESET
    changes             JSONB         NOT NULL,
    password_changed    BOOLEAN       NOT NULL,
    fineract_version    VARCHAR(40),
    changed_by          VARCHAR(100)  NOT NULL,
    changed_at          TIMESTAMPTZ   NOT NULL
);

CREATE INDEX ix_fineract_connection_changes_at ON fineract_connection_changes (changed_at DESC);
