import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import AdminApp from '../../admin/AdminApp'

// Super admin A2a — the Search screen: idle, results (grouped, merchant + label + masked summary), no match,
// capped, 503, rate limit, reveal with step-up, result click → its record view. The query never goes into the page URL.

type Reply = { status: number; body?: unknown }
type Handler = (url: string, init: RequestInit | undefined) => Reply

function stub(routes: Record<string, Handler>) {
  const calls: { method: string; url: string; init?: RequestInit }[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const method = init?.method ?? 'GET'
    const path = url.replace(/^\/admin-api/, '').split('?')[0]
    calls.push({ method, url, init })
    const h = routes[`${method} ${path}`]
    const r = h ? h(url, init) : { status: 404 }
    return new Response(r.body === undefined ? '' : JSON.stringify(r.body), { status: r.status })
  }))
  return calls
}

const SESSION = { 'GET /auth/session': () => ({ status: 200, body: { email: 'a@founders.test', stage: 'full', steppedUp: false } }) }

const RESULT = {
  query: '445040939',
  detected: [{ kind: 'bosta_awb', label: 'Bosta AWB' }, { kind: 'order_number', label: 'Order number' }],
  total: 2,
  truncated: false,
  cap: 50,
  groups: [
    {
      entityType: 'shipment',
      matches: [{
        tenantId: 't1', tenantName: 'Alpha Co', entityType: 'shipment', entityId: 's1', label: 'AWB 445040939',
        matchedAs: ['bosta_awb'], summary: { awb: '445040939', leg: 'forward', state: 'with_courier', courier: 'Bosta', orderNumber: '#1043' },
      }],
    },
    {
      entityType: 'order',
      matches: [{
        tenantId: 't2', tenantName: 'Beta Ltd', entityType: 'order', entityId: 'o1', label: 'Order #1043',
        matchedAs: ['order_number'],
        summary: { number: '#1043', status: 'status.in_transit', placedAt: '2026-12-01T10:00:00Z', customer: 'Ah••• M•••',
          phone: '+20 10• ••• ••12', revealable: ['customer_phone'] },
      }],
    },
  ],
}

beforeEach(() => window.history.replaceState(null, '', '/search'))
afterEach(() => vi.unstubAllGlobals())

async function searchFor(text: string) {
  render(<AdminApp />)
  const box = await screen.findByRole('textbox', { name: 'Search' })
  await userEvent.type(box, text)
  await userEvent.click(screen.getByRole('button', { name: 'Search' }))
}

describe('admin search', () => {
  test('idle: one box, the read-only + logged note, the hint', async () => {
    stub({ ...SESSION })
    render(<AdminApp />)
    expect(await screen.findByRole('textbox', { name: 'Search' })).toBeInTheDocument()
    expect(screen.getByText('Read-only · every search is logged')).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Find anything, across every merchant' })).toBeInTheDocument()
    expect(window.location.pathname).toBe('/search')
  })

  test('results: detected-type chips, grouped, merchant + label + masked summary; the query stays out of the URL', async () => {
    const calls = stub({ ...SESSION, 'GET /search': () => ({ status: 200, body: RESULT }) })
    await searchFor('445040939')
    expect(await screen.findByText('Bosta AWB')).toBeInTheDocument()
    expect(screen.getByText('Order number')).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: /Shipments/ })).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: /Orders/ })).toBeInTheDocument()
    expect(screen.getByText('Alpha Co')).toBeInTheDocument()
    expect(screen.getByText('AWB 445040939')).toBeInTheDocument()
    expect(screen.getByText(/Ah••• M•••/)).toBeInTheDocument()
    expect(screen.getByText(/\+20 10• ••• ••12/)).toBeInTheDocument()
    const search = calls.find((c) => c.url.startsWith('/admin-api/search'))!
    expect(search.url).toBe('/admin-api/search?q=445040939')
    expect(window.location.search).toBe('')
  })

  test('no match', async () => {
    stub({ ...SESSION, 'GET /search': () => ({ status: 200, body: { ...RESULT, query: 'zzz9', total: 0, groups: [], detected: [] } }) })
    await searchFor('zzz9')
    expect(await screen.findByRole('heading', { name: 'No match' })).toBeInTheDocument()
    expect(screen.getByText('Not an identifier we know')).toBeInTheDocument()
  })

  test('too many: capped banner', async () => {
    stub({ ...SESSION, 'GET /search': () => ({ status: 200, body: { ...RESULT, truncated: true } }) })
    await searchFor('1043')
    expect(await screen.findByText(/Showing the first 50/)).toBeInTheDocument()
  })

  test('503: unavailable state with the server message', async () => {
    stub({ ...SESSION, 'GET /search': () => ({ status: 503, body: { code: 'ADMIN_UNAVAILABLE', message_en: 'The admin panel can’t reach its database right now.' } }) })
    await searchFor('1043')
    const alert = await screen.findByRole('alert')
    expect(within(alert).getByRole('heading', { name: 'Search is unavailable' })).toBeInTheDocument()
    expect(alert).toHaveTextContent('can’t reach its database')
  })

  test('429: a clear rate-limit message', async () => {
    stub({ ...SESSION, 'GET /search': () => ({ status: 429, body: { code: 'SEARCH_RATE_LIMITED', message_en: "That's 60 searches in the last minute. Wait a moment, then search again." } }) })
    await searchFor('1043')
    const alert = await screen.findByRole('alert')
    expect(within(alert).getByRole('heading', { name: 'Slow down' })).toBeInTheDocument()
    expect(alert).toHaveTextContent('60 searches in the last minute')
  })

  test('reveal: STEP_UP_REQUIRED → passkey → retried, value shown', async () => {
    let revealCalls = 0
    const calls = stub({
      ...SESSION,
      'GET /search': () => ({ status: 200, body: RESULT }),
      'POST /reveal': () => (++revealCalls === 1
        ? { status: 403, body: { code: 'STEP_UP_REQUIRED', message_en: 'Confirm with your passkey first.' } }
        : { status: 200, body: { value: '01012345612' } }),
      'POST /auth/step-up/options': () => ({ status: 200, body: { publicKey: { challenge: 'AAAA', allowCredentials: [] } } }),
      'POST /auth/step-up/finish': () => ({ status: 200, body: { steppedUpUntil: '2026-12-04T10:05:00Z' } }),
    })
    const credential = {
      id: 'AQID', rawId: new Uint8Array([1, 2, 3]).buffer, type: 'public-key', authenticatorAttachment: null,
      response: {
        clientDataJSON: new Uint8Array([1]).buffer, authenticatorData: new Uint8Array([2]).buffer,
        signature: new Uint8Array([3]).buffer, userHandle: null,
      },
      getClientExtensionResults: () => ({}),
    }
    vi.stubGlobal('PublicKeyCredential', function PublicKeyCredential() {})
    Object.defineProperty(navigator, 'credentials', { configurable: true, value: { get: vi.fn(async () => credential) } })
    await searchFor('1043')
    await userEvent.click(await screen.findByRole('button', { name: 'Reveal phone' }))
    expect(await screen.findByText('01012345612')).toBeInTheDocument()
    const body = JSON.parse(String(calls.filter((c) => c.url === '/admin-api/reveal')[1].init!.body))
    expect(body).toEqual({ tenantId: 't2', entityType: 'order', entityId: 'o1', field: 'customer_phone' })
  })

  test('a result opens its record view', async () => {
    stub({ ...SESSION,
      'GET /search': () => ({ status: 200, body: RESULT }),
      'GET /records/shipment/t1/s1': () => ({ status: 404 }) })
    await searchFor('445040939')
    await userEvent.click(await screen.findByRole('button', { name: /AWB 445040939/ }))
    expect(window.location.pathname).toBe('/record/shipment/t1/s1')
    expect(window.location.search).toBe('')
    expect(await screen.findByRole('heading', { name: 'Record not found' })).toBeInTheDocument()
  })
})
