# Merchant integration guide

This guide is for developers connecting a shop, app or billing system to the gateway to collect payments from
MTN MoMo and Airtel Money wallets in Uganda.

The flow has four steps:

1. Your server asks the gateway to collect an amount from a customer's phone number.
2. The customer gets a prompt on their phone and approves it with their PIN, or declines it.
3. The gateway sends your server a signed **webhook** with the result.
4. If you missed the webhook, you can always **ask for the status** yourself.

Payments are asynchronous: creating one only *starts* it. Never treat a payment as paid until you have seen
`SUCCESSFUL` in a verified webhook or a status lookup.

- [Before you start](#before-you-start)
- [Authentication](#authentication)
- [Request a payment](#request-a-payment)
- [Payment statuses](#payment-statuses)
- [Get a payment's status](#get-a-payments-status)
- [Webhooks](#webhooks)
- [Testing](#testing)
- [Errors](#errors)
- [Rate limits](#rate-limits)
- [Going live checklist](#going-live-checklist)

## Before you start

The gateway operator gives you:

| What | Looks like | Notes |
|---|---|---|
| A **TEST API key** | `mk_test_…` | Simulated payments. No real money moves. |
| A **LIVE API key** | `mk_live_…` | Real payments from real wallets. |
| Your **webhook signing secret** | `whsec_…` | Used to verify webhooks. Shown only once. |
| A **merchant portal** login | | View transactions, manage keys and webhooks yourself. |

The base URL is the gateway's address, for example `https://pay.example.com`. All endpoints below are
relative to it. Requests and responses are JSON (`Content-Type: application/json`).

In the merchant portal you can issue and revoke API keys, set your webhook URL, rotate the signing secret,
send a test webhook, and look up any payment.

> Keep API keys and the signing secret on your server. Never put them in a mobile app, a web page or a public
> repository. If a key leaks, revoke it in the portal and issue a new one.

## Authentication

Send your API key as a bearer token on every request:

```http
Authorization: Bearer mk_test_9fQ2…
```

Check that a key works:

```bash
curl https://pay.example.com/api/v1/me -H "Authorization: Bearer $API_KEY"
```

```json
{"merchantCode": "acme-shop", "environment": "TEST", "accountMode": "AGGREGATOR"}
```

The key decides the environment: payments made with a TEST key are TEST payments, and you only see them
through TEST keys. LIVE works the same way.

## Request a payment

`POST /api/v1/payments`

| Header | Required | |
|---|---|---|
| `Authorization: Bearer <key>` | yes | |
| `Idempotency-Key` | yes | 1–128 characters, unique per payment attempt. See [Idempotency](#idempotency). |

| Field | Type | Required | |
|---|---|---|---|
| `amount` | integer | yes | Whole Uganda shillings. Default limits: 500 to 5,000,000 per payment. |
| `msisdn` | string | yes | Customer's number: `0772123456`, `772123456`, `256772123456` or `+256 772 123 456`. |
| `merchantReference` | string | yes | Your order or invoice id, up to 128 characters, **unique** for your account. |
| `description` | string | no | Up to 160 characters. Shown to the customer where the network supports it. |
| `provider` | string | no | `MTN` or `AIRTEL`. Detected from the number's prefix when omitted. |
| `currency` | string | no | `UGX` (the default and the only currency supported). |
| `callbackUrl` | string | no | Send this payment's webhooks here instead of your account's webhook URL. |

```bash
curl https://pay.example.com/api/v1/payments \
  -H "Authorization: Bearer $API_KEY" \
  -H "Idempotency-Key: order-1001-attempt-1" \
  -H "Content-Type: application/json" \
  -d '{"amount": 15000, "msisdn": "0772123456", "merchantReference": "order-1001", "description": "Order 1001"}'
```

Response `202 Accepted`:

```json
{
  "id": "01a1fd8b-6c2e-7a51-9d1f-3f0c2b7f9e10",
  "status": "PENDING",
  "amount": 15000,
  "currency": "UGX",
  "msisdn": "256772123456",
  "provider": "MTN",
  "merchantReference": "order-1001",
  "description": "Order 1001",
  "environment": "TEST",
  "createdAt": "2026-11-21T09:30:12.418Z",
  "updatedAt": "2026-11-21T09:30:12.961Z"
}
```

Store the `id`. The customer now has about 15 minutes to approve the prompt on their phone.

A `202` can already carry a final status. For example, `FAILED` with a `failureReason` when the network
refuses the request outright (an unknown number, say).

### Idempotency

Networks and phones are unreliable, so you will sometimes not know whether your request arrived. Retry it
**with the same `Idempotency-Key` and the same body**. The gateway returns the original payment instead of
charging the customer twice. The response then has `Idempotent-Replayed: true`.

- Same key, different body: `409 IDEMPOTENCY_CONFLICT`.
- New key, but a `merchantReference` you already used: `409 DUPLICATE_REFERENCE`. To retry a failed or expired
  payment for the same order, use a new reference such as `order-1001-2`.

A good key is your reference plus an attempt number: `order-1001-attempt-1`.

## Payment statuses

| Status | Final? | Meaning |
|---|---|---|
| `PENDING` | no | Waiting for the customer to approve on their phone. |
| `SUCCESSFUL` | **yes** | The money was collected. Fulfil the order. |
| `FAILED` | **yes** | Declined, wrong PIN, insufficient balance, unknown number... See `failureReason`. |
| `EXPIRED` | almost | No result from the network within the timeout (about 15 minutes). Treat it as not paid. |

You may briefly see `CREATED` before `PENDING`. Treat it the same way.

**`EXPIRED` is not always the end.** It means the gateway stopped waiting, not that no money moved. The gateway
keeps checking with the network for 48 hours. If the payment later turns out to have succeeded (or failed),
the status changes and you get a **second webhook**. If you sell something you can't take back, such as
airtime or a ticket, accept a late `SUCCESSFUL` after `EXPIRED`: either fulfil the order then or refund the
customer.

`SUCCESSFUL` and `FAILED` never change again.

## Get a payment's status

```bash
curl https://pay.example.com/api/v1/payments/$PAYMENT_ID -H "Authorization: Bearer $API_KEY"
# or by your reference
curl "https://pay.example.com/api/v1/payments?merchantReference=order-1001" -H "Authorization: Bearer $API_KEY"
```

The body has the same shape as the create response. Final payments also have `completedAt`, and successful
ones have `providerTransactionId` (the network's own receipt number, useful when talking to MTN or Airtel).

Rely on webhooks, and use lookups as a backup: for example, a job that checks payments still `PENDING` after
20 minutes. Don't poll every second; see [Rate limits](#rate-limits).

## Webhooks

When a payment reaches `SUCCESSFUL`, `FAILED` or `EXPIRED`, the gateway POSTs an event to your webhook URL (set
it in the portal) or to the payment's `callbackUrl`:

```http
POST /webhooks/momo HTTP/1.1
Content-Type: application/json
User-Agent: MobileMoneyGateway-Webhooks/1.0
X-Webhook-Id: 01a1fdd0-70a2-7d8b-b6ae-52f27362f1a0
X-Webhook-Event: payment.succeeded
X-Signature: t=1795260854,v1=5f2c8a…e9

{"id":"01a1fdd0-70a2-7d8b-b6ae-52f27362f1a0","type":"payment.succeeded","createdAt":"2026-11-21T09:31:02Z",
 "environment":"LIVE","data":{"id":"01a1fd8b-…","status":"SUCCESSFUL","amount":15000,…}}
```

`data` has the same shape as `GET /api/v1/payments/{id}`.

| Event | When |
|---|---|
| `payment.succeeded` | Status became `SUCCESSFUL` |
| `payment.failed` | Status became `FAILED` |
| `payment.expired` | Status became `EXPIRED` |
| `webhook.test` | You pressed "Send test webhook" in the portal or called `POST /api/v1/webhooks/test` |

### Responding

- Reply with any **2xx within 10 seconds**. Do slow work, such as sending emails, after replying.
- Anything else (non-2xx, timeout, connection error) is **retried** after 1 minute, 5 minutes, 30 minutes,
  2 hours, 6 hours and 12 hours. After that the delivery is marked failed. Once your endpoint is fixed, you can
  replay it from the portal.
- Redirects are not followed. Use the final URL.

### Verify every webhook

Anyone can POST to your URL, so check the signature before trusting a webhook:

1. Read the **raw request body** exactly as received, before any JSON parsing.
2. Split `X-Signature` on `,` into `t=<unix seconds>` and `v1=<hex>`.
3. Compute `HMAC-SHA256(key = your whsec_ secret, message = t + "." + rawBody)` as lowercase hex.
4. Compare it with `v1` **in constant time**.
5. Reject the webhook if `t` is more than 5 minutes from your clock (replay protection).

Then **de-duplicate** on `X-Webhook-Id` (also the body's `id`): delivery is at-least-once, so the same event can
arrive more than once. Also make your handler safe to run twice for the same payment, for example
`update orders set paid = true where reference = ? and paid = false`.

Node.js (Express):

```js
const crypto = require("crypto");

app.post("/webhooks/momo", express.raw({ type: "application/json" }), (req, res) => {
  const header = req.get("X-Signature") || "";
  const parts = Object.fromEntries(header.split(",").map((p) => p.trim().split("=", 2)));
  const t = Number(parts.t);
  const expected = crypto.createHmac("sha256", process.env.WEBHOOK_SECRET)
    .update(`${parts.t}.${req.body.toString("utf8")}`).digest("hex");
  const ok = parts.v1 && parts.v1.length === expected.length
    && crypto.timingSafeEqual(Buffer.from(parts.v1), Buffer.from(expected))
    && Math.abs(Date.now() / 1000 - t) <= 300;
  if (!ok) return res.sendStatus(400);

  const event = JSON.parse(req.body.toString("utf8"));
  // de-duplicate on event.id, then handle event.type / event.data.status
  res.sendStatus(200);
});
```

Python (Flask):

```python
import hashlib, hmac, os, time
from flask import Flask, request, abort

@app.post("/webhooks/momo")
def momo_webhook():
    raw = request.get_data()  # raw bytes, before parsing
    parts = dict(p.strip().split("=", 1) for p in request.headers.get("X-Signature", "").split(",") if "=" in p)
    expected = hmac.new(os.environ["WEBHOOK_SECRET"].encode(), f"{parts.get('t')}.".encode() + raw,
                        hashlib.sha256).hexdigest()
    if not hmac.compare_digest(expected, parts.get("v1", "")) or abs(time.time() - int(parts.get("t", 0))) > 300:
        abort(400)
    event = request.get_json()
    # de-duplicate on event["id"], then handle event["type"]
    return "", 200
```

PHP:

```php
$raw = file_get_contents('php://input');
parse_str(str_replace(',', '&', $_SERVER['HTTP_X_SIGNATURE'] ?? ''), $parts);
$expected = hash_hmac('sha256', ($parts['t'] ?? '') . '.' . $raw, getenv('WEBHOOK_SECRET'));
if (!hash_equals($expected, $parts['v1'] ?? '') || abs(time() - (int)($parts['t'] ?? 0)) > 300) {
    http_response_code(400);
    exit;
}
$event = json_decode($raw, true);
// de-duplicate on $event['id'], then handle $event['type']
http_response_code(200);
```

Java: see `WebhookSigner.verify` in the gateway source for a reference implementation.

### Rotating the secret

Rotate the signing secret in the portal if it may have leaked. The new secret is shown once. Webhooks sent
after the rotation are signed with the new secret only, so update your server promptly. During the switch,
accept either secret for a few minutes.

## Testing

TEST keys never touch real wallets. The gateway simulates the customer, and the **last digit** of the phone
number decides what happens (about 3 seconds later):

| Number ends in | Example | Result |
|---|---|---|
| 1 | `0772000001` | Customer declines → `FAILED` |
| 2 | `0772000002` | Customer never answers → `EXPIRED` after the timeout |
| 3 | `0772000003` | Unknown account → `FAILED` immediately in the create response |
| 4 | `0772000004` | Network times out, payment still succeeds → `SUCCESSFUL` once the gateway re-checks it |
| 5 | `0772000005` | Insufficient balance → `FAILED` |
| anything else | `0772123456` | Customer approves → `SUCCESSFUL` |

MTN prefixes are `076`, `077` and `078`; Airtel prefixes are `070`, `074` and `075`.

Check before going live:

- [ ] A successful payment marks the order paid exactly once, even if the webhook arrives twice.
- [ ] Declined and insufficient-balance payments show the customer a clear message (`failureReason`).
- [ ] An expired payment lets the customer try again with a new `merchantReference`.
- [ ] A request retried after a timeout, with the same `Idempotency-Key`, doesn't create a second payment.
- [ ] Webhooks with a wrong signature or an old timestamp are rejected.
- [ ] If your webhook endpoint is down for a while, the retries bring your system up to date.

Your webhook endpoint must be reachable from the gateway. For local development, use a tunnel such as
`cloudflared tunnel --url http://localhost:3000` or ngrok.

## Errors

Errors use [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem details with a stable `code` you can
branch on:

```json
{"type": "about:blank", "title": "Bad Request", "status": 400, "detail": "Invalid Uganda mobile number",
 "code": "INVALID_MSISDN"}
```

| HTTP | `code` | Meaning / what to do |
|---|---|---|
| 400 | `VALIDATION_FAILED` | A field is missing or invalid. `fields` lists which. Fix the request. |
| 400 | `INVALID_MSISDN` | Not a valid Uganda mobile number. Ask the customer to check it. |
| 400 | `PROVIDER_NOT_DETECTED` | The number's prefix isn't MTN or Airtel. Pass `provider` or check the number. |
| 400 | `AMOUNT_LIMIT_EXCEEDED` | Amount below the minimum or above your maximum. |
| 400 | `UNSUPPORTED_CURRENCY` | Only `UGX` is supported. |
| 401 | `UNAUTHORIZED` | No `Authorization` header. |
| 401 | `INVALID_API_KEY` | The key is wrong or revoked. |
| 402 | `BILLING_BLOCKED` | LIVE only, DIRECT mode: new payments are paused because an invoice is overdue or the fees you owe are over your credit limit (`detail` says which). Pay the amount due and payments resume within minutes. Payments already started still finish; status checks and webhooks keep working. |
| 403 | `MERCHANT_SUSPENDED` | Your account is suspended. Contact the gateway operator. |
| 404 | `NOT_FOUND` | No such payment for this key's environment. |
| 409 | `IDEMPOTENCY_CONFLICT` | `Idempotency-Key` reused with a different body. |
| 409 | `DUPLICATE_REFERENCE` | `merchantReference` already used. |
| 422 | `PROVIDER_NOT_CONFIGURED` | The network isn't set up for your account (DIRECT mode). Contact the operator. |
| 429 | `RATE_LIMITED` | Too many requests. Wait for `Retry-After` seconds. |
| 503 | `PROVIDER_UNAVAILABLE` | Payments on that network aren't enabled on this gateway. Contact the operator. |
| 5xx | (may be absent) | Unexpected error. Retry with the **same** `Idempotency-Key`; if it persists, contact support with the `X-Request-Id`. |

Network timeouts and outages while a payment is being requested don't produce an error: the payment stays
`PENDING` and the gateway finds out the result by checking with the network.

Every response has an `X-Request-Id` header. Include it when you contact support. You can also send your
own `X-Request-Id` (8–64 letters, digits, `.`, `_` or `-`) to correlate requests with your logs.

## Rate limits

Each merchant account may make **600 requests per minute** by default (all its keys together). Bursts are fine
up to that number; after that, requests are refused until the allowance refills (10 per second at the
default). The operator can raise your limit.

Every API response has:

```http
RateLimit-Limit: 600
RateLimit-Remaining: 587
```

A refused request gets `429 Too Many Requests` with `code: RATE_LIMITED` and a `Retry-After` header (seconds).
Wait at least that long before retrying, with backoff if it keeps happening.

## Going live checklist

- [ ] Everything in the [Testing](#testing) checklist passes with a TEST key.
- [ ] Get a LIVE key from the portal and store it as a secret on your server (environment variable or secret
      manager), never in code.
- [ ] Your production webhook URL uses **HTTPS** and is set in the portal. Send a test webhook to it.
- [ ] Your server verifies signatures with the production signing secret.
- [ ] Do a small real payment (for example UGX 500) end to end, and check it in the portal.
- [ ] Monitor for payments stuck in `PENDING` for more than 20 minutes and for webhooks failing on your side.
      The portal's overview shows failed webhooks.
