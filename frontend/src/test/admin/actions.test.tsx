import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { Actions, merchantMessageAr, SIGN_OUT_WAIT_MS } from '../../admin/actions'

type Handler = (init: RequestInit | undefined, path: string) => { status: number; body?: unknown }

function stubApi(routes: Record<string, Handler>) {
  const calls: { method: string; path: string; body?: unknown }[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const method = init?.method ?? 'GET'
    const path = url.replace(/^\/admin-api/, '')
    calls.push({ method, path, body: init?.body ? JSON.parse(init.body as string) : undefined })
    const key = Object.keys(routes).find((k) => {
      const [m, p] = k.split(' ')
      return m === method && (p.endsWith('*') ? path.startsWith(p.slice(0, -1)) : path === p)
    })
    const r = key ? routes[key](init, path) : { status: 404 }
    return new Response(r.body === undefined ? '' : JSON.stringify(r.body), { status: r.status })
  }))
  return calls
}

const T = '11111111-2222-3333-4444-555555555555'
const ACCOUNT = {
  tenantId: T, tenantName: 'Nile Threads', matchedAs: ['Merchant'], ownerEmail: 'o•••@e•••.com',
  shopDomains: ['nile.myshopify.com'],
  duplicateHints: [{ kind: 'duplicate', match: 'email', otherTenantId: 'x', label: 'Same owner email as Nile Threads 2' }],
}
const ALL_OK = [
  'tenant_allowed', 'coverage', 'signed_out', 'shopify_uninstalled', 'no_courier_work', 'billing_settled', 'never_paid',
  'nothing_open', 'queues_drained', 'shopify_writes_settled', 'no_cross_tenant_links', 'within_size_limit',
].map((key) => ({ key, ok: true, count: 0 }))

function preview(over: Partial<Record<string, unknown>> = {}) {
  return {
    kind: 'purge', found: true, tenant: { id: T, name: 'Nile Threads', created_at: '2026-11-01T00:00:00Z' },
    checks: ALL_OK, tables: { pieces: 40, orders: 12 }, total_rows: 53, backup_bytes_estimate: 20480, row_limit: 150000,
    signed_out_at: '2026-12-08T09:00:00Z', trial_claims: 1, ...over,
  }
}

function run(over: Record<string, unknown> = {}) {
  return {
    id: 'run-1', kind: 'purge', kindLabel: 'Delete merchant', tenantId: T, tenantName: 'Nile Threads', status: 'draft',
    createdBy: 'a@founders.test', createdAt: '2026-12-08T10:00:00Z', dryRun: preview(), ...over,
  }
}

beforeEach(() => window.history.replaceState(null, '', '/actions'))
afterEach(() => vi.unstubAllGlobals())

describe('Actions page', () => {
  test('history lists runs with who, status and backup; filters go to the server', async () => {
    const calls = stubApi({
      'GET /actions*': () => ({ status: 200, body: { runs: [
        run({ status: 'done', executedAt: '2026-12-08T10:01:00Z', backupKeptUntil: '2027-01-07T10:01:00Z',
          confirmedBy: 'b@founders.test' }),
        run({ id: 'run-0', kind: 'sign_out', kindLabel: 'Sign everyone out', status: 'failed', error: 'A4A_DRY_RUN_CHANGED' }),
      ] } }),
    })
    render(<Actions />)
    const table = await screen.findByRole('table')
    expect(within(table).getByText('Delete merchant')).toBeInTheDocument()
    expect(within(table).getByText('b@founders.test')).toBeInTheDocument()
    expect(within(table).getByText(/Kept until/)).toBeInTheDocument()
    expect(within(table).getByText(/A4A_DRY_RUN_CHANGED/)).toBeInTheDocument()
    await userEvent.selectOptions(screen.getByLabelText('Action'), 'purge')
    await waitFor(() => expect(calls.some((c) => c.path === '/actions?kind=purge')).toBe(true))
  })

  test('run detail shows the dry run, the result and "backup deleted on"', async () => {
    window.history.replaceState(null, '', '/actions?run=run-1')
    stubApi({
      'GET /actions/run-1': () => ({ status: 200, body: run({
        status: 'done', executedAt: '2026-12-08T10:01:00Z', backupDeletedAt: '2027-01-07T04:40:00Z',
        params: { release_trial_claim: false }, result: { total_rows: 53, backup_rows: 53, deleted: { pieces: 40, orders: 12 } },
      }) }),
    })
    render(<Actions />)
    expect(await screen.findByText(/Backup deleted on/)).toBeInTheDocument()
    expect(screen.getByRole('table', { name: 'Rows to delete' })).toHaveTextContent('pieces40')
    expect(screen.getByRole('table', { name: 'Rows deleted' })).toBeInTheDocument()
    expect(screen.getByText(/Kept \(this shop can’t start another trial\)/)).toBeInTheDocument()
  })
})

describe('purge wizard', () => {
  test('find → checks: a failing check blocks Continue; sign everyone out needs the typed name', async () => {
    let signedOut = false
    const calls = stubApi({
      'GET /actions/find*': () => ({ status: 200, body: { accounts: [ACCOUNT] } }),
      'GET /actions/preview*': () => ({ status: 200, body: preview({
        signed_out_at: signedOut ? new Date(Date.now() - 60_000).toISOString() : null,
        checks: ALL_OK.map((c) => (c.key === 'signed_out' ? { ...c, ok: false, count: 2 } : c)),
      }) }),
      'POST /actions': () => ({ status: 200, body: run({ id: 'so-1', kind: 'sign_out', kindLabel: 'Sign everyone out' }) }),
      'POST /actions/so-1/confirm': () => {
        signedOut = true
        return { status: 200, body: run({ id: 'so-1', kind: 'sign_out', status: 'done' }) }
      },
    })
    window.history.replaceState(null, '', '/actions?wizard=purge')
    render(<Actions />)
    await userEvent.type(screen.getByLabelText(/Merchant id, owner email/), 'nile.myshopify.com')
    await userEvent.click(screen.getByRole('button', { name: 'Find' }))
    expect(await screen.findByText('Same owner email as Nile Threads 2')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Choose' }))

    const checks = await screen.findByRole('list', { name: 'Release checks' })
    expect(within(checks).getAllByText('✓ Pass')).toHaveLength(11)
    expect(checks.querySelector('[data-check="signed_out"]')).toHaveAttribute('data-ok', 'no')
    expect(screen.getByRole('button', { name: 'Continue' })).toBeDisabled()
    expect(screen.getByText(/53 rows in total · backup about 20.0 KB/)).toBeInTheDocument()

    await userEvent.click(screen.getByRole('button', { name: 'Sign everyone out…' }))
    const confirmBtn = await screen.findByRole('button', { name: 'Sign everyone out' })
    expect(confirmBtn).toBeDisabled()
    await userEvent.type(screen.getByLabelText(/to confirm/), 'Nile Threads')
    await userEvent.click(confirmBtn)
    // Signed out a minute ago: the countdown to the 30-minute mark.
    expect(await screen.findByRole('timer', { name: 'Wait before deleting' })).toHaveTextContent(/You can delete in 2\d:\d\d/)
    expect(calls.find((c) => c.path === '/actions/so-1/confirm')?.body).toEqual({ typedName: 'Nile Threads' })
    expect(calls.find((c) => c.method === 'POST' && c.path === '/actions')?.body)
      .toEqual({ kind: 'sign_out', tenantId: T, releaseTrialClaim: false })
  })

  test('all checks pass → dry run → typed name + passkey → done screen with the Arabic message (copy only)', async () => {
    const calls = stubApi({
      'GET /actions/find*': () => ({ status: 200, body: { accounts: [ACCOUNT] } }),
      'GET /actions/preview*': () => ({ status: 200, body: preview() }),
      'POST /actions': () => ({ status: 200, body: run() }),
      'POST /actions/run-1/confirm': () => ({ status: 200, body: run({
        status: 'done', executedAt: '2026-12-08T10:01:00Z', backupKeptUntil: '2027-01-07T10:01:00Z',
        result: { total_rows: 53, backup_rows: 53, deleted: { pieces: 40 } },
      }) }),
    })
    window.history.replaceState(null, '', '/actions?wizard=purge')
    render(<Actions />)
    await userEvent.type(screen.getByLabelText(/Merchant id, owner email/), 'Nile')
    await userEvent.click(screen.getByRole('button', { name: 'Find' }))
    await userEvent.click(await screen.findByRole('button', { name: 'Choose' }))
    await userEvent.click(await screen.findByLabelText(/Release trial claim/))
    await userEvent.click(screen.getByRole('button', { name: 'Continue' }))
    expect(calls.find((c) => c.method === 'POST' && c.path === '/actions')?.body)
      .toEqual({ kind: 'purge', tenantId: T, releaseTrialClaim: true })

    await screen.findByRole('heading', { name: 'Confirm — Nile Threads' })
    await userEvent.type(screen.getByLabelText(/to confirm/), 'Nile Threads')
    await userEvent.click(screen.getByRole('button', { name: 'Delete merchant' }))

    const msg = await screen.findByLabelText('Message for the merchant')
    expect(msg).toHaveAttribute('dir', 'rtl')
    expect((msg as HTMLTextAreaElement).value).toBe(merchantMessageAr('Nile Threads'))
    expect((msg as HTMLTextAreaElement).value).toContain('«Nile Threads»')
    expect(screen.getByText(/Deleted Nile Threads: 53 rows/)).toBeInTheDocument()
    // Nothing is ever sent to the merchant: no call after the confirm.
    expect(calls.at(-1)?.path).toBe('/actions/run-1/confirm')
  })

  test('a refused confirm shows the server message (data changed)', async () => {
    stubApi({
      'GET /actions/find*': () => ({ status: 200, body: { accounts: [ACCOUNT] } }),
      'GET /actions/preview*': () => ({ status: 200, body: preview() }),
      'POST /actions': () => ({ status: 200, body: run() }),
      'POST /actions/run-1/confirm': () => ({ status: 409, body: {
        code: 'A4A_DRY_RUN_CHANGED', message_en: 'The data changed since the dry run — review again.' } }),
    })
    window.history.replaceState(null, '', '/actions?wizard=purge')
    render(<Actions />)
    await userEvent.type(screen.getByLabelText(/Merchant id, owner email/), 'Nile')
    await userEvent.click(screen.getByRole('button', { name: 'Find' }))
    await userEvent.click(await screen.findByRole('button', { name: 'Choose' }))
    await userEvent.click(await screen.findByRole('button', { name: 'Continue' }))
    await userEvent.type(await screen.findByLabelText(/to confirm/), 'Nile Threads')
    await userEvent.click(screen.getByRole('button', { name: 'Delete merchant' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('The data changed since the dry run — review again.')
  })

  test('the wait is 30 minutes', () => {
    expect(SIGN_OUT_WAIT_MS).toBe(30 * 60 * 1000)
  })
})
