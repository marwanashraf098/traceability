import { afterEach, describe, expect, test, vi } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import AdminApp from '../../admin/AdminApp'

// Admin restyle step 3 — New signups as cards: the five steps are read from the status and the Shopify store (no new
// data), a one-line blocker, and the Stuck / Activated filter.

type Reply = { status: number; body?: unknown }
const now = new Date().toISOString()

function stub(routes: Record<string, () => Reply>) {
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const key = `${init?.method ?? 'GET'} ${url.replace(/^\/admin-api/, '').split('?')[0]}`
    const r = routes[key] ? routes[key]() : { status: 404 }
    return new Response(r.body === undefined ? '' : JSON.stringify(r.body), { status: r.status })
  }))
}

afterEach(() => vi.unstubAllGlobals())

describe('New signups cards', () => {
  test('steps, blocker, headline and the Stuck / Activated filter', async () => {
    stub({
      'GET /auth/session': () => ({ status: 200, body: { email: 'a@founders.test', stage: 'full', steppedUp: false } }),
      'GET /merchants': () => ({ status: 200, body: { asOf: now, statuses: [], rows: [] } }),
      'GET /merchants/signups': () => ({ status: 200, body: { asOf: now, rows: [
        { tenantId: 't1', name: 'Velvet Store', createdAt: now, status: 'signed_up_only', statusLabel: 'Signed up only', hints: [] },
        { tenantId: 't2', name: 'Lumi Kids', createdAt: now, status: 'receiving', statusLabel: 'Receiving stock',
          shopDomains: ['lumi.myshopify.com'], hints: [] },
      ] } }),
    })
    window.history.replaceState(null, '', '/merchants')
    render(<AdminApp />)
    await userEvent.click(await screen.findByRole('tab', { name: /New signups/ }))

    const velvet = await screen.findByRole('article', { name: 'Velvet Store' })
    expect(within(velvet).getByRole('list', { name: '1 of 5 steps' })).toBeInTheDocument()
    expect(within(velvet).getByText('Nothing connected yet.')).toBeInTheDocument()
    const lumi = screen.getByRole('article', { name: 'Lumi Kids' })
    expect(within(lumi).getByRole('list', { name: '4 of 5 steps' })).toBeInTheDocument()
    expect(screen.getByText(/signed up in the last 7 days/)).toHaveTextContent('2 merchants signed up in the last 7 days. 1 is stuck')

    const filter = screen.getByRole('group', { name: 'Filter signups' })
    await userEvent.click(within(filter).getByRole('button', { name: 'Stuck' }))
    expect(screen.getByRole('article', { name: 'Velvet Store' })).toBeInTheDocument()
    expect(screen.queryByRole('article', { name: 'Lumi Kids' })).not.toBeInTheDocument()
    await userEvent.click(within(filter).getByRole('button', { name: 'Activated' }))
    expect(screen.queryByRole('article', { name: 'Velvet Store' })).not.toBeInTheDocument()
    expect(screen.getByRole('article', { name: 'Lumi Kids' })).toBeInTheDocument()
  })
})
