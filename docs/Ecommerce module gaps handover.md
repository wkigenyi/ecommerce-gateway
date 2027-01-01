# Ecommerce module: gaps handover

Nov 27, 2026 · @Wilfred

Seven gaps stand between what is built and the six items specified for the ecommerce module. One is large (a real card processor); PayPal (gap 2) and self sign-up (gap 7) were dropped on Nov 27; the rest extend features that already work. Each section below says what exists, what to build, where in the code to start, and what the business must decide first.

This is the one working list of pending work. On Nov 27 it was checked against the gateway code and merged with the gateway's own list of open items (README "Not yet" notes, `docs/accounting-design.md` open questions Q1 to Q7 and section 8.1). The gateway file, class, migration and account references below were all found as stated.

## Where the gateway stands

Nothing is half-built in the gateway. As of Nov 27, 2026:

- Accounting phases A to G in `docs/accounting-design.md` are done.
- UI briefs 0001 to 0016 are all applied by the console (`docs/backend-handoff-done.md` there).
- Merchant requests 0001 (checkout sessions) and 0002 (card payments on checkout) are built, and 0002 has its reply.
- `main` is pushed, and there are no other branches.

## Summary

| # | Gap | Spec item | Size | Repository | Blocked on a decision? |
| --- | --- | --- | --- | --- | --- |
| 1 | Real card processor (Visa, Mastercard) and the books for card money | 2 | Large | Gateway, then console and storefront | No: Flutterwave, aggregator model; rate is a go-live input |
| 2 | PayPal | 2 | Dropped (Nov 27) | None | Decided: drop or reword in the specification |
| 3 | Automatic payouts, Airtel wallet payouts | 4 | Medium | Gateway, console | No: disbursement products are go-live inputs, build on the MTN sandbox |
| 4 | Provider statement import (third leg of reconciliation) | 5 | Medium | Gateway, console | No |
| 5 | EFRIS fiscal invoices, invoice reminders | 5 | Medium | Gateway | No: tax answers are go-live inputs, placeholders until then |
| 6 | Storefront: webhooks, refunds, QR codes off the till, several merchants | 1, 3 | Small to medium each | Storefront, gateway for refunds | No |
| 7 | Merchant self sign-up | 6 | Dropped (Nov 27) | None | Decided: operator onboarding only |

Spec items: 1 digital payments, 2 payment gateways (Visa, Mastercard, PayPal), 3 QR and POS, 4 merchant wallets and payouts, 5 invoicing and reconciliation, 6 merchant account management. The coverage table is section 8 of the walkthrough PDF.

Repositories: **gateway** is `ecommerce-gateway` (local `D:\projects\mobile-money`), **console** is `ecommerce-payer-ui` (local `mobile-money-ui`), **storefront** is `inventree-reui` (local `inventree-ui`).

## Gap 1: a real card processor, and the books for card money

Card payments work end to end today, but only against a mock processor and only on TEST keys. Going live needs one real processor adapter and the accounting for card money.

**What exists**

- The payer page offers card, redirects to the processor's hosted page and handles the return. No card number ever touches our systems.
- The gateway has a `CardProcessor` adapter interface (`provider/card/CardProcessor.java`): create a hosted payment, check status, read and authenticate a notification. `MockCardProcessor` is the only implementation.
- Cards are switched on per merchant, with their own limits. LIVE card payments are refused in four places, including a database constraint (`ck_payments_card_test_only`, migration V13).
- A card payment gets no fee and no accounting entry today, so nothing about cards reaches Fineract yet.
- A comparison of Ugandan card processors is in the storefront folder: `reports/Uganda card processor comparison.md`. It recommends Flutterwave's hosted checkout (v3 Standard) first, Pesapal second, and a bank acquirer later.

**What to build**

1. A real adapter implementing `CardProcessor` (Flutterwave Standard if the recommendation stands): hosted payment, status check by our reference, webhook authentication, credentials for the platform and for direct merchants.
2. Card accounting in Fineract: fee rates per method, the processor settling days later, chargebacks and a payout holdback. **Designed Nov 27** in `docs/accounting-design.md`, section 10 (draft): a "Merchant card" savings account per merchant, a daily release to the settlement account after a holdback and a rolling reserve, chargebacks that may overdraw it, and Flutterwave's side as journal entries. Delivery phases H to K in section 9; **phases H and I are done** (Nov 27: Fineract set-up for cards, card fee plans, card accounts, every card payment aggregated, UI brief 0017; card day bookings, daily release after the holdback and reserve, cover of an overdrawn card account, card terms, UI brief 0018). **Phase J is done** too (refunds, disputes and write-offs recorded by admins, UI brief 0019). **Phase K is done** as well (Flutterwave settlements as journal entries, card reconciliation in the report, UI brief 0020). The books for card money are complete. What remains for gap 1 is the Flutterwave adapter itself (hosted payment, status, webhook, refunds, and fetching settlements and disputes into the calls above), then lifting the TEST-only guards.
3. Refunds: the interface notes "Refunds will be added here". Needed for chargebacks and for the storefront's paid-twice case.
4. Lift the TEST-only guards once 1 and 2 are done: session creation, `CardPaymentService`, `Payment.createCard`, and the V13 constraint.
5. Console: card fee plan and holdback on the merchant page, card lines in statements and reconciliation. Hand over as UI briefs.
6. Storefront: card is hidden on LIVE keys today; it reads the session's `paymentMethods`, so it should need little change.

**Decisions needed first**

- **Which processor: decided Nov 27, Flutterwave** (hosted checkout, v3 Standard). Still open: the negotiated rate. The only published Uganda rate found was 4.8%.
- **The commercial model: decided Nov 27, aggregator.** Card money lands with us: we become a payment facilitator under Visa and Mastercard rules and carry merchants' chargebacks for up to 180 days. So the card accounting design must cover the processor's settlement lag, a chargeback reserve or payout holdback per merchant, and recovering chargebacks from merchant balances. Only the platform's Flutterwave credentials are needed, not per-merchant ones.
- **Licensing.** Working assumption (Nov 27): we hold the Bank of Uganda licence, and it covers card aggregation. The documents are confirmed at go-live (accounting design, Q5).

**Status (Nov 27):** built. The Flutterwave adapter (`provider/card/flutterwave`) creates the hosted page, reads the status by `tx_ref`, authenticates webhooks by `verif-hash`, refunds through Flutterwave, and imports settlements and chargebacks every night; the TEST-only guards are gone, so a gateway with Flutterwave's LIVE keys takes LIVE card payments (UI brief 0021). Tested against a stand-in of Flutterwave's documented v3 API; not yet against Flutterwave's sandbox, which needs a test account (go-live input).

**Done when** a LIVE card payment by Visa and by Mastercard succeeds through the real processor, is booked in Fineract with its fee, appears in the nightly check, and can be refunded.

## Gap 2: PayPal

**Decided Nov 27: drop PayPal, or reword the spec item** (for example "international cards through the card processor", which gap 1 covers). PayPal is not built and no work is planned. The notes below are kept for reference if it is ever reopened.

Nothing exists for PayPal: the name does not appear in the gateway or console code, and it was not part of the card processor research.

**To find out first**

- Whether a business registered in Uganda can receive PayPal payments at all. My understanding is that PayPal accounts in Uganda can send but not receive, which would rule out a direct integration; I have not verified this against PayPal's current terms.
- If not directly, whether a chosen card processor offers PayPal as a payment option on its hosted page, or whether a foreign entity would hold the PayPal account.
- What the stakeholders mean by the item: PayPal specifically, or "international wallets and cards" in general. Visa and Mastercard through gap 1 already serve international payers.

**If it is feasible**, PayPal fits the same shape as cards: a hosted approval page, a return, a notification and a status check. It would be a second implementation behind the `CardProcessor` style of adapter and a new payment method on checkout sessions (`MOBILE_MONEY`, `CARD`, `PAYPAL`), with settlement in a foreign currency to account for in Fineract. Mobile money and card amounts are whole UGX everywhere today, so currency handling would be new work.

**Done when** the feasibility question has a written answer, and either a design brief exists or the item is formally dropped or reworded in the specification.

## Gap 3: automatic payouts

Payouts are calculated, approved and booked by the gateway, but the money itself is sent by hand: an admin exports a CSV for the bank, pays, then records each line as paid with its reference.

**What exists**

- Payout details per merchant (bank account or MTN wallet), schedule and minimum, with change history (`settlement/PayoutSettings.java`).
- Settlement batches: draft, second-admin approval, CSV export, lines marked paid or failed, withdrawal booked in Fineract (`settlement/SettlementBatches.java`; console page Payouts).
- The chart of accounts already has an MTN disbursement wallet (1210) and an unused payout fee charge.

**What to build**

1. An MTN disbursement adapter, so an approved line to an MTN wallet is sent by the gateway and marked paid or failed from MTN's answer. Same care as collections: an uncertain result is never retried blindly, and a status check resolves it.
2. Bank payouts: either keep the CSV (most banks have no API) or integrate the bank's bulk payment channel if one is available.
3. Airtel wallet payouts: needs an Airtel disbursement wallet account in the chart of accounts and its payment type, then an adapter.
4. Optional: a payout the merchant requests from the portal, within what is available.
5. Console: show the sending state on each line, and a retry for failed lines. Hand over as a UI brief.

**Decisions and go-live inputs**

- The MTN Disbursements product and an Airtel disbursement account, each with a funded float: go-live inputs. Build against the MTN sandbox.
- Payout fees: **decided Nov 27, passed on to the merchant.** The provider's disbursement fee is deducted from the payout, so the merchant receives the net amount; book it with the existing, unused `Payout fee` charge (income 4300). Still to find out: the fee per disbursement from MTN and Airtel.

**Status (Nov 28):** built (V22, UI brief 0023). Approved MTN wallet lines are sent through MTN Disbursements and their result recorded; payout fees are passed on; Airtel wallets are a payout method, paid by hand until Airtel's disbursement API (encrypted PIN) is wired. Tested against a stand-in of MTN's API; a sandbox run needs the Disbursements product keys.

**Done when** an approved batch line to an MTN wallet is paid without anyone leaving the console, and the withdrawal appears in Fineract and passes the nightly check.

## Gap 4: provider statement import

Reconciliation is designed as three-way, and two legs are built. The gateway is checked against the providers payment by payment, and against Fineract every night. The missing leg is the provider's own statement: proof that the money the gateway believes it collected reached our wallets.

**What exists**

- The reconciliation job and daily report (`reconciliation/`), and the gateway to Fineract check (`accounting/AccountingCheck.java`).
- The design in `docs/accounting-design.md`, section 7: statement to gateway, and Fineract wallet balances (accounts 1100, 1110) to statement closing balances, allowing for provider charges.
- Accounts for provider charges (5100, 5110) and a suspense account (1900) for differences.

**What to build**

1. Import of MTN and Airtel statements, by file upload first (the formats need to be collected from the provider portals), by API later if offered.
2. Matching: every successful payment appears on the statement, and every statement line matches a payment. Unmatched lines go to the reconciliation report.
3. Journal entries for provider charges, and for unexplained money to suspense until resolved.
4. "Available for payout" should then depend on money having reached the wallet, as the design intends, instead of only on the books.
5. Console: an upload on the Reconciliation page and two new report sections. Hand over as a UI brief.

**Status (Nov 27):** built (V21, UI brief 0022). Statements are imported as JSON or as the provider's CSV in a configured layout, matched, booked as one journal entry each (fees, transfers out, suspense), and reported; payouts can wait for them (`PAYOUT_REQUIRE_STATEMENT`). Still to do with the providers: collect the real MTN and Airtel export formats and set them in `gateway.statements`; fetching statements by API, if the providers offer it.

**Done when** a day's statement can be loaded and the report shows either no differences or each difference with its amount and reference.

## Gap 5: EFRIS fiscal invoices and invoice reminders

Platform-fee invoices to direct merchants are generated automatically each month, but they are not fiscal documents and nobody is reminded to pay them.

**What exists**

- Monthly invoices (`INV-YYYYMM-NNNN`), payments recorded against them, due and grace days, and automatic blocking of new LIVE payments when unpaid (`billing/Invoices.java`, `billing/BillingJobs.java`).
- Each invoice already has fields for the EFRIS fiscal document number and verification code, filled by hand (`PATCH /api/admin/invoices/{id}`).
- The portal shows what is due and when. A VAT line exists but is switched off.

**What to build**

1. EFRIS integration: submit each issued invoice to URA and store the fiscal document number and verification code it returns, with retries and a visible state when submission fails.
2. Reminders by email and SMS before the due date, at the due date and during grace. No sending channel exists in the gateway today, so this starts with wiring one: **decided Nov 27, email and SMS behind provider adapters, chosen and configured by an admin under Settings.** SMTP (email) and Africa's Talking (SMS) are the first implementations; others (for example an email API such as SES or SendGrid, or another SMS aggregator) can be added behind the same interface. Follow the Fineract connection settings (V16, brief 0016): the environment gives the defaults, secrets are stored encrypted, and a test send runs before a change is saved.

The monthly minimum fee: **decided Nov 27, not wanted.** Merchants are invoiced only the fees they earned; nothing to build.

**Go-live inputs (not blockers)**

- Tax adviser: excise duty on our fees, and whether they are a VAT-exempt financial service (Q4). Until then the invoice's VAT and excise lines are configurable placeholders (VAT off, excise 0).
- VAT registration and EFRIS credentials. Build against URA's EFRIS test environment with placeholder credentials.
- Accounts with the chosen email and SMS providers, entered under Settings.

A related limit in the storefront: Depot Ledger's invoices and receipts for sales orders are not fiscal documents either. A shop that must issue EFRIS invoices to its own customers still does so from its accounting system. Whether the module should cover that is a scope question for the stakeholders.

**Status (Nov 28):** built except the real URA client (V23, UI brief 0024). Email and SMS go through providers chosen under Settings (SMTP and Africa's Talking; others behind the same interface); reminders go out at each stage; invoices are submitted to EFRIS by the gateway behind an `EfrisClient`, with a simulator only. Still to do: the URA EFRIS client (URA's system-to-system specification, a registered EFRIS device, the keys), and excise if Q4 says it applies.

**Added (Dec 30):** the invoice as a one-page PDF to view, print and download, emailed to the merchant when issued, with a draft of the current month (V29, UI brief 0036). Go-live inputs: our legal name, address, TIN and bank details, entered under Settings; until then invoices show them as not set and are not emailed.

**Done when** an issued invoice carries its EFRIS numbers without anyone typing them, and a merchant with an unpaid invoice has been reminded before being blocked.

## Gap 6: storefront gaps

Depot Ledger takes mobile money and card through the gateway at the till and in the online shop. Four things are listed as "not yet" in its own notes (`docs/sales-modes.md`).

| Gap | Today | To build | Start in |
| --- | --- | --- | --- |
| Webhooks | The storefront polls the gateway, so a payment is only followed while someone has the till or the order open. | An endpoint that receives the gateway's signed webhooks, verifies the HMAC signature, de-duplicates on the webhook id and records the payment on the order. Set the merchant's webhook URL in the gateway. | `lib/sales/mobile-money.ts`, `app/api/sales/payments/settle/route.ts`; gateway guide "Verify every webhook" |
| Refunds | A payment taken twice, or after a cancelled sale, is flagged on the order "to be refunded" and refunded outside the system. | **Gateway side done (Nov 28):** card refunds through `POST /api/v1/payments/{id}/refunds` (merchant request 0003 and its reply). Mobile money refunds answer `REFUND_NOT_SUPPORTED` (they would be disbursements to the payer, not built). The storefront adds Refund on flagged orders paid by card. | `docs/merchant-requests/0003-refunds-reply.md` |
| QR codes off the till | QR codes exist only at the till. An order page takes a number or opens a card checkout. | Show a checkout session's link as a QR code on the sales order and on the printed invoice, so a customer can pay an invoice from their phone. | `app/sales/[order]/page.tsx`, `components/sales/sales-document.tsx` |
| Several merchants | One gateway account per deployment, from two environment variables. | Resolve the gateway account per business or per location. The lookup is already in one place. | `gatewayAccount()` in `lib/sales/mobile-money.ts` |

One housekeeping item for the same team:

- The storefront README is still the default Next.js template. It needs setup steps, the environment variables (`MOBILE_MONEY_URL`, `MOBILE_MONEY_API_KEY`, `SHOP_BASE_URL`) and a pointer to `docs/sales-modes.md`.

**Done when** a payment approved after the cashier has closed the till is still recorded on its order without anyone opening it.

## Gap 7: merchant self sign-up, and going live

Merchant account management is complete for an operator-led service: an admin creates each merchant, sets its mode, limits and fees, issues its keys and creates its portal login. A business cannot apply by itself.

**Self sign-up: decided Nov 27, not wanted.** Merchants are onboarded by an operator only, as today. Nothing to build; spec item 6 is covered by operator-led onboarding.

**Going live is not a code gap, but it gates spec item 1.** The mobile money adapters are built; these are still needed:

- Production credentials for MTN MoMo Collections and Airtel Money collections, and the Airtel callback URL registered in its portal.
- A public HTTPS address for the gateway (`PUBLIC_BASE_URL`) and for the payer page (`CHECKOUT_PUBLIC_BASE_URL`), behind a proxy that sets `X-Forwarded-For`.
- A production Fineract with a service user limited to what the gateway needs (accounting design, Q6), and the accountant's sign-off on the chart of accounts (Q1).
- The Bank of Uganda licence documents on file (Q5; assumed held).
- The production checklist in the gateway README: a stable `ENCRYPTION_KEY`, the first admin password changed and `ADMIN_PASSWORD` unset, JSON logs, a metrics scrape token and alerts, database backups, the simulator off.
- A retention plan for the `payment_events` and `webhook_outbox` tables, which grow steadily. Nothing prunes them today.
- One end-to-end test against the MTN sandbox and Airtel UAT before the first live payment. I found setup steps for both, but no record in the repositories of a completed sandbox run.

## Upkeep items in the gateway (not spec gaps)

These come from the accounting design (section 8.1), not from the specification. None blocks going live.

- **Account rollover.** Fineract re-reads a savings account's whole history on every transaction, which is why payments are booked per day. Even so, each merchant account will need rolling over to a fresh one after several years. Not built.
- **Load test on Fineract upgrades.** Re-run `scripts/fineract-load.sh` on each Fineract upgrade, in case a release stops re-reading the history and per-payment booking becomes possible again.
- **Shorter booking periods.** If Fineract trailing by up to a day becomes a problem, hourly bookings are the smallest change (the close rule and the booking key).

## How to hand the work over

The repositories already have a working handover convention. Use it, so each gap becomes a brief a developer can pick up.

- **Gateway to console:** a backend change that needs screens is written up as a numbered brief in the gateway's `docs/ui-handoff/` (the next is 0034). The console records each brief it has applied in `docs/backend-handoff-done.md`.
- **Storefront to gateway:** a feature the storefront needs is requested in the gateway's `docs/merchant-requests/` (the next is 0004), and the gateway replies there. Refunds (gap 6) should start this way.
- **Design before build for anything touching money:** cards (gap 1), payouts (gap 3) and statements (gap 4) change the books, so extend `docs/accounting-design.md` before building. The accountant reviews it with the chart of accounts before go-live (Q1).

**Suggested order**

1. Storefront webhooks (gap 6): small, and removes the main weakness of the demo flow.
2. Card accounting design, then the Flutterwave adapter (gap 1): the largest gap against the specification.
3. Provider statement import (gap 4), then automatic payouts (gap 3), which should rely on it.
4. Messaging providers in Settings, then reminders and EFRIS (gap 5).
5. Going live (gap 7 checklist): fill in the go-live inputs below.

**Decided (Nov 27)**

- Cards: Flutterwave, aggregator model (gap 1)
- PayPal: dropped, or the spec item reworded (gap 2)
- Payout fees passed on to merchants, deducted from the payout (gap 3)
- No monthly minimum fee (gap 5)
- Email and SMS through providers chosen in Settings; SMTP and Africa's Talking first (gap 5)
- Operator onboarding only, no self sign-up (gap 7)
- Webhooks: internal addresses refused, https for LIVE, retries go to the current URL, missed events kept and resendable (Dec 29, UI brief 0027). Still open: separate TEST and LIVE URLs and secrets, an overlap when a secret is replaced, refund and dispute events
- Card refunds are followed at Flutterwave until paid or failed, and a failed one is put back (Dec 30, UI brief 0034). Card refunds do not work in Flutterwave's Test mode, so the first real check is a small LIVE refund at go-live, after allowing partial refunds on the dashboard. Still open: a webhook event for refunds
- Payments stay booked in Fineract per day, not one by one; instead every Fineract line opens the payments behind it (Dec 31, UI brief 0037, `docs/accounting-design.md` 8.1). The gateway side is built; the console screens are to do
- New merchants start in test mode with a TEST key; an admin approves LIVE; contact email and phone are required (Dec 29, UI brief 0026)
- The storefront's connection details move into an InvenTree plugin, tested before they are saved, and currency and limits come from the gateway (Dec 29, `docs/storefront-connection-plugin.md`). Built: the gateway's `GET /api/v1/capabilities` and `GET /api/v1/webhooks/{id}`. The plugin (0.2.0) and the storefront part are built, tested together and pushed. To do: go live (section 5 there); test over https; stop a second sign-in from ending the first (section 7 there).
- A public online shop, one per business, where shoppers buy without signing in (Dec 31, `docs/public-shop.md`). InvenTree access stays in the plugin, not in the gateway. Built and tested, not released (Jan 1): catalogue, checkout, tracking, emails, and the gateway's limit on payment prompts per phone number. To do: have the shop's privacy notice checked, then release it (`docs/public-shop-go-live.md`).

**Go-live inputs, not blockers**

Decided Nov 27: these are answered or supplied at go-live. Build against the working assumption, with placeholders that can be changed without code (settings, environment, or Fineract set-up), and fill them in at go-live. Q numbers are the open questions in `docs/accounting-design.md`, section 8; record each answer there too.

| Input | Working assumption until go-live | Gap, Q |
| --- | --- | --- |
| Bank of Uganda licence and trust account | We hold the licence, for mobile money and card aggregation; the settlement bank account (1200) is the trust account | 1, 7; Q5 |
| VAT registration, excise on fees, VAT-exempt or not, EFRIS credentials | VAT line configurable (off); excise not built until Q4 says it applies; EFRIS submission built behind an `EfrisClient` with a simulator, the URA client to build with URA's specification, a registered device and keys | 5; Q4 |
| Chart of accounts sign-off | Current codes and names are placeholders; the accountant signs off before go-live | 7; Q1 |
| Production Fineract (version, URL, tenant, limited service user) | Local Fineract 1.16.1; the connection is already changeable under Settings | 7; Q6 |
| MTN MoMo and Airtel Money production credentials | Sandbox and UAT | 7 |
| MTN and Airtel statement export formats (columns, kind words, date format) | Canonical CSV layout; set the real one under `gateway.statements` once collected from the portals; then turn on `PAYOUT_REQUIRE_STATEMENT` | 4 |
| MTN and Airtel disbursement products, float and fees | MTN Disbursements built (keys under `MTN_DISBURSEMENT_*`); Airtel wallets paid by hand until its disbursement API and PIN encryption key are in; payout fees `PAYOUT_FEE_*` (0); float funded by a Fineract journal entry | 3 |
| Flutterwave negotiated rate | 4.8% (published rate), configurable per fee plan | 1 |
| Flutterwave account: test and live secret keys, webhook secret hashes, customer email, webhook URL set on the dashboard, merchant bears the fee, "Disable preferred payment methods" off, UGX card collection and next-day UGX settlement confirmed | Adapter built and tested against a stand-in of the documented v3 API; a sandbox run with test keys before go-live | 1 |
| Messaging accounts (SMTP, Africa's Talking or alternatives) | Configured in Settings; nothing is sent until a provider is set | 5 |
