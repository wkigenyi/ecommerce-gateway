# 0015: Settings page in the admin console

Backend commit: see `git log` for "platform settings" · Gateway restart needed: yes

## Why
Admins can now change a few platform settings (payment limits, checkout and card timings, the default merchant
API limit) from the console, and they apply at once, without a deploy or restart. Everything else the gateway
runs on is shown read-only, so an admin can see what is in force without being able to change it. Secrets are
shown only as set or not set.

## API changes
All under `/api/ui/admin/settings` (admin role; same UI client token and `X-UI-User` as the other admin calls).
New.

### `GET /api/ui/admin/settings`

```json
{
  "settings": [
    {
      "key": "payments.max-amount",
      "group": "LIMITS",
      "unit": "UGX",
      "description": "Mobile money: largest payment. A merchant's own maximum can only be lower.",
      "value": 3000000,
      "environmentDefault": 5000000,
      "overridden": true,
      "envVar": "PAYMENT_MAX_AMOUNT",
      "min": 1,
      "max": 100000000,
      "updatedAt": "2026-11-26T17:40:12Z",
      "updatedBy": "admin"
    },
    {
      "key": "checkout.default-expiry",
      "group": "CHECKOUT",
      "unit": "SECONDS",
      "description": "How long a checkout link takes new payments when the merchant doesn't say",
      "value": 900,
      "environmentDefault": 900,
      "overridden": false,
      "envVar": "CHECKOUT_DEFAULT_EXPIRY",
      "min": 60,
      "max": 86400
    }
  ],
  "environment": [
    { "group": "GATEWAY", "label": "Payer page address", "envVar": "CHECKOUT_PUBLIC_BASE_URL", "secret": false,
      "value": "http://localhost:3100/pay", "set": true,
      "reason": "Where the gateway connects or is reached; a wrong value takes it down." },
    { "group": "SECURITY", "label": "Web UI client token", "envVar": "UI_CLIENT_TOKEN", "secret": true,
      "set": true, "reason": "A secret: kept out of the database and the console." }
  ]
}
```

- `settings`: the nine that may be changed, in a fixed order. Groups: `LIMITS`, `CHECKOUT`.
- Every `value` is a whole number in its `unit`: `UGX`, `COUNT`, `SECONDS` or `PER_MINUTE`. Show seconds as
  minutes/hours where that reads better (900 → "15 minutes"), but send seconds back.
- `environmentDefault`: what applies without an override. `overridden` false means the default is in force;
  `updatedAt` / `updatedBy` are present only when overridden.
- `min` / `max`: the hard bounds; use them on the input.
- `environment`: read-only rows. Groups: `GATEWAY`, `PAYMENTS`, `PROVIDERS`, `ACCOUNTING`, `BILLING`, `PAYOUTS`,
  `SECURITY`. `value` is absent for a secret and for anything not set; `envVar` is absent for the one row that
  has no variable (Currency). `reason` says why it can't be changed here.

### `PUT /api/ui/admin/settings/{key}`
Body `{"value": 3000000}`. Answers the setting, in the shape above. Setting the value already in force changes
nothing (no history entry).

### `DELETE /api/ui/admin/settings/{key}`
Back to the environment default. Answers the setting.

### `GET /api/ui/admin/settings/changes?key=&limit=`
Newest first, every change ever made; `key` narrows to one setting, `limit` 1 to 500 (default 100).

```json
[
  { "id": "…", "key": "payments.max-amount", "oldValue": 3000000, "defaultValue": 5000000,
    "changedBy": "admin", "changedAt": "2026-11-26T17:45:00Z" },
  { "id": "…", "key": "payments.max-amount", "newValue": 3000000, "defaultValue": 5000000,
    "changedBy": "admin", "changedAt": "2026-11-26T17:40:12Z" }
]
```

A missing `oldValue` or `newValue` means the environment default (`defaultValue`, as it was then): the first
row above is a reset.

### `GET /api/ui/admin/platform` — unchanged shape
Now returns the values in force, overrides included. The merchant screens that show "platform default" next to
a merchant's own limits need no change; they just reflect what Settings says.

## Errors
| Status | `code` | Where |
|---|---|---|
| 400 | `VALIDATION_FAILED` with `fields.value` | Outside `min`..`max`, or no value. Under the field. |
| 400 | `VALIDATION_FAILED`, no `fields` | A smallest payment above the largest (either side changed, or a reset that would cause it). Form level: show the `message`, e.g. "The smallest card payment (2000) can't be more than the largest (1000)". |
| 404 | `NOT_FOUND` | Unknown key. |

## UI work
- New page **Settings** (`/admin/settings`), last in the admin sidebar.
- **Editable settings**, one card per group ("Limits", "Checkout and cards"). Per row: the description, the value
  in force with its unit, and either "Default (from `ENV_VAR`)" or "Changed by {updatedBy}, {when} · default
  {environmentDefault}". An Edit action opens a small sheet with one number input (bounded by `min`/`max`; for
  seconds, a number plus a minutes/hours unit picker is fine) and Save. Overridden rows get "Reset to default",
  confirmed with an AlertDialog: "Go back to {environmentDefault}? This applies to new payments at once."
- Amount changes apply to new payments only; say so under the Limits card. Changing a timeout applies to
  payments already waiting too (they are measured from when they started), so say that under Checkout.
- **History**: a "History" link or tab showing `changes` as a list (setting, old → new, who, when), "default"
  where a value is missing. Optional filter by setting.
- **Environment (read-only)**: below, grouped as in `environment`, a plain table: label, value (or "Set" / "Not
  set" badge for secrets; "Not set" for empty non-secrets), variable name in mono, and the `reason` as muted text
  or a tooltip. No edit controls at all.
- `lib/`: types for the four endpoints; reuse the merchant forms' handling of `fields` errors.

## Out of scope / notes
- Fee plan defaults stay environment-only for now; they already show on each merchant's fee plan as the
  platform default. Billing and payout defaults also stay environment-only and are in the read-only list.
- Merchant users never see this page; the endpoints are admin-only.
- With several gateway instances, others pick up a change within 30 seconds. Nothing to show for that.
