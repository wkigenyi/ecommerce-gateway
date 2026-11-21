# Mobile Money Gateway

Payment gateway that lets merchants request payments from MTN MoMo and Airtel Money wallets (Uganda)
through a single API, and notifies them of the outcome via signed webhooks and a status API.

Java 25 · Spring Boot 4.2 · PostgreSQL · Flyway

## Local development

```bash
docker compose up -d postgres          # Postgres on localhost:5433
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

The `dev` profile enables the mock provider and creates an admin user `admin` / `admin123`.

- Health: http://localhost:8080/actuator/health
- API docs: http://localhost:8080/swagger-ui
- Webhook sink (echoes requests, see `docker compose logs -f webhook-sink`): http://localhost:8081

Run tests (needs Docker for Testcontainers): `./mvnw test`

## Onboarding a merchant (admin API, HTTP Basic)

```bash
# 1. Create merchant -> returns webhookSecret ONCE
curl -u admin:admin123 -H 'Content-Type: application/json' \
  -d '{"code":"demo-shop","name":"Demo Shop","accountMode":"AGGREGATOR","webhookUrl":"http://localhost:8081/"}' \
  http://localhost:8080/api/admin/merchants

# 2. Issue an API key -> returns key ONCE (mk_test_... or mk_live_...)
curl -u admin:admin123 -H 'Content-Type: application/json' -d '{"environment":"TEST"}' \
  http://localhost:8080/api/admin/merchants/{merchantId}/api-keys

# 3. Merchant verifies its key
curl -H 'Authorization: Bearer mk_test_...' http://localhost:8080/api/v1/me
```

DIRECT-mode merchants register their own provider credentials (stored AES-GCM encrypted, never returned):

```bash
curl -u admin:admin123 -X PUT -H 'Content-Type: application/json' \
  -d '{"values":{"subscriptionKey":"...","apiUser":"...","apiKey":"..."}}' \
  http://localhost:8080/api/admin/merchants/{merchantId}/credentials/MTN
# Airtel: {"values":{"clientId":"...","clientSecret":"...","callbackHashKey":"(optional)"}}
```

Other admin endpoints: `GET/PATCH /api/admin/merchants/{id}`, `POST /api/admin/merchants/{id}/webhook-secret`
(rotate), `DELETE /api/admin/merchants/{id}/api-keys/{keyId}` (revoke), `POST/GET/PATCH /api/admin/users`.

## Requesting a payment (merchant API)

```bash
curl -H 'Authorization: Bearer mk_test_...' -H 'Idempotency-Key: order-1001-attempt-1' \
  -H 'Content-Type: application/json' \
  -d '{"amount":15000,"msisdn":"0772123456","merchantReference":"order-1001","description":"Order 1001"}' \
  http://localhost:8080/api/v1/payments
# -> 202 {"id":"...","status":"PENDING",...}

curl -H 'Authorization: Bearer mk_test_...' http://localhost:8080/api/v1/payments/{id}
curl -H 'Authorization: Bearer mk_test_...' 'http://localhost:8080/api/v1/payments?merchantReference=order-1001'
```

- `amount` is whole UGX (default limits 500 to 5,000,000; a merchant `maxAmount` can lower the maximum).
- `provider` (`MTN` / `AIRTEL`) is optional; it is detected from the number prefix.
- Retrying with the same `Idempotency-Key` and body returns the original payment (`Idempotent-Replayed: true`).
  The same key with a different body is `409 IDEMPOTENCY_CONFLICT`; a reused `merchantReference` is
  `409 DUPLICATE_REFERENCE`.
- Statuses: `PENDING` → `SUCCESSFUL` | `FAILED` | `EXPIRED`. `EXPIRED` means the gateway stopped waiting; if the
  provider later reports a final result, that result replaces it.

### Test numbers (TEST keys, mock provider)

When the mock provider is enabled, TEST-key payments are simulated. The last digit of the number decides
the outcome (after `MOCK_COMPLETION_DELAY`, default 3s):

| Last digit | Outcome |
|---|---|
| 1 | Customer declines → `FAILED` |
| 2 | Customer never responds → stays `PENDING` until expired |
| 3 | Rejected at initiation (unknown account) → `FAILED` immediately |
| 4 | Initiation times out but payment succeeds, no callback → resolved by a status check |
| 5 | Insufficient funds → `FAILED` |
| other | Customer approves → `SUCCESSFUL` |

## Configuration

All settings are environment variables; see [.env.example](.env.example). In production you must set
`ENCRYPTION_KEY` (`openssl rand -base64 32`) and keep it stable: it decrypts stored secrets.
