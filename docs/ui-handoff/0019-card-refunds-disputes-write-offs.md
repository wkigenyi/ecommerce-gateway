# 0019: Card refunds, disputes and write-offs

Backend commit: see `git log` for "phase J" · Gateway restart needed: yes (done)

## Why
Card money can go back (accounting design, section 10.6). Admins record it in the console, because the money is
real and a person confirms it:

- **Refund:** made at Flutterwave first, then recorded here. The amount leaves the merchant's card account. Our
  card fee is kept.
- **Dispute (chargeback):** recorded when Flutterwave reports it. The disputed amount leaves the card account at
  once, plus a chargeback fee if one applies (default 0, a placeholder). The dispute is then resolved: **WON** puts
  the amount back (not the fee); **LOST** or **ACCEPTED** leave it out.
- **Write-off:** when chargebacks overdraw the card account, the daily cover (brief 0018) takes what it can from
  the merchant's settlement balance. What the merchant still owes and will not pay can be written off. One admin
  asks, and another admin approves, as for payout batches.

Refunds plus disputes not won can never exceed the payment. Only LIVE payments reach the books. TEST card payments
can be refunded or disputed to try the screens; the response says `booked: false`.

## API changes
All admin endpoints are also under `/api/ui/admin/...`.

### On a card payment, new

**`GET /api/ui/admin/payments/{id}/card-adjustments`**

```json
{ "paymentId": "…", "amount": 20000, "remaining": 12000,
  "refunds": [ { "id": "…", "amount": 3000, "currency": "UGX", "reason": "Customer returned an item",
                 "processorReference": "FLW-RF-1", "booked": true, "bookingStatus": "POSTED",
                 "createdBy": "admin", "createdAt": "…" } ],
  "disputes": [ { …dispute, see below… } ] }
```

`remaining` is what can still be refunded or disputed. This only applies to SUCCESSFUL card payments; anything
else gets `409 CONFLICT`.

**`POST /api/ui/admin/payments/{id}/refunds`** with `{"amount": 3000, "reason": "…", "processorReference": "FLW-RF-1"}`
(`processorReference` optional). Returns `201` and the refund.

**`POST /api/ui/admin/payments/{id}/disputes`** with
`{"amount": 5000, "chargebackFee": 500, "reason": "…", "processorReference": "FLW-CB-1", "respondBy": "2026-12-04"}`.
`chargebackFee` and `respondBy` are optional; omit the fee for the platform default. Returns `201` and the dispute:

```json
{ "id": "…", "paymentId": "…", "merchantId": "…", "merchantReference": "order-77", "amount": 5000,
  "chargebackFee": 500, "currency": "UGX", "reason": "Not received", "processorReference": "FLW-CB-1",
  "respondBy": "2026-12-04", "status": "OPEN", "note": null, "booked": true, "openedBy": "admin",
  "openedAt": "…", "resolvedBy": null, "resolvedAt": null }
```

### Disputes, new

**`GET /api/ui/admin/disputes?status=OPEN&merchantId=…`** (both optional) returns `{"items": [dispute, …]}`,
newest first. **`GET /api/ui/admin/disputes/{id}`** returns one.

**`POST /api/ui/admin/disputes/{id}/resolve`** with `{"outcome": "WON" | "LOST" | "ACCEPTED", "note": "…"}`.
Returns the dispute. A dispute that is not OPEN gets `409`.

**`GET /api/ui/portal/disputes`** (merchant user): its own disputes, without `openedBy` and `resolvedBy`.

### Write-offs, new

**`GET /api/ui/admin/merchants/{id}/card-write-offs`** returns `{"items": [writeOff, …]}`:

```json
{ "id": "…", "merchantId": "…", "amount": 20500, "currency": "UGX", "reason": "…", "status": "PENDING",
  "bookingStatus": null, "requestedBy": "admin", "requestedAt": "…", "decidedBy": null, "decidedAt": null }
```

**`POST /api/ui/admin/merchants/{id}/card-write-offs`** with `{"amount": 20500, "reason": "…"}`. The amount can be
at most `owed` from `card-money` (brief 0018). Returns `201`.

**`POST /api/ui/admin/card-write-offs/{id}/approve`** and **`…/reject`**. Approving needs another admin than the one
who asked (unless the gateway turns that off, as for payouts).

### Card money, changed
`card-money.balance` and `owed` now move with refunds, chargebacks, chargeback fees, won chargebacks and
write-offs.

## Errors
- `400 VALIDATION_FAILED` with `fields` for `amount` (at least 1), `reason` (required, up to 500), `chargebackFee`
  (0 or more), `outcome`. These belong under the field.
- `409 CONFLICT`, form-level, with a message to show:
  - more than `remaining` (refund or dispute) or `owed` (write-off);
  - not a successful card payment;
  - dispute already resolved;
  - a write-off already waiting for the merchant;
  - approving your own write-off;
  - write-off already decided.
- `404` for an unknown payment, dispute or write-off.

## UI work
- **Payment detail** (card payments, SUCCESSFUL): a "Refunds and disputes" section with the two lists,
  `remaining`, and two actions, "Record refund" and "Record dispute", each a create sheet.
- **Disputes page** (admin nav, under Payments or Payouts): a grid with status, merchant, amount, respond-by
  (highlight when close), and toolbar filters in the URL. The row opens the dispute, with "Resolve" (sheet with
  outcome and note, AlertDialog confirm).
- **Merchant page, card money card**: when `owed > 0`, a "Write off" action (sheet) and the write-off list, with
  approve and reject behind AlertDialog confirms for another admin.
- **Portal**: a read-only disputes list.

## Out of scope / notes
- Refunds are not sent to Flutterwave from here yet. That comes with the Flutterwave adapter; until then, refund at
  Flutterwave and record it here.
- Disputes are not imported from Flutterwave yet (phase K / the adapter).
- Merchants get no webhook for refunds or disputes yet.
