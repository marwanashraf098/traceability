import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, waitFor } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { setAccessToken, clearAccessToken } from '../auth'
import PickupSessions from '../pages/PickupSessions'
import Fulfill from '../pages/Fulfill'
import en from '../locales/en.json'
import ar from '../locales/ar.json'

/**
 * Repack needed S2 (ClickUp 123ru7v2cc2) — an order edited in Shopify after packing is never handed over:
 * the pickup scan says so (tablet; the phone shows the same pickups.scanOutcome line), a close that left it out
 * names the reason, and the self-pickup counter shows the server's refusal instead of "Collected".
 */

const json = (data: unknown, status = 200) => Promise.resolve({
  ok: status < 400, status, statusText: 'OK',
  headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
  json: async () => structuredClone(data), text: async () => JSON.stringify(data),
})

const LINE = "Order changed in Shopify — unpack and repack, don't hand over."

describe('Pickup session — repack needed', () => {
  const LIVE = { shipmentId: 'sh-1', trackingNumber: '6979330901', orderNumber: '#4201', codAmount: 450,
    scannedAt: '2026-12-01T08:01:00Z', scannedByName: 'Mona' }
  const EDITED = { shipmentId: 'sh-2', trackingNumber: '6979330902', orderNumber: 'BRK-47705-EG', codAmount: 300,
    scannedAt: '2026-12-01T08:02:00Z', scannedByName: 'Mona' }
  const base = { id: 'pk-1', scheduledDate: '2026-12-01', scheduledTimeSlot: '10:00 - 13:00', openedByName: 'Mona',
    createdAt: '2026-12-01T08:00:00Z', notes: null }
  let session: Record<string, unknown>

  function backend(url: string, opts: RequestInit = {}) {
    const method = (opts.method ?? 'GET').toUpperCase()
    if (url.endsWith('/pickup-sessions') && method === 'GET') return json([{ ...base, sessionStatus: session.sessionStatus, scannedCount: 2 }])
    if (url.endsWith('/pickup-sessions/pk-1') && method === 'GET') return json(session)
    if (url.endsWith('/pickup-sessions/pk-1/scans') && method === 'POST') return json({ outcome: 'REPACK_NEEDED', entry: null })
    if (url.endsWith('/pickup-sessions/pk-1/close') && method === 'POST') {
      session = { ...session, sessionStatus: 'closed', closedByName: 'Mona', closedAt: '2026-12-01T09:00:00Z', scans: [LIVE] }
      return json({ shipmentsClosed: 1, pieceExceptions: [], leftOut: [
        { shipmentId: 'sh-2', trackingNumber: '6979330902', orderNumber: 'BRK-47705-EG', reason: 'repack_needed' }] })
    }
    return json({})
  }

  async function openSession() {
    const user = userEvent.setup()
    renderWithProviders(<PickupSessions />)
    await waitFor(() => expect(document.querySelector('tr.tbl-row')).toBeTruthy())
    await user.click(document.querySelector<HTMLElement>('tr.tbl-row')!)
    return user
  }

  beforeEach(() => {
    clearAccessToken()
    setAccessToken(`h.${btoa(JSON.stringify({ role: 'worker' }))}.s`)
    session = { ...base, sessionStatus: 'open', scannedCount: 2, closedByName: null, closedAt: null, scans: [LIVE, EDITED] }
    stubFetchWithShellDefaults(vi.fn(backend))
  })
  afterEach(() => { vi.unstubAllGlobals(); clearAccessToken() })

  test('scanning a repack-needed parcel says: unpack and repack, don\'t hand over (red)', async () => {
    const user = await openSession()
    const input = await waitFor(() => {
      const el = document.querySelector<HTMLInputElement>('input')
      expect(el).toBeTruthy()
      return el!
    })
    await user.type(input, '6979330902{Enter}')
    const banner = await screen.findByTestId('pickup-scan-feedback')
    expect(banner.textContent).toContain(LINE)
    expect(banner.className).toContain('text-danger')
  })

  test('a close that left a repack-needed parcel out names the reason', async () => {
    const user = await openSession()
    await user.click(await screen.findByRole('button', { name: /close session/i }))
    await user.click(await screen.findByRole('button', { name: /confirm handover/i }))
    const box = await screen.findByTestId('pickup-left-out')
    expect(box.textContent).toContain('6979330902')
    expect(box.textContent).toContain("Order changed in Shopify — unpack and repack, don't hand over")
  })

  test('EN + AR copy for the tablet, the phone (same scanOutcome key) and the left-out line', () => {
    expect(en.pickups.scanOutcome.REPACK_NEEDED).toBe(LINE)
    expect(ar.pickups.scanOutcome.REPACK_NEEDED).toBe('تغيّر الطلب في Shopify — فُكّه وأعد تغليفه، ولا تسلّمه.')
    expect(ar.pickups.leftOut.repackNeeded).toContain('Shopify')
    expect(ar.fulfill.repackNeededHandover).toContain('Shopify')
  })
})

describe('Self-pickup counter — repack needed', () => {
  const queueOrder = { id: 'order-1', number: '#101', customer_name: 'Alice', status: 'self_pickup_pending',
    payment_method: null, cod_amount: null, total_units: 1, scanned_units: 1, locked_by: null, locked_at: null,
    is_self_pickup: true, is_exchange: false }
  let handoverCalls = 0

  beforeEach(() => {
    vi.stubGlobal('localStorage', { getItem: vi.fn().mockReturnValue(null), setItem: vi.fn(), removeItem: vi.fn() })
    handoverCalls = 0
    stubFetchWithShellDefaults(vi.fn((url: string) => {
      if (url.endsWith('/fulfill/queue')) return json([queueOrder])
      if (url.includes('awaiting-waybill-count')) return json({ count: 0 })
      if (url.endsWith('/fulfill/order-1/handover')) {
        handoverCalls++
        return json({ code: 'REPACK_NEEDED', message_en: LINE,
          message_ar: 'تغيّر الطلب في Shopify — فُكّه وأعد تغليفه، ولا تسلّمه.', details: [] }, 409)
      }
      return json({})
    }))
  })
  afterEach(() => { vi.unstubAllGlobals() })

  test('the refusal is shown as-is, the hand-over is not reported done, Confirm is disabled', async () => {
    const user = userEvent.setup()
    renderWithProviders(<Fulfill />)
    await user.click(await screen.findByText('#101'))
    await user.click(await screen.findByRole('button', { name: 'Confirm Handover' }))
    const alert = await screen.findByTestId('handover-repack-needed')
    expect(alert.textContent).toBe(LINE)
    expect(screen.queryByText(/Collected/)).toBeNull()
    expect(screen.getByRole('button', { name: 'Confirm Handover' })).toBeDisabled()
    expect(handoverCalls).toBe(1)
  })
})

// ClickUp 123ru7v3tce: any failed hand-over shows the error and never "Collected"; Confirm stays to try again.
describe('Self-pickup counter — the hand-over must succeed before "Collected"', () => {
  const queueOrder = { id: 'order-1', number: '#101', customer_name: 'Alice', status: 'self_pickup_pending',
    payment_method: null, cod_amount: null, total_units: 1, scanned_units: 1, locked_by: null, locked_at: null,
    is_self_pickup: true, is_exchange: false }
  let reply: () => Promise<unknown>
  let handoverCalls = 0

  beforeEach(() => {
    vi.stubGlobal('localStorage', { getItem: vi.fn().mockReturnValue(null), setItem: vi.fn(), removeItem: vi.fn() })
    handoverCalls = 0
    stubFetchWithShellDefaults(vi.fn((url: string) => {
      if (url.endsWith('/fulfill/queue')) return json([queueOrder])
      if (url.includes('awaiting-waybill-count')) return json({ count: 0 })
      if (url.endsWith('/fulfill/order-1/handover')) { handoverCalls++; return reply() }
      return json({})
    }))
  })
  afterEach(() => { vi.unstubAllGlobals() })

  async function confirmHandover() {
    const user = userEvent.setup()
    renderWithProviders(<Fulfill />)
    await user.click(await screen.findByText('#101'))
    await user.click(await screen.findByRole('button', { name: 'Confirm Handover' }))
    return user
  }

  test('a success shows Collected', async () => {
    reply = () => json({ deliveredPieces: 1 })
    await confirmHandover()
    expect(await screen.findByText(/Collected — 1 piece/)).toBeTruthy()
    expect(screen.queryByTestId('handover-failed')).toBeNull()
  })

  test('a server error shows the error, no Collected, and Confirm can try again', async () => {
    reply = () => json(null, 500)
    const user = await confirmHandover()
    const alert = await screen.findByTestId('handover-failed')
    expect(alert.textContent).toBe(en.fulfill.handoverFailed)
    expect(screen.queryByText(/Collected/)).toBeNull()
    const confirm = screen.getByRole('button', { name: 'Confirm Handover' })
    expect(confirm).not.toBeDisabled()
    reply = () => json({ deliveredPieces: 1 })
    await user.click(confirm)
    expect(await screen.findByText(/Collected — 1 piece/)).toBeTruthy()
    expect(handoverCalls).toBe(2)
  })

  test("a 4xx refusal shows the server's message, no Collected", async () => {
    reply = () => json({ code: 'NOT_SELF_PICKUP', message: 'This order is not waiting for pickup.' }, 409)
    await confirmHandover()
    expect((await screen.findByTestId('handover-failed')).textContent).toBe('This order is not waiting for pickup.')
    expect(screen.queryByText(/Collected/)).toBeNull()
  })

  test('a network error shows the error, no Collected', async () => {
    reply = () => Promise.reject(new TypeError('Failed to fetch'))
    await confirmHandover()
    expect((await screen.findByTestId('handover-failed')).textContent).toBe(en.fulfill.handoverNetworkError)
    expect(screen.queryByText(/Collected/)).toBeNull()
    expect(screen.getByRole('button', { name: 'Confirm Handover' })).not.toBeDisabled()
  })

  test('a network error, then a retry (the server already handed it over: same 200), shows Collected', async () => {
    reply = () => Promise.reject(new TypeError('Failed to fetch'))
    const user = await confirmHandover()
    expect((await screen.findByTestId('handover-failed')).textContent).toBe(en.fulfill.handoverNetworkError)
    expect(screen.queryByText(/Collected/)).toBeNull()
    reply = () => json({ deliveredPieces: 2, orderStatus: 'delivered' })
    await user.click(screen.getByRole('button', { name: 'Confirm Handover' }))
    expect(await screen.findByText(/Collected — 2 piece/)).toBeTruthy()
    expect(screen.queryByTestId('handover-failed')).toBeNull()
    expect(handoverCalls).toBe(2)
  })

  test('a 2xx that is not 200 is not Collected', async () => {
    reply = () => json({ deliveredPieces: 1 }, 202)
    await confirmHandover()
    expect(await screen.findByTestId('handover-failed')).toBeTruthy()
    expect(screen.queryByText(/Collected/)).toBeNull()
  })

  test('the Arabic copy exists', () => {
    expect(ar.fulfill.handoverFailed).toBeTruthy()
    expect(ar.fulfill.handoverNetworkError).toBeTruthy()
  })
})
