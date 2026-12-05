import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import { fireEvent, render, screen, within } from '@testing-library/react'
import AdminApp from '../../admin/AdminApp'

// Super admin A3c — Stock sync: the per-merchant list (state, counts, held, drift), the state filter, the drill-down
// (failing SKUs, batch pushes, locations, drift rows) and "drift not available".

type Reply = { status: number; body?: unknown }
const calls: string[] = []
function stub(routes: Record<string, () => Reply>) {
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const method = init?.method ?? 'GET'
    const path = url.replace(/^\/admin-api/, '').split('?')[0]
    calls.push(`${method} ${path}`)
    const r = routes[`${method} ${path}`]?.() ?? { status: 404 }
    return new Response(r.body === undefined ? '' : JSON.stringify(r.body), { status: r.status })
  }))
}

const A = 'a1a1a1a1-0000-4000-8000-0000000000a1'
const B = 'b2b2b2b2-0000-4000-8000-0000000000b2'
const C = 'c3c3c3c3-0000-4000-8000-0000000000c3'
const now = new Date().toISOString()
const LIST = { asOf: now, merchants: [
  { tenantId: A, name: 'Nile Threads', level: 'red', syncEnabled: true, storeStatus: 'connected', hold: null, failing: 3, ambiguous: 2,
    gaveUp: 0, waiting: 1, oldestFailingAt: now, mainLinked: true, locationProblems: 0,
    lastError: { source: 'transfer', at: now, errorClass: 'failed_ambiguous', message: 'connection reset' },
    drift: { at: now, mode: 'report_only', variantsChecked: 4, differences: 3, confirmed: 2, stale: false } },
  { tenantId: B, name: 'Held Co', level: 'red', syncEnabled: true, storeStatus: 'needs_reauth', hold: 'NEEDS_REAUTH', failing: 0,
    ambiguous: 0, gaveUp: 0, waiting: 4, mainLinked: true, locationProblems: 0, drift: null },
  { tenantId: 'd4d4d4d4-0000-4000-8000-0000000000d4', name: 'Old Sweep Co', level: 'green', syncEnabled: true,
    storeStatus: 'connected', hold: null, failing: 0, ambiguous: 0, gaveUp: 0, waiting: 0, mainLinked: true,
    locationProblems: 0, drift: { at: '2026-11-01T08:30:00Z', mode: 'write', variantsChecked: 9, differences: 0, confirmed: 0, stale: true } },
  { tenantId: C, name: 'Quiet Co', level: 'off', syncEnabled: false, storeStatus: null, failing: 0, ambiguous: 0, gaveUp: 0,
    waiting: 0, mainLinked: false, locationProblems: 0, drift: null },
] }
const bucket = (count: number) => ({ count, oldestAt: count ? now : null })
const DETAIL = {
  tenantId: A, name: 'Nile Threads', level: 'red',
  summary: { storeConnected: true, storeStatus: 'connected', syncEnabled: true, hold: null, setup: null,
    adjustments: { failed: bucket(1), ambiguous: bucket(1), waiting: bucket(1), gaveUp: bucket(0) },
    batches: {}, lastError: LIST.merchants[0].lastError, mainLinked: true, locationProblems: 0,
    drift: LIST.merchants[0].drift },
  failingSkus: [{ variantId: 'v1', sku: 'SKU-B', variant: 'M', product: 'Linen shirt', count: 1, ambiguous: 1, oldestAt: now,
    sources: ['receiving_session'], lastError: 'timeout' }],
  failingBatches: [{ kind: 'transfer', id: 'b1', status: 'failed_ambiguous', createdAt: now, attempts: 1, error: 'connection reset' }],
  locations: [{ id: 'l1', name: 'Main', isMain: true, linked: true, syncStatus: 'linked', shopifyState: 'active', mode: 'remove', problem: null },
    { id: 'l2', name: 'Pop-up', isMain: false, linked: true, syncStatus: 'linked', shopifyState: 'inactive', mode: 'leave',
      problem: 'shopify_location_inactive' }],
  driftRows: [{ variantId: 'v2', sku: 'SKU-A', variant: 'S', product: 'Linen shirt', status: 'confirmed', traced: 10,
    shopifyOnHand: 7, shopifyAvailable: 7, delta: -3 }],
}

beforeEach(() => { calls.length = 0; window.history.replaceState(null, '', '/stock-sync') })
afterEach(() => vi.unstubAllGlobals())

const session = () => ({ status: 200, body: { email: 'a@founders.test', stage: 'full', steppedUp: false } })

describe('Stock sync', () => {
  test('list, filter, drill-down', async () => {
    stub({ 'GET /auth/session': session, 'GET /stock': () => ({ status: 200, body: LIST }),
      [`GET /stock/${A}`]: () => ({ status: 200, body: DETAIL }) })
    render(<AdminApp />)
    const table = await screen.findByRole('table', { name: 'Stock sync by merchant' })
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Stock sync')
    const rows = within(table).getAllByRole('row')
    expect(rows[1]).toHaveTextContent('Nile Threads')
    expect(rows[1]).toHaveTextContent('Drift as of')
    expect(rows[1]).toHaveTextContent('2 SKU(s) differ')
    expect(within(rows[1]).queryByText('stale')).toBeNull()
    expect(rows[1]).toHaveTextContent('transfer: connection reset')
    expect(rows[2]).toHaveTextContent('Held — store needs a reconnect')
    expect(rows[3]).toHaveTextContent('Old Sweep Co')
    expect(rows[3]).toHaveTextContent(`Drift as of ${new Date('2026-11-01T08:30:00Z').toLocaleString(undefined, { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })}`)
    expect(within(rows[3]).getByText('stale')).toHaveClass('adm-chip-warn')
    expect(rows[4]).toHaveTextContent('Sync off')
    expect(rows[4]).toHaveTextContent('No connected store')

    fireEvent.click(screen.getByRole('button', { name: /Sync off/ }))
    expect(within(table).getAllByRole('row')).toHaveLength(2)
    fireEvent.click(screen.getByRole('button', { name: /Sync off/ }))

    fireEvent.click(screen.getByRole('button', { name: 'Nile Threads' }))
    const skus = await screen.findByRole('region', { name: 'Failing SKUs' })
    expect(skus).toHaveTextContent('SKU-B')
    expect(skus).toHaveTextContent('timeout')
    expect(screen.getByRole('region', { name: 'Failing batch pushes' })).toHaveTextContent('failed_ambiguous')
    expect(screen.getByRole('region', { name: 'Locations' })).toHaveTextContent('Linked Shopify location is deactivated')
    const drift = screen.getByRole('region', { name: 'Drift' })
    expect(drift).toHaveTextContent('SKU-A')
    expect(drift).toHaveTextContent('-3')
    expect(calls.filter((c) => c.startsWith('POST') || c.startsWith('PUT'))).toEqual([])
    expect(screen.queryByRole('button', { name: /retry/i })).toBeNull()
  })

  test('drift not available', async () => {
    stub({ 'GET /auth/session': session, 'GET /stock': () => ({ status: 200, body: LIST }),
      [`GET /stock/${B}`]: () => ({ status: 200, body: { ...DETAIL, tenantId: B, name: 'Held Co',
        summary: { ...DETAIL.summary, hold: 'NEEDS_REAUTH', drift: null }, driftRows: [], failingSkus: [], failingBatches: [] } }) })
    render(<AdminApp />)
    fireEvent.click(await screen.findByRole('button', { name: 'Held Co' }))
    expect(await screen.findByText(/Drift not available/)).toBeInTheDocument()
    expect(screen.getByText('Held — store needs a reconnect')).toBeInTheDocument()
  })
})
