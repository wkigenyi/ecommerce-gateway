-- Where the payer page sends the customer back to the shop, once the session is paid or closed
-- (docs/merchant-integration.md, "Create a session"). Optional; set by the merchant, never by the payer.
ALTER TABLE checkout_sessions ADD COLUMN return_url VARCHAR(1024);
