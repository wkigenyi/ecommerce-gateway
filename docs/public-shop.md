# Public online shop: specification

Status (Jan 1, 2027): agreed in outline. Step 1 is built and tested, not released: the plugin's catalogue (its branch
`public-catalogue`), the staff app's switch (`online-shop-switch`) and the shop site up to the cart (`inventree-shop`).
Of step 2 the plugin's part (orders, holds, payment) and the shop's checkout and order page, and the
gateway's limit per phone number, are built and tested too. The staff app tells online orders apart: a sign and a filter in its list, and the buyer, the delivery and the hold on the order.
Of step 3, tracking, emails to buyers and the delivery areas in the staff app are built. Section 11 lists the choices still to confirm. How to release it: `docs/public-shop-go-live.md`.

## 1. What we want

- Anyone can visit a business's shop, browse, buy and pay **without signing in**.
- Products, prices and stock come from that business's InvenTree. Nothing is kept twice.
- **One shop per business**, and one InvenTree server per business. A marketplace of many sellers is not in scope.
- The staff app (`inventree-ui`) stays as it is for staff, including its own Ecommerce mode.

## 2. Design

```
Shopper ── public shop site ── plugin in InvenTree ── payment gateway
              (new)            (storefront-payments,     (as today)
                                   extended)
```

| Part | Does | Never has |
| --- | --- | --- |
| **Shop site** (new, Next.js) | Pages, search, cart, checkout form, order page | An InvenTree token, the gateway's key |
| **Plugin** (`inventree-storefront-payments`, next version) | Chooses what is public, sets prices, creates orders, holds stock, asks for payment | |
| **Gateway** | Takes the payment on its own page, reports it | Products, stock or InvenTree access |
| **Staff app** | Records payments on orders, fulfils them, as today | |

**Why the InvenTree access is not kept in the gateway.** A break-in there would open every merchant's InvenTree as well
as their payments; browsing would load the service that takes money; and the gateway also serves merchants without
InvenTree. The plugin runs inside InvenTree, so it needs no stored login at all.

**Why not a read-only InvenTree user for the shop.** The right to view parts also shows cost ranges, minimum stock and
internal notes. Product images need a login too.

## 3. What is public

A part is in the shop only if it is active, salable, not a template, has a sale price in the shop's currency (converted
as the staff app does), **and is tagged `shop`**. The tag is needed because the till sells every salable part, and not all
of those belong online. The staff app gets a switch, **Show in online shop**, for one part or many.

Only these fields leave InvenTree. It is a list of what is allowed, so a new InvenTree field is never published by
accident:

- id, name, description, category, units, main image and thumbnail
- sale price and quantity prices
- availability: `IN_STOCK`, `LOW` with the number left (5 or fewer), or `OUT`. Exact stock levels are not shown.

Never: IPN, cost, suppliers, stock locations, minimum stock, notes, attachments, parameters.

## 4. Plugin addresses

Under `/plugin/storefront-payments/shop/`. All answer `404` while the shop is off.

| | Who | |
| --- | --- | --- |
| `GET info/` | public | name, currency, delivery areas and fees, pickup, contact details |
| `GET products/` | public | search, category, sort, page |
| `GET products/{id}/` | public | one product |
| `GET images/{id}/` | public | the main image of a published part, and nothing else in media |
| `POST quote/` | shop key | prices a cart |
| `POST orders/` | shop key | places an order; answers with the payment page's address |
| `GET orders/{token}/` | shop key | the order for its buyer |
| `POST orders/{token}/pay/` | shop key | a new payment page, when the first ran out |
| `GET`, `PUT settings/` | superuser | section 8 |

**The shop key** is a random secret made by the plugin and set on the shop site's server. It gives no access to InvenTree
data. It proves that a call comes from the shop site, so the plugin can believe the visitor's address the site passes on.
Without it, every shopper would seem to come from the site's own address, and anyone could script orders.

InvenTree allows strangers 20 requests a minute per address. The public addresses need their own, higher limit, and the
shop site caches the catalogue for 60 seconds.

## 5. Checkout

1. **The shopper enters** name, phone, optional email, and a delivery area with address, or pickup. No account.
2. **The site sends** part ids, quantities, those details, and a checkout id. Never a price, only
   the total the shopper saw, to compare.
3. **The plugin**, in one database transaction:
   - waits for any other online order (InvenTree gives two orders made at once the same number), locks the stock rows of
     the parts, reads prices and stock again, and answers `409` with a fresh quote if anything changed;
   - creates the sales order, its lines and the delivery fee, and issues it;
   - **holds the stock** by allocating it (section 6).
   The same checkout id returns the same order, however often it is sent.
4. **The plugin opens a checkout session** at the gateway for the order's total, with the order page as `returnUrl`. It
   does not name the methods, so the gateway offers mobile money, and card where the merchant has it.
5. **The shopper pays on the gateway's page** and comes back to the order page. Coming back proves nothing: the plugin
   asks the gateway before the page says paid.

Using the gateway's page for mobile money too means one way to pay, and the shop never handles the payer's number.

**Recording the payment** stays where it is: gateway webhook, plugin, staff app's `/api/sales/payments/report`. For that the
plugin must write the attempt on the order **before** it asks the gateway, in the staff app's own format: metadata
`depot_ledger_mobile_money`, reference `SO-0042-WEB1`. That format becomes a contract between the two, with a test on each side.

**Return address.** The plugin accepts only the staff app's address now. The connection gets a second one, for the shop.

**Customers.** Orders go to one shared customer, "Online customer", with a contact and an address per order. A company
per buyer would fill the business's customer list with strangers. Its main address says "Collected at the shop": InvenTree
shows that one on orders without an address, so it must never be a buyer's.

## 6. Holding stock

- **Held by allocation**, so InvenTree, the till and the staff app all see it as taken. Stock with serial numbers is
  not picked automatically; those parts are not sold online at first.
- **For 30 minutes**: the session's own time to pay.
- **Released by a scheduled job** in InvenTree's worker, which asks the gateway first:

| Session | The job |
| --- | --- |
| `OPEN`, `PENDING` | leaves it: a payment may be under way, even after 30 minutes |
| `PAID` | leaves it, and has the payment recorded if it was not |
| `EXPIRED`, `CANCELLED` | cancels the order, which frees the stock |
| No answer | leaves it, and asks again |

- It never touches an order with a recorded payment, or one that staff started to ship.
- **A payment can still arrive up to 48 hours later.** The staff app already flags money on a cancelled order for a
  refund. Cards can be refunded through the gateway; **mobile money has to be given back by hand**.
- A till sale at the same instant could still take the same item, because InvenTree's own API does not take our lock.

## 7. Abuse

| Risk | Limit (each can be changed) |
| --- | --- |
| Fake orders that empty the shelves | 3 unpaid orders per phone number, 20 per visitor (many people on mobile data share one address), 50 in the whole shop |
| Scripts | shop key, limits per visitor, a bot check on checkout if needed |
| Payment prompts to strangers' phones | the gateway's: 5 tries per session, 10 payments a minute per address, and 5 unapproved prompts an hour per phone number, from all shops together |
| Reading other people's orders | the order link has a long secret, worked out with InvenTree's own key and not stored; order numbers alone show nothing |

Unpaid orders are counted from the orders themselves, so the limits hold with several workers and without redis. The
visitor's address is kept only as a keyed hash.

**Personal data.** The shop collects names, phones and addresses, so it has a privacy notice (the
business's own text from the settings, otherwise a standard one that still needs a legal check), and a rule for how long
the details of unpaid orders are kept. InvenTree keeps a copy of every email it sends, with the address and the order's
link. Built: details are deleted 30 days after the order is cancelled, and never written to
InvenTree's history of changes.

## 8. Settings

On the plugin's page and in the staff app, superusers only: shop on or off, shop address, shop key (shown once, can be
replaced), low-stock number, hold time, the limits above, delivery areas with fees, pickup, contact details, privacy notice.

The shop site itself needs two values: `INVENTREE_URL` and `SHOP_KEY`. The same code serves another business as a second
deployment with its own two values.

## 9. Work in each repository

- **Plugin:** sections 3 to 8. The largest part.
- **Shop site:** a new repository. It takes over the product cards, cart and order summary of `inventree-ui`, on a public
  layout. Phones first; server-rendered product pages that search engines and WhatsApp previews can read.
- **Staff app:** the *Show in online shop* switch, shop settings, a filter for online orders, reading the plugin's attempts.
- **Gateway:** one addition, a limit on payment prompts **per phone number** on checkout pages. Built; it protects every merchant's links.

## 10. Order of work

1. **Browse.** Public catalogue, images, the tag and its switch, the shop site up to the cart.
   *Done when* a visitor who is not signed in sees only tagged products, and no answer holds a field outside section 3.
2. **Buy.** Orders, holds, limits, payment, the order page; the gateway's limit per phone number.
   *Done when* two people race for the last item and only one gets it; an unpaid order frees its stock; and a payment is
   recorded with every browser closed.
3. **Deliver.** Tracking on the order page (paid, being prepared, sent, delivered), email confirmations through
   InvenTree's mail settings, delivery areas in the staff app.
   Emails go out when an order is paid, when a shipment is sent, and when it is cancelled after it was paid. None before a
   payment: anyone can type anyone's address, so the shop would mail strangers.
4. **Later.** Accounts and order history, SMS, several images per product, variants as options, discount codes.

The shop runs on a TEST key until all of step 2 passes.

## 11. To confirm

Work can start on the proposals; all but the first are settings.

| Question | Proposed |
| --- | --- |
| Shop's name, look and web address | placeholder branding from InvenTree's company name |
| Pay on delivery? | not at first: it would hold stock with no payment |
| Delivery fee | a fixed fee per area, plus free pickup |
| How long an unpaid order holds stock | 30 minutes |
| Show exact stock? | only when 5 or fewer are left |

## 12. Checked, and not checked

Checked on Dec 31, 2026: InvenTree 1.7.8 (the version on the server) has part tags and automatic allocation on sales
orders; plugin 0.2.0 already serves a public address (its webhook) there; the gateway's sessions take a `returnUrl` and offer
both methods. Tags can be changed through InvenTree's API. With 3,000 products a page takes
about 0.2 seconds, and about 1 second when the catalogue is read again (at most every 30 seconds per process).

Checked on Jan 1, 2027, with InvenTree 1.7.8 on PostgreSQL and four server processes: six buyers at once for the last item, eight
times, one order each time; InvenTree's worker freed the stock of 16 unpaid orders. With this gateway (simulated mobile
money) and the staff app: an order was paid after one declined try, and the payment was recorded with no page open.
With InvenTree's worker and a mail server that only collects: buyers got each email once, within 5 seconds, and the order's
page went from paid to delivered with the shipment.
**Not checked yet:** a real mail server, cards, https, a real network's prompt, and a payment that comes after its order was cancelled.
