# Admin restyle — report (steps 1 to 4)

ClickUp 123ru7v4th5 (epic 123ru7v3bxy). Branch `admin-restyle` from origin/main @ 4684b4a. Frontend only: every change
is under `frontend/src/admin` and `frontend/src/test/admin`. No backend, no migration, no API change, no new npm
package, nothing merged, no PR.

| Commit | What |
|---|---|
| b9e34a4 | Step 1 — tokens, shared pieces, sticky top bar and tabs on every page |
| b353ef7 | Step 2 — Merchants list and merchant page (Billing section, Actions menu) |
| 3526142 | Step 3 — New signups, Subscriptions, Health, Stock sync |
| 1bc200e | Step 4 — Actions + delete wizard, Audit log, Search, record views, Sign-in |

Steps 3 and 4 were done after your OK on step 2 (12 Dec, 9:27 PM).

## Screenshots

I couldn't take screenshots here: this session has no browser (Playwright's browser download is switched off on
purpose, and the artifact look-check tool also needs a browser that isn't installed). Instead there is a **private
preview page** that runs the real admin bundles on made-up sample data, before (origin/main) and after (this branch),
at desktop 1280 px and phone 390 px:

https://claude.ai/artifact/Tiun8ECFQBMaVvRyLXPU3N

Screens in it: Merchants, New signups, Demo leads, Merchant page, Actions menu (after only), Billing open,
Subscriptions, Health, Stock sync, Actions, Delete wizard, Audit log, Search results, Order record, Sign-in. Clicks work
inside the frame; nothing reaches the server (the API is answered by a stub). It is private to you.

## Shared pieces (`frontend/src/admin/ui/`)

- `tokens.css` — every colour, radius and font from the board, light + dark.
- `index.tsx` — `ChipFilter` (step 3: round filter chips with counts), `Wordmark`, `TopBar` (wordmark + blue dot + black "admin" pill, quick search, who's signed in, Log out),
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

**Tests**: no existing assertion changed in any step. New: `topBar.test.tsx` (2, step 1), `signupCards.test.tsx` (1, step 3)
and `merchantActionsMenu.test.tsx` (3:
menu closed until pressed and sends nothing; a subscription action opens Billing with one read and its dialog; no
receipts message; Delete merchant opens the wizard).

## Step 3 — New signups, Subscriptions, Health, Stock sync

- **New signups** (still a tab of Merchants, as today): a card per signup with the 5-step bar, a one-line blocker in
  red / amber / green, status, store and the masked owner with Reveal; headline "**N** merchants signed up in the last 7
  days. **M** are stuck before their first scan."; tiles (Signed up, Connected Shopify, Connected anything, First scan);
  a Stuck / Activated filter. Demo leads: table with pills.
  - The steps are read from the status + Shopify store we already have, so they are *Signed up · Shopify · Connected ·
    Stock in · Packing*, not the board's *Signed up · Shopify · Courier · Stock in · First order*: the signups response
    has no courier and no first-order flag. To match the board it needs `couriers` and `firstOrderAt` on each signup row.
  - Not done (no data): source, orders synced and pieces per card, the time window chooser, WhatsApp / Copy details,
    "matched to demo lead", demo-lead "signed up as".
- **Subscriptions** (the board's Payments): headline "**N** merchants pay so far. **N** are on a trial, and **N** end in
  the next 7 days.", the seven tiles restyled, status pills, the filters styled. Not done (no data): MRR waterfall,
  plan-mix bar, trial-to-paid by signup source.
- **Health**: headline with open alerts and how many watched merchants need a look, the four tiles with level pills,
  card sections. Not done: the "received vs processed, last 12 hours" chart (needs an hourly series) and
  "Re-process failed webhooks" (needs a new action).
- **Stock sync**: headline, tiles (Failed, Unconfirmed, Waiting, Location problems, SKUs drifting, Sync turned off), the
  state filter as round chips, pills, the drill-down with a back link. No retry button (as today, A4).

## Step 4 — Actions, delete wizard, Audit log, Search, records, Sign-in

- **Actions**: headline (runs in the last 7 days), "Start an action" cards (Delete a merchant starts the wizard; the
  subscription actions say they start from a merchant's page — they need a merchant), run history with status pills,
  run detail with a back link. The board's "Reset inventory to zero · Soon" card is left out (it isn't built).
- **Delete wizard** (the board's Purge): step bar, release checks as Pass / Blocked pills, same flow. Labels stay
  "Delete a merchant" as in the app.
- **Audit log**: headline + count tiles (sign-ins, searches, records viewed, reveals, passkey checks, failed sign-ins).
  It's still *your own* log (`/audit/mine`); the board's all-founders log with filters by founder / event / range needs
  an all-founders audit endpoint.
- **Search**: headline with the match count, detected-type pills, result groups as cards.
- **Record views** (order, piece, AWB): sections as cards, bigger title. The board's order header buttons ("Reveal
  customer", "Relink waybill…") aren't added: reveal already sits on the field, and relinking isn't an admin action yet.
- **Sign-in**: wordmark card with "Founders only" and the session note. The two-step flow is unchanged.
- The Security page isn't in the board; it picks up the new colours and cards from the shared styles.

## Checks

| Check | Step 1 | Step 2 | Step 3 | Step 4 |
|---|---|---|---|---|
| `npx tsc --noEmit -p .` | clean | clean | clean | clean |
| Admin tests (`src/test/admin`) | 54 / 54 | 59 / 59 | 60 / 60 | 60 / 60 |
| Full `npm test` | 2917 pass, 1 fail | 2920 pass, 1 fail | 2921 pass, 1 fail | 2921 pass, 1 fail |
| `npm run build:admin` | OK | OK | OK | OK |
| `npm run build` | OK | OK | OK | OK |

The one failure every time is `bazarC1.test.tsx` "network failure: Checking… keeps the camera closed" — the known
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
- Not merged, no PR. Next: your look at the preview; then a PR when you say so.
