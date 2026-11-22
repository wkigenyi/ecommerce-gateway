# 0006: Invoices and billing (direct merchants)

Backend commit: see `git log` for "phase F" · Gateway restart needed: yes (done)

## Why
Direct merchants now get a monthly invoice for their platform fees. Admins record what they pay. A merchant
that does not pay, or owes more than its credit limit, can't start new LIVE payments until it pays. Merchants need
to see this coming (a banner) and see their invoices. Admins need the invoices, a way to record a payment, and the
merchant's credit limit.

- **Invoices:** issued on the 1st for the month before. Due 14 days later, then 7 days of grace.
- **Blocked:** an invoice is unpaid past grace, or the fees owed are over the credit limit (default UGX 500,000;
  0 = prepaid). Only new LIVE payments are refused. Everything else keeps working, and the block lifts by itself
  once paid.
- **Reminders:** there are no emails yet. The portal banner is the reminder.

## API changes

### Invoice (shape used everywhere)

```json
{
  "id": "01a2...", "number": "INV-202611-0001", "merchantId": "01a2...", "merchantCode": "shop", "merchantName": "Shop",
  "periodStart": "2026-11-01", "periodEnd": "2026-11-30", "currency": "UGX", "paymentCount": 412,
  "fee": 41200, "vat": 0, "total": 41200, "amountPaid": 10000, "amountDue": 31200,
  "status": "ISSUED", "state": "OVERDUE", "issuedOn": "2026-12-01", "dueOn": "2026-12-15", "graceUntil": "2026-12-22",
  "paidAt": null, "efrisFdn": null, "efrisVerificationCode": null, "createdAt": "2026-11-30T23:00:02Z"
}
```

- `state` drives the badge:
  - `OPEN`: not due yet. Neutral badge.
  - `OVERDUE`: past `dueOn`, in grace. Warning badge.
  - `BLOCKING`: past `graceUntil`, payments are blocked. Destructive badge.
  - `PAID`: success badge.
- `amountDue` = `total` − `amountPaid`, never below 0.
- The invoice lines are the merchant's statement for the period: link to the statement page (brief 0004) with
  `product=MERCHANT_BILLING&from=periodStart&to=periodEnd`.
- Null fields are omitted.

### Admin, new (`/api/ui/admin/...`)

- **`GET /api/ui/admin/invoices?merchantId=&state=&page=&size=`**: `{items, page, size, total}`, newest first.
  `state` filters on the derived state.
- **`GET /api/ui/admin/invoices/{id}`**: `{invoice, payments}`. Each payment:

  ```json
  { "id": "01a2...", "invoiceId": "01a2...", "amount": 10000, "channel": "BANK_TRANSFER", "reference": "STANBIC-0001",
    "paidOn": "2026-12-10", "recordedBy": "admin", "bookingKey": "ip-AaIC...", "bookingStatus": "POSTED",
    "createdAt": "2026-12-10T08:00:00Z" }
  ```

  `bookingStatus` is the Fineract booking (`PENDING`, `POSTED`, `DEAD`), as in brief 0003.
- **`POST /api/ui/admin/invoices/{id}/payments`** with
  `{"amount": 10000, "channel": "BANK_TRANSFER", "reference": "STANBIC-0001", "paidOn": "2026-12-10"}`. Returns
  `{invoice, payments}`.
  - `channel` is one of `BANK_TRANSFER`, `MTN_COLLECTION`, `AIRTEL_COLLECTION`.
  - Paying more than is due is allowed: the rest stays as credit.
- **`PATCH /api/ui/admin/invoices/{id}`** with `{"efrisFdn": "...", "efrisVerificationCode": "..."}`. Blank clears
  a field. Returns `{invoice, payments}`.
- **`POST /api/ui/admin/invoices/issue?month=2026-11`**: issues a month's missing invoices now (normally automatic
  on the 1st). Returns `{month, issued}`.
- **`GET /api/ui/admin/merchants/{id}/billing`**:

  ```json
  {
    "settings": { "merchantId": "01a2...", "creditLimit": 500000, "platformCreditLimit": 500000,
                  "customCreditLimit": 1000000, "blockedReason": "...", "blockedAt": "..." },
    "status": { "blocked": true, "blockedReason": "Invoice INV-202611-0001 (UGX 31,200 due 2026-12-15) is unpaid",
                "blockedAt": "2026-12-23T00:05:00Z", "owed": 52300, "creditLimit": 500000, "availableCredit": 447700,
                "unpaidInvoices": [ ...invoices... ], "nextDueOn": "2026-12-15", "daysUntilDue": -8 }
  }
  ```

  `customCreditLimit` is omitted when the platform default applies.
- **`PUT /api/ui/admin/merchants/{id}/billing`** with `{"creditLimit": 1000000}`. `0` = prepaid, `null` = back to
  the default. Returns the same body as the GET.

### Portal, new (`/api/ui/portal/...`)

- **`GET /api/ui/portal/billing`**: the `status` object above.
- **`GET /api/ui/portal/invoices?state=&page=&size=`** and **`GET /api/ui/portal/invoices/{id}`**. The portal form
  of a payment is `{id, amount, channel, reference, paidOn}` only.

### Merchant API, changed
- `POST /api/v1/payments` can now answer **`402 BILLING_BLOCKED`** for a LIVE key. `detail` says why. This is in
  `docs/merchant-integration.md`. There is nothing to do in the UI for it.

## Errors
- Record payment:
  - `400 VALIDATION_FAILED`, field errors: `amount` (≥ 1), `channel`, `reference` (required, ≤ 100), `paidOn`
    (required).
  - `400 VALIDATION_FAILED`, form level: `detail` "paidOn cannot be in the future", or a `channel` that is not
    accepted.
  - `409 CONFLICT`: the invoice is already paid.
- Issue: `400 VALIDATION_FAILED` "Only a month that is over can be invoiced".
- Credit limit: `400 VALIDATION_FAILED` on `creditLimit` (≥ 0).
- `404 NOT_FOUND`: unknown invoice or merchant. In the portal, another merchant's invoice is also a 404.

## UI work
- **Admin "Invoices" page** (new nav item, under billing or accounting): a data grid like payments.
  - Columns: number, merchant (link), period, total, due, state badge.
  - Filters: state and merchant.
  - Toolbar action "Issue invoices for…" (month picker) with a confirm `AlertDialog` that says it creates invoices
    for every merchant with fees that month. Toast with the count.
- **Admin invoice detail:**
  - Header with the number and state badge. Amounts: total, paid, due. Period with a "Statement" link.
  - Payments table: paid on, amount, channel, reference, recorded by, booking status badge.
  - **Record payment** in a sheet (create form): amount (default `amountDue`), channel select, reference, paid on
    (default today). No confirm dialog: it can be corrected with Fineract, and it is what lifts a block.
  - An EFRIS card with the two fields, edited inline.
- **Admin merchant page:** a **Billing** card for merchants with a billing account.
  - Owed, credit limit (with "Default" or "Custom"), available credit.
  - A blocked banner with `blockedReason` when blocked.
  - Unpaid invoices (links).
  - Edit the credit limit inline: number input, "Prepaid" toggle = 0, "Use default" = null.
- **Portal banner** (layout-level, every portal page) from `/api/ui/portal/billing`:
  - `blocked`: destructive banner "New live payments are paused: {blockedReason}. Pay the amount due to resume."
  - Not blocked, but an unpaid invoice is `OVERDUE`: warning "Invoice {number} for UGX x was due on {dueOn}.
    Payments pause after {graceUntil}."
  - Not blocked, and `daysUntilDue` is between 0 and 3: info "Invoice {number} is due in N days."
  - Not blocked, and `availableCredit` is under 10% of `creditLimit`: warning "You have used most of your credit
    limit."
- **Portal "Invoices" page:** a list plus a detail view (no record payment). Show how to pay as a static text
  block for now: "Pay by bank transfer to … quoting the invoice number". Ask the user for the bank details text;
  don't invent them.

## Out of scope / notes
- Email and SMS reminders, a PDF invoice and EFRIS fiscalisation come later.
- Aggregator merchants are never invoiced: their fees come off what we owe them.
