# 0014: Checkout payer page: "Back to the shop"

Backend commit: see `git log` for "returnUrl" · Gateway restart needed: yes

Adds to briefs 0009 and 0010. Everything there still holds.

## Why
A shop's online checkout sends the customer to our payer page to pay. Until now the customer ended on "Paid"
with no way back to the shop. A shop can now give each checkout link a `returnUrl`, and the payer page offers
it as a way back.

Requested in `docs/merchant-requests/0002-card-payments-on-checkout-reply.md` (the "no way back to the shop"
gap). The merchant-facing contract is in `docs/merchant-integration.md` under "Create a session".

## API changes

### `GET /api/public/checkout/{token}` — changed
(and every other public checkout endpoint that answers with this body: `pay`, `abandon`)

One new optional field, `returnUrl`: the shop's page, an absolute `http`/`https` URL. It is **absent** when the
shop gave none, which is every till QR code: show nothing new then.

```json
{
  "merchantName": "Inventree Shop",
  "amount": 15000,
  "status": "PAID",
  "paymentMethods": ["CARD"],
  "returnUrl": "https://shop.example/orders/SO-0042",
  "attempt": { "status": "SUCCESSFUL", "method": "CARD", "card": {"brand": "VISA", "last4": "4242"} }
}
```

The gateway has checked it is an `http(s)` URL with a host and no credentials, so it can never be
`javascript:` or `data:`. Still render it only as an `href` (never into HTML or script), and check the scheme
again on the UI server before using it: a broken URL is simply not shown.

### Admin and portal session views
`returnUrl` is also on the merchant's session (`GET /api/v1/checkout-sessions/{id}`). If the admin console or
portal shows a checkout session's details, add it as a plain row; no other change.

## Errors
None new on the public side. The merchant API refuses a bad one with `400 VALIDATION_FAILED`,
`fields.returnUrl`; the UI never creates sessions, so nothing to handle.

## UI work
`returnUrl` present only. Link text: "Back to {merchantName}".

- **Paid:** a primary button "Back to {merchantName}" under the success message, replacing "You can go back to
  the cashier". Then **go there by itself after 5 seconds**, with a visible "Taking you back to
  {merchantName}…" line and the button still there to go at once. This is the usual end of an online
  checkout: the shop's page shows the order as paid. Don't auto-redirect in any other state.
- **Closed (`EXPIRED`, `CANCELLED`, no tries left):** a secondary button "Back to {merchantName}" next to "Ask
  the shop for a new code" (online, the customer gets a new link from the shop's page). No auto-redirect.
  Keep the slow polling from 0009: if a late `PAID` arrives, switch to the Paid state above, auto-redirect
  included.
- **Open (choosing a method, or after a failed attempt):** a quiet text link "Back to {merchantName}" at the
  foot of the page, for a customer who changed their mind. It does not cancel anything; just a link.
- **Waiting (`PENDING`, phone prompt or card):** no link. Leaving now gets the customer a half-finished
  payment and a shop page that says "not paid". 0010's "Continue to card payment" and "Pay another way" stay as
  they are.
- Same tab (`target` not set): the customer came from the shop's tab and goes back to it.
- `lib/` code for the public payer API: add `returnUrl?: string` to the checkout response type.

## Out of scope / notes
- The gateway adds nothing to the URL (no session id or status in the query). The shop puts its own order
  reference in it, and must check the session's status with its API key before showing an order as paid:
  arriving at `returnUrl` proves nothing.
- The card processor still returns the payer to our payer page (unchanged from 0010), never to `returnUrl`
  directly, so the page always shows the result first.
