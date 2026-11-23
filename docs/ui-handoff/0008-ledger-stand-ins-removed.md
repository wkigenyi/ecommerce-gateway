# 0008: Old ledger stand-ins removed

Backend commit: see `git log` for "Remove the ledger stand-ins" · Gateway restart needed: yes (done)

## Why
The UI moved to balances and statements (brief 0004, UI commit 3e2fd49), so the gateway dropped the old
responses it had kept for it.

## API changes
- **Removed:** `GET /api/ui/admin/merchants/{id}/ledger` (and `/api/admin/...`). It is now a 404. Use
  `/balances` and `/statement`.
- **Removed:** `missingLedgerCredits` from `GET /api/ui/admin/reconciliation/report`. Use
  `missingAccountingEntries`.
- **Removed:** `balances` from `GET /api/ui/portal/overview`. Use `accounts`.
- **Unchanged:** the merchant API's `GET /api/v1/balance` keeps its `balances` list.

## Errors
None new.

## UI work
- Nothing should still read these. A quick search for `/ledger`, `missingLedgerCredits` and the overview's
  `balances` confirms it. Drop any leftover types.

## Out of scope / notes
- None.
