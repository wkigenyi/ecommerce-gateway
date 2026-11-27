# 0017: Card fee plan and the card account

Backend commit: see `git log` for "phase H" · Gateway restart needed: yes

## Why
Card payments will be live through Flutterwave (accounting design, section 10). Every card payment is
**aggregated, whatever the merchant's mode**: no merchant brings its own card processor account, the card money
lands with us, and we pay it out. So:

- Each merchant has a **card fee**, separate from its mobile money fee. It is deducted from the card money, never
  invoiced, even for a DIRECT merchant. The platform default is 5.5% with no minimum and no cap (a placeholder
  until Flutterwave's rate is negotiated).
- A merchant taking cards gets a third Fineract account, **Merchant card** (`MERCHANT_CARD`), where card money is
  held before it is released to its settlement account. A DIRECT merchant taking cards gets a settlement account
  too.
- A card payment now has its fee fixed when it succeeds, like mobile money. It is not booked yet (that is the next
  phase), and card payments are still TEST only.

## API changes

### Fee plan (admin only), changed

**`GET /api/ui/admin/merchants/{id}/fee-plan`** gains `card`, the same shape as each entry of `plans`:

```json
{
  "currentMode": "DIRECT",
  "vatRateBps": 0,
  "plans": [ ... unchanged: mobile money, current mode first ... ],
  "card": { "mode": "AGGREGATOR", "percentBps": 550, "minFee": 0, "custom": false,
            "platformDefault": { "percentBps": 550, "minFee": 0 } }
}
```

- `card.mode` is always `AGGREGATOR`. Don't show it; label the plan "Cards".
- `plans` is unchanged and is mobile money only. Label it "Mobile money" now that there are two kinds.

**`PUT /api/ui/admin/merchants/{id}/fee-plan/card`** with `{"percentBps": 500, "minFee": 300, "maxFee": null}`.
Same validation and error shape as the mode plans (`percentBps` 0 to 1000, `minFee` ≥ 0, `maxFee` ≥ `minFee` or
omitted). Returns the same body as the GET.

**`DELETE /api/ui/admin/merchants/{id}/fee-plan/card`** puts the card plan back on the platform default. Returns the
same body as the GET.

### Merchant accounting (`GET /api/ui/admin/merchants/{id}/accounting`), changed

`accounts[].product` can now be `MERCHANT_CARD` (with `mode` `AGGREGATOR`). It is queued when an admin turns
cards on (`cardsEnabled: true`), together with `MERCHANT_SETTLEMENT` if the merchant has none, so a DIRECT
merchant taking cards shows three accounts. Label it "Card (held)".

### Balances (admin and portal), changed

The balances list may now include a `MERCHANT_CARD` entry, at 0 until card money is booked (next phase). Show it
as "Card money held" if present; it is not available for payout. The settlement balance and "available for
payout" are unchanged.

### Payment detail, changed

A SUCCESSFUL card payment now has `feeAmount` and `vatAmount`, and `netAmount` (amount − fee − VAT), whatever the
merchant's mode. Card payments made before this change have none. `accounting` stays null for card payments for now.

## Errors
As for the mode plans: `400 VALIDATION_FAILED` with `fields` for `percentBps` and `minFee` out of range (under the
field); "maxFee must be at least minFee" is form-level. `404` for an unknown merchant.

## UI work
- Merchant settings, fee section (`lib/fee-plans.ts` or wherever the fee plan is read): two plans, "Mobile money"
  (as today) and "Cards". Show "Cards" when cards are enabled, or always with a note that it applies once they are.
  Same editor and the same AlertDialog confirm for "back to platform default".
- Merchant accounting card: the new `MERCHANT_CARD` row, like the others.
- Balances (admin merchant page and portal): a "Card money held" entry when present.
- Payment detail: fee and net for card payments, as for mobile money.

## Out of scope / notes
- Card money is not booked yet: no card bookings, releases, holdback or reserve figures. They come with the next
  phase (I) and its own brief.
- Card payments are still TEST only. Nothing here is a breaking change: `card` is a new field, and `plans` keeps
  its shape.
