# 0028: Ledger accounts: the list for the accountant

Backend commit: see `git log` for "ledger accounts" · Gateway restart needed: yes

## Why
The accountant creates the ledger (GL) accounts in Fineract. Admins see which accounts the gateway needs, what each
is for, and whether Fineract has it. Outside local development the gateway no longer creates them.

This can ship after the gateway: the current console keeps working.

## API changes

### `GET /api/ui/admin/settings/fineract/accounts` (admin), new
Reads Fineract at that moment, so **Check again is the same GET**. It changes nothing and does not start set-up:
the gateway looks again by itself every minute. It can take as long as the connection's timeouts when Fineract
does not answer. No parameters, no CSV version.

```json
{ "state": "READ", "checkedAt": "2026-12-29T20:10:00Z", "gatewayCreatesMissing": false,
  "counts": { "total": 29, "required": 26, "present": 26, "missing": 1, "wrongType": 1, "warnings": 1, "unknown": 0,
              "stopsSetUp": 2 },
  "accounts": [
    { "code": "1100", "name": "MTN MoMo collection wallet", "type": "ASSET",
      "purpose": "Money customers paid by MTN MoMo that sits in our MTN collection wallet.",
      "use": "BOOKED", "required": true, "usedBy": ["MTN payments for aggregator merchants", "…"],
      "usage": "DETAIL", "manualEntriesNeeded": true, "status": "PRESENT", "nameDiffers": true,
      "inFineract": { "name": "Cash at MTN", "type": "ASSET", "usage": "DETAIL", "disabled": false,
                      "manualEntriesAllowed": true } },
    { "code": "4900", "name": "Other income", "type": "INCOME", "purpose": "…",
      "use": "REQUIRED_BY_FINERACT", "required": true, "usedBy": [], "usage": "DETAIL", "manualEntriesNeeded": false,
      "status": "MISSING", "statusMessage": "Not in Fineract yet. Create it with this code and type.",
      "nameDiffers": false } ] }
```

Null fields are left out. All 29 accounts are always there, in code order.

| `state` | Meaning | |
|---|---|---|
| `READ` | Fineract was read. | no `message` |
| `OFF` | `FINERACT_ENABLED` is false. | For all of these: `message` says why, every |
| `NOT_CONFIGURED` | No address or user name. | account is `UNKNOWN`, and the list is still |
| `UNREACHABLE` | No answer. | worth showing and downloading. The HTTP |
| `SIGN_IN_REFUSED` | Wrong user name or password. | status is 200. |
| `NOT_ALLOWED` | The user may not read the chart of accounts. | |
| `ERROR` | Any other answer from Fineract. | |

| account `status` | Meaning | Bookings |
|---|---|---|
| `PRESENT` | Fine. | |
| `MISSING` | No account with this code. | wait if `required` |
| `WRONG_TYPE` | The code belongs to an account of another type. | wait if `required` |
| `DISABLED` | Disabled in Fineract. | go on (warning) |
| `HEADER` | A header, not a detail account. | go on (warning) |
| `NO_MANUAL_ENTRIES` | Manual entries are off, and the gateway needs them here. | go on (warning) |
| `UNKNOWN` | Fineract was not read. | |

- An account has one status, the first that applies in the order wrong type, disabled, header, no manual entries.
  `inFineract` has the rest. `statusMessage` says what to do and can be shown as it is.
- With a warning, the gateway's journal entries (card settlements, statements) to that account fail when it is
  disabled or refuses manual entries. Payments and merchant balances are not affected.
- `counts.stopsSetUp`: required accounts that are missing or of the wrong type. `counts.missing` and
  `counts.wrongType` include optional ones. Above 0 on a new installation, bookings and new merchant accounts wait.
  A gateway that was already set up when an account disappeared keeps going until its next restart; `setUp.ready` on
  `GET /api/ui/admin/settings/fineract` says whether it is waiting.
- `nameDiffers`: Fineract has another name for the code (upper and lower case ignored). That is allowed, accounts
  are matched by code, but the code may have been in use for something else. Show both names.
- `use`: `BOOKED` (see `usedBy`); `REQUIRED_BY_FINERACT` (2900, 4900, 5300: Fineract's savings products must name
  one, the gateway never books to it); `RESERVED` (2210, 3100, 5200: part of the chart, nothing books to it yet).
- `required` is false for the three `RESERVED` accounts. They are optional: bookings never wait for them.
- `usage` is always `DETAIL`. `manualEntriesNeeded` is true for eight accounts; for the others the accountant may
  choose.
- `gatewayCreatesMissing`: local development only. The gateway then adds missing accounts by itself.

### `GET /api/ui/admin/merchants/{id}/accounting`, new text
While required accounts are missing, `setupReady` is false and `setupError` reads: "3 of the gateway's 26 required ledger
accounts are missing in Fineract (1120, 1310, 1950). Settings > Fineract lists them. Bookings wait until the accountant has
corrected this in Fineract, then continue by themselves." `setUp.lastError` on the Fineract settings is the same text.

### `POST /api/ui/admin/settings/fineract/test`, changed
The `CHART` check also warns about accounts of the wrong type, and no longer says that set-up creates missing ones.
It is still only a warning, so the connection can be saved.

## Errors
None of its own: problems with Fineract come back as `state`. `401` and `403` as on every admin endpoint.

## UI work
- **Settings > Fineract**, new card **Chart of accounts**: "24 of 26 required accounts are ready" at the top (`required`
  minus `stopsSetUp`), with `checkedAt`, **Check again** and **Download CSV**.
- Group by `type`; inside a group, accounts that need work first; a missing optional one is not a
  problem, so give it a neutral "Optional" badge and no warning. Per account: code, name, status badge, purpose,
  `usedBy`; `statusMessage` when present; Fineract's name (and type) when `nameDiffers` or `WRONG_TYPE`.
- When `use` is not `BOOKED`, say so in place of `usedBy`: "Fineract requires it; the gateway never books to it" or
  "Nothing is booked to it yet".
- For `state` other than `READ`: show `message` above the list, statuses as "Not checked", no "ready" count.
- After the last missing required account is added: "Bookings start within a minute."
- CSV: code, name, type, required, usage, manual entries needed, purpose, used by, status, name in Fineract.
- Merchant page, accounting card: link `setupError` to Settings > Fineract when `setupReady` is false.
- No action to create accounts. Files: `lib/` for the Fineract settings, and that settings section.

## Out of scope / notes
- Accounts are created only in Fineract.
