# 0018: Card money, releases and card terms

Backend commit: see `git log` for "phase I" · Gateway restart needed: yes

## Why
Card money is now booked (accounting design, sections 10.6 and 10.7). A card payment's money goes into the
merchant's card account (`MERCHANT_CARD`, brief 0017). Once a day the gateway **releases** what may be paid out to
the merchant's settlement account, where payouts take it as today. Two things stay behind:

- **Holdback:** the card money of the last *H* days, today included (default 2).
- **Reserve:** *R*% of the card money of the last *D* days (default 10% for 120 days), against chargebacks.

When the card account is overdrawn (after a chargeback, from phase J on), the gateway **covers** it from the
settlement account instead, at most what is available for payout. The defaults are placeholders until go-live;
admins can set each merchant's own **card terms**.

Card payments are still TEST only (until the Flutterwave adapter), so on a real gateway these figures stay at 0
for now. Everything below already works and can be shown.

## API changes

### Card money, new

**`GET /api/ui/admin/merchants/{id}/card-money`** (admin) and **`GET /api/ui/portal/card-money`** (merchant user,
its own):

```json
{
  "currency": "UGX",
  "balance": 6000,
  "holdback": 5000,
  "reserve": 1000,
  "releasable": 0,
  "owed": 0,
  "terms": {
    "terms": { "holdbackDays": 2, "reserveBps": 1000, "reserveDays": 120 },
    "custom": false,
    "platformDefault": { "holdbackDays": 2, "reserveBps": 1000, "reserveDays": 120 }
  },
  "recent": [
    { "key": "rl-20261127-AaIC_We3ffKmQqy-WeoY5Q", "kind": "CARD_RELEASE", "valueDate": "2026-11-27",
      "amount": 9000, "status": "POSTED", "postedAt": "2026-11-27T21:10:04Z" }
  ]
}
```

- `balance`: what the card account holds now (live: booked plus not booked yet). Negative when overdrawn.
- `holdback`, `reserve`: what must stay of it. `releasable`: what the next daily release would move.
- `owed`: when overdrawn, what the merchant owes; it is covered from its settlement balance as that allows.
- `recent`: the latest 30 releases (`CARD_RELEASE`, card to settlement) and covers (`CARD_COVER`, settlement to
  card), newest first. `status`: `PENDING`, `HALF_WAY` (taken out of one account, not yet put into the other: it
  should clear within minutes; over 2 hours it shows in the reconciliation report), `POSTED`, or `DEAD`.
- The next release runs shortly after midnight (Kampala).

### Card terms (admin only), new

**`GET /api/ui/admin/merchants/{id}/card-terms`** returns the `terms` object above.

**`PUT /api/ui/admin/merchants/{id}/card-terms`** with `{"holdbackDays": 7, "reserveBps": 500, "reserveDays": 90}`
(all three required) sets the merchant's own. Returns the same body as the GET.

**`DELETE /api/ui/admin/merchants/{id}/card-terms`** goes back to the platform's. Returns the same body as the GET.

`reserveBps` is basis points (500 = 5%). A change applies from the next release; nothing already released comes
back.

### Balances and statement, changed

- The `MERCHANT_CARD` entry of the balances list now moves: card payments in (less fee and VAT), releases out,
  covers in. The settlement balance gains each release and loses each cover.
- `GET .../statement?product=MERCHANT_CARD` lists the card payments (`kind: CARD_PAYMENT`, `provider:
  FLUTTERWAVE`). Releases and covers are not statement lines (like payouts); they are in `card-money.recent`.

### Payment detail, changed

A LIVE card payment's `accounting.kind` is `CARD_PAYMENT`, booked on `MERCHANT_CARD`, like a mobile money one on
its account.

## Errors
Card terms: `400 VALIDATION_FAILED` with `fields` for `holdbackDays` (1 to 60), `reserveBps` (0 to 5000) and
`reserveDays` (0 to 365), under each field. `404` for an unknown merchant.

## UI work
- Merchant page (admin), when cards are enabled: a "Card money" card with held, holdback, reserve, next release
  and owed (only when > 0, as a warning), the recent releases and covers, and "Card terms" (an edit sheet with the
  three fields and "back to platform default" behind an AlertDialog confirm).
- Portal: the same "Card money" card, read-only, with the terms explained in a sentence ("Card payments become
  available for payout after 2 days; 10% is kept for 120 days against chargebacks").
- Statement: `MERCHANT_CARD` as a product filter option, labelled "Card".

## Out of scope / notes
- Refunds and chargebacks come in phase J (they are what lowers the card balance or overdraws it).
- Nothing here is breaking: all new endpoints and fields.
