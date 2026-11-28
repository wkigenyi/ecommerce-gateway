# 0024: Email and SMS under Settings, invoice reminders, EFRIS status

Backend commit: see `git log` for "gap 5" · Gateway restart needed: yes (done)

## Why
The gateway now sends email and SMS. The providers are chosen and configured under Settings: SMTP for email and
Africa's Talking for SMS to start with, and others can be added later. A change is saved only after a test message
reaches the admin. Secrets are stored encrypted and never shown.

What uses them for now: **invoice reminders** to direct merchants' **billing contacts** (an email and a phone per
merchant). Each stage goes once: before the due date, on it, overdue, the last day of grace, and when new
payments stop.

Invoices can also be **submitted to EFRIS** by the gateway. Each invoice gets a status. Only a simulator exists
until URA's client is built; with EFRIS off, the numbers are still entered by hand, as before.

## API changes
All admin endpoints are also under `/api/ui/admin/...`.

### Settings: email and SMS, new

**`GET /api/ui/admin/messaging`**

```json
{ "email": { "channel": "EMAIL", "provider": "SMTP", "settings": { "host": "smtp.example.com", "port": "587",
             "username": "mailer", "start-tls": "true", "from-address": "billing@…", "from-name": "Gateway billing" },
             "secretSet": true, "source": "CONSOLE", "updatedAt": "…", "updatedBy": "admin",
             "providers": ["NONE", "SMTP"] },
  "sms":   { "channel": "SMS", "provider": "AFRICAS_TALKING", "settings": { "username": "…", "sender-id": "…",
             "base-url": "https://api.africastalking.com" }, "secretSet": true, "source": "CONSOLE", …,
             "providers": ["NONE", "AFRICAS_TALKING"] } }
```

- `source`: `ENVIRONMENT` (the deployment's defaults) or `CONSOLE` (set here).
- `providers`: what the channel can use. Settings per provider:
  - `SMTP`: `host`, `port`, `username`, `start-tls`, `from-address`, `from-name`; the secret is the SMTP password.
  - `AFRICAS_TALKING`: `username`, `sender-id`, `base-url`; the secret is the API key.
- `NONE`: nothing is sent. Messages are kept as `SKIPPED`.

**`PUT /api/ui/admin/messaging/{EMAIL|SMS}`** with
`{"provider": "SMTP", "settings": {...}, "secret": "…", "testRecipient": "me@example.com"}`. It sends a test
message to `testRecipient` (an email address, or a phone number for SMS) and saves only if that went through.
- Omit `secret` to keep the one in force, for the same provider.
- Returns the channel's view.
- `422 CONNECTION_CHECK_FAILED`, with the reason, when the test did not go. Nothing is saved.

**`POST /api/ui/admin/messaging/{channel}/test`** with `{"recipient": "…"}` tests what is in force. Add
`provider` / `settings` / `secret` to test a candidate without saving it. Returns
`{"sent": true, "providerMessageId": "…"}`, or `422` as above.

**`DELETE /api/ui/admin/messaging/{channel}`**: back to the environment's provider.

**`GET /api/ui/admin/messaging/changes`**: the change history,
`[{ "channel", "action": "SAVED|RESET", "provider", "changes": { field: [old, new] }, "secretChanged", "changedBy", "changedAt" }]`.

### Messages sent, new
**`GET /api/ui/admin/notifications?status=&merchantId=&invoiceId=`** returns `{"items": [...]}`:

```json
{ "id": 12, "channel": "SMS", "purpose": "INVOICE_REMINDER", "merchantId": "…", "invoiceId": "…",
  "recipient": "256772123456", "subject": null, "body": "Reminder: invoice INV-… is due 1 Dec 2026…",
  "status": "SENT", "attempts": 1, "lastError": null, "provider": "AFRICAS_TALKING",
  "providerMessageId": "ATXid_…", "createdAt": "…", "sentAt": "…" }
```

`status` is `PENDING`, `SENT`, `FAILED` or `SKIPPED`. A skipped message's `lastError` says why: no provider for the
channel, or no contact. **`POST …/notifications/{id}/retry`** sends a FAILED or SKIPPED message again (`204`; `409`
otherwise), for example once a provider is set.

### Billing contacts, new
**`GET` / `PUT /api/ui/admin/merchants/{id}/billing-contacts`** with `{"email": "…", "phone": "0772 123 456"}`.
Blank clears one. Returns `{"email", "phone"}`, the phone as 256XXXXXXXXX. `400` with `fields.email` or
`fields.phone` when not valid.

### Reminders, new
**`POST /api/ui/admin/invoices/reminders/run`** queues today's reminders now; they normally go at 08:00 Kampala.
Returns `{"queued": n}`.

### Invoices, changed
`invoice` gains `efrisStatus` and `efrisLastError`:
- `efrisStatus` null: EFRIS off, or numbers entered by hand.
- `PENDING`: being submitted.
- `SUBMITTED`: `efrisFdn` and `efrisVerificationCode` are filled.
- `FAILED`: URA refused it. **`POST …/invoices/{id}/efris/retry`** submits it again; `409` unless FAILED or with
  EFRIS off.

Entering the numbers by hand (`PATCH …/invoices/{id}`) marks it `SUBMITTED`.

## Errors
- `422 CONNECTION_CHECK_FAILED`: form-level, show the reason.
- `400` with `fields` (`provider`, `settings.<key>`, `secret`, `testRecipient`, `email`, `phone`): under the field.
- `409`: retries that do not apply.

## UI work
- **Settings: an "Email and SMS" section,** like the Fineract one. For each channel:
  - a provider select and its fields;
  - a secret field that shows "set" without the value;
  - a "Send test to" field;
  - Save, Test, and "Use the environment's" (behind an AlertDialog confirm);
  - the change history.
- **Merchant page (direct merchants), billing card:** billing contacts, editable.
- **Invoice detail:**
  - the EFRIS status as a badge;
  - `efrisLastError` when FAILED, with a Retry action;
  - the reminders sent for the invoice (`notifications?invoiceId=`).
- **Optionally, a "Messages" page** under Settings or Billing: the notifications grid with status and channel
  filters in the URL, and a Retry action.

## Out of scope / notes
- Real URA EFRIS is not connected yet; SIMULATED is for test environments only.
- The excise duty line is not built.
