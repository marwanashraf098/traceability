// Kashier billing S4 — imported FIRST by main.tsx, before React, i18n, fonts or any other module runs.
// Kashier sends the owner back to /billing/return with the payment result in the QUERY STRING (it carries the card
// token). The query is removed from the address bar before anything else on the page can see it — nothing on that
// page ever reads it, sends it to the server, or lets a script, a log or a Referer carry it (nginx logs the path only
// and sends Referrer-Policy: no-referrer). The page asks the server for the result instead.
export function stripBillingReturnQuery(loc: Location = window.location, hist: History = window.history): boolean {
  if (!/^\/billing\/return\/?$/.test(loc.pathname)) return false
  if (!loc.search && !loc.hash) return false
  hist.replaceState(null, '', '/billing/return')
  return true
}

if (typeof window !== 'undefined') stripBillingReturnQuery()
