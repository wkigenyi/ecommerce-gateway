# UI handoff briefs

How backend changes reach the web UI (`D:\projects\mobile-money-ui`).

The gateway repo holds backend code only. When a backend change needs work in the UI, the backend session
writes a brief here, numbered `NNNN-short-title.md`, and commits it with the change. Briefs are never edited
after they are committed; a correction is a new brief that names the one it corrects.

The UI side keeps its own record of the briefs it has applied (`docs/backend-handoff-done.md` in the UI
repo), so this folder is read-only from there.

## Flow

1. The backend feature is committed together with its brief.
2. The backend session restarts the local gateway (`scripts/dev-restart.ps1`) and waits until it is healthy.
3. The backend session messages the open UI Claude session: "Brief NNNN is ready, gateway restarted on :8080."
4. With no UI session open, the UI picks the brief up at the start of its next session (its `CLAUDE.md` says
   to check this folder).

## Brief template

```markdown
# NNNN: <title>

Backend commit: <hash> · Gateway restart needed: yes/no

## Why
One or two sentences on what users get.

## API changes
For each endpoint: method and path, role (admin / portal / account), request body and query params,
response shape (with an example), and whether it is new, changed or removed.

## Errors
Status and `code` for each failure. Say which belong under a form field (`field` in the problem body)
and which are form-level.

## UI work
The screens and `lib/*.ts` files likely affected, and which UI conventions apply (create sheet,
AlertDialog confirm, grid toolbar filters in the URL, breadcrumb crumb).

## Out of scope / notes
Anything deliberately left for later, and breaking changes the UI must ship together with.
```
