# 0037: From a Fineract line to the payments behind it

Backend commit: the commit that adds this brief · Gateway restart needed: yes (migration V30)

## Why
Payments are booked in Fineract once a day per merchant and provider, so one line on a merchant's Fineract account can
stand for many payments. Finance needs to go from that line to its payments without matching booking keys by eye. Every
line the gateway made now opens the booking behind it, and a booking can be found from what Fineract shows.

## API changes
All admin only, under `/api/ui/admin`. Null fields may be left out.

### Changed: `GET /merchants/{id}/fineract-transactions`
Each item has new fields; the others are as before (brief 0004).

```json
{"id": 4243, "date": "2026-11-22", "type": "Pay Charge", "amount": -240, "runningBalance": 7760, "reversed": false,
 "origin": "GATEWAY", "bookingKey": "20261122-SM1-AaIC_WezffKmQqy-WegY5Q", "bookingKind": "AGGREGATOR_PAYMENT",
 "part": "FEE"}
```

- `origin`:
  - `GATEWAY`: one of our bookings made it. Only then are `bookingKey`, `bookingKind` and `part` set.
  - `OTHER`: not from the gateway, so entered in Fineract by hand or by another system.
  - `UNCLEAR`: it looks like the fee or VAT of one of our bookings, but which one is not known for certain. Lines booked
    before this change are looked up by the gateway within about 15 minutes of its first start; the few it cannot be
    sure of stay `UNCLEAR`.
- `part`: `AMOUNT` (the deposit or withdrawal), `FEE` or `VAT`.
- Use `bookingKey` for the link, not `externalId`: fee and VAT lines have no `externalId`.

### New: `GET /bookings/{key}`
```json
{"key": "20261122-SM1-AaIC_WezffKmQqy-WegY5Q", "kind": "AGGREGATOR_PAYMENT", "merchantId": "01a2...",
 "merchantCode": "kampala-books", "merchantName": "Kampala Books", "product": "MERCHANT_SETTLEMENT",
 "fineractAccountNo": "000000009", "provider": "MTN", "valueDate": "2026-11-22", "payments": 2,
 "amount": 8000, "fee": 240, "vat": 43, "net": 7717, "currency": "UGX", "status": "POSTED", "attempts": 1,
 "nextAttemptAt": null, "lastError": null, "createdAt": "2026-11-22T21:10:00Z", "postedAt": "2026-11-22T21:10:05Z",
 "verifiedAt": "2026-11-22T22:00:04Z", "receipt": null,
 "lines": [{"part": "AMOUNT", "amount": 8000, "transactionId": 4242},
           {"part": "FEE", "amount": -240, "transactionId": 4243},
           {"part": "VAT", "amount": -43, "transactionId": 4244}],
 "linesUnclear": false,
 "source": {"type": "PAYMENTS"}}
```

- `net`: what the booking did to the account's balance. `lines[].amount` is signed as in Fineract; together they are `net`.
- `lines[].transactionId` is null until the booking is posted, or when it is not known. `linesUnclear`: we looked in
  Fineract and could not tell for certain.
- `verifiedAt`: when the nightly check found the booking in Fineract as posted; null if not yet.
- `status`: `PENDING`, `POSTED` or `DEAD`, as in brief 0003.
- `source`: what the booking is for. It can be null when the record is missing.

| `source.type` | Also set | Links to |
|---|---|---|
| `PAYMENTS` | | the payments, below |
| `PAYOUT` | `batchId`, `reference` (batch number) | the settlement batch |
| `INVOICE_PAYMENT` | `invoiceId`, `reference` (invoice number) | the invoice |
| `CARD_REFUND`, `CARD_DISPUTE` | `paymentId` | the payment |
| `CARD_TRANSFER` | `otherBookingKey` | the other half of a card release or cover, as a booking |
| `CARD_WRITE_OFF` | | nothing; the merchant's write-offs |

- `kind` can be any of: `AGGREGATOR_PAYMENT`, `DIRECT_PAYMENT_FEE`, `CARD_PAYMENT`, `INVOICE_PAYMENT`, `PAYOUT`,
  `PAYOUT_FEE`, `CARD_RELEASE`, `CARD_RELEASE_IN`, `CARD_COVER`, `CARD_COVER_IN`, `CARD_REFUND`, `CARD_REFUND_REVERSAL`,
  `CHARGEBACK`, `CHARGEBACK_FEE`, `CHARGEBACK_REVERSAL`, `CARD_WRITE_OFF`.

### New: `GET /bookings/{key}/payments?page=0&size=50`
In the order they completed; `size` at most 200. Empty for a booking that is not of payments.

```json
{"items": [{"paymentId": "01a2...", "merchantReference": "order-1001", "provider": "MTN", "providerRef": "1234567890",
            "completedAt": "2026-11-22T08:15:00Z", "amount": 5000, "fee": 150, "vat": 27, "net": 4823}],
 "page": 0, "size": 50, "total": 2}
```

`providerRef` is the network's own transaction id, as on its statement. All of a booking's payments add up to its
`amount`, `fee`, `vat` and `net`.

### New: `GET /bookings/{key}/payments.csv`
The same list, whole, as a CSV download (`Content-Disposition` has the file name). Pass it through a route, like the
settlement batch export.

### New: `GET /bookings?q=...`
Finds a booking by what an accountant can copy from Fineract: the external id of a deposit or withdrawal (the booking
key), a savings transaction id (`4243`), or the same as journal entries show it (`S4243`). Whole values only.

```json
{"items": [{"key": "20261122-SM1-...", "kind": "AGGREGATOR_PAYMENT", "merchantId": "01a2...",
            "merchantCode": "kampala-books", "merchantName": "Kampala Books", "valueDate": "2026-11-22",
            "amount": 8000, "fee": 240, "vat": 43, "currency": "UGX", "status": "POSTED", "part": "FEE"}]}
```

`part`: which line matched; null when it was found by its key. No match is an empty list, not an error.

## Errors
- `404 NOT_FOUND` on `/bookings/{key}`, its payments and CSV: no such booking.
- `400 VALIDATION_FAILED` on a search with an empty `q`: don't send it.
- `403 FORBIDDEN`: not an admin. Merchant users do not see bookings.

## UI work
1. **Booking page**, e.g. `/bookings/[key]` (admin; encode the key in the path):
   - Title from the kind and day, e.g. "MTN payments of 22 Nov 2026", with the merchant linked and the status badge.
   - Total, fee, VAT and net; posted and verified times; `lastError` when present.
   - "Lines in Fineract": part, amount, transaction id. When `linesUnclear`, say "The fee line could not be matched for
     certain. Check it in Fineract by amount and date."
   - For `PAYMENTS`: the payments table (time, reference linking to the payment, network reference, amount, fee, VAT when
     any, net) with paging, and "Download CSV". For the other sources, one link to the record instead.
2. **Fineract tab** (`components/accounting/fineract-transactions-view.tsx`): the "Booking key" column becomes "Source".
   `GATEWAY` links to the booking page, worded by part ("Payments", "Fee", "VAT"). `OTHER`: "Not from the gateway".
   `UNCLEAR`: "Not matched", with a tooltip.
3. **Find a booking**: one search field on the reconciliation page or in the navigation, "Fineract external ID or
   transaction number". One hit opens the booking page directly; none says "Nothing the gateway booked has this ID. It may
   have been entered in Fineract by hand."
4. Link the booking keys already shown to the booking page: the admin statement, the payment's Accounting card, the
   reconciliation report (issues and stuck bookings), payout lines and invoice payments.
5. A gateway from before this brief sends no `origin`: show the key as plain text, as today.

## Out of scope / notes
- Payments still reach Fineract after the day ends, so today's are not there yet.
- Journal entries that are not on a merchant's account (provider statements, card settlements) are not in this search.
