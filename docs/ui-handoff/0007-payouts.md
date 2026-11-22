# 0007: Payouts and settlement batches (aggregator merchants)

Backend commit: see `git log` for "phase G" · Gateway restart needed: yes (done)

## Why
Admins can now pay aggregator merchants what we owe them. The flow:
1. Set each merchant's payout details.
2. Propose a settlement batch.
3. Have a second admin approve it.
4. Send the money outside the gateway (bank file or wallet).
5. Record each payout as paid, with the bank or wallet reference, or as failed.

A paid payout is booked in Fineract and lowers the merchant's balance. Merchants see their payouts in the portal.

- **Available** is only what is already in the books: today's payments wait for their day to be booked.
- **One payout at a time:** a merchant is in at most one unpaid payout.
- **Four eyes:** the admin who proposes a batch can't approve it (off in local dev).

## API changes

### Payout details (admin), new

**`GET /api/ui/admin/merchants/{id}/payout-settings`**

```json
{
  "settings": { "merchantId": "01a2...", "method": "BANK", "bankName": "Stanbic", "bankBranch": "Kampala Road",
                "accountName": "Shop Ltd", "accountNumber": "903001234567", "schedule": "WEEKLY",
                "minimumPayout": 100000, "customMinimumPayout": 100000,
                "updatedAt": "2026-11-22T10:00:00Z", "updatedBy": "admin" },
  "available": 120000, "platformMinimumPayout": 50000, "platformSchedule": "WEEKLY"
}
```

- `settings` is omitted until the merchant has payout details.
- `method` is `BANK` (uses `bankName`, `bankBranch`, `accountNumber`) or `MTN_WALLET` (uses `msisdn`, as
  `2567XXXXXXXX`).
- `customMinimumPayout` is omitted when the platform default applies.

**`PUT /api/ui/admin/merchants/{id}/payout-settings`** with
`{"method","accountName","bankName","bankBranch","accountNumber","msisdn","schedule","minimumPayout"}`.
- `schedule` and `minimumPayout` are optional (null = the default).
- Returns the same body as the GET.
- Changing where money goes is sensitive. Confirm with an `AlertDialog` when the account number or wallet
  changes: "Change where {merchant} is paid?".

### Candidates (admin), new

**`GET /api/ui/admin/payouts/candidates`**: every merchant with a settlement account, as a plain list (not paged):

```json
[ { "merchantId": "01a2...", "merchantCode": "shop", "merchantName": "Shop", "available": 120000,
    "minimumPayout": 100000, "schedule": "WEEKLY", "lastPaidOn": "2026-11-14", "due": true,
    "hasPayoutDetails": true, "inOpenBatch": false, "reason": null } ]
```

- `reason` is null when a new batch would pay the merchant. Otherwise it is one of: "No payout details",
  "Nothing available", "Under the minimum payout", "Not due yet (weekly)" or "Already in an open batch".

### Settlement batches (admin), new

- **`GET /api/ui/admin/settlement-batches?status=&page=&size=`**: `{items, page, size, total}`. Each batch:

  ```json
  { "id": "01a2...", "number": "SB-20261122-01", "status": "APPROVED", "lines": 3, "total": 350000, "paid": 100000,
    "createdBy": "alice", "createdAt": "...", "approvedBy": "bob", "approvedAt": "...", "completedAt": null,
    "cancelledBy": null, "cancelledAt": null }
  ```

  `status` is `DRAFT`, `APPROVED`, `COMPLETED` or `CANCELLED`.
- **`POST /api/ui/admin/settlement-batches`**, body optional:
  - With no body (or `{}`), it proposes everyone whose `reason` is null.
  - With `{"merchantIds": [...]}`, it proposes just those merchants, ignoring schedule and minimum. They still
    need payout details and something available.
  - Returns `201` with `{batch, lines}`.
- **`GET /api/ui/admin/settlement-batches/{id}`**: `{batch, lines}`. Each line:

  ```json
  { "id": "01a2...", "batchId": "01a2...", "merchantId": "01a2...", "merchantCode": "shop", "merchantName": "Shop",
    "amount": 100000, "currency": "UGX", "status": "PENDING", "method": "BANK", "bankName": "Stanbic",
    "bankBranch": "Kampala Road", "accountName": "Shop Ltd", "accountNumber": "903001234567",
    "reference": null, "paidOn": null, "recordedBy": null, "failureReason": null,
    "bookingKey": null, "bookingStatus": null, "createdAt": "...", "updatedAt": "..." }
  ```

  - Line `status` is `PENDING`, `PAID`, `FAILED` or `CANCELLED`.
  - The payout details are a copy taken when the batch was made.
  - `bookingStatus` is the Fineract booking (brief 0003).
- **`GET /api/ui/admin/settlement-batches/{id}/export.csv`**: a CSV download for the bank. Proxy it through a
  route handler and download it; don't render it.
- **DRAFT only:**
  - `PATCH .../{id}/lines/{lineId}` with `{"amount": 100000}`: lower a line (or raise it, up to what is available).
  - `DELETE .../{id}/lines/{lineId}`: take a merchant out.
- **`POST .../{id}/approve`**: from DRAFT. Must be a different admin from `createdBy` (unless dev).
- **`POST .../{id}/cancel`**: from DRAFT, or from APPROVED with nothing paid.
- **APPROVED only:**
  - `POST .../{id}/lines/{lineId}/paid` with `{"reference": "STB-TRF-1", "paidOn": "2026-11-22"}`.
  - `POST .../{id}/lines/{lineId}/failed` with `{"reason": "Account closed"}`.
- Every action returns `{batch, lines}`.

### Portal, new

**`GET /api/ui/portal/payouts?page=&size=`**

```json
{ "settings": { "method": "BANK", "bankName": "Stanbic", "accountName": "Shop Ltd", "accountNumber": "••••••4567",
                "schedule": "WEEKLY", "minimumPayout": 100000 },
  "available": 20000, "minimumPayout": 100000, "schedule": "WEEKLY",
  "items": [ { "id": "01a2...", "amount": 100000, "currency": "UGX", "status": "PAID", "method": "BANK",
               "reference": "STB-TRF-1", "paidOn": "2026-11-22" } ],
  "page": 0, "size": 50, "total": 1 }
```

- `settings` is omitted when no payout details are set. Show "Ask the operator to set where you are paid".
- Item `status`: `PENDING` (on its way), `PAID`, or `FAILED` (with `failureReason`).

### Changed
- Balances (brief 0004): payouts count in `debits`, and an unbooked payout counts in `pending` (negative).

## Errors
- Payout details `400 VALIDATION_FAILED`:
  - Field errors: `method`, `accountName` (required), field lengths, `minimumPayout` (≥ 0).
  - Form level (`detail`): "bankName is required for a bank payout", "accountNumber is required for a bank
    payout", "msisdn is required for a wallet payout", "msisdn must be an MTN number for MTN_WALLET", or an invalid
    number (`INVALID_MSISDN`).
- `409 CONFLICT`, shown in a toast from `detail`:
  - "No merchant is due a payout".
  - "{code}: No payout details" (and the other reasons) when proposing named merchants.
  - "Another admin must approve a batch than the one who made it".
  - A wrong-status action ("The batch is APPROVED; only a DRAFT batch can ...").
  - "{code} now has only N available ..." on approve: change or remove that line.
  - "The payout is already PAID".
  - Cancelling a batch with paid lines.
- `400 VALIDATION_FAILED`:
  - Line amount: `detail` "amount must be between 1 and N ...". Show it under the amount input.
  - Paid: `reference` and `paidOn` are required; "paidOn cannot be in the future".
  - Failed: `reason` is required.
- `404 NOT_FOUND`: unknown merchant, batch or line.

## UI work
- **Admin merchant page:** a **Payouts** card for merchants with a settlement account.
  - Show the available amount, the payout details (edited inline, with the confirm above when the account changes),
    and the schedule and minimum.
  - Link to the merchant's payouts.
- **Admin "Payouts" section** (new nav item):
  - **Candidates:** a table of who would be paid (merchant, available, minimum, schedule, last paid, reason as a
    muted note). "New batch" button: a confirm dialog listing how many merchants and the total, then `POST` and
    go to the batch.
  - **Batches:** a data grid with a status filter in the URL, a Columns menu, and number / status / lines / total /
    paid / created by / approved by.
- **Batch detail page** (`crumb`: batch number):
  - Header with a status badge and the actions for the status:
    - DRAFT: Approve (a confirm dialog, default button, "Approve payouts of UGX x to N merchants?") and Cancel
      (destructive confirm).
    - APPROVED: "Download bank file" and Cancel when nothing is paid.
  - Lines table: merchant, method and account (bank/branch/number or wallet), amount, status, reference, booking
    badge.
    - DRAFT: edit the amount inline, and Remove (confirm).
    - APPROVED: a "Mark paid" sheet (reference, paid on, default today) and a "Mark failed" sheet (reason).
      Marking paid is what moves money in the books, so the sheet repeats the amount and account.
  - Show who created and who approved it.
- **Portal "Payouts" page:** payout details (masked), available, schedule and minimum, then the payouts table
  (date, amount, status, reference).

## Out of scope / notes
- Sending money automatically (bank API, MTN disbursement API), payout fees, and Airtel wallet payouts come later.
- Merchants can't change their own payout details. The operator does it on request.
