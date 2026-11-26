# 0012: Web UI dev server on port 3100

Backend commit: (with the checkout and cards work, not committed yet) · Gateway restart needed: yes

## Why
Port 3000 collides with other Next.js projects on the same machine (for example `inventree-ui`). The UI now
always runs on **3100**, so checkout links from the gateway reach this UI and not whatever else holds 3000.

## API changes
None. On the gateway, the default `CHECKOUT_PUBLIC_BASE_URL` changed from `http://localhost:3000/pay` to
`http://localhost:3100/pay`, so checkout session links (`url` on `POST /api/v1/checkout-sessions`) now point
at port 3100.

## Errors
None.

## UI work
- `package.json`: `"dev": "next dev --port 3100"` and `"start": "next start --port 3100"`, so a plain
  `pnpm dev` always uses 3100.
- Docs (`README.md`, `CLAUDE.md`, `.env.example`): replace `localhost:3000` with `localhost:3100` wherever it
  means this UI, and state that 3100 is fixed on purpose. Check for any URL in `.env.example` or code
  that assumes port 3000 (for example a public base URL or session cookie settings).

## Out of scope / notes
The gateway stays on 8080. Ports used locally: UI 3100, gateway 8080, webhook sink 8081, Fineract 8090,
gateway Postgres 5433, Fineract Postgres 5434 (listed in the gateway README under "Local ports").
