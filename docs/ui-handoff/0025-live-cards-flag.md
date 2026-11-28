# 0025: Say whether this gateway takes live card payments

Backend commit: see `git log` for "liveCardsAvailable" · Gateway restart needed: yes (done)

Corrects the standing note from brief 0011.

## Why
The merchant page's card note still says "Test payments only for now. Live checkout links don't offer card until
card accounting is in place." That is no longer true. Card accounting in Fineract is done (briefs 0017 to 0020),
and the Flutterwave adapter takes LIVE card payments (brief 0021). The one thing that keeps live checkout links
from offering card now is whether this gateway has Flutterwave's LIVE keys. The platform endpoint now says so.

## API changes

### `GET /api/ui/admin/platform` (admin), changed
New field **`liveCardsAvailable`** (boolean):

- `true`: Flutterwave is on with its LIVE secret key and webhook hash. Card is offered on TEST and LIVE keys.
- `false`: card is offered on TEST keys only. A LIVE request for it gets `422 CARD_PAYMENTS_TEST_ONLY`.

`cardsAvailable` is unchanged: whether the gateway has any card processor (the mock, or Flutterwave).

```json
{
  "merchantApiPerMinute": 120, "currency": "UGX", "minAmount": 500, "maxAmount": 5000000,
  "cardMinAmount": 500, "cardMaxAmount": 5000000,
  "cardsAvailable": true, "liveCardsAvailable": false
}
```

## Errors
None new.

## UI work
- `components/merchants/merchant-cards.tsx`, the note under "Take card payments on checkout links":
  - `liveCardsAvailable`: "Live and test card payments, through Flutterwave."
  - `cardsAvailable` but not `liveCardsAvailable`: "Test payments only: this gateway has no Flutterwave live keys
    yet. Live checkout links offer mobile money only."
  - neither: keep "This gateway has no card processor. The setting is saved but has no effect."
- Add `liveCardsAvailable` to the platform type in `lib/`.
- Never mention card accounting in this note. It is in place.
