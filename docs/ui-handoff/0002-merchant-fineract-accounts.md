# 0002: Merchant accounts in Fineract

Backend commit: see `git log` for "phase B" · Gateway restart needed: yes (done)

## Why
Fineract (the accounting system) now holds a ledger account for every merchant. Admins need to see, on the
merchant's page, whether those accounts exist and fix the rare case where opening one failed.

A merchant has one account per mode it has collected in:
- **Settlement** (`MERCHANT_SETTLEMENT`): aggregator mode. What we owe the merchant.
- **Billing** (`MERCHANT_BILLING`): direct mode. The platform fees the merchant owes us.

Accounts are queued when a merchant is created or changes mode, and a background job opens them in Fineract
within about 15–30 seconds. A merchant that switches mode keeps its old account and gets the new one too.

## API changes
New, admin only (ADMIN acting user):

**`GET /api/ui/admin/merchants/{id}/accounting`**

```json
{
  "fineractEnabled": true,
  "setupReady": true,
  "setupError": null,
  "accounts": [
    {
      "product": "MERCHANT_BILLING",
      "mode": "DIRECT",
      "status": "OPEN",
      "fineractClientId": 3,
      "fineractAccountId": 3,
      "accountNo": "000000003",
      "attempts": 1,
      "nextAttemptAt": null,
      "lastError": null,
      "createdAt": "2026-11-22T11:21:31.357Z",
      "openedAt": "2026-11-22T11:21:48.947Z"
    }
  ]
}
```

- `fineractEnabled: false`: this gateway is not connected to Fineract; accounts stay `PENDING`.
- `setupReady: false`: connected, but the chart of accounts is not set up yet; `setupError` says why (may be
  null while the first attempt runs).
- `status`: `PENDING` (queued or retrying; `nextAttemptAt` is when), `OPEN`, `FAILED` (given up; `lastError`
  says why). `lastError` can also be set on a `PENDING` row that is being retried.
- Fields that don't apply are omitted (null): `accountNo`, the Fineract ids and `openedAt` until `OPEN`,
  `nextAttemptAt` unless `PENDING`.
- Rows are ordered by creation, oldest first.

**`POST /api/ui/admin/merchants/{id}/accounting/retry`** (no body): re-queues the merchant's `FAILED` accounts
(due now). Returns the same body as the GET. Harmless when nothing failed.

## Errors
- `404 NOT_FOUND`: unknown merchant id.
- `403 FORBIDDEN`: acting user is not an admin.
- Nothing is a form field error.

## UI work
- Admin merchant detail page (`app/(console)/admin/merchants/[id]/page.tsx`, `components/merchants/merchant-detail.tsx`):
  add an **Accounting** card. Fetch it next to `getMerchantOverview` in `lib/data/merchants.ts`.
- Small table in a card, so no grid toolbar (UI conventions): product (label "Settlement – what we owe" /
  "Billing – what they owe"), status badge, account number, opened date. On `FAILED` (or a `PENDING` row with
  `lastError`) show the error text under the row.
- Card states: `fineractEnabled: false` → muted "Accounting not connected" note, no table needed beyond the
  queued rows; `setupReady: false` → "Accounting set-up in progress" plus `setupError` if present.
- "Retry" button in the card action when any account is `FAILED`. It is harmless and easily repeated, so no
  confirm dialog (UI conventions); toast on success and re-render from the response.
- `PENDING` accounts normally open within half a minute; a refresh is enough, no polling required.
- Not on the merchant portal: merchants will see balances, not Fineract internals (a later brief).

## Out of scope / notes
- No balances yet: they come with phase D.
- Renaming a merchant does not rename its Fineract client yet.
