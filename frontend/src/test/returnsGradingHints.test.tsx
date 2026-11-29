import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { within } from '@testing-library/react'
import { renderWithProviders, screen, waitFor } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { setAccessToken, clearAccessToken } from '../auth'
import * as apiModule from '../api'
import Returns from '../pages/Returns'
import { ReplacementCameBack } from '../pages/exchangesRefunds/RequestLifecycle'
import type { ReturnRequestDetail } from '../api'

// Defect replacement S5 (approved 2026-11-28) — Scan returns grading:
//   D1 a damaged replacement: Damaged first, the reason prefilled; Restock asks "The customer said this item is damaged.
//      Restock it anyway?" and only then posts confirm: true
//   D2 the exchange's outgoing piece: the warning; Restock asks while the replacement was delivered, not while it came
//      back with the courier; a 409 RESTOCK_CONFIRM_REQUIRED shows the confirm instead of an error
//   an ordinary row: Restock first, the request body unchanged
//   the drawer note: present only when the replacement came back

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

const json = (data: unknown, status = 200) => Promise.resolve({
  ok: status >= 200 && status < 300, status, statusText: '',
  headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : k.toLowerCase() === 'content-length' ? '10' : null) },
  json: async () => structuredClone(data),
})

type Obj = Record<string, unknown>

const row = (id: string, over: Obj = {}): Obj => ({ id: `it-${id}`, piece_id: `piece-${id}`, barcode: `P00${id}`,
  status: 'return_pending_inspection', variant_title: 'White / M', product_title: 'Linen Shirt', sku: 'LS-WM',
  disposition: 'pending', unexpected: false, damage_reason: null, via_phone: false, order_number: '#1047',
  scanned_at: '2026-11-28T11:02:00Z', ...over })

let calls: Array<{ method: string; url: string; body?: Obj }>
let items: Obj[]
let refuse: string | null

function backend(url: string, opts: RequestInit = {}) {
  const method = (opts.method ?? 'GET').toUpperCase()
  const body = opts.body ? JSON.parse(String(opts.body)) : undefined
  calls.push({ method, url, body })
  if (url.includes('/returns/awaiting-scan')) return json({ count: 0, items: [] })
  if (url.includes('/returns/sessions?')) return json({ items: [], total: 0 })
  if (url.endsWith('/returns/analytics')) return json({ totalReturns: 0, restockedCount: 0, damagedCount: 0, mismatchCount: 0,
    expectedNotScannedCount: 0, unassignedPendingCount: 0, unassignedPending: [] })
  if (url.endsWith('/returns/sessions') && method === 'POST') return json({ sessionId: 'rs-1' })
  if (url.endsWith('/returns/sessions/rs-1') && method === 'GET') return json({ id: 'rs-1', status: 'open', opened_by: 'u',
    opened_at: '2026-11-28T11:00:00Z', closed_by: null, closed_at: null, note: null, items, expectedPieces: [], parcels: [],
    lastScan: null })
  if (url.endsWith('/disposition') && refuse && !body?.confirm) {
    return json({ code: 'RESTOCK_CONFIRM_REQUIRED', message_en: 'x', message_ar: 'x', details: { reason: refuse } }, 409)
  }
  return json({})
}

beforeEach(() => {
  vi.stubGlobal('AudioContext', undefined)
  vi.mocked(apiModule.getRoleFromToken).mockReturnValue('owner')
  setAccessToken('h.' + btoa(JSON.stringify({ sub: 'u1', tenant: 't1', role: 'owner' })).replace(/=+$/, '') + '.s')
  calls = []
  refuse = null
  items = [
    row('d', { replacementDefect: { reason: 'damaged', requestReference: 'RR-7K3F9M' } }),
    row('o', { outgoingExchange: { orderNumber: 'EXC-4955', originalOrderNumber: '#1047', requestReference: 'RR-7K3F9M', confirmRequired: true, courier: 'bosta' } }),
    row('g', { outgoingExchange: { orderNumber: 'EXC-RR-2', originalOrderNumber: '#1049', requestReference: 'RR-5H2K7P', confirmRequired: true, courier: 'other' } }),
    row('w', { outgoingExchange: { orderNumber: 'EXC-RR-1', originalOrderNumber: '#1048', requestReference: 'RR-2B8D4Q', confirmRequired: false } }),
    row('p'),
  ]
  window.history.pushState({}, '', '/returns')
  stubFetchWithShellDefaults(vi.fn(backend))
})
afterEach(() => { clearAccessToken(); vi.unstubAllGlobals(); window.history.pushState({}, '', '/') })

const dispositions = (piece: string) => calls.filter(c => c.method === 'POST' && c.url.endsWith(`/items/${piece}/disposition`))

async function open() {
  const user = userEvent.setup()
  renderWithProviders(<Returns />)
  await user.click(await screen.findByTestId('open-session-button'))
  await screen.findByTestId('item-piece-d')
  return user
}

/** The Button inside a row's restock / damage wrapper. */
const btn = (r: HTMLElement, id: string) => within(r).getByTestId(id).querySelector('button') as HTMLButtonElement

const before = (a: HTMLElement, b: HTMLElement) =>
  Boolean(a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING)

describe('D1 — a damaged replacement', () => {
  test('Damaged comes first with the customer\'s report; Restock asks, then posts confirm', async () => {
    const user = await open()
    const r = screen.getByTestId('item-piece-d')
    expect(within(r).getByTestId('defect-note-piece-d')).toHaveTextContent('Replacement RR-7K3F9M — the customer said this item is damaged')
    expect(before(within(r).getByTestId('damage-piece-d'), within(r).getByTestId('restock-piece-d'))).toBe(true)

    await user.click(btn(r, 'restock-piece-d'))
    expect(within(r).getByTestId('restock-confirm-piece-d')).toHaveTextContent('The customer said this item is damaged. Restock it anyway?')
    expect(dispositions('piece-d')).toHaveLength(0)
    await user.click(within(r).getByTestId('restock-confirm-yes-piece-d'))
    await waitFor(() => expect(dispositions('piece-d')).toHaveLength(1))
    expect(dispositions('piece-d')[0].body).toEqual({ disposition: 'restock', reason: null, confirm: true })
  })

  test('Damaged opens the reason prefilled with the customer\'s report', async () => {
    const user = await open()
    const r = screen.getByTestId('item-piece-d')
    await user.click(btn(r, 'damage-piece-d'))
    expect(within(r).getByPlaceholderText(/./)).toHaveValue('Customer reported: damaged')
  })
})

describe('D2 — the exchange\'s outgoing piece', () => {
  test('delivered: the warning, and Restock asks (Cancel posts nothing)', async () => {
    const user = await open()
    const r = screen.getByTestId('item-piece-o')
    expect(within(r).getByTestId('outgoing-piece-o')).toHaveTextContent('This is the new piece sent to the customer, not the one coming back.')
    expect(within(r).getByTestId('outgoing-piece-o')).toHaveTextContent(
      "replacement for order #1047 · RR-7K3F9M. Bosta marked it delivered, but it came back — the customer didn't get it.")
    expect(screen.getByTestId('outgoing-piece-g')).toHaveTextContent(
      "replacement for order #1049 · RR-5H2K7P. The courier marked it delivered, but it came back — the customer didn't get it.")
    expect(before(within(r).getByTestId('restock-piece-o'), within(r).getByTestId('damage-piece-o'))).toBe(true)
    await user.click(btn(r, 'restock-piece-o'))
    expect(within(r).getByTestId('restock-confirm-piece-o')).toHaveTextContent('Restock it anyway?')
    await user.click(within(r).getByTestId('restock-confirm-cancel-piece-o'))
    expect(within(r).queryByTestId('restock-confirm-piece-o')).toBeNull()
    expect(dispositions('piece-o')).toHaveLength(0)
  })

  test('with the courier: the warning only — Restock posts straight away, body unchanged', async () => {
    const user = await open()
    const r = screen.getByTestId('item-piece-w')
    expect(within(r).getByTestId('outgoing-piece-w')).toHaveTextContent('It was never delivered — it came back with the courier.')
    await user.click(btn(r, 'restock-piece-w'))
    await waitFor(() => expect(dispositions('piece-w')).toHaveLength(1))
    expect(dispositions('piece-w')[0].body).toEqual({ disposition: 'restock', reason: null })
    expect(within(r).queryByTestId('restock-confirm-piece-w')).toBeNull()
  })

  test('the backend asks for the confirm (409) → the confirm, not an error', async () => {
    refuse = 'outgoing_exchange_piece'
    const user = await open()
    const r = screen.getByTestId('item-piece-p')
    await user.click(btn(r, 'restock-piece-p'))
    expect(await within(r).findByTestId('restock-confirm-piece-p'))
      .toHaveTextContent('This is the new piece sent to the customer, not the one coming back. Restock it anyway?')
    expect(screen.queryByText(/RESTOCK_CONFIRM_REQUIRED/)).toBeNull()
    await user.click(within(r).getByTestId('restock-confirm-yes-piece-p'))
    await waitFor(() => expect(dispositions('piece-p')).toHaveLength(2))
    expect(dispositions('piece-p')[1].body).toEqual({ disposition: 'restock', reason: null, confirm: true })
  })
})

describe('an ordinary row', () => {
  test('Restock first, no note, no warning, the body unchanged', async () => {
    const user = await open()
    const r = screen.getByTestId('item-piece-p')
    expect(within(r).queryByTestId('defect-note-piece-p')).toBeNull()
    expect(within(r).queryByTestId('outgoing-piece-p')).toBeNull()
    expect(before(within(r).getByTestId('restock-piece-p'), within(r).getByTestId('damage-piece-p'))).toBe(true)
    await user.click(btn(r, 'restock-piece-p'))
    await waitFor(() => expect(dispositions('piece-p')).toHaveLength(1))
    expect(dispositions('piece-p')[0].body).toEqual({ disposition: 'restock', reason: null })
  })
})

describe('the drawer note', () => {
  const detail = (over: Partial<ReturnRequestDetail>) => ({ id: 'rr-1', status: 'pickup_booked', ...over }) as ReturnRequestDetail

  test('names the piece and says the customer didn\'t get the replacement', () => {
    renderWithProviders(<ReplacementCameBack detail={detail({ replacementCameBack: [
      { pieceId: 'p1', shortCode: 'G004211', productTitle: 'Linen Shirt', variantTitle: 'White / M', at: '2026-11-28T11:02:00Z' }] })} />)
    const note = screen.getByTestId('replacement-came-back')
    expect(note).toHaveTextContent("The customer didn't get the replacement")
    expect(note).toHaveTextContent('Linen Shirt · White / M · G004211 — the new piece came back in Scan returns. Rebook the exchange or refund.')
  })

  test('absent without the event', () => {
    renderWithProviders(<ReplacementCameBack detail={detail({})} />)
    expect(screen.queryByTestId('replacement-came-back')).toBeNull()
  })
})
