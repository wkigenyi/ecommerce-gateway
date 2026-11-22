# Accounting design: Fineract as the books

Status: **draft for review** (2026-11-22). Nothing here is built yet. Numbers marked *default* are starting
points from research, configurable per merchant, and need sign-off.

## 1. Principles

- **The gateway runs payments; Fineract keeps the books.** The gateway decides *that* something financial
  happened (a payment succeeded, a fee is due, a payout was made). Fineract records it in a chart of accounts and
  holds every merchant balance. Where the two disagree, Fineract is right and the gateway is the one to fix.
- **One set of books.** The gateway's `ledger_entries` table is retired. The gateway keeps only a record of what
  it sent to Fineract and whether Fineract accepted it.
- **Never in the payment's critical path.** A payment's status change and its pending posting are committed in
  one gateway transaction (outbox, like `webhook_outbox`). A worker posts to Fineract afterwards and retries until
  it succeeds. MTN and Airtel callbacks never wait for Fineract.
- **Exactly once.** Every posting has a stable key derived from the gateway event (`pay-<paymentId>`,
  `payout-<payoutId>`, ...). Verified against Fineract 1.16.1:
  - deposits and withdrawals carry the key as their `externalId`; Fineract rejects a second transaction with the
    same one (unique constraint) and rolls back the whole batch, and the transaction can be fetched by it;
  - every request inside a batch carries its own `Idempotency-Key` (`<key>:<step>`); a repeat is answered from
    Fineract's cache (`x-served-from-cache: true`) without posting again. This is what protects fee-only
    postings, since paying a charge does not accept an `externalId`;
  - an `Idempotency-Key` on the batch call itself is ignored.
- **Settle a payment under the mode it was made in.** `Payment.accountMode` decides which account a payment
  posts to, not the merchant's current mode. Switching modes is then safe.
- **TEST environment payments are never posted.** Only LIVE money reaches the books.

## 2. Fineract set-up

All of this is created by an idempotent bootstrap in the gateway (runs at start-up, creates only what is
missing, matched by name or `externalId`), so local, staging and production are configured the same way.

- Tenant `default`, one office (Head Office), tenant time zone `Africa/Kampala`.
- Currency **UGX**, 0 decimal places. Amounts are whole shillings everywhere.
- Accounting rule: **cash based** for both savings products.
- Each merchant is a Fineract **client** (`externalId` = gateway merchant id). Client creation happens when the
  merchant is created; existing merchants are backfilled.

### 2.1 Chart of accounts (proposal, for the accountant)

| Code | Name | Type | Used by |
|---|---|---|---|
| 1100 | MTN MoMo collection wallet | Asset | Aggregator deposits (payment type "MTN collection") |
| 1110 | Airtel Money collection wallet | Asset | Aggregator deposits (payment type "Airtel collection") |
| 1200 | Settlement bank account | Asset | Payouts by bank, direct merchants paying invoices |
| 1210 | MTN MoMo disbursement wallet | Asset | Payouts to wallets (later) |
| 1300 | Direct merchant fees receivable | Asset | Overdraft portfolio of the billing product |
| 1900 | Accounting suspense | Asset | Statement differences awaiting investigation; also the savings reference account, so money arriving without a mapped payment type shows up here |
| 2100 | Merchant settlement payable | Liability | Savings control of the settlement product |
| 2110 | Direct merchant prepaid balances | Liability | Savings control of the billing product (credit balances) |
| 2200 | VAT payable | Liability | VAT on fees, once VAT-registered |
| 2210 | Excise duty payable | Liability | Only if excise applies to our fees (open question) |
| 2900 | Transfers suspense | Liability | Required by Fineract's savings products (must be a liability) |
| 3100 | Retained earnings | Equity | Year end |
| 4100 | Collection fee income (aggregator) | Income | Fee charge on the settlement product |
| 4200 | Platform fee income (direct) | Income | Fee charge on the billing product |
| 4300 | Payout fee income | Income | Payout fee, if we pass payout costs on |
| 4900 | Other income | Income | Required penalty and interest mappings; unused |
| 5100 | MTN provider charges | Expense | From MTN statements |
| 5110 | Airtel provider charges | Expense | From Airtel statements |
| 5200 | Payout charges | Expense | Bank and bulk-payment fees we absorb |
| 5300 | Interest on merchant balances (unused) | Expense | Required interest mapping; balances earn no interest |
| 5900 | Bad debts written off | Expense | Uncollectable direct merchant fees |

Payment types ("MTN collection", "Airtel collection", "Bank transfer", "MTN disbursement") are mapped to their
asset account with Fineract's payment-channel-to-fund-source mapping, so each deposit or withdrawal lands on the
right wallet or bank account.

### 2.2 Two savings products, one account per merchant per mode

| | **Merchant settlement** (aggregator) | **Merchant billing** (direct) |
|---|---|---|
| Purpose | What we owe the merchant | What the merchant owes us |
| Normal balance | Credit (we owe) | Debit, shown as overdrawn (they owe) |
| Overdraft | Not allowed | Allowed up to the merchant's credit limit; overdrawn part sits in 1300 |
| Interest | None | None |
| Savings control | 2100 | 2110 |
| Fee income | 4100 | 4200 |
| Account `externalId` | `settle-<merchantId>` | `bill-<merchantId>` |

A merchant gets the account for its current mode when it is created, and the other one the first time it is
needed (a mode switch). Because postings follow the payment's mode, an aggregator merchant that turns direct keeps
its settlement account until the remaining balance is paid out.

Using a savings account for billing as well gives direct merchants the same thing aggregator merchants get: a
per-merchant balance and statement in Fineract, with no separate receivables sub-ledger to build.
A **prepaid** direct merchant is the same product with a credit limit of 0: they top up first, and the gateway
refuses new payments when the balance cannot cover the next fee.

### 2.3 Charges

| Charge | Product | Time type | Calculation |
|---|---|---|---|
| Collection fee | Settlement | Specified due date | Flat; the gateway passes the computed amount |
| Platform fee | Billing | Specified due date | Flat; the gateway passes the computed amount |
| Payout fee | Settlement | Specified due date | Flat; only if we pass payout costs on |
| VAT on fees | Both | Specified due date | Flat; posted to 2200 (see open question Q2) |

The gateway computes fees (they depend on provider, amount bands and per-merchant plans, which Fineract charge
definitions cannot express) and Fineract records them. The computed fee is also stored on the payment so every
fee can be traced to its payment.

## 3. What gets posted

Every row is one Fineract batch request with `enclosingTransaction=true` (all lines succeed or none do) and one
`Idempotency-Key`.

| Gateway event | Fineract calls | Books |
|---|---|---|
| **Aggregator payment SUCCESSFUL** (LIVE) | Deposit gross to `settle-<m>` (payment type = provider collection); add + pay collection fee | Dr 1100/1110 gross, Cr 2100 gross; Dr 2100 fee, Cr 4100 fee |
| **Direct payment SUCCESSFUL** (LIVE) | Add + pay platform fee on `bill-<m>` | Dr 2110 / 1300 fee, Cr 4200 fee (no money moves) |
| **Payout to aggregator merchant** | Withdrawal from `settle-<m>` (payment type = bank or disbursement wallet); optional payout fee | Dr 2100, Cr 1200/1210 |
| **Direct merchant pays an invoice** | Deposit to `bill-<m>` (payment type = bank or wallet) | Dr 1200, Cr 1300 (then 2110 if they overpay) |
| **Provider charges us** (from statements) | Journal entry | Dr 5100/5110, Cr 1100/1110 |
| **Payment reversed by the provider** | Undo the deposit and the fee (transaction adjustment), same key + `-rev` | Mirror of the original |
| **Uncollectable fees written off** | Journal entry, after approval | Dr 5900, Cr 1300 |
| **Statement shows money we did not book** | Journal entry to suspense until explained | Dr wallet, Cr 1900 (or the reverse) |

Not posted: FAILED, EXPIRED and REJECTED payments, and anything in the TEST environment.

Aggregator fees are booked **per payment** rather than at payout. The settlement balance is then always the net
amount owed, and a merchant statement shows each payment with its fee.

## 4. Gateway side

### 4.1 New tables

- `fineract_accounts`: merchant id, mode, Fineract client id, savings account id, product. One row per merchant per
  mode.
- `accounting_postings` (outbox and record): id, key (unique), event type, merchant id, payment / payout /
  invoice id, amount, fee, VAT, status (`PENDING`, `POSTED`, `FAILED`, `DEAD`), attempts, next attempt at, last
  error, Fineract transaction ids, created / posted at.
- `fee_plans`: merchant id (null = platform default), mode, percent (basis points), minimum, cap, VAT on/off,
  effective from / to. A payment uses the plan in force when it succeeded.
- `payments.fee_amount`, `payments.vat_amount`: computed once, at success.
- Later: `payouts`, `settlement_batches`, `invoices`.

### 4.2 Posting worker

- Picks `PENDING` postings due now (ShedLock, like the webhook worker), sends the batch, stores Fineract's
  transaction ids and marks `POSTED`.
- Retries with backoff on network errors and 5xx. A 4xx that is not "already processed" is a bug or a
  configuration problem: after 3 tries the posting goes `DEAD` and raises an alert (metric and the admin
  overview), like dead webhooks.
- Postings for one merchant account go in order, so a payout is never booked before the deposits it pays out.

### 4.3 Balances

- `GET /api/v1/balance` and the UI read a local copy of each Fineract account's balance, refreshed from the
  account summary Fineract returns with every posting and by a periodic sync. The merchant API stays fast and
  keeps working while Fineract is down; the response says how fresh the figure is (`asOf`).
- Statements (per transaction) are read from Fineract on demand, since they are not on the hot path.

### 4.4 Retiring `ledger_entries`

A migration turns each existing CREDIT into a `PENDING` posting, so the books start with what the gateway already
owes. After the cut-over, `LedgerService` and the table are removed.

## 5. Direct merchant billing

*Defaults* (from research of published Ugandan pricing, Nov 2026; configurable per merchant):

| Setting | Default |
|---|---|
| Platform fee | 0.5% of the gross amount of each SUCCESSFUL LIVE payment |
| Minimum / cap per payment | UGX 100 / UGX 2,500 |
| Monthly minimum | Off (UGX 50,000 available) |
| Rounding | Half up to the whole shilling |
| Billing period | Calendar month, Africa/Kampala |
| Invoice | Issued on the 1st, due in 14 days |
| Grace | 7 days after the due date, with reminders |
| On non-payment | Block new payment initiation only (new merchant flag, not `SUSPENDED`). Status queries, callbacks, webhooks and the portal keep working so payments in flight still finish. Lifted automatically when the invoice is paid. |
| Credit limit | UGX 500,000 (a suggestion, not from research: a hard stop before an invoice is even due); 0 = prepaid |
| VAT | Fees are net of VAT; an 18% VAT line is switched on once we are VAT-registered |

The invoice is built from the merchant's billing account transactions for the month in Fineract, so the invoice
and the books cannot disagree. Invoices carry fields for EFRIS (fiscal document number, verification code), filled
once the EFRIS integration exists.

## 6. Aggregator fees and settlement

- *Default* collection fee: 3% of gross (published rate for Flutterwave and Yo! Payments in Uganda), configurable
  per merchant between roughly 1.5% and 3.5%.
- Payouts pay the available settlement balance in batches (schedule and minimum per merchant), recorded by hand
  first: an admin approves a batch, pays it outside the gateway, and enters the bank or wallet reference, which
  books the withdrawal. Automated payouts come later.
- Money becomes available for payout only once the provider statement shows it reached our wallet (see 7).

## 7. Reconciliation

Three-way, daily:

1. **Provider statement ↔ gateway:** every SUCCESSFUL payment appears on the MTN or Airtel statement and the reverse.
2. **Gateway ↔ Fineract:** every POSTED posting exists in Fineract by `externalId`, with the same amounts; no
   posting has stayed `PENDING` past a threshold.
3. **Fineract ↔ statement:** wallet GL balances (1100, 1110) match the statement closing balances, allowing for
   provider charges.

Differences go to the reconciliation report (as today) and, once explained, are posted from suspense.

## 8. Open questions

| # | Question | Who |
|---|---|---|
| Q1 | Does the chart of accounts above match how you want to report? Codes and names are placeholders. | Accountant |
| Q2 | ~~Can a savings charge post VAT to a liability account?~~ **Yes** (phase A spike): the product maps the "VAT on fees" charge to 2200, and paying it books Dr 2100 / Cr 2200. | Answered |
| Q3 | Savings accounts with very many transactions: does posting stay fast at our expected volume (thousands of payments a day per large merchant)? If not, book one deposit per merchant per provider per day and keep payment detail in the gateway. | Load test in phase C |
| Q4 | Does excise duty apply to our fees? Is the fee a VAT-exempt financial service? | Tax adviser |
| Q5 | Bank of Uganda licence and trust account for aggregator mode; whether the trust account is the settlement bank account (1200). | Legal |
| Q6 | Production Fineract: same 1.16.x, its URL, tenant and a service user with only the permissions the gateway needs. | You |
| Q7 | Payouts: bank only, or wallets too? Who may change a merchant's payout details? | You |

## 9. Delivery plan

| Phase | Scope | UI brief |
|---|---|---|
| A | Fineract client in the gateway; idempotent bootstrap (UGX, GL accounts, payment types, charges, both products); Q2 spike. **Done** | No |
| B | Merchant client and accounts in Fineract on create and on mode change; backfill. **Done** | Merchant page shows the Fineract account(s) (brief 0002) |
| C | Fee plans; fee computed at success; posting outbox and worker for aggregator and direct payments; load test (Q3) | Fee plan on merchant settings; fee on payment detail |
| D | Balances from Fineract (`asOf`); retire `ledger_entries` | Balance cards and statements |
| E | Reconciliation: gateway ↔ Fineract checks in the daily report | Report sections |
| F | Invoices, reminders, the "initiation blocked" flag | Invoices list, billing banner in the portal |
| G | Payouts and settlement batches (manual recording) | Payouts screens |

Each phase ships on its own and leaves the books consistent.
