# 0004: Balances and statements

Backend commit: see `git log` for "phase D" · Gateway restart needed: yes (done)

## Why
Balances now come from Fineract, the books, instead of the gateway's own ledger (retired). Fineract is booked
once a day, so a balance is what Fineract says (`booked`, as of `asOf`) plus the payments not booked in it yet
(`pending`). The balance is now **net of our fees**. Each merchant has one account per mode:

- `MERCHANT_SETTLEMENT` (aggregator): what we owe the merchant.
- `MERCHANT_BILLING` (direct): platform fees. Negative = the merchant owes us. A merchant that switched mode can
  have both.

Merchants also get a statement: one line per payment with its fee and what it added to the balance.

Nothing breaks today. The old `/ledger` endpoint, the overview's `balances` and the report's
`missingLedgerCredits` keep working until this brief is listed in `docs/backend-handoff-done.md`; they are removed after that, so move to the new fields now.

## API changes

### Balances, new

**`GET /api/ui/admin/merchants/{id}/balances`** and **`GET /api/ui/portal/balances`**

```json
{
  "accounts": [
    { "product": "MERCHANT_SETTLEMENT", "currency": "UGX", "balance": 8730, "booked": 7760, "pending": 970,
      "pendingPayments": 1, "credits": 9000, "debits": 270, "asOf": "2026-11-22T15:01:12Z",
      "accountStatus": "OPEN", "fineractAccountNo": "000000009" }
  ]
}
```

- `balance` = `booked` + `pending`. Show `balance` as the main figure.
- `booked`: in the books as of `asOf`, which is omitted when the account was never read (then `booked` is 0).
- `pending` / `pendingPayments`: payments not in the books yet (their day isn't booked, or was booked after `asOf`).
- `credits` / `debits`: gross collected and fees charged, all time (the gateway's totals of payments).
- `accountStatus` (`PENDING`, `OPEN`, `FAILED`) and `fineractAccountNo`: admin only, omitted in the portal.
- Settlement first. `accounts` is empty for a merchant with no account yet.

### Statement, new

**`GET /api/ui/admin/merchants/{id}/statement`** and **`GET /api/ui/portal/statement`**

Query (all optional): `product` (`MERCHANT_SETTLEMENT` | `MERCHANT_BILLING`), `from` and `to` (`YYYY-MM-DD`,
Kampala days, inclusive), `page` (from 0) and `size` (default 50, at most 200).

```json
{
  "items": [
    { "paymentId": "01a2...", "merchantReference": "order-1001", "provider": "MTN",
      "product": "MERCHANT_SETTLEMENT", "kind": "AGGREGATOR_PAYMENT", "valueDate": "2026-11-21",
      "amount": 5000, "fee": 150, "vat": 0, "net": 4850, "status": "POSTED",
      "bookingKey": "20261121-SM1-AaIC_WezffKmQqy-WegY5Q" }
  ],
  "page": 0, "size": 50, "total": 3,
  "totals": { "payments": 3, "amount": 9000, "fee": 270, "vat": 0, "net": 8730 }
}
```

- Newest first. `totals` covers the whole filter, not just the page.
- `net`: what the payment did to the balance. Settlement: amount − fee − VAT. Billing: −(fee + VAT), `amount` 0.
- `status`: `AWAITING_DAY_END` (shown as "Awaiting day end"), then `PENDING`, `POSTED` or `DEAD`, as in brief 0003.
- `bookingKey`: admin only.
- Only LIVE payments appear (TEST payments are never booked).

### Fineract transactions (admin only), new

**`GET /api/ui/admin/merchants/{id}/fineract-transactions?product=MERCHANT_SETTLEMENT&page=0&size=50`**

```json
{
  "product": "MERCHANT_SETTLEMENT", "fineractAccountNo": "000000009", "page": 0, "size": 50, "total": 2,
  "items": [
    { "id": 5, "date": "2026-11-22", "type": "Pay Charge", "amount": -240, "runningBalance": 7760,
      "reversed": false },
    { "id": 4, "date": "2026-11-22", "type": "Deposit", "amount": 8000, "runningBalance": 8000,
      "externalId": "20261120-SM1-AaIC_WezffKmQqy-WegY5Q", "paymentType": "MTN collection",
      "receiptNumber": "2 payments", "reversed": false }
  ]
}
```

- The account as Fineract has it: one deposit per day and provider, then its fee and VAT. Newest first.
- `amount` is signed: credits positive, debits negative. `externalId` is the booking key, which matches
  `bookingKey` on the statement.
- Read live from Fineract, so it can be slow or fail. Load it only when the admin opens it.

### Changed
- **`GET /api/ui/portal/overview`**: new `accounts` field (same items as balances, portal form). `balances` stays
  until then, settlement only, now also with `booked` / `pending` / `asOf`. Switch the tiles to `accounts`.
- **`GET /api/ui/admin/reconciliation/report`**: `missingLedgerCredits` is renamed `missingAccountingEntries`
  (successful LIVE payments that should be booked but have no accounting entry, now direct ones with a fee too).
  Both names are sent until then. Read the new one.
- **`GET /api/ui/admin/merchants/{id}/ledger`**: deprecated, removed after this brief is done. Use balances and statement.

## Errors
- Statement `400 VALIDATION_FAILED`: `to` before `from`. Show `detail` under the date range.
- Fineract transactions:
  - `409 CONFLICT`: Fineract is not enabled, or the merchant has no open account for that product. Show `detail`
    in the panel, not as an error toast.
  - `503 ACCOUNTING_UNAVAILABLE`: Fineract did not answer. Show "Fineract is not answering" with a retry button.
- `404 NOT_FOUND`: unknown merchant.

## UI work
- **Admin merchant page** (`components/merchants/merchant-detail.tsx`, data in `lib/data/merchants.ts`): the
  **Balance** card reads `/balances` instead of `/ledger`.
  - One block per account: "Settlement (owed to merchant)" or "Billing (fees)". Show `balance` big. A negative
    billing balance reads "Owes UGX 295".
  - Under it, "Booked UGX 7,760 as of 22 Nov 18:01 · pending UGX 970 (1 payment)". When `asOf` is missing:
    "Not read from Fineract yet".
  - Show `accountStatus` as a badge when not `OPEN`.
  - Replace the ledger entries table with the latest 10 statement lines (date, reference linking to the payment,
    amount, fee, net, status badge) and a "Full statement" link.
- **Statement page**, admin (per merchant) and portal (e.g. `/portal/statement`):
  - Filters: account (only when there are two), date range.
  - Table: date, reference (link to the payment), provider, amount, fee, VAT (only if any is non-zero), net,
    status. Totals row from `totals`.
  - Paginated like the payments list.
- **Admin only: "Fineract" tab** on the statement page, from `/fineract-transactions`: date, type, amount
  (signed), running balance, receipt, booking key. Load it when the tab opens.
- **Portal home** (`app/(console)/portal/page.tsx`): balance tiles from `accounts`, the same wording as the admin
  card without Fineract details. For a direct merchant the tile is "Fees" (owed or prepaid).
- **Reconciliation report** (`components/reconciliation/reconciliation-report.tsx`, `lib/reconciliation.ts`): read
  `missingAccountingEntries`. Title "Successful without an accounting entry", help "LIVE payments that succeeded
  but were not recorded for booking in Fineract."
- Drop the `LedgerBalance` / `LedgerEntry` types once nothing uses them.

## Out of scope / notes
- Payouts (phase G) will lower the settlement balance through Fineract. Nothing changes here when they come.
- Invoices for direct merchants: phase F.
