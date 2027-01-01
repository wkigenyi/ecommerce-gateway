# Public shop: go-live checklist

Written Jan 1, 2027. How to release the public online shop (`docs/public-shop.md`), try it with a TEST key, and then take real
money. Do the parts in this order. Until part 5, visitors see nothing new, and any part can wait at the end of a step.

| Part | Repository | Branch to release | Runs on |
| --- | --- | --- | --- |
| Gateway | this one | `public-shop` | the gateway's VM |
| Plugin 0.4.0 | `inventree-storefront-payments` | released: `main`, tag `v0.4.0` | inside InvenTree |
| Staff app | `inventree-ui` | `online-shop-switch` | Vercel: **pushing `main` puts it live** |
| Shop site | `inventree-shop` | `checkout` | nowhere yet; it has no GitHub repository either |

The payer page (`mobile-money-ui`) already has what it needs on its `main`.

## 0. Decide first

- [ ] The shop's name and web address, such as `shop.example.com`.
- [ ] Delivery areas with their fees, and whether buyers can collect, and where.
- [ ] Phone and email shown to buyers. Replies to the shop's emails go to that address.
- [ ] Who packs and sends online orders, and who gives money back.
- [ ] **The privacy notice.** The shop has a standard text at `/privacy` that says what the software does. Have someone who knows
      the law check it, and add what only the business knows, such as how long paid orders are kept. Needed before part 7.

## 1. Gateway

- [ ] Merge `public-shop` into `main` and push.
- [ ] On the VM, follow **Upgrade** in `deploy/README.md`. It starts with a backup; keep it, because this version changes the
      database (`V31`).
- [ ] `https://<gateway>/actuator/health` says `UP`.
- [ ] `CHECKOUT_PUBLIC_BASE_URL` is the payer page's https address plus `/pay`. It must open on a phone.
- [ ] The gateway sees each payer's own address, not the payer page's server (`TRUSTED_PROXIES`, README, *Rate limits*). If
      not, all payers share one limit of 10 payments a minute. With the payer page on Vercel, whose addresses change, this
      can't be set for a fixed address: raise `RATE_LIMIT_PUBLIC_PAY_PER_MINUTE` and `RATE_LIMIT_PUBLIC_PER_MINUTE` before a busy
      day. The limits per link and per phone number still hold.

**Going back:** `deploy/README.md`, *Upgrade*, with the backup.

## 2. Plugin, in InvenTree

- [ ] Back up InvenTree's database.
- [x] Merge `public-catalogue` into `main`, push, and note the full commit id. Done on Jan 1, 2027.
- [ ] Install it as before: package name `inventree-storefront-payments`, URL
      `git+https://github.com/wkigenyi/inventree-storefront-payments.git@498eb53410cd583d20c9cb2a99032311051f6563`.
- [ ] Restart InvenTree **and its worker**. The worker cancels unpaid orders, records payments and sends the emails: without
      it, stock stays held.
- [ ] The plugin's page, `https://<inventree>/plugin/storefront-payments/`, has a section **Online shop**, and it is **Off**.
- [ ] The payment connection there still passes **Test again**. If there is none yet, make it first with a **TEST** key
      (`docs/storefront-connection-plugin.md`, section 5).

**Mail**, in InvenTree's environment, then restart both again:

- [ ] `INVENTREE_EMAIL_HOST`, `INVENTREE_EMAIL_PORT`, `INVENTREE_EMAIL_USERNAME`, `INVENTREE_EMAIL_PASSWORD`, `INVENTREE_EMAIL_SENDER`,
      and `INVENTREE_EMAIL_TLS` or `INVENTREE_EMAIL_SSL` as the mail provider says.
- [ ] The sender's domain has the SPF and DKIM records the provider asks for, or the emails land in spam.
- [ ] Only people who should may read *Email messages* in InvenTree's admin: copies hold buyers' addresses and order links.

**Going back:** install the commit used before, and restart both.

## 3. Staff app

- [ ] Merge `online-shop-switch` into `main` and push. Vercel puts it live.
- [ ] Sign in, and take one till sale and one normal order as usual: nothing should have changed.
- [ ] As a superuser, **Settings, Online shop** opens and says that the shop is **Off**. Everything about the shop is set there from
      now on. The plugin's own page in InvenTree has the same settings, should the staff app be down.
- [ ] Enter the delivery areas and pickup, and save.
- [ ] Enter the shop's name, phone and email, save, and reload: they are still there. This page has only been tried with a
      stand-in for InvenTree.

**Going back:** in Vercel, promote the deployment before it.

## 4. Shop site

- [ ] Make a private GitHub repository for `inventree-shop`, merge `checkout` into `main`, and push.
- [ ] Host it with https. On Vercel nothing else is needed. On a server of your own, put it behind a proxy that adds the
      visitor's address to `X-Forwarded-For`, and close its own port to the internet.
- [ ] In **Settings, Online shop**: **Shop's address** = the site's https address, and save.
- [ ] There, **Make a key**. It is shown once.
- [ ] Give the site its settings, then deploy it again:

| | |
| --- | --- |
| `INVENTREE_URL` | InvenTree's https address |
| `SHOP_KEY` | the key just made; secret |
| `SHOP_URL` | the site's own https address |

- [ ] The site opens and says that the shop is closed.

## 5. Try it with the TEST key

**A test order is a real order in InvenTree.** It takes real stock and shows as paid, though no money came. So:

- [ ] Make one or two parts only for testing, with their own stock and a price of at least 500. Use **Show in online shop** on
      those and on nothing else yet.
- [ ] Don't share the address. Anyone who has it can place test orders; only the checkout and the order's page say that
      the shop is being tested.
- [ ] Remember that InvenTree has one payment connection: on a TEST key, the till and staff orders take no real money either.

In **Settings, Online shop**, **Switch on**. The top of the page should no longer say that buyers can't order. Then, on a real phone on mobile data:

| | Do | Expect |
| --- | --- | --- |
| [ ] | Look, search, add to the cart, check out with delivery and your own email | the total has the delivery fee |
| [ ] | Pay with a number ending in 1 (simulated: declined), then one ending in 6 | declined, then paid; you come back to the order's page |
| [ ] | Place another, and close the browser right after approving | the order is paid in InvenTree within a few minutes |
| [ ] | Look at both in the staff app | sign **Online**, the buyer, the delivery, the payment |
| [ ] | Read the email on a phone | it arrived once, isn't in spam, and its link opens the order |
| [ ] | Send one in the staff app with a tracking number, then **Mark delivered** | *being prepared*, *sent*, *delivered* on the order's page; one email |
| [ ] | Place one for pickup and complete it | *collected*; no email that it was sent |
| [ ] | Cancel a paid order | an email that it was cancelled |
| [ ] | Place one and don't pay | after 30 minutes and a little it is cancelled and its stock is free |
| [ ] | Order the last item on two phones at once | one order; the other is told that it is gone |
| [ ] | Pay by card, if cards are offered | paid, and back in the shop |
| [ ] | **Switch off** in **Settings, Online shop** | the site closes within a minute |

The numbers only decide the outcome while mobile money is simulated. With `MTN_FOR_TEST_PAYMENTS=true`, MTN numbers go to MTN's
sandbox and need its own test numbers.

**Not tested before this, so look closely:** a real mail server, https between all parts, cards, and a real network's prompt.

## 6. Clean up after the tests

- [ ] Leave no test order open: cancel or finish them all, so that no test sale counts as income and no stock is held.
- [ ] Take the test parts out of the shop.
- [ ] Count one part's stock in InvenTree against the shelf.

## 7. Real money

- [ ] Everything in part 5 passed, and the checked privacy notice is on the site: **Settings, Online shop**, **Privacy notice**.
- [ ] The gateway is ready for LIVE payments: its README, *Production checklist*. It needs the providers' production keys and
      **a new database**, because one that booked TEST payments has test money in its balances.
- [ ] The merchant is approved for LIVE and has a LIVE key.
- [ ] No order waits for a payment or a card refund: those belong to the old key.
- [ ] In **Settings, Payments**, enter the gateway's address, **Live**, the LIVE key and the webhook secret, then **Test and save**.
      At a new gateway, first set the merchant's webhook URL to `https://<inventree>/plugin/storefront-payments/webhook/`.
- [ ] The checkout no longer says that the shop is being tested.
- [ ] Buy one cheap thing yourself with MTN, one with Airtel and one by card, whichever are offered. Check each in the staff
      app, the gateway's console and the provider's own statement.
- [ ] Give that money back, to practise: a card through the gateway, **mobile money by hand**.
- [ ] Put the real products in the shop: parts list, choose them, **Show in online shop**. **Settings, Online shop** names those
      that visitors can't see, and why.
- [ ] Share the address.

## 8. The first two weeks

- [ ] Every day, look at the **Online shop** filter in the staff app's orders: what is paid and not sent.
- [ ] Every day, look for **money on a cancelled order**. A payment can come up to 48 hours late, and has to be given back.
      This case has not been tried with a real network.
- [ ] InvenTree's worker is running. If unpaid orders older than an hour are still open, it probably isn't.
- [ ] If buyers are told that there are too many unpaid orders, raise the limits in **Settings, Online shop**.

**Something is wrong?** **Switch off** in the staff app's **Settings, Online shop**. Nobody can order from then on; paid orders stay in
InvenTree and can be sent as usual. It closes the buyers' order pages too, so tell those who wait for a parcel. It doesn't
stop a payment that is already under way.
