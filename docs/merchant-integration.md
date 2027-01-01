# Merchant integration guide

This guide is for developers connecting a shop, app or billing system to the gateway to collect payments from
MTN MoMo and Airtel Money wallets in Uganda.

The flow has four steps:

1. Your server asks the gateway to collect an amount from a customer's phone number.
2. The customer gets a prompt on their phone and approves it with their PIN, or declines it.
3. The gateway sends your server a signed **webhook** with the result.
4. If you missed the webhook, you can always **ask for the status** yourself.

Payments are asynchronous: creating one only *starts* it. Never treat a payment as paid until you have seen
`SUCCESSFUL` in a verified webhook or a status lookup.

A [checkout session](#checkout-sessions) can also take **cards**, entered on a card processor's page and never
on yours or the gateway's: see [Paying by card](#paying-by-card).

- [Before you start](#before-you-start)
- [Authentication](#authentication)
- [Request a payment](#request-a-payment)
- [Payment statuses](#payment-statuses)
- [Get a payment's status](#get-a-payments-status)
- [Checkout sessions](#checkout-sessions)
- [Webhooks](#webhooks)
- [Testing](#testing)
- [Errors](#errors)
- [Rate limits](#rate-limits)
- [Going live checklist](#going-live-checklist)

## Before you start

The gateway operator gives you:

| What | Looks like | Notes |
|---|---|---|
| A **TEST API key** | `mk_test_…` | Simulated payments. No real money moves. |
| A **LIVE API key** | `mk_live_…` | Real payments from real wallets. Available once the operator approves your account for live payments. |
| Your **webhook signing secret** | `whsec_…` | Used to verify webhooks. Shown only once. |
| A **merchant portal** login | | View transactions, manage keys and webhooks yourself. |

The base URL is the gateway's address, for example `https://pay.example.com`. All endpoints below are
relative to it. Requests and responses are JSON (`Content-Type: application/json`).

Your account starts in **test mode**, with a TEST key. We tell you by email and SMS when it is approved for live
payments, and whenever one of your keys is created or revoked. Those messages show only the start of the key. We never
send a full key, and never ask you for one.

In the merchant portal you can issue and revoke API keys, set your webhook URL, rotate the signing secret,
send a test webhook, and look up any payment.

> Keep API keys and the signing secret on your server. Never put them in a mobile app, a web page or a public
> repository. If a key leaks, revoke it in the portal and issue a new one.

## Authentication

Send your API key as a bearer token on every request:

```http
Authorization: Bearer mk_test_9fQ2…
```

Check that a key works:

```bash
curl https://pay.example.com/api/v1/me -H "Authorization: Bearer $API_KEY"
```

```json
{"merchantCode": "acme-shop", "environment": "TEST", "accountMode": "AGGREGATOR"}
```

The key decides the environment: payments made with a TEST key are TEST payments, and you only see them
through TEST keys. LIVE works the same way.

### What your account can do

Ask this when you connect, and again every few minutes: limits and ways to pay can change. Then you need not write
currencies or limits into your own code, and never send a payment that would be refused.

```bash
curl https://pay.example.com/api/v1/capabilities -H "Authorization: Bearer $API_KEY"
```

```json
{"merchantCode": "acme-shop", "environment": "TEST", "currencies": ["UGX"],
 "paymentMethods": [
   {"method": "MOBILE_MONEY", "available": true,
    "limits": [{"currency": "UGX", "minAmount": 500, "maxAmount": 5000000}],
    "networks": [{"network": "MTN", "available": true}, {"network": "AIRTEL", "available": true}]},
   {"method": "CARD", "available": false, "unavailableCode": "PAYMENT_METHOD_NOT_ENABLED",
    "unavailableReason": "Card payments are not enabled for this account",
    "limits": [{"currency": "UGX", "minAmount": 500, "maxAmount": 5000000}]}],
 "webhook": {"url": "https://shop.example/webhooks/momo", "state": "WORKING",
             "lastDeliveredAt": "2026-12-29T09:15:02Z"}}
```

- Amounts are whole units of the currency, both ends included. A currency that is not listed is refused with
  `UNSUPPORTED_CURRENCY`.
- `unavailableCode` is the error a payment would get now. With a LIVE key it can be `BILLING_BLOCKED`.
- `CARD` is only for [checkout sessions](#checkout-sessions).
- `webhook.state`: `NOT_SET`, `UNTESTED` (nothing sent to this URL yet), `WORKING` or `FAILING` (the last attempt
  failed; see `lastError`). `problem` says why LIVE events cannot go to the URL.
- Ignore fields and methods you do not know: more may be added.

## Request a payment

`POST /api/v1/payments`

| Header | Required | |
|---|---|---|
| `Authorization: Bearer <key>` | yes | |
| `Idempotency-Key` | yes | 1–128 characters, unique per payment attempt. See [Idempotency](#idempotency). |

| Field | Type | Required | |
|---|---|---|---|
| `amount` | integer | yes | Whole Uganda shillings. Default limits: 500 to 5,000,000 per payment. |
| `msisdn` | string | yes | Customer's number: `0772123456`, `772123456`, `256772123456` or `+256 772 123 456`. |
| `merchantReference` | string | yes | Your order or invoice id, up to 128 characters, **unique** for your account. |
| `description` | string | no | Up to 160 characters. Shown to the customer where the network supports it. |
| `provider` | string | no | `MTN` or `AIRTEL`. Detected from the number's prefix when omitted. |
| `currency` | string | no | `UGX` (the default and the only currency supported). |
| `callbackUrl` | string | no | Send this payment's webhooks here instead of your account's webhook URL. |

```bash
curl https://pay.example.com/api/v1/payments \
  -H "Authorization: Bearer $API_KEY" \
  -H "Idempotency-Key: order-1001-attempt-1" \
  -H "Content-Type: application/json" \
  -d '{"amount": 15000, "msisdn": "0772123456", "merchantReference": "order-1001", "description": "Order 1001"}'
```

Response `202 Accepted`:

```json
{
  "id": "01a1fd8b-6c2e-7a51-9d1f-3f0c2b7f9e10",
  "status": "PENDING",
  "amount": 15000,
  "currency": "UGX",
  "method": "MOBILE_MONEY",
  "msisdn": "256772123456",
  "provider": "MTN",
  "merchantReference": "order-1001",
  "description": "Order 1001",
  "environment": "TEST",
  "createdAt": "2026-11-21T09:30:12.418Z",
  "updatedAt": "2026-11-21T09:30:12.961Z"
}
```

Store the `id`. The customer now has about 15 minutes to approve the prompt on their phone.

This endpoint is mobile money only: `method` is always `MOBILE_MONEY` here, and a `method` in the request is
ignored. A card needs a page for the customer, so card payments are started from a
[checkout session](#paying-by-card).

A `202` can already carry a final status. For example, `FAILED` with a `failureReason` when the network
refuses the request outright (an unknown number, say).

### Idempotency

Networks and phones are unreliable, so you will sometimes not know whether your request arrived. Retry it
**with the same `Idempotency-Key` and the same body**. The gateway returns the original payment instead of
charging the customer twice. The response then has `Idempotent-Replayed: true`.

- Same key, different body: `409 IDEMPOTENCY_CONFLICT`.
- New key, but a `merchantReference` you already used: `409 DUPLICATE_REFERENCE`. To retry a failed or expired
  payment for the same order, use a new reference such as `order-1001-2`.

A good key is your reference plus an attempt number: `order-1001-attempt-1`.

## Payment statuses

| Status | Final? | Meaning |
|---|---|---|
| `PENDING` | no | Waiting for the customer to approve on their phone. |
| `SUCCESSFUL` | **yes** | The money was collected. Fulfil the order. |
| `FAILED` | **yes** | Declined, wrong PIN, insufficient balance, unknown number... See `failureReason`. |
| `EXPIRED` | almost | No result from the network within the timeout (about 15 minutes). Treat it as not paid. |

You may briefly see `CREATED` before `PENDING`. Treat it the same way.

**`EXPIRED` is not always the end.** It means the gateway stopped waiting, not that no money moved. The gateway
keeps checking with the network for 48 hours. If the payment later turns out to have succeeded (or failed),
the status changes and you get a **second webhook**. If you sell something you can't take back, such as
airtime or a ticket, accept a late `SUCCESSFUL` after `EXPIRED`: either fulfil the order then or refund the
customer.

`SUCCESSFUL` and `FAILED` never change again.

## Get a payment's status

```bash
curl https://pay.example.com/api/v1/payments/$PAYMENT_ID -H "Authorization: Bearer $API_KEY"
# or by your reference
curl "https://pay.example.com/api/v1/payments?merchantReference=order-1001" -H "Authorization: Bearer $API_KEY"
```

The body has the same shape as the create response. Final payments also have `completedAt`, and successful
ones have `providerTransactionId` (the network's own receipt number, useful when talking to MTN or Airtel).
Payments started from a [checkout session](#checkout-sessions) also have `checkoutSessionId`. Every payment has
a `method`, `MOBILE_MONEY` or `CARD`; a [card payment](#paying-by-card) has a `card` instead of an `msisdn`.

Fields that don't apply or aren't known yet are left out, not sent as `null`.

Rely on webhooks, and use lookups as a backup: for example, a job that checks payments still `PENDING` after
20 minutes. Don't poll every second; see [Rate limits](#rate-limits).

## Checkout sessions

Use a checkout session when you don't have the customer's number: at a till, on an invoice, in a chat. You set
up the payment, the gateway gives you a **link**, and the customer finishes it themselves: they open the link
(you can show it as a QR code), see your name and the amount, enter their own number and approve the usual
prompt on their phone.

1. Your server creates a session and gets its `url`.
2. You show the `url` to the customer, for example as a QR code.
3. The customer opens it and enters their number. The gateway starts an ordinary payment to that number.
4. You poll the session (or listen for the payment's webhook) until it is `PAID`.
5. If the payment fails or times out, the customer can try again from the same page, with another number if
   they like, until the session expires, you cancel it, or its attempts are used up.

A session collects exactly its `amount`, once.

If cards are enabled for your account, the page also offers **card**: the customer is sent to a card
processor's page and comes back. The session turns `PAID` the same way. See [Paying by card](#paying-by-card).

### Create a session

`POST /api/v1/checkout-sessions`

Headers are the same as for a payment: `Authorization: Bearer <key>` and an `Idempotency-Key`, with the same
[replay rules](#idempotency).

| Field | Type | Required | |
|---|---|---|---|
| `amount` | integer | yes | Whole Uganda shillings, with the same limits as a payment. Checked now, so a session that could never be paid is refused. |
| `merchantReference` | string | yes | Your order id, up to **120** characters, **unique** among your checkout sessions. |
| `description` | string | no | Up to 160 characters. Shown to the customer on the page, and passed on to the payments. |
| `currency` | string | no | `UGX`. |
| `expiresInSeconds` | integer | no | How long the customer may start attempts: 60 to 86400. Default 900 (15 minutes). |
| `callbackUrl` | string | no | Send the webhooks of this session's payments here instead of your account's webhook URL. |
| `paymentMethods` | array | no | The methods to offer the customer: `MOBILE_MONEY`, `CARD` or both. Leave it out to offer every method your account can take this amount by. |
| `returnUrl` | string | no | Your page to send the customer back to, for an online checkout: an absolute `http`/`https` URL, up to 1024 characters. See below. |

```bash
curl https://pay.example.com/api/v1/checkout-sessions \
  -H "Authorization: Bearer $API_KEY" \
  -H "Idempotency-Key: SO-0042-QR1" \
  -H "Content-Type: application/json" \
  -d '{"amount": 15000, "merchantReference": "SO-0042-QR1", "description": "Order SO-0042"}'
```

Response `201 Created`:

```json
{
  "id": "01a207e5-27b6-7a30-942a-bc0ef63af8fe",
  "status": "OPEN",
  "amount": 15000,
  "currency": "UGX",
  "merchantReference": "SO-0042-QR1",
  "description": "Order SO-0042",
  "url": "https://pay.example.com/pay/ZiMShG5sGjcJ36B_wirPMg",
  "environment": "TEST",
  "paymentMethods": ["MOBILE_MONEY"],
  "expiresAt": "2026-11-23T10:28:08.148595Z",
  "attempts": 0,
  "attemptsRemaining": 5,
  "createdAt": "2026-11-23T10:13:08.148595Z"
}
```

- `paymentMethods` is what the session offers the customer, fixed when it is created. Without cards on your
  account it is `["MOBILE_MONEY"]`; with them (and a TEST key), `["MOBILE_MONEY", "CARD"]`.
- `url` is the customer's link. Anyone holding it can send a prompt for this amount to any phone number, up to
  the session's attempts, so show it only to the customer who is paying. It is not the session `id`.
- `attempts` is how many payments the session has started; `attemptsRemaining` how many more it will start
  (5 per session by default).
- `returnUrl` is in the response only when you sent one. With it, the customer's page sends them back to it a
  few seconds after the session is `PAID`, and offers it as a link ("Back to <your name>") while they are
  choosing how to pay and once the session has closed. Without it (a till QR code, say) the page just ends.
  The gateway adds nothing to the URL, so put your own order reference in it
  (`https://shop.example/orders/SO-0042`). **Arriving there proves nothing**: anyone can open that URL. Check
  the session (or wait for the webhook) before you show the order as paid.
- `payment` is the payment that paid the session, otherwise its latest payment, in the usual
  [payment shape](#request-a-payment). It is absent until the customer's first attempt. `paidAt` and
  `cancelledAt` appear once they apply.

As with payments, a new key with a `merchantReference` you already used for a session is
`409 DUPLICATE_REFERENCE`, and the same key with a different body is `409 IDEMPOTENCY_CONFLICT`. With a LIVE key,
`402 BILLING_BLOCKED` is checked here too.

The amount is checked against each method's own limits (cards have [their own](#paying-by-card)):

- With `paymentMethods` left out, the session offers the methods that can take the amount, and is refused with
  `400 AMOUNT_LIMIT_EXCEEDED` only when none can.
- A method you name must be possible, or the session is refused: `400 AMOUNT_LIMIT_EXCEEDED` when the amount is
  outside that method's limits, `422 PAYMENT_METHOD_NOT_ENABLED` when you ask for `CARD` and cards are not
  enabled for your account, `422 CARD_PAYMENTS_TEST_ONLY` when you ask for `CARD` with a LIVE key. The last two
  name the field in `fields.paymentMethods`.

### Session statuses

| Status | Final? | Meaning |
|---|---|---|
| `OPEN` | no | Waiting for the customer to choose how to pay, or the last attempt failed and they may try again. |
| `PENDING` | no | A payment is waiting for the customer: a prompt on their phone, or a card payment on the processor's page. |
| `PAID` | **yes** | A payment succeeded. Fulfil the order. |
| `EXPIRED` | almost | Nobody paid in time. No new attempts. |
| `CANCELLED` | almost | You closed it. No new attempts. |

- **`PAID` can follow `EXPIRED` or `CANCELLED`.** A payment started before the session closed still finishes,
  and if it succeeds, even as a [late result](#payment-statuses) up to 48 hours later, the session becomes
  `PAID`. Handle that the way you handle a late `SUCCESSFUL` payment: fulfil the order or refund the customer.
- A session whose time runs out **while a payment is waiting** stays `PENDING` until that payment finishes
  (about 15 minutes at most for a phone prompt, 30 for a card payment), then becomes `PAID` or `EXPIRED`. You
  are never told "expired" while the customer is typing their PIN or their card.
- `OPEN` with `attemptsRemaining: 0` means the customer used up the session's attempts. It will not be paid:
  cancel it and create a new session (with a new `merchantReference`).
- One payment waits at a time, whatever the method. A customer whose prompt timed out, or who gave up a card
  payment, can try again; if both payments then succeed (the first one late), the session's `payment` is the
  first to succeed and you receive `payment.succeeded` for both. Refund the second.

### Get a session

```bash
curl https://pay.example.com/api/v1/checkout-sessions/$SESSION_ID -H "Authorization: Bearer $API_KEY"
# or by your reference
curl "https://pay.example.com/api/v1/checkout-sessions?merchantReference=SO-0042-QR1" -H "Authorization: Bearer $API_KEY"
```

The body has the same shape as the create response. Once the customer has paid:

```json
{
  "id": "01a207e5-27b6-7a30-942a-bc0ef63af8fe",
  "status": "PAID",
  "amount": 15000,
  "currency": "UGX",
  "merchantReference": "SO-0042-QR1",
  "description": "Order SO-0042",
  "url": "https://pay.example.com/pay/ZiMShG5sGjcJ36B_wirPMg",
  "environment": "TEST",
  "paymentMethods": ["MOBILE_MONEY"],
  "expiresAt": "2026-11-23T10:28:08.148595Z",
  "attempts": 2,
  "attemptsRemaining": 0,
  "createdAt": "2026-11-23T10:13:08.148595Z",
  "paidAt": "2026-11-23T10:13:16.826342Z",
  "payment": {
    "id": "01a207e5-3dcd-735f-b924-12a14574d8b8",
    "status": "SUCCESSFUL",
    "amount": 15000,
    "currency": "UGX",
    "method": "MOBILE_MONEY",
    "msisdn": "256772123456",
    "provider": "MTN",
    "merchantReference": "SO-0042-QR1-2",
    "description": "Order SO-0042",
    "providerTransactionId": "MOCK-01A207E5",
    "environment": "TEST",
    "checkoutSessionId": "01a207e5-27b6-7a30-942a-bc0ef63af8fe",
    "createdAt": "2026-11-23T10:13:13.805996Z",
    "updatedAt": "2026-11-23T10:13:16.821685Z",
    "completedAt": "2026-11-23T10:13:16.821685Z"
  }
}
```

A lookup costs about what a payment lookup does, so polling while the customer pays is fine: every 3 seconds
for the first minute, then every 10. These requests count against your [rate limit](#rate-limits).

### Cancel a session

`POST /api/v1/checkout-sessions/{id}/cancel` (no body). The customer paid another way. Returns the session.

- Safe to repeat. Cancelling an `EXPIRED` session changes nothing and returns it as it is.
- Cancelling a `PAID` session is refused with `409 CHECKOUT_ALREADY_PAID`.
- **A prompt already on the customer's phone cannot be recalled**, and nor can a card payment the customer has
  open on the processor's page. If the response still has a `payment` with status `PENDING`, the customer can
  approve it for about 15 more minutes (a card payment: 30), and the session then becomes `PAID`. Tell the
  cashier before they take cash.

### The session's payments

Each attempt is an ordinary payment: the same statuses, webhooks and lookups as one you request with a number
(and, for mobile money, the same fees).

- Its `merchantReference` is the session's reference plus the attempt number: `SO-0042-QR1-1`,
  `SO-0042-QR1-2`... Look it up with `GET /api/v1/payments?merchantReference=SO-0042-QR1-2`. If one of your
  own payments already has that reference, the number is skipped, so rely on `checkoutSessionId` rather than
  on the numbers running without gaps.
- It carries `checkoutSessionId`, in lookups and in webhook `data`. Payments you request with a number don't
  have the field.
- There is no session-level webhook. A `payment.succeeded` event with a `checkoutSessionId` means that session
  is `PAID`.

### Paying by card

> **TEST and LIVE keys.** With a LIVE key, card payments go to **Flutterwave**'s hosted checkout (`provider`:
> `FLUTTERWAVE`), once the gateway's operator has set up its Flutterwave account. Until then a LIVE session
> never offers `CARD`, and asking for it is refused with `422 CARD_PAYMENTS_TEST_ONLY`. With a TEST key they go
> to the gateway's mock card processor (see [Testing card payments](#testing-card-payments)), or to Flutterwave's
> test account where the gateway uses one. The contract is the same either way: rely on the session's
> `paymentMethods`, not on the key, to know whether card is offered.

Cards are off until the gateway operator enables them for your account. Then a session offers `CARD` next to
`MOBILE_MONEY` (or by itself, with `"paymentMethods": ["CARD"]`), and the customer's page shows both:

1. The customer chooses card. The gateway asks the card processor for a payment page and starts a payment.
2. The customer is sent to **the processor's page**, enters their card there and passes 3-D Secure. The card
   number, expiry date and security code never reach the gateway or you, and you must never ask for them.
3. The processor sends the customer back to the session's page, which shows the result, and then, if you gave
   the session a `returnUrl`, back to you.
4. The gateway confirms the result with the processor itself. It does not take the customer's return, or even
   the processor's own notification, as proof.
5. The session turns `PAID`, and you get `payment.succeeded`, exactly as for mobile money. Your till or
   checkout needs no change beyond reading the card for the receipt.

A card payment is an ordinary payment with these differences:

- `method` is `CARD`. There is no `msisdn`.
- `card` appears once the processor has reported the card: `{"brand": "VISA", "last4": "4242"}`. The brand and
  the last four digits are all the gateway ever knows, stores or shows about a card. A declined card is
  reported too, so `card` can be present on a `FAILED` payment.
- `provider` is the card processor, not a network: `MOCK` for now.
- It waits up to **30 minutes** for the customer on the processor's page (a phone prompt waits 15), then
  becomes `EXPIRED`. As always, [`EXPIRED` is not the end](#payment-statuses): a customer who finishes on the
  processor's page later is still recorded as paid, and you get a second webhook.
- While it waits, the session is `PENDING` and takes no other payment, by any method. The customer can **give
  it up** from the page to pay another way; the payment then becomes `EXPIRED` at once and the session `OPEN`.
- It can only be started from a checkout session. `POST /api/v1/payments` stays mobile money only.
- The amount limits are separate from mobile money's: 500 to 5,000,000 UGX by default, and the operator can set
  a lower card maximum for your account.
- No fee is recorded for it (the card fee rates are not set yet), and nothing is booked or paid out, since TEST
  payments move no money.

A paid session, paid by card:

```json
{
  "id": "01a20832-ee37-7c2f-880a-182d12335435",
  "status": "PAID",
  "amount": 15000,
  "currency": "UGX",
  "merchantReference": "SO-0042-QR1",
  "description": "Order SO-0042",
  "url": "https://pay.example.com/pay/Fi1sNWnYhUh-Ds76QuN9oA",
  "environment": "TEST",
  "paymentMethods": ["MOBILE_MONEY", "CARD"],
  "expiresAt": "2026-11-23T11:53:05.239935Z",
  "attempts": 1,
  "attemptsRemaining": 0,
  "createdAt": "2026-11-23T11:38:05.239935Z",
  "paidAt": "2026-11-23T11:38:20.089992Z",
  "payment": {
    "id": "01a20832-eecd-7a69-b328-b223131d5f60",
    "status": "SUCCESSFUL",
    "amount": 15000,
    "currency": "UGX",
    "method": "CARD",
    "card": {"brand": "VISA", "last4": "4242"},
    "provider": "MOCK",
    "merchantReference": "SO-0042-QR1-1",
    "description": "Order SO-0042",
    "providerTransactionId": "MOCKCARD-01A20832",
    "environment": "TEST",
    "checkoutSessionId": "01a20832-ee37-7c2f-880a-182d12335435",
    "createdAt": "2026-11-23T11:38:05.389035Z",
    "updatedAt": "2026-11-23T11:38:20.086991Z",
    "completedAt": "2026-11-23T11:38:20.086991Z"
  }
}
```

`payment` is the same body `GET /api/v1/payments/{id}` returns and the `data` of the payment's webhooks. For a
receipt, print `card.brand` and `card.last4` ("Visa •••• 4242"); for mobile money, the `msisdn`.

### What the customer sees

The page behind `url` is the gateway's. It shows your account's name, the amount and the description, never
your reference, ids or anything else about your account. If your account can't take the payment (suspended,
blocked for billing, a network not set up, cards switched off), the customer is only told the shop can't take
mobile money, or cards, right now.

The page talks to three public endpoints, which need no API key: the token at the end of `url` is the
credential. You don't normally call them, but they are how you test without a phone.

#### Trying it without the page

```bash
TOKEN=ZiMShG5sGjcJ36B_wirPMg   # the last part of the session's url

# What the page shows
curl https://pay.example.com/api/public/checkout/$TOKEN

# The customer enters a number ("provider": "MTN" or "AIRTEL" is optional).
# "method": "MOBILE_MONEY" may be given; a body without a method means mobile money.
curl https://pay.example.com/api/public/checkout/$TOKEN/pay \
  -H "Content-Type: application/json" -d '{"msisdn": "0772000001"}'

# Or the customer chooses card. Nothing about a card is sent, here or anywhere.
curl https://pay.example.com/api/public/checkout/$TOKEN/pay \
  -H "Content-Type: application/json" -d '{"method": "CARD"}'

# The customer gives up a card payment that is still waiting, to pay another way
curl -X POST https://pay.example.com/api/public/checkout/$TOKEN/abandon
```

All three return the same body, here after the customer declined the prompt:

```json
{
  "merchantName": "Inventree Shop",
  "amount": 15000,
  "currency": "UGX",
  "description": "Order SO-0042",
  "status": "OPEN",
  "environment": "TEST",
  "paymentMethods": ["MOBILE_MONEY", "CARD"],
  "expiresAt": "2026-11-23T10:28:08.148595Z",
  "attemptsRemaining": 4,
  "attempt": {"status": "FAILED", "method": "MOBILE_MONEY", "provider": "MTN", "msisdn": "256772***001",
              "failureReason": "Customer declined the payment"}
}
```

`attempt` is the latest payment, absent before the first attempt. For mobile money it has the network and the
number, masked. For a card it has neither: it has `card` (brand and last four digits) once the processor has
reported the card.

Choosing card answers with where to send the customer:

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
  "redirectUrl": "https://pay.example.com/mock/cards/pay/i0StdY2XaxC8cipm9dSDXg",
  "attempt": {"status": "PENDING", "method": "CARD"}
}
```

- `redirectUrl` is the card processor's page for this payment. It is present for as long as the card payment
  waits (the session is `PENDING`), also on the GET, so a customer who closed the tab can go back to it.
- The processor sends the customer back to the session's `url`, possibly with query parameters of its own
  (`?status=…&tx_ref=…`). They prove nothing and the page ignores them; it shows what the GET says.
- A `200` can already carry a failed attempt and no `redirectUrl` (`status: OPEN`, `attempt.status: FAILED`)
  when the processor could not start the payment.
- While the customer is back on the page and the card payment still waits, the GET itself has the processor
  asked for the result (at most every 10 seconds), so a lost notification costs seconds, not minutes.
- `abandon` only applies to a waiting card payment. It is safe to repeat and changes nothing when no payment is
  waiting. If the customer did pay, it answers `PAID`. A phone prompt cannot be given up:
  `409 CHECKOUT_PAYMENT_PENDING`. The processor's page is not taken back by it, so a customer who pays there
  afterwards still turns the session `PAID` (and, if they also paid another way, has paid twice: refund one).

After the customer paid by card:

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
  "attempt": {"status": "SUCCESSFUL", "method": "CARD", "card": {"brand": "VISA", "last4": "4242"}}
}
```

| HTTP | `code` | When |
|---|---|---|
| 400 | `INVALID_MSISDN`, `PROVIDER_NOT_DETECTED`, `VALIDATION_FAILED` | The number, as for payments (`fields.msisdn` when mobile money is chosen without one), or a `method` that is not `MOBILE_MONEY` or `CARD`. No attempt is used. |
| 400 | `CHECKOUT_METHOD_NOT_OFFERED` | The session does not offer the method asked for (see its `paymentMethods`). No attempt is used. |
| 404 | `NOT_FOUND` | Unknown link. |
| 409 | `CHECKOUT_PAYMENT_PENDING` | A payment is still waiting: a prompt on the phone, or a card payment (which can be given up with `abandon`). |
| 409 | `CHECKOUT_ALREADY_PAID` | The session is `PAID`. |
| 410 | `CHECKOUT_CLOSED` | The session is `EXPIRED` or `CANCELLED`. |
| 429 | `CHECKOUT_ATTEMPTS_EXCEEDED` | The session has started all the payments it may. |
| 429 | `CHECKOUT_NUMBER_LIMITED` | This phone number was asked to pay too often lately (`fields.msisdn` says when to try again). See [Rate limits](#rate-limits). No attempt is used. |
| 429 | `RATE_LIMITED` | Too many requests from this address. See [Rate limits](#rate-limits). |
| 503 | `CHECKOUT_UNAVAILABLE` | Your account can't take this payment right now. The reason is not given here; start one with your API key to see it. |

With a TEST key the session is a TEST session, and the [test numbers](#testing) apply to the number the
customer enters: `0772000001` declines, `0772123456` approves, and so on. Card payments go to the
[test card page](#testing-card-payments).

## Refunds

A **card** payment that succeeded can be given back to the customer, all of it or part, once or several times, never
more than the payment. The refund goes to the card processor at once (Flutterwave: the money returns to the card
in a few working days), and leaves your card money with us; our card fee is not returned.

```bash
curl -X POST https://gateway.example/api/v1/payments/01a2…/refunds \
  -H "Authorization: Bearer mk_live_…" -H "Idempotency-Key: refund-SO-0042-1" \
  -H "Content-Type: application/json" -d '{"amount": 5000, "reason": "Paid twice"}'
```

```json
{"id": "01a2…", "paymentId": "01a2…", "amount": 5000, "currency": "UGX", "reason": "Paid twice",
 "state": "IN_PROGRESS", "status": "completed", "processorReference": "8612", "createdAt": "2026-11-28T09:15:02Z"}
```

- `201` for a new refund. `amount` left out refunds all that is left; `reason` is optional.
- `Idempotency-Key` is required. A retry with the same key returns the refund already made (`200`,
  `Idempotent-Replayed: true`), whatever the body, so a timeout can be retried safely.
- `state` says how the refund stands. Go by this one:
  - `IN_PROGRESS`: the processor accepted it and has not paid the customer yet (3 to 15 days for a card).
  - `PAID`: the customer was paid.
  - `FAILED`: the customer was **not** paid. The amount is back in your card money and in `refundable`: refund it
    again with a **new** `Idempotency-Key` (the old one returns the failed refund).
  - `RECORDED`: nothing was sent (a simulated TEST payment), or the refund was made outside the gateway.
- There is no webhook for refunds yet: read `GET /api/v1/payments/{id}/refunds` once a day while one is
  `IN_PROGRESS`.
- `status` is the processor's own word, for information. Flutterwave's `completed` means started, not paid.
- `GET /api/v1/payments/{id}/refunds`: the payment's refunds, newest first, and `refundable`, what is left.
- Refused: `409 CONFLICT` for more than is left or a payment that did not succeed; `422 REFUND_NOT_SUPPORTED`
  for a **mobile money** payment (not possible through the gateway yet: give the money back directly);
  `422 PROVIDER_REJECTED` when the processor refused it (nothing was refunded); `503 PROVIDER_UNAVAILABLE` when it
  did not answer: the refund may or may not have been made, so retry with the **same** key, which never refunds
  twice once one went through.

## Webhooks

When a payment reaches `SUCCESSFUL`, `FAILED` or `EXPIRED`, the gateway POSTs an event to your webhook URL (set
it in the portal) or to the payment's `callbackUrl`:

```http
POST /webhooks/momo HTTP/1.1
Content-Type: application/json
User-Agent: MobileMoneyGateway-Webhooks/1.0
X-Webhook-Id: 01a1fdd0-70a2-7d8b-b6ae-52f27362f1a0
X-Webhook-Event: payment.succeeded
X-Signature: t=1795260854,v1=5f2c8a…e9

{"id":"01a1fdd0-70a2-7d8b-b6ae-52f27362f1a0","type":"payment.succeeded","createdAt":"2026-11-21T09:31:02Z",
 "environment":"LIVE","data":{"id":"01a1fd8b-…","status":"SUCCESSFUL","amount":15000,…}}
```

`data` has the same shape as `GET /api/v1/payments/{id}`, so it carries `method`, and for a card payment `card`
(once the processor has reported it) and no `msisdn`:

```json
{"id": "01a20833-283c-78ea-9398-be9f60469da8", "type": "payment.succeeded",
 "createdAt": "2026-11-23T11:38:20.092991400Z", "environment": "TEST",
 "data": {"id": "01a20832-eecd-7a69-b328-b223131d5f60", "status": "SUCCESSFUL", "amount": 15000,
          "currency": "UGX", "method": "CARD", "card": {"brand": "VISA", "last4": "4242"}, "provider": "MOCK",
          "merchantReference": "SO-0042-QR1-1", "description": "Order SO-0042",
          "providerTransactionId": "MOCKCARD-01A20832", "environment": "TEST",
          "checkoutSessionId": "01a20832-ee37-7c2f-880a-182d12335435",
          "createdAt": "2026-11-23T11:38:05.389035Z", "updatedAt": "2026-11-23T11:38:20.086991100Z",
          "completedAt": "2026-11-23T11:38:20.086991100Z"}}
```

| Event | When |
|---|---|
| `payment.succeeded` | Status became `SUCCESSFUL` |
| `payment.failed` | Status became `FAILED` |
| `payment.expired` | Status became `EXPIRED` |
| `webhook.test` | You pressed "Send test webhook" in the portal or called `POST /api/v1/webhooks/test` |

### Responding

- Reply with any **2xx within 10 seconds**. Do slow work, such as sending emails, after replying.
- Anything else (non-2xx, timeout, connection error) is **retried** after 1 minute, 5 minutes, 30 minutes,
  2 hours, 6 hours and 12 hours. After that the delivery is marked failed, and we tell you by email and SMS (at most
  once a day). Once your endpoint is fixed, you can replay it from the portal.
- Retries and replays go to the webhook URL you have set **now**, or to the payment's own `callbackUrl` if it had one.
  So if the URL was wrong, correct it first.
- With no URL at all, events are kept but not sent. After you set one, you can send them from the portal.
- Your URL must be a **public** address, and use **https** for LIVE payments. Others are refused.
- Redirects are not followed. Use the final URL.

### Check one webhook

`GET /api/v1/webhooks/{id}` tells how a webhook went, by its `X-Webhook-Id` or the `webhookId` that
`POST /api/v1/webhooks/test` returns. So a test can be followed to the end:

```json
{"webhookId": "01a1fdd0-…", "event": "webhook.test", "status": "PENDING", "attempts": 1, "lastResponseCode": 400,
 "lastError": "HTTP 400", "createdAt": "2026-12-29T09:15:02Z"}
```

`status` is `PENDING` (with `attempts` above 0, the last attempt failed and will be repeated), `DELIVERED`, `DEAD`
(given up) or `SKIPPED` (no URL). You only see webhooks of your key's environment.

### Verify every webhook

Anyone can POST to your URL, so check the signature before trusting a webhook:

1. Read the **raw request body** exactly as received, before any JSON parsing.
2. Split `X-Signature` on `,` into `t=<unix seconds>` and `v1=<hex>`.
3. Compute `HMAC-SHA256(key = your whsec_ secret, message = t + "." + rawBody)` as lowercase hex.
4. Compare it with `v1` **in constant time**.
5. Reject the webhook if `t` is more than 5 minutes from your clock (replay protection).

Then **de-duplicate** on `X-Webhook-Id` (also the body's `id`): delivery is at-least-once, so the same event can
arrive more than once. Also make your handler safe to run twice for the same payment, for example
`update orders set paid = true where reference = ? and paid = false`.

Node.js (Express):

```js
const crypto = require("crypto");

app.post("/webhooks/momo", express.raw({ type: "application/json" }), (req, res) => {
  const header = req.get("X-Signature") || "";
  const parts = Object.fromEntries(header.split(",").map((p) => p.trim().split("=", 2)));
  const t = Number(parts.t);
  const expected = crypto.createHmac("sha256", process.env.WEBHOOK_SECRET)
    .update(`${parts.t}.${req.body.toString("utf8")}`).digest("hex");
  const ok = parts.v1 && parts.v1.length === expected.length
    && crypto.timingSafeEqual(Buffer.from(parts.v1), Buffer.from(expected))
    && Math.abs(Date.now() / 1000 - t) <= 300;
  if (!ok) return res.sendStatus(400);

  const event = JSON.parse(req.body.toString("utf8"));
  // de-duplicate on event.id, then handle event.type / event.data.status
  res.sendStatus(200);
});
```

Python (Flask):

```python
import hashlib, hmac, os, time
from flask import Flask, request, abort

@app.post("/webhooks/momo")
def momo_webhook():
    raw = request.get_data()  # raw bytes, before parsing
    parts = dict(p.strip().split("=", 1) for p in request.headers.get("X-Signature", "").split(",") if "=" in p)
    expected = hmac.new(os.environ["WEBHOOK_SECRET"].encode(), f"{parts.get('t')}.".encode() + raw,
                        hashlib.sha256).hexdigest()
    if not hmac.compare_digest(expected, parts.get("v1", "")) or abs(time.time() - int(parts.get("t", 0))) > 300:
        abort(400)
    event = request.get_json()
    # de-duplicate on event["id"], then handle event["type"]
    return "", 200
```

PHP:

```php
$raw = file_get_contents('php://input');
parse_str(str_replace(',', '&', $_SERVER['HTTP_X_SIGNATURE'] ?? ''), $parts);
$expected = hash_hmac('sha256', ($parts['t'] ?? '') . '.' . $raw, getenv('WEBHOOK_SECRET'));
if (!hash_equals($expected, $parts['v1'] ?? '') || abs(time() - (int)($parts['t'] ?? 0)) > 300) {
    http_response_code(400);
    exit;
}
$event = json_decode($raw, true);
// de-duplicate on $event['id'], then handle $event['type']
http_response_code(200);
```

Java: see `WebhookSigner.verify` in the gateway source for a reference implementation.

### Rotating the secret

Rotate the signing secret in the portal if it may have leaked. The new secret is shown once. Webhooks sent
after the rotation are signed with the new secret only, so update your server promptly. During the switch,
accept either secret for a few minutes.

## Testing

TEST keys never touch real wallets. The gateway simulates the customer, and the **last digit** of the phone
number decides what happens (about 3 seconds later):

| Number ends in | Example | Result |
|---|---|---|
| 1 | `0772000001` | Customer declines → `FAILED` |
| 2 | `0772000002` | Customer never answers → `EXPIRED` after the timeout |
| 3 | `0772000003` | Unknown account → `FAILED` immediately in the create response |
| 4 | `0772000004` | Network times out, payment still succeeds → `SUCCESSFUL` once the gateway re-checks it |
| 5 | `0772000005` | Insufficient balance → `FAILED` |
| anything else | `0772123456` | Customer approves → `SUCCESSFUL` |

MTN prefixes are `076`, `077` and `078`; Airtel prefixes are `070`, `074` and `075`.

The gateway's operator can connect TEST payments for MTN or Airtel to that network's own sandbox instead. No real
money moves there either, but the sandbox then decides the result, and the table above does not apply.

### Testing card payments

With a TEST key, card payments go to the gateway's **mock card processor**. Its payment page is the
`redirectUrl` you get when the customer chooses card. It has no card fields: you pick what the customer does.

| Outcome | Button on the page | Result |
|---|---|---|
| `APPROVE` | Approve (Visa •••• 4242) / (Mastercard •••• 4444) | `SUCCESSFUL`, with `card` `VISA 4242`, or `MASTERCARD 4444` with `card=MASTERCARD` |
| `DECLINE` | Decline | `FAILED`, "The card was declined" |
| `INSUFFICIENT_FUNDS` | Insufficient funds | `FAILED`, "The card has insufficient funds" |
| `FAIL_3DS` | Fail 3-D Secure | `FAILED`, "3-D Secure authentication failed" |
| `ABANDON` | Walk away without paying | Nothing: the payment keeps waiting and becomes `EXPIRED` after 30 minutes, or at once if the customer gives it up. The page can still be paid on later. |
| `WRONG_AMOUNT` | (curl only) | The processor charges another amount. The gateway does not accept it: `FAILED`. |

Each button posts the outcome to the page's own address, so curl can do the same. The answer is a `303` to the
session's `url`, where the customer's browser goes next:

```bash
# Start a card payment and keep the processor's page address
PAGE=$(curl -s https://pay.example.com/api/public/checkout/$TOKEN/pay \
  -H "Content-Type: application/json" -d '{"method": "CARD"}' | sed 's/.*"redirectUrl":"\([^"]*\)".*/\1/')

curl -i -X POST "$PAGE" -d outcome=APPROVE                      # or DECLINE, INSUFFICIENT_FUNDS, FAIL_3DS, ABANDON
curl -i -X POST "$PAGE" -d outcome=APPROVE -d card=MASTERCARD   # the other test card
```

The result is final at the processor at once. Its notification reaches the gateway about 3 seconds later, and
only then does the payment (and your session) change, as with a real processor. To see how you cope when
notifications misbehave:

```bash
curl -i -X POST "$PAGE" -d outcome=APPROVE -d notify=TWICE   # the notification arrives twice
curl -i -X POST "$PAGE" -d outcome=APPROVE -d notify=NEVER   # it never arrives...
curl -i -X POST "$PAGE/notify"                               # ...until you send it (again), now: late or duplicate
```

With `notify=NEVER` the payment is still found: when the customer's page polls, or within a couple of minutes
by the gateway's own re-checks. An outcome can be chosen once per payment; `ABANDON` chooses nothing, so the
page stays payable. The mock forgets its payments when the gateway restarts; card payments still waiting then
simply expire.

Check before going live:

- [ ] A successful payment marks the order paid exactly once, even if the webhook arrives twice.
- [ ] Declined and insufficient-balance payments show the customer a clear message (`failureReason`).
- [ ] An expired payment lets the customer try again with a new `merchantReference`.
- [ ] If you use checkout sessions: a session that turns `PAID` after you saw it `EXPIRED` or `CANCELLED` is
      handled (fulfil or refund), and cancelling warns the cashier when a payment is still `PENDING`.
- [ ] If you offer cards: receipts show `card.brand` and `card.last4` for a card payment and cope with a
      payment that has no `msisdn`; a declined card lets the customer pay again from the same link; and your
      own pages never ask for a card number.
- [ ] A request retried after a timeout, with the same `Idempotency-Key`, doesn't create a second payment.
- [ ] Webhooks with a wrong signature or an old timestamp are rejected.
- [ ] If your webhook endpoint is down for a while, the retries bring your system up to date.

Your webhook endpoint must be reachable from the gateway. For local development, use a tunnel such as
`cloudflared tunnel --url http://localhost:3000` or ngrok.

## Errors

Errors use [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem details with a stable `code` you can
branch on:

```json
{"type": "about:blank", "title": "Bad Request", "status": 400, "detail": "Invalid Uganda mobile number",
 "code": "INVALID_MSISDN"}
```

| HTTP | `code` | Meaning / what to do |
|---|---|---|
| 400 | `VALIDATION_FAILED` | A field is missing or invalid. `fields` lists which. Fix the request. |
| 400 | `INVALID_MSISDN` | Not a valid Uganda mobile number. Ask the customer to check it. |
| 400 | `PROVIDER_NOT_DETECTED` | The number's prefix isn't MTN or Airtel. Pass `provider` or check the number. |
| 400 | `AMOUNT_LIMIT_EXCEEDED` | Amount below the minimum or above your maximum. |
| 400 | `UNSUPPORTED_CURRENCY` | Only `UGX` is supported. |
| 400 | `CHECKOUT_METHOD_NOT_OFFERED` | Checkout link only: the session does not offer the payment method asked for. |
| 401 | `UNAUTHORIZED` | No `Authorization` header. |
| 401 | `INVALID_API_KEY` | The key is wrong or revoked. |
| 402 | `BILLING_BLOCKED` | LIVE only, DIRECT mode: new payments are paused because an invoice is overdue or the fees you owe are over your credit limit (`detail` says which). Pay the amount due and payments resume within minutes. Payments already started still finish; status checks and webhooks keep working. |
| 403 | `MERCHANT_SUSPENDED` | Your account is suspended. Contact the gateway operator. |
| 404 | `NOT_FOUND` | No such payment or checkout session for this key's environment. |
| 409 | `IDEMPOTENCY_CONFLICT` | `Idempotency-Key` reused with a different body. |
| 409 | `DUPLICATE_REFERENCE` | `merchantReference` already used (by a payment, or by a checkout session). |
| 409 | `CHECKOUT_ALREADY_PAID` | Checkout sessions: the session is paid, so it can't be cancelled (or paid again). |
| 409 | `CHECKOUT_PAYMENT_PENDING` | Checkout link only: a payment is already waiting for the customer's approval. |
| 410 | `CHECKOUT_CLOSED` | Checkout link only: the session is expired or cancelled. |
| 422 | `PROVIDER_NOT_CONFIGURED` | The network isn't set up for your account (DIRECT mode). Contact the operator. |
| 422 | `REFUND_NOT_SUPPORTED` | Refunds: mobile money payments cannot be refunded through the gateway yet. Give the money back directly. |
| 422 | `PAYMENT_METHOD_NOT_ENABLED` | Checkout sessions: you asked for `CARD` in `paymentMethods`, and cards are not enabled for your account. Leave `paymentMethods` out, or ask the operator to enable cards. |
| 422 | `CARD_PAYMENTS_TEST_ONLY` | Checkout sessions: you asked for `CARD` in `paymentMethods` with a LIVE key, and this gateway takes no LIVE card payments (its Flutterwave account is not set up). Leave `paymentMethods` out, or ask the operator. |
| 429 | `RATE_LIMITED` | Too many requests. Wait for `Retry-After` seconds. |
| 429 | `CHECKOUT_ATTEMPTS_EXCEEDED` | Checkout link only: the session has started all the payments it may. Create a new session. |
| 503 | `PROVIDER_UNAVAILABLE` | Payments on that network, or card payments, aren't enabled on this gateway. Contact the operator. |
| 503 | `CHECKOUT_UNAVAILABLE` | Checkout link only: your account can't take the customer's payment right now (suspended, billing block, network not set up, cards switched off). The customer isn't told why. |
| 5xx | (may be absent) | Unexpected error. Retry with the **same** `Idempotency-Key`; if it persists, contact support with the `X-Request-Id`. |

Network timeouts and outages while a payment is being requested don't produce an error: the payment stays
`PENDING` and the gateway finds out the result by checking with the network.

Every response has an `X-Request-Id` header. Include it when you contact support. You can also send your
own `X-Request-Id` (8–64 letters, digits, `.`, `_` or `-`) to correlate requests with your logs.

## Rate limits

Each merchant account may make **600 requests per minute** by default (all its keys together). Bursts are fine
up to that number; after that, requests are refused until the allowance refills (10 per second at the
default). The operator can raise your limit.

Every API response has:

```http
RateLimit-Limit: 600
RateLimit-Remaining: 587
```

A refused request gets `429 Too Many Requests` with `code: RATE_LIMITED` and a `Retry-After` header (seconds).
Wait at least that long before retrying, with backoff if it keeps happening.

What customers do on a [checkout link](#what-the-customer-sees) does not count against your allowance. Those
requests are limited per customer address instead: 120 requests a minute, of which 10 may start a payment or
give one up. One phone number gets at most 5 payment prompts an hour from checkout links, of all shops together, so that
nobody can flood a stranger's phone. Prompts that were approved don't count, nor do simulated test payments.

## Going live checklist

- [ ] Everything in the [Testing](#testing) checklist passes with a TEST key.
- [ ] The operator has approved your account for live payments.
- [ ] Get a LIVE key from the portal and store it as a secret on your server (environment variable or secret
      manager), never in code.
- [ ] Your production webhook URL uses **HTTPS** and is set in the portal. Send a test webhook to it.
- [ ] Your server verifies signatures with the production signing secret.
- [ ] Do a small real payment (for example UGX 500) end to end, and check it in the portal.
- [ ] Monitor for payments stuck in `PENDING` for more than 20 minutes and for webhooks failing on your side.
      The portal's overview shows failed webhooks.
