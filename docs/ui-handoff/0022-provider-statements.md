# 0022: MTN and Airtel statements

Backend commit: see `git log` for "provider statements" · Gateway restart needed: yes (done)

## Why
This is the third leg of reconciliation (accounting design, section 7). The statements of our MTN and Airtel
collection wallets prove that the money the gateway believes it collected reached our wallets. An admin imports
a statement, either as the provider's CSV export or as JSON. The gateway then:

- matches each credit to the payment it is;
- books what its own records lack, as one journal entry per statement: the provider's fees, sweeps to the bank,
  and money nobody can explain, which goes to suspense;
- reports what does not match.

Payouts can be made to wait until a statement shows the money (`PAYOUT_REQUIRE_STATEMENT`, off for now).

## API changes
All admin endpoints are also under `/api/ui/admin/...`.

### Import a CSV export, new
**`POST /api/ui/admin/provider-statements/csv`**, multipart:

- `file`: the CSV, at most 5 MB.
- `provider`: `MTN` or `AIRTEL`.
- `periodFrom`, `periodTo`: dates.
- `openingBalance`, `closingBalance`: whole UGX, as printed on the statement.

The file's layout is set per provider on the gateway. Until the real exports are known, it expects these headers:
`transaction_id, external_id, kind, amount, fee, occurred_at, description`.

Returns `201` with `{"statement": …, "skipped": 0}`. `skipped` counts lines already imported with an earlier,
overlapping statement.

### Import as JSON, new
**`POST /api/ui/admin/provider-statements`**

```json
{ "provider": "MTN", "periodFrom": "2026-11-26", "periodTo": "2026-11-27",
  "openingBalance": 1000, "closingBalance": 5740,
  "lines": [ { "transactionId": "5512…", "externalId": "01a2…", "kind": "CREDIT", "amount": 5000, "fee": 50,
               "occurredAt": "2026-11-27T08:00:00Z", "description": "…" } ] }
```

`kind` is one of:
- `CREDIT`: money in.
- `DEBIT`: money out, unexplained.
- `TRANSFER_OUT`: a sweep to our bank.
- `FEE`: a provider charge on a line of its own.

`amount` is the gross; `fee` is what the provider took for that line.

### The statement, both imports and `GET /api/ui/admin/provider-statements/{id}`

```json
{ "id": "…", "provider": "MTN", "periodFrom": "…", "periodTo": "…", "currency": "UGX",
  "openingBalance": 1000, "closingBalance": 5740, "source": "CSV", "fileName": "mtn-nov.csv",
  "lineCount": 7, "matched": 2, "unmatched": 2, "amountDiffers": 1,
  "fees": 60, "transfersOut": 6000, "unexplainedIn": 1200, "unexplainedOut": 400,
  "journalReference": "ps-…", "journalStatus": "PENDING", "importedBy": "admin", "importedAt": "…",
  "lines": [ { "transactionId": "…", "externalId": null, "kind": "CREDIT", "amount": 5000, "fee": 50,
               "occurredAt": "…", "description": null, "paymentId": "…", "paymentAmount": 5000,
               "status": "MATCHED" } ] }
```

Line `status` is one of:
- `MATCHED`
- `AMOUNT_DIFFERS`: a payment, but another amount. The difference went to suspense.
- `UNMATCHED`: not one of our payments. It went to suspense.
- `BOOKED`: a fee or a sweep.

**`GET /api/ui/admin/provider-statements`** returns `{"items": [statement without lines, …]}`, newest period first.

### Reconciliation report, changed
`GET /api/ui/admin/reconciliation/report` gains `statements` (live, whatever the date). Its two lists count
towards the report's total of issues:

```json
"statements": {
  "lines": [ { "statementId": "…", "provider": "MTN", "transactionId": "…", "externalId": null, "kind": "CREDIT",
               "amount": 700, "paymentId": null, "paymentAmount": null, "status": "UNMATCHED", "occurredAt": "…" } ],
  "notOnStatement": [ { "paymentId": "…", "merchantId": "…", "provider": "MTN", "amount": 900, "completedAt": "…" } ],
  "wallets": [ { "provider": "MTN", "statementTo": "2026-11-27", "statementClosing": 5740,
                 "gatewayExpected": 5740, "difference": 0 } ]
}
```

- `notOnStatement`: LIVE payments whose day a statement covers, but which the statement does not show. In other
  words, the provider says it did not pay us.
- `wallets`: a figure to read, not an issue. Payments the provider dated differently make a difference that is
  not a mistake.

## Errors
- `400 VALIDATION_FAILED`, form-level, with the message to show:
  - a statement that does not add up (the message gives the sum);
  - an unreadable CSV row (the message names the row);
  - a missing column (the message names it).
- `400` with `fields.file`: no file, or a file over 5 MB.
- `404`: unknown statement.

## UI work
- **Reconciliation area: "Statements" page.** A grid with provider, period, lines, matched, unmatched (warning
  when > 0), fees, journal status. An "Import statement" sheet with a file input and the provider, period and
  balances. A detail page with the lines, each linking to its payment.
- **Reconciliation page**: a "Statements" section with the two lists and the wallet figures.

## Out of scope / notes
- Explaining a suspense line, and posting it out of 1900, is a journal entry in Fineract for now.
- Statements are not fetched from MTN or Airtel by API.
