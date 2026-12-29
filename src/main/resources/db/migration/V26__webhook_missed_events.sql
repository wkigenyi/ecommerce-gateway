-- Webhooks that had nowhere to go are kept as SKIPPED, so they can be sent once the merchant sets a URL.
-- target_url: where the last attempt went, or null when there was no URL. Each attempt goes to the payment's own
-- callback URL, or else to the merchant's URL at that moment.
ALTER TABLE webhook_outbox ALTER COLUMN target_url DROP NOT NULL;

-- A merchant's latest deliveries: the webhook check, resending missed events, and the lists.
CREATE INDEX idx_webhook_merchant_created ON webhook_outbox (merchant_id, created_at DESC);
