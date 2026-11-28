# 0023: Automatic MTN payouts, payout fees, Airtel wallets

Backend commit: see `git log` for "automatic payouts" · Gateway restart needed: yes (done)

## Why
Payouts to **MTN wallets** are now sent by the gateway itself through MTN Disbursements, once the batch is
approved. The result is recorded on each line without anyone typing a reference. Bank payouts are still paid by
hand from the CSV.

Two other changes:
- **Airtel wallets** are a new payout method. They are paid by hand for now, like bank payouts.
- A **payout fee** per method can be passed on to the merchant: it is deducted from what is sent. It is 0 until
  the charges are known.

## API changes

### Payout settings, changed
`method` can be `AIRTEL_WALLET` (with `msisdn`, an Airtel number). `MTN_WALLET` still needs an MTN number. A
number of the wrong network gets `400` on `msisdn`.

### Settlement batch lines, changed
Each line in `GET /api/ui/admin/settlement-batches/{id}` (and the merchant's payouts) gains:

```json
{ "amount": 20000, "fee": 500, "netAmount": 19500,
  "sendStatus": "SENT", "providerStatus": "PENDING", "lastSendError": null }
```

- `amount` is what leaves the merchant's balance; `netAmount` = `amount` − `fee` is what it receives. The export CSV's
  `amount` column is now the net amount.
- `sendStatus` is null for lines paid by hand. Otherwise it is one of:
  - `QUEUED`: approved, not sent yet.
  - `SENT`: MTN has it, and its answer is awaited.
  - `UNKNOWN`: the answer to a send was lost. The gateway checks with MTN, and never sends blindly again.
  - `DONE`: MTN answered, and the line is `PAID` or `FAILED`.
- `providerStatus`: MTN's last status. `lastSendError`: the last problem talking to MTN, if any.
- A line the gateway pays shows `recordedBy` = `mtn-disbursement` and MTN's transaction id as `reference`.

### Actions, changed
- `POST …/lines/{lineId}/paid` and `…/failed` on a line being sent (`QUEUED`, `SENT`, `UNKNOWN`) get `409`, because
  its result is recorded automatically. Hide those actions for such lines.
- `POST …/{id}/cancel` gets `409` while any line is `SENT` or `UNKNOWN`. Queued lines can still be cancelled.
- `PATCH …/lines/{lineId}` (amount, DRAFT only) now requires an amount above the line's `fee`.
- A failed line's amount is available again, so it goes into the next batch. There is no separate retry action.

## Errors
`409` with a message, as above (form-level). `400` on `msisdn` for the wrong network.

## UI work
- **Batch detail:** a "Sending" column (badge from `sendStatus`, with `providerStatus` and `lastSendError` in a
  tooltip), `fee` and `netAmount` columns, and the paid/failed actions hidden while a line is being sent. While any
  line is QUEUED, SENT or UNKNOWN, refresh the batch every few seconds.
- **Payout settings form:** `AIRTEL_WALLET` as a method option (same msisdn field as MTN).
- **Portal payouts:** show the net amount received and the fee.

## Out of scope / notes
- Airtel wallet payouts are not sent automatically yet.
- MTN Disbursements is off locally (no keys), so lines stay `sendStatus: null` there unless it is configured.
