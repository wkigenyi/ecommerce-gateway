-- Phase 9: per-merchant API rate limit (requests per minute). NULL = the platform default
-- (gateway.rate-limits.merchant-api-per-minute).
ALTER TABLE merchants ADD COLUMN rate_limit_per_minute INT CHECK (rate_limit_per_minute > 0);
