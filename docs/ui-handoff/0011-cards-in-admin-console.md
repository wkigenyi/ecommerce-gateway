# 0011: Cards in the console: enabling them for a merchant, and showing them on payments

Backend commit: see `git log` for "card payments" · Gateway restart needed: yes

## Why
Checkout links can now take card payments (TEST keys only for now, through a mock card processor). An admin
switches cards on per merchant and can set the merchant's own card limit. Payments now have a **method**,
mobile money or card, and a card payment shows the card's brand and last four digits where a mobile money
payment shows a phone number.

The gateway never has more of a card than its brand and last four digits, and the console must never ask for
or show more.

The payer page's side of this is brief `0010-checkout-payer-page-cards.md`. Background:
`docs/merchant-requests/0002-card-payments-on-checkout.md`.

## API changes

### Merchants — changed (admin)

`GET /api/ui/admin/merchants`, `GET /api/ui/admin/merchants/{id}`, `POST /api/ui/admin/merchants` (in
`merchant`) and `PATCH /api/ui/admin/merchants/{id}` return two more fields:

```json
{
  "id": "01a20832-ec49-7cfa-bd2f-11d45fa5dcd0",
  "code": "inventree-shop",
  "name": "Inventree Shop",
  "status": "ACTIVE",
  "accountMode": "AGGREGATOR",
  "webhookUrl": "http://localhost:9/hook",
  "cardsEnabled": true,
  "cardMaxAmount": 200000,
  "createdAt": "2026-11-23T11:38:04.745613Z",
  "updatedAt": "2026-11-23T11:38:04.961232Z"
}
```

- `cardsEnabled` is always present. `false` for every merchant until an admin turns it on, including new ones:
  `POST` takes no card fields.
- `cardMaxAmount` is the merchant's own per-payment limit for cards in UGX. Omitted when the merchant has none
  and the platform's card limit applies. It is separate from `maxAmount`, which is mobile money's.

`PATCH /api/ui/admin/merchants/{id}` takes two more optional fields, alongside the existing ones:

| Field | Type | |
|---|---|---|
| `cardsEnabled` | boolean | Turn cards on or off for the merchant. Omit to leave as is. |
| `cardMaxAmount` | integer | Whole UGX. `0` clears it (back to the platform's limit), as for `maxAmount`. Omit to leave as is. |

```json
{ "cardsEnabled": true, "cardMaxAmount": 200000 }
```

What turning it on does: the merchant's new checkout sessions made with a **TEST** key offer card as well as
mobile money. Sessions made with a LIVE key never do, whatever this says, until the accounting for card money
exists. Turning it off stops card payments on links already handed out too (the payer is told the shop can't
take cards right now); mobile money on those links keeps working.

### `GET /api/ui/admin/platform` — changed (admin)

```json
{
  "merchantApiPerMinute": 600,
  "currency": "UGX",
  "minAmount": 500,
  "maxAmount": 5000000,
  "cardMinAmount": 500,
  "cardMaxAmount": 5000000,
  "cardsAvailable": true
}
```

- `cardMinAmount` / `cardMaxAmount`: the platform's limits for a card payment. A merchant's `cardMaxAmount` can
  only lower the maximum.
- `cardsAvailable`: whether this gateway has a card processor at all. `false` on a deployment without the
  simulators: enabling cards for a merchant is then saved but has no effect.

### Payment lists — changed (admin and portal)

`GET /api/ui/admin/payments` and `GET /api/ui/portal/payments`: each item gains `method` and, for card
payments, `card`; a card payment has no `msisdn`.

```json
{
  "id": "01a20832-eecd-7a69-b328-b223131d5f60",
  "merchantId": "01a20832-ec49-7cfa-bd2f-11d45fa5dcd0",
  "merchantCode": "inventree-shop",
  "merchantReference": "SO-0042-QR1-1",
  "method": "CARD",
  "provider": "MOCK",
  "simulated": true,
  "environment": "TEST",
  "status": "SUCCESSFUL",
  "amount": 15000,
  "currency": "UGX",
  "card": { "brand": "VISA", "last4": "4242" },
  "createdAt": "2026-11-23T11:38:05.389035Z",
  "completedAt": "2026-11-23T11:38:20.086991Z"
}
```

- `method`: `MOBILE_MONEY` or `CARD`. Always present. Every payment made before this change is `MOBILE_MONEY`.
- `msisdn`: omitted for a card payment (it was always present before). Unchanged, masked, for mobile money.
- `card`: `{ "brand", "last4" }`, only on card payments and only once the processor has reported the card. A
  card payment still waiting for the payer, or one the payer walked away from, has none. A declined card is
  reported, so a `FAILED` payment can have one. `brand` is upper case (`VISA`, `MASTERCARD`).
- `provider`: for a card payment this is the card processor, `MOCK` for now, not a network. The `provider`
  filter accepts `MOCK`, which today finds exactly the card payments.

No new filter or query parameter. The search box is unchanged: a payment id, a reference or a full phone
number; it does not search by card.

### Payment detail — changed (admin and portal)

`GET /api/ui/admin/payments/{id}` and `GET /api/ui/portal/payments/{id}` gain the same `method` and `card`, and
`msisdn` is omitted for a card payment. For a card payment also:

- `feeAmount`, `vatAmount` and `netAmount` are omitted: no fee is set for card payments yet.
- `accounting` (admin) is omitted: card payments are not booked.
- `providerStatus` (admin) is the processor's own status: `AWAITING_PAYER` while the payer is on its page, then
  `SUCCESSFUL`, `DECLINED`, `INSUFFICIENT_FUNDS`, `3DS_FAILED`, or `AMOUNT_MISMATCH` when the processor reported
  a success for a different amount than was asked for (the gateway fails such a payment; it needs a person to
  look at it).
- `events` (admin) now include, for a card payment, a `PROVIDER_CALL` with `"operation": "createHostedPayment"`
  and `CALLBACK_RECEIVED` rows for the processor's notifications. Their `detail` never contains card data.
- `POST /api/ui/admin/payments/{id}/recheck` works for card payments as for any other: it asks the processor.

## Errors

| HTTP | `code` | Where | When |
|---|---|---|---|
| 400 | `VALIDATION_FAILED` | under the card limit field (`fields.cardMaxAmount`) | `cardMaxAmount` is negative or not a whole number. |
| 400 | `VALIDATION_FAILED` | under the cards switch (`fields.cardsEnabled`) | `cardsEnabled` is not a boolean. |

Nothing else new. Enabling cards never fails for a reason of its own.

## UI work

- **`lib/merchants.ts`:** `cardsEnabled: boolean` and `cardMaxAmount?: number` on the merchant type;
  `cardMinAmount`, `cardMaxAmount` and `cardsAvailable` on the platform defaults.
- **`lib/merchant-actions.ts` (`updateMerchant`):** send `cardsEnabled` and `cardMaxAmount`, the latter with the
  same convention as `maxAmount` (an empty field sends `0`, which clears it).
- **Admin merchant page** (`components/merchants/merchant-detail.tsx`, `merchant-cards.tsx`): a **Card
  payments** section in the merchant's settings, next to the mobile money limit.
  - A switch, "Take card payments on checkout links". Off by default.
  - "Card limit per payment (UGX)", a whole-number field, enabled only when the switch is on. Placeholder and
    help text from the platform defaults: "Platform limit: UGX 500 to 5,000,000. Leave empty to use it." Label
    the existing limit "Mobile money limit per payment" so the two are not confused.
  - A standing note under the switch: "Test payments only for now. Live checkout links don't offer card until
    card accounting is in place." When `cardsAvailable` is false, replace it with "This gateway has no card
    processor. The setting is saved but has no effect."
  - Turning the switch **off** for a merchant that has it on asks first (AlertDialog): "Stop card payments
    for <name>? Links already handed out will stop taking cards at once." Turning it on needs no confirmation.
  - Save through the existing edit form or sheet for the merchant's settings; no new page.
- **Admin merchants list** (`components/merchants/merchants-view.tsx`): no new column. If the list shows
  setting badges, a small "Cards" badge for merchants with `cardsEnabled`.
- **Portal:** nothing to set. If the portal shows the merchant's own limits, show the card limit read-only when
  `cardsEnabled`; the portal account endpoint does not carry these fields yet, so skip it if it would need one.
- **`lib/payments.ts`:** `method: "MOBILE_MONEY" | "CARD"`, `card?: { brand: string; last4: string }`, and
  `msisdn` becomes optional, on the list item and the detail types.
- **Payments grids**, admin and portal (`components/payments/payments-results.tsx`, `recent-payments.tsx`):
  - The column that shows the phone number becomes **Paid with**: the masked number for mobile money;
    "Visa •••• 4242" for a card payment with a `card` (brand in title case, four bullets, last four digits);
    "Card" when a card payment has no `card` yet.
  - The provider column shows a network for mobile money. For a card payment show "Card" there with the
    processor as secondary text ("Mock"), not as a network badge.
  - Nothing about a card is a link or is copyable beyond the text shown.
- **Payment filters** (`components/payments/payment-filters.tsx`): add `MOCK` to the provider options, labelled
  "Card (mock)", so card payments can be filtered. There is no separate method filter yet.
- **Payment detail**, admin and portal (`components/payments/payment-detail.tsx`):
  - A **Method** row: "Mobile money" or "Card".
  - For a card payment, a **Card** row in place of the phone number row: "Visa •••• 4242", or "Not reported
    yet" while there is none.
  - Hide the fee, VAT and net rows and the accounting card (`payment-accounting-card.tsx`) for a card payment,
    with one line in their place: "Card payments are test only for now: no fee is charged and nothing is
    booked."
  - The provider row reads "Card processor" for a card payment.
- **Formatting:** one helper for the card label (title-case brand, `••••`, last four) in `lib/format.ts`, used
  by the grids, the detail page and the payer page (brief 0010).

## Out of scope / notes
- **Not breaking, but check:** `msisdn` was always present on payment rows and detail and is now absent for
  card payments. Anything that formats it unconditionally needs a guard.
- Card processor credentials for DIRECT merchants. They will be set like mobile money credentials
  (`PUT /api/ui/admin/merchants/{id}/credentials/{provider}`) once a real processor exists; the mock takes
  none, and the credentials screen needs no change now.
- A method filter and a method column in exports, card fee plans, refunds, chargebacks and settlement of card
  money: all later, with the card accounting work.
- The mock card processor's page (`/mock/cards/pay/{id}` on the gateway) is a simulator, not console UI.
