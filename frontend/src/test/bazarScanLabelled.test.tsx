import { describe, test, expect, beforeEach, afterEach, vi } from 'vitest'
import { screen, render, cleanup, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Routes, Route, useLocation } from 'react-router-dom'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import i18next from 'i18next'
import en from '../locales/en.json'
import BazarSell from '../pages/bazar/phone/BazarSell'
import BazarExchange from '../pages/bazar/phone/BazarExchange'
import { StationProvider } from '../components/StationProvider'
import { ToastProvider } from '../components/ui'
import { clearAccessToken, setAccessToken } from '../auth'
import { resetCapabilitiesCache } from '../capabilities'
import { sellTiming } from '../bazar/useQuickSell'

// The camera is replaced by a button that "reads" a code — jsdom has no camera.
vi.mock('../pages/scanpair/CameraReader', () => ({
  default: ({ onRead }: { onRead: (c: string) => void }) => (
    <button type="button" onClick={() => onRead('P0000777')}>fake-camera-read</button>
  ),
}))

const testI18n = i18next.createInstance()
testI18n.use(initReactI18next).init({
  lng: 'en', fallbackLng: 'en', initImmediate: false,
  resources: { en: { translation: en } }, interpolation: { escapeValue: false },
})

const EVENT = 'e-1'
const TODAY = '2026-11-20'

function fakeJwt(role: 'owner' | 'manager' | 'worker', sub = `u-${role}`): string {
  return `h.${btoa(JSON.stringify({ role, sub }))}.s`
}

function json(status: number, body: unknown) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => body,
  } as unknown as Response)
}

const LIVE = { eventId: EVENT, name: 'Zamalek Winter Bazar', day: 2, dayCount: 3, businessDay: TODAY,
               paymentMethods: ['cash', 'card', 'instapay'] }

function me(role: string, live: unknown = LIVE) {
  return { name: 'X', email: 'x@y', role, bazar: true, ...(live ? { bazarLive: live } : {}) }
}

let n = 0
function sale(over: Partial<Record<string, unknown>> = {}) {
  n += 1
  return {
    id: `s-${n}`, sale_number: `B-${String(n).padStart(4, '0')}`, sold_at: new Date().toISOString(),
    business_day: TODAY, status: 'active', price: '960.00', price_source: 'bulk', method: 'cash',
    piece_id: `p-${n}`, piece_code: 'P0000001', variant_id: 'v-1', product_title: 'Linen shirt',
    variant_title: 'White / M', seller_id: 'u-worker', seller_name: 'Omar', customer_name: null,
    customer_phone: null, undone_at: null, replayed: false, ...over,
  }
}

type Handler = (url: string, init: RequestInit | undefined) => Promise<Response> | undefined
let handlers: Handler[] = []
let calls: { url: string; method: string; body: unknown }[] = []

function install(...hs: Handler[]) {
  handlers = hs
  calls = []
  vi.stubGlobal('fetch', vi.fn((url: string, init?: RequestInit) => {
    const method = (init?.method ?? 'GET').toUpperCase()
    let body: unknown = undefined
    try { body = init?.body ? JSON.parse(String(init.body)) : undefined } catch { body = init?.body }
    calls.push({ url, method, body })
    for (const h of handlers) {
      const r = h(url, init)
      if (r) return r
    }
    return json(404, {})
  }))
}

const on = (method: string, frag: string, fn: (init: RequestInit | undefined) => Promise<Response>): Handler =>
  (url, init) => ((init?.method ?? 'GET').toUpperCase() === method && url.includes(frag) ? fn(init) : undefined)

const sells = () => calls.filter(c => c.method === 'POST' && c.url.endsWith(`/bazar-events/${EVENT}/sell`))

function Where() {
  const loc = useLocation()
  return <div data-testid="where">{loc.pathname}</div>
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

beforeEach(() => {
  localStorage.clear()
  sessionStorage.clear()
  clearAccessToken()
  resetCapabilitiesCache()
  sellTiming.timeoutMs = 10_000
  sellTiming.retryDelaysMs = [5, 5, 5]
  sellTiming.undoCardMs = 8_000
})

afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})



// Helpers copied from bazarB7c.test.tsx (that file is not edited).
// (B7c) — returns / exchanges without a label: find the sale by product + size (+ phone / receipt), one match
// to confirm, several to pick from (masked customer), none; return / exchange sent by sale id; a tapped new piece.

const CATALOG = {
  event_id: EVENT, event_name: 'Zamalek Winter Bazar', event_status: 'live',
  categories: [{ name: 'Knitwear', count: 1 }, { name: 'Shirts', count: 1 }],
  products: [
    { number: 12, product_id: 'p-shirt', title: 'Linen shirt', colour: 'White', image_url: null, category: 'Shirts',
      left: 6, price_min: '960.00', price_max: '960.00', sizes: [
        { variant_id: 'v-s', title: 'White / S', size: 'S', price: '960.00', left: 0 },
        { variant_id: 'v-m', title: 'White / M', size: 'M', price: '960.00', left: 3 },
        { variant_id: 'v-l', title: 'White / L', size: 'L', price: '960.00', left: 3 },
      ] },
    { number: 14, product_id: 'p-cardigan', title: 'Wool cardigan', colour: 'Beige', image_url: null, category: 'Knitwear',
      left: 1, price_min: '800.00', price_max: '800.00', sizes: [
        { variant_id: 'v-cs', title: 'Beige / S', size: 'S', price: '800.00', left: 1 },
      ] },
  ],
}

function soldSale(variant: string) {
  return {
    id: 's-1', sale_number: 'B-0101', sold_at: new Date().toISOString(), business_day: TODAY, status: 'active',
    price: '960.00', price_source: 'bulk', method: 'cash', piece_id: 'pc-9', piece_code: 'P0000909', variant_id: variant,
    product_title: 'Linen shirt', variant_title: 'White / M', seller_id: 'u-worker', seller_name: 'Omar',
    customer_name: null, customer_phone: null, undone_at: null, replayed: false,
  }
}

function base(role: 'worker' | 'owner' = 'worker'): Handler[] {
  setAccessToken(fakeJwt(role))
  return [
    on('GET', '/api/v1/me', () => json(200, me(role))),
    on('GET', `/bazar-events/${EVENT}/catalog`, () => json(200, CATALOG)),
    on('GET', `/bazar-events/${EVENT}/sales`, () => json(200, { items: [], next_cursor: null })),
    on('GET', `/bazar-events/${EVENT}/today`, () => json(200, { business_day: TODAY, total: '0', sale_count: 0,
      by_method: { cash: '0' }, per_seller: [] })),
  ]
}


function found(sales: unknown[], count = sales.length) {
  return { variant_id: 'v-s', count, sales }
}
function soldOf(id: string, number: string, over: Record<string, unknown> = {}) {
  return { ...soldSale('v-s'), id, sale_number: number, variant_title: 'White / S', price: '960.00', net_price: '960.00',
           customer_name: null, customer_phone: null, ...over }
}
const finds = () => calls.filter(c => c.method === 'POST' && c.url.includes('/sales/find'))
const posts = (path: string) => calls.filter(c => c.method === 'POST' && c.url.endsWith(path))

async function pickSize(user: ReturnType<typeof userEvent.setup>, productIndex: number, sizeIndex: number) {
  const sheet = await screen.findByTestId('bazar-pick-sheet')
  await user.click(within(sheet).getAllByTestId('pick-product')[productIndex].querySelector('button')!)
  await user.click(within(sheet).getAllByTestId('pick-size')[sizeIndex])
  await user.click(within(sheet).getByTestId('pick-sell'))
}


// 2026-11-29 (ClickUp 123ru7v3ayb) — a tap never sells / gives a LABELLED piece: Exchange's "Pick without barcode" asks
// for a scan of the piece in the customer's hand exactly like Sell (needsScan: left > 0, 0 unlabelled), and every tap
// path handles the server's 409 BAZAR_SCAN_LABELLED (quick: the ask; cart: the line marked; exchange: back to the new
// piece with the ask). The fakes answer like the real endpoints: /piece looks a code up, /exchange and /sell refuse a
// tap of a labelled-only size.

const size = (variant_id: string, title: string, sz: string, price: string, left: number, left_unlabelled: number) =>
  ({ variant_id, title, size: sz, price, left, left_unlabelled })

/** Linen shirt M: 2 left, both labelled. L: 2 left, 1 without a label. Cardigan S: the piece coming back. */
function catalog(mUnlabelled = 0) {
  return {
    event_id: EVENT, event_name: 'Zamalek Winter Bazar', event_status: 'live', categories: [],
    products: [
      { number: 12, product_id: 'p-shirt', title: 'Linen shirt', colour: 'White', image_url: null, category: null,
        left: 4, price_min: '960.00', price_max: '960.00', sizes: [
          size('v-m', 'White / M', 'M', '960.00', 2, mUnlabelled),
          size('v-l', 'White / L', 'L', '960.00', 2, 1),
        ] },
      { number: 14, product_id: 'p-cardigan', title: 'Wool cardigan', colour: 'Beige', image_url: null, category: null,
        left: 1, price_min: '800.00', price_max: '800.00', sizes: [size('v-cs', 'Beige / S', 'S', '800.00', 1, 1)] },
    ],
  }
}

const SCAN_LABELLED = {
  code: 'BAZAR_SCAN_LABELLED',
  message_en: "Linen shirt · White / M: scan the piece in the customer's hand — the ones left have labels.",
  message_ar: 'امسح القطعة', details: { variant_id: 'v-m', product_title: 'Linen shirt', variant_title: 'White / M' },
}

const OLD = { ...soldSale('v-cs'), id: 's-old', sale_number: 'B-0101', piece_id: 'pc-old', piece_code: 'P0000101',
  product_title: 'Wool cardigan', variant_title: 'Beige / S', price: '800.00', net_price: '800.00' }

/** The /piece lookup of the real endpoint: the piece coming back (sold here), pieces for sale, not here, sold. */
const PIECES: Record<string, unknown> = {
  P0000101: { piece_id: 'pc-old', piece_code: 'P0000101', product_title: 'Wool cardigan', variant_title: 'Beige / S',
              price: '800.00', state: 'sold', sale: OLD },
  P0000201: { piece_id: 'pc-m1', piece_code: 'P0000201', product_title: 'Linen shirt', variant_title: 'White / M',
              price: '960.00', state: 'for_sale', sale: null },
  P0000301: { piece_id: 'pc-l1', piece_code: 'P0000301', product_title: 'Linen shirt', variant_title: 'White / L',
              price: '960.00', state: 'for_sale', sale: null },
  P0000901: { piece_id: 'pc-x', piece_code: 'P0000901', product_title: 'Silk scarf', variant_title: null,
              price: '300.00', state: 'not_here', sale: null },
  P0000902: { piece_id: 'pc-y', piece_code: 'P0000902', product_title: 'Linen shirt', variant_title: 'White / M',
              price: '960.00', state: 'sold', sale: { ...soldSale('v-m'), id: 's-y', sale_number: 'B-0042', seller_name: 'Omar' } },
}

function fakes(opts: { mUnlabelled?: number; refuseExchangeTap?: boolean; refuseSellTap?: boolean } = {}): Handler[] {
  return [
    (url, init) => {
      if ((init?.method ?? 'GET').toUpperCase() !== 'GET' || !url.includes(`/bazar-events/${EVENT}/piece?`)) return undefined
      const code = new URL(url, 'http://x').searchParams.get('code') ?? ''
      const p = PIECES[code]
      return p ? json(200, p) : json(404, { code: 'BAZAR_PIECE_NOT_FOUND', message_en: 'Not a piece.' })
    },
    on('POST', `/bazar-events/${EVENT}/exchange`, init => {
      const b = JSON.parse(String(init?.body))
      if (b.new_variant_id === 'v-m' && opts.refuseExchangeTap) return json(409, SCAN_LABELLED)
      return json(200, { old_sale: { ...OLD, status: 'returned' }, new_sale: { ...soldSale(b.new_variant_id ?? 'v-m'), id: 's-new',
        sale_number: 'B-0102' }, difference: '160.00', money: { kind: 'payment', method: 'cash', amount: '160.00' } })
    }),
    on('POST', `/bazar-events/${EVENT}/sell`, init => {
      const b = JSON.parse(String(init?.body))
      if (b.variant_id === 'v-m' && opts.refuseSellTap) return json(409, SCAN_LABELLED)
      return json(200, { ...soldSale(b.variant_id ?? 'v-l'), id: 's-sold', sale_number: 'B-0103' })
    }),
    on('GET', `/bazar-events/${EVENT}/catalog`, () => json(200, catalog(opts.mUnlabelled ?? 0))),
    ...base(),
  ]
}

const catalogReads = () => calls.filter(c => c.method === 'GET' && c.url.includes(`/bazar-events/${EVENT}/catalog`)).length
const exchangePosts = () => calls.filter(c => c.method === 'POST' && c.url.endsWith('/exchange'))

function renderExchange() {
  renderAt(`/bazar/${EVENT}/exchange`, <Route path="/bazar/:id/exchange" element={<BazarExchange />} />)
}

async function scanCode(user: ReturnType<typeof userEvent.setup>, code: string) {
  const input = await screen.findByTestId('bazar-code-input')
  await user.clear(input)
  await user.type(input, `${code}{Enter}`)
}

/** The piece coming back by its label, then "Pick without barcode" → Linen shirt → size {@code sizeIndex}. */
async function oldThenPick(user: ReturnType<typeof userEvent.setup>, sizeIndex: number) {
  await scanCode(user, 'P0000101')
  expect(await screen.findByTestId('exchange-old')).toHaveTextContent('Wool cardigan')
  await user.click(screen.getByTestId('exchange-pick'))
  await pickSize(user, 0, sizeIndex)
}

describe('Exchange — the new piece without a barcode follows Sell\'s scan-in-hand rule', () => {
  test('a) only labelled pieces of the size left → asks for a scan of the piece in hand; nothing tapped, nothing sent', async () => {
    install(...fakes())
    renderExchange()
    const user = userEvent.setup()
    await oldThenPick(user, 0)
    expect((await screen.findByTestId('bazar-scan-ask')).textContent)
      .toBe("Linen shirt · White / M: scan the piece in the customer's hand — the ones left have labels.")
    expect(screen.queryByTestId('exchange-new')).toBeNull()
    expect(screen.queryByTestId('exchange-confirm')).toBeNull()
    expect(screen.getByTestId('exchange-old')).toHaveTextContent('Wool cardigan')
    await waitFor(() => expect(document.activeElement).toBe(screen.getByTestId('bazar-code-input')))
    expect(screen.getAllByTestId('bazar-code-input')).toHaveLength(1)
    expect(exchangePosts()).toHaveLength(0)
  })

  test('b) a size with a piece without a label → tapped as before, new_variant_id sent, no ask (positive control)', async () => {
    install(...fakes())
    renderExchange()
    const user = userEvent.setup()
    await oldThenPick(user, 1)
    expect(await screen.findByTestId('exchange-new')).toHaveTextContent('Linen shirt · White / L')
    expect(screen.queryByTestId('bazar-scan-ask')).toBeNull()
    await user.click(screen.getByTestId('exchange-confirm'))
    await waitFor(() => expect(exchangePosts()).toHaveLength(1))
    expect(exchangePosts()[0].body).toMatchObject({ old_code: 'P0000101', new_variant_id: 'v-l' })
    expect(await screen.findByTestId('exchange-done')).toBeInTheDocument()
  })

  test('c) after the ask a scan is checked as always: not here / already sold / the piece coming back refused, another size accepted', async () => {
    install(...fakes())
    renderExchange()
    const user = userEvent.setup()
    await oldThenPick(user, 0)
    await screen.findByTestId('bazar-scan-ask')

    await scanCode(user, 'P0000901')
    expect(await screen.findByText(en.bazar.sellError.notHere)).toBeInTheDocument()
    expect(screen.queryByTestId('bazar-scan-ask')).toBeNull()               // a new scan ends the ask
    await scanCode(user, 'P0000902')
    expect(await screen.findByText(en.bazar.sellError.alreadySold)).toBeInTheDocument()
    await scanCode(user, 'P0000101')
    expect(await screen.findByText(en.bazar.sellError.samePiece)).toBeInTheDocument()

    // A valid piece of ANOTHER size (L, not the asked M): accepted exactly as Sell accepts it — no variant check.
    await scanCode(user, 'P0000301')
    expect(await screen.findByTestId('exchange-new')).toHaveTextContent('P0000301')
    await user.click(screen.getByTestId('exchange-confirm'))
    await waitFor(() => expect(exchangePosts()).toHaveLength(1))
    expect(exchangePosts()[0].body).toMatchObject({ old_code: 'P0000101', new_code: 'P0000301' })
    expect((exchangePosts()[0].body as Record<string, unknown>).new_variant_id).toBeUndefined()
  })

  test('d) the server refuses the tapped new piece (stale "N left") → back to the new piece with the ask; the piece coming back kept', async () => {
    install(...fakes({ mUnlabelled: 1, refuseExchangeTap: true }))
    renderExchange()
    const user = userEvent.setup()
    await oldThenPick(user, 0)
    expect(await screen.findByTestId('exchange-new')).toHaveTextContent('Linen shirt · White / M')
    const reads = catalogReads()
    await user.click(screen.getByTestId('exchange-confirm'))
    expect((await screen.findByTestId('bazar-scan-ask')).textContent).toContain("scan the piece in the customer's hand")
    expect(screen.queryByTestId('exchange-new')).toBeNull()
    expect(screen.getByTestId('exchange-old')).toHaveTextContent('Wool cardigan')
    await waitFor(() => expect(catalogReads()).toBeGreaterThan(reads))
    await waitFor(() => expect(document.activeElement).toBe(screen.getByTestId('bazar-code-input')))
    expect(exchangePosts()).toHaveLength(1)
    // …then the piece in hand is scanned and the exchange goes through by its code.
    await scanCode(user, 'P0000201')
    await user.click(await screen.findByTestId('exchange-confirm'))
    await waitFor(() => expect(exchangePosts()).toHaveLength(2))
    expect(exchangePosts()[1].body).toMatchObject({ old_code: 'P0000101', new_code: 'P0000201' })
  })
})

function renderSell(mode: 'quick' | 'cart') {
  sessionStorage.setItem(`bazar-sell-mode:${EVENT}`, mode)
  renderAt(`/bazar/${EVENT}/sell`, <Route path="/bazar/:id/sell" element={<BazarSell />} />)
}

async function tapTile(user: ReturnType<typeof userEvent.setup>, index: number) {
  const tiles = await within(await screen.findByTestId('bazar-product-grid')).findAllByTestId('grid-tile')
  await user.click(tiles[index])
}

describe('Sell — the server\'s BAZAR_SCAN_LABELLED on a tap', () => {
  test('d) quick: a refused tap shows Sell\'s ask for that size, focuses the scanner and re-reads the catalog', async () => {
    install(...fakes({ mUnlabelled: 1, refuseSellTap: true }))
    renderSell('quick')
    const user = userEvent.setup()
    const reads0 = await waitFor(() => { const r = catalogReads(); expect(r).toBeGreaterThan(0); return r })
    await tapTile(user, 0)
    await waitFor(() => expect(sells()).toHaveLength(1))
    expect(sells()[0].body).toMatchObject({ variant_id: 'v-m' })
    expect((await screen.findByTestId('bazar-scan-ask')).textContent)
      .toBe("Linen shirt · White / M: scan the piece in the customer's hand — the ones left have labels.")
    await waitFor(() => expect(document.activeElement).toBe(screen.getByTestId('bazar-scan-input')))
    await waitFor(() => expect(catalogReads()).toBeGreaterThan(reads0))
    // Only the ask line says it — no error card for BAZAR_SCAN_LABELLED, and the sentence appears once.
    expect(screen.queryByTestId('sell-card-error')).toBeNull()
    expect(screen.getAllByText(/scan the piece in the customer's hand/)).toHaveLength(1)
  })

  test('d) cart: Complete refused for a tapped line → the cart is kept, that line marked, the catalog re-read', async () => {
    const tapped = (variant: string) => ({ index: 0, code: null, piece_id: null, piece_code: null, variant_id: variant,
      product_title: 'Linen shirt', variant_title: 'White / M', price: '960.00', error: null })
    install(
      on('POST', `/bazar-events/${EVENT}/cart/preview`, init => {
        const b = JSON.parse(String(init?.body))
        const lines = (b.lines as { variant_id?: string; code?: string }[]).map((l, i) => l.variant_id
          ? { ...tapped(l.variant_id), index: i }
          : { index: i, code: l.code, piece_id: 'pc-l1', piece_code: l.code, variant_id: 'v-l', product_title: 'Linen shirt',
              variant_title: 'White / L', price: '960.00', error: null })
        return json(200, { lines, subtotal: String(960 * lines.length), ok: true })
      }),
      on('POST', `/bazar-events/${EVENT}/cart/complete`, () => json(409, { ...SCAN_LABELLED,
        details: { ...SCAN_LABELLED.details, line_index: 1, line_code: 'Linen shirt · White / M' } })),
      ...fakes({ mUnlabelled: 1 }))
    renderSell('cart')
    const user = userEvent.setup()
    const input = await screen.findByTestId('bazar-scan-input')
    await user.type(input, 'P0000301{Enter}')
    await tapTile(user, 0)
    await waitFor(() => expect(screen.getAllByTestId('cart-line')).toHaveLength(2))
    const complete = screen.getByTestId('cart-complete')
    await waitFor(() => expect(complete).toBeEnabled())
    const reads = catalogReads()
    await user.click(complete)
    const err = await screen.findByTestId('cart-line-error')
    expect(err.textContent).toBe("Linen shirt · White / M: scan the piece in the customer's hand — the ones left have labels.")
    const lines = screen.getAllByTestId('cart-line')
    expect(lines).toHaveLength(2)
    expect(within(lines[1]).getByTestId('cart-line-error')).toBe(err)
    expect(within(lines[0]).queryByTestId('cart-line-error')).toBeNull()
    expect(screen.getByTestId('cart-complete')).toBeDisabled()
    await waitFor(() => expect(catalogReads()).toBeGreaterThan(reads))
  })
})
