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
let calls: Array<{ method: string; url: string; body: unknown }>
let packed: unknown[]
let unpackAnswer: { status: number; body: unknown }

function backend(url: string, opts: RequestInit = {}) {
  const method = (opts.method ?? 'GET').toUpperCase()
  calls.push({ method, url, body: opts.body ? JSON.parse(String(opts.body)) : null })
  if (url.endsWith('/fulfill/mode')) return json({ mode })
  if (url.endsWith('/fulfill/queue')) return json([])
  if (url.endsWith('/pack-sessions/summary')) return json({ packedToday: 0, openSessionId: null })
  if (url.endsWith('/fulfill/print-batches/today')) return json([])
  if (url.endsWith('/fulfill/printed-not-packed')) return json([])
  if (url.endsWith('/fulfill/packed')) return json(packed)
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

const rowOf = (n: string) => screen.getAllByTestId('packed-row').find(r => r.textContent?.includes(n))!

describe('cancelled / deleted-waybill rows on "Packed, not picked up"', () => {
  test('waybill mode: red badges, pickup link hidden, Unpack primary only on those rows', async () => {
    renderFulfill()
    await screen.findAllByTestId('packed-row')
    const c = rowOf('#3290'), d = rowOf('#3172'), n = rowOf('#1047')
    expect(within(c).getByTestId('packed-reason-cancelled')).toHaveTextContent('Cancelled')
    expect(within(c).getByTestId('packed-reason-hint')).toHaveTextContent("Order cancelled — don't hand it to the courier.")
    expect(within(c).queryByTestId('packed-in-pickup')).toBeNull()
    expect(within(c).queryByTestId('packed-cod')).toBeNull()
    expect(within(d).getByTestId('packed-reason-waybill_deleted')).toHaveTextContent('Waybill deleted')
    expect(within(n).queryByTestId(/packed-reason-/)).toBeNull()
    expect(within(c).getByRole('button', { name: 'Unpack' }).className).toContain('bg-trace-blue')
    expect(within(d).getByRole('button', { name: 'Unpack' }).className).toContain('bg-trace-blue')
    expect(within(n).getByRole('button', { name: 'Unpack' }).className).not.toContain('bg-trace-blue')
  })

  test('unpacking a cancelled order: cancelled wording, no reason to pick, sends order_cancelled', async () => {
    const user = userEvent.setup()
    renderFulfill()
    await screen.findAllByTestId('packed-row')
    await user.click(within(rowOf('#3290')).getByRole('button', { name: 'Unpack' }))
    const dialog = screen.getByTestId('unpack-dialog')
    expect(within(dialog).getByTestId('unpack-cancelled-body'))
      .toHaveTextContent('Order #3290 was cancelled. All 2 packed pieces go back to stock and the order stays cancelled')
    expect(within(dialog).queryByLabelText('Customer edited the order')).toBeNull()
    expect(within(dialog).queryByText(/goes back to Pick & Pack/)).toBeNull()
    await user.click(within(dialog).getByRole('button', { name: 'Unpack order' }))
    await waitFor(() => expect(posts()).toHaveLength(1))
    expect(posts()[0].body).toEqual({ reason: 'order_cancelled' })
    expect(await screen.findByText('Order #3290 unpacked — its pieces are back in stock.')).toBeInTheDocument()
  })

  test('queue mode: the Packed tab shows the same row', async () => {
    mode = 'order_queue'
    const user = userEvent.setup()
    renderFulfill()
    await screen.findByTestId('fulfill-queue')
    await user.click(screen.getByRole('button', { name: 'Packed' }))
    await screen.findAllByTestId('packed-row')
    expect(within(rowOf('#3290')).getByTestId('packed-reason-cancelled')).toBeInTheDocument()
    expect(within(rowOf('#3172')).getByTestId('packed-reason-waybill_deleted')).toBeInTheDocument()
  })
})
