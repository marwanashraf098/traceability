import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { Route, Routes, useLocation } from 'react-router-dom'
import i18next from 'i18next'
import { initReactI18next, I18nextProvider } from 'react-i18next'
import { render } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { setAccessToken, clearAccessToken } from '../auth'
import FulfillRoute from '../pages/fulfill/FulfillRoute'
import OrderDrawer from '../components/OrderDrawer'
import en from '../locales/en.json'
import ar from '../locales/ar.json'
import type { OrderDetail } from '../api'

/**
 * Repack needed S3 (ClickUp 123ru7v2cc2):
 *   - the Pick & Pack banner (both modes): hidden at 0, "N packed orders…" at N, "Review & repack" opens the Packed
 *     list filtered to repack-needed orders;
 *   - the Packed list's repack row: red "Repack needed" + the change, Unpack the primary action, shown to a worker
 *     (on that row only);
 *   - the order drawer's banner with Unpack.
 */

const json = (data: unknown, status = 200) => Promise.resolve({
  ok: status < 400, status, statusText: '',
  headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
  json: async () => structuredClone(data),
})

const CHANGE = {
  boxHas: [{ variantId: 'v36', name: 'Raw Denim - 36', quantity: 1 }],
  orderNow: [{ variantId: 'v38', name: 'Raw Denim - 38', quantity: 1 }],
  textEn: 'Box has: Raw Denim - 36 ×1 · Order now: Raw Denim - 38 ×1',
  textAr: 'في الصندوق: Raw Denim - 36 ×1 · الطلب الآن: Raw Denim - 38 ×1',
}
const row = (over: Record<string, unknown>) => ({
  orderId: 'o1', orderNumber: '#1047', customerName: 'Youssef Adel', status: 'awaiting_pickup', selfPickup: false,
  trackingNumber: '74821655', courier: 'bosta', carrierName: null, packedAt: '2026-12-01T09:12:00Z',
  packedByName: 'Ahmed', pieces: 1, pickupSessionId: null, pickupDate: null, pickupTimeSlot: null,
  editConflict: false, codMismatch: false, bostaCod: null, orderCod: null, ...over })
const ROWS = [
  row({ orderId: 'o-repack', orderNumber: 'BRK-47705-EG', editConflict: true, reason: 'repack', repackChange: CHANGE }),
  row({ orderId: 'o-fine', orderNumber: '#1048' }),
]

let mode: 'order_queue' | 'waybill_scan'
let repackCount: number
let calls: string[]

function backend(url: string) {
  calls.push(url)
  if (url.endsWith('/fulfill/mode')) return json({ mode })
  if (url.endsWith('/fulfill/repack-needed')) return json({ count: repackCount, orders: [] })
  if (url.endsWith('/fulfill/queue')) return json([])
  if (url.includes('/fulfill/queue/awaiting-waybill-count')) return json({ count: 0 })
  if (url.endsWith('/pack-sessions/summary')) return json({ packedToday: 0, openSessionId: null })
  if (url.endsWith('/fulfill/print-batches/today')) return json([])
  if (url.endsWith('/fulfill/printed-not-packed')) return json([])
  if (url.endsWith('/fulfill/packed')) return json(ROWS)
  return json({})
}

const token = (role: string) => `h.${btoa(JSON.stringify({ role }))}.s`

function Where() { const l = useLocation(); return <div data-testid="where">{l.pathname + l.search}</div> }

function renderFulfill(path = '/fulfill') {
  return renderWithProviders(
    <Routes><Route path="/fulfill" element={<><FulfillRoute /><Where /></>} /></Routes>,
    { initialEntries: [path] },
  )
}

beforeEach(() => {
  vi.stubGlobal('localStorage', { getItem: vi.fn().mockReturnValue(null), setItem: vi.fn(), removeItem: vi.fn() })
  setAccessToken(token('manager'))
  mode = 'order_queue'
  repackCount = 0
  calls = []
  stubFetchWithShellDefaults(vi.fn(backend), { passRepackNeeded: true })
})
afterEach(() => { vi.unstubAllGlobals(); clearAccessToken() })

describe('Pick & Pack banner', () => {
  test.each(['order_queue', 'waybill_scan'] as const)('%s: hidden at 0', async m => {
    mode = m
    renderFulfill()
    await waitFor(() => expect(calls.some(u => u.endsWith('/fulfill/repack-needed'))).toBe(true))
    await screen.findByRole('heading', { name: 'Pick & Pack', level: 1 })
    expect(screen.queryByTestId('repack-banner')).toBeNull()
  })

  test.each(['order_queue', 'waybill_scan'] as const)('%s: N packed orders, no dismiss button', async m => {
    mode = m
    repackCount = 3
    renderFulfill()
    const banner = await screen.findByTestId('repack-banner')
    expect(banner).toHaveTextContent('⚠ 3 packed orders were changed in Shopify and need repacking')
    expect(within(banner).getAllByRole('button')).toHaveLength(1)
    expect(within(banner).getByRole('button')).toHaveTextContent('Review & repack')
  })

  test('one order: singular text', async () => {
    repackCount = 1
    renderFulfill()
    expect(await screen.findByTestId('repack-banner'))
      .toHaveTextContent('⚠ 1 packed order was changed in Shopify and needs repacking')
  })

  test('"Review & repack" opens the Packed list filtered to repack-needed orders', async () => {
    repackCount = 1
    const user = userEvent.setup()
    renderFulfill()
    await user.click(within(await screen.findByTestId('repack-banner')).getByRole('button', { name: 'Review & repack' }))
    await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/fulfill?tab=packed&filter=repack'))
    const section = await screen.findByTestId('packed-orders')
    await waitFor(() => expect(within(section).getAllByTestId('packed-row')).toHaveLength(1))
    expect(within(section).getByTestId('packed-row')).toHaveTextContent('BRK-47705-EG')
    expect(within(section).getByTestId('packed-filter-repack')).toHaveTextContent('Showing only orders that need repacking')
    await user.click(within(section).getByRole('button', { name: 'Show all packed orders' }))
    await waitFor(() => expect(within(section).getAllByTestId('packed-row')).toHaveLength(2))
  })

  test('waybill mode: the same filter on its Packed section', async () => {
    mode = 'waybill_scan'
    renderFulfill('/fulfill?tab=packed&filter=repack')
    const section = await screen.findByTestId('packed-orders')
    await waitFor(() => expect(within(section).getAllByTestId('packed-row')).toHaveLength(1))
  })
})

describe('Packed list — repack row', () => {
  async function rows(role: string) {
    setAccessToken(token(role))
    renderFulfill('/fulfill?tab=packed')
    const section = await screen.findByTestId('packed-orders')
    const rs = await within(section).findAllByTestId('packed-row')
    return { repack: rs.find(r => r.textContent!.includes('BRK-47705-EG'))!, fine: rs.find(r => r.textContent!.includes('#1048'))! }
  }

  test('red "Repack needed" + the change, no yellow Edited chip, Unpack is the primary action', async () => {
    const { repack } = await rows('manager')
    expect(within(repack).getByTestId('packed-reason-repack')).toHaveTextContent('Repack needed')
    expect(within(repack).getByTestId('packed-repack-change')).toHaveTextContent(CHANGE.textEn)
    expect(within(repack).queryByTestId('packed-edited')).toBeNull()
    expect(within(repack).queryByTestId('packed-in-pickup')).toBeNull()
    const unpack = within(repack).getByRole('button', { name: 'Unpack' })
    expect(unpack.className).toContain('bg-trace-blue')
  })

  test('a worker gets Unpack on the repack row only', async () => {
    const { repack, fine } = await rows('worker')
    expect(within(repack).getByRole('button', { name: 'Unpack' })).toBeInTheDocument()
    expect(within(fine).queryByRole('button', { name: 'Unpack' })).toBeNull()
  })
})

describe('Order drawer', () => {
  function renderDrawer(o: Partial<OrderDetail>, lang: 'en' | 'ar' = 'en') {
    const testI18n = i18next.createInstance()
    testI18n.use(initReactI18next).init({
      lng: lang, fallbackLng: 'en', resources: { en: { translation: en }, ar: { translation: ar } },
      interpolation: { escapeValue: false },
    })
    const full = {
      id: 'o-repack', number: 'BRK-47705-EG', customerName: null, customerPhone: null, address: null,
      paymentMethod: 'cod', codAmount: null, status: 'awaiting_pickup', onHold: false, holdReason: null,
      placedAt: '2026-12-01T08:00:00Z', createdAt: '2026-12-01T08:00:00Z', items: [], shipments: [],
      bostaLinkStatus: null, notTracedAt: null, isExchange: false, shopifyOrderUrl: null,
      derivedStatus: { primaryKey: 'status.awaiting_pickup', tone: 'INFO', healthChips: [], historicalNote: null,
        conflictKey: null, notTraced: false, packedConfirmed: true, fulfillmentKey: 'status.awaiting_pickup', fulfillmentTone: 'INFO' },
      physicallyWithCourier: false, ...o,
    }
    vi.stubGlobal('fetch', vi.fn((url: string) => {
      if (url.includes('/notes') || url.includes('/timeline')) return json([])
      if (url.includes('/orders/')) return json(full)
      return json({})
    }))
    return render(<MemoryRouter><I18nextProvider i18n={testI18n}>
      <OrderDrawer orderId="o-repack" onClose={() => {}} />
    </I18nextProvider></MemoryRouter>)
  }

  test('a banner with the change and Unpack while the order needs a repack', async () => {
    renderDrawer({ repackNeeded: CHANGE } as Partial<OrderDetail>)
    const b = await screen.findByTestId('drawer-repack-needed')
    expect(b).toHaveTextContent("Changed in Shopify after packing — unpack and repack it, don't hand it over.")
    expect(b).toHaveTextContent(CHANGE.textEn)
    expect(within(b).getByRole('link', { name: 'Unpack' }))
      .toHaveAttribute('href', '/fulfill?tab=packed&order=o-repack&unpack=1')
  })

  test('Arabic: the server\'s Arabic change text', async () => {
    renderDrawer({ repackNeeded: CHANGE } as Partial<OrderDetail>, 'ar')
    const b = await screen.findByTestId('drawer-repack-needed')
    expect(b).toHaveTextContent(CHANGE.textAr)
    expect(b).toHaveTextContent('فُكّه وأعد تغليفه')
  })

  test('no banner when the order doesn\'t need a repack', async () => {
    renderDrawer({})
    await screen.findByText('BRK-47705-EG')
    expect(screen.queryByTestId('drawer-repack-needed')).toBeNull()
  })
})
