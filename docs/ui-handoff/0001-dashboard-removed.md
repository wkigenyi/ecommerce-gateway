# 0001: Thymeleaf dashboard removed

Backend commit: 86a67ac · Gateway restart needed: yes (done)

## Why
The gateway no longer serves its own server-rendered dashboard. The web UI is now the only place users
sign in and work.

## API changes
- None to `/api/ui/**`: every path, request and response is unchanged.
- Removed: the gateway's pages `/`, `/login`, `/admin/**`, `/portal/**`, `/account/password`. Any path
  outside the APIs, the OpenAPI docs and `/error` now returns 401 with a JSON problem body
  (`code: UNAUTHORIZED`).

## Errors
No new error codes.

## UI work
- Check README, setup notes and any links for references to signing in on the gateway at
  `http://localhost:8080/` or to its `/admin` or `/portal` pages, and point them at the UI instead.
  A search on the backend side found none in `lib/`; docs were not checked.
- No code changes expected. If nothing needs changing, record this brief as done anyway.

## Out of scope / notes
- `DASHBOARD_ZONE` keeps its name on the gateway; it is now only the reporting time zone for date filters
  and "today" totals.
