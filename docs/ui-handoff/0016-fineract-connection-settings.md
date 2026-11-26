# 0016: Fineract connection under Settings

Backend commit: see `git log` for "Fineract connection" · Gateway restart needed: yes
Adds to 0015 (Settings page). Corrects one detail of 0015: problem bodies carry their text in `detail`
(RFC 9457), not `message`.

## Why
Fineract (the books) may run somewhere else than the gateway, so its connection can now be changed from the
console: address, tenant, user name, password and timeouts. An admin can **test** a connection first and see
the Fineract version, whether it accepts the user, and whether it holds the same books. Saving is refused when
the test fails. Each field comes with what changing it means.

## API changes
All under `/api/ui/admin/settings/fineract` (admin role, as 0015). New.

### `GET /api/ui/admin/settings/fineract`

```json
{
  "enabled": true,
  "source": "CONSOLE",
  "connection": { "baseUrl": "https://books.example.com/fineract-provider/api/v1", "tenant": "default",
                  "username": "gateway", "passwordSet": true, "connectTimeoutSeconds": 5,
                  "readTimeoutSeconds": 30 },
  "updatedAt": "2026-11-26T18:10:00Z",
  "updatedBy": "admin",
  "environment": { "baseUrl": "http://localhost:8090/fineract-provider/api/v1", "tenant": "default",
                   "username": "mifos", "passwordSet": true, "connectTimeoutSeconds": 5, "readTimeoutSeconds": 30 },
  "tenantZone": "Africa/Kampala",
  "setUp": { "ready": true },
  "fields": [
    { "key": "baseUrl", "label": "Address", "secret": false, "impact": "Where the books are, … refused." },
    { "key": "password", "label": "Password", "secret": true, "impact": "Stored encrypted; never shown again. …" }
  ],
  "impact": "A change applies at once: … Other gateway instances switch within 30 seconds."
}
```

- `enabled`: `FINERACT_ENABLED`, a start-up setting, read-only. When false, say so at the top ("Fineract is off:
  nothing is booked. A connection saved here is used once it is turned on.") and keep the form usable.
- `source`: `CONSOLE` (an admin's connection, with `updatedAt`/`updatedBy`) or `ENVIRONMENT` (the
  `FINERACT_*` values). `environment` is what "Back to the environment" would use.
- The password is never sent: only `passwordSet`.
- `setUp.ready`: set-up has succeeded against the connection in force (absent when Fineract is off);
  `setUp.lastError` explains a failure. Show it as a status line ("Connected, set up" / the error).
- `fields`: one per form field, in order, with `label` and `impact`. Show each `impact` under its field. Show
  the top-level `impact` once above the Save button.
- `tenantZone`: read-only (`FINERACT_TENANT_ZONE`), shown under the form.

### `POST /api/ui/admin/settings/fineract/test`
Body: the form's entries. `password` empty or absent = the password in force.

```json
{ "baseUrl": "https://books.example.com/fineract-provider/api/v1", "tenant": "default",
  "username": "gateway", "password": "", "connectTimeoutSeconds": 5, "readTimeoutSeconds": 30 }
```

Answers a report and changes nothing:

```json
{
  "passed": true,
  "version": "1.16.1",
  "checks": [
    { "item": "SERVER",     "status": "OK",   "message": "The server answers" },
    { "item": "SIGN_IN",    "status": "OK",   "message": "Signed in as gateway on tenant default" },
    { "item": "VERSION",    "status": "OK",   "message": "Fineract 1.16.1" },
    { "item": "CHART",      "status": "WARN", "message": "2 of the gateway's 21 ledger accounts are missing (…). Set-up creates them." },
    { "item": "SAME_BOOKS", "status": "OK",   "message": "The same books: the merchant accounts the gateway opened are there (3 checked)" }
  ],
  "checkedAt": "2026-11-26T18:09:41Z"
}
```

- `status`: `OK`, `WARN` (may be saved; tell the admin) or `FAIL` (can't be saved). `passed` is false when
  anything FAILed. A failed sign-in ends the report there (no VERSION/CHART/SAME_BOOKS rows).
- `version` may be absent: the server hid it. That is a WARN, not a failure.
- SAME_BOOKS FAIL is the important one: "These are different books: …". Show it prominently.

### `POST /api/ui/admin/settings/fineract/test-environment`
No body. The same report for the environment's connection, as "Back to the environment" would test it.

### `PUT /api/ui/admin/settings/fineract`
Body as for `test`. Re-runs the test; saves only if it passes. Answers `{ "settings": <GET body>, "report":
<report> }`.

### `DELETE /api/ui/admin/settings/fineract`
Back to the environment's connection, after the same test. Answers as `PUT` (`report` absent when the
environment was already in force).

### `GET /api/ui/admin/settings/fineract/changes?limit=`
Newest first. Never contains the password.

```json
[ { "id": "…", "action": "SAVED", "changes": { "baseUrl": ["http://old/…", "https://books.example.com/…"],
    "readTimeoutSeconds": [30, 45] }, "passwordChanged": true, "fineractVersion": "1.16.1",
    "changedBy": "admin", "changedAt": "2026-11-26T18:10:00Z" } ]
```

`action` is `SAVED` or `RESET`; `changes` maps a field to `[old, new]`.

### `GET /api/ui/admin/settings` (0015) — changed
The `environment` list no longer has the Fineract address, tenant, user and password rows (they are on this
page now). It still has "Fineract" (`FINERACT_ENABLED`) and gains "Fineract tenant time zone"
(`FINERACT_TENANT_ZONE`), both read-only.

## Errors
| Status | `code` | Where |
|---|---|---|
| 400 | `VALIDATION_FAILED`, `fields.baseUrl` / `tenant` / `username` / `connectTimeoutSeconds` / `readTimeoutSeconds` | Under the field. Address: absolute http(s); tenant: letters, digits, `-`, `_`; timeouts 1–60 and 5–300 s. |
| 422 | `CONNECTION_CHECK_FAILED` | Save or back-to-environment refused; `detail` lists the failed checks. Form level. Best shown with the report from a fresh Test. |

## UI work
- New section **Fineract** in the Settings rail (under "Platform settings", after Checkout and cards). Remove
  nothing else; the Accounting environment group shrinks to the two read-only rows.
- Top: status line from `setUp` and `enabled`, and "From the console, changed by {updatedBy}, {when}" or "From
  the environment".
- **Form** (inline in the card, as the rest of Settings): Address, Tenant, User name, Password (type password,
  placeholder "Set, leave empty to keep" when `passwordSet`, never prefilled), Connect timeout, Read timeout.
  Each field's `impact` under it as muted text.
- Buttons: **Test connection** (secondary) shows the report as a checklist (icon per status, message; the
  version as a badge, "Fineract 1.16.1"). **Save** (primary) is enabled only after a Test of the current entries
  passed; editing any field again requires a new Test. Show the general `impact` next to Save, and confirm with an
  AlertDialog when the address or tenant changes: "Point the gateway at {address}, tenant {tenant}? Bookings go
  there from now on."
- **Back to the environment** (only when `source` is CONSOLE): run `test-environment` first and show its report in
  the confirm dialog; the confirm button is disabled if it didn't pass.
- **History**: a small list under the form from `changes`: action, changed fields with old → new, "password
  changed" when true, the Fineract version, who and when.
- Never log or echo the password field; clear it after a save.

## Out of scope / notes
- `FINERACT_ENABLED` and the tenant time zone stay in the environment (shown read-only).
- Moving the gateway to *different* books is refused by design; it needs merchant accounts re-opened there.
- The test reaches out from the gateway's server to the address typed; only admins can call it.
