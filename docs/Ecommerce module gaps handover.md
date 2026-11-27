# Ecommerce module: gaps handover

Nov 27, 2026 · @Wilfred

Seven gaps stand between what is built and the six items specified for the ecommerce module. Two are large (a real card processor, PayPal); the rest extend features that already work. Each section below says what exists, what to build, where in the code to start, and what the business must decide first.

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
| 1 | Real card processor (Visa, Mastercard) and the books for card money | 2 | Large | Gateway, then console and storefront | Yes: processor and commercial model |
| 2 | PayPal | 2 | Unknown until scoped | Gateway | Yes: whether it is feasible for a Ugandan business |
| 3 | Automatic payouts, Airtel wallet payouts | 4 | Medium | Gateway, console | Yes: disbursement product with MTN / the bank |
| 4 | Provider statement import (third leg of reconciliation) | 5 | Medium | Gateway, console | No |
| 5 | EFRIS fiscal invoices, invoice reminders | 5 | Medium | Gateway | Partly: VAT and excise questions |
| 6 | Storefront: webhooks, refunds, QR codes off the till, several merchants | 1, 3 | Small to medium each | Storefront, gateway for refunds | No |
| 7 | Merchant self sign-up | 6 | Small to medium | Gateway, console | Yes: is it wanted? |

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
2. Card accounting in Fineract: fee rates per method, the processor settling days later, chargebacks and a payout holdback. Extend `docs/accounting-design.md` first, as was done for mobile money.
3. Refunds: the interface notes "Refunds will be added here". Needed for chargebacks and for the storefront's paid-twice case.
4. Lift the TEST-only guards once 1 and 2 are done: session creation, `CardPaymentService`, `Payment.createCard`, and the V13 constraint.
5. Console: card fee plan and holdback on the merchant page, card lines in statements and reconciliation. Hand over as UI briefs.
6. Storefront: card is hidden on LIVE keys today; it reads the session's `paymentMethods`, so it should need little change.

**Decisions needed first**

- **Which processor**, and its negotiated rate. The only published Uganda rate found was Flutterwave's 4.8%.
- **The commercial model.** If card money lands with us (aggregator), we become a payment facilitator under Visa and Mastercard rules and carry merchants' chargebacks for up to 180 days. If each merchant holds its own processor account (direct), we only route. The research report says this decision matters more than the choice of processor.
- **Licensing.** Legal advice on the Bank of Uganda licence class for card acquiring (accounting design, open question Q5).

**Done when** a LIVE card payment by Visa and by Mastercard succeeds through the real processor, is booked in Fineract with its fee, appears in the nightly check, and can be refunded.

## Gap 2: PayPal

Nothing exists for PayPal: the name does not appear in the gateway or console code, and it was not part of the card processor research. This gap needs scoping before it can be estimated.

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

**Decisions needed first**

- Whether we have, or will get, the MTN Disbursements product and an Airtel disbursement account, and a funded float for each.
- Whether payout fees are passed on to merchants (the charge exists, unused).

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

**Done when** a day's statement can be loaded and the report shows either no differences or each difference with its amount and reference.

## Gap 5: EFRIS fiscal invoices and invoice reminders

Platform-fee invoices to direct merchants are generated automatically each month, but they are not fiscal documents and nobody is reminded to pay them.

**What exists**

- Monthly invoices (`INV-YYYYMM-NNNN`), payments recorded against them, due and grace days, and automatic blocking of new LIVE payments when unpaid (`billing/Invoices.java`, `billing/BillingJobs.java`).
- Each invoice already has fields for the EFRIS fiscal document number and verification code, filled by hand (`PATCH /api/admin/invoices/{id}`).
- The portal shows what is due and when. A VAT line exists but is switched off.

**What to build**

1. EFRIS integration: submit each issued invoice to URA and store the fiscal document number and verification code it returns, with retries and a visible state when submission fails.
2. Reminders by email or SMS before the due date, at the due date and during grace. No sending channel exists in the gateway today, so this starts with choosing and wiring one.
3. The monthly minimum fee, if the business wants it. It is in the accounting design (off, UGX 50,000 suggested) but not built.

**Decisions needed first**

- Tax adviser: does excise duty apply to our fees, and are they a VAT-exempt financial service? (Accounting design, open question Q4.) This sets what goes on the invoice.
- Whether we are VAT-registered and have EFRIS credentials.
- Which email or SMS provider to use.

A related limit in the storefront: Depot Ledger's invoices and receipts for sales orders are not fiscal documents either. A shop that must issue EFRIS invoices to its own customers still does so from its accounting system. Whether the module should cover that is a scope question for the stakeholders.

**Done when** an issued invoice carries its EFRIS numbers without anyone typing them, and a merchant with an unpaid invoice has been reminded before being blocked.

## Gap 6: storefront gaps

Depot Ledger takes mobile money and card through the gateway at the till and in the online shop. Four things are listed as "not yet" in its own notes (`docs/sales-modes.md`).

| Gap | Today | To build | Start in |
| --- | --- | --- | --- |
| Webhooks | The storefront polls the gateway, so a payment is only followed while someone has the till or the order open. | An endpoint that receives the gateway's signed webhooks, verifies the HMAC signature, de-duplicates on the webhook id and records the payment on the order. Set the merchant's webhook URL in the gateway. | `lib/sales/mobile-money.ts`, `app/api/sales/payments/settle/route.ts`; gateway guide "Verify every webhook" |
| Refunds | A payment taken twice, or after a cancelled sale, is flagged on the order "to be refunded" and refunded outside the system. | Depends on a refund API in the gateway, which does not exist for mobile money or card. Raise it as a merchant request to the gateway first. | Gateway `docs/merchant-requests/` |
| QR codes off the till | QR codes exist only at the till. An order page takes a number or opens a card checkout. | Show a checkout session's link as a QR code on the sales order and on the printed invoice, so a customer can pay an invoice from their phone. | `app/sales/[order]/page.tsx`, `components/sales/sales-document.tsx` |
| Several merchants | One gateway account per deployment, from two environment variables. | Resolve the gateway account per business or per location. The lookup is already in one place. | `gatewayAccount()` in `lib/sales/mobile-money.ts` |

One housekeeping item for the same team:

- The storefront README is still the default Next.js template. It needs setup steps, the environment variables (`MOBILE_MONEY_URL`, `MOBILE_MONEY_API_KEY`, `SHOP_BASE_URL`) and a pointer to `docs/sales-modes.md`.

**Done when** a payment approved after the cashier has closed the till is still recorded on its order without anyone opening it.

## Gap 7: merchant self sign-up, and going live

Merchant account management is complete for an operator-led service: an admin creates each merchant, sets its mode, limits and fees, issues its keys and creates its portal login. A business cannot apply by itself.

**Self sign-up, if wanted:** a public application form on the console, a pending state for the merchant, a review step for an admin (with whatever documents compliance requires), and an email to the applicant. The gateway has no email channel yet (the same dependency as invoice reminders in gap 5). Decide first whether the business wants open sign-up at all; many gateways onboard by hand at this stage.

**Going live is not a code gap, but it gates spec item 1.** The mobile money adapters are built; these are still needed:

- Production credentials for MTN MoMo Collections and Airtel Money collections, and the Airtel callback URL registered in its portal.
- A public HTTPS address for the gateway (`PUBLIC_BASE_URL`) and for the payer page (`CHECKOUT_PUBLIC_BASE_URL`), behind a proxy that sets `X-Forwarded-For`.
- A production Fineract with a service user limited to what the gateway needs (accounting design, Q6), and the accountant's sign-off on the chart of accounts (Q1).
- The Bank of Uganda licence position confirmed (Q5).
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

- **Gateway to console:** a backend change that needs screens is written up as a numbered brief in the gateway's `docs/ui-handoff/` (the next is 0017). The console records each brief it has applied in `docs/backend-handoff-done.md`.
- **Storefront to gateway:** a feature the storefront needs is requested in the gateway's `docs/merchant-requests/` (the next is 0003), and the gateway replies there. Refunds (gap 6) should start this way.
- **Design before build for anything touching money:** cards (gap 1), payouts (gap 3) and statements (gap 4) change the books, so extend `docs/accounting-design.md` and have the accountant review it first.

**Suggested order**

1. Going live for mobile money (gap 7 checklist): it puts spec items 1, 3, 4, 5 and 6 into real use with no new features.
2. Storefront webhooks (gap 6): small, and removes the main weakness of the demo flow.
3. Card processor decisions, then the adapter and card accounting (gap 1): the largest gap against the specification.
4. Provider statement import (gap 4), then automatic payouts (gap 3), which should rely on it.
5. EFRIS and reminders (gap 5).
6. PayPal (gap 2) and self sign-up (gap 7), once scoped and confirmed as wanted.

**Decisions for the business, in one place**

Q numbers are the open questions in `docs/accounting-design.md`, section 8. Record each answer there too.

- [ ] Card processor, negotiated rate, and aggregator or direct model for card money (gap 1)
- [ ] Legal view on the Bank of Uganda licence and trust account, for the current service and for cards (gaps 1, 7; Q5)
- [ ] PayPal: feasible for a Ugandan business, and what the specification means by it (gap 2)
- [ ] MTN and Airtel disbursement products and float; pass payout fees on or not (gap 3)
- [ ] VAT registration, excise on fees and whether they are VAT-exempt, EFRIS credentials (gap 5; Q4)
- [ ] Monthly minimum fee: wanted or not (gap 5)
- [ ] Email or SMS provider (gaps 5, 7)
- [ ] Open merchant sign-up, or operator onboarding only (gap 7)
- [ ] Accountant's sign-off on the chart of accounts; codes and names are placeholders (gap 7; Q1)
- [ ] Production Fineract: version, URL, tenant and a limited service user (gap 7; Q6)
- [ ] Production credentials for MTN MoMo Collections and Airtel Money (gap 7)
