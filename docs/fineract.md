# Apache Fineract (local)

Fineract is the accounting source of record. Locally we run **1.16.1** next to the gateway. Production uses a
separate Fineract whose details are configured per environment.

## Image

Apache publishes no image for 1.16.x (Docker Hub's versioned tags stop at 1.12.1), so build it once from the
release tag. It needs JDK 25 and Docker; the build takes about 8 minutes.

```bash
git clone --depth 1 --branch 1.16.1 --config core.autocrlf=input --config core.longpaths=true \
    https://github.com/apache/fineract.git fineract-1.16.1
cd fineract-1.16.1
JAVA_HOME="/c/Program Files/Zulu/zulu-25" ./gradlew --no-daemon :fineract-provider:jibDockerBuild -x test \
    --image=fineract:1.16.1
```

## Run

```bash
docker compose --profile fineract up -d     # fineract-db (Postgres 18, :5434) and fineract (:8090)
```

To run the gateway in Docker as well, add its profile. It then waits for Fineract to be healthy and reaches it
at `http://fineract:8080/fineract-provider/api/v1` (set `FINERACT_BASE_URL` in `.env` to point it elsewhere):

```bash
docker compose --profile app --profile fineract up -d
```

First start creates the schema and takes a few minutes. Ready when this returns `UP`:

```bash
curl http://localhost:8090/fineract-provider/actuator/health
```

- API base: `http://localhost:8090/fineract-provider/api/v1`
- Every call sends `Fineract-Platform-TenantId: default` and HTTP Basic auth. Local login: `mifos` / `password`.
- Plain HTTP locally (`FINERACT_SERVER_SSL_ENABLED=false`); production must be HTTPS.
- Tenant time zone: `Africa/Kampala`.
- `FINERACT_IDEMPOTENCY_KEY_VALIDATION_ENABLED=true`: a write repeated with the same `Idempotency-Key` header
  returns the first result instead of posting twice. Savings accounts and their transactions also take an
  `externalId` and can be fetched by it (`/savingsaccounts/external-id/{id}/transactions/external-id/{txId}`).

## Not production settings

Default credentials, a well-known master password, no TLS and no `test` Spring profile hardening review. Never
reuse this setup outside local development.

## Gateway set-up

With `gateway.fineract.enabled=true` (on in the `dev` profile) the gateway sets Fineract up itself shortly
after start-up: it enables UGX and creates the chart of accounts, payment types, fee charges and the two merchant
savings products declared in `AccountingSetup` (see docs/accounting-design.md). It only creates what is missing,
so it runs on every start; if Fineract is down it retries every minute without holding up payments. An existing
item that contradicts the declaration (for example a GL code with another account type) is never changed: the
set-up logs the conflict and stops for a person to fix it. Metric `gateway.fineract.ready` is 1 once done.

`scripts/dev-restart.ps1` starts Postgres and Fineract before the gateway. To start Fineract from scratch, remove
its data and restart:

```bash
docker compose --profile fineract rm -sf fineract fineract-db
docker volume rm mobile-money_fineract-pgdata
```

## Changing the connection from the console

Fineract need not run next to the gateway, so its connection can be changed under Settings > Fineract in the
admin console without a redeploy: address (`FINERACT_BASE_URL`), tenant, user name, password, connect and read
timeouts. The environment's values stay the default; "back to the environment" removes the console's.

- **Test** tries a connection and changes nothing: does the server answer and which Fineract version it runs
  (from `/fineract-provider/actuator/info`; the gateway is tested with 1.16), does it accept the user on that
  tenant, is the gateway's chart of accounts there, and are these **the same books**: up to three merchant
  accounts the gateway opened are looked up there by id and must have the same account numbers.
- **Save** runs the test again and refuses the connection if any part fails, above all other books: the
  gateway's merchant accounts and bookings refer to accounts in the books it has, so pointing it at others
  would post to the wrong accounts. Moving to new books means re-opening merchant accounts there, which the
  console does not do. "Back to the environment" passes the same test.
- The password is stored encrypted with `ENCRYPTION_KEY` and never shown; leave it empty to keep it. The
  history (`GET /api/admin/settings/fineract/changes`) records who changed what, never the password.
- A change applies at once: the client is repointed and set-up runs again (against the same books it only
  finds what is there); queued bookings then go to the new connection. Other instances follow within 30
  seconds. Payments never wait for Fineract.
- `FINERACT_ENABLED` and `FINERACT_TENANT_ZONE` stay in the environment: turning the books on or off decides
  what gets booked, and the zone dates every booking.

API: `GET /api/admin/settings/fineract`, `POST .../test` (body: the entries), `POST .../test-environment`,
`PUT` (save), `DELETE` (back to the environment), `GET .../changes`; the same under `/api/ui/admin/...`.
