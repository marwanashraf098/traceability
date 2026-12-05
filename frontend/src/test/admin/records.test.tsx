import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import AdminApp from '../../admin/AdminApp'
import { forgetSearch } from '../../admin/searchMemory'

// Super admin A2b — record detail views: order (summary, why-stuck, pieces, shipments, timeline), piece, AWB, merchant
// 360; loading / not-found / 503; the breadcrumb back to the in-memory search results (the query never in the URL);
// merchant names open the merchant 360; reveal goes through the step-up endpoint.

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
const T = 'a1a1a1a1-0000-4000-8000-0000000000a1'
const O = '11111111-0000-4000-8000-000000000001'

const ORDER = {
  type: 'order', id: O, tenantId: T, tenantName: 'Alpha Co',
  view: {
    order: {
      id: O, number: '#2001', kind: 'shopify', placedAt: '2026-12-01T10:00:00Z', status: 'status.delivered',
      statusTone: 'success', orderStatus: 'delivered', customer: 'Ah••• M•••', phone: '+20 10• ••• ••12',
      revealable: ['customer_phone'], totals: { lines: 1, units: 1 }, paymentMethod: 'cod', codAmount: 450,
    },
    lines: [{ id: 'l1', product: 'Linen Shirt', variant: 'M / Blue', sku: 'LS-M-B', quantity: 1 }],
    pieces: [{ id: 'PIECE1', code: 'P000123', product: 'Linen Shirt', variant: 'M / Blue', status: 'available',
      location: 'Main Warehouse', onOrderNow: false, cameBack: true, allocation: 'released' }],
    shipments: [
      { id: 'S0', trackingNumber: '445040001', provider: 'bosta', leg: 'forward', internalState: 'cancelled',
        supersededAt: '2026-11-28T00:00:00Z', supersededReason: 'shopify_tracking_edit', history: [] },
      { id: 'S1', trackingNumber: '445040002', provider: 'bosta', leg: 'forward', internalState: 'delivered',
        deletedInBostaAt: '2026-11-30T00:00:00Z', history: [] },
    ],
    returnRequests: [{ id: 'r1', reference: 'RR-AB2CD3', type: 'refund', status: 'approved', bookingStatus: 'failed', createdAt: '2026-12-02T00:00:00Z' }],
    exchanges: [],
    exceptions: [{ type: 'guided_unpack', severity: 'HIGH', descriptionEn: 'Packed order needs unpacking', occurredAt: '2026-12-02T00:00:00Z' }],
    whyStuck: {
      line: 'Packed order needs unpacking', rule: 'alert:guided_unpack',
      findings: [
        { rule: 'alert:guided_unpack', line: 'Packed order needs unpacking', detail: 'Clears when: unpacked', blocking: true },
        { rule: 'FulfillService.isPhysicallyWithCourier', line: 'Already with the courier', blocking: false },
      ],
    },
    timeline: [
      { at: '2026-12-03T10:00:00Z', source: 'piece', key: 'restock', detail: 'P000123 · return_pending_inspection → available', actor: 'Karim Worker' },
      { at: '2026-12-01T10:00:00Z', source: 'shopify', key: 'shopify_webhook', detail: 'orders/updated' },
    ],
  },
}

const PIECE = {
  type: 'piece', id: 'PIECE1', tenantId: T, tenantName: 'Alpha Co',
  view: {
    piece: { id: 'PIECE1', code: 'P000123', product: 'Linen Shirt', variant: 'M / Blue', status: 'available', location: 'Main Warehouse' },
    orders: [{ orderId: O, number: '#2001', kind: 'shopify', firstAt: '2026-11-20T00:00:00Z', lastAt: '2026-11-25T00:00:00Z' }],
    timeline: [{ at: '2026-11-25T00:00:00Z', source: 'piece', key: 'handed_to_courier', from: 'packed', to: 'with_courier', actor: 'System', trackingNumber: '445040002' }],
  },
}

const AWB = {
  type: 'unlinked_delivery', id: '7', tenantId: T, tenantName: 'Alpha Co',
  view: {
    trackingNumber: '445040021', legs: [],
    unlinked: [{ id: 7, resolved: false, matchReason: 'order_has_live_forward', relinkOutcome: 'refused:packed', bostaState: 10,
      bostaType: 'SEND', firstSeenAt: '2026-12-01T00:00:00Z', lastSeenAt: '2026-12-02T00:00:00Z' }],
    exceptions: [], whyStuck: { line: 'Nothing blocking found', rule: null, findings: [] },
  },
}

const MERCHANT = {
  type: 'merchant', id: T, tenantId: T, tenantName: 'Alpha Co',
  view: {
    id: T, name: 'Alpha Co', createdAt: '2026-07-01T00:00:00Z', packingMode: 'order_queue',
    owner: { name: 'Sa••• O•••', email: 's•••@e•••.com' },
    connections: {
      stores: [{ shopDomain: 'alpha-store.myshopify.com', status: 'connected', connectionType: 'oauth' }],
      couriers: [{ provider: 'bosta', status: 'active', keyHealth: 'rejected', keyRejectedSince: '2026-12-01T00:00:00Z' }],
      returnsPortal: { enabled: true, slug: 'alpha' },
    },
    billing: { state: 'trialing', plan: 'max', interval: 'month', trialEndsAt: '2026-12-10T00:00:00Z' },
    counts: { ordersLast30Days: 42, piecesByStatus: { available: 10, packed: 2 }, openExceptions: { critical: 0, high: 2, medium: 1, low: 0 } },
    recentOrders: [{ id: O, number: '#2001', status: 'delivered', placedAt: '2026-12-01T10:00:00Z' }],
  },
}

beforeEach(() => forgetSearch())
afterEach(() => vi.unstubAllGlobals())

function at(path: string) {
  window.history.replaceState(null, '', path)
  render(<AdminApp />)
}

describe('admin record views', () => {
  test('order view: summary, why-stuck with its rule, pieces (came back), flagged legs, alerts, timeline; masked only', async () => {
    const calls = stub({ ...SESSION, [`GET /records/order/${T}/${O}`]: () => ({ status: 200, body: ORDER }) })
    at(`/record/order/${T}/${O}`)
    expect(await screen.findByRole('heading', { name: 'Order #2001' })).toBeInTheDocument()
    expect(screen.getByText('Shopify order')).toBeInTheDocument()
    expect(screen.getByText(/Ah••• M•••/)).toBeInTheDocument()
    const why = screen.getByRole('region', { name: 'Why is this stuck' })
    expect(within(why).getByText('Packed order needs unpacking')).toBeInTheDocument()
    expect(within(why).getByText('alert:guided_unpack')).toBeInTheDocument()
    await userEvent.click(within(why).getByRole('button', { name: 'Details (2)' }))
    expect(within(why).getByText('FulfillService.isPhysicallyWithCourier')).toBeInTheDocument()
    expect(within(why).getByText(/context/)).toBeInTheDocument()
    const pieces = screen.getByRole('region', { name: 'Pieces' })
    expect(within(pieces).getByRole('link', { name: 'P000123' })).toHaveAttribute('href', `/record/piece/${T}/PIECE1`)
    expect(within(pieces).getByText('came back')).toBeInTheDocument()
    const ships = screen.getByRole('region', { name: 'Shipments' })
    expect(within(ships).getByText(/superseded/)).toBeInTheDocument()
    expect(within(ships).getByText('deleted in Bosta')).toBeInTheDocument()
    expect(screen.getByRole('region', { name: 'Open alerts' })).toHaveTextContent('guided_unpack')
    const tl = screen.getByRole('region', { name: 'Timeline' })
    expect(tl).toHaveTextContent('orders/updated')
    expect(tl).toHaveTextContent('Karim Worker')
    expect(screen.getByText('Read-only · opening a record is logged')).toBeInTheDocument()
    expect(calls.some((c) => c.url === `/admin-api/records/order/${T}/${O}`)).toBe(true)
  })

  test('nothing blocking: the line says so, no rule', async () => {
    stub({ ...SESSION, [`GET /records/unlinked_delivery/${T}/7`]: () => ({ status: 200, body: AWB }) })
    at(`/record/unlinked_delivery/${T}/7`)
    expect(await screen.findByRole('heading', { name: 'AWB 445040021' })).toBeInTheDocument()
    const why = screen.getByRole('region', { name: 'Why is this stuck' })
    expect(why).toHaveTextContent('Nothing blocking found')
    expect(within(why).queryByText(/Rule:/)).toBeNull()
    expect(screen.getByText('not linked to an order')).toBeInTheDocument()
    expect(screen.getByRole('region', { name: 'Unlinked deliveries' })).toHaveTextContent('refused:packed')
  })

  test('piece view: orders over time link to the order view', async () => {
    stub({
      ...SESSION,
      [`GET /records/piece/${T}/PIECE1`]: () => ({ status: 200, body: PIECE }),
      [`GET /records/order/${T}/${O}`]: () => ({ status: 200, body: ORDER }),
    })
    at(`/record/piece/${T}/PIECE1`)
    expect(await screen.findByRole('heading', { name: 'Piece P000123' })).toBeInTheDocument()
    expect(screen.getByRole('region', { name: 'Timeline' })).toHaveTextContent('packed → with_courier')
    await userEvent.click(screen.getByRole('link', { name: '#2001' }))
    expect(window.location.pathname).toBe(`/record/order/${T}/${O}`)
    expect(await screen.findByRole('heading', { name: 'Order #2001' })).toBeInTheDocument()
  })

  test('merchant 360: masked owner, connections with key health, portal, billing, counts, last orders', async () => {
    stub({ ...SESSION, [`GET /records/merchant/${T}/${T}`]: () => ({ status: 200, body: MERCHANT }) })
    at(`/record/merchant/${T}/${T}`)
    expect(await screen.findByRole('heading', { name: 'Alpha Co' })).toBeInTheDocument()
    expect(screen.getByText(/s•••@e•••\.com/)).toBeInTheDocument()
    const conn = screen.getByRole('region', { name: 'Connections' })
    expect(conn).toHaveTextContent('alpha-store.myshopify.com')
    expect(within(conn).getByText(/API key rejected/)).toBeInTheDocument()
    expect(conn).toHaveTextContent('alpha')
    expect(screen.getByText(/max · month · trialing/)).toBeInTheDocument()
    expect(screen.getByRole('region', { name: 'Counts' })).toHaveTextContent('2 high')
    expect(screen.getByRole('link', { name: '#2001' })).toHaveAttribute('href', `/record/order/${T}/${O}`)
  })

  test('the merchant name in the breadcrumb opens the merchant 360', async () => {
    stub({
      ...SESSION,
      [`GET /records/order/${T}/${O}`]: () => ({ status: 200, body: ORDER }),
      [`GET /records/merchant/${T}/${T}`]: () => ({ status: 200, body: MERCHANT }),
    })
    at(`/record/order/${T}/${O}`)
    const crumbs = await screen.findByRole('navigation', { name: 'Breadcrumb' })
    await userEvent.click(await within(crumbs).findByRole('link', { name: 'Alpha Co' }))
    expect(window.location.pathname).toBe(`/record/merchant/${T}/${T}`)
    expect(await screen.findByRole('region', { name: 'Connections' })).toBeInTheDocument()
  })

  test('loading, then not found (404)', async () => {
    let release: (r: Reply) => void = () => {}
    stub({ ...SESSION, 'GET /records/*': () => new Promise<Reply>((res) => { release = res }) })
    at(`/record/order/${T}/${O}`)
    await screen.findByRole('navigation', { name: 'Breadcrumb' })
    expect(screen.getByRole('status')).toHaveTextContent('Loading…')
    release({ status: 404, body: { code: 'NOT_FOUND', message_en: 'Not found.' } })
    expect(await screen.findByRole('heading', { name: 'Record not found' })).toBeInTheDocument()
  })

  test('503: details unavailable with the server message', async () => {
    stub({ ...SESSION, 'GET /records/*': () => ({ status: 503, body: { code: 'ADMIN_UNAVAILABLE', message_en: 'The admin panel can’t reach its database right now.' } }) })
    at(`/record/order/${T}/${O}`)
    const alert = await screen.findByRole('alert')
    expect(within(alert).getByRole('heading', { name: 'Details are unavailable' })).toBeInTheDocument()
    expect(alert).toHaveTextContent('can’t reach its database')
  })

  test('search → record → "Search results" brings the same results back; the query never in the URL', async () => {
    const RESULT = {
      query: '445040002', detected: [{ kind: 'bosta_awb', label: 'Bosta AWB' }], total: 1, truncated: false, cap: 50,
      groups: [{ entityType: 'order', matches: [{ tenantId: T, tenantName: 'Alpha Co', entityType: 'order', entityId: O,
        label: 'Order #2001', matchedAs: ['bosta_awb'], summary: { number: '#2001', status: 'status.delivered' } }] }],
    }
    const calls = stub({
      ...SESSION,
      'GET /search': () => ({ status: 200, body: RESULT }),
      [`GET /records/order/${T}/${O}`]: () => ({ status: 200, body: ORDER }),
      [`GET /records/merchant/${T}/${T}`]: () => ({ status: 200, body: MERCHANT }),
    })
    at('/search')
    await userEvent.type(await screen.findByRole('textbox', { name: 'Search' }), '445040002')
    await userEvent.click(screen.getByRole('button', { name: 'Search' }))
    await userEvent.click(await screen.findByRole('button', { name: /Order #2001/ }))
    expect(window.location.pathname).toBe(`/record/order/${T}/${O}`)
    expect(window.location.search).toBe('')
    expect(window.location.href).not.toContain('445040002')
    expect(await screen.findByRole('heading', { name: 'Order #2001' })).toBeInTheDocument()
    await userEvent.click(screen.getByRole('link', { name: 'Search results' }))
    expect(window.location.pathname).toBe('/search')
    expect(await screen.findByRole('textbox', { name: 'Search' })).toHaveValue('445040002')
    expect(screen.getByRole('button', { name: /Order #2001/ })).toBeInTheDocument()
    expect(calls.filter((c) => c.url.startsWith('/admin-api/search')).length).toBe(1)
    // the merchant name on a result opens its 360
    await userEvent.click(screen.getByRole('button', { name: 'Merchant Alpha Co' }))
    expect(window.location.pathname).toBe(`/record/merchant/${T}/${T}`)
  })

  test('reveal on the order goes through the step-up endpoint', async () => {
    const calls = stub({
      ...SESSION,
      [`GET /records/order/${T}/${O}`]: () => ({ status: 200, body: ORDER }),
      'POST /reveal': () => ({ status: 200, body: { value: '01012345612' } }),
    })
    at(`/record/order/${T}/${O}`)
    await userEvent.click(await screen.findByRole('button', { name: 'Reveal phone' }))
    expect(await screen.findByText('01012345612')).toBeInTheDocument()
    const body = JSON.parse(String(calls.find((c) => c.url === '/admin-api/reveal')!.init!.body))
    expect(body).toEqual({ tenantId: T, entityType: 'order', entityId: O, field: 'customer_phone' })
  })
})
