# 0002: Card payments on checkout sessions (mock processor first)

From: inventree-ui (merchant `inventree-shop`) · Date: 2026-11-23 · Status: requested
Builds on: `0001-checkout-sessions.md`

As with 0001, this is a proposal. Follow the gateway's conventions where they point somewhere better, and
say what changed under "What we need back".

## Why

Our till and web checkout take card numbers in our own form today, simulated. That can't go live: a merchant
must never see a card number. Cards have to be entered on a card processor's own page.

Checkout sessions already put the payer on a page of the gateway's. We are asking for that page to offer
**card** next to mobile money: the payer chooses card, is sent to the processor's hosted page, pays there
(with 3-D Secure), and comes back. The session turns `PAID` the same way, so our QR flow at the till and our
web checkout get cards with almost no change on our side.

No processor contract exists yet. This brief is the part that needs none: cards as a new kind of provider,
behind a **mock card processor**, shaped so a real one drops in later. The first real one is expected to be
Flutterwave's hosted checkout (Flutterwave Standard). Research on it and the alternatives is in
`D:\projects\inventree-ui\reports\Uganda card processor comparison.md` (notes under
`D:\projects\inventree-ui\research_notes\Uganda card processor comparison\`). Read the Flutterwave notes
before fixing the adapter interface, but do not build the Flutterwave adapter.

## What a card processor looks like, compared with MTN and Airtel

The existing `PaymentProvider` is request-to-pay: the gateway pushes a prompt to a number. A card processor
is the other way round:

1. The gateway asks the processor for a hosted payment page for an amount and reference, and gets a URL.
2. The payer is redirected there, enters the card and passes 3-D Secure. The gateway never sees the card.
3. The processor redirects the payer back to a return URL, and separately notifies the gateway (a webhook).
4. Neither the redirect nor the webhook is trusted by itself: the gateway confirms by asking the processor
   for the payment's status by reference, as it already does for mobile money.

So this probably wants its own adapter interface beside `PaymentProvider` rather than bending that one:
create a hosted payment, check status by reference, verify and parse a notification. Refunds will be added
to it later.

## Proposed changes

### Payments

- A payment has a **method**: `MOBILE_MONEY` (everything today) or `CARD`.
- A card payment has no `msisdn`. Once the processor reports them it has `card.brand` and `card.last4`
  (for example `{"brand": "VISA", "last4": "4242"}`), and nothing else about the card. No card number,
  expiry or CVC is ever accepted, stored or logged by the gateway.
- `provider` names the processor (the mock now, `FLUTTERWAVE` later).
- Statuses, webhooks, lookups, idempotency and late results work as for any payment. The payment body, and
  so webhook `data`, gains `method` and `card`.
- Card payments are started **only from a checkout session**. `POST /api/v1/payments` stays mobile money
  only, since a card needs a page for the payer.
- A card payment the payer abandons on the hosted page becomes `EXPIRED` after a timeout (we suggest 30
  minutes), with the usual late-result checking.

### Checkout sessions (merchant API)

- `POST /api/v1/checkout-sessions` takes an optional `paymentMethods`, for example `["MOBILE_MONEY", "CARD"]`.
  Omitted means every method the merchant has enabled. Asking for a method the merchant doesn't have is
  refused.
- The session body lists the `paymentMethods` it offers. Its `payment` carries `method` and `card` as above,
  so our till can print "Visa •••• 4242" on the receipt.
- Everything else about sessions is unchanged: one pending payment at a time, the attempts cap, cancel,
  expiry, `PAID` after a late success.

### Public payer API

- `GET /api/public/checkout/{token}` adds `paymentMethods`, so the page knows whether to offer card.
- `POST /api/public/checkout/{token}/pay` with `{"method": "CARD"}` starts a card payment and returns the
  usual body plus a `redirectUrl`: the processor's hosted page. `{"method": "MOBILE_MONEY", "msisdn": …}`
  is today's behaviour, and a body with no `method` should keep working as mobile money.
- The processor returns the payer to the session's own page (`<public base URL>/<token>`), which shows the
  result by polling the GET, as it does for mobile money. `attempt` for a card shows `method` and, once
  known, brand and last four digits instead of a masked number.
- While a card payment is `PENDING`, the GET should give the `redirectUrl` again so a payer who closed the
  tab can go back to the hosted page.

### Per merchant

- Cards are **off by default** and enabled per merchant by an admin. Both account modes should be modelled:
  `DIRECT` merchants will bring their own processor credentials, `AGGREGATOR` merchants use the gateway's.
- Card amount limits are separate settings from mobile money limits. Currency stays UGX only for now.

### The mock card processor

For the `dev` profile and tests, and for TEST keys, like the mock mobile money provider:

- It serves its own stand-in for the hosted page (a minimal page from the gateway itself is fine: it is a
  simulator, not product UI) where the tester picks the outcome: approve, decline, insufficient funds, fail
  3-D Secure, or walk away. No card number fields.
- The same outcomes can be driven without a browser (an endpoint the tests and curl can call), so we can
  develop the till against it.
- It behaves like a real processor in the ways that matter: it redirects back to the return URL, sends its
  notification separately and possibly late or twice, and answers status checks by reference.
- It is never available in production, as the mock provider isn't today.

## Not in this brief, and one consequence

- The Flutterwave adapter, or any real processor.
- Refunds and chargebacks.
- The books for card money: per-method fee rates, the processor settling days later rather than at once,
  chargeback reversals, and a payout holdback for aggregator merchants. Until that work is done, **card
  payments must not be possible with LIVE keys**. Please enforce that in code rather than by convention,
  and say how card payments on TEST keys are kept out of real bookings.
- Card-present payments (terminals at the till).
- Saved cards and recurring payments.

## UI work to hand over

Please write the `docs/ui-handoff` briefs this needs rather than building pages:

- the payer page: choosing between mobile money and card, the redirect out and the return, a card attempt's
  states, and the wording when only one method is offered (this adds to brief 0009);
- the admin console: enabling cards for a merchant and its card limits, and showing a payment's method and
  card brand and last four digits in payment lists and detail.

## What we need back

- The final request and response shapes, with real examples, and the new error codes, added to
  `docs/merchant-integration.md`.
- Everything that differs from this proposal, and why.
- The card adapter interface you settled on, and what a Flutterwave Standard adapter would have to supply.
- How to drive each mock outcome with curl.
- Configuration added, and whether the gateway needs a restart.
- Which UI briefs were written.
