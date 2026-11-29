// Dev-only screenshot harness for analytics/remaining-bugs (2026-11-28; copy of dev/shipping-refused-shots, never in the
// build): an OWN-COURIER store (no Bosta account, Settings → Couriers on) on Summary / Money / Products / Stock /
// Delivery, and the Orders page's Cancelled tab with a "Cancelled in Shopify" row.
//   harness.html?lang=en|ar&path=/analytics/summary
// Run with VITE_ANALYTICS_ENABLED=true (shoot.mjs does).
import '@fontsource-variable/geist'
import '@fontsource/geist-mono'
import '@fontsource/cairo/400.css'
import '@fontsource/cairo/600.css'
import '@fontsource/cairo/700.css'
import { createRoot } from 'react-dom/client'
import '../../src/index.css'
import i18n from '../../src/i18n'
import App from '../../src/App'
import { setAccessToken } from '../../src/auth'
import { BROEK, HIGH_LINE, analyticsFetch, type AnalyticsFixture } from '../../src/test/analyticsFixtures'

const q = new URLSearchParams(location.search)
const lang = q.get('lang') === 'ar' ? 'ar' : 'en'
const path = q.get('path') ?? '/analytics/summary'

localStorage.setItem('lang', lang)
localStorage.setItem('traced-analytics-nav', 'open')
await i18n.changeLanguage(lang)
document.documentElement.dir = lang === 'ar' ? 'rtl' : 'ltr'
document.documentElement.lang = lang

const payload = btoa(JSON.stringify({ role: 'owner', exp: Math.floor(Date.now() / 1000) + 3600 }))
setAccessToken(`h.${payload}.s`)

// No Bosta account; its own courier's deliveries measured (delivery figures, pieces as on BROEK's fixture).
const OWN: AnalyticsFixture = {
  ...HIGH_LINE, name: 'Own courier', delivery: BROEK.delivery, stockSummary: { ...BROEK.stockSummary, costedVariants: 12, costedPieces: 180, valueAtCost: 41000 },
  stockVariants: BROEK.stockVariants, productExtras: BROEK.productExtras,
}
const json = (body: unknown) => Promise.resolve(new Response(JSON.stringify(body), { status: 200, headers: { 'content-type': 'application/json' } }))
const route = analyticsFetch(OWN)

const derived = (primaryKey: string, tone: string) => ({ primaryKey, tone, healthChips: [], historicalNote: null, conflictKey: null,
  notTraced: false, packedConfirmed: true, fulfillmentKey: 'status.fulfilled', fulfillmentTone: 'SUCCESS' })
const orderRow = (id: string, number: string, status: string, delivery: string | null, key: string, tone: string, cancelledAt?: string) => ({
  id, number, customerName: 'Mona Said', customerPhone: '01022334455', status, onHold: false, codAmount: 1385,
  placedAt: '2026-11-18T09:12:00Z', trackingNumber: delivery ? '7183920451' : null, deliveryState: delivery,
  exceptionReason: null, bostaLinkStatus: 'linked', failedDeliveryAttempts: 0, isDelayed: null, slaBreached: null,
  notTracedAt: null, isExchange: false, derivedStatus: derived(key, tone), shippingBadge: null, attentionReasons: [],
  ...(cancelledAt ? { shopifyCancelledAt: cancelledAt } : {}),
})
const COUNTS = { all: 1409, attention: 0, toShip: 12, inTransit: 30, delivered: 980, returned: 41, cancelled: 1409,
  reasonCounts: { cant_ship: 0, no_courier_update: 0, delivery_failed: 0, cancelled_shipped: 0, return_to_handle: 0, other: 0 } }
const ORDERS = { items: [
  orderRow('o1', 'BRK-46802-EG', 'awaiting_pickup', 'returned', 'status.returned', 'WARNING', '2026-11-20T08:15:00Z'),
  orderRow('o2', 'BRK-46815-EG', 'new', 'returned', 'status.returned', 'WARNING', '2026-11-21T12:40:00Z'),
  orderRow('o3', 'BRK-46790-EG', 'cancelled', null, 'status.cancelled', 'NEUTRAL'),
], page: 0, size: 20, total: 3, counts: COUNTS }

window.fetch = ((input: RequestInfo | URL) => {
  const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
  if (url.endsWith('/me')) return json({ name: 'Demo Owner', email: 'owner@example.com', role: 'owner' })
  if (url.includes('/exceptions/count')) return json({ count: 0 })
  if (url.includes('/onboarding/status')) return json({ steps: [], allDone: true, dismissed: true })
  if (url.includes('/settings/couriers')) return json({ enabled: true, defaultCarrier: 'Mylerz', suggestions: [], bostaConnected: false })
  if (url.includes('/orders/summary')) return json({ total: 1409, processing: 12, withCourier: 30, delivered: 980, returned: 41, needsAttention: 0 })
  if (url.includes('/orders/counts')) return json(COUNTS)
  if (/\/orders\?/.test(url)) return json(ORDERS)
  if (url.includes('/analytics/') || url.endsWith('/connections')) {
    return (route(url) as Promise<{ ok: boolean; status: number; json: () => Promise<unknown> }>)
      .then(async r => new Response(r.ok ? JSON.stringify(await r.json()) : '{}', { status: r.status, headers: { 'content-type': 'application/json' } }))
  }
  return Promise.resolve(new Response('{}', { status: 404 }))
}) as typeof fetch

history.replaceState(null, '', path)
createRoot(document.getElementById('root')!).render(<App />)
