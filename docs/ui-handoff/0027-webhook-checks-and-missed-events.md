# 0027: Webhooks: do they work, and resending what was missed

Backend commit: see `git log` for "internal addresses" · Gateway restart needed: yes

## Why
A merchant can see whether its webhooks work and send again everything it missed. An admin sees the same before
approving a merchant for live. Webhook addresses inside a private network are now refused.

This can ship after the gateway: the current console keeps working, but shows `SKIPPED` deliveries without a label.

## API changes

### Check, new
- `GET /api/ui/admin/merchants/{id}/webhooks/check` (admin)
- `GET /api/ui/portal/webhook-settings/check` (portal)

```json
{ "webhookUrl": "https://shop.example.com/hooks", "state": "FAILING", "liveProblem": null,
  "lastDeliveredAt": "2026-12-29T08:10:00Z", "lastError": "HTTP 503: Webhooks aren't set up for this account.",
  "missed": 4 }
```

| `state` | Meaning |
|---|---|
| `NOT_SET` | No webhook URL. |
| `UNTESTED` | Nothing has been sent to the current URL yet. |
| `WORKING` | The latest event sent to it was accepted. |
| `FAILING` | The latest event sent to it failed; `lastError` says why. |

- `liveProblem`: why LIVE events cannot go to this URL (for example, it is not https). Absent when there is nothing wrong.
- `missed`: payment events of the last 7 days that were given up on (`DEAD`) or had no URL (`SKIPPED`).
- Null fields are left out of the response.

### Send a test webhook as an admin, new
`POST /api/ui/admin/merchants/{id}/webhooks/test?environment=TEST` → `202 {"webhookId": "..."}`. The portal's own test
endpoint is unchanged. Read the check again after a second or two for the result.

### Resend missed events, new
- `POST /api/ui/admin/merchants/{id}/webhooks/resend-missed` (admin)
- `POST /api/ui/portal/webhook-settings/resend-missed` (portal)

No body. Returns `{"queued": 4}`. They go out within seconds.

### Deliveries, changed
- New status **`SKIPPED`**: there was no URL, so it was kept and not sent. It has no `targetUrl` and no attempts. It works
  as a `status` filter too.
- `targetUrl` is where the last attempt went, and **may be missing**.
- Retries and replays now go to the merchant's **current** URL, or to the payment's own `callbackUrl` if it had one.

### Saving a webhook URL, changed
`PUT /api/ui/portal/webhook-settings`, and `webhookUrl` when creating or updating a merchant, refuse internal addresses.
Once the merchant is live, a new URL must be https. An unchanged URL is not checked again.

### `GET /api/ui/admin/notifications`, new purpose
`WEBHOOK_FAILING`: sent when a payment's webhook is given up on, at most once a day for TEST and once for LIVE.

## Errors
- `400 VALIDATION_FAILED` with `fields.webhookUrl`: under the field. The message can be shown as it is.
- `400 VALIDATION_FAILED` without `fields` on replay and resend: "Set a webhook URL first". Form-level.

## UI work
- **Portal, Webhooks page:** the state at the top, with `lastError` when FAILING. When `missed` is above 0: "4 payment
  events in the last 7 days didn't reach you", with **Resend missed events**. Disable it when `NOT_SET`: "Set a webhook
  URL first". If `liveProblem` is there, show it as a warning.
- **Admin, merchant page:** the same state, a **Send test webhook** button and **Resend missed events**.
- **Admin, Approve for live dialog:** show the state. Unless it is WORKING without a `liveProblem`, warn: "This merchant's
  webhooks haven't been shown to work. Without them, their system has to check each payment's status itself." It is a
  warning only: do not block the approval.
- **Deliveries:** label `SKIPPED` "Not sent", neutral badge, and "No webhook URL" where the target would be. Add it to
  the status filter. In the replay confirmation, say it goes to the current webhook URL.
- `lib/payments.ts` (`DeliveryStatus`, `targetUrl` optional), `lib/webhooks.ts` (labels), `delivery-status-badge.tsx`.

## Out of scope / notes
- Separate TEST and LIVE URLs and secrets, an overlap when the secret is replaced, and refund and dispute events come
  later.
