import { afterEach, describe, expect, test, vi } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { BillingActions } from '../../admin/billingActions'

// Super admin A5b — the subscription actions dialog: dry run (before → after, e-mails, or the refusal), then the
// passkey confirmation; the merchant's name is asked only for "Cancel at period end" and "Next month free".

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
const BEFORE = { state: 'trialing', planCode: 'max', trialEndsAt: '2026-12-26T22:00:00Z', trialExtensionDays: 0 }

function run(kind: string, over: Record<string, unknown> = {}) {
  return { id: 'run-9', kind, kindLabel: kind, billing: true, tenantId: T, tenantName: 'Nile Threads', status: 'draft',
    createdBy: 'a@founders.test', createdAt: '2026-12-12T10:00:00Z', ...over }
}

afterEach(() => vi.unstubAllGlobals())

describe('Subscription actions', () => {
  test('extend trial: dry run shows before → after and e-mails, confirm sends no typed name', async () => {
    const calls = stubApi({
      'GET /actions/preview*': () => ({ status: 200, body: { kind: 'trial_extend', found: true, runningMode: 'live',
        before: BEFORE, after: { trialEndsAt: '2027-01-02T22:00:00Z', trialExtensionDays: 7 },
        emails: [{ to: 'every active store owner', notice: 'trial_extended', sent: true }] } }),
      'POST /actions': () => ({ status: 200, body: run('trial_extend') }),
      'POST /actions/run-9/confirm': () => ({ status: 200, body: run('trial_extend', { status: 'done',
        result: { outcome: 'trial_extended', before: BEFORE, after: { ...BEFORE, trialExtensionDays: 7 } } }) }),
    })
    render(<BillingActions tenantId={T} tenantName="Nile Threads" />)
    await userEvent.click(screen.getByRole('button', { name: 'Extend trial' }))
    await userEvent.click(screen.getByRole('button', { name: 'Show what will change' }))
    expect(await screen.findByRole('table', { name: 'Before and after' })).toBeInTheDocument()
    expect(screen.getByText(/trial_extended to every active store owner/)).toBeInTheDocument()
    expect(calls.find((c) => c.path.startsWith('/actions/preview'))!.path).toContain('days=7')
    await userEvent.click(screen.getByRole('button', { name: 'Continue' }))
    expect(screen.queryByText(/to confirm/)).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Confirm with passkey' }))
    expect(await screen.findByText('Done.')).toBeInTheDocument()
    expect(calls.find((c) => c.path === '/actions')!.body).toMatchObject({ kind: 'trial_extend', tenantId: T, days: 7 })
    expect(calls.find((c) => c.path === '/actions/run-9/confirm')!.body).toEqual({ typedName: '' })
  })

  test('a refusal is shown with its reason and there is no Continue', async () => {
    stubApi({
      'GET /actions/preview*': () => ({ status: 200, body: { kind: 'complimentary_month', found: true, before: BEFORE,
        refusal: { code: 'YEARLY_NOT_SUPPORTED', message: 'Complimentary periods are for monthly plans only.' } } }),
    })
    render(<BillingActions tenantId={T} tenantName="Nile Threads" />)
    await userEvent.click(screen.getByRole('button', { name: 'Next month free' }))
    await userEvent.click(screen.getByRole('button', { name: 'Show what will change' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('monthly plans only')
    expect(screen.queryByRole('button', { name: 'Continue' })).not.toBeInTheDocument()
  })

  test('cancel at period end asks for the merchant name before the passkey', async () => {
    const calls = stubApi({
      'GET /actions/preview*': () => ({ status: 200, body: { kind: 'cancel_at_period_end', found: true, before: BEFORE,
        after: { cancelAtPeriodEnd: true }, emails: [] } }),
      'POST /actions': () => ({ status: 200, body: run('cancel_at_period_end') }),
      'POST /actions/run-9/confirm': () => ({ status: 200, body: run('cancel_at_period_end', { status: 'done' }) }),
    })
    render(<BillingActions tenantId={T} tenantName="Nile Threads" />)
    await userEvent.click(screen.getByRole('button', { name: 'Cancel at period end' }))
    await userEvent.click(screen.getByRole('button', { name: 'Show what will change' }))
    await userEvent.click(await screen.findByRole('button', { name: 'Continue' }))
    const confirm = await screen.findByRole('button', { name: 'Confirm with passkey' })
    expect(confirm).toBeDisabled()
    await userEvent.type(screen.getByRole('textbox'), 'Nile Threads')
    await userEvent.click(confirm)
    await waitFor(() => expect(calls.find((c) => c.path === '/actions/run-9/confirm')!.body)
      .toEqual({ typedName: 'Nile Threads' }))
  })

  test('receipt copy is offered only with receipts', () => {
    stubApi({})
    const { rerender } = render(<BillingActions tenantId={T} tenantName="Nile Threads" />)
    expect(screen.queryByRole('button', { name: 'Send a receipt copy' })).not.toBeInTheDocument()
    rerender(<BillingActions tenantId={T} tenantName="Nile Threads" receipts={[{ id: 'r1', number: 'TRC-2026-000001' }]} />)
    expect(screen.getByRole('button', { name: 'Send a receipt copy' })).toBeInTheDocument()
  })
})
