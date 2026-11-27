# 0021: Flutterwave: live card payments, refunds sent to Flutterwave, chargeback answers

Backend commit: see `git log` for "Flutterwave adapter" · Gateway restart needed: yes (done)

## Why
The gateway now talks to Flutterwave (its hosted checkout, v3 Standard) for card payments. A gateway with
Flutterwave's LIVE keys takes **LIVE** card payments. The payer is sent to Flutterwave's page instead of the mock's,
and nothing else changes for the payer page. Refunds are now **sent to Flutterwave** by default instead of only
recorded. Settlements and chargebacks are imported every night. Disputes that came from Flutterwave can be
**accepted or declined** from the console.

Locally and in tests the mock still serves TEST card payments, so nothing changes there. Without Flutterwave's
LIVE keys, LIVE card payments are still refused with `CARD_PAYMENTS_TEST_ONLY`, as before.

## API changes

### Payer page, changed
`redirectUrl` may be Flutterwave's page (`https://checkout.flutterwave.com/...`) instead of the mock's. Send the
payer there the same way: a full-page redirect, not an iframe. Flutterwave returns them to the payer page with
its own `status`, `tx_ref` and `transaction_id` added to the query string. Ignore those parameters: the payer page
keeps reading the session's status from the gateway, as now.

### Refunds, changed
**`POST /api/ui/admin/payments/{id}/refunds`** gains `sendToProcessor` (optional, default `true`):

- `true`: Flutterwave makes the refund first. Its refund id becomes `processorReference`.
  - Flutterwave refused it: `422 PROVIDER_REJECTED` with its message, and nothing is recorded.
  - Flutterwave did not answer: `503 PROVIDER_UNAVAILABLE`. Check the Flutterwave dashboard before trying again.
  - The processor cannot refund through the gateway: `409`. Record it with `false` instead.
- `false`: records a refund already made on the Flutterwave dashboard, as before.

Simulated (mock) payments are only recorded, whatever the flag.

### Disputes, new action
**`POST /api/ui/admin/disputes/{id}/respond`** with `{"accept": true | false, "comment": "…"}`:

- `accept: true` concedes the chargeback at Flutterwave, and the dispute becomes `ACCEPTED`.
- `accept: false` contests it. Send the evidence on the Flutterwave dashboard. The dispute stays `OPEN` until
  Flutterwave decides; the nightly import then resolves it `WON` or `LOST`.
- Only for disputes that came from Flutterwave (`processorReference` starting `FLW-CB-`). Others get `409`.
- `409` without Flutterwave on the gateway, or when the dispute is not OPEN.

Disputes and settlements created by the nightly import show `openedBy` / `recordedBy` = `flutterwave-sync`.

## Errors
- `422 PROVIDER_REJECTED`, `503 PROVIDER_UNAVAILABLE`: form-level, show the message.
- `409 CONFLICT`: form-level, as listed above.

## UI work
- Payer page: nothing, beyond making sure an external `redirectUrl` is followed with a full redirect.
- "Record refund" sheet: a "Refund through Flutterwave" switch, on by default. Off means "already refunded on the
  dashboard".
- Dispute detail: "Accept" and "Contest" actions for OPEN disputes from Flutterwave, each behind an AlertDialog
  confirm with a comment field. Show `respondBy` prominently.

## Out of scope / notes
- Evidence upload for a contested chargeback is done on Flutterwave's dashboard.
- Merchants still get no webhook for refunds or disputes.
