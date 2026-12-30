# 0033: Merchant codes made from the name

Backend commit: the commit that adds this brief · Gateway restart needed: yes

## Why
Staff can't know which merchant codes are free. The gateway now makes one from the merchant's name, and staff can still
type their own. It also points out merchants that may be the same business.

## API changes
All for admins, under `/api/ui/admin/merchants` (and `/api/admin/merchants`).

- **Changed:** `POST /`: `code` is optional. Absent or empty, the gateway makes a free one from the name; the answer's
  `merchant.code` says which. A given code is kept (in lowercase) or refused, never changed.
- **New:** `GET /code-suggestion?name=Kampala%20Books%20Ltd` (1-255 characters)

  ```json
  {"code": "kampala-books-2",
   "similar": [{"id": "0199...", "code": "kampala-books", "name": "Kampala Books"}]}
  ```

  `similar` has at most 5 merchants, oldest first, with the same name or the same code but for its number. It is empty
  when there are none. The suggestion is not reserved.
- **New:** `GET /code-check?code=Acme-Shop`

  ```json
  {"code": "acme-shop", "valid": true, "available": false,
   "takenBy": {"id": "0199...", "code": "acme-shop", "name": "Acme Shop"}}
  ```

  `code` is how it would be stored. `takenBy` is null when it is free or not valid. Valid: 3-64 lowercase letters,
  digits and `-`, not starting with `-`.

## Errors
- `POST /` with a taken code: 409 `CONFLICT`, "Merchant code already exists: ...", and with an invalid one: 400
  `VALIDATION_FAILED`. Both belong under the code field, as now.
- `GET /code-suggestion` with a blank or too long name: 400. Don't ask for a blank name.

## UI work
`components/merchants/new-merchant-sheet.tsx`, `lib/merchant-actions.ts`, `lib/merchants.ts`:

1. Put Name before Code. After a short pause in typing the name, show the suggested code in the Code field, until the
   person edits that field; from then on leave it alone. Emptying it goes back to the suggestion.
2. **Send `code` only when the person edited it.** Otherwise leave it out, so that two people saving at once don't get
   a conflict. Show the code from the answer afterwards, as it can differ from the suggestion.
3. For an edited code, call `code-check` after a short pause and say under the field whether it is free, or who has it.
4. When `similar` is not empty, show a warning such as "There is already a merchant like this: Kampala Books
   (kampala-books). Is it the same business?" with a link to each. It does not block saving.
5. Say under the field that the code can't be changed later, not even when the merchant is renamed.

Ignore answers that arrive after a newer request. If a call fails, let the form be saved anyway.

## Out of scope / notes
Existing codes stay as they are.
