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

The accountant creates the GL accounts (2.1); the gateway lists them under Settings > Fineract and waits for them
(decided 2026-12-29; local development creates them itself). The rest is created by an idempotent bootstrap in the
gateway (runs at start-up, creates only what is missing, matched by name or `externalId`), so local, staging and
production are configured the same way. See docs/fineract.md.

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

Card money adds 1120, 1310, 1950, 2120, 4110, 4310 and 5120, and a third savings product: see section 10.3.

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
- *As built (V30):* every line on that account leads to what is behind it. A deposit or withdrawal is known by its
  external id (the booking key). Fee and VAT lines have none, so the booking keeps their transaction ids
  (`fee_transaction_id`, `vat_transaction_id`) from Fineract's answer. For bookings posted before that, or whose answer
  was lost, `BookingLinesJob` finds them by position, amount and date (a booking's charges come right after its deposit),
  and marks the booking `lines_unclear` rather than guess. Admins open a booking's payments, export them, or find it by
  external id or transaction id (`/api/admin/bookings`).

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
- *As built (gap 5, V23):* reminders by email and SMS to each merchant's billing contacts, once per stage (before
  the due date, on it, overdue, last day of grace, blocked), through the providers set under Settings (SMTP and
  Africa's Talking first; secrets encrypted; a test message before a change is saved). Invoices are submitted to
  EFRIS behind an `EfrisClient` (status PENDING / SUBMITTED / FAILED, retried); only a simulator exists. The real
  URA client needs URA's interface specification, a registered device and keys (go-live, with Q4).
- *As built (V29):* the invoice is a one-page PDF made by the gateway (Apache PDFBox), the same one for the console, the
  portal and the email that goes out when it is issued. Our own and the merchant's details are stored on the invoice
  at that moment, so a later change of address or bank account does not alter issued invoices. The current month can be
  previewed as a draft from the accounting entries.
- Not built: excise duty on fees (Q4 decides whether it applies; it would be a rate on the fee like VAT, booked to
  2210).

## 6. Aggregator fees and settlement

- *Default* collection fee: 3% of gross (published rate for Flutterwave and Yo! Payments in Uganda), configurable
  per merchant between roughly 1.5% and 3.5%.
- Payouts pay the available settlement balance in batches (schedule and minimum per merchant), recorded by hand
  first: an admin approves a batch, pays it outside the gateway, and enters the bank or wallet reference, which
  books the withdrawal. Automated payouts come later.
- Money becomes available for payout only once the provider statement shows it reached our wallet (see 7). As
  built: `gateway.settlement.require-statement` (`PAYOUT_REQUIRE_STATEMENT`), off until statements are imported
  routinely; on, a payment's net is left out of "available" until a statement line matches it.

*As built (phase G):*
- Payout details are set by admins only (bank account or MTN wallet), each change kept with who made it;
  merchants see them masked. A batch needs a second admin to approve it (`require-second-approver`, on by
  default, off in the dev profile).
- Until provider statements are imported (7.1, 7.3), "available" is what is in the books: the Fineract
  settlement balance as last read, less payouts not booked yet and less payouts in an open batch. Today's payments
  wait for their day to be booked.
- A paid payout books a Fineract withdrawal (`po-<line>` key, payment type bank transfer or MTN disbursement),
  through the booking job; the daily check verifies it, and the balance check counts it.
- Payout fees are passed on (decided 2026-11-27): a fee per method (`gateway.settlement.payout-fees`, 0 until the
  charges are known) is fixed on the line when the batch is proposed; the merchant receives amount - fee. A paid
  line books the withdrawal of amount - fee and then, as a booking of its own (`pf-<line>`, kind `PAYOUT_FEE`), the
  `Payout fee` charge: Fineract does not roll back a withdrawal in a batch (10.6).
- *As built (gap 3, V22):* with MTN Disbursements on (`gateway.providers.mtn-disbursement`), an approved line to an
  MTN wallet is sent by the gateway (`PayoutSender`) under a disbursement reference fixed at approval, and its
  result recorded on the line: SUCCESSFUL books the payout, FAILED makes the money available again. A line whose
  send answer was lost is only checked; MTN's 404 (never received) is the one case it is sent again, under the same
  reference, which MTN would refuse if it had it. While a line is being sent it cannot be recorded by hand, and its
  batch cannot be cancelled.
- Airtel wallets are a payout method (GL 1220 "Airtel Money disbursement wallet", payment type "Airtel
  disbursement"), paid by hand from the CSV for now: Airtel's disbursement API needs an encrypted PIN and its
  signing, to wire with Airtel's documentation and keys.
- Funding the disbursement wallets (float) from the bank is a journal entry in Fineract (Dr 1210 / 1220, Cr 1200).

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

*As built (gap 4, V21):*
- Statements of the MTN and Airtel collection wallets are imported by an admin: as JSON, or as the provider's CSV
  export, whose layout (column names, kind words, date format, delimiter) is configured per provider under
  `gateway.statements` because the real exports are still to be collected. A statement must add up: opening +
  credits - debits - transfers out - fees = closing. A line's amount is the transaction's gross and its fee what the
  provider took for it; lines are kept once per provider transaction id, so overlapping statements are fine.
- Each new credit is matched to a successful LIVE aggregator mobile money payment of that provider: by the
  provider's transaction id, or by the id we sent (MTN `externalId` = payment id; Airtel `id` = our reference
  without dashes). One journal entry per statement books, net per account: the provider's fees (Dr 5100 / 5110,
  Cr wallet), transfers out (Dr 1200, Cr wallet), and money in or out nobody can explain, including the difference
  when a credit is for another amount than its payment (to or from 1900). Checked on local Fineract 1.16.1.
- The report's `statements` section lists the lines that did not match, LIVE payments missing from a statement that
  covers their day, and each wallet's last closing balance next to what the gateway has put in it.
- Explaining a suspense line (and posting it from 1900) is by journal entry in Fineract for now.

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

Q8 to Q12 are about card money: see section 10.11.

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

*Asked again (2026-12-31):* the team proposed booking each transaction on its own, to make reconciliation easier. The
need was tracing a Fineract line to its transactions in the console, so day bookings stay and the console opens the
payments behind each line (4.3).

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
| H | Cards: chart additions, payment types, charges and the "Merchant card" product (10.3, 10.4), with the bootstrap adding mappings to existing products; card fee plans; card accounts opened when cards are on. **Done** (V17): card payments are AGGREGATOR and get their card fee; not booked yet | Card fee plan and card account on the merchant page (brief 0017) |
| I | Cards: card day bookings, release and cover job with holdback and reserve (10.6, 10.7); balances and statements; drop `ck_payments_card_test_only`. **Done** (V18): a release or cover is two bookings, the deposit sent only once its withdrawal is POSTED (`after_booking_id`); statements list card payments, and releases and covers are listed with the card money (not as statement lines, like payouts); the 1950 GL balance check waits for phase K, half-way transfers show as bookings PENDING over 2 hours | Card money (held, reserve, releases), card statement, card terms on merchant settings (brief 0018) |
| J | Cards: refunds and disputes booked (admin-recorded disputes first); write-off of card receivables. **Done** (V19): refunds, disputes (OPEN, then WON / LOST / ACCEPTED) and write-offs recorded by admins; a chargeback fee is its own fee-only booking after the withdrawal; a write-off is a deposit with payment type "Card write-off" mapped to 5900, so Fineract books Dr 5900, Cr 1310 (checked on Fineract 1.16.1: a withdrawal past the balance books the overdrawn part to 1310), approved by a second admin | Refunds and disputes on the payment, disputes page, write-offs (brief 0019) |
| K | Cards: Flutterwave settlement import, journal entries, the three reconciliation legs (10.9). **Done** (V20): settlements recorded through the admin API (the Flutterwave adapter will call the same), each with its payments matched by `tx_ref`, as one journal entry Dr 1200 net, Dr 5120 fees, Cr 1120 (outbox `journal_postings`, checked daily by transaction id; checked on local Fineract 1.16.1); the report's `cards` section lists settlement lines that do not match, LIVE card payments not settled within 3 days, releases and covers left half-way (the 1950 check, from the gateway's side), stuck journal entries, and 1120 as the gateway has it next to Flutterwave's last reported balance | Settlements, journal entries, report sections (brief 0020) |

Each phase ships on its own and leaves the books consistent.

## 10. Card money (aggregator, Flutterwave)

Status: **draft for review** (2026-11-27). Nothing in this section is built. It follows the decisions of Nov 27:
Flutterwave's hosted checkout (v3 Standard), aggregator model (card money lands with us), Bank of Uganda licence
assumed held (Q5). Figures marked *placeholder* are configurable and are confirmed at go-live (Flutterwave's rate,
tax, the accountant's sign-off).

### 10.1 What is different about card money

Mobile money reaches our wallet within seconds and is final. Card money is neither:

- **It arrives later, and net.** Flutterwave takes its fee (*placeholder* 4.8%, the published rate, plus VAT) and
  settles the rest to our bank about a day later. Until then Flutterwave owes it to us.
- **It can be taken back for months.** A cardholder can dispute a payment for up to about 180 days (scheme rules,
  Stanbic's contract and DPO's reserve all say 180). Flutterwave takes the disputed amount from our balance at once
  and returns it only if the dispute is won. Under the aggregator model we carry that for every merchant, even
  after we have paid the merchant out.
- **Refunds take money out again,** at the payer's or merchant's request (the refund API is gap 6; this section
  covers only the books).

So card money is **held** for a while before a merchant can be paid it, part of it is **kept back** for longer as a
reserve against chargebacks, and a merchant can end up **owing** us after a chargeback.

### 10.2 Decisions taken in this design

| # | Decision | Why |
|---|---|---|
| C1 | **Every card payment is aggregated, whatever the merchant's mode.** A DIRECT merchant that takes cards gets a card account and a settlement account too, and is paid out its card money like an aggregator merchant. Card payments are made with the platform's Flutterwave account only; merchants never bring their own. The payment's `account_mode` is `AGGREGATOR` for every card payment. | Follows from the aggregator model. **Confirmed 2026-11-27:** no merchant processes its own cards; every card payment goes through the platform's Flutterwave account. |
| C2 | **Card money goes into a third savings product, "Merchant card"** (`card-<m>`), not into the settlement account. Released money moves from there to `settle-<m>` once a day. | Holdback, reserve and chargebacks stay in one account, visible per merchant in Fineract. The settlement product, its "never overdrawn" rule and the payout code do not change: payouts still pay what is in `settle-<m>`. |
| C3 | **The card account may be overdrawn**, like the billing product: a chargeback or refund is booked whatever the balance. The overdrawn part is a receivable (1310). | A chargeback happens whether or not the merchant has money with us; Fineract must never refuse to record it. The gateway prevents everything else (releases, payouts) from overdrawing it. |
| C4 | **Our card fee is fixed when the payment succeeds and is not returned on a refund or chargeback** (*placeholder*, a setting). | Flutterwave keeps its own fee on a refund. Same rule as mobile money fees: fixed once, never recomputed. |
| C5 | **The processor's side is booked as GL journal entries,** not on merchant accounts: Flutterwave's fee to us, its settlements to our bank, its chargeback fees. | These are between us and Flutterwave. Merchant balances only change by what the merchant is charged. |

### 10.3 Chart of accounts additions (for the accountant)

| Code | Name | Type | Used by |
|---|---|---|---|
| 1120 | Card processor receivable (Flutterwave) | Asset | Card deposits (payment type "Flutterwave card"); what Flutterwave holds for us until it settles |
| 1310 | Merchant card receivable | Asset | Overdraft portfolio of the card product: merchants owing us after chargebacks or refunds |
| 1950 | Card release clearing | Asset | Fund source of the daily release, out of `card-<m>` and into `settle-<m>`; 0 once every release and cover has both its steps booked |
| 2120 | Merchant card balances held | Liability | Savings control of the card product |
| 4110 | Card fee income | Income | Card fee charge on the card product |
| 4310 | Chargeback fee income | Income | Chargeback fee passed on to the merchant, if any |
| 5120 | Card processor charges | Expense | Flutterwave's fee per payment and its chargeback fees, from its settlement reports |

Write-offs of uncollectable card receivables use 5900, like direct merchant fees.

### 10.4 Fineract set-up additions

- **Payment types:** "Flutterwave card" (fund source 1120), "Card release" (fund source 1950).
- **Charges:** "Card fee", "Chargeback fee" (flat, specified due date, the gateway passes the amount, like the
  others). "VAT on fees" is reused.
- **Savings product "Merchant card"** (`MCRD`, `card-<m>`): cash based, no interest, overdraft allowed with a
  backstop limit like billing, overdraft portfolio 1310, control 2120, fee income 4110, Chargeback fee → 4310,
  VAT on fees → 2200, write-off 5900.
- **The settlement product gains the "Card release" channel** (→ 1950), so a release deposit does not land in
  suspense. This is the first change to an existing product: the bootstrap today only creates what is missing
  (`FineractBootstrap.ensureProducts`). It must learn to add missing payment channel and charge mappings to an
  existing product, which Fineract allows (Q8, answered).
- The card account is opened when an admin turns cards on for the merchant (`merchants.cards_enabled`), by
  `MerchantAccountsJob`, together with the settlement account if the merchant (DIRECT) has none.

### 10.5 Fees

- `merchant_fee_plans` and the platform defaults gain a payment method: a plan is per merchant, mode and method.
  Card plans exist for `AGGREGATOR` only (C1).
- *Placeholder* default card fee: **5.5%** of gross (Flutterwave's published 4.8% plus a margin), no minimum, no
  cap; VAT as for other fees (off until VAT registration, Q4). Set at go-live, once Flutterwave's rate is
  negotiated.
- Flutterwave's default is for the payer to bear its charge. We switch that off on our account: the payer pays the
  merchant's price, and the merchant pays our card fee.
- The card fee is computed and stored on the payment when it succeeds (`payments.fee_amount`, `vat_amount`), in
  every environment, like mobile money; only LIVE payments get an entry (TEST ones too with `BOOK_TEST_PAYMENTS`,
  on test installations: README, Balances and statements).

### 10.6 What gets posted

Same rules as section 3: one Fineract batch per booking, all or nothing, a stable key, and payments booked per
day. New booking kinds:

| Gateway event | Fineract calls | Books |
|---|---|---|
| **Card payments of a day** (`CARD_PAYMENT`, LIVE) | Deposit the day's gross to `card-<m>` (payment type "Flutterwave card"); add + pay card fee and VAT | Dr 1120, Cr 2120 gross; Dr 2120, Cr 4110 fee; Dr 2120, Cr 2200 VAT |
| **Release** (`CARD_RELEASE`, daily per merchant) | Withdrawal from `card-<m>`, then deposit to `settle-<m>`, both payment type "Card release": two steps (see below) | Dr 2120, Cr 1950; Dr 1950, Cr 2100 |
| **Cover** (`CARD_COVER`) when the card account is overdrawn and the settlement account has money | The reverse of a release, at most what is available in `settle-<m>` | Dr 2100, Cr 1950; Dr 1950, Cr 2120 |
| **Refund** (`CARD_REFUND`) | Withdrawal from `card-<m>` (payment type "Flutterwave card") | Dr 2120, Cr 1120 |
| **Refund failed at Flutterwave** (`CARD_REFUND_REVERSAL`) | Deposit back to `card-<m>` (payment type "Flutterwave card") | Dr 1120, Cr 2120 |
| **Chargeback opened** (`CHARGEBACK`) | Withdrawal from `card-<m>` of the disputed amount; then, as its own step, add + pay the chargeback fee if passed on | Dr 2120, Cr 1120; Dr 2120, Cr 4310 fee |
| **Chargeback won** (`CHARGEBACK_REVERSAL`) | Deposit back to `card-<m>` (payment type "Flutterwave card"); the chargeback fee is not returned | Dr 1120, Cr 2120 |
| **Flutterwave's fee** (from its settlement report, per day) | Journal entry | Dr 5120, Cr 1120 |
| **Flutterwave settles to our bank** | Journal entry | Dr 1200, Cr 1120 |
| **Flutterwave's chargeback fee to us** | Journal entry | Dr 5120, Cr 1120 |
| **Uncollectable card receivable written off** | Deposit to `card-<m>` (payment type "Card write-off", fund source 5900), after a second admin's approval | Dr 5900, Cr 1310 |

Not posted: card payments that fail or expire, and anything in the TEST environment, as for mobile money.

**Keys.** Day bookings use the existing format with product letter `C` and provider letter `W` (Flutterwave; `F`
already means fee-only): `20261127-CW1-<merchant>`. The others follow the payout pattern: `rl-<yyyymmdd>-<merchant>`
(release; the deposit side adds `-in`), `cv-<yyyymmdd>-<merchant>` (cover), `rf-<refund id>`, `rfr-<refund id>` (put back), `cb-<dispute id>`,
`cbr-<dispute id>`. All base64url ids, within the 42 characters of section 4.1. Journal entries carry the key as
their reference number and as the `Idempotency-Key`. Fineract 1.16.1 does not keep the reference number unique
(Q10, checked): a repeat within its idempotency cache is answered from the cache, and before any retry the gateway
looks the entry up by its date and reference, so a repeat after the cache has expired is not sent either.

**Withdrawals are never batched with anything else.** Fineract does not roll back a withdrawal that is part of a
batch (Q9), so a booking with a withdrawal is sent as steps, one Fineract call each, every step with its own
external id (`<key>` for the withdrawal, `<key>-in` for the deposit) or `Idempotency-Key` (a fee). The booking
records each step as it is accepted and resumes at the first step not done; a step Fineract already has is found
by its external id, as today. Between the two steps of a release or cover the money sits in 1950, so the daily
check allows 1950 to equal the releases and covers half-way through, and reports anything else, or a booking
half-way for over 2 hours. Deposits with their fees (the card day booking, chargeback won) stay one batch, as for
mobile money.

**Order.** Bookings for one merchant's accounts go in order (section 4.2), and that now spans both accounts: a
release is never sent before the card deposits it releases, and a payout never before the release it pays out.

### 10.7 Holdback and reserve: what is released each day

Card money is released from `card-<m>` to `settle-<m>` by a daily job, after the day's card bookings, per
merchant. It releases what the card account holds beyond what must stay:

```
must stay = net card money of payments made in the last H days          (holdback)
          + R% of net card money of payments made in the last D days     (rolling reserve)
release   = max(0, card balance − must stay)
```

*Net* is gross less our card fee and VAT. *Card balance* is the live balance of section 4.3 (booked plus pending).
Chargebacks and refunds lower the card balance, so they reduce or stop releases without any special rule, and a
reserve released after D days funds a chargeback that comes later.

| Setting | *Placeholder* default | Per merchant |
|---|---|---|
| Holdback H | 2 days (Flutterwave settles next day, plus a day's margin) | Yes |
| Reserve R | 10% | Yes, including 0 |
| Reserve period D | 120 days | Yes |

Once Flutterwave settlements are imported (10.9), "held for H days" becomes "until Flutterwave has settled it to
our bank", as section 6 already intends for mobile money: money is paid out only once it has reached us.

**When the card account is overdrawn** (a chargeback larger than what is held), nothing is released, and the job
books a **cover** from `settle-<m>`, at most what is available there for payout (section 6), so mobile money and
earlier card earnings pay back the chargeback before they are paid out. What remains overdrawn is the merchant's
debt (1310), shown on the merchant page and recovered from later card payments as they arrive; writing it off
needs approval, as for direct merchant fees.

A merchant whose cards are turned off keeps its card account until it is empty: the reserve is still released
after D days, and chargebacks are still booked.

### 10.8 Balances, payouts and statements

- The merchant's balances (section 4.3) gain the card account: **held** (the card balance), of which **reserve** is
  shown separately, and the date the next part becomes available.
- **Available for payout** does not change: it is what is in `settle-<m>`, less payouts not booked and payouts in
  an open batch. Released card money simply arrives there.
- Statements gain card lines: each payment with its fee; each release, refund, chargeback and cover.
- A DIRECT merchant taking cards (C1) needs payout details and appears in settlement batches. Its platform-fee
  invoices are unchanged: card fees are deducted from card money, never invoiced.

### 10.9 Reconciliation additions

Section 7's three legs, for cards:

1. **Flutterwave ↔ gateway:** every successful card payment is in Flutterwave's transactions for the day, at the
   same amount, and the reverse; every refund and chargeback too. Uses Flutterwave's transactions and settlements
   APIs (no file upload needed), daily.
2. **Gateway ↔ Fineract:** the existing check covers the new booking kinds as they are (each posted booking exists
   by `externalId` with its amount; each account's balance equals its bookings). Added: 1950 equals the releases and covers half-way through (normally 0), and every
   journal entry the gateway sent exists.
3. **Fineract ↔ Flutterwave:** the GL balance of 1120 equals what Flutterwave reports as not yet settled to us,
   once its fees and chargebacks are booked.

Differences go to the reconciliation report, as now.

### 10.10 Gateway side

- **Tables:** `card_disputes` (payment, amount, reason, state `OPEN` / `WON` / `LOST` / `ACCEPTED`, deadline,
  chargeback fee, booking ids); `card_refunds` (payment, amount, processor reference, state); `merchant_card_terms`
  (holdback H, reserve R, period D, null = platform default); `processor_settlements` (Flutterwave settlement id,
  day, gross, fee, net, bank reference, booked journal entries).
- `accounting_entries` / `accounting_bookings` gain the kinds `CARD_PAYMENT`, `CARD_RELEASE`, `CARD_COVER`,
  `CARD_REFUND`, `CARD_REFUND_REVERSAL`, `CHARGEBACK`, `CHARGEBACK_REVERSAL`, and the product `MERCHANT_CARD`. Journal entries get their own
  outbox rows (kind `JOURNAL_ENTRY`, no merchant account), sent by the same job.
- `FineractPoster` gains stepped bookings (withdrawal, then deposit or fee, each its own call) and journal entries;
  `accounting_bookings` gains the step reached (`steps_done`) and each step's Fineract transaction id.
- `CardProcessor` gains refund, dispute listing and settlement listing (the adapter work of gap 1).
- Disputes are recorded by an admin first (like payouts: the money is real, so a person confirms it), from
  Flutterwave's dashboard or its chargeback API; automatic import later.
- The migration that adds card accounting drops `ck_payments_card_test_only` (V13). The other TEST-only guards
  (`CardPaymentService`, `Payment.createCard`, session creation) are lifted with the Flutterwave adapter, not before.

### 10.11 Open points for this section

| # | Question | Who |
|---|---|---|
| Q8 | ~~Can a payment channel mapping be added to an existing savings product?~~ **Yes** (2026-11-27): a channel can be added to a product and mapped to any GL account. The settlement product gains "Card release" → 1950. | Answered |
| Q9 | ~~Does a batch with a withdrawal roll back as one?~~ **No** (2026-11-27): in Fineract a withdrawal in a batch is done independently and is not rolled back. Bookings with a withdrawal are sent as separate steps (10.6). | Answered |
| Q10 | ~~Can a journal entry be sent twice safely and found again?~~ **Yes, with care** (2026-11-27, checked on local 1.16.1 in phase K): the reference number is *not* unique (the same entry posted twice made two entries), but an `Idempotency-Key` makes a repeat answer from the cache, and an entry is found again by date and reference (`GET /journalentries?manualEntriesOnly=true&fromDate=…&toDate=…`, reference in each item). The gateway does both. | Answered |
| Q11 | Placeholders to confirm at go-live: card fee 5.5%, holdback 2 days, reserve 10% for 120 days, card fee kept on refunds, chargeback fee passed on at Flutterwave's charge. | You, at go-live |
| Q12 | Accountant: Flutterwave's VAT on its fee (input VAT, if we are registered) is booked to 5120 with the fee until Q4 is answered. | Accountant |
