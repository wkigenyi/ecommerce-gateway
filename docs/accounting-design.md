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
- **Exactly once.** Every posting has a stable key derived from the gateway event (`<yyyymmdd>-<S|B><M|A|F><seq>-<merchant>`
  for a day of payments, `payout-<payoutId>`, ...). Verified against Fineract 1.16.1:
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

Every row is one Fineract batch request with `enclosingTransaction=true` (all lines succeed or none do), with an
`Idempotency-Key` on each request in it.

**Payments are booked per day, not one by one** (Q3): all of a day's successful LIVE payments for one merchant
account and provider become one batch (one deposit of the day's gross, one fee, one VAT line), dated that day. The
gateway keeps each payment's amount, fee and VAT, and which day's booking it is in.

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

Aggregator fees are booked with each day's payments rather than at payout. Once a day is booked, the settlement
balance is the net amount owed; a merchant statement lists each payment with its fee from the gateway, and Fineract
shows one line per day and provider.

## 4. Gateway side

### 4.1 New tables

- `fineract_accounts`: merchant id, mode, Fineract client id, savings account id, product. One row per merchant per
  mode.
- `accounting_entries`: one row per payment to book (kind, merchant, product, payment, provider, amount, fee, VAT,
  value date) and the booking it ended up in (null while its day is open).
- `accounting_bookings` (the outbox): one row per merchant account, provider and day: key
  `<yyyymmdd>-<S|B><M|A|F><seq>-<merchant id, base64url>` (the deposit's externalId in Fineract; at most 42
  characters, since Fineract keeps an Idempotency-Key, key + `:deposit`, in 50), payment
  count, totals, status (`PENDING`, `POSTED`, `DEAD`), attempts, next attempt at, last error, Fineract transaction
  id, created / posted at. `seq` > 1 holds payments that arrived after their day was already booked.
- `fee_plans`: merchant id (null = platform default), mode, percent (basis points), minimum, cap, VAT on/off,
  effective from / to. A payment uses the plan in force when it succeeded.
- `payments.fee_amount`, `payments.vat_amount`: computed once, at success.
- Later: `payouts`, `settlement_batches`, `invoices`.

### 4.2 Posting worker

- Each run first closes the days that are over (Africa/Kampala, 10 minutes after midnight so payments finishing at
  23:59 are in): their entries are grouped into bookings. It then picks `PENDING` bookings due now (ShedLock, like
  the webhook worker), sends each batch, stores Fineract's transaction id and marks `POSTED`.
- Retries with backoff on network errors and 5xx. A 4xx that is not "already processed" is a bug or a
  configuration problem: after 3 tries the booking goes `DEAD` and raises an alert (metric and the admin
  overview), like dead webhooks.
- Bookings for one merchant account go in order, so a payout is never booked before the deposits it pays out.

### 4.3 Balances

- A balance is the last balance read from the merchant's Fineract account (`booked`, as of `asOf`) plus the
  payments not in that figure yet (`pending`): entries whose day is not booked, or whose booking was posted after
  the read. Merchants see live figures although Fineract trails by up to a day, and the merchant API stays fast
  and keeps working while Fineract is down.
- The copy (`fineract_merchant_accounts.fineract_balance`, `balance_synced_at`) is read after every booking and for
  any account not read for 10 minutes, by the booking job itself, so a booking is never counted in both parts.
  Anything booked in Fineract by hand (payouts, adjustments) shows at the next read.
- Statements come from the gateway, one line per payment (Fineract has one line per day and provider). Admins
  can also see the account as Fineract has it, read on demand.

### 4.4 Retiring `ledger_entries`

V6 turned each existing CREDIT into an entry, booked with its day on the first run. V8 (phase D) copies any
credit still missing one and drops the table; `LedgerService` is gone. The admin `/ledger` endpoint and the
report's `missingLedgerCredits` name were kept until the UI moved (brief 0004), then removed.

## 5. Direct merchant billing

*Defaults* (from research of published Ugandan pricing, Nov 2026; configurable per merchant):

| Setting | Default |
|---|---|
| Platform fee | 0.5% of the gross amount of each SUCCESSFUL LIVE payment |
| Minimum / cap per payment | UGX 100 / UGX 2,500 |
| Monthly minimum | None (decided 2026-11-27: not wanted) |
| Rounding | Half up to the whole shilling |
| Billing period | Calendar month, Africa/Kampala |
| Invoice | Issued on the 1st, due in 14 days |
| Grace | 7 days after the due date, with reminders |
| On non-payment | Block new payment initiation only (new merchant flag, not `SUSPENDED`). Status queries, callbacks, webhooks and the portal keep working so payments in flight still finish. Lifted automatically when the invoice is paid. |
| Credit limit | UGX 500,000 (a suggestion, not from research: a hard stop before an invoice is even due); 0 = prepaid |
| VAT | Fees are net of VAT; an 18% VAT line is switched on once we are VAT-registered |

*As built (phase F):*
- The invoice totals come from the month's accounting entries (the same figures booked in Fineract, one booking a
  day), not from reading Fineract: the daily check (section 7) proves Fineract has exactly those bookings, so the
  invoice and the books still cannot disagree, and invoicing does not depend on Fineract being up.
- Invoice payments are recorded by an admin and booked as deposits to the billing account (`ip-<payment>` key,
  payment type = bank or wallet), through the same booking job and check as payments.
- Blocking checks two things: an invoice unpaid past grace, and fees owed over the credit limit. It is stored per
  merchant (`merchant_billing`) and re-checked every 5 minutes and after each invoice payment, so initiation only
  reads one row. Only LIVE initiation is blocked.
- Not built yet: reminders by email or SMS (no channel exists; the portal shows what is due and when), the
  EFRIS fiscalisation (the invoice has the fields, set by hand).
- Invoices carry fields for EFRIS (fiscal document number, verification code), filled once the EFRIS integration
  exists.

## 6. Aggregator fees and settlement

- *Default* collection fee: 3% of gross (published rate for Flutterwave and Yo! Payments in Uganda), configurable
  per merchant between roughly 1.5% and 3.5%.
- Payouts pay the available settlement balance in batches (schedule and minimum per merchant), recorded by hand
  first: an admin approves a batch, pays it outside the gateway, and enters the bank or wallet reference, which
  books the withdrawal. Automated payouts come later.
- Money becomes available for payout only once the provider statement shows it reached our wallet (see 7).

*As built (phase G):*
- Payout details are set by admins only (bank account or MTN wallet), each change kept with who made it;
  merchants see them masked. A batch needs a second admin to approve it (`require-second-approver`, on by
  default, off in the dev profile).
- Until provider statements are imported (7.1, 7.3), "available" is what is in the books: the Fineract
  settlement balance as last read, less payouts not booked yet and less payouts in an open batch. Today's payments
  wait for their day to be booked.
- A paid payout books a Fineract withdrawal (`po-<line>` key, payment type bank transfer or MTN disbursement),
  through the booking job; the daily check verifies it, and the balance check counts it.
- No payout fee yet (the `Payout fee` charge exists, unused). **Decided 2026-11-27:** payout fees are passed on,
  deducted from the payout and booked with this charge, once disbursements are automated. No Airtel wallet payouts: there is no Airtel
  disbursement wallet in the chart of accounts.

## 7. Reconciliation

Three-way, daily:

1. **Provider statement ↔ gateway:** every SUCCESSFUL payment appears on the MTN or Airtel statement and the reverse.
2. **Gateway ↔ Fineract** (phase E): every POSTED booking exists in Fineract (the deposit by `externalId`, a
   fee-only booking by its transaction id) with the same amount, not reversed, and equals the sum of its entries;
   every open account's Fineract balance equals the net of the bookings posted to it; no booking is DEAD or has
   stayed `PENDING` over 2 hours, and no day is left open.
   - The Fineract part runs at 01:00 Kampala (or on demand) and is stored per day, so the report never waits on
     Fineract. Each booking is checked until it passes once (`verified_at`), so late and retried bookings are
     covered too.
   - A balance difference is usually something booked in Fineract by hand. It stays in the report until the
     gateway knows about it (payouts, phase G) or it is put right.
   - A booking posted while its account is read could look like a difference, so the expected balance is taken
     before and after the read, and only a difference from both is reported.
3. **Fineract ↔ statement:** wallet GL balances (1100, 1110) match the statement closing balances, allowing for
   provider charges.

Differences go to the reconciliation report (as today) and, once explained, are posted from suspense.

## 8. Open questions

| # | Question | Who |
|---|---|---|
| Q1 | Does the chart of accounts above match how you want to report? Codes and names are placeholders. Signed off before go-live; not a blocker for building (2026-11-27). | Accountant |
| Q2 | ~~Can a savings charge post VAT to a liability account?~~ **Yes** (phase A spike): the product maps the "VAT on fees" charge to 2200, and paying it books Dr 2100 / Cr 2200. | Answered |
| Q3 | ~~Does posting stay fast as a savings account fills up?~~ **No** (phase C load test, see 8.1): we book per day instead. | Answered |
| Q4 | Does excise duty apply to our fees? Is the fee a VAT-exempt financial service? Answered by go-live; until then VAT and excise are configurable placeholders (VAT off, excise 0) (2026-11-27). | Tax adviser |
| Q5 | Bank of Uganda licence and trust account for aggregator mode; whether the trust account is the settlement bank account (1200). Now also for cards: aggregator model with Flutterwave chosen 2026-11-27. **Working assumption (2026-11-27): we hold the licence**, covering card aggregation, and 1200 is the trust account; documents confirmed at go-live. | Legal |
| Q6 | Production Fineract: same 1.16.x, its URL, tenant and a service user with only the permissions the gateway needs. Supplied at go-live; the connection is set under Settings. | You |
| Q7 | Payouts: bank only, or wallets too? Who may change a merchant's payout details? **Confirmed 2026-11-23** (as built in phase G): bank and MTN wallet; admins only, with history, and a second admin approves each batch. Revisit if requirements change. | You |

### 8.1 Q3: why payments are booked per day

*Load test* (phase C, local Fineract 1.16.1, Nov 2026): 3,000 payment-style batches (deposit, fee add, fee pay) on
one savings account. No errors and the final balance was exact, but every booking was slower than the one before:

| Bookings already on the account | Time per booking |
|---|---|
| 0 | 0.31 s |
| 1,000 | 0.84 s |
| 2,000 | 1.57 s |
| 3,000 | 2.37 s |

Fineract loads and recalculates the account's whole transaction history on every new transaction. Its
"pivot date" setting (global configs 38/39, `allow-backdated-transaction-before-interest-posting`) only limits that
to transactions after the last interest posting; our accounts earn 0% so it never applies (tried, no gain,
settings put back). One booking per payment would reach seconds per payment within days for a busy merchant.

*Decision:* one booking per merchant account, provider and day (about three Fineract transactions per account per
day, ~1,100 a year). The cost is that Fineract trails by up to a day; the gateway covers it with live balances (4.3).

*Alternative paths*, if the day booking stops being enough or the lag becomes a problem:
- **Shorter periods** (hourly bookings): less lag, ~24x more transactions. Only the close rule and the key change.
- **Account rollover**: open a fresh savings account per merchant each year (or at a transaction count) and carry
  the balance over, so no account grows without end. Needed eventually even with day bookings, after several years.
- **Per-payment bookings** again: only with rollover at a low transaction count, or a Fineract release that stops
  re-reading the full history (worth re-running the load test, `scripts/fineract-load.sh`, on each upgrade).
- **GL journal entries** instead of savings transactions: journal entries do not reload an account's history, but
  merchant balances would then be GL sub-accounts or computed by the gateway, losing Fineract's per-merchant
  savings view.

## 9. Delivery plan

| Phase | Scope | UI brief |
|---|---|---|
| A | Fineract client in the gateway; idempotent bootstrap (UGX, GL accounts, payment types, charges, both products); Q2 spike. **Done** | No |
| B | Merchant client and accounts in Fineract on create and on mode change; backfill. **Done** | Merchant page shows the Fineract account(s) (brief 0002) |
| C | Fee plans; fee computed at success; day bookings (outbox and worker) for aggregator and direct payments; load test (Q3). **Done** | Fee plan on merchant settings; fee and booking on payment detail (brief 0003) |
| D | Balances from Fineract (`asOf`) plus what is not booked yet; statements; retire `ledger_entries`. **Done** | Balance cards and statements (brief 0004) |
| E | Reconciliation: gateway ↔ Fineract checks in the daily report. **Done**; the deprecated `/ledger` and `missingLedgerCredits` removed once the UI applied brief 0004 | Report sections (brief 0005) |
| F | Invoices, invoice payments, the "initiation blocked" flag (overdue or over the credit limit). **Done**; reminders are the portal banner only, no email/SMS yet | Invoices list, billing banner in the portal (brief 0006) |
| G | Payouts and settlement batches (manual recording). **Done** | Payouts screens (brief 0007) |

Each phase ships on its own and leaves the books consistent.
