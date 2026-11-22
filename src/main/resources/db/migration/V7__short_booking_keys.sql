-- Booking keys are <yyyymmdd>-<S|B><M|A|F><seq>-<merchant id, base64url>: Fineract keeps the Idempotency-Key of
-- each request (key + ":deposit" etc.) in 50 characters, so a key is at most 42. Existing rows are dev data with
-- the old, longer keys; they are dropped with their links from the entries, which are re-booked on the next run.
UPDATE accounting_entries SET booking_id = NULL
WHERE booking_id IN (SELECT id FROM accounting_bookings WHERE length(booking_key) > 42);
DELETE FROM accounting_bookings WHERE length(booking_key) > 42;
ALTER TABLE accounting_bookings ALTER COLUMN booking_key TYPE VARCHAR(42);
