# 0005: Accounting checks in the reconciliation report

Backend commit: see `git log` for "phase E" · Gateway restart needed: yes (done)

## Why
The gateway now checks every day that Fineract (the books) has exactly what it posted, and reports anything
stuck on the way there. Admins see it on the reconciliation page, next to the payment checks.

Apply brief 0004 first, or with this one. The old `missingLedgerCredits` and `/ledger` are removed once
`docs/backend-handoff-done.md` lists 0004.

## API changes

### Reconciliation report, changed

**`GET /api/ui/admin/reconciliation/report?date=`** has a new `accounting` object:

```json
"accounting": {
  "enabled": true,
  "check": {
    "date": "2026-11-21", "startedAt": "2026-11-22T22:00:00Z", "finishedAt": "2026-11-22T22:00:04Z",
    "bookingsChecked": 41, "accountsChecked": 12,
    "issues": [
      { "kind": "BALANCE_MISMATCH", "merchantId": "01a2...", "product": "MERCHANT_SETTLEMENT",
        "expected": 7760, "actual": 7000,
        "detail": "Fineract account 000000031 has 7000; the gateway posted 7760 (difference -760)" },
      { "kind": "AMOUNT_MISMATCH", "merchantId": "01a2...", "product": "MERCHANT_SETTLEMENT",
        "bookingKey": "20261120-SM1-AaIC_WezffKmQqy-WegY5Q", "expected": 2000, "actual": 1999,
        "detail": "Fineract transaction 77 is 1999, the booking 2000" }
    ]
  },
  "stuckBookings": [
    { "key": "20261121-SA1-AaIC_WezffKmQqy-WegY5Q", "merchantId": "01a2...", "product": "MERCHANT_SETTLEMENT",
      "valueDate": "2026-11-21", "status": "DEAD", "attempts": 3, "lastError": "Fineract refused ...",
      "createdAt": "2026-11-21T21:10:02Z" }
  ],
  "openDays": [
    { "merchantId": "01a2...", "product": "MERCHANT_SETTLEMENT", "valueDate": "2026-11-19", "payments": 4 }
  ]
}
```

- `enabled: false` means this gateway has no Fineract. Then `check` is omitted and the lists are empty; hide the
  section.
- `check`: the stored check for that day. It runs at 01:00 Kampala for the day before. Omitted when it has not
  run, so show "Not checked yet" with the run button.
  - `error`, when present: the check stopped early, usually because Fineract did not answer. Show it as an issue,
    with the run button.
  - `issues[].kind`:
    - `MISSING_IN_FINERACT`: Fineract has no such transaction (or no such account, when `bookingKey` is absent).
    - `AMOUNT_MISMATCH`: Fineract's amount differs from the booking (`expected` vs `actual`).
    - `REVERSED_IN_FINERACT`: someone undid the transaction in Fineract.
    - `TOTALS_MISMATCH`: the booking's totals are not the sum of its payments (gateway data problem).
    - `BALANCE_MISMATCH`: the account balance differs from what the gateway posted. Usually something booked
      by hand in Fineract.
    - `NO_ACCOUNT`: a booking is posted but the merchant's account here is not open.
  - `bookingKey` is absent for account-level issues. `detail` is a readable sentence.
- `stuckBookings`: DEAD, or PENDING for over 2 hours.
- `openDays`: payments of a day that is over but was never booked. This means the booking job is not running.
- `stuckBookings` and `openDays` are **live**: they show the state now, whatever `date` is.
- The issue count for the day now includes all of these.

### Run the check now, new

**`POST /api/ui/admin/reconciliation/accounting-check?date=YYYY-MM-DD`** (no body; `date` defaults to
yesterday, Kampala). It runs the check now, replaces that day's stored result and returns the `check` object
above.
- It reads every open account from Fineract, so it can take a few seconds. Show a spinner on the button.
- `409 CONFLICT` when Fineract is not enabled.

## UI work
- **Reconciliation page** (`components/reconciliation/reconciliation-report.tsx`, `lib/reconciliation.ts`): add
  an **Accounting (Fineract)** section, after the payment issues.
  - Header: "Checked 41 bookings and 12 accounts at 01:00" from `check`, or "Not checked yet". Add a "Run check"
    button: harmless, no confirm. Toast with the issue count, then refetch the report.
  - `check.error`: a destructive alert with the message.
  - Issues table: kind (readable label), merchant (link to the merchant page), account (Settlement / Billing),
    booking key (monospace, when present), expected / actual (UGX), detail.
  - "Stuck bookings" table: key, merchant, day, status badge, attempts, last error. Note that this list is live,
    not for the chosen day.
  - "Days not booked" table: merchant, account, day, payments. Note that it is live too.
  - Empty states as for the other issue lists ("No issues").
- Overview: the admin overview's `reconciliationIssues` count already includes these. No change.

## Out of scope / notes
- Matching the provider statements (MTN, Airtel) against the books comes later, once statement files are
  imported.
