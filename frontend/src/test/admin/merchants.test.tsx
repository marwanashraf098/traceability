import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import AdminApp from '../../admin/AdminApp'

// Super admin A3a — Merchants: rows + status tiles (click filters), name filter, sort, hint badges, inline flags edit
// (PUT with the CSRF header, list reloaded), the signups tab (masked owner + reveal through /reveal), demo leads
// (reveal through the demo-lead endpoint), a row the server couldn't read says "unavailable"; record pages are titled
// by the record (not "Search"); the merchant 360 shows and edits the founder flags.

type Reply = { status: number; body?: unknown }

function stub(routes: Record<string, (url: string, init?: RequestInit) => Reply | Promise<Reply>>) {
  const calls: { method: string; url: string; init?: RequestInit }[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const method = init?.method ?? 'GET'
    const path = url.replace(/^\/admin-api/, '').split('?')[0]
    calls.push({ method, url, init })
    const key = Object.keys(routes).find((k) => {
      const [m, p] = k.split(' ')
      return m === method && (p.endsWith('*') ? path.startsWith(p.slice(0, -1)) : p === path)
    })
    const r = key ? await routes[key](url, init) : { status: 404 }
    return new Response(r.body === undefined ? '' : JSON.stringify(r.body), { status: r.status })
  }))
  return calls
}

const SESSION = { 'GET /auth/session': () => ({ status: 200, body: { email: 'a@founders.test', stage: 'full', steppedUp: false } }) }
const A = 'a1a1a1a1-0000-4000-8000-0000000000a1'
const B = 'b2b2b2b2-0000-4000-8000-0000000000b2'
const C = 'c3c3c3c3-0000-4000-8000-0000000000c3'
const NOFLAGS = { isTest: false, ignoreInHealth: false }
const STATUSES = [
  { key: 'test', label: 'Test / demo' }, { key: 'shopify_disconnected', label: 'Shopify disconnected' },
  { key: 'active', label: 'Active' }, { key: 'went_quiet', label: 'Went quiet' }, { key: 'receiving', label: 'Receiving stock' },
  { key: 'integrated_only', label: 'Integrated only' }, { key: 'signed_up_only', label: 'Signed up only' },
]

function list(over: { flagsA?: object; statusA?: string } = {}) {
  return {
    asOf: '2026-12-05T10:00:00Z', statuses: STATUSES,
    rows: [
      { tenantId: A, name: 'Nile Threads', createdAt: '2026-10-01T00:00:00Z', flags: over.flagsA ?? NOFLAGS,
        status: over.statusA ?? 'active', statusLabel: over.statusA === 'test' ? 'Test / demo' : 'Active',
        couriers: ['bosta'], shopify: { state: 'connected' }, pieces: 1200, barcodedPct: 92, shippedLast30Days: 40,
        packedInTracedPct: 88, openPortalRequests: 3, lastActivityAt: new Date(Date.now() - 2 * 3600_000).toISOString(),
        hints: [{ kind: 'duplicate', match: 'owner_email', otherTenantId: B, label: 'Same owner email as Razed' }] },
      { tenantId: B, name: 'Razed', createdAt: '2026-11-20T00:00:00Z', flags: NOFLAGS, status: 'shopify_disconnected',
        statusLabel: 'Shopify disconnected', couriers: [], pieces: 0, shippedLast30Days: 0, openPortalRequests: 0,
        shopify: { state: 'disconnected', disconnectedAt: '2026-11-30T00:00:00Z', disconnectReason: 'app_uninstalled' },
        hints: [{ kind: 'duplicate', match: 'owner_email', otherTenantId: A, label: 'Same owner email as Nile Threads' }] },
      { tenantId: C, name: 'Broken Co', createdAt: '2026-11-01T00:00:00Z', flags: NOFLAGS, unavailable: true, hints: [] },
    ],
  }
}

beforeEach(() => window.history.replaceState(null, '', '/merchants'))
afterEach(() => vi.unstubAllGlobals())

describe('Merchants', () => {
  test('rows, tiles filter, name filter, hints, unavailable row', async () => {
    stub({ ...SESSION, 'GET /merchants': () => ({ status: 200, body: list() }) })
    render(<AdminApp />)
    expect(await screen.findByRole('link', { name: 'Nile Threads' })).toBeInTheDocument()
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Merchants')
    expect(screen.getByText('Same owner email as Razed')).toBeInTheDocument()
    expect(screen.getByText('88%')).toBeInTheDocument()
    expect(screen.getByText(/Disconnected · since .* · app uninstalled/)).toBeInTheDocument()
    const broken = screen.getByRole('link', { name: 'Broken Co' }).closest('tr')!
    expect(within(broken).getByText('unavailable')).toBeInTheDocument()

    const tiles = screen.getByRole('group', { name: 'Filter by status' })
    await userEvent.click(within(tiles).getByRole('button', { name: /Shopify disconnected/ }))
    expect(screen.queryByRole('link', { name: 'Nile Threads' })).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Razed' })).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Show every status' }))
    await userEvent.type(screen.getByLabelText('Filter merchants by name'), 'nile')
    expect(screen.getByRole('link', { name: 'Nile Threads' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Razed' })).not.toBeInTheDocument()
  })

  test('sorting by name', async () => {
    stub({ ...SESSION, 'GET /merchants': () => ({ status: 200, body: list() }) })
    render(<AdminApp />)
    await screen.findByRole('link', { name: 'Nile Threads' })
    await userEvent.click(screen.getByRole('button', { name: /^Merchant/ }))
    const names = screen.getAllByRole('link').map((a) => a.textContent).filter((t) => ['Nile Threads', 'Razed', 'Broken Co'].includes(t ?? ''))
    expect(names).toEqual(['Broken Co', 'Nile Threads', 'Razed'])
  })

  test('flags edit: PUT with the CSRF header, the list reloads', async () => {
    let loads = 0
    const calls = stub({
      ...SESSION,
      'GET /merchants': () => { loads++; return { status: 200, body: loads > 1 ? list({ flagsA: { isTest: true, ignoreInHealth: true, note: 'brother' }, statusA: 'test' }) : list() } },
      'PUT /merchants/*': () => ({ status: 200, body: { isTest: true, ignoreInHealth: true, note: 'brother' } }),
    })
    render(<AdminApp />)
    await screen.findByRole('link', { name: 'Nile Threads' })
    await userEvent.click(screen.getByRole('button', { name: 'Edit flags for Nile Threads' }))
    await userEvent.click(screen.getByLabelText('Test / demo account'))
    await userEvent.click(screen.getByLabelText('Ignore in health checks'))
    await userEvent.type(screen.getByLabelText('Note'), 'brother')
    await userEvent.click(screen.getByRole('button', { name: 'Save flags' }))
    const put = calls.find((c) => c.method === 'PUT')!
    expect(put.url).toBe(`/admin-api/merchants/${A}/flags`)
    expect(new Headers(put.init?.headers).get('X-Admin-CSRF')).toBe('1')
    expect(JSON.parse(put.init?.body as string)).toEqual({ isTest: true, ignoreInHealth: true, note: 'brother' })
    expect(await screen.findByText('Ignored in health')).toBeInTheDocument()
    expect(loads).toBe(2)
  })

  test('signups tab: masked owner + reveal through /reveal (user)', async () => {
    const calls = stub({
      ...SESSION,
      'GET /merchants': () => ({ status: 200, body: list() }),
      'GET /merchants/signups': () => ({ status: 200, body: { asOf: 'x', rows: [
        { tenantId: B, name: 'Razed', createdAt: new Date().toISOString(), status: 'signed_up_only', statusLabel: 'Signed up only',
          ownerUserId: 'u-1', ownerEmail: 'f•••@e•••.com', ownerPhone: '+20 10• ••• ••99', hints: [] }] } }),
      'POST /reveal': () => ({ status: 200, body: { value: 'founder@example.com' } }),
    })
    render(<AdminApp />)
    await screen.findByRole('link', { name: 'Nile Threads' })
    await userEvent.click(screen.getByRole('tab', { name: /New signups/ }))
    expect(await screen.findByText('f•••@e•••.com · +20 10• ••• ••99')).toBeInTheDocument()
    expect(screen.getByRole('tab', { name: 'New signups · 1 this week' })).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Reveal email' }))
    expect(await screen.findByText('founder@example.com')).toBeInTheDocument()
    const rev = calls.find((c) => c.method === 'POST' && c.url.endsWith('/reveal'))!
    expect(JSON.parse(rev.init?.body as string)).toMatchObject({ tenantId: B, entityType: 'user', entityId: 'u-1', field: 'email' })
  })

  test('demo leads tab: masked, reveal through the demo-lead endpoint', async () => {
    const calls = stub({
      ...SESSION,
      'GET /merchants': () => ({ status: 200, body: list() }),
      'GET /merchants/demo-leads': () => ({ status: 200, body: { limit: 500, rows: [
        { id: 'l-1', name: 'Le••• P•••', email: 'l•••@e•••.com', source: 'landing_demo', consented: true, createdAt: new Date().toISOString() }] } }),
      'POST /merchants/demo-leads/*': () => ({ status: 200, body: { value: 'lead@example.com' } }),
    })
    render(<AdminApp />)
    await screen.findByRole('link', { name: 'Nile Threads' })
    await userEvent.click(screen.getByRole('tab', { name: /Demo leads/ }))
    expect(await screen.findByText('l•••@e•••.com')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Reveal email' }))
    expect(await screen.findByText('lead@example.com')).toBeInTheDocument()
    expect(calls.some((c) => c.method === 'POST' && c.url === '/admin-api/merchants/demo-leads/l-1/reveal')).toBe(true)
  })
})

describe('record pages', () => {
  test('the page title names the record, and the merchant 360 edits the founder flags', async () => {
    window.history.replaceState(null, '', `/record/merchant/${A}/${A}`)
    const calls = stub({
      ...SESSION,
      'GET /records/*': () => ({ status: 200, body: { type: 'merchant', id: A, tenantId: A, tenantName: 'Nile Threads',
        view: { name: 'Nile Threads', createdAt: '2026-10-01T00:00:00Z', connections: { stores: [], couriers: [] }, counts: {} } } }),
      'GET /merchants/*': () => ({ status: 200, body: NOFLAGS }),
      'PUT /merchants/*': () => ({ status: 200, body: { isTest: false, ignoreInHealth: true } }),
    })
    render(<AdminApp />)
    expect(await screen.findByRole('heading', { level: 2, name: 'Nile Threads' })).toBeInTheDocument()
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Merchant')
    expect(screen.getByRole('heading', { level: 1 })).not.toHaveTextContent('Search')
    const flags = await screen.findByRole('region', { name: 'Founder flags' })
    await userEvent.click(within(flags).getByRole('button', { name: 'Edit flags' }))
    await userEvent.click(within(flags).getByLabelText('Ignore in health checks'))
    await userEvent.click(within(flags).getByRole('button', { name: 'Save flags' }))
    expect(await within(flags).findByText('Ignored in health')).toBeInTheDocument()
    expect(calls.some((c) => c.method === 'PUT' && c.url === `/admin-api/merchants/${A}/flags`)).toBe(true)
  })

  test('order record page is titled Order', async () => {
    window.history.replaceState(null, '', `/record/order/${A}/o-1`)
    stub({ ...SESSION, 'GET /records/*': () => ({ status: 404 }) })
    render(<AdminApp />)
    expect(await screen.findByRole('heading', { name: 'Record not found' })).toBeInTheDocument()
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Order')
  })
})
