-- Platform settings an admin can change from the console (README.md, "Settings an admin can change"). The environment value
-- (application.yml) stays the default; a row here overrides it, and deleting the row goes back to the default.
-- Only the settings listed in PlatformSetting can be stored; secrets and settings that could lock admins out
-- stay in the environment.
CREATE TABLE platform_settings (
    key         VARCHAR(80) PRIMARY KEY,
    value       BIGINT       NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL,
    updated_by  VARCHAR(100) NOT NULL
);

-- Every change, kept for good. old_value / new_value null = the environment default.
CREATE TABLE platform_setting_changes (
    id          UUID PRIMARY KEY,
    key         VARCHAR(80)  NOT NULL,
    old_value   BIGINT,
    new_value   BIGINT,
    -- The environment default when the change was made, so the history reads the same after a redeploy.
    default_value BIGINT     NOT NULL,
    changed_by  VARCHAR(100) NOT NULL,
    changed_at  TIMESTAMPTZ  NOT NULL
);

CREATE INDEX ix_platform_setting_changes_at ON platform_setting_changes (changed_at DESC);
CREATE INDEX ix_platform_setting_changes_key ON platform_setting_changes (key, changed_at DESC);
