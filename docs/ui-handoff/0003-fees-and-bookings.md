# 0003: Fee plans, payment fees and bookings

Backend commit: see `git log` for "phase C" · Gateway restart needed: yes (done)

## Why
The gateway now charges a fee on every successful payment and books real (LIVE) money in Fineract. Admins need
to see and set each merchant's fee plan, and everyone needs to see the fee on a payment. Admins also need to see
whether a payment was booked, and re-send a booking that Fineract refused.

Payments are booked in Fineract **per day**, not one by one: once a day is over (Kampala time), all of that
day's payments for one merchant account and provider go in as one booking. Until then a payment is
"awaiting day end".

- Aggregator merchants: default 3% of the gross amount, taken from what we owe them.
- Direct merchants: default 0.5%, at least UGX 100 and at most UGX 2,500 per payment, invoiced later.
- VAT on fees is off (`vatRateBps` 0) until the business is VAT-registered.
- A fee is fixed when the payment succeeds. Changing a plan never changes past fees.

## API changes

### Fee plan (admin only), new

**`GET /api/ui/admin/merchants/{id}/fee-plan`**

```json
{
  "currentMode": "DIRECT",
  "vatRateBps": 0,
  "plans": [
    { "mode": "DIRECT", "percentBps": 50, "minFee": 100, "maxFee": 2500, "custom": false,
      "platformDefault": { "percentBps": 50, "minFee": 100, "maxFee": 2500 } },
    { "mode": "AGGREGATOR", "percentBps": 300, "minFee": 0, "custom": false,
      "platformDefault": { "percentBps": 300, "minFee": 0 } }
  ]
}
```

- One plan per mode, the merchant's current mode first. The other one applies if the merchant switches mode.
- `percentBps` is in basis points: 50 = 0.50%, 300 = 3%. Show it as a percentage with up to 2 decimals.
- `minFee` / `maxFee` are whole UGX. `maxFee` is omitted when there is no cap.
- `custom: false` means the platform default applies.

**`PUT /api/ui/admin/merchants/{id}/fee-plan/{mode}`** with `{"percentBps": 150, "minFee": 200, "maxFee": 5000}`.
`maxFee` is optional (omit or null = no cap). Returns the same body as the GET.

**`DELETE /api/ui/admin/merchants/{id}/fee-plan/{mode}`** puts that mode back on the platform default. Returns the
same body as the GET.

### Payment detail (`GET /api/ui/admin/payments/{id}` and `/api/ui/portal/payments/{id}`), changed

New fields:
- `feeAmount`, `vatAmount` (both roles): whole UGX, set once the payment is SUCCESSFUL. They are null before
  that, and for payments made before fees existed.
- `netAmount` (both roles): what an aggregator merchant is owed for the payment (amount − fee − VAT). It is null
  for direct payments, whose money the merchant already has, and while there is no fee.
- `accounting` (admin only; null otherwise): how the payment is booked in Fineract.

```json
"accounting": {
  "kind": "AGGREGATOR_PAYMENT", "status": "POSTED",
  "amount": 50000, "fee": 1500, "vat": 270, "valueDate": "2026-11-21",
  "booking": {
    "key": "20261121-SM1-AaIC_WezffKmQqy-WegY5Q", "valueDate": "2026-11-21", "payments": 42,
    "amount": 2100000, "fee": 63000, "vat": 0, "status": "POSTED", "attempts": 1,
    "nextAttemptAt": null, "lastError": null, "fineractTransactionId": 1, "postedAt": "2026-11-22T00:10:05Z"
  }
}
```

- `accounting` is null when nothing is booked for the payment. That covers payments that didn't succeed, TEST or
  simulated payments, and direct payments with no fee. Show nothing in those cases.
- `kind`:
  - `AGGREGATOR_PAYMENT`: the gross amount goes to the merchant's settlement account, less fee and VAT.
  - `DIRECT_PAYMENT_FEE`: only fee and VAT are charged to the merchant's billing account (`amount` 0).
- `amount` / `fee` / `vat` / `valueDate`: this payment's share and its day.
- `booking`: the day's booking it is part of (all the merchant's payments that day for that provider, `payments`
  of them, with totals). Null until the day is over.
- `status`:
  - `AWAITING_DAY_END`: the day is not over yet (`booking` null). Booked a few minutes after midnight.
  - `PENDING`: the booking is queued or retrying. `booking.nextAttemptAt` says when; `booking.lastError` may say
    why it is waiting.
  - `POSTED`: booked.
  - `DEAD`: Fineract refused the booking 3 times. `booking.lastError` says why.

**`POST /api/ui/admin/payments/{id}/accounting/retry`** (no body) re-queues the `DEAD` booking the payment is part
of (the whole day for that merchant and provider). It returns
`{"paymentId": "...", "key": "...", "status": "PENDING"}`.

## Errors
- PUT fee plan `400 VALIDATION_FAILED`:
  - Field errors in `fields`: `percentBps` (0–1000, so at most 10%), `minFee` (≥ 0), `maxFee` (≥ 0). Show each
    under its input.
  - Form level: `detail` "maxFee must be at least minFee". Show it in the alert at the top of the form.
- `404 NOT_FOUND`: unknown merchant or payment.
- Retry `409 CONFLICT`: nothing is booked for the payment, its day is not over yet, or the booking is not
  `DEAD`. Show `detail` in a toast.
- `403 FORBIDDEN`: the acting user is not an admin.

## UI work
- **Admin merchant page** (`components/merchants/merchant-detail.tsx`, data in `lib/data/merchants.ts`): add a
  **Fees** card. Settings are edited inline in their card (UI conventions), not in a sheet.
  - Show the current mode's plan first, as "0.50% · min UGX 100 · max UGX 2,500", with a "Custom" or "Default" badge.
  - Show the other mode's plan smaller, as "If switched to aggregator: 3%".
  - Inline form: percent (accept "0.5" and send `percentBps` 50), minimum, optional maximum.
  - "Reset to default" uses an `AlertDialog` (the custom values are lost): "Reset to the platform default?",
    destructive button "Reset fees". Not shown when `custom` is false.
  - When `vatRateBps` > 0, add a line "VAT 18% is added to each fee".
- **Payment detail**, admin and portal (`lib/payments.ts`, payment detail page):
  - Show "Fee" and, when it is non-zero, "VAT".
  - Show "Net to merchant" when `netAmount` is present.
  - Leave the fields out while they are null.
- **Admin payment detail only:** an **Accounting** section from `accounting`.
  - Show the status badge (`AWAITING_DAY_END` as "Awaiting day end") and this payment's amount / fee / VAT.
  - When `booking` is present, show it as "Booked with N payments on <valueDate>": its totals, Fineract
    transaction id and when it was posted.
  - Show `booking.lastError` when present.
  - "Retry booking" button when `DEAD`. Say it re-sends the whole day (e.g. under the button: "Re-sends all N
    payments of <valueDate>"). It is harmless, so no confirm dialog; toast on success, then refetch.

## Out of scope / notes
- No balances or statements yet: phase D.
- Invoices for direct merchants: phase F.
