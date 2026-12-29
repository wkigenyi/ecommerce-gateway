# Storefront connection: InvenTree plugin and storefront changes

Status (Dec 29, 2026): the gateway part (section 2) and the plugin (sections 3 and 4) are built. The storefront part
(section 5) is not. The plugin is `D:\projects\inventree-storefront-payments`; its README is the reference for its addresses.

## 1. What we want

- The details that connect a shop to the payment gateway are kept in InvenTree, by a plugin, one connection per
  InvenTree server (a business is an InvenTree server).
- Nothing is saved as working until it has been tested end to end.
- What the gateway accepts (currency, limits, ways to pay) is asked from the gateway, not written in code.
- An order in a currency the gateway does not take is never sent to it.

The plugin **replaces** the storefront's encrypted settings file for these details; there is one place for them.

### Today (storefront `8d7843b`)

- Settings, Payments saves the gateway address, API key, webhook secret and InvenTree token in an encrypted file on
  the storefront's server. It checks the key and token, but not the currency, the webhook URL or the webhook secret.
- `lib/sales/mobile-money-status.ts` fixes the currency (UGX) and the limits (500 to 5,000,000, for both ways to
  pay). Three components also compare with `"UGX"` directly: `checkout-view.tsx`, `mobile-money-fields.tsx` and
  `till-view.tsx`. The gateway's limits can be changed in its console, and the storefront would not know.

## 2. Gateway (built)

Both use the merchant's API key. The full description is in `merchant-integration.md`.

- `GET /api/v1/capabilities`: merchant code, TEST or LIVE, currencies, each way to pay with its limits and whether it
  is available now (and why not), the networks, and the state of the webhook URL.
- `GET /api/v1/webhooks/{id}`: how one webhook went. With `POST /api/v1/webhooks/test` it proves that the storefront
  received that very test and accepted its signature.

## 3. Plugin

A Python package in its own repository, `inventree-storefront-payments`, installed from the Plugins
page. It uses `SettingsMixin` and `UrlsMixin`, so **Enable URL integration** must be on in InvenTree's system settings.

### What it keeps

| Field | |
| --- | --- |
| `gatewayUrl` | https; http only for a local network address |
| `apiKey` | `mk_test_…` or `mk_live_…` |
| `webhookSecret` | `whsec_…` |
| `storefrontUrl` | the shop's public address |
| `accountName` | empty, or the last part of the webhook URL for a further business |
| `reader` | the InvenTree user whose token the storefront uses |
| `merchantCode`, `environment`, `testedAt`, `testedBy` | from the last test that passed |

### How it is kept safe

InvenTree's own plugin settings are not enough, as read in its source (1.6.0 dev):

- Any signed-in user can read a plugin's settings through InvenTree's API. Those marked `protected` come back as `***`.
- Any **staff** user can change a plugin's settings through the same API, without passing our checks.
- Values are stored as plain text in the database, and so in its backups. A value holds at most 2,000 characters.

So:

- The whole connection is one encrypted value (Fernet, from `cryptography`, which InvenTree already ships), with a key
  derived by HKDF from InvenTree's `SECRET_KEY`. It is stored in a `protected`, `hidden` setting, `CONNECTION`. A second
  one, `CANDIDATE`, holds a connection being tested. Refuse to save one that would not fit in 2,000 characters.
- Changing the setting by hand gives something that cannot be decrypted. The state is then `LOCKED`: payments are off,
  not simulated and not taken from other settings. The same happens if `SECRET_KEY` changes: enter the details again.
- Secrets are never shown again, only their last four characters. They are never logged.
- A database backup alone does not reveal the secrets. A backup together with `SECRET_KEY` does.

### Addresses

Under `/plugin/<slug>/`. Every one needs a signed-in user or token; check the right inside the plugin.

| | Who | |
| --- | --- | --- |
| `GET status/` | superuser | state, hints of the secrets, last test, never a secret |
| `POST connect/` | superuser | saves the details as the candidate and runs the checks; a blank secret keeps the current one |
| `POST test/` | superuser | runs the checks on the connection in use |
| `DELETE connection/` | superuser | removes it: payments are off |
| `GET connection/` | the `reader` only | what the storefront needs, secrets included, and the candidate's webhook secret while a test runs |

- The saved API key is only sent to the address it was entered for: a new address needs the key again.
- `reader` is inside the encrypted value on purpose. As an ordinary setting, any staff user could name themselves.
- Answer `GET connection/` with `Cache-Control: no-store`, and refuse it over http unless the address is local.
- States: `NOT_CONNECTED`, `CONNECTED`, `LOCKED`.
- Record who changed what and when (the last 10 changes or as many as fit, no secrets) in a third setting.

## 4. The checks

Run in this order. Each gives a plain sentence saying what to do. The candidate becomes the connection only when all
the required ones pass; otherwise the connection in use stays as it was.

| # | Check | How | If it fails |
| --- | --- | --- | --- |
| 1 | The gateway answers and accepts the key | `GET /api/v1/capabilities` | not saved |
| 2 | TEST or LIVE is what the person chose in the form | `environment` | not saved |
| 3 | The currency matches | InvenTree's `INVENTREE_DEFAULT_CURRENCY` is in `currencies` | not saved, and says both currencies |
| 4 | At least one way to pay is available | `paymentMethods[].available` | not saved, with the gateway's reason |
| 5 | The storefront can reach the plugin and use its token | the storefront answers `POST /api/sales/payments/connection-check` (section 5) | not saved |
| 6 | The token may do its work | the `reader` can view and change sales orders and stock | not saved, names the missing right |
| 7 | The gateway sends webhooks to this storefront | `webhook.url` equals `<storefrontUrl>/api/sales/payments/webhook[/<accountName>]`, and there is no `webhook.problem` | not saved, shows the address to set at the gateway |
| 8 | The webhook secret is the right one | `POST /api/v1/webhooks/test`, then `GET /api/v1/webhooks/{webhookId}` every second for up to 20 seconds until `DELIVERED` or `attempts` is above 0 | not saved; `lastResponseCode` 400 means the wrong secret |

- Warn, but save: a storefront user with more or fewer rights than it should have; a customer in InvenTree with another currency.
- Check 8 needs the storefront to know the new secret before it is in use. While a test runs (2 minutes at
  most) it checks **`webhook.test` events with the candidate's secret only**. If the current secret passed too, a wrong new
  one would go unnoticed. All other events are checked with the current secret only.
- The plugin does not set the webhook URL at the gateway: an API key cannot do that, and should not. A person sets it
  in the portal.

## 5. Storefront (`inventree-ui`)

1. **Read the connection from the plugin** with the InvenTree address and token the server already has. Keep it in
   memory for 60 seconds. If InvenTree cannot be reached, use the copy in memory for up to 10 minutes, then answer as
   *unavailable* (webhooks 503, so the gateway repeats them). Never write it to disk.
2. **Ask the gateway for its capabilities** when the connection is first used and every 5 minutes. Use them in place of
   `MOBILE_MONEY_CURRENCY`, `MOBILE_MONEY_MIN`/`MAX` and `CARD_MIN`/`MAX`, and remove the comparisons with `"UGX"` in the
   three components: pass the currencies down. If they cannot be read, use the last ones for up to an hour, then turn
   payments off.
3. **Before each payment**, compare the *order's* currency (a customer can have their own) and the amount with the
   limits. If it is not taken, do not offer that way to pay and say why. Do not convert amounts. The gateway still
   checks every request itself.
4. **When the gateway refuses** with `UNSUPPORTED_CURRENCY`, `AMOUNT_LIMIT_EXCEEDED`, `PAYMENT_METHOD_NOT_ENABLED` or
   `CARD_PAYMENTS_TEST_ONLY`, read the capabilities again at once: they have changed.
5. **`POST /api/sales/payments/connection-check`**, called by the plugin: body `{id, nonce}`. The storefront reads
   `GET connection/` with its own token and answers with an HMAC-SHA256 of
   `connection-check:<id>:<nonce>` under the webhook secret of the connection or candidate with that `id`. That proves it reads this very connection, without sending a secret. Limit it to a few calls a minute.
6. **Settings, Payments** keeps its place and look, but works through the plugin's addresses. It shows the checks one
   by one. If the plugin is missing or off, it says so and links to the Plugins page.

### What stays on the storefront's server

`INVENTREE_API_URL`, `INVENTREE_API_TOKEN` (the `reader`'s token) and `SHOP_BASE_URL`. Without the first two the
storefront cannot fetch the rest, or record a payment when nobody is signed in.

For **further businesses** it also needs each InvenTree server's address and token. The encrypted file keeps only that
list, edited under *Other businesses*; keys and webhook secrets leave it.

### Moving over

1. If the plugin is `NOT_CONNECTED` and the storefront has saved or environment settings, the Payments page offers
   **Move to InvenTree**: it sends them through `connect/`, so they pass the same checks.
2. Once the plugin has a connection it is the only source. The old `MOBILE_MONEY_*` variables are ignored, with one
   line in the log, and the saved copy is removed from the file.
3. While the plugin is not installed, the storefront works as today. Remove that in the release after.
4. When changing to another merchant's key, finish waiting payments and card refunds first: they belong to the old one.

## 6. Tests

- Plugin: each check failing alone leaves the old connection in use; a staff user cannot connect, read or name
  themselves reader; a changed setting gives `LOCKED`; no answer or log line holds a secret.
- Storefront: an order in another currency never reaches the gateway; a limit lowered at the gateway is followed within
  5 minutes, or at once after a refusal; a payment event signed with a candidate's secret is refused.
- Together, with a TEST key: wrong webhook secret, wrong webhook URL, InvenTree in USD, then a good connection and one
  paid order.

## 7. Order of work

1. Storefront reads capabilities (section 5, points 2 to 4). Useful without the plugin.
2. The plugin, with its checks.
3. The storefront reads the connection from the plugin, and the Payments page works through it.
4. A release later, remove the old settings.

## 8. To confirm

- The InvenTree version in production. The plugin was tested with 1.7.3 (`inventree/inventree:stable`).
