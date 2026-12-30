# 0029: Test payments in balances and statements

Backend commit: the commit that adds this brief · Gateway restart needed: yes

## Why
Before go-live, operators and merchants need to see statements, balances, invoices and payouts working. On a test
installation (`BOOK_TEST_PAYMENTS=true`) TEST payments now count in all of them, as LIVE ones do. Several screens say
that TEST payments are not included, which is wrong there.

## API changes

### `GET /api/ui/portal/merchant`, changed (portal)
### `GET /api/ui/admin/platform`, changed (admin)
Both gain `testPaymentsBooked` (boolean). False on a normal installation: nothing changes. True on a test
installation.

```json
{"id": "...", "code": "SHOP-1", "name": "Shop", "contactEmail": "...", "contactPhone": "...", "live": false,
 "testPaymentsBooked": true}
```

No other shape changes. With it true:
- `GET /api/ui/portal/statement`, `/portal/balances`, `/portal/card-money`, invoices, payouts and the admin equivalents
  include TEST payments. Merchants still in test mode have statements.
- A payment's `accounting` (admin) is filled for TEST payments; `booked` on refunds and disputes is true.
- Merchants with overdue fees are refused new TEST payments too.

## Errors
`402 BILLING_BLOCKED`: the text now names the key's environment ("New TEST payments are blocked: ..."). LIVE text is
unchanged.

## UI work
Read the flag; when it is true:
- **Portal > Statement** (`app/(console)/portal/statement/page.tsx`, `components/accounting/statement-view.tsx`): info
  "One line per successful payment: its fee and what it added to your balance. Test payments are included for now."
  Empty: "No successful payments yet."
- **Portal home, balance and statement:** a quiet note, "Test balance: no real money." It must be plain to a merchant
  that this money is not owed to them.
- Show statement, balances, payouts and invoices to merchants in test mode, if any of them is hidden or replaced by
  "Your account opens shortly; LIVE payments show here" (`app/(console)/portal/page.tsx`).
- **Admin:** a note on Payouts and the merchant's Balance card, "Test installation: balances include test payments. Do
  not send real money." Drop "LIVE" from the balance, invoice and billing help texts there.
- `lib/card-actions.ts` already follows `booked`.

When it is false, keep today's texts.

## Out of scope / notes
- The setting is an environment variable of the gateway, not something admins switch in the console.
- There is no TEST/LIVE filter on statements or balances: production never has test money in them.
