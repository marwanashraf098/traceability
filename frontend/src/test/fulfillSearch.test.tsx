import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { Route, Routes, useLocation } from 'react-router-dom'
import i18n from '../i18n'
import * as api from '../api'
import { setAccessToken } from '../auth'
import { resetCapabilitiesCache } from '../capabilities'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import FulfillRoute from '../pages/fulfill/FulfillRoute'

// ClickUp 123ru7v3m7g S5 — the Fulfill search box: server-side over the three waybill-page sections and the queue
// page's Packed tab (order number "#3290" / "3290", a raw label "N-07-4412676272"); debounced, clearable, never
// auto-focused; one match is highlighted; nothing matching says so. (Setup copied from packedCancelledRows.test.tsx.)
// ClickUp 123ru7v3m7g S3 — a packed order that was cancelled (prod storm-eg #3290 / Tirenti #1414) or whose Bosta
// waybill was deleted (hs-sparkle #3172): red badge, pickup link hidden, Unpack primary, cancelled wording; the same
// row in both packing modes. (Setup copied from unpackOrder.test.tsx.)
// Unpack-order S4 — the Unpack button (owner / manager only) on the packed list, the confirm dialog (reason, "Other"
// note, Bosta COD reminder, the server's EN / AR refusal with the pickup-session link), the alert's deep link
// (?order=&unpack=1 opens the dialog), the reason in piece history, and the edit-conflict alert's "Unpack order".

function json(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
  })
}

const ROW = {
  orderId: 'o1', orderNumber: '#1047', customerName: 'Youssef Adel', status: 'awaiting_pickup', selfPickup: false,
  trackingNumber: '74821655', courier: 'bosta', carrierName: null, packedAt: '2026-10-31T09:12:00Z',
  packedByName: 'Ahmed', pieces: 2, pickupSessionId: null, pickupDate: null, pickupTimeSlot: null,
  editConflict: true, codMismatch: true, bostaCod: 1250, orderCod: 900,
}

let mode: 'waybill_scan' | 'order_queue'
const CANCELLED = { ...ROW, orderId: 'c1', orderNumber: '#3290', status: 'cancelled', trackingNumber: '4412676272',
  editConflict: false, codMismatch: true, pickupSessionId: 'pu-1', pickupDate: '2026-11-28', reason: 'cancelled' }
const DELETED = { ...ROW, orderId: 'd1', orderNumber: '#3172', status: 'awaiting_pickup', trackingNumber: '8603270810',
  editConflict: false, codMismatch: false, reason: 'waybill_deleted' }
const BATCH = { batchId: 'b1', batchNo: 1, createdAt: '2026-11-30T08:00:00Z', printedByName: 'Mona', waybillCount: 1,
  packed: 0, setAside: 0, cancelled: 0, waiting: 1 }
const NOT_PACKED = { orderId: 'w1', orderNumber: '#5120', customerName: 'Salma', shipmentId: 's9', trackingNumber: '7712003344',
  batchId: 'b1', batchNo: 1, printedAt: '2026-11-30T08:00:00Z', status: 'waiting', packerName: null, setAsideReason: null,
  exceptionType: null, subjectKey: null, reprintTrackingNumber: null }
let calls: Array<{ method: string; url: string; body: unknown }>
let packed: unknown[]
let unpackAnswer: { status: number; body: unknown }

function backend(url: string, opts: RequestInit = {}) {
  const method = (opts.method ?? 'GET').toUpperCase()
  calls.push({ method, url, body: opts.body ? JSON.parse(String(opts.body)) : null })
  if (url.endsWith('/fulfill/mode')) return json({ mode })
  if (url.endsWith('/fulfill/queue')) return json([])
  if (url.endsWith('/pack-sessions/summary')) return json({ packedToday: 0, openSessionId: null })
  const q = new URL(url, 'http://x').searchParams.get('q')
  const hit = (n: string | null, tn: string | null) => !q || (!!n && n.replace('#', '').startsWith(q.replace('#', '')))
    || (!!tn && q.replace(/\s/g, '').endsWith(tn))
  if (url.includes('/fulfill/print-batches/today')) return json(q ? [] : [BATCH])
  if (url.includes('/fulfill/printed-not-packed')) return json([NOT_PACKED].filter(r => hit(r.orderNumber, r.trackingNumber)))
  if (url.includes('/fulfill/packed')) return json((packed as Array<{ orderNumber: string; trackingNumber: string }>)
    .filter(r => hit(r.orderNumber, r.trackingNumber)))
  if (url.endsWith('/fulfill/c1/unpack-order') && method === 'POST') {
    if (unpackAnswer.status === 200) packed = packed.filter(r => (r as { orderId: string }).orderId !== 'c1')
    return json(unpackAnswer.body, unpackAnswer.status)
  }
  return json({})
}

function role(r: 'owner' | 'manager' | 'worker') {
  setAccessToken(`h.${btoa(JSON.stringify({ role: r, exp: Math.floor(Date.now() / 1000) + 3600 }))}.s`)
}

function Where() { const l = useLocation(); return <p data-testid="where">{l.pathname + l.search}</p> }

function renderFulfill(path = '/fulfill') {
  return renderWithProviders(
    <I18nextProvider i18n={i18n}>
      <Routes>
        <Route path="/fulfill" element={<FulfillRoute />} />
        <Route path="/pickups" element={<p>pickups</p>} />
      </Routes>
      <Where />
    </I18nextProvider>,
    { initialEntries: [path] },
  )
}

const posts = () => calls.filter(c => c.method === 'POST' && c.url.endsWith('/unpack-order'))

beforeEach(async () => {
  vi.stubGlobal('localStorage', { getItem: vi.fn().mockReturnValue(null), setItem: vi.fn(), removeItem: vi.fn() })
  await i18n.changeLanguage('en')
  resetCapabilitiesCache()
  role('manager')
  calls = []
  mode = 'waybill_scan'
  packed = [CANCELLED, DELETED, ROW]
  unpackAnswer = { status: 200, body: { orderId: 'c1', orderNumber: '#3290', pieces: 2, previousStatus: 'cancelled',
    status: 'cancelled', selfPickup: false } }
  stubFetchWithShellDefaults(vi.fn(backend))
})
afterEach(async () => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  await i18n.changeLanguage('en')
})

const searches = (path: string) => calls.filter(c => c.method === 'GET' && c.url.includes(path))
  .map(c => new URL(c.url, 'http://x').searchParams.get('q'))
const box = () => screen.getByTestId('fulfill-search-input') as HTMLInputElement

describe('Fulfill search', () => {
  test('waybill mode: the box is not focused; "#3290" searches all three sections on the server and marks the one match', async () => {
    const user = userEvent.setup()
    renderFulfill()
    await screen.findAllByTestId('packed-row')
    expect(document.activeElement).not.toBe(box())

    await user.type(box(), '#3290')
    await waitFor(() => expect(searches('/fulfill/packed')).toContain('#3290'))
    expect(searches('/fulfill/printed-not-packed')).toContain('#3290')
    expect(searches('/fulfill/print-batches/today')).toContain('#3290')
    await waitFor(() => expect(screen.getAllByTestId('packed-row')).toHaveLength(1))
    const row = screen.getByTestId('packed-row')
    expect(within(row).getByTestId('packed-reason-cancelled')).toBeInTheDocument()
    expect(within(row).getByRole('button', { name: 'Unpack' })).toBeInTheDocument()
    expect(row.className).toContain('bg-trace-blue/[0.06]')
    expect(screen.queryByTestId('printed-not-packed')).toBeNull()
  })

  test('a raw label scan typed into the box finds the order by its waybill', async () => {
    const user = userEvent.setup()
    renderFulfill()
    await screen.findAllByTestId('packed-row')
    await user.type(box(), 'N-07-4412676272')
    await waitFor(() => expect(searches('/fulfill/packed')).toContain('N-07-4412676272'))
    await waitFor(() => expect(screen.getAllByTestId('packed-row')).toHaveLength(1))
    expect(screen.getByTestId('packed-row')).toHaveTextContent('#3290')
  })

  test('nothing matching says so; × clears and brings the full lists back', async () => {
    const user = userEvent.setup()
    renderFulfill()
    await screen.findAllByTestId('packed-row')
    await user.type(box(), '9999')
    expect(await screen.findByTestId('fulfill-search-empty')).toHaveTextContent("No order or waybill matches '9999'")
    expect(screen.queryByTestId('packed-orders')).toBeNull()

    await user.click(screen.getByTestId('fulfill-search-clear'))
    expect(box().value).toBe('')
    await waitFor(() => expect(screen.getAllByTestId('packed-row')).toHaveLength(3))
    expect(screen.queryByTestId('fulfill-search-empty')).toBeNull()
    expect(screen.getByTestId('printed-not-packed')).toBeInTheDocument()
  })

  test('queue mode: the Packed tab has the same box and endpoint', async () => {
    mode = 'order_queue'
    const user = userEvent.setup()
    renderFulfill()
    await screen.findByTestId('fulfill-queue')
    await user.click(screen.getByRole('button', { name: 'Packed' }))
    await screen.findAllByTestId('packed-row')
    await user.type(box(), '3172')
    await waitFor(() => expect(searches('/fulfill/packed')).toContain('3172'))
    await waitFor(() => expect(screen.getAllByTestId('packed-row')).toHaveLength(1))
    expect(within(screen.getByTestId('packed-row')).getByTestId('packed-reason-waybill_deleted')).toBeInTheDocument()
    expect(searches('/fulfill/printed-not-packed')).toEqual([])
  })
})
