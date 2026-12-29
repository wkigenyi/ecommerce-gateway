-- When a webhook was last tried. The check of a merchant's URL goes by the latest attempt, not the newest event: an
-- older event resent after a fix shows that the URL works again. Null on deliveries from before this column.
ALTER TABLE webhook_outbox ADD COLUMN last_attempt_at TIMESTAMPTZ;
