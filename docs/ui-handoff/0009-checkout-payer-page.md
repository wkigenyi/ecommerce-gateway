# 0009: Checkout payer page (public, no login)

Backend commit: see `git log` for "checkout sessions" · Gateway restart needed: yes

## Why
A merchant can now set up a payment without a phone number (a **checkout session**) and show its link as a QR
code. The customer scans it, lands on a page of ours showing the shop and the amount, enters their own number
and approves the usual PIN prompt. This brief is that page. It is the UI's first public route: no login, opened
mostly on phones, by people who have never seen the console.

Requested by a merchant integration in `docs/merchant-requests/0001-checkout-sessions.md`. The merchant-facing
contract is in `docs/merchant-integration.md` under "Checkout sessions".

## API changes

Both endpoints are **new** and **public**: no UI client token, no `X-UI-User`, no role. The token in the path is
the credential. They are not under `/api/ui`.

Call them from the UI server (a server component and a server action or route handler), like every other
gateway call, not from the browser: the gateway sends no CORS headers.

**Pass the payer's address on.** The gateway limits these endpoints per client address. Send the browser's
address as `X-Forwarded-For` on every call. Without it every payer shares the UI server's allowance, and one
busy shop locks everyone out.

### `GET /api/public/checkout/{token}`

What the page shows, and polls while a payment waits for approval.

```json
{
  "merchantName": "Inventree Shop",
  "amount": 15000,
  "currency": "UGX",
  "description": "Order SO-0042",
  "status": "OPEN",
  "environment": "TEST",
  "expiresAt": "2026-11-23T10:15:00Z",
  "attemptsRemaining": 4,
  "attempt": { "status": "FAILED", "provider": "MTN", "msisdn": "256772***456",
               "failureReason": "Customer declined the payment" }
}
```

- `status`:
  - `OPEN`: show the number form. With an `attempt`, the last try failed or timed out: say so above the form.
  - `PENDING`: a prompt is on the payer's phone. Show the waiting state and poll.
  - `PAID`: done. Final.
  - `EXPIRED`: nobody paid in time. No form.
  - `CANCELLED`: the shop closed it. No form.
- `environment` is `TEST` or `LIVE`. `TEST` means no money moves.
- `description` is omitted when the merchant gave none.
- `attemptsRemaining` is how many more payments this link will start. `0` with `OPEN` means the tries are used
  up: no form, "ask the shop for a new code".
- `attempt` is the latest payment (the successful one once `PAID`), omitted before the first try.
  - `attempt.status` is `PENDING`, `SUCCESSFUL`, `FAILED` or `EXPIRED` (the payer never answered the prompt).
  - `attempt.provider` is `MTN` or `AIRTEL`.
  - `attempt.msisdn` is already masked. Show it as is.
  - `attempt.failureReason` is omitted unless the attempt `FAILED`. It comes from the network; show it as is.
- `PAID` can follow `EXPIRED` or `CANCELLED` (the payer approved late). Keep showing whatever the latest GET
  says.

### `POST /api/public/checkout/{token}/pay`

Body `{"msisdn": "0772123456", "provider": "MTN"}`. `provider` is optional (`MTN` or `AIRTEL`); the gateway
detects it from the number. Returns `200` with the same body as the GET, normally `status: PENDING`.

A `200` can already carry a failed attempt (`status: OPEN`, `attempt.status: FAILED`), for example when the
network does not know the number. Treat the response like a GET result.

## Errors

Problem details with a `code`, as everywhere. `detail` is written for the payer and safe to show.

| HTTP | `code` | Where | When |
|---|---|---|---|
| 400 | `INVALID_MSISDN` | under the number field | Not a Uganda mobile number. |
| 400 | `PROVIDER_NOT_DETECTED` | under the number field | Prefix is not MTN or Airtel. Offer the network picker. |
| 400 | `VALIDATION_FAILED` | under the number field (`fields.msisdn`) | Empty number. |
| 404 | `NOT_FOUND` | whole page | Unknown link. Show "This payment link doesn't exist". |
| 409 | `CHECKOUT_PAYMENT_PENDING` | page level | A prompt is already waiting. Refetch and show the waiting state. |
| 409 | `CHECKOUT_ALREADY_PAID` | page level | Refetch and show the paid state. |
| 410 | `CHECKOUT_CLOSED` | page level | Expired or cancelled. Refetch and show the closed state. |
| 429 | `CHECKOUT_ATTEMPTS_EXCEEDED` | page level | The link's tries are used up. |
| 429 | `RATE_LIMITED` | page level | Too many requests from this address. `Retry-After` (seconds) says how long to wait. On a poll, just skip that tick. |
| 503 | `CHECKOUT_UNAVAILABLE` | form level | The shop can't take the payment right now (or not from that network). Show `detail`; the form stays. |

The gateway never tells the payer why a shop can't be paid. Don't add reasons.

## UI work

- **Route:** `app/pay/[token]/page.tsx`, outside `(console)`: no sidebar, no breadcrumb, no session. The gateway
  builds links as `CHECKOUT_PUBLIC_BASE_URL` + `/<token>`, and that defaults to `http://localhost:3000/pay`, so
  the path must be `/pay/<token>` unless the gateway's setting changes with it.
- **`proxy.ts`:** let `/pay/...` through without a session. It is the only public route besides `/login`.
- **`lib/checkout.ts`:** the two calls. `lib/gateway.ts` sends the UI client token; these calls must not send it
  and must send `X-Forwarded-For`. A `404` is a normal answer (`notFound()`), not a gateway failure.
- **Never log or store the token** beyond the URL, and add `<meta name="robots" content="noindex">` and
  `Referrer-Policy: no-referrer` for the route: the link is a credential.
- **States:**
  - Header on every state: merchant name, amount (large, `UGX 15,000`), description.
  - **Test banner** when `environment` is `TEST`: "Test payment. No money will move."
  - **Open:** one number field (`inputMode="tel"`, autofocus), the detected network shown as the payer types
    (MTN `076` `077` `078`, Airtel `070` `074` `075`; a picker only when the prefix is neither), and a "Pay"
    button. Under it, "You'll get a prompt on your phone to enter your PIN". After a failed attempt, the reason
    above the form and "Try again, or use another number", with the tries left when `attemptsRemaining` is 2 or
    less.
  - **Waiting (`PENDING`):** "Check your phone", the masked number and the network, a spinner. Poll the GET
    every 2 seconds for the first minute, then every 5. No form. Stop polling when the tab is hidden and fetch
    once when it comes back.
  - **Paid:** a clear success state with the amount and the merchant name: "Paid. You can go back to the
    cashier." Stop polling.
  - **Closed (`EXPIRED`, `CANCELLED`, or `OPEN` with no tries left):** "This payment link has expired" /
    "was closed by the shop" / "has no tries left", and "Ask the shop for a new code". Poll slowly (every 10
    seconds) for a few minutes in case a late `PAID` arrives, then stop.
  - **Not found:** a plain page, no merchant details.
- **Double submits:** disable the button while the POST is in flight. A second POST gets
  `CHECKOUT_PAYMENT_PENDING`, which is the waiting state, not an error.
- **Phones first:** one column, large touch targets, readable at 360px, works in the in-app browsers that QR
  scanners open. Light and dark. No console components that assume a signed-in user.
- **Copy:** the payer is the shop's customer, not ours. No "gateway", "session", "merchant" or "attempt" on the
  page.

## Out of scope / notes
- Nothing in the console changes. Payments started from a link are ordinary payments and already show in the
  payments grid; they carry a `checkoutSessionId` on the merchant API only. A sessions list in the portal, and
  the session on the payment detail page, can come later (the gateway has no `/api/ui` endpoints for them yet).
- The till draws the QR code from the link. The page does not show one.
- No amount entry, no partial payments, no card or bank options.
- Until this page ships, the link in a session's `url` leads nowhere. Merchants can exercise the flow with curl
  against the two endpoints above (see "Trying it without the page" in `docs/merchant-integration.md`).
