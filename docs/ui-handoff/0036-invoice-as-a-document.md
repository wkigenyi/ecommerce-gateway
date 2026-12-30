# 0036: The invoice as a document: view, print, download, email and preview

Backend commit: the commit that adds this brief · Gateway restart needed: yes (migration V29)

## Why
Until now an invoice was figures on a page. The gateway now makes a real one-page invoice (PDF) with both sides'
details and how to pay. Admins and the merchant can open, print and download it, and it is emailed to the merchant when
issued. The current month can be looked at any day as a draft.

## API changes
Admin paths are under `/api/ui/admin`, portal ones under `/api/ui/portal`. All are new unless marked.

### The PDF
| Path | Role | What |
|---|---|---|
| `GET /invoices/{id}/pdf` | admin, portal | An issued invoice |
| `GET /merchants/{id}/invoice-draft/pdf` | admin | This month so far, marked DRAFT |
| `GET /invoice-draft/pdf` | portal | The same, for the merchant itself |

`application/pdf`, never cached. It opens in the browser; `?download=true` saves it. The file name is in
`Content-Disposition`. The browser cannot call the gateway itself, so the UI needs a route that passes the bytes,
`Content-Type` and `Content-Disposition` on, after its usual sign-in check.

### The same content as JSON
- **Changed:** `GET /invoices/{id}` (admin and portal) and every admin answer with an invoice's details have a new field
  `document`.
- `GET /merchants/{id}/invoice-draft` (admin) and `GET /invoice-draft` (portal) return the same shape for this month.

```json
{"number": "INV-202611-0001", "merchantId": "0199...",
 "issuer": {"legalName": "Example Payments Ltd", "address": "Plot 1, Example Road", "tin": "1000000001",
            "email": "billing@example.com", "phone": null, "bankName": "Example Bank", "bankBranch": null,
            "accountName": "Example Payments Ltd", "accountNumber": "0000000000", "paymentNote": null},
 "missing": [],
 "buyer": {"legalName": "Kampala Books Ltd", "address": null, "tin": null, "code": "kampala-books"},
 "fixed": true, "draft": false, "test": false,
 "periodStart": "2026-11-01", "periodEnd": "2026-11-30", "issuedOn": "2026-12-01", "dueOn": "2026-12-15",
 "graceUntil": "2026-12-22", "currency": "UGX",
 "lines": [{"network": "MTN", "payments": 12, "volume": 420000, "fee": 2100}],
 "payments": 12, "fee": 2100, "vat": 0, "total": 2100, "amountPaid": 0, "amountDue": 2100,
 "efrisFdn": null, "efrisVerificationCode": null}
```

- A draft has `number: null`, and its three dates say when it **will** be issued and due.
- `missing`: what of our own details is not set: `legalName`, `address`, `tin`, `payment` (no bank account and no note).
  Our TIN may be masked, with X or * for digits, until the real one is entered. It is printed as it is; unless `test` is
  true it still counts as missing.
- `fixed`: both sides' details stay as they are on this invoice, whatever is changed in the settings later. They are fixed
  when it is issued, or when first emailed if ours were incomplete then.
- `test`: a test installation. The PDF says not to pay it.
- `lines[].network` and `volume` can be null.

### Sending and correcting (admin)
- `POST /invoices/{id}/send`, no body: emails it with the PDF, again if it went before. Returns the invoice's details.
- `POST /invoices/{id}/details/refresh`, no body: puts today's details of both sides on an unpaid invoice.

### Our details (admin)
- `GET /billing-issuer`: `{"details": {the issuer above}, "missing": ["tin"], "updatedAt": "...", "updatedBy": "..."}`;
  `updatedAt` and `updatedBy` are null until first saved.
- `PUT /billing-issuer`: the ten fields of `issuer`. It **replaces them all**: a field left out or blank is cleared.
  Returns the same as the GET.
- `GET /billing-issuer/changes?limit=20`: `{"items": [{"id", "before", "after", "changedBy", "changedAt"}]}`, newest
  first; `before` is null for the first.

### The merchant's details (admin)
- `GET` / `PUT /merchants/{id}/billing-details`: `{"legalName", "address", "tin"}`, each may be null; the PUT replaces all
  three. Without a legal name, invoices use the merchant's name.

### Messages
- The email is in the notifications list with purpose `INVOICE_ISSUED`, and `attachInvoice: true`.

## Errors
| Call | Status and code | Where to show it |
|---|---|---|
| `PUT /billing-issuer` | 400 `VALIDATION_FAILED` on `tin` (10 characters: digits, or X or * for a masked one), `email`, or `bankName` / `accountName` / `accountNumber` (all three are needed once one is given) | Under the field |
| `PUT /merchants/{id}/billing-details` | 400 `VALIDATION_FAILED` on `tin` | Under the field |
| `POST .../send` | 409 `CONFLICT`: our details are incomplete, or the merchant has no email address | A message; `detail` says which |
| `POST .../details/refresh` | 409 `CONFLICT`: paid (even in part), has its EFRIS number, or our details are incomplete | A message |
| `GET .../invoice-draft` (and `/pdf`) | 409 `CONFLICT`: this merchant gets no invoices (we collect for it) | Don't offer it for these merchants |

## UI work
1. **Invoice page** (`components/billing/invoice-detail.tsx`, admin and portal): "View invoice" opens the PDF in a new tab,
   "Download" saves it. Printing is done from the opened PDF; no print styles are needed.
2. Admin, same page: "Email to merchant" (AlertDialog naming the merchant), then the message appears in the
   list below. With no email provider set, it is there as SKIPPED: say so instead of "Sent". That card is called "Reminders" today: it now holds the invoice email too, so call it "Messages".
   "Update details" only when `amountPaid` is 0 and there is no EFRIS number; say that it puts the current business and
   merchant details on this invoice.
3. When `document.missing` is not empty, admins see: "Your business details are incomplete, so this invoice can't be
   emailed." with a link to the settings.
4. **Settings**: a section "Business details on invoices" with the ten fields in two groups (business; how merchants
   pay), what is still missing, who changed it last, and the changes. Say that merchants pay into this account, and
   confirm in an AlertDialog when a bank field changed. Show addresses as several lines: line breaks are kept.
5. **Merchant page** (`components/merchants/billing-card.tsx`, Direct merchants only): legal name, address and TIN, and
   "Preview this month's invoice" opening the draft PDF in a new tab.
6. **Portal invoices list**: "This month so far", with the draft's total, when it will be issued, and "Preview". Leave it
   out on a 409.
7. **How to pay** (`components/billing/how-to-pay.tsx`): replace the placeholder `HOW_TO_PAY_DETAILS` with
   `document.issuer`: bank, branch, account name, account number, `paymentNote`, and the invoice number as the
   reference. Keep today's "ask your account manager" text when `missing` contains `payment`. Do not show it when
   `document.test` is true.
8. A gateway from before this brief sends no `document`: treat it as absent and hide these parts.

## Out of scope / notes
- Issuing emails each invoice by itself only when our details are complete. Invoices issued before that are sent
  by hand with "Email to merchant".
- The PDF's look is made in the gateway; the UI does not draw an invoice.
- URA's real EFRIS is still not connected. Its numbers are printed when there are any.
