# 0026: Merchant onboarding: contacts, first TEST key, approval for live

Backend commit: see `git log` for "test mode" · Gateway restart needed: yes

## Why
A new merchant starts in **test mode**: its first key is a TEST key, and it cannot have a LIVE key until an admin
approves it. Before this, a merchant could give itself a LIVE key on day one. Every merchant now also has a contact
email and phone, and is told by email and SMS about its account and its keys.

**Ship together:** creating a merchant without `contactEmail` and `contactPhone` is now refused. The current create
form stops working against the new gateway until it has both fields.

## API changes

### `POST /api/ui/admin/merchants` (admin), changed
Two new **required** fields: `contactEmail`, and `contactPhone` (a Ugandan mobile number in any usual form).

```json
{ "code": "demo-shop", "name": "Demo Shop", "contactEmail": "owner@demo.example", "contactPhone": "0772 123 456",
  "accountMode": "AGGREGATOR" }
```

The response has a new `testKey`, the merchant's first key. Like `webhookSecret`, it is shown **only here**:

```json
{ "merchant": { "...": "...", "contactEmail": "owner@demo.example", "contactPhone": "256772123456", "live": false },
  "webhookSecret": "whsec_...",
  "testKey": { "apiKey": { "id": "...", "environment": "TEST", "keyPrefix": "mk_test_ab12", "createdAt": "..." },
               "key": "mk_test_..." } }
```

### Merchant (admin list, detail, update), changed
New fields: `contactEmail`, `contactPhone` (both `null` only on merchants made before this), `live` (boolean),
`liveApprovedAt`, `liveApprovedBy` (`null` in test mode; `liveApprovedBy` is `"migration"` for merchants that already
had a working LIVE key).

- `PATCH /api/ui/admin/merchants/{id}` takes `contactEmail` and `contactPhone`. Leave out what does not change. They
  can be changed, not cleared.
- `GET /api/ui/admin/merchants` takes two new optional filters: `live=true|false` and `contactMissing=true|false`.

### `POST /api/ui/admin/merchants/{id}/go-live` (admin), new
No body. Approves the merchant for live payments, tells it by email and SMS, and returns the merchant. Doing it
again changes nothing. There is no way back to test mode: to stop a live merchant, suspend it.

### `POST …/api-keys` (admin and portal), changed
`{"environment":"LIVE"}` is refused while the merchant is in test mode (below). TEST keys are as before.

### `GET /api/ui/portal/merchant` (portal), new
```json
{ "id": "...", "code": "demo-shop", "name": "Demo Shop", "contactEmail": "owner@demo.example",
  "contactPhone": "256772123456", "live": false, "liveApprovedAt": null }
```
Read `live` from here, not from the sign-in response: it can change while the user is signed in.

### `GET /api/ui/admin/overview` and `GET /api/ui/portal/overview`, changed
New optional `environment=TEST|LIVE`: limits `totals` to it. Without it they are combined, as before. The other
numbers are not affected.

### Billing contacts, changed meaning
`GET`/`PUT …/billing-contacts` are the same, but a blank one no longer means "no reminder": the reminder goes to the
merchant's own contact email or phone.

### `GET /api/ui/admin/notifications`, new purposes
`MERCHANT_WELCOME`, `MERCHANT_LIVE`, `API_KEY_CREATED`, `API_KEY_REVOKED`, next to `INVOICE_REMINDER`. `invoiceId` is
null on them.

## Errors
- `422 LIVE_NOT_APPROVED`: a LIVE key for a merchant in test mode. Form-level; show the `detail`.
- `400 VALIDATION_FAILED` with `fields.contactEmail` / `fields.contactPhone`: under the field, on create and update.
- `400` with the same fields on `go-live`: the merchant has no contact details yet. Say to add them first.

## UI work
- **Create merchant sheet:** required Email and Phone (the `PhoneInput`). After creating, show the test key next to the
  webhook secret, once, labelled **"Test key: no real money moves"**.
- **Merchant page:** the contacts, editable; a "Test mode" or "Live" badge; an **Approve for live** button with an
  AlertDialog: "They will be able to create LIVE keys and take real payments. Check their documents, fees and payout
  details first." Where contacts are missing, a warning with a link to add them. Disable the LIVE key button in test
  mode and say why.
- **Merchant list:** the same badge, filters for Live / Test mode and "Contact details missing".
- **Portal, every page:** while `live` is false, a banner: "Test mode. Payments are simulated and no real money moves.
  LIVE keys become available once your account is approved."
- **Portal API keys page:** hide or disable "LIVE key" in test mode, with the same reason.
- **Everywhere a key or payment shows:** its TEST or LIVE badge.
- **Overviews:** a TEST / LIVE switch using `environment`, in place of "TEST and LIVE combined". Portal default: TEST
  while in test mode, LIVE after. Admin default: LIVE.
- **Billing contacts card:** hint "Leave blank to use the merchant's contact details", showing which those are.

## Out of scope / notes
- Messages never hold a key, only its prefix. Do not add an "email this key" action.
- Messages are sent only when an email or SMS provider is set under Settings; otherwise they are listed as `SKIPPED`.
