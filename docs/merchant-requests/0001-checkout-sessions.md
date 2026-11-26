# 0001: Checkout sessions (pay by scanning a QR code)

From: inventree-ui (merchant `inventree-shop`) · Date: 2026-11-23 · Status: requested

Briefs in this folder run the other way from `docs/ui-handoff`: a merchant integration asks the gateway for
a feature and proposes a contract. The proposal is a starting point. Where the gateway's conventions point
somewhere better, follow them and say what changed under "What we need back".

## Why

At the till, the cashier types the customer's phone number to start a mobile money payment. We want the
customer to do that themselves: the till shows a QR code, the customer scans it with their phone camera,
lands on a page showing the shop and the amount, enters their own number and approves the usual PIN prompt.

Today that isn't possible because `POST /api/v1/payments` needs the `msisdn` up front, and the gateway has
nothing a payer can open. We are asking for a **checkout session**: a payment the merchant sets up without a
number, with a public link the payer finishes it from.

This is still request-to-pay. Nothing new is needed from MTN or Airtel.

## The flow we want

1. The till creates a checkout session for an order (amount, reference, description) with its API key.
2. The gateway answers with a public `url`. The till shows it as a QR code.
3. The payer opens the URL (no login), sees the merchant's name and the amount, and enters their number.
4. The gateway starts an ordinary payment to that number. The payer approves it on their phone.
5. The till polls the session with its API key until it is paid, and prints the receipt.
6. If the payment fails or expires, the payer can try again from the same page (another number, say) until
   the session expires or the merchant cancels it.

## Proposed merchant API (API key, as `/api/v1/payments`)

### `POST /api/v1/checkout-sessions`, new

Headers: `Authorization: Bearer <key>` and `Idempotency-Key`, with the same replay rules as payments.

| Field | Type | Required | |
|---|---|---|---|
| `amount` | integer | yes | Whole UGX, same limits as a payment. Checked now, so a session that could never be paid is refused. |
| `merchantReference` | string | yes | Our order reference. Unique among the account's checkout sessions. |
| `description` | string | no | Up to 160 characters. Shown to the payer on the page. |
| `currency` | string | no | `UGX`. |
| `expiresInSeconds` | integer | no | How long the payer may start attempts. Default 900, between 60 and 86400. |
| `callbackUrl` | string | no | Passed on to the payments the session starts. |

Response `201`:

```json
{
  "id": "01a2…",
  "status": "OPEN",
  "amount": 15000,
  "currency": "UGX",
  "merchantReference": "SO-0042-QR1",
  "description": "Order SO-0042",
  "url": "https://pay.example.com/pay/3kTq9…",
  "environment": "TEST",
  "expiresAt": "2026-11-23T10:15:00Z",
  "createdAt": "2026-11-23T10:00:00Z",
  "payment": null
}
```

- `url` is built from a configured public base URL plus an unguessable token (at least 128 bits of randomness,
  not the session id). Keep it short: it goes in a QR code.
- `payment` is the session's latest payment, in the usual payment shape, or null before the first attempt.

Session statuses:

| Status | Meaning |
|---|---|
| `OPEN` | Waiting for the payer to enter a number, or the last attempt failed and they may try again. |
| `PENDING` | A payment is waiting for the payer's approval. |
| `PAID` | A payment succeeded. Final. |
| `EXPIRED` | Nobody paid in time. No new attempts. |
| `CANCELLED` | The merchant closed it. No new attempts. |

A payment started before the session expired or was cancelled still finishes. If it succeeds late (including
the gateway's 48-hour late results after a payment `EXPIRED`), the session becomes `PAID`. We handle a late
`PAID` after `EXPIRED` or `CANCELLED` the way we handle a late `SUCCESSFUL` payment today.

### `GET /api/v1/checkout-sessions/{id}` and `GET /api/v1/checkout-sessions?merchantReference=…`, new

Same body as the create response. This is what the till polls (every 3 seconds for the first minute, then
every 10), so it should be as cheap as a payment lookup.

### `POST /api/v1/checkout-sessions/{id}/cancel`, new

The cashier took cash instead. Returns the session. Idempotent; cancelling a `PAID` session is refused.

### Payments started by a session

They are ordinary payments: same fees, bookings, statuses, webhooks and lookups. We'd like:

- a `checkoutSessionId` on the payment body (and so on webhook `data`), null for payments made directly;
- a predictable `merchantReference` for each attempt, for example the session's reference plus `-1`, `-2`…

## Proposed public payer API (no login, the token is the credential)

### `GET /api/public/checkout/{token}`

What the payer page shows. Only what the payer needs:

```json
{
  "merchantName": "Inventree Shop",
  "amount": 15000,
  "currency": "UGX",
  "description": "Order SO-0042",
  "status": "OPEN",
  "environment": "TEST",
  "expiresAt": "2026-11-23T10:15:00Z",
  "attempt": { "status": "FAILED", "provider": "MTN", "msisdn": "25677•••456", "failureReason": "The payer declined." }
}
```

- `attempt` is the latest payment, with the number masked, or null. The page polls this while `PENDING`.
- No merchant reference, ids, API details or full phone numbers.
- `environment: TEST` lets the page say plainly that no money will move.

### `POST /api/public/checkout/{token}/pay`

Body `{"msisdn": "0772123456", "provider": "MTN"}` (`provider` optional, detected as today). Starts the
payment and returns the same body as the GET.

Refusals, as problem details with a `code`:

| HTTP | `code` | When |
|---|---|---|
| 400 | `INVALID_MSISDN`, `PROVIDER_NOT_DETECTED` | As for payments. Belongs under the number field. |
| 404 | `NOT_FOUND` | Unknown token. |
| 409 | `CHECKOUT_PAYMENT_PENDING` | An attempt is still waiting for approval. |
| 409 | `CHECKOUT_ALREADY_PAID` | |
| 410 | `CHECKOUT_CLOSED` | Expired or cancelled. |
| 429 | `RATE_LIMITED` or `CHECKOUT_ATTEMPTS_EXCEEDED` | See below. |

Merchant-side refusals (`MERCHANT_SUSPENDED`, `BILLING_BLOCKED`, `PROVIDER_UNAVAILABLE`…) should reach the
payer as a plain "this shop can't take mobile money right now", not the merchant's private details.

### Abuse limits

This endpoint sends a PIN prompt to any number typed into it, by anyone holding the link. Please limit it:

- a cap on attempts per session (we suggest 5);
- a rate limit per client address on the public endpoints, separate from the merchant's API allowance;
- one pending payment per session at a time.

## The payer page

The page behind `url` is the gateway's, so every merchant gets it. This repo holds backend code only, so we
expect the page to be built in `mobile-money-ui` from a `docs/ui-handoff` brief, as a public route with no
login. It needs: merchant name and amount, a number field with network detection, a waiting state that polls,
a clear result, try-again after a failure, a closed state, and a test-mode banner. It will mostly be opened
on phones.

## Testing

TEST keys make TEST sessions. The mock provider's last-digit rules apply to the number the payer enters, so
we can drive every outcome from the page.

## Out of scope

- QR codes scanned inside the MoMo or Airtel apps (merchant-presented EMVCo QR). A separate conversation.
- Rendering the QR image. The till draws it from `url`.
- Partial payments or a payer-chosen amount. A session collects exactly its `amount`, once.
- A session-level webhook. Payment webhooks with `checkoutSessionId` are enough.

## What we need back

- The final request and response shapes and error codes, added to `docs/merchant-integration.md`.
- Anything that differs from this proposal, and why.
- The config we must set locally (the public base URL) and whether the gateway needs a restart.
- Whether the payer page exists yet, or which UI brief it is waiting on.
