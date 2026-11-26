# 0013: Payer address from trusted servers only; abandon no longer counts as a payment start

Backend commit: (with the checkout and cards work, 0009 to 0012) · Gateway restart needed: yes
Corrects: 0010 (the `abandon` rate limit)

## Why
Anyone calling the public payer API could put any address in `X-Forwarded-For` and get a fresh rate-limit
allowance on every request, so the limits that stop strangers from sending PIN prompts did nothing. The gateway
now believes that header only from servers it trusts. Separately, "Pay another way" no longer uses up the
payer's allowance for starting payments.

## API changes
No endpoint, request or response changes.

- **`X-Forwarded-For` is honoured only from a trusted proxy.** The gateway checks the address the request
  actually comes from (the UI server's) against `TRUSTED_PROXIES` (default: loopback and the private ranges
  10/8, 172.16/12, 192.168/16). From a trusted server the header is used as before; from anyone else it is
  ignored and the connecting address counts. In local dev the UI calls the gateway from localhost, so nothing
  changes. In any deployment the UI server must connect from an address in `TRUSTED_PROXIES`, or every payer
  shares the UI server's allowance (10 payment starts a minute in total).
- **`POST /api/public/checkout/{token}/abandon` counts only against the general allowance** (120 requests a
  minute per address), not against the 10-a-minute allowance for starting payments. 0010 said it counted
  against both; only `POST .../pay` does now.
- Payments a checkout session starts are still numbered `<session reference>-<n>`, but a number one of the
  merchant's own payments already uses is now skipped. The payer page doesn't show these references, so
  this is for information only.

## Errors
None new. `429 RATE_LIMITED` is as described in 0009.

## UI work
- `lib/` code calling the public payer API: keep sending the browser's address as `X-Forwarded-For` on every
  call (0009). Make sure it is the payer's own address: take it from the incoming request (the first entry of
  that request's `X-Forwarded-For` if the UI itself sits behind a proxy, else the socket address), never a
  value from the request body or query.
- Docs (`README.md` or the deployment notes): state that the UI server must reach the gateway from an address
  in the gateway's `TRUSTED_PROXIES`, and that a proxy in front of the UI must set `X-Forwarded-For`.
- No change to the "Pay another way" button. It may be pressed freely; it no longer eats into payment starts.

## Out of scope / notes
`TRUSTED_PROXIES` is a regex matched against the connecting IP, e.g. `10\.0\.0\.5|10\.0\.0\.6`. It is set on the
gateway, not the UI (see the gateway README under rate limits).
