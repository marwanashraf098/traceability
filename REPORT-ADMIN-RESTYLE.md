# Admin restyle — report after step 2

ClickUp 123ru7v4th5 (epic 123ru7v3bxy). Branch `admin-restyle` from origin/main @ 4684b4a. Frontend only: every change
is under `frontend/src/admin` and `frontend/src/test/admin`. No backend, no migration, no API change, no new npm
package, nothing merged, no PR.

| Commit | What |
|---|---|
| b9e34a4 | Step 1 — tokens, shared pieces, sticky top bar and tabs on every page |
| b353ef7 | Step 2 — Merchants list and merchant page (Billing section, Actions menu) |

## Screenshots

I couldn't take screenshots here: this session has no browser (Playwright's browser download is switched off on
purpose, and the artifact look-check tool also needs a browser that isn't installed). Instead there is a **private
preview page** that runs the real admin bundles on made-up sample data, before (origin/main) and after (this branch),
at desktop 1280 px and phone 390 px:

https://claude.ai/artifact/Tiun8ECFQBMaVvRyLXPU3N

Screens in it: Merchants, New signups, Demo leads, Merchant page, Actions menu (after only), Billing open. Clicks work
inside the frame; nothing reaches the server (the API is answered by a stub). It is private to you.

## Shared pieces (`frontend/src/admin/ui/`)

- `tokens.css` — every colour, radius and font from the board, light + dark.
- `index.tsx` — `Wordmark`, `TopBar` (wordmark + blue dot + black "admin" pill, quick search, who's signed in, Log out),
  `Tabs` (blue underline on the current one, "Soon" tag, count badge), `Headline` + `Num` (bold blue numbers),
  `ChangeChip` (▲ / ▼ / –, green / red / grey), `Tile` (label, big number, change chip, "before: X"; can be a toggle),
  `TileRow`, `Pill`, `Card`, `DataTable` (rounded white box, scrolls sideways on a phone), `RangeSegment`, and `Meter`
  (new in step 2: the small progress bar).

## Step 1 — every page

- Sticky top bar + tabs on every page; the old side menu is gone visually (its links are the tabs, same order, same
  "Soon" items: Approvals, Support).
- Quick search in the top bar: from any page it opens Search and runs the query. The query is never put in the URL (it
  goes through the same in-memory search store). Hidden on the Search page itself.
- `admin.css` rebuilt on the tokens; every old class name kept, so pages not yet restyled already pick up the new
  colours, cards, buttons, pills and tables.

## Step 2 — Merchants list and merchant page

**Merchants list**
- Headline, e.g. "**126** merchants. **31** are active this week and **9** went quiet." + "From the 5-minute snapshot…".
- The six status tiles are the board's tiles (coloured dot, big count) and still filter on click.
- Status as pills (Active green, Receiving blue, Went quiet amber, Shopify disconnected red, others grey); hint badges as
  amber pills; "Packed in Traced" with a small bar (red under 50 %); table in the rounded box, tabular numbers.
- New signups / Demo leads tabs restyled the same way.

**Merchant page**
- "← Merchants" back link; big name with pills: status, plan ("Trial · Max · ends 20 Dec"), Shopify, courier (red when
  the Bosta key is rejected).
- **Actions ▾** (black) opens the 4-column grid: Extend trial, Next month free, Downgrade at period end, Cancel at
  period end, Send a receipt copy, Retry the failed charge, Sign everyone out, Delete merchant… (red), and the note
  "Every action shows a dry run, asks for your passkey, and emails all founders when it runs."
  - A subscription action opens the Billing section (the same single live billing read as opening it by hand) and that
    action's existing dialog — same params → dry run → passkey → typed name. The menu itself sends nothing.
  - Sign everyone out and Delete merchant open the existing guided wizard on the Actions page (where you pick the
    merchant, as today).
  - Send a receipt copy with no receipts says "No receipts to send yet." instead of an empty dialog.
- Count tiles (Orders 30 days, Open alerts, Pieces, Returns portal); Connections + Last orders on the left, Founder
  flags on the right; Billing as a card with an open / close arrow.

**Tests**: no existing assertion changed. New: `topBar.test.tsx` (2, step 1) and `merchantActionsMenu.test.tsx` (3:
menu closed until pressed and sends nothing; a subscription action opens Billing with one read and its dialog; no
receipts message; Delete merchant opens the wizard).

## Checks

| Check | Step 1 | Step 2 |
|---|---|---|
| `npx tsc --noEmit -p .` | clean | clean |
| Admin tests (`src/test/admin`) | 54 / 54 | 59 / 59 |
| Full `npm test` | 2917 pass, 1 fail | 2920 pass, 1 fail |
| `npm run build:admin` | OK | OK |
| `npm run build` | OK (chunk-size warning only) | OK (chunk-size warning only) |

The one failure both times is `bazarC1.test.tsx` "network failure: Checking… keeps the camera closed" — the known
time-dependent flake on the CLAUDE.md list (ClickUp 123ru7v47uh), unrelated to the admin bundle.

## What didn't fit the mockup, and why

- **Font: system-ui, not Geist.** The admin host's CSP is `font-src 'self'; style-src 'self'`, so Google Fonts is
  blocked. Geist would need its font files committed to the repo and served from the admin bundle (a new asset, not an
  npm package) — say if you want that and I'll add it. Numbers use tabular figures.
- **No inline styles anywhere** (CSP `style-src 'self'`): bar widths are SVG attributes, colours are classes.
- **Dark mode**: the board has no dark palette, so I derived one from it (same hues on #0E1012 / #171A1E). Worth a look.
- **Missing data, left out rather than faked** (each needs an API):
  - change chips ▲/▼ and "before: X" on the merchant tiles — needs a previous-period figure per count;
  - "Scans, last 30 days" heatmap — needs a per-day scan count per merchant;
  - "Day by day, last 7 days" table — needs per-day orders in / packed / handed over / received / shelved / returns
    scanned / wrong scans / users / last scan;
  - list columns "Last 7 days", "Stock tagged", "Plan", "Last scan" — not in the merchants list response;
  - "Why is something stuck here" on the merchant page — the merchant record has no why-stuck (orders do);
  - "Reveal owner contact" and "WhatsApp" — the merchant record carries the owner masked but no owner user id, so the
    existing reveal can't be called; WhatsApp needs the revealed phone.
- **Labels kept from the app, not the mockup**: "Downgrade at period end" (mockup: Schedule downgrade), "Delete
  merchant…" (mockup: Purge…), so the menu matches the dialogs it opens.
- **Undo actions** (undo trial extension, undo cancel) aren't in the menu (they aren't in the mockup); they stay in
  the Billing section's Subscription actions.
- **Tabs**: the mockup's Today, New merchants, Activity, Analytics, Payments tabs aren't added yet. Today, Activity and
  Analytics are out of scope; adding them as "Soon" tabs would change the existing nav count in `adminApp.test`, so I
  held off — say if you want them added and that assertion updated.

## APIs the out-of-scope screens would need

- **Today home**: one call with today vs yesterday (or a chosen range) across all merchants — orders in, packed in
  Traced, handed over, pieces received, returns scanned, wrong scans, new signups, payments, open alerts by severity —
  plus the list of merchants needing attention.
- **Activity**: a feed of merchant events (signup, Shopify connected / disconnected, first receive, first pack, plan
  changes, payments, alerts) with time, merchant and kind, paged and filterable.
- **Analytics**: per-day series for a range with a compare range (orders, packed share, active merchants, revenue /
  MRR, trial → paid conversion), plus per-merchant per-day scan counts (also feeds the heatmap above).

## Other notes

- `docs/PROGRESS.md` (session ritual) not updated: it's outside `frontend/src/admin`. I'll add the line when you're
  ready to merge, or you can tell me to do it now.
- Next (after your OK): step 3 — New merchants, Payments / Subscriptions, Health, Stock sync.
