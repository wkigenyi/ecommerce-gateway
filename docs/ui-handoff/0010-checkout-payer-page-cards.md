# 0010: Checkout payer page: paying by card

Backend commit: see `git log` for "card payments" · Gateway restart needed: yes

Adds to brief `0009-checkout-payer-page.md`. Everything in 0009 still holds unless this brief says otherwise;
if the page from 0009 is not built yet, build both together.

## Why
A checkout link can now offer **card** next to mobile money. The payer chooses card on our page, is sent to the
card processor's own page to enter the card and pass 3-D Secure, and comes back to our page, which shows the
result. Our page never has a card field: no card number, expiry date or security code is ever typed into,
sent through or shown by the UI or the gateway.

Only a mock card processor exists so far, and only TEST links offer card. Its page is served by the gateway
(a plain simulator page with buttons for each outcome), so the whole flow can be built and clicked through now.

Requested by a merchant integration in `docs/merchant-requests/0002-card-payments-on-checkout.md`. The
merchant-facing contract is in `docs/merchant-integration.md` under "Paying by card" and "Testing card
payments".

## API changes

All three endpoints are public, as in 0009: no UI client token, no `X-UI-User`, called from the UI server, with
the payer's address passed on in `X-Forwarded-For`.

### `GET /api/public/checkout/{token}` — changed

Three additions to the body in 0009: `paymentMethods`, `redirectUrl`, and `method` and `card` on `attempt`.

Open, both methods offered, nothing tried yet:

```json
{
  "merchantName": "Inventree Shop",
  "amount": 15000,
  "currency": "UGX",
  "description": "Order SO-0042",
  "status": "OPEN",
  "environment": "TEST",
  "paymentMethods": ["MOBILE_MONEY", "CARD"],
  "expiresAt": "2026-11-23T11:53:05.239935Z",
  "attemptsRemaining": 5
}
```

A card payment waiting for the payer on the processor's page:

```json
{
  "merchantName": "Inventree Shop",
  "amount": 15000,
  "currency": "UGX",
  "description": "Order SO-0042",
  "status": "PENDING",
  "environment": "TEST",
  "paymentMethods": ["MOBILE_MONEY", "CARD"],
  "expiresAt": "2026-11-23T11:53:05.239935Z",
  "attemptsRemaining": 4,
  "redirectUrl": "http://localhost:8080/mock/cards/pay/i0StdY2XaxC8cipm9dSDXg",
  "attempt": { "status": "PENDING", "method": "CARD" }
}
```

Paid by card:

```json
{
  "merchantName": "Inventree Shop",
  "amount": 15000,
  "currency": "UGX",
  "description": "Order SO-0042",
  "status": "PAID",
  "environment": "TEST",
  "paymentMethods": ["MOBILE_MONEY", "CARD"],
  "expiresAt": "2026-11-23T11:53:05.239935Z",
  "attemptsRemaining": 0,
  "attempt": { "status": "SUCCESSFUL", "method": "CARD", "card": { "brand": "VISA", "last4": "4242" } }
}
```

A declined card (the payer may try again, by either method):

```json
{
  "merchantName": "Inventree Shop",
  "amount": 15000,
  "currency": "UGX",
  "status": "OPEN",
  "environment": "TEST",
  "paymentMethods": ["MOBILE_MONEY", "CARD"],
  "expiresAt": "2026-11-23T11:53:39.418377Z",
  "attemptsRemaining": 4,
  "attempt": { "status": "FAILED", "method": "CARD", "card": { "brand": "VISA", "last4": "4242" },
               "failureReason": "The card was declined" }
}
```

- `paymentMethods` is always present: `["MOBILE_MONEY"]`, `["CARD"]` or `["MOBILE_MONEY", "CARD"]`, in that
  order. It is fixed for the life of the link.
- `redirectUrl` is the card processor's page for the waiting card payment. It is present only while
  `status` is `PENDING` and the attempt is a card one; otherwise it is omitted. It is an absolute URL on
  another origin (the gateway's own address for the mock, the processor's later). Treat it as opaque.
- `attempt.method` is always present: `MOBILE_MONEY` or `CARD`.
- For a **card** attempt, `attempt.provider` and `attempt.msisdn` are omitted. `attempt.card` (`brand`,
  `last4`) appears once the processor has reported the card, which can be on a failed attempt too, and is
  omitted until then (a pending or abandoned attempt has none). `brand` is upper case (`VISA`, `MASTERCARD`).
- For a **mobile money** attempt nothing changed: `provider` and masked `msisdn` as in 0009, and no `card`.
- `attempt.failureReason` for a card comes from the processor in words meant for the payer ("The card was
  declined", "The card has insufficient funds", "3-D Secure authentication failed", "The card payment could not
  be started", "The card was charged a different amount than was asked for"). Show it as is.
- **Polling now matters more.** While a card payment waits and the payer is on our page, each GET (at most one
  in ten seconds) makes the gateway ask the processor for the result. So the page must poll in the card
  waiting state too; it is how a payment is found when the processor's notification is late.

### `POST /api/public/checkout/{token}/pay` — changed

Body, one of:

- `{"method": "CARD"}`: start a card payment. Nothing else is sent. Never add card fields.
- `{"method": "MOBILE_MONEY", "msisdn": "0772123456", "provider": "MTN"}`: as in 0009 (`provider` optional).
- `{"msisdn": "0772123456"}`: no `method` still means mobile money, so the page from 0009 keeps working.

Returns `200` with the GET's body. For a card that is normally `status: PENDING` with a `redirectUrl`: send
the browser there. A `200` can also carry an attempt that already failed (`status: OPEN`,
`attempt.status: FAILED`, no `redirectUrl`) when the processor could not start the payment: stay on the page
and show the failure, as for mobile money.

### `POST /api/public/checkout/{token}/abandon` — new

No body. The payer gives up a card payment that is still waiting, so that they can pay another way. Returns
`200` with the GET's body:

- normally `status: OPEN` with `attempt.status: EXPIRED`, and the payer can choose again;
- `status: PAID` if it turns out they did pay;
- unchanged if no payment was waiting (safe to repeat).

It counts against the same per-address allowance as starting a payment (10 a minute).

The processor's page is not taken back by this. A payer who gives up and then pays there after all still turns
the link `PAID`; keep showing what the GET says.

## Errors

In addition to the table in 0009:

| HTTP | `code` | Where | When |
|---|---|---|---|
| 400 | `CHECKOUT_METHOD_NOT_OFFERED` | page level | `pay` asked for a method that is not in `paymentMethods`. Should not happen if the page only shows what is offered; refetch. |
| 400 | `VALIDATION_FAILED` | under the number field (`fields.msisdn`) | Mobile money chosen with an empty number. Unchanged from 0009. |
| 409 | `CHECKOUT_PAYMENT_PENDING` | page level | On `pay`: a payment is already waiting, by either method. Refetch and show that waiting state. On `abandon`: the waiting payment is a phone prompt, which cannot be given up. `detail` says which in the payer's words. |
| 503 | `CHECKOUT_UNAVAILABLE` | form level | On a card: "This shop can't take card payments right now." Show `detail`; the choice stays, so the payer can use mobile money. |

`CHECKOUT_ALREADY_PAID`, `CHECKOUT_CLOSED`, `CHECKOUT_ATTEMPTS_EXCEEDED`, `RATE_LIMITED` and `NOT_FOUND` apply to
a card exactly as in 0009.

## UI work

- **`lib/checkout.ts`:** `paymentMethods`, `redirectUrl`, `attempt.method` and `attempt.card` on the type; `pay`
  takes a method; add `abandon`. Same rules as in 0009 (no UI client token, `X-Forwarded-For`, never log the
  token). Never log `redirectUrl` either.
- **Choosing a method (`OPEN`):**
  - Both offered: two clear choices, "Mobile money" and "Card", mobile money first. Mobile money opens the
    number form from 0009. Card is a single button, "Pay by card", with one line under it: "You'll enter your
    card on our payment partner's secure page."
  - Only `MOBILE_MONEY`: the page from 0009 exactly, with no chooser and no mention of cards.
  - Only `CARD`: no chooser and no number field. The amount, then "Pay by card" and the same line.
  - After a failed or expired attempt: the reason above the choices, then the same choices. "Try again, or pay
    another way" when both are offered. For a card attempt name the card when there is one: "Visa •••• 4242
    was declined" style, built from `attempt.card` (brand in title case) and `attempt.failureReason`. An
    `EXPIRED` card attempt reads "The card payment wasn't completed".
- **The redirect out:** on a `pay` answer with `redirectUrl`, navigate the browser to it at once (a full
  navigation, same tab; not an iframe, not a popup, not a `fetch`). Disable the button while the POST is in
  flight. Do not append anything to the URL.
- **The return:** the processor sends the browser back to this same route, `/pay/<token>`, possibly with query
  parameters of its own (the mock adds `?status=successful|failed|cancelled&tx_ref=…`; a real processor adds
  others). **Ignore them entirely**: they are not proof of anything and must not decide what is shown. Render
  from the GET as on any load, and strip the query from the address bar (`router.replace`) so a reload or a
  shared screenshot does not carry it.
- **Card waiting state (`PENDING` with `attempt.method` `CARD`):** this is what the payer sees on their return
  until the result is in, and what they see if they come back to the link without finishing.
  - "Waiting for your card payment", a spinner, and polling as in 0009 (every 2 seconds for the first minute,
    then every 5; pause while the tab is hidden, fetch once when it returns). Most returns resolve on the
    first or second poll.
  - "Continue to card payment": a link to `redirectUrl`, for the payer who closed the processor's tab or came
    back with the browser's back button.
  - "Pay another way" (only when the link also offers mobile money): calls `abandon`, then renders the answer.
    Confirm first with an AlertDialog: "Stop this card payment? If you already paid on the card page, don't
    pay again."
  - Do **not** auto-redirect to `redirectUrl` when the page loads in this state: the payer has usually just
    come back from there.
- **Mobile money waiting state:** as in 0009. It has no "Pay another way": a prompt on a phone cannot be
  given up (`abandon` answers `409`).
- **Paid:** as in 0009. When `attempt.method` is `CARD` and `attempt.card` is present, add "Paid with Visa ••••
  4242" under the amount.
- **Closed (`EXPIRED`, `CANCELLED`, no tries left):** as in 0009. There is never a `redirectUrl` here, and no
  way to pay.
- **Test banner:** unchanged. Every link that offers card is a TEST link for now, so the banner always shows
  on them. The mock processor's page has its own "simulator" banner; nothing to do there.
- **Copy:** still no "gateway", "session", "merchant" or "attempt", and now no "processor" or "redirect"
  either: "our payment partner's secure page", "card page".
- **Never** add a card number, expiry or CVC input to this route or anywhere in the UI, even as a mock or
  behind a flag.

## Out of scope / notes
- The processor's page itself. The mock's is served by the gateway at `/mock/cards/pay/{id}` on the gateway's
  own address (`PUBLIC_BASE_URL`, `http://localhost:8080` in dev): the browser goes straight to the gateway for
  that one page, so on a phone that address must be reachable too. It is a simulator, not product UI; do not
  restyle or proxy it.
- LIVE links never include `CARD` until the accounting for card money exists. The page needs no special case:
  it shows what `paymentMethods` says.
- Saved cards, card-present payments and refunds are not part of this.
- How to drive each outcome without a browser is in `docs/merchant-integration.md`, "Testing card payments":
  `curl -X POST "<redirectUrl>" -d outcome=APPROVE` (or `DECLINE`, `INSUFFICIENT_FUNDS`, `FAIL_3DS`, `ABANDON`).
- The admin console's side of cards (enabling them for a merchant, showing the method and card on payments) is
  brief `0011-cards-in-admin-console.md`.
