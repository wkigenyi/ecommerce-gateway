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

**The accountant creates the ledger (GL) accounts; the gateway creates the rest.** With
`gateway.fineract.enabled=true` (on in the `dev` profile) the gateway sets Fineract up shortly after start-up:

1. It checks that the 29 GL accounts declared in `AccountingSetup` (see docs/accounting-design.md) are there, by
   code, each with the right type. 26 are required: while one of those is missing or of the wrong type, it changes
   nothing in Fineract. 2210, 3100 and 5200 are optional, because nothing books to them yet.
2. It then enables UGX and creates the payment types, fee charges and merchant savings products that are missing.

It runs on every start and retries every minute until it succeeds, without holding up payments. Until then
bookings and new merchant accounts stay queued; they continue by themselves once the accountant has added the
accounts. An existing item is never changed or removed (except that a savings product gains payment type and
charge mappings it lacks); one that contradicts the declaration stops set-up for a person to fix. Metric
`gateway.fineract.ready` is 1 once done.

**Local development** creates missing GL accounts too: `FINERACT_CREATE_GL_ACCOUNTS` is `true` in the `dev`
profile and `false` everywhere else.

### The accounts to create

Settings > Fineract in the console lists them (`GET /api/admin/settings/fineract/accounts`, read from Fineract at
that moment): code, name, type, what each is for, and whether it is there. In Fineract, choose usage **Detail**.
The name is free: accounts are matched by code.

| Status | Meaning | Set-up |
|---|---|---|
| `PRESENT` | Fine | |
| `MISSING` | No account with this code | waits, unless optional |
| `WRONG_TYPE` | The code belongs to an account of another type | waits, unless optional |
| `DISABLED`, `HEADER` | Disabled, or a heading instead of a detail account | goes on, warning only |
| `NO_MANUAL_ENTRIES` | Refuses manual entries, and the gateway sends journal entries to it | goes on, warning only |
| `UNKNOWN` | Fineract could not be read | |

**Manual entries** are needed only on the eight accounts the gateway sends journal entries to (card settlements,
MTN and Airtel statements): 1100, 1110, 1120, 1200, 1900, 5100, 5110 and 5120. Fineract refuses a journal entry to
an account that is disabled or has manual entries off (`validateGLAccountForTransaction`); those entries then fail.
Bookings on merchant accounts are not checked that way, and nor is usage.

### Upgrading

- An installation whose accounts exist with the right types: nothing changes. The warnings above never stop it.
- One with accounts still missing, for example from before card money (1120, 1310, 1950, 2120, 4110, 4310,
  5120): earlier versions created them at the next start. Now bookings queue until the accountant adds them, so
  add them before upgrading.
- The service user no longer needs permission to create GL accounts, only to read them.

## Contacts on a merchant's client

Micropay's Fineract refuses an active client without a contact of every mandatory contact type (mobile and email
unless changed there); `mobileNo` does not count. The gateway reads `GET /contacttypes` before creating a client and
sends the merchant's contact phone and email for the mandatory ones. Its Fineract user needs `READ_CONTACTTYPE`.
A merchant lacking one gets the account error "Add the merchant's phone number, then retry". Standard Fineract has no
contact types (404) and gets the same request as before.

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
  tenant, does it have the gateway's ledger accounts
  with the right types (a warning only), and are these **the same books**: up to three merchant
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
