# 0034: Card refunds are followed until paid or failed

Backend commit: the commit that adds this brief · Gateway restart needed: yes (migration V28)

## Why
Flutterwave accepting a refund does not mean the customer was paid: that takes 3 to 15 days, and it can still fail. The
gateway now follows each refund it sent. One that fails is put back into the merchant's card money and can be made
again. Staff need to see which is which.

## API changes
- **Changed:** `GET /api/ui/admin/payments/{id}/card-adjustments` (`refunds[]`) and the answer of
  `POST /api/ui/admin/payments/{id}/refunds` have new fields:

  ```json
  {"id": "0199...", "amount": 5000, "processorReference": "8612", "processorStatus": "completed",
   "state": "IN_PROGRESS", "checkNote": null, "finishedAt": null}
  ```

  | `state` | Meaning |
  |---|---|
  | `RECORDED` | Made outside the gateway, or a simulated payment: not followed |
  | `IN_PROGRESS` | Flutterwave accepted it and has not paid it yet |
  | `PAID` | The customer was paid |
  | `FAILED` | The customer was not paid; the amount is the merchant's again |

  `checkNote`: why the last check could not tell, or null. `finishedAt`: when the gateway learnt it was paid or failed.
  `processorStatus` is Flutterwave's own word. Its `completed` means **started**, so never show it as the result.
  `remaining` no longer counts failed refunds.
- **Changed:** `GET /api/ui/admin/reconciliation/report`: `cards` has a new list, `refunds`, counted in the report's
  `issueCount`:

  ```json
  {"refundId": "0199...", "paymentId": "0199...", "merchantId": "0199...", "amount": 5000, "problem": "FAILED",
   "processorReference": "8612", "processorStatus": "failed", "note": null, "createdAt": "2026-12-30T12:00:00Z"}
  ```

  `problem` is `FAILED` (not made again since; listed for 30 days) or `OVERDUE` (not paid after 15 days).

## Errors
None new.

## UI work
1. `lib/cards.ts`, `components/cards/card-adjustments-card.tsx`: a Status column in the refunds table: "Recorded",
   "In progress", "Paid" or "Failed", with `finishedAt` for the last two. Show `checkNote` under "In progress".
2. When a refund is `FAILED` and `remaining` is more than 0, say above the table: "A refund failed at Flutterwave. The
   customer was not paid. You can refund it again." Drop it once a newer refund that did not fail exists.
3. After recording a refund that is `IN_PROGRESS`, the message is "Sent to Flutterwave. The customer is usually paid
   within 3 to 15 days.", not that it is refunded.
4. In the refund form, for a TEST payment made through Flutterwave (not simulated): "Card refunds don't work in
   Flutterwave's Test mode: this one will fail. Turn off sending to only record it."
5. `lib/reconciliation.ts`, `components/reconciliation/cards-section.tsx`: a section "Card refunds not paid" for
   `cards.refunds`, with a link to the payment, and count it in the total. Treat a missing list as empty.

## Out of scope / notes
- Nobody sets the state by hand, and there is no "check now" button. The gateway checks after 10 minutes, hourly for a
  day, then every 6 hours.
- The report covers booked payments only, so a TEST payment's failed refund shows on the payment page but not there.
