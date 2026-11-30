import { describe, test, expect, beforeEach, afterEach, vi } from 'vitest'
import { screen, render, cleanup, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Routes, Route } from 'react-router-dom'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import i18next from 'i18next'
import en from '../locales/en.json'
import ar from '../locales/ar.json'
import BazarSell from '../pages/bazar/phone/BazarSell'
import BazarExchange from '../pages/bazar/phone/BazarExchange'
import BazarNewEvent from '../pages/bazar/BazarNewEvent'
import BazarReportPage from '../pages/bazar/BazarReport'
import BazarSetupWizard from '../pages/bazar/setup/BazarSetupWizard'
import { DayStatusBadge } from '../pages/bazar/CloseDayForm'
import { StationProvider } from '../components/StationProvider'
import { ToastProvider } from '../components/ui'
import { clearAccessToken, setAccessToken } from '../auth'
import { resetCapabilitiesCache } from '../capabilities'
import { sellTiming } from '../bazar/useQuickSell'
import type { BazarDay, BazarReport } from '../bazar/api'

/**
 * Bazar wording + small fixes (ClickUp 123ru7v3ayc). Each test is RED without its fix.
 *   x17 Exchange: the scanned "piece they take instead" shows its product photo (the /piece lookup's variant_id)
 *   s14 Sell back link: owner / manager on ≥ 1024 px → the bazar page; a worker, or under 1024 px → Home
 *   d4  an over-only closed day: "Closed · X over" (amber) on Close day, "Over" on the report — never "balanced"
 *   w2  Keep mode: the wizard's Ready hint and the New bazar step 2 don't say pieces leave online stock
 *   l13 the wizard's label size is the store's setting (rat-tail for 60x12); hidden when it can't be read
 * Fakes answer like the real endpoints (shapes copied from bazarScanLabelled / bazarB9c / bazarR2 / bazarB6).
 */

vi.mock('../pages/scanpair/CameraReader', () => ({
  default: ({ onRead }: { onRead: (c: string) => void }) => (
    <button type="button" onClick={() => onRead('P0000777')}>fake-camera-read</button>
  ),
}))

const testI18n = i18next.createInstance()
testI18n.use(initReactI18next).init({
  lng: 'en', fallbackLng: 'en', initImmediate: false,
  resources: { en: { translation: en }, ar: { translation: ar } }, interpolation: { escapeValue: false },
})

const EVENT = 'e-1'
const TODAY = '2026-11-20'
const fakeJwt = (role: string) => `h.${btoa(JSON.stringify({ role, sub: `u-${role}` }))}.s`

function json(status: number, body: unknown) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => body,
  } as unknown as Response)
}

type Handler = (url: string, init: RequestInit | undefined) => Promise<Response> | undefined
let calls: { url: string; method: string }[] = []
function install(...hs: Handler[]) {
  calls = []
  vi.stubGlobal('fetch', vi.fn((url: string, init?: RequestInit) => {
    calls.push({ url, method: (init?.method ?? 'GET').toUpperCase() })
    for (const h of hs) {
      const r = h(url, init)
      if (r) return r
    }
    return json(404, {})
  }))
}
/** Matches the exact API path (query string ignored). */
const on = (method: string, path: string, fn: (url: string) => Promise<Response>): Handler => (url, init) => {
  const p = url.replace(/^https?:\/\/[^/]+/, '').split('?')[0].replace(/^\/api\/v1/, '')
  return (init?.method ?? 'GET').toUpperCase() === method && p === path ? fn(url) : undefined
}

function renderAt(path: string, routes: React.ReactNode) {
  return render(
    <StationProvider>
      <MemoryRouter initialEntries={[path]}>
        <I18nextProvider i18n={testI18n}>
          <ToastProvider>
            <Routes>{routes}</Routes>
          </ToastProvider>
        </I18nextProvider>
      </MemoryRouter>
    </StationProvider>,
  )
}

/** A matchMedia stub: {@code width} decides every min-width / max-width query. */
function screenWidth(width: number) {
  vi.stubGlobal('matchMedia', (query: string) => {
    const min = /min-width:\s*(\d+)px/.exec(query)
    const max = /max-width:\s*(\d+)px/.exec(query)
    const matches = (min ? width >= +min[1] : true) && (max ? width <= +max[1] : true)
    return { matches, media: query, addEventListener: () => {}, removeEventListener: () => {} }
  })
}

beforeEach(() => {
  localStorage.clear()
  sessionStorage.clear()
  clearAccessToken()
  resetCapabilitiesCache()
  testI18n.changeLanguage('en')
  sellTiming.timeoutMs = 10_000
  sellTiming.retryDelaysMs = [5, 5, 5]
  sellTiming.undoCardMs = 8_000
})
afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

// ── Sell / Exchange fakes ────────────────────────────────────────────────────────

const LIVE = { eventId: EVENT, name: 'Zamalek Winter Bazar', day: 2, dayCount: 3, businessDay: TODAY,
               paymentMethods: ['cash', 'card', 'instapay'] }
const me = (role: string) => ({ name: 'X', email: 'x@y', role, bazar: true, bazarLive: LIVE })

const SHIRT_IMG = 'https://cdn.example/linen-shirt.jpg'
const size = (variant_id: string, title: string, sz: string, price: string, left: number, left_unlabelled: number) =>
  ({ variant_id, title, size: sz, price, left, left_unlabelled })
const CATALOG = {
  event_id: EVENT, event_name: 'Zamalek Winter Bazar', event_status: 'live', categories: [],
  products: [
    { number: 12, product_id: 'p-shirt', title: 'Linen shirt', colour: 'White', image_url: SHIRT_IMG, category: null,
      left: 2, price_min: '960.00', price_max: '960.00', sizes: [size('v-l', 'White / L', 'L', '960.00', 2, 1)] },
    { number: 14, product_id: 'p-cardigan', title: 'Wool cardigan', colour: 'Beige', image_url: null, category: null,
      left: 1, price_min: '800.00', price_max: '800.00', sizes: [size('v-cs', 'Beige / S', 'S', '800.00', 1, 1)] },
  ],
}
const OLD = {
  id: 's-old', sale_number: 'B-0101', sold_at: new Date().toISOString(), business_day: TODAY, status: 'active',
  price: '800.00', net_price: '800.00', price_source: 'bulk', method: 'cash', piece_id: 'pc-old', piece_code: 'P0000101',
  variant_id: 'v-cs', product_title: 'Wool cardigan', variant_title: 'Beige / S', seller_id: 'u-worker',
  seller_name: 'Omar', customer_name: null, customer_phone: null, undone_at: null, replayed: false,
}
/** GET /piece — the real lookup's shape, variant_id included (BazarSaleService.lookupPiece). */
const PIECES: Record<string, unknown> = {
  P0000101: { piece_id: 'pc-old', piece_code: 'P0000101', variant_id: 'v-cs', product_title: 'Wool cardigan',
              variant_title: 'Beige / S', price: '800.00', state: 'sold', sale: OLD, damaged: false },
  P0000301: { piece_id: 'pc-l1', piece_code: 'P0000301', variant_id: 'v-l', product_title: 'Linen shirt',
              variant_title: 'White / L', price: '960.00', state: 'for_sale', sale: null, damaged: false },
}

function sellFakes(role: 'owner' | 'manager' | 'worker'): Handler[] {
  setAccessToken(fakeJwt(role))
  return [
    (url, init) => {
      if ((init?.method ?? 'GET').toUpperCase() !== 'GET' || !url.includes(`/bazar-events/${EVENT}/piece?`)) return undefined
      const p = PIECES[new URL(url, 'http://x').searchParams.get('code') ?? '']
      return p ? json(200, p) : json(404, { code: 'BAZAR_PIECE_NOT_FOUND', message_en: 'Not a piece.' })
    },
    on('GET', '/me', () => json(200, me(role))),
    on('GET', `/bazar-events/${EVENT}/catalog`, () => json(200, CATALOG)),
    on('GET', `/bazar-events/${EVENT}/sales`, () => json(200, { items: [], next_cursor: null })),
    on('GET', `/bazar-events/${EVENT}/today`, () => json(200, { business_day: TODAY, total: '0', sale_count: 0,
      by_method: { cash: '0' }, per_seller: [] })),
  ]
}

async function scanCode(user: ReturnType<typeof userEvent.setup>, code: string) {
  const input = await screen.findByTestId('bazar-code-input')
  await user.clear(input)
  await user.type(input, `${code}{Enter}`)
}

describe('x17 Exchange — the new piece shows its photo', () => {
  test('a scanned new piece: its product photo, not the letter placeholder (the piece coming back keeps its own)', async () => {
    install(...sellFakes('worker'))
    renderAt(`/bazar/${EVENT}/exchange`, <Route path="/bazar/:id/exchange" element={<BazarExchange />} />)
    const user = userEvent.setup()
    await scanCode(user, 'P0000101')
    expect(await screen.findByTestId('exchange-old')).toHaveTextContent('Wool cardigan')
    await scanCode(user, 'P0000301')
    const card = await screen.findByTestId('exchange-new')
    expect(card).toHaveTextContent('P0000301')
    const img = card.querySelector('img')
    expect(img).not.toBeNull()
    expect(img!.getAttribute('src')).toBe(SHIRT_IMG)
  })
})

describe('s14 Sell back link', () => {
  const backLink = async (name: string) => screen.findByRole('link', { name })

  test('owner on a laptop (1280 px) → "Back to the bazar" → /bazar/:id', async () => {
    screenWidth(1280)
    install(...sellFakes('owner'))
    renderAt(`/bazar/${EVENT}/sell`, <Route path="/bazar/:id/sell" element={<BazarSell />} />)
    const link = await backLink(en.bazar.sell.backToBazar)
    expect(link).toHaveAttribute('href', `/bazar/${EVENT}`)
    expect(screen.queryByRole('link', { name: en.bazar.sell.home })).toBeNull()
  })

  test('manager on a laptop → the bazar page too', async () => {
    screenWidth(1440)
    install(...sellFakes('manager'))
    renderAt(`/bazar/${EVENT}/sell`, <Route path="/bazar/:id/sell" element={<BazarSell />} />)
    expect(await backLink(en.bazar.sell.backToBazar)).toHaveAttribute('href', `/bazar/${EVENT}`)
  })

  test('a worker on a laptop, and an owner on a phone, keep Home', async () => {
    screenWidth(1280)
    install(...sellFakes('worker'))
    renderAt(`/bazar/${EVENT}/sell`, <Route path="/bazar/:id/sell" element={<BazarSell />} />)
    expect(await backLink(en.bazar.sell.home)).toHaveAttribute('href', `/bazar/${EVENT}/home`)
    cleanup()

    screenWidth(390)
    install(...sellFakes('owner'))
    renderAt(`/bazar/${EVENT}/sell`, <Route path="/bazar/:id/sell" element={<BazarSell />} />)
    expect(await backLink(en.bazar.sell.home)).toHaveAttribute('href', `/bazar/${EVENT}/home`)
  })
})

// ── d4 an over-only day ───────────────────────────────────────────────────────

function closedDay(over: string, notReceived = '0', status: BazarDay['status'] = 'closed_balanced'): BazarDay {
  return {
    business_day: '2026-11-21', day_number: 2, is_today: false, needs_close: false,
    money: { by_method: { cash: '1000' }, total: '1000', sales: 3 }, status,
    close: { id: 'c-1', closed_at: '2026-11-21T20:00:00Z', closed_by_name: 'Nour', note: null, supersedes_id: null,
      result: { opening_float: '0', cash_kept: '0', take_home: '1050', not_received_total: notReceived,
        not_received: { cash: notReceived, card: '0', instapay: '0' }, over_total: over, methods: [] } },
    close_count: 1, opening_float_default: { amount: null, source: 'none' },
  }
}

function report(): BazarReport {
  return {
    event: { id: EVENT, name: 'Zamalek Winter Bazar', status: 'ended', starts_on: '2026-11-20', ends_on: '2026-11-22',
             started_at: null, ended_at: null, location_name: 'Zamalek Bazar' },
    revenue: '2000', money_in: '2000', pieces_sold: 4, pieces_sent: 10, sell_through: '0.4', average_sale: '500',
    sales: 4, discounts: '0', returns: 0, exchanges: 0,
    sales_by_day: [
      { business_day: '2026-11-20', day_number: 1, sales: 1, revenue: '1000', money_in: '1000', status: 'closed_balanced' },
      { business_day: '2026-11-21', day_number: 2, sales: 3, revenue: '1000', money_in: '1000', status: 'closed_balanced' },
    ],
    busiest_hours: [{ hour: 17, sales: 4 }],
    top_products: [{ product_title: 'Wool cardigan', sold: 4, sent: 10, sell_through: '0.4', revenue: '2000' }],
    top_sizes: [],
    payment_split: [{ method: 'cash', amount: '2000', share: '1' }],
    money_not_received: { cash_short: '0', cash_over: '50', card_short: '0', card_over: '0', instapay_not_received: '0',
                          total: '0', days_closed: 2, days_not_closed: 0 },
    per_seller: [{ seller_name: 'Omar', pieces: 4, total: '2000' }],
    customers_saved: 0,
    transfer: { sent: 10, sold: 4, back: 6, damaged: 0, damaged_at_bazar: 0, lost: 0, outstanding: 0,
                transfer_id: 't-1', status: 'closed', balanced: true },
  } as unknown as BazarReport
}

describe('d4 an over-only closed day', () => {
  test('Close day badge: "Closed · 50 EGP over" in the amber tone; a really balanced day stays green', () => {
    render(<I18nextProvider i18n={testI18n}><DayStatusBadge day={closedDay('50')} /></I18nextProvider>)
    const badge = screen.getByTestId('day-status-2026-11-21')
    expect(badge.textContent).toMatch(/^Closed · 50.*over$/)
    expect(badge.textContent).not.toMatch(/balanced/i)
    expect(badge.className).toContain('text-warning-text')
    cleanup()

    render(<I18nextProvider i18n={testI18n}><DayStatusBadge day={closedDay('0')} /></I18nextProvider>)
    expect(screen.getByTestId('day-status-2026-11-21')).toHaveTextContent(en.bazar.close.status.closed_balanced)
    expect(screen.getByTestId('day-status-2026-11-21').className).toContain('text-success-text')
  })

  test('Arabic badge: «مغلق · … زيادة»', async () => {
    await testI18n.changeLanguage('ar')
    render(<I18nextProvider i18n={testI18n}><DayStatusBadge day={closedDay('50')} /></I18nextProvider>)
    const text = screen.getByTestId('day-status-2026-11-21').textContent ?? ''
    expect(text.startsWith('مغلق · ')).toBe(true)
    expect(text.endsWith('زيادة')).toBe(true)
  })

  test('report money by day: the over-only day reads "Over", the balanced one "Balanced"; day-level short = "Not received"', async () => {
    setAccessToken(fakeJwt('owner'))
    install(
      on('GET', `/bazar-events/${EVENT}/report`, () => json(200, report())),
      on('GET', `/bazar-events/${EVENT}/days`, () => json(200, { today: '2026-11-23', payment_methods: ['cash'],
        days: [{ ...closedDay('0'), business_day: '2026-11-20', day_number: 1 }, closedDay('50')] })),
    )
    renderAt(`/bazar/${EVENT}/report`, <Route path="/bazar/:id/report" element={<BazarReportPage />} />)
    await waitFor(() => expect(screen.getByTestId('report-day-2026-11-21')).toHaveTextContent(en.bazar.r2.close.chip.closed_over))
    expect(screen.getByTestId('report-day-2026-11-20')).toHaveTextContent(en.bazar.r2.close.chip.closed_balanced)
    expect(en.bazar.r2.close.chip.closed_short).toBe('Not received')
    expect(en.bazar.r2.close.chip.closed_over).toBe('Over')
  })
})

// ── w2 Keep mode wording ─────────────────────────────────────────────────────

describe('w2 Keep mode never says pieces leave online stock', () => {
  test('New bazar: step 2 reads "Online stock doesn\'t change" once Keep is chosen', async () => {
    setAccessToken(fakeJwt('owner'))
    install(on('GET', '/locations', () => json(200, [])))
    renderAt('/bazar/new', <Route path="/bazar/new" element={<BazarNewEvent />} />)
    const user = userEvent.setup()
    const steps = await screen.findByTestId('bazar-steps')
    expect(steps).toHaveTextContent(en.bazar.r1.steps.s2d)
    await user.click(within(screen.getByTestId('online-stock-leave')).getByRole('radio'))
    await waitFor(() => expect(screen.getByTestId('bazar-steps')).toHaveTextContent(en.bazar.r1.steps.s2dKeep))
    expect(screen.getByTestId('bazar-steps')).not.toHaveTextContent(/leave online stock/i)
  })

  test('wizard Ready (Keep, not sent yet): the Keep hint, not "they leave online stock then"', async () => {
    setAccessToken(fakeJwt('owner'))
    install(...wizardServer({ online_stock: 'leave' }))
    renderAt('/bazar/setup', <Route path="/bazar/setup" element={<BazarSetupWizard />} />)
    const user = userEvent.setup()
    expect(await screen.findByTestId('bazar-setup-prices')).toBeInTheDocument()
    await user.click(screen.getByTestId('bazar-setup-next'))
    const ready = await screen.findByTestId('bazar-setup-ready')
    expect(ready).toHaveTextContent(en.bazar.u1b.setup.sendHintKeep)
    expect(ready).not.toHaveTextContent(/leave online stock/i)
  })
})

// ── l13 label size ───────────────────────────────────────────────────────────

const EV = 'ev1'
function wizardDetail(over: Record<string, unknown> = {}) {
  return {
    id: EV, name: 'Zamalek Winter Bazar', starts_on: '2026-11-20', ends_on: '2026-11-22', status: 'draft',
    location_id: 'l1', location_name: 'Zamalek', transfer_id: 't-1', created_at: '2026-11-18T08:00:00Z',
    transfer_status: 'preparing', transfer_sent_at: null, transfer_shopify_sync_mode: null,
    location_shopify_sync_mode: 'remove', online_stock: 'remove', online_stock_locked: false,
    payment_methods: ['cash'], seller_roles: ['owner'], discount_pct: null, round_to: null, started_at: null, ended_at: null,
    counts: { sent: 6, at_bazar: 0, sold: 0, back: 0, lost: 0 },
    today: { business_day: TODAY, by_method: {}, total: '0', sales: 0 },
    totals: { by_method: {}, total: '0', sales: 0, returns: 0 },
    ...over,
  }
}
const PRICES = [
  { variant_id: 'v-scarf', sku: 'SCARF', variant_title: 'Default Title', product_title: 'Knit scarf', shopify_price: '400.00', price: '400.00', source: 'shopify' },
]
/** bazarB9c's server: a lowered batch with nothing left at Main → the wizard resumes at Prices. */
function wizardServer(ev: Record<string, unknown> = {}, batch: Record<string, unknown> | null = {
  eventId: EV, eventName: 'Zamalek Winter Bazar', eventStatus: 'draft', labelledReceiptId: 'rc-l',
  countOnlyReceiptId: 'rc-c', pieces: 6, receivedAt: '2026-11-21T10:00:00Z', lowered: true,
  loweredAt: '2026-11-21T11:00:00Z', transferStatus: 'preparing', onSend: 6, leftAtMain: 0,
}): Handler[] {
  return [
    on('GET', '/me', () => json(200, { role: 'owner', name: 'Nour', setupStep: null, setupIntro: 'bazar', bazar: true, bazarSetup: true })),
    on('GET', '/bazar-setup', () => json(200, { on: true, canSetUp: true, batch })),
    on('GET', '/bazar-setup/products', () => json(200, { stockKnown: true, products: [{ id: 'p', title: 'Knit scarf', imageUrl: null,
      variants: [{ id: 'v-scarf', title: null, sku: 'SCARF', price: '400.00', otherLocations: 2 }] }] })),
    on('GET', `/bazar-events/${EV}`, () => json(200, wizardDetail(ev))),
    on('GET', `/bazar-events/${EV}/prices`, () => json(200, PRICES)),
    on('GET', '/transfers/t-1', () => json(200, { lines: [{ variant_id: 'v-scarf', qty_out: 3 }] })),
  ]
}

async function openBarcodes(...extra: Handler[]) {
  localStorage.setItem('traced.bazarSetup.v1', JSON.stringify({ eventId: EV }))
  setAccessToken(fakeJwt('owner'))
  install(...extra, ...wizardServer({}, null))
  renderAt('/bazar/setup', <Route path="/bazar/setup" element={<BazarSetupWizard />} />)
  const user = userEvent.setup()
  expect(await screen.findByTestId('bazar-setup-pick')).toBeInTheDocument()
  await user.click(screen.getByRole('checkbox', { name: 'Knit scarf' }))
  await user.click(screen.getByTestId('bazar-setup-next'))
  return screen.findByTestId('bazar-setup-barcodes')
}

const settings = (labelSize: string) => on('GET', '/tenant/settings', () => json(200, {
  name: 'Shop', pickupAddress: null, labelSize, defaultLanguage: 'en', timezone: 'Africa/Cairo', pickPackMode: 'pick_pack',
  consentPrivacyVersion: null, consentTermsVersion: null, consentAcceptedAt: null }))

describe('l13 the wizard shows the store\'s label size', () => {
  test('60x12 → the jewelry rat-tail label, never "50 × 25"', async () => {
    const step = await openBarcodes(settings('60x12'))
    await waitFor(() => expect(within(step).getByTestId('bazar-setup-label-size'))
      .toHaveTextContent(`Label size: ${en.settings.labelSizeRatTail}`))
    expect(step).not.toHaveTextContent('50 × 25')
  })

  test('40x25 → "Label size: 40 × 25 mm"', async () => {
    const step = await openBarcodes(settings('40x25'))
    await waitFor(() => expect(within(step).getByTestId('bazar-setup-label-size')).toHaveTextContent('Label size: 40 × 25 mm'))
  })

  test('settings can\'t be read → no label size line at all (never a default)', async () => {
    const step = await openBarcodes(on('GET', '/tenant/settings', () => json(403, { code: 'FORBIDDEN' })))
    await waitFor(() => expect(calls.some(c => c.url.includes('/tenant/settings'))).toBe(true))
    expect(within(step).queryByTestId('bazar-setup-label-size')).toBeNull()
    expect(step).not.toHaveTextContent(/Label size/)
  })
})
