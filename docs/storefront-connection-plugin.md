# Storefront connection: InvenTree plugin

Status (Dec 29, 2026): built and pushed. Plugin 0.2.0 (`ac84113` of `wkigenyi/inventree-storefront-payments`) and the
storefront (`5fdb333` of `wkigenyi/inventree-reui`) work together; neither works with the other's older version.
The plugin's README is the reference for its addresses, rights and answers. This file says what was decided and why.

## 1. What we want

- The details that connect a shop to the payment gateway are kept in InvenTree, by a plugin, one connection per
  InvenTree server (a business is an InvenTree server).
- Nothing is saved as working until it has been tested end to end.
- What the gateway accepts (currency, limits, ways to pay) is asked from the gateway, not written in code.
- An order in a currency the gateway does not take is never sent to it.

## 2. Design

The hosted storefront lets people choose their InvenTree server when they sign in. It has no main server, no token of
its own and no disk. So it keeps no payment settings, and the keys never reach it:

1. **Asking for a payment.** The storefront calls the plugin's `gateway/` as the person signed in. The plugin checks
   their rights and the order, then asks the gateway with the merchant's key.
2. **Hearing the result.** The gateway sends its webhook to the plugin on InvenTree, not to the storefront. The plugin
   checks the signature and queues the report.
3. **Recording it.** InvenTree's background worker calls the storefront's `/api/sales/payments/report` with an API token
   that is deleted as soon as the storefront has answered. The storefront asks the gateway through the plugin, and records the payment.

In 0.1 the storefront fetched the keys from the plugin with a fixed token and received the webhooks itself. That
needed one main InvenTree server and settings on the storefront's host. **Do not install 0.1 (`0e353ca`).**

## 3. Gateway

Both use the merchant's API key. The full description is in `merchant-integration.md`.

- `GET /api/v1/capabilities`: merchant code, TEST or LIVE, currencies, each way to pay with its limits and whether it
  is available now (and why not), the networks, and the state of the webhook URL.
- `GET /api/v1/webhooks/{id}`: how one webhook went. With `POST /api/v1/webhooks/test` it proves that the plugin
  received that very test and accepted its signature.

An API key cannot set the webhook URL, and should not. A person sets it for the merchant.

## 4. What it needs to run

- **InvenTree 1.7.3**, the version the plugin was tested with, with **Enable URL integration** on.
- **A public https address for InvenTree.** The gateway refuses internal addresses for live webhooks.
- **InvenTree's background worker.** It records the payments. Reports that come while it is stopped wait for it.
- **A user that payments are recorded as**, not a superuser, with rights on sales orders (view, add, change, delete) and
  stock (view, change). It needs no token.

Without a shared (redis) cache InvenTree has a single worker process. A storefront that waited, inside a report, for
InvenTree to ship stock would wait for that same worker. So it answers `202` when a sale is paid but not finished, and
the plugin sends the report again. Do not record payments inside the webhook request instead: 16 payments at once
blocked InvenTree's request threads.

## 5. Going live

1. Update the gateway: it must have the two calls in section 3.
2. Install the plugin, from the storefront's **Plugins**, **Install plugin**, **Git repository**, or in InvenTree:
   - Package name: `inventree-storefront-payments`. Without it InvenTree does not add the plugin to its plugins file.
   - URL: `git+https://github.com/wkigenyi/inventree-storefront-payments.git@ac84113cb48dab140db70a6be39c05ec546291db`
3. Activate it, switch on **Enable URL integration**, and restart InvenTree and its worker.
4. Add UGX to **Supported currencies** and make it the default currency.
5. Create the user described in section 4.
6. Set the merchant's webhook URL at the gateway to `https://<inventree>/plugin/storefront-payments/webhook/`.
7. In the storefront's **Settings**, **Payments**, enter the details and test them. They are saved only if every check passes.
8. Make one small payment with a TEST key before changing to a live one.

When changing to another merchant's key, finish waiting payments and card refunds first: they belong to the old one.

## 6. Tested together

With InvenTree 1.7.3, a TEST key and a production build of the storefront, on one computer over http: connecting with
good and wrong details, rights, limits, forged reports, refunds, till sales, 16 payments at once, the worker stopped, and
the storefront down for two minutes. Each payment was recorded once.

**Not tested:** https and a reverse proxy in front of InvenTree, redis with several workers, several InvenTree servers on
one storefront, and the plugin's retries after the first few.

## 7. Known problem

InvenTree 1.7.3 replaces a user's token when the same user signs in again under the same token name, and the storefront
gives no name. So signing in on a second device ends the first session. Until that is fixed, give each device its own user.
