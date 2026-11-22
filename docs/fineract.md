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
