# 0020: Card settlements, journal entries and card reconciliation

Backend commit: see `git log` for "phase K" · Gateway restart needed: yes (done)

## Why
Flutterwave pays card money into our settlement bank account a day or so after each payment, less its fees and
less what it holds back for refunds and chargebacks (accounting design, section 10.9). Each settlement is recorded
in the gateway with the payments it paid. The gateway books it in Fineract as one journal entry and reconciles
it: every settlement line must be one of our successful LIVE card payments, and every such payment must be
settled within 3 days.

Until the Flutterwave adapter exists, an admin records a settlement from Flutterwave's settlement report. The
adapter will later make the same call itself.

## API changes
All admin endpoints are also under `/api/ui/admin/...`.

### Card settlements (admin), new

**`POST /api/ui/admin/card-settlements`**

```json
{ "processorSettlementId": "FLW-SET-1201", "settledOn": "2026-11-28",
  "lines": [ { "reference": "01a2…", "processorTransactionId": "9001", "amount": 20000, "fee": 960 } ],
  "chargebackFees": 0, "refunds": 3000, "chargebacks": 0, "net": 26036,
  "bankReference": "STB-IN-77", "unsettledBalance": 1000 }
```

- `lines`: required, at least one: the payments Flutterwave paid, by its `tx_ref`. That is the payment's
  `providerRef` in the gateway.
- `chargebackFees`, `refunds`, `chargebacks`: optional (0).
- `net` must equal the lines' amounts, less their fees, less those three. Otherwise `400`, with the sum in the
  message.
- `unsettledBalance`: optional; what Flutterwave says it still holds for us.

Returns `201`:

```json
{ "id": "…", "processor": "FLUTTERWAVE", "processorSettlementId": "FLW-SET-1201", "settledOn": "2026-11-28",
  "currency": "UGX", "gross": 30500, "processorFees": 1464, "chargebackFees": 0, "refunds": 3000,
  "chargebacks": 0, "net": 26036, "bankReference": "STB-IN-77", "unsettledBalance": 1000, "lineCount": 3,
  "unmatchedLines": 1, "journalReference": "fs-…", "journalStatus": "PENDING", "recordedBy": "admin",
  "recordedAt": "…", "lines": [ { "reference": "…", "processorTransactionId": "9001", "amount": 20000,
  "fee": 960, "paymentId": "…", "merchantId": "…" } ] }
```

- A line with `paymentId: null` matched no payment. It is still recorded, because the money did arrive, and it
  shows in the reconciliation report.
- The same `processorSettlementId` twice gets `409`.

**`GET /api/ui/admin/card-settlements`** returns `{"items": [settlement without lines, …]}`, newest first.
**`GET /api/ui/admin/card-settlements/{id}`** returns one, with its lines.

### Journal entries (admin), new

**`GET /api/ui/admin/journal-postings?status=PENDING|POSTED|DEAD`** returns `{"items": [ … ]}`:

```json
{ "id": 12, "reference": "fs-…", "kind": "CARD_SETTLEMENT", "valueDate": "2026-11-28", "currency": "UGX",
  "amount": 27500, "lines": [ { "account": "SETTLEMENT_BANK", "side": "DEBIT", "amount": 26036 }, … ],
  "comments": "FLUTTERWAVE settlement FLW-SET-1201 (3 payments)", "status": "POSTED", "attempts": 1,
  "lastError": null, "fineractTransactionId": "a353…", "postedAt": "…" }
```

`lines[].account` is the GL account's name in the gateway's chart: `SETTLEMENT_BANK` = 1200,
`CARD_PROCESSOR_CHARGES` = 5120, `CARD_PROCESSOR_RECEIVABLE` = 1120.

**`POST /api/ui/admin/journal-postings/{id}/retry`** puts a DEAD one back in the queue (`204`; `409` if it is not
DEAD).

### Reconciliation report, changed

`GET /api/ui/admin/reconciliation/report` gains `cards` (live, whatever the date), and its issues count towards
the report's total:

```json
"cards": {
  "settlementLines": [ { "settlementId": "…", "processorSettlementId": "FLW-SET-1201", "reference": "not-ours",
                         "amount": 500, "paymentId": null, "paymentAmount": null, "problem": "NO_SUCH_PAYMENT" } ],
  "unsettled": [ { "paymentId": "…", "merchantId": "…", "reference": "…", "amount": 7000, "completedAt": "…" } ],
  "halfWay": [ { "key": "rl-…", "merchantId": "…", "kind": "CARD_RELEASE", "amount": 9000, "withdrawnAt": "…" } ],
  "stuckJournalEntries": [ journal posting, … ],
  "processorBalance": { "gatewayExpected": 1000, "processorReported": 1000, "reportedOn": "2026-11-28",
                        "difference": 0 }
}
```

- `problem`: one of
  - `NO_SUCH_PAYMENT`
  - `NOT_SUCCESSFUL`
  - `NOT_LIVE`
  - `AMOUNT_DIFFERS`
  - `SETTLED_TWICE`
- `unsettled`: LIVE successful card payments more than 3 days old that no settlement has paid.
- `halfWay`: releases or covers taken out of one account and not put into the other for over 2 hours.
- `processorBalance`: what the gateway thinks Flutterwave holds for us, next to what Flutterwave last said. It is
  not counted as an issue: payments since that date make a difference that is not a mistake. Show it as two
  figures and a difference.

The stored daily check (`accounting.check.issues`) can now hold journal entry issues. Those have
`merchantId: null` and `product: null`, with the journal reference as `bookingKey`. Show them as "Journal entry".

## Errors
- `400 VALIDATION_FAILED`, with `fields` for missing or negative values. A `net` that does not add up is
  form-level, with the message.
- `409`: settlement already recorded; retry of a journal entry that is not DEAD.
- `404`: unknown settlement.

## UI work
- **Payouts area: "Card settlements" page.**
  - A grid: settled on, Flutterwave id, payments, gross, fees, net, unmatched (warning when > 0), journal status.
  - A "Record settlement" sheet. A pasted CSV of the lines is fine, or rows one by one.
  - A detail page with the lines, each linking to its payment.
- **Reconciliation page**: a "Cards" section with the four lists and the processor balance figure.
  - Journal issues in the daily check shown as "Journal entry".
  - A retry action on DEAD journal entries, behind an AlertDialog confirm.

## Out of scope / notes
- Settlements are not fetched from Flutterwave yet; that comes with its adapter.
- The 1950 clearing account is checked from the gateway's side (`halfWay`). Its GL balance is not read from
  Fineract.
