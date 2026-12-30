# 0030: TEST or LIVE on card disputes

Backend commit: the commit that adds this brief · Gateway restart needed: yes

## Why
A dispute's TEST/LIVE badge was worked out from `booked`. On a test installation (0029) TEST disputes are booked too,
so the badge had to be left out there.

## API changes
Every dispute gains `environment`: `"TEST"` or `"LIVE"`, the payment's. Always present, for old disputes as well.

- `GET /api/ui/admin/disputes`, `GET /api/ui/admin/disputes/{id}`, `POST /api/ui/admin/disputes/{id}/resolve`
- the disputes in a card payment's refunds and disputes, and `POST /api/ui/admin/payments/{id}/disputes`
- `GET /api/ui/portal/disputes`

```json
{"id": "...", "paymentId": "...", "amount": 2000, "status": "OPEN", "booked": true, "environment": "TEST"}
```

## Errors
None new.

## UI work
Take the badge from `environment`, on every installation, and show it again for booked disputes. Keep `booked` only for
"not booked" texts. Files: `lib/cards.ts`, `components/cards/disputes-view.tsx`.

## Out of scope / notes
Refunds are unchanged: they are only shown on their payment, which has its own `environment`.
