# 0032: New warnings in the Fineract connection test

Backend commit: the commit that adds this brief · Gateway restart needed: yes

## Why
Fineract can be reachable and still refuse the gateway's work: missing permissions, maker-checker holding its requests
for a second approver, or settings that reject what it sends. The connection test now says so.

## API changes
`checks[].item` in the test and save answers (`POST .../settings/fineract/test`, `.../test-environment`, `PUT`) has
three new values, after `SAME_BOOKS`:

- `PERMISSIONS`: the user lacks permissions the gateway needs
- `APPROVALS`: Fineract holds the gateway's requests for a second approver
- `SETTINGS`: settings are on in Fineract that the gateway can't work with

They are `OK` or `WARN`, never `FAIL`, so `passed` and saving are not affected. They are absent when sign-in failed.
`message` is meant to be shown as it is; it can list many permission codes, so let it wrap.

When Fineract asks the user for a second sign-in step (two-factor), `SIGN_IN` now fails with a message that says so.

New `lastError` text on merchant accounts, bookings and journal entries: "Fineract is holding this for a second
approver ... Approve it in Fineract, then retry ...". The account is `FAILED` (the entry `DEAD`) after one attempt, and
the existing Retry goes on from there. Show it as it is.

## Errors
None new.

## UI work
Add the three values to `CheckItem` and `CHECK_ITEM_LABELS`, for example "Permissions", "Second approver" and "Fineract
settings". Until then the console shows the raw value.

## Out of scope / notes
`docs/fineract.md`, "What the gateway needs from Fineract", lists the permissions and settings.
