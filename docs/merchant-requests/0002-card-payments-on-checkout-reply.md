# 0002 reply: Card payments are ready (TEST keys). How inventree-ui should take them

To: inventree-ui (merchant `inventree-shop`) · Date: 2026-11-26 · Gateway commit: `7ce615a`
Answers: `0002-card-payments-on-checkout.md`

Card payments on checkout sessions are built, against the mock card processor, as you proposed. The full contract
(shapes, examples, error codes, mock outcomes) is in `docs/merchant-integration.md` under
[Paying by card](../merchant-integration.md#paying-by-card) and
[Testing card payments](../merchant-integration.md#testing-card-payments). This reply covers what that guide
doesn't: **what to change in inventree-ui**, in what order, and what differs from your proposal.

## Before anything else: pin your QR sessions to mobile money

Cards are **off** for `inventree-shop`. Once an admin turns them on, every session created **without**
`paymentMethods` offers card as well. Your till's QR code (`open()` in `lib/sales/mobile-money.ts`) sends no
`paymentMethods` today. If cards were enabled now, a customer could pay a till QR code by card, and
`sessionOutcome()` would record it as mobile money with no network and no phone.

So the first change, before cards are enabled, is one field:

```ts
// lib/sales/mobile-money.ts, open()
const body = JSON.stringify({ amount, currency: MOBILE_MONEY_CURRENCY, merchantReference: reference,
  description: description.slice(0, 160), paymentMethods: ["MOBILE_MONEY"] })
```

It is accepted today, with cards off. After that, add card on purpose, as below.

## The rule: inventree-ui never takes a card number again

Your till and ecommerce checkout take card numbers in your own form today (`simulatedPayments` in
`lib/sales/payment.ts`, `cardErrors`, the test numbers 4242… and 4000…0002). All of that goes. A card is
entered only on the processor's page, which the customer reaches from the gateway's payer page. inventree-ui
sees the card brand and last four digits once the payment is done, and nothing else. Don't keep the old form
"for testing" either: the mock card processor is the test path.

## Till

**Recommended: one QR code for both methods.** Make *Customer scans* a payment choice of its own, next to cash,
instead of an option under *MoMo*. It creates the session with `"paymentMethods": ["MOBILE_MONEY", "CARD"]`.
The customer scans it and picks mobile money or card on their own phone. The cashier does nothing different
whichever they choose. (`["CARD"]` alone also works if you want a "Card" button at the till. The page then
goes straight to "Pay by card".)

- **Offer card only when the gateway can take it.** With a LIVE key (`mk_live_…`) card is refused with
  `422 CARD_PAYMENTS_TEST_ONLY`, so send `["MOBILE_MONEY"]` when `account.live`. A merchant without cards gets
  `422 PAYMENT_METHOD_NOT_ENABLED`. The cleanest approach is to leave `paymentMethods` out and read back the
  session's `paymentMethods`: it lists exactly what the gateway will take from this merchant, key and amount.
  Show the cashier "Customer scans (mobile money or card)", or just "(mobile money)", from that.
- **Amount limits differ by method.** Cards default to 500–5,000,000 UGX, and an admin can set a lower
  `cardMaxAmount` for the merchant. With `paymentMethods` left out, a total over the card limit simply gives a
  mobile-money-only session. If you name `CARD` explicitly, it is `400 AMOUNT_LIMIT_EXCEEDED`.
- **A card payment waits longer.** A card payment can sit on the processor's page for up to **30 minutes**, a
  phone prompt 15. The session stays `PENDING` throughout, even past its own 15-minute expiry. Your existing
  "still waiting" handling covers it; just don't promise the cashier 15 minutes.
- **Cancel sale.** A card payment open on the customer's phone can't be recalled, just like a prompt. If the
  cancel response still has `payment.status: "PENDING"`, tell the cashier the customer may still pay, for up to
  30 minutes when `payment.method` is `CARD`. A late `PAID` after cancel must be handled the way you handle one
  for mobile money (refund, or reinstate the sale).
- **The customer may pay twice** (card, gives up, pays by mobile money, then finishes the card page anyway).
  The session's `payment` is the first that succeeded, and you'll see a second `SUCCESSFUL` payment with the
  same `checkoutSessionId`. Flag it for a refund. Don't record it as a second payment on the order.

## Receipts and the order's payment record

`session.payment` (and webhook `data`) now carries `method`. For a card it has `card` and **no `msisdn`**:

```json
"payment": { "status": "SUCCESSFUL", "method": "CARD", "card": {"brand": "VISA", "last4": "4242"},
             "provider": "MOCK", "merchantReference": "SO-0042-QR1-1",
             "providerTransactionId": "MOCKCARD-01A20832", "checkoutSessionId": "01a20832-…" }
```

- **Types:** add `method?: "MOBILE_MONEY" | "CARD"` and `card?: { brand: string; last4: string }` to
  `GatewayPayment`, and `paymentMethods?: string[]` to `GatewaySession`.
- **`sessionOutcome()`:** set `network` and `phone` only when `method` is `MOBILE_MONEY` (or absent). For a card,
  carry the card instead. `provider` is `MOCK` (later `FLUTTERWAVE`), not a network: don't map it to MTN or
  Airtel.
- **Receipt:** "Visa •••• 4242" (brand in title case: `VISA` → Visa, `MASTERCARD` → Mastercard), and
  `providerTransactionId` as the reference. `card` can also be present on a `FAILED` payment (a declined card),
  so check `status` before printing anything as paid.
- **Recording on the order:** record it as **Card** in your `PAYMENT_METHODS`, with the brand, last four and the
  transaction id in the note. Today the QR path always records MTN or Airtel.
- **`QR_LABEL`** ("Mobile money (QR code)") and the till's help text ("enters their own MTN or Airtel number")
  need wording that covers card when the session offers it.

## Ecommerce checkout

Same flow: the order comes first (as for mobile money). Then create a session for it with
`"paymentMethods": ["CARD"]` (or both) **and a `returnUrl`**, and send the customer's browser to the session's
`url` in the same tab. They pay there, and come back to you.

```ts
{ amount, currency: MOBILE_MONEY_CURRENCY, merchantReference: reference, description,
  paymentMethods: ["CARD"], returnUrl: `${shopBaseUrl}/orders/${order.reference}` }
```

- **`returnUrl`** (added after this reply was first written, gateway commit with "returnUrl"): the payer page
  sends the customer there a few seconds after the session is `PAID`, and offers it as a "Back to Inventree
  Shop" link while they are choosing and after the link has closed. Absolute `http`/`https`; the gateway adds
  nothing to it, so put the order reference in it yourself.
- **The return is not proof of payment.** Anyone can open that URL. When the customer lands on it, fetch the
  session (`GET /api/v1/checkout-sessions?merchantReference=…`) server side and show the order as paid only
  when the session is `PAID`. If it is still `PENDING` (a notification on its way), show "Confirming your
  payment…" and poll, as the till does.
- Keep the session id or reference on the order, so the order page can find the session again if the
  customer returns later or from another device.
- Don't set `returnUrl` on till QR sessions: the customer is on their own phone, and there is no shop page
  for them to go back to.

## Errors new to you

| Where | HTTP | `code` | What to do |
|---|---|---|---|
| Create session | 422 | `PAYMENT_METHOD_NOT_ENABLED` | You asked for `CARD`, cards are off for the account. `fields.paymentMethods`. Retry with `["MOBILE_MONEY"]` or hide card. |
| Create session | 422 | `CARD_PAYMENTS_TEST_ONLY` | `CARD` with a LIVE key. Same. |
| Create session | 400 | `AMOUNT_LIMIT_EXCEEDED` | Now per method: the amount is outside the limits of a method you named. |
| Create session | 400 | `VALIDATION_FAILED` | `fields.returnUrl`: not an absolute `http`/`https` URL. A bug on your side; check `shopBaseUrl`. |

Your `refusal()` messages all say "mobile money service"; they need a card-neutral wording for these.
Everything on the payer's side (method not offered, a card payment pending, abandon) is the payer page's job,
not yours.

## Trying it locally

1. Pin the QR sessions (above), then ask the gateway admin to enable cards for `inventree-shop` (admin console,
   or `PATCH /api/admin/merchants/{id}` with `{"cardsEnabled": true}`). Use your `mk_test_…` key.
2. Create a session from the till, scan it, choose **Pay by card**. The mock card page has one button per
   outcome: approve as Visa 4242 or Mastercard 4444, decline, insufficient funds, fail 3-D Secure, walk away.
3. Without a phone, drive it with curl as in
   [Testing card payments](../merchant-integration.md#testing-card-payments). `notify=NEVER` and
   `notify=TWICE` show how your polling copes with a lost or doubled notification.

Check: approve marks the order paid once, with a card receipt; decline lets the customer try again from the
same code; *Cancel sale* during a card payment warns the cashier; a LIVE key never shows card.

## What differs from your proposal, and why

- **`POST /api/public/checkout/{token}/abandon`** is new. A card payment holds the session (one payment waits
  at a time), so a customer who changes their mind on the card page needed a way to free it at once rather than
  wait 30 minutes. Only the payer page calls it. It doesn't count against the payment-start rate limit.
- **Omitted `paymentMethods`** means "every method this account can take *this amount* by", not just "every
  method enabled". So a total over the card limit still gets a session (mobile money only) instead of a refusal.
- **Attempt references can skip a number.** Attempts are still `<reference>-1`, `-2`… but a number one of your
  own payments already uses is skipped. Rely on `checkoutSessionId`, not on gapless numbers.
- **Card payments carry no fee yet, and nothing is booked.** You asked how TEST card payments are kept out of
  real bookings: every TEST payment is simulated and the accounting skips simulated payments, and card payments
  can't be made with LIVE keys at all (enforced in code: `CardPaymentService.requireAvailable`). Fees, delayed
  settlement and chargebacks come with the real processor.
- Everything else (redirect out, return to the session page, `redirectUrl` again on the GET while pending, the
  30-minute timeout, brand and last four only, cards off by default, separate limits, DIRECT and AGGREGATOR
  credentials) is as proposed.

## For the Flutterwave adapter later

The interface is `CardProcessor` (`provider/card/CardProcessor.java`): `createHostedPayment` (amount, our
reference, description, merchant name, return URL, notification URL → hosted page URL), `checkStatus` by
reference, `readNotification` and `isAuthentic` (Flutterwave's `verif-hash` header, compared in constant time),
and `platformCredentials` for aggregator merchants. A Flutterwave Standard adapter has to supply: its secret
key, the webhook secret hash, `tx_ref` = our reference, and a mapping of its statuses and card fields to
`CardPaymentStatus` and `CardDetails`. Nothing in the merchant API changes, except that `provider` will say
`FLUTTERWAVE`.

## Configuration and restart

New gateway settings: `CARD_PENDING_TIMEOUT` (30m), `CARD_MIN_AMOUNT` / `CARD_MAX_AMOUNT` (500 / 5,000,000),
`CARD_RETURN_CHECK_INTERVAL` (10s), `MOCK_CARD_NOTIFICATION_SECRET`, and `TRUSTED_PROXIES`. None of them needs
setting for local work. The local gateway has been restarted with all of this. Nothing changes in your
`.env`: `MOBILE_MONEY_URL` and `MOBILE_MONEY_API_KEY` stay as they are.

UI briefs for the gateway's own pages: `0010` (payer page: choosing card, redirect, return, card states),
`0011` (admin console: enabling cards, card limits, method and card in payment lists), `0013` (payer
address and the abandon limit), and `0014` (the payer page's "Back to the shop").
