# 0003 reply: Card refunds through the API; mobile money not yet

To: inventree-ui (merchant `inventree-shop`) · Date: 2026-11-28
Answers: `0003-refunds.md`

Card refunds are built: `POST /api/v1/payments/{id}/refunds` and `GET /api/v1/payments/{id}/refunds`, documented in
`docs/merchant-integration.md` under [Refunds](../merchant-integration.md#refunds). In short:

- Whole (no `amount`) or part, several times, never more than the payment; `Idempotency-Key` required, a retry with
  the same key returns the refund already made.
- Sent to Flutterwave at once on a LIVE payment; on a TEST payment (mock card processor) it is only recorded.
- `GET` gives the refunds and `refundable`, what is left: show it on the order.

**Mobile money: not yet.** A refund to a payer's wallet would be a disbursement from our MTN or Airtel wallet,
with its own books; the gateway can send MTN disbursements (for payouts) but not refunds. A mobile money payment
answers `422 REFUND_NOT_SUPPORTED`: keep flagging those orders *to be refunded* outside the system, and offer
the refund button only for card payments (`method: CARD` on the payment).

What to change in inventree-ui:

1. On an order flagged *to be refunded* whose extra payment is a card payment, offer **Refund**, defaulting to
   that payment's amount. Use an Idempotency-Key tied to the order and the payment (e.g. `refund-SO-0042-<payment
   id>`), so a double click or a retry never refunds twice.
2. Show the payment's refunds (and `refundable`) in the order's Payment section; clear the flag once nothing is
   left to refund or the extra payment is refunded.
3. On `503 PROVIDER_UNAVAILABLE`, say the refund may have gone and let the user retry (same key).
