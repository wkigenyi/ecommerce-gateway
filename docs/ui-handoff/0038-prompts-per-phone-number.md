# 0038: A phone number that was asked to pay too often

Backend commit: "Limit payment prompts per phone number" · Gateway restart needed: yes

## Why
Whoever holds a checkout link can type any number, and the public shop gives links to anyone. One phone number now gets at
most 5 prompts an hour from the links of all merchants together, so nobody can flood a stranger's phone.

## API changes
No new endpoint, request or response field. `POST /api/public/checkout/{token}/pay` has one more refusal:

```json
{"status": 429, "code": "CHECKOUT_NUMBER_LIMITED",
 "detail": "This number was asked to pay too many times. Try again in 42 minutes, or use another number.",
 "fields": {"msisdn": "This number was asked to pay too many times. Try again in 42 minutes, or use another number."}}
```

Approved payments don't count, nor do simulated ones, so it can't be seen with the mock provider's test numbers.

## Errors
`429 CHECKOUT_NUMBER_LIMITED` belongs under the number field. No attempt is used and the link stays open. There is no
`Retry-After`: another number can pay at once.

## UI work
- `lib/checkout-actions.ts`: return it with `field: "msisdn"` and show `detail` as it is. Don't add it to `NUMBER_CODES`
  unchanged: that puts "Mobile money number" before the reason, and this one is a whole sentence.
- Until then nothing breaks: an unknown code already shows its `detail` above the form.

## Out of scope / notes
The limit is set on the server (`CHECKOUT_PROMPTS_PER_NUMBER`, `CHECKOUT_PROMPTS_WINDOW`), not in Settings.
