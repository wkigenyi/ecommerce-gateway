# Mobile Money Gateway

Payment gateway that lets merchants request payments from MTN MoMo and Airtel Money wallets (Uganda)
through a single API, and notifies them of the outcome via signed webhooks and a status API.

Java 25 · Spring Boot 4.2 · PostgreSQL · Flyway

**Integrating as a merchant?** Read the [merchant integration guide](docs/merchant-integration.md). This README
is for people running the gateway.

**Installing it on a VM?** Follow [deploy/README.md](deploy/README.md).

## Local development

```bash
docker compose up -d postgres          # Postgres on localhost:5433
./gradlew bootRun --args='--spring.profiles.active=dev'
```

Or, on Windows, `powershell -ExecutionPolicy Bypass -File scripts/dev-restart.ps1`: starts Postgres, stops a
running gateway, starts it in the background (log in `build/dev-server.log`) and waits until it is healthy.

Backend changes that need web UI work are handed over as briefs in [docs/ui-handoff](docs/ui-handoff/README.md).

The `dev` profile enables the mock provider and creates an admin user `admin` / `admin123`.

- Web UI: run `mobile-money-ui` (`pnpm dev`) against this gateway, open http://localhost:3100 and sign in as
  `admin` / `admin123`

### Local ports

Fixed so they don't collide with other projects on the same machine (3000 is left free on purpose):

| Port | What |
|---|---|
| 3100 | Web UI (`mobile-money-ui` dev server) |
| 8080 | Gateway |
| 8081 | Webhook sink |
| 8090 | Fineract (compose profile `fineract`) |
| 5433 | Gateway Postgres |
| 5434 | Fineract Postgres |
- Health: http://localhost:8080/actuator/health
- API docs: http://localhost:8080/swagger-ui
- Webhook sink (echoes requests, see `docker compose logs -f webhook-sink`): http://localhost:8081

Run tests (needs Docker for Testcontainers): `./gradlew test`, or faster with several test
processes, `./gradlew test -PtestForks=4`

## Onboarding a merchant (admin API, HTTP Basic)

```bash
# 1. Create merchant -> returns webhookSecret and its first key, a TEST key (testKey.key), ONCE
#    Without "code" the gateway makes a free one from the name (GET .../code-suggestion?name=, .../code-check?code=)
curl -u admin:admin123 -H 'Content-Type: application/json' \
  -d '{"code":"demo-shop","name":"Demo Shop","contactEmail":"owner@demo.example","contactPhone":"0772123456",
       "accountMode":"AGGREGATOR","webhookUrl":"http://localhost:8081/"}' \
  http://localhost:8080/api/admin/merchants

# 2. Merchant verifies its key
curl -H 'Authorization: Bearer mk_test_...' http://localhost:8080/api/v1/me

# 3. When it is ready for real payments: approve it, then issue a LIVE key -> returns key ONCE (mk_live_...)
curl -u admin:admin123 -X POST http://localhost:8080/api/admin/merchants/{merchantId}/go-live
curl -u admin:admin123 -H 'Content-Type: application/json' -d '{"environment":"LIVE"}' \
  http://localhost:8080/api/admin/merchants/{merchantId}/api-keys
```

A new merchant is in **test mode**: LIVE keys are refused (`422 LIVE_NOT_APPROVED`) until an admin approves it. The
merchant is told by email and SMS when its account opens, when it is approved, and whenever a key is created or
revoked. Each message says TEST or LIVE and holds only the key's prefix, never the key. Without a provider under
Settings the messages are kept as `SKIPPED`.

DIRECT-mode merchants register their own provider credentials (stored AES-GCM encrypted, never returned):

```bash
curl -u admin:admin123 -X PUT -H 'Content-Type: application/json' \
  -d '{"values":{"subscriptionKey":"...","apiUser":"...","apiKey":"..."}}' \
  http://localhost:8080/api/admin/merchants/{merchantId}/credentials/MTN
# Airtel: {"values":{"clientId":"...","clientSecret":"...","callbackHashKey":"(optional)"}}
```

Other admin endpoints: `GET/PATCH /api/admin/merchants/{id}`, `POST /api/admin/merchants/{id}/webhook-secret`
(rotate), `DELETE /api/admin/merchants/{id}/api-keys/{keyId}` (revoke), `POST/GET/PATCH /api/admin/users`.

## Requesting a payment (merchant API)

```bash
curl -H 'Authorization: Bearer mk_test_...' -H 'Idempotency-Key: order-1001-attempt-1' \
  -H 'Content-Type: application/json' \
  -d '{"amount":15000,"msisdn":"0772123456","merchantReference":"order-1001","description":"Order 1001"}' \
  http://localhost:8080/api/v1/payments
# -> 202 {"id":"...","status":"PENDING",...}

curl -H 'Authorization: Bearer mk_test_...' http://localhost:8080/api/v1/payments/{id}
curl -H 'Authorization: Bearer mk_test_...' 'http://localhost:8080/api/v1/payments?merchantReference=order-1001'
```

- `amount` is whole UGX (default limits 500 to 5,000,000; a merchant `maxAmount` can lower the maximum).
- `provider` (`MTN` / `AIRTEL`) is optional; it is detected from the number prefix.
- Retrying with the same `Idempotency-Key` and body returns the original payment (`Idempotent-Replayed: true`).
  The same key with a different body is `409 IDEMPOTENCY_CONFLICT`; a reused `merchantReference` is
  `409 DUPLICATE_REFERENCE`.
- Statuses: `PENDING` → `SUCCESSFUL` | `FAILED` | `EXPIRED`. `EXPIRED` means the gateway stopped waiting; if the
  provider later reports a final result, that result replaces it.

### Test numbers (TEST keys, mock provider)

When the mock provider is enabled, TEST-key payments are simulated. The last digit of the number decides
the outcome (after `MOCK_COMPLETION_DELAY`, default 3s):

| Last digit | Outcome |
|---|---|
| 1 | Customer declines → `FAILED` |
| 2 | Customer never responds → `EXPIRED` after the pending timeout |
| 3 | Rejected at initiation (unknown account) → `FAILED` immediately |
| 4 | Initiation times out but payment succeeds, no callback → resolved by a status check |
| 5 | Insufficient funds → `FAILED` |
| other | Customer approves → `SUCCESSFUL` |

### Card payments (Flutterwave, and a mock card processor for TEST)

A checkout session can offer **card** next to mobile money. The payer is sent to a card processor's hosted page;
the gateway never accepts, stores or logs a card number, expiry or security code, only the brand and last four
digits the processor reports. Processors sit behind the `CardProcessor` adapter interface: Flutterwave
(`provider/card/flutterwave`, below) and a **mock card processor** for TEST payments (`provider/card/mock`).

- **Flutterwave** (`provider/card/flutterwave`): its hosted checkout (v3 Standard) on the platform's own account,
  `FLUTTERWAVE_ENABLED=true` with `FLUTTERWAVE_TEST_SECRET_KEY` / `FLUTTERWAVE_TEST_WEBHOOK_HASH` for TEST payments
  (when the mock is off, or with `FLUTTERWAVE_FOR_TEST_PAYMENTS=true`, which leaves only mobile money simulated) and `FLUTTERWAVE_LIVE_SECRET_KEY` / `FLUTTERWAVE_LIVE_WEBHOOK_HASH` for LIVE ones, plus
  `FLUTTERWAVE_CUSTOMER_EMAIL` (Flutterwave requires one; the payer page does not ask). Without LIVE keys, LIVE
  card payments are refused (`CARD_PAYMENTS_TEST_ONLY`). On the Flutterwave dashboard: the webhook URL is
  `PUBLIC_BASE_URL/callbacks/cards/flutterwave` with the secret hash above, the merchant (not the customer) bears
  the fee, and "Disable preferred payment methods" is off (else `payment_options: card` is ignored).
  - The page is created with our reference as `tx_ref`, card only, lasting as long as the payment waits. The
    status is read by `tx_ref` (`verify_by_reference`); a declined card stays PENDING (the payer may try another)
    and the payment expires if nobody pays. Webhooks (`charge.completed`, `verif-hash`) are only a reason to check.
  - Refunds go to Flutterwave by default (`sendToProcessor`, its refund id kept as the reference). Accepted is not
    paid (3 to 15 days): each is `IN_PROGRESS` and checked (`GET /v3/refunds/{id}`; after 10 minutes, hourly for a day,
    then every 6 hours) until `PAID` or `FAILED`. A failed one is put back into the merchant's card account
    (`CARD_REFUND_REVERSAL`, key `rfr-…`), can be refunded again, and is listed in the reconciliation report, as is one
    not paid after 15 days. **Card refunds do not work in Flutterwave's Test mode.** Partial refunds must be allowed on
    the dashboard first (Settings, Business preference, Security).
  - Every night (02:30 Kampala, `FLUTTERWAVE_SETTLEMENT_SYNC`) the live account's settlements of the last 7 days
    are recorded and its chargebacks of the last 60 days opened or resolved; `POST /api/admin/disputes/{id}/respond`
    accepts or declines one at Flutterwave.
- The books for card money (docs/accounting-design.md, section 10):
  - Card money is always aggregated, whatever the merchant's mode: every card payment is `AGGREGATOR`, uses the
    platform's processor account, and turning cards on queues the merchant's `MERCHANT_CARD` account (and
    `MERCHANT_SETTLEMENT` if it has none).
  - A card payment gets its card fee when it succeeds (the merchant's card plan:
    `/api/admin/merchants/{id}/fee-plan/card`, default `CARD_FEE_BPS` 550 = 5.5%). A LIVE one is booked with its
    day on the card account (key `<yyyymmdd>-CW<seq>-<merchant>`, payment type "Flutterwave card").
  - Each day, once the day before is closed, the posting job releases what the card account holds beyond the
    holdback (the last `CARD_HOLDBACK_DAYS` days, default 2) and the reserve (`CARD_RESERVE_BPS`, 10%, of the last
    `CARD_RESERVE_DAYS`, 120) to the settlement account, where it is paid out as usual. An overdrawn card account is
    covered from the settlement account instead. Each is a withdrawal and then a deposit, two bookings
    (`rl-…` / `rl-…-in`, `cv-…`): Fineract does not roll back a withdrawal in a batch.
  - `GET /api/admin/merchants/{id}/card-money` (and `/api/ui/portal/card-money`): held, holdback, reserve, what
    the next release would move, and the latest releases. `GET/PUT/DELETE /api/admin/merchants/{id}/card-terms`:
    the merchant's own holdback and reserve.
  - Refunds and chargebacks are recorded by admins (no Flutterwave API yet), never more than the payment:
    `POST /api/admin/payments/{id}/refunds`, `POST /api/admin/payments/{id}/disputes` (the amount and the
    chargeback fee, default `CARD_CHARGEBACK_FEE` 0, leave the card account at once), then
    `POST /api/admin/disputes/{id}/resolve` (`WON` puts the amount back). What an overdrawn card account still
    owes after the daily cover can be written off: `POST /api/admin/merchants/{id}/card-write-offs`, approved by
    another admin (`POST /api/admin/card-write-offs/{id}/approve`), booked as a deposit with payment type "Card
    write-off" (Dr 5900, Cr 1310). Only LIVE payments are booked.
  - Flutterwave's settlements to our bank are recorded from its settlement report with
    `POST /api/admin/card-settlements` (the payments it paid, each by its `tx_ref` = `payments.provider_ref`,
    with Flutterwave's fee; what it held back; the net). Each becomes one GL journal entry (Dr 1200 net, Dr 5120
    fees, Cr 1120), sent by the posting job (`GET /api/admin/journal-postings`, retry a DEAD one with
    `POST .../{id}/retry`) and checked daily. The reconciliation report's `cards` section lists what does not
    match.
- **Enable cards for a merchant** (off by default):
  `PATCH /api/admin/merchants/{id} {"cardsEnabled": true}`. `{"cardMaxAmount": 200000}` sets the merchant's
  own card limit, separate from `maxAmount` (`0` clears it). The platform's card limits are `CARD_MIN_AMOUNT`
  and `CARD_MAX_AMOUNT`.
- **The mock card processor** is on whenever the mock provider is (`MOCK_PROVIDER_ENABLED`). Its stand-in for a
  hosted payment page is served by the gateway at `PUBLIC_BASE_URL/mock/cards/pay/{id}`: buttons for approve,
  decline, insufficient funds, failed 3-D Secure and walking away, and no card fields. Each button posts
  `outcome=…` to the page's address, and so can curl; see "Testing card payments" in
  [docs/merchant-integration.md](docs/merchant-integration.md). Its notification follows
  `MOCK_COMPLETION_DELAY` later, through the same handling as `POST /callbacks/cards/mock`, which checks the
  shared secret in `X-Mock-Card-Secret` (`MOCK_CARD_NOTIFICATION_SECRET`) and then re-reads the payment's
  status from the processor. To pay from a phone, `PUBLIC_BASE_URL` must be an address the phone can reach.
- A card payment waits `CARD_PENDING_TIMEOUT` (30m) for the payer before it is `EXPIRED`; mobile money keeps
  `PAYMENT_PENDING_TIMEOUT`.

## Webhooks (results pushed to merchants)

When a payment reaches `SUCCESSFUL`, `FAILED` or `EXPIRED`, the gateway POSTs to the payment's `callbackUrl`
(if given) or the merchant's `webhookUrl`:

```http
POST /your/webhook HTTP/1.1
Content-Type: application/json
X-Webhook-Id: 01a1fdd0-70a2-7d8b-b6ae-52f27362f1a0
X-Webhook-Event: payment.succeeded
X-Signature: t=1795260854,v1=5f2c...e9

{"id":"01a1fdd0-...","type":"payment.succeeded","createdAt":"...","environment":"TEST",
 "data":{ ...same as GET /api/v1/payments/{id}... }}
```

Event types: `payment.succeeded`, `payment.failed`, `payment.expired`, `webhook.test`. A payment that
expired and later completes at the provider sends a second event (`payment.succeeded` / `payment.failed`).

**Verify every webhook** before trusting it:

1. Split `X-Signature` into `t` and `v1`.
2. Compute `HMAC-SHA256(webhookSecret, t + "." + rawRequestBody)` as lowercase hex.
3. Compare to `v1` in constant time, and reject if `t` is more than 5 minutes from now.
4. De-duplicate on `X-Webhook-Id`: delivery is at-least-once.

```java
// Java reference (the gateway's own implementation: WebhookSigner.verify)
boolean ok = WebhookSigner.verify(signatureHeader, webhookSecret, rawBody, Instant.now().getEpochSecond(), 300);
```

Respond with any `2xx` within 10 seconds. Anything else (or a timeout) is retried after 1m, 5m, 30m, 2h, 6h
and 12h; after that the delivery is `DEAD`.

- Send yourself a test event: `POST /api/v1/webhooks/test` (merchant API key).
- Admin: `GET /api/admin/webhooks?status=DEAD|PENDING|DELIVERED|SKIPPED&merchantId=&paymentId=`,
  `GET /api/admin/webhooks/{id}`, `POST /api/admin/webhooks/{id}/replay`.
- Per merchant: `GET /api/admin/merchants/{id}/webhooks/check` (does its URL work, and how many events of the last 7
  days were missed), `POST .../webhooks/test`, `POST .../webhooks/resend-missed`.
- Merchants choose the address, so internal ones are refused, checked again at each connection, and LIVE events need
  https. `WEBHOOK_ALLOW_LOCAL_URLS=true` lifts both; it is on in the `dev` profile only.

## MTN MoMo

LIVE-key payments go to the MTN Collections API, and so do TEST-key payments when the mock is disabled or
`MTN_FOR_TEST_PAYMENTS=true`.
Aggregator merchants use the platform credentials (`MTN_*`). DIRECT merchants use their own, set with
`PUT /api/admin/merchants/{id}/credentials/MTN`.

### Sandbox setup (momodeveloper.mtn.com)

1. Subscribe to the **Collections** product and copy its primary key.
2. Expose the gateway publicly (`cloudflared tunnel --url http://localhost:8080` or ngrok) and set
   `PUBLIC_BASE_URL` to that URL. MTN only calls back to the host registered for the API user.
3. Create a sandbox API user and key (admin API, sandbox only):
   ```bash
   curl -u admin:admin123 -H 'Content-Type: application/json' \
     -d '{"subscriptionKey":"<collections primary key>"}' \
     http://localhost:8080/api/admin/dev/mtn/sandbox-user
   # -> {"apiUser":"...","apiKey":"...","providerCallbackHost":"<host of PUBLIC_BASE_URL>"}
   ```
4. Set `MTN_ENABLED=true`, `MTN_SUBSCRIPTION_KEY`, `MTN_API_USER` and `MTN_API_KEY`, then restart. To send
   TEST-key payments to the sandbox while Airtel stays simulated, also set `MTN_FOR_TEST_PAYMENTS=true`. The gateway
   then starts only with the sandbox's address, target environment and keys, and refuses LIVE MTN payments, which
   would look paid without any money moving. A DIRECT merchant needs its own sandbox keys. With the mock off
   (`MOCK_PROVIDER_ENABLED=false`), all TEST payments go to the networks.

The sandbox only accepts `EUR` (`MTN_CURRENCY=EUR`): amounts are sent unchanged with that currency. In production
set `MTN_TARGET_ENVIRONMENT=mtnuganda`, `MTN_CURRENCY=UGX` and the production base URL.

### How results are confirmed

- MTN calls `POST|PUT /callbacks/mtn`. The callback body is never trusted: the gateway uses its `externalId`
  only to find the payment, then calls `GET /collection/v1_0/requesttopay/{ref}` itself.
- A timeout or 5xx on request-to-pay leaves the payment `PENDING` (it is never retried, to avoid a double
  charge); a status check resolves it. A 4xx, or credentials MTN rejects, fails the payment immediately.
- Failure reasons are mapped to readable text (for example `NOT_ENOUGH_FUNDS` becomes "Insufficient balance");
  the raw MTN status, such as `FAILED/NOT_ENOUGH_FUNDS`, is kept on the payment.
- The description is sent to MTN as letters, digits and spaces only, because MTN's firewall refuses requests with some
  punctuation. The payment itself keeps the original text.

## Airtel Money

Works like MTN: LIVE-key payments (and TEST-key ones with the mock disabled or `AIRTEL_FOR_TEST_PAYMENTS=true`) to Airtel numbers go to the
Airtel Money collections API. Aggregator merchants use `AIRTEL_*`; DIRECT merchants set their own with
`PUT /api/admin/merchants/{id}/credentials/AIRTEL`.

### UAT setup (developers.airtel.africa)

1. Create an application with the **Collection** product and copy its client id and secret.
2. In the application settings, set the callback URL to `<PUBLIC_BASE_URL>/callbacks/airtel`. Airtel takes the
   callback URL from the portal, not from each request.
3. Optional: enable callback authentication and set its key as `AIRTEL_CALLBACK_HASH_KEY` (or as
   `callbackHashKey` for DIRECT merchants). Callbacks without a valid `hash` are then refused with 401.
4. Set `AIRTEL_ENABLED=true`, `AIRTEL_CLIENT_ID` and `AIRTEL_CLIENT_SECRET`, then restart. To send TEST-key payments
   to UAT while MTN stays simulated, also set `AIRTEL_FOR_TEST_PAYMENTS=true`; the same rules apply as for MTN.

### Behaviour

- Numbers are sent without the country code (`752123456`); our transaction id is the payment's provider
  reference without hyphens.
- Airtel reports most errors as HTTP 200 with `status.success=false`. Definite refusals (wrong PIN, insufficient
  balance, declined, limits) fail the payment immediately; ambiguous codes, 5xx and timeouts leave it `PENDING`.
- Enquiry statuses: `TS` → `SUCCESSFUL`, `TF` → `FAILED`, `TIP`/`TA` → still pending (re-checked later).
- As with MTN, a callback only triggers a status enquiry; its content is never trusted.

## Reconciliation and expiry

A job runs every `RECONCILIATION_INTERVAL` (60s), on one instance at a time (ShedLock). It finds payments
without a final result and asks the provider for their status, so lost callbacks and uncertain initiations still
resolve:

- **Timing:** the first check is `PAYMENT_RECHECK_AFTER` (2m) after creation. Later checks back off
  (2m, 4m, 8m, …, at most 30m).
- **Expiry:** a payment still pending after `PAYMENT_PENDING_TIMEOUT` (15m) becomes `EXPIRED`, and the merchant
  gets `payment.expired`.
- **Late results:** `EXPIRED` payments are re-checked for `RECONCILIATION_LATE_RESULT_WINDOW` (48h). A late
  success or failure replaces the expiry and sends a second webhook.

Admin:

- `POST /api/admin/reconciliation/run`: run a pass now.
- `POST /api/admin/payments/{id}/recheck`: re-query one payment.
- `GET /api/admin/reconciliation/report?date=YYYY-MM-DD` (UTC day, default today): totals by provider,
  environment and status, plus issue lists:
  - `overduePending`: past the timeout but unresolved, so the job is not keeping up.
  - `lateResults`: expired payments that later got a final result.
  - `missingAccountingEntries`: successful LIVE payments that should be booked (aggregator, or direct with a fee)
    but have no accounting entry.
  - `statements`: MTN and Airtel statement lines that are not our payments (or another amount), LIVE payments
    missing from a statement of their day, and each wallet's balance. Statements are imported with
    `POST /api/admin/provider-statements` (JSON) or `POST /api/admin/provider-statements/csv` (the provider's
    export, layout under `gateway.statements`), each booked as one journal entry (fees, transfers out, suspense).
    `PAYOUT_REQUIRE_STATEMENT=true` pays mobile money out only once a statement shows it.
  - `accounting` (with Fineract enabled): `check`, the stored gateway ↔ Fineract check for that day (every
    POSTED booking found in Fineract by its key with the same amount and its totals equal to its payments; every
    open account's Fineract balance equal to what the gateway posted), and, live whatever the day,
    `stuckBookings` (DEAD, or PENDING over 2 hours) and `openDays` (a day over but never booked).
- `POST /api/admin/reconciliation/accounting-check?date=` runs that check now (default: yesterday,
  Africa/Kampala; it also runs daily at 01:00 Kampala) and replaces the day's result.
  - `successfulWithoutProviderTransactionId`

  Yesterday's report is logged every day at 00:15 UTC, as a warning when it has issues.

## Balances and statements

Apache Fineract is the books (docs/accounting-design.md). Each successful **LIVE** payment is recorded as an
accounting entry in the same transaction as its status change, with its fee, and booked in Fineract once its day
is over (one booking per merchant account, provider and day). TEST payments are never booked, except on a
test installation:

**`BOOK_TEST_PAYMENTS=true`** (test installations only; the `dev` profile's default) books TEST and simulated payments like LIVE ones, so
balances, statements, invoices and their blocking, card money, refunds, payouts, reconciliation and Fineract can all
be tried before go-live. TEST payments made before it was turned on are entered at the next start, except card
payments already refunded or disputed. The gateway refuses to start with it while a provider that moves real money
is configured (MTN outside the sandbox, Airtel outside `openapiuat`, a live Flutterwave key). Turning it off does not
take test money out of the balances: **go live with a new gateway database and new books**.

A balance is the last balance read from the merchant's Fineract account (`booked`, as of `asOf`; read after every
booking and every 10 minutes) plus the payments not in that figure yet (`pending`). Aggregator merchants have a
settlement account (what we owe them: gross less fees); direct merchants a billing account (fees; negative = owed
to us).

- Merchant: `GET /api/v1/balance` →
  `{"accountMode":"AGGREGATOR","balances":[{"currency":"UGX","credits":…,"debits":…,"balance":…,"booked":…,"pending":…,"asOf":…}]}`.
  Settlement only. `credits` / `debits`: gross collected and fees, all time. `balance` is net of fees.
- UI: `GET /api/ui/admin/merchants/{id}/balances`, `GET /api/ui/portal/balances` (every account),
  `GET .../statement?product=&from=&to=&page=&size=` (one line per payment, with totals), and for admins
  `GET /api/ui/admin/merchants/{id}/fineract-transactions?product=&page=&size=` (the account as Fineract has
  it, read on demand, each line with the booking that made it).
- Bookings, for admins (also under `/api/ui/admin`): `GET /api/admin/bookings/{key}` (what one stands for),
  `GET .../{key}/payments` and `.../payments.csv` (the payments behind it), and `GET /api/admin/bookings?q=` to find one by
  its key (the external id in Fineract) or a Fineract transaction id.

## Billing (direct merchants)

Direct merchants pay platform fees (fee plans, `gateway.billing.direct`), charged to their Fineract billing
account with every successful LIVE payment.

- **Invoices:** on the 1st at 02:00 Kampala, each merchant with fees in the month before gets one invoice
  (`INV-YYYYMM-NNNN`) for that month's fees and VAT, fixed from its accounting entries. The statement for the
  period is the detail. It is due after `INVOICE_DUE_DAYS` (14), with `INVOICE_GRACE_DAYS` (7) of grace.
  `state`: `OPEN`, `OVERDUE` (in grace), `BLOCKING` (past grace) or `PAID`.
- **Payments:** an admin records what the merchant paid (`BANK_TRANSFER`, `MTN_COLLECTION` or
  `AIRTEL_COLLECTION`, with the reference). Each payment is booked in Fineract as a deposit to the billing account.
  The invoice is `PAID` once payments cover it; paying more leaves credit on the account.
- **Blocking:** new LIVE payments are refused with `402 BILLING_BLOCKED` while an invoice is unpaid past its grace
  days, or the fees owed are over the merchant's credit limit (`BILLING_CREDIT_LIMIT`, UGX 500,000; per merchant,
  0 = prepaid). Replays, status checks, callbacks, webhooks, TEST payments and the portal keep working. The block
  is re-checked every 5 minutes and right after an invoice payment, and lifts by itself.
- Admin (also under `/api/ui/admin`): `GET /api/admin/invoices?merchantId=&state=&page=&size=`,
  `GET /api/admin/invoices/{id}` (with its payments), `POST .../{id}/payments
  {"amount","channel","reference","paidOn"}`, `PATCH .../{id} {"efrisFdn","efrisVerificationCode"}`,
  `POST /api/admin/invoices/issue?month=YYYY-MM` (a month's missing invoices, now), and
  `GET` / `PUT /api/admin/merchants/{id}/billing {"creditLimit"}` (null = default).
- Portal: `GET /api/ui/portal/billing` (blocked or not, owed, credit left, unpaid invoices),
  `GET /api/ui/portal/invoices`, `GET /api/ui/portal/invoices/{id}`.
- **The invoice as a document:** one A4 page (PDF), made by the gateway: `GET .../invoices/{id}/pdf` (admin and
  portal; `?download=true` saves it). This month so far, marked DRAFT and stored nowhere:
  `GET /api/admin/merchants/{id}/invoice-draft/pdf`, `GET /api/ui/portal/invoice-draft/pdf` (without `/pdf`: as JSON).
  Our name, address, TIN and how to pay are set with `PUT /api/admin/billing-issuer` (changes are kept:
  `GET .../billing-issuer/changes`), the merchant's legal name, address and TIN with
  `PUT /api/admin/merchants/{id}/billing-details`. When issued, an invoice is emailed with its PDF and keeps both
  sides' details as they are then. **While ours are incomplete nothing is emailed**: set them, then
  `POST .../invoices/{id}/send`. `POST .../invoices/{id}/details/refresh` corrects the details on an unpaid invoice.
- **Reminders** by email and SMS to the merchant's billing contacts
  (`GET` / `PUT /api/admin/merchants/{id}/billing-contacts {"email","phone"}`), at 08:00 Kampala, each stage once:
  `REMINDER_DAYS_BEFORE` (3) days before the due date, on it, the day after, on the last day of grace, and when
  new payments stop. `POST /api/admin/invoices/reminders/run` queues today's now.
- **Email and SMS** go through providers chosen under Settings: `GET /api/admin/messaging`,
  `PUT /api/admin/messaging/{EMAIL|SMS} {"provider","settings","secret","testRecipient"}` (saved only after the test
  message went through; `422 CONNECTION_CHECK_FAILED` otherwise), `POST .../{channel}/test {"recipient"}`,
  `DELETE .../{channel}` (back to the environment's: `EMAIL_PROVIDER` NONE/SMTP with `SMTP_*`, `SMS_PROVIDER`
  NONE/AFRICAS_TALKING with `AFRICASTALKING_*`), `GET .../messaging/changes`. Secrets are stored encrypted and
  never shown. Sent messages: `GET /api/admin/notifications?status=&merchantId=&invoiceId=`, and
  `POST .../notifications/{id}/retry`. With a channel's provider NONE, messages are kept as SKIPPED.
- **EFRIS:** `EFRIS_MODE` OFF (the default: numbers entered by hand with `PATCH .../invoices/{id}`) or SIMULATED
  (made-up numbers, never for production). An issued invoice is then submitted by itself, its `efrisStatus`
  PENDING, SUBMITTED or FAILED (`POST .../invoices/{id}/efris/retry`). The client for URA's real EFRIS is not built:
  it needs URA's system-to-system specification, a registered device and keys.
- Not yet: the excise duty line (waits for the tax answer, Q4).

## Payouts (aggregator merchants)

What we owe an aggregator merchant is paid out in settlement batches, recorded by hand: the gateway does not
send the money itself yet.

- **Payout details** (admins only; every change is kept with who made it): `BANK` (bank, branch, account name and
  number) or `MTN_WALLET` (an MTN number), a schedule (`DAILY`, `WEEKLY`, `MONTHLY`; default `PAYOUT_SCHEDULE`)
  and a minimum (default `PAYOUT_MINIMUM`, UGX 50,000).
- **Available** is only what is in the books: the Fineract settlement balance as last read, less payouts not in it
  yet and less payouts already in an open batch. Today's payments wait until their day is booked.
- **Batches:**
  - An admin proposes one (`DRAFT`): every merchant that is due by its schedule, has at least its minimum and has
    payout details; or just the merchants named. While DRAFT, lines can be lowered or removed.
  - Another admin approves it (`APPROVED`; `PAYOUT_SECOND_APPROVER`, on by default). The money is sent outside the
    gateway (the CSV export is for the bank), then each line is recorded `PAID` with the bank or wallet
    reference or `FAILED`.
  - A paid line books a withdrawal from the merchant's settlement account in Fineract (payment type bank transfer
    or MTN disbursement), through the booking job and the daily check. A failed line gives the money back.
  - The batch is `COMPLETED` when no line is pending. It can be `CANCELLED` while nothing in it is paid.
  - A merchant is in at most one open payout, so the same money is never put up twice.
- Admin (also under `/api/ui/admin`):
  - `GET` / `PUT /api/admin/merchants/{id}/payout-settings`.
  - `GET /api/admin/payouts/candidates`: who would be paid, and why not.
  - `GET` / `POST /api/admin/settlement-batches` (`{"merchantIds": [...]}` optional) and
    `GET .../settlement-batches/{id}`, `GET .../{id}/export.csv`.
  - `PATCH` / `DELETE .../{id}/lines/{lineId}` (`{"amount"}`, DRAFT only), and `POST .../{id}/approve`,
    `POST .../{id}/cancel`.
  - `POST .../{id}/lines/{lineId}/paid {"reference","paidOn"}`, `POST .../{id}/lines/{lineId}/failed {"reason"}`.
  - MTN wallet lines are sent by the gateway when `MTN_DISBURSEMENT_ENABLED=true` (with
    `MTN_DISBURSEMENT_SUBSCRIPTION_KEY`, `MTN_DISBURSEMENT_API_USER`, `MTN_DISBURSEMENT_API_KEY`; MTN's address,
    environment and currency are the Collections ones): queued at approval, sent with a reference fixed then,
    checked until MTN answers (a lost answer is never sent blindly again), and recorded paid or failed. Payout fees
    per method (`PAYOUT_FEE_BANK`, `PAYOUT_FEE_MTN`, `PAYOUT_FEE_AIRTEL`, 0) are deducted from what is sent. Airtel
    wallets (`AIRTEL_WALLET`) are paid by hand for now.
- Portal: `GET /api/ui/portal/payouts`: the merchant's payout details (masked), available, schedule and minimum,
  and its payouts.

## Web UI

The admin console and merchant portal are a separate Next.js app, `mobile-money-ui`. This gateway serves no
pages: it only exposes the APIs below. Admins create a merchant's portal login on the merchant's page in the
web UI, or with `POST /api/admin/users {"username":"…","password":"…","role":"MERCHANT","merchantId":"…"}`.

- Customer phone numbers always reach the UI masked (`256772***456`). Search with the full number to find them.
- New API keys and signing secrets appear once, in the response that created them; they are never stored in
  plaintext.
- Date filters and "today" totals use `DASHBOARD_ZONE` (default `Africa/Kampala`). The reconciliation report
  uses UTC days.

## Web UI API (mobile-money-ui)

The new web UI (a separate Next.js app) talks to the gateway from its own server, never from the browser,
under `/api/ui/**`. Each request carries `Authorization: Bearer $UI_CLIENT_TOKEN`; with no token set the API
is closed. The UI keeps its own session cookie, so these endpoints are stateless.

- `POST /api/ui/session {"username":"…","password":"…"}` checks a user's password and returns
  `{userId, username, role, merchant: {id, code, name, status} | null}`. Unknown users, wrong passwords,
  disabled and locked accounts all get `401 INVALID_CREDENTIALS`, and failures count towards the login
  lockout. Users of a suspended merchant can still sign in.

Data calls also send `X-UI-User: <userId>` (the id `/api/ui/session` returned). The gateway loads that user
and applies their role: `/api/ui/admin/**` needs an ADMIN, `/api/ui/portal/**` a MERCHANT, and portal data is
always the user's own merchant. An unknown or disabled user gets `401 UI_USER_INVALID`, so disabling a user
also ends their UI session. Anyone holding `UI_CLIENT_TOKEN` can act as any user: keep it on the UI server.

- `GET /api/ui/admin/payments` and `GET /api/ui/portal/payments`: the transactions list.
  Filters `q` (reference, full phone number, payment or provider id), `merchantId` (admin only), `status`,
  `provider`, `environment`, `from` / `to` (inclusive days in `DASHBOARD_ZONE`); `page` (from 0) and `size`
  (default 25, at most 100). Newest first, phone numbers masked. Returns
  `{items, page, size, totalItems, totalPages}`.
- `GET /api/ui/admin/merchants/options`: `[{id, code, name}]` for the merchant filter.
- `GET /api/ui/admin/payments/{id}` and `GET /api/ui/portal/payments/{id}`: one payment with its event log and
  webhook deliveries. The portal response leaves out provider internals and non-status events; another
  merchant's payment is a 404.
- `POST /api/ui/admin/payments/{id}/recheck`: re-queries the provider now; returns
  `{paymentId, previousStatus, status}`.
- `GET /api/ui/admin/webhooks` and `GET /api/ui/portal/webhooks`: deliveries, filtered by `merchantId` (admin
  only), `status` and `paymentId`, paged like payments. `GET /api/ui/{admin,portal}/webhooks/{id}`: one delivery
  with its signed payload. `POST /api/ui/{admin,portal}/webhooks/{id}/replay` queues it again.
- Portal only: `GET` / `PUT /api/ui/portal/webhook-settings` (`{webhookUrl}`; empty stops webhooks),
  `POST .../webhook-settings/test` (queues a `webhook.test` event) and `POST .../webhook-settings/secret`
  (rotates the signing secret and returns it, once).
- The admin merchant and user API (`/api/admin/merchants/**`, `/api/admin/users`) is also
  served under `/api/ui/admin/...` with the same bodies; `GET /api/ui/admin/users?merchantId=` lists one
  merchant's portal users. `GET /api/ui/admin/platform` returns the defaults merchants override
  (`merchantApiPerMinute`, `currency`, `minAmount`, `maxAmount`). The UI token does not open `/api/admin/**`.
- Users are listed admins first, then by username. `PATCH .../users/{id} {"enabled": false}` on your own account
  is refused with `400 VALIDATION_FAILED`, on both the admin API and the UI API.
- `GET /api/ui/admin/reconciliation/report?date=` and `POST /api/ui/admin/reconciliation/run`: the admin
  reconciliation endpoints, for the UI.
- `GET /api/ui/admin/overview`: today so far in `DASHBOARD_ZONE` (totals for every status, merchant count,
  queued and dead webhooks, today's reconciliation issues). `GET /api/ui/portal/overview`: the merchant's last
  7 days (totals, `accounts` balances, dead webhooks).
- Portal only: `GET /api/ui/portal/api-keys`, `POST` (`{"environment": "TEST" | "LIVE"}`, returns
  `{apiKey, key}` with the full key once) and `DELETE /api/ui/portal/api-keys/{id}` (revoke). Always the acting
  user's merchant; another merchant's key is a 404.
- `POST /api/ui/account/password {"currentPassword","newPassword"}`: the acting user's own password (either
  role). 204, or `400 VALIDATION_FAILED` for a wrong current password or a new one under 10 characters.

## Operations

### Rate limits and login protection

- **Merchant API:** `RATE_LIMIT_MERCHANT_API_PER_MINUTE` (600) per merchant, across all its keys. Token
  bucket: bursts up to the limit, then the limit / 60 per second. Override it per merchant in the web UI or
  with `PATCH /api/admin/merchants/{id} {"rateLimitPerMinute": 1200}` (`0` resets to the default). Responses
  carry `RateLimit-Limit` / `RateLimit-Remaining`; refusals are `429 RATE_LIMITED` with `Retry-After`.
- **Provider callbacks:** `RATE_LIMIT_CALLBACKS_PER_MINUTE` (300) per client IP, because each callback makes
  the gateway query the provider.
- **Public payer API** (`/api/public/**`, checkout links): `RATE_LIMIT_PUBLIC_PER_MINUTE` (120) per client IP,
  of which `RATE_LIMIT_PUBLIC_PAY_PER_MINUTE` (10) may start a payment, because each of those sends a PIN
  prompt to a phone. Giving up a card payment (`/abandon`) counts only against the first. A session also
  starts at most `CHECKOUT_MAX_ATTEMPTS` (5) payments, and one phone number gets at most
  `CHECKOUT_PROMPTS_PER_NUMBER` (5) prompts within `CHECKOUT_PROMPTS_WINDOW` (1h) from the links of all merchants
  together, not counting approved ones: `429 CHECKOUT_NUMBER_LIMITED`. This one is counted in the database, so it holds
  for all instances together. Payments that merchants start through their own API are not limited by it. The web UI server calls this API for the payer, must
  pass the payer's address in `X-Forwarded-For`, and must be a trusted proxy (below).
- **Logins:** after `MAX_FAILED_LOGINS` (5) failures within 15 minutes, a username is locked for
  `LOGIN_LOCKOUT_DURATION` (15m), on the admin API and the web UI alike. While it is locked, the correct
  password is refused as well. Re-enabling the user on the Users page lifts the lock.
- Limits and lockouts are kept **in memory, per instance**. With N instances behind a load balancer, a
  merchant can get up to N × its limit. Put an edge limit in the load balancer or WAF too.
- Client IPs come from `X-Forwarded-For` only when the request arrives from a **trusted proxy**
  (`TRUSTED_PROXIES`, a regex matched against the connecting IP; default: loopback and the private ranges
  10/8, 172.16/12 and 192.168/16). From anyone else the header is ignored and the connecting address is used,
  so clients cannot choose their own IP. Set `TRUSTED_PROXIES` to your reverse proxy and the web UI server,
  e.g. `10\.0\.0\.5|10\.0\.0\.6`. If clients can reach the gateway from a private range directly, narrow the
  default, or they can spoof their IP.

### Metrics

Prometheus format at `/actuator/prometheus`, with either admin HTTP Basic or
`Authorization: Bearer $METRICS_SCRAPE_TOKEN`. The scrape token only opens that endpoint. `/actuator/health`
(with `/liveness` and `/readiness`) and `/actuator/info` are public. Everything else under `/actuator` needs
an admin.

```yaml
# prometheus.yml
scrape_configs:
  - job_name: mobile-money-gateway
    metrics_path: /actuator/prometheus
    authorization: { credentials: "<METRICS_SCRAPE_TOKEN>" }
    static_configs: [{ targets: ["gateway:8080"] }]
```

| Metric | Tags | Watch for |
|---|---|---|
| `gateway_payments_requested_total` | provider, environment, simulated | Traffic |
| `gateway_payments_completed_total` | status, provider, environment, late | Falling success ratio per provider |
| `gateway_payments_time_to_final_seconds` | status, provider | Slow approvals (histogram) |
| `gateway_payments_unresolved` | | Growth: callbacks or reconciliation not keeping up |
| `gateway_webhooks_attempts_seconds_count` | outcome (delivered, retry, dead) | Rising `dead` |
| `gateway_webhooks_backlog` | status (PENDING, DEAD) | Growing backlog |
| `gateway_reconciliation_payments_total` | outcome (checked, resolved, expired, error) | `error` |
| `gateway_ratelimit_rejected_total` | limiter (merchant-api, callbacks) | Abuse, or a merchant needing a higher limit |
| `gateway_auth_login_failures_total` | locked | Brute force |
| `http_client_requests_seconds` | client_name, uri, status, outcome | Provider latency and errors |
| `http_server_requests_seconds` | uri, status | API latency and errors |

Labels never contain merchant ids, references or phone numbers.

### Logs

- Every request gets an id: the caller's `X-Request-Id` if it is well-formed, otherwise a generated one. It is
  returned in the response and logged with each line, along with the merchant code on merchant API requests.
- Set `LOG_FORMAT=ecs` (or `logstash`, `gelf`) for one JSON object per line. Do this in production: in
  JSON mode every string (message, MDC, stack trace) also goes through a masker that replaces phone numbers
  (`256772***456`), `mk_…` / `whsec_…` keys, bearer tokens and secret-like fields (`apiKey`, `client_secret`,
  `password`, …).
- The code itself only logs masked numbers (`Msisdn.toString()`) and credentials without their secrets. The
  masker is the safety net for provider error bodies and exception messages. The payment audit trail
  (`payment_events`) also stores masked data only.

### Production checklist

- `ENCRYPTION_KEY` set (`openssl rand -base64 32`), backed up and stable: it decrypts stored secrets.
- `ADMIN_PASSWORD` used for the first start only. Then change the password in the web UI and unset it.
- `PUBLIC_BASE_URL` is the HTTPS address that MTN and Airtel call back. TLS is terminated at the proxy.
- `LOG_FORMAT=ecs`, `METRICS_SCRAPE_TOKEN` set, and alerts on the metrics above.
- Postgres backups. `payment_events` and `webhook_outbox` grow steadily, so plan retention.
- Provider production credentials, `MTN_TARGET_ENVIRONMENT=mtnuganda`, `MTN_CURRENCY=UGX`,
  `MOCK_PROVIDER_ENABLED=false`, `BOOK_TEST_PAYMENTS=false`, on a new gateway database: one that booked TEST
  payments has test money in its balances.

## Configuration

All settings are environment variables; see [.env.example](.env.example). In production you must set
`ENCRYPTION_KEY` (`openssl rand -base64 32`) and keep it stable: it decrypts stored secrets.

Checkout sessions (`POST /api/v1/checkout-sessions`, see [docs/merchant-integration.md](docs/merchant-integration.md))
hand merchants a link to the payer page, which the web UI serves. `CHECKOUT_PUBLIC_BASE_URL` is where that page
lives: a session's link is that plus `/<token>`. The default, `http://localhost:3100/pay`, is the UI's dev
server; to scan a QR code with a phone it must be an address the phone can reach. The page calls
`/api/public/checkout/**`, which takes no credentials and is limited per client address
(`RATE_LIMIT_PUBLIC_PER_MINUTE`, `RATE_LIMIT_PUBLIC_PAY_PER_MINUTE`).

### Settings an admin can change

A few settings can also be changed from the console (Settings), and apply at once without a restart:

| Setting | Environment variable (the default) |
|---|---|
| Mobile money smallest / largest payment | `PAYMENT_MIN_AMOUNT`, `PAYMENT_MAX_AMOUNT` |
| Card smallest / largest payment | `CARD_MIN_AMOUNT`, `CARD_MAX_AMOUNT` |
| Merchant API requests per minute (default per merchant) | `RATE_LIMIT_MERCHANT_API_PER_MINUTE` |
| Checkout link expiry, payments per link | `CHECKOUT_DEFAULT_EXPIRY`, `CHECKOUT_MAX_ATTEMPTS` |
| Checkout prompts per phone number | `CHECKOUT_PROMPTS_PER_NUMBER`, `CHECKOUT_PROMPTS_WINDOW` |
| Card payment timeout, card status check interval | `CARD_PENDING_TIMEOUT`, `CARD_RETURN_CHECK_INTERVAL` |

The environment variable stays the default. An admin's value (`PUT /api/admin/settings/{key}`) overrides it,
and resetting it (`DELETE`) goes back to the environment. Each value has hard bounds, a smallest payment can't
be set above the largest, and every change is kept (`GET /api/admin/settings/changes`: who, when, old and new).
With several gateway instances, the others pick a change up within 30 seconds.

Everything else stays in the environment on purpose, and the console shows it read-only (`GET
/api/admin/settings`, under `environment`): secrets only as set or not set; addresses the gateway connects to,
`TRUSTED_PROXIES` and the database, where a wrong value takes the gateway down with no console left to fix it;
and the checks on admins themselves (second approver on payouts, rate limits on or off, login lock-out). The
list of what may be changed is `PlatformSetting` in the code; nothing else can be stored.

The Fineract connection (address, tenant, user, password, timeouts) can also be changed from the console,
after a test that it reaches the same books: see [docs/fineract.md](docs/fineract.md), "Changing the
connection from the console".
