import { afterEach, describe, expect, test, vi } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import AdminApp from '../../admin/AdminApp'

// Admin restyle step 2 — the merchant page's Actions menu. A subscription action opens the Billing section (one live
// billing read, as when the section is opened by hand) and that action's own dialog: the same dry run → passkey flow.
// Sign everyone out / Delete merchant open the guided wizard on the Actions page. Nothing runs from the menu itself.

type Reply = { status: number; body?: unknown }
const T = 'a1a1a1a1-0000-4000-8000-0000000000a1'

function stub(routes: Record<string, () => Reply>) {
  const calls: string[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const key = `${init?.method ?? 'GET'} ${url.replace(/^\/admin-api/, '').split('?')[0]}`
    calls.push(key)
    const r = routes[key] ? routes[key]() : { status: 404 }
    return new Response(r.body === undefined ? '' : JSON.stringify(r.body), { status: r.status })
  }))
  return calls
}

const ROUTES = {
  'GET /auth/session': () => ({ status: 200, body: { email: 'a@founders.test', stage: 'full', steppedUp: false } }),
  [`GET /records/merchant/${T}/${T}`]: () => ({ status: 200, body: {
    type: 'merchant', id: T, tenantId: T, tenantName: 'Alpha Co',
    view: { id: T, name: 'Alpha Co', createdAt: '2026-07-01T00:00:00Z', billing: { state: 'trialing', plan: 'max' } },
  } }),
  [`GET /merchants/${T}/flags`]: () => ({ status: 200, body: { isTest: false, ignoreInHealth: false } }),
  [`GET /snapshot/${T}`]: () => ({ status: 200, body: { computedAt: new Date().toISOString() } }),
  [`GET /merchants/${T}/billing`]: () => ({ status: 200, body: { core: {}, usage: {}, receipts: [] } }),
}

afterEach(() => vi.unstubAllGlobals())

async function open() {
  const calls = stub(ROUTES)
  window.history.replaceState(null, '', `/record/merchant/${T}/${T}`)
  render(<AdminApp />)
  expect(await screen.findByRole('heading', { name: 'Alpha Co' })).toBeInTheDocument()
  return calls
}

describe('merchant page Actions menu', () => {
  test('closed until pressed; a subscription action opens Billing and its dialog, nothing is sent', async () => {
    const calls = await open()
    const button = screen.getByRole('button', { name: /^Actions/ })
    expect(button).toHaveAttribute('aria-expanded', 'false')
    expect(screen.queryByRole('group', { name: 'Merchant actions' })).not.toBeInTheDocument()
    expect(calls).not.toContain(`GET /merchants/${T}/billing`)

    await userEvent.click(button)
    const menu = screen.getByRole('group', { name: 'Merchant actions' })
    expect(within(menu).getByRole('button', { name: 'Delete merchant…' })).toBeInTheDocument()
    await userEvent.click(within(menu).getByRole('button', { name: 'Extend trial' }))

    expect(await screen.findByRole('dialog', { name: 'Extend trial' })).toBeInTheDocument()
    expect(screen.queryByRole('group', { name: 'Merchant actions' })).not.toBeInTheDocument()
    expect(calls.filter((c) => c === `GET /merchants/${T}/billing`)).toHaveLength(1)
    expect(calls.some((c) => c.startsWith('POST'))).toBe(false)
  })

  test('Send a receipt copy with no receipts says so instead of opening an empty dialog', async () => {
    await open()
    await userEvent.click(screen.getByRole('button', { name: /^Actions/ }))
    await userEvent.click(screen.getByRole('button', { name: 'Send a receipt copy' }))
    expect(await screen.findByText('No receipts to send yet.')).toBeInTheDocument()
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  test('Delete merchant opens the guided wizard on the Actions page', async () => {
    await open()
    await userEvent.click(screen.getByRole('button', { name: /^Actions/ }))
    await userEvent.click(screen.getByRole('button', { name: 'Delete merchant…' }))
    expect(window.location.pathname).toBe('/actions')
    expect(window.location.search).toBe('?wizard=purge')
    expect(await screen.findByLabelText(/Merchant id, owner email/)).toBeInTheDocument()
  })
})
