# 0031: Contacts for merchant Fineract accounts, and retry while waiting

Backend commit: the commit that adds this brief · Gateway restart needed: yes

## Why
Micropay's Fineract refuses a client without a mobile and an email contact, so merchant accounts could not be opened
there. The gateway now sends the merchant's contact phone and email when the server requires them.

## API changes
No shape changes.

- `POST /api/ui/admin/merchants/{id}/accounting/retry` now also takes `PENDING` accounts, not only `FAILED` ones:
  both become due now with `attempts` 0. The job picks them up within about 15 seconds. `OPEN` accounts are untouched.
- `lastError` still holds the previous reason after a retry, until the next attempt. Hide it while `attempts` is 0.
- New `lastError` texts, all meant to be shown as they are:
  - "Add the merchant's phone number, then retry. Fineract requires it for every client" (or "email address", or
    "phone number and email address")
  - the gateway's Fineract user lacks the permission `READ_CONTACTTYPE`
  - Fineract requires a kind of contact the gateway does not have

## Errors
None new.

## UI work
Show Retry on `PENDING` accounts too. Optionally link the "Add the merchant's ..." error to the merchant's edit form.

## Out of scope / notes
Saving the phone or email does not retry by itself; the admin presses Retry, or the next attempt picks it up.
