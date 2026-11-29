import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { within } from '@testing-library/react'
import { Routes, Route, useLocation } from 'react-router-dom'
import { renderWithProviders, screen, waitFor } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { setAccessToken, clearAccessToken } from '../auth'
import * as apiModule from '../api'
import Returns from '../pages/Returns'
import ExceptionsPage from '../pages/Exceptions'

// Link from a closed session (2026-11-28): a manager links a label marked "Not the real piece" in a CLOSED session to
// the untracked unit it is (the summary row's "This is that item"), and the unit's Return To Receive alert offers
// "Already in stock as a scanned label →" to that row.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner'), request: vi.fn(actual.request) }
})
const actualApi = await vi.importActual<typeof import('../api')>('../api')

const json = (data: unknown, status = 200) => Promise.resolve({
  ok: status >= 200 && status < 300, status, statusText: '',
  headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : k.toLowerCase() === 'content-length' ? '10' : null) },
  json: async () => structuredClone(data),
})

type Obj = Record<string, unknown>

const PIECE = '01M72B0GCPC38X47X03A4WEXXP'
const candidate: Obj = { shipmentId: 'sh-1', awb: '5605067774', orderItemId: 'line-1', unitNo: 1, units: 1,
  orderNumber: 'BRK-47010-EG', productTitle: 'Eagle Tee', variantTitle: 'L / Black', sku: 'ET-L', intakeId: 'in-1',
  condition: 'sellable' }
const mismatchItem = (over: Obj = {}): Obj => ({ id: 'it-45', piece_id: PIECE, barcode: 'PC-' + PIECE, status: 'available',
  variant_title: 'L / Black', product_title: 'Eagle Tee', sku: 'ET-L', disposition: 'mismatch', unexpected: true,
  damage_reason: null, via_phone: false, order_number: null, scanned_at: '2026-11-10T11:02:00Z',
  linkCandidates: [candidate], ...over })

let items: Obj[]
let calls: Array<{ method: string; url: string; body?: Obj }>

function backend(url: string, opts: RequestInit = {}) {
  const method = (opts.method ?? 'GET').toUpperCase()
  calls.push({ method, url, body: opts.body ? JSON.parse(String(opts.body)) : undefined })
  if (url.endsWith('/returns/sessions/rs-308') && method === 'GET') return json({ id: 'rs-308', status: 'closed',
    opened_by: 'u', opened_at: '2026-11-10T11:00:00Z', closed_by: 'u', closed_at: '2026-11-10T13:17:54Z', note: null,
    items, expectedPieces: [], parcels: [], otherItems: items, lastScan: null })
  return json({})
}

beforeEach(() => {
  vi.stubGlobal('AudioContext', undefined)
  vi.mocked(apiModule.getRoleFromToken).mockReturnValue('owner')
  vi.mocked(apiModule.request).mockImplementation(actualApi.request)
  setAccessToken('h.' + btoa(JSON.stringify({ sub: 'u1', tenant: 't1', role: 'owner' })).replace(/=+$/, '') + '.s')
  calls = []
  items = [mismatchItem()]
  window.history.pushState({}, '', `/returns?session=rs-308&piece=${PIECE}`)
  stubFetchWithShellDefaults(vi.fn(backend))
})
afterEach(() => { clearAccessToken(); vi.unstubAllGlobals(); window.history.pushState({}, '', '/') })

const posts = (suffix: string) => calls.filter(c => c.method === 'POST' && c.url.endsWith(suffix))

describe('a mismatch row of a closed session', () => {
  test('a manager sees why and "This is that item"; it posts link-unit for that session (the unit is marked → no condition)', async () => {
    const user = userEvent.setup()
    renderWithProviders(<Returns />)
    const row = await screen.findByTestId(`item-${PIECE}`)
    expect(row).toHaveTextContent('Mismatch')
    expect(within(row).getByTestId(`mismatch-relink-hint-${PIECE}`))
      .toHaveTextContent('Marked not the real piece — but this label may be an untracked item that came back on a parcel of this session.')
    expect(within(row).getByTestId(`link-${PIECE}`)).toHaveTextContent('order BRK-47010-EG')
    await user.click(within(row).getByTestId('link-unit'))
    await waitFor(() => expect(posts(`/returns/sessions/rs-308/items/${PIECE}/link-unit`)).toHaveLength(1))
    expect(posts(`/returns/sessions/rs-308/items/${PIECE}/link-unit`)[0].body)
      .toEqual({ shipmentId: 'sh-1', orderItemId: 'line-1', unitNo: 1, condition: null })
  })

  test('a worker sees the mismatch row only — no link action', async () => {
    vi.mocked(apiModule.getRoleFromToken).mockReturnValue('worker')
    renderWithProviders(<Returns />)
    const row = await screen.findByTestId(`item-${PIECE}`)
    expect(within(row).queryByTestId('link-unit')).toBeNull()
    expect(within(row).queryByTestId(`mismatch-relink-hint-${PIECE}`)).toBeNull()
  })

  test('a mismatch row without candidates is the plain read-only row', async () => {
    items = [mismatchItem({ linkCandidates: undefined })]
    renderWithProviders(<Returns />)
    const row = await screen.findByTestId(`item-${PIECE}`)
    expect(within(row).queryByTestId('link-unit')).toBeNull()
    expect(within(row).queryByTestId(`mismatch-relink-hint-${PIECE}`)).toBeNull()
    expect(row).toHaveTextContent('Mismatch')
  })
})

describe('the unit\'s Return To Receive alert', () => {
  function Where() { const l = useLocation(); return <div data-testid="where">{l.pathname + l.search}</div> }
  const rtr = (over: Obj = {}): Obj => ({ type: 'return_to_receive', severity: 'MEDIUM', subject_type: 'untracked_unit',
    subject_key: 'unit:in-1', order_id: 'o1', order_number: 'BRK-47010-EG', tracking_number: '5605067774', ageSeconds: 60,
    descriptionEn: 'Return 5605067774 for order BRK-47010-EG: Eagle Tee / L / Black came back sellable',
    descriptionAr: 'المرتجع', suggestedAction: 'add_in_receiving', actionUrl: '/receiving',
    returnSource: 'untracked_unit:in-1', unit_intake_id: 'in-1', ...over })

  function renderAlerts() {
    return renderWithProviders(
      <Routes>
        <Route path="/exceptions" element={<ExceptionsPage />} />
        <Route path="/returns" element={<Where />} />
      </Routes>,
      { initialEntries: ['/exceptions'] },
    )
  }

  test('"Already in stock as a scanned label →" opens the closed session at that row', async () => {
    vi.mocked(apiModule.request).mockResolvedValue({ total: 1, page: 0, size: 50,
      items: [rtr({ labelUrl: `/returns?session=rs-308&piece=${PIECE}` })] })
    const user = userEvent.setup()
    renderAlerts()
    const btn = await screen.findByTestId('exc-label-unit:in-1')
    expect(btn).toHaveTextContent('Already in stock as a scanned label →')
    // the label is the primary (blue) action, listed before Go →, which steps back to secondary
    const go = screen.getByRole('button', { name: 'Go →' })
    expect(btn.className).toContain('bg-trace-blue')
    expect(go.className).not.toContain('bg-trace-blue')
    expect(btn.compareDocumentPosition(go) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
    expect(screen.getByTestId('exc-label-note-unit:in-1'))
      .toHaveTextContent('Traced found a scanned label that may be this item — check it before receiving it again.')
    await user.click(btn)
    expect(await screen.findByTestId('where')).toHaveTextContent(`/returns?session=rs-308&piece=${PIECE}`)
  })

  test('no label found → no such button (the alert is as before)', async () => {
    vi.mocked(apiModule.request).mockResolvedValue({ total: 1, page: 0, size: 50, items: [rtr()] })
    renderAlerts()
    await screen.findByText(/came back sellable/)
    expect(screen.queryByTestId('exc-label-unit:in-1')).toBeNull()
    expect(screen.queryByTestId('exc-label-note-unit:in-1')).toBeNull()
    expect(screen.getByRole('button', { name: 'Go →' }).className).toContain('bg-trace-blue')
  })
})
