# 0035: MTN and Airtel logos

Backend commit: none, UI only · Gateway restart needed: no

## Why
MTN and Airtel are plain text everywhere. With their logos, payers see at once which network they are paying with, and
staff can scan lists faster.

## API changes
None.

## Errors
None.

## UI work
The user supplied two files, `mtnmomoLogo.svg` and `airtel.svg` (where they are is in the handoff message). Copy them
into the UI repo unchanged.

1. One shared component, for example `NetworkLogo` with `network: "MTN" | "AIRTEL"` and a size. Import the files as
   static assets rather than serving them from `public/`: the payer and sign-in pages are open to people who are not
   signed in, and an imported file needs no exception there or in the production image. Load each as an image, not
   inlined: the MTN file is a 186 x 189 bitmap inside an SVG, about 25 KB.
2. **Payer page** (`components/checkout/payer-page.tsx`), the most important place:
   - the badge in the number field: logo and name;
   - the two network buttons: logo beside the name, the same height for both;
   - "Check your phone": the logo with the network and number.
3. **Payments** list and detail (`components/payments/`): a small logo before "MTN" or "Airtel". Not for cards or the
   mock.
4. **Sign-in page** (`components/auth/login-showcase.tsx`): the logos instead of the phone icon in the MTN and Airtel
   examples.
5. **Merchant page**, provider credentials (`components/merchants/merchant-cards.tsx`): in the two form titles and the
   table.

The name always stays beside the logo, so the logo is decorative: `alt=""`. Don't recolour, crop or stretch either
one. The MTN file has a margin and a shadow of its own, so it may need to be slightly larger to look as big as
Airtel's. Keep row heights and the layout as they are, and check a phone width and dark mode.

## Out of scope / notes
- Filters, statements, reconciliation, payouts and messages stay as text.
- Both logos are the networks' trademarks: use them only to say which network a payment is on.
