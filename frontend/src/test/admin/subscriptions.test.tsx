import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import AdminApp from '../../admin/AdminApp'
import { egp } from '../../admin/subscriptions'

// Super admin A5a — Subscriptions (read-only): tiles, the merchant table with filters + the billing-day view, the
// merchant record's Billing section (loaded only when opened), and the Health page's Billing section.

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

const SESSION = () => ({ status: 200, body: { email: 'a@founders.test', stage: 'full', steppedUp: false } })
const A = 'a1a1a1a1-0000-4000-8000-0000000000a1'
const B = 'b2b2b2b2-0000-4000-8000-0000000000b2'
const C = 'c3c3c3c3-0000-4000-8000-0000000000c3'
const PAGE = {
  asOf: new Date().toISOString(), billingDay: '2026-12-10',
  switches: { runningMode: 'live', renewals: 'dry_run', downgrade: 'off', notices: 'off', trial: 'on', keep: 'off', planHoldShopify: 'off' },
  summary: {
    byPlan: { free: 1, plus: 1, pro: 0, max: 1, none: 0 }, byStatus: { trialing: 1, active: 1, past_due: 0, failed_to_free: 1, cancelled: 0, free: 0, none: 0 },
    cancelling: 0, planHeld: 1, mrrMinor: 99900, mrrTestMinor: 0, paidThisMonthMinor: 99900, paidThisMonthTestMinor: 0,
    failedCharges7d: 2, trialsEnding7d: 1, paidStartNext7d: 2, billingDayMerchants: 2, upcomingPaidStarts: {}, computing: 0, testFlagged: 0,
  },
  merchants: [
    { tenantId: A, name: 'Nile Threads', plan: 'plus', status: 'active', interval: 'month', mode: 'live', amountMinor: 99900,
      nextRenewal: '2026-12-20T08:00:00Z', paidStartDate: '2026-12-10', cardOnFile: true, card: { brand: 'Visa', last4: '4242', mode: 'live' },
      lastCharge: { kind: 'first', status: 'succeeded', mode: 'live', amountMinor: 99900, at: new Date().toISOString() },
      usage: { pieces: { used: 120, limit: 500 }, users: { used: 2, limit: 3 }, locations: { used: 1, limit: 1 } },
      planHeld: true, planHeldPieces: 3 },
    { tenantId: B, name: 'Cairo Kicks', plan: 'max', status: 'trialing', interval: 'month', paidStartDate: '2026-12-10',
      trialEndsAt: '2026-12-09T22:00:00Z', cardOnFile: false },
    { tenantId: C, name: 'Delta Home', plan: 'free', status: 'failed_to_free', interval: 'month', paidStartDate: '2026-12-14',
      cardOnFile: false, lastCharge: { kind: 'renewal', status: 'declined', mode: 'live', amountMinor: 99900, code: '51' },
      receivingStopped: true },
  ],
}

beforeEach(() => { calls.length = 0 })
afterEach(() => vi.unstubAllGlobals())

describe('Subscriptions', () => {
  test('egp formats piastres', () => {
    expect(egp(99900)).toBe('EGP 999')
    expect(egp(8325050)).toBe('EGP 83,250.50')
    expect(egp(null)).toBe('—')
  })

  test('tiles, rows, filters, billing day — read-only', async () => {
    window.history.replaceState(null, '', '/subscriptions')
    stub({ 'GET /auth/session': SESSION, 'GET /subscriptions': () => ({ status: 200, body: PAGE }) })
    render(<AdminApp />)
    const tiles = await screen.findByRole('list', { name: 'Subscription tiles' })
    expect(within(tiles).getByRole('listitem', { name: 'MRR' })).toHaveTextContent('EGP 999')
    expect(within(tiles).getByRole('listitem', { name: 'Failed charges (7 days)' })).toHaveTextContent('2')
    expect(within(tiles).getByRole('listitem', { name: 'Paid start (7 days)' })).toHaveTextContent('2 on billing day')
    expect(screen.getByText('Nile Threads').closest('tr')).toHaveTextContent('yes · Visa ••4242')
    expect(screen.getByText('Nile Threads').closest('tr')).toHaveTextContent('3 plan-held')
    expect(screen.getByText('Nile Threads').closest('tr')).toHaveTextContent('120 / 500')
    expect(screen.getByText('Delta Home').closest('tr')).toHaveTextContent('declined (51)')
    expect(screen.getByText('Delta Home').closest('tr')).toHaveTextContent('receiving stopped')
    expect(screen.getByText('3 merchant(s)')).toBeInTheDocument()

    await userEvent.selectOptions(screen.getByRole('combobox', { name: 'Status' }), 'trialing')
    expect(screen.getByText('1 merchant(s)')).toBeInTheDocument()
    expect(screen.getByText('Cairo Kicks')).toBeInTheDocument()
    await userEvent.selectOptions(screen.getByRole('combobox', { name: 'Status' }), 'all')
    await userEvent.click(screen.getByRole('checkbox', { name: /Billing day only/ }))
    expect(screen.getByText('2 merchant(s)')).toBeInTheDocument()
    expect(screen.queryByText('Delta Home')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /cancel|refund|charge|change plan/i })).not.toBeInTheDocument()
    expect(calls.filter((c) => !c.startsWith('GET '))).toHaveLength(0)
  })

  test('the merchant record: Billing loads only when opened', async () => {
    window.history.replaceState(null, '', `/record/merchant/${A}/${A}`)
    stub({
      'GET /auth/session': SESSION,
      [`GET /records/merchant/${A}/${A}`]: () => ({ status: 200, body: { type: 'merchant', tenantId: A, view: { name: 'Nile Threads' } } }),
      [`GET /merchants/${A}/flags`]: () => ({ status: 200, body: { isTest: false, ignoreInHealth: false } }),
      [`GET /snapshot/${A}`]: () => ({ status: 200, body: { computedAt: new Date().toISOString(), tier: 'active' } }),
      [`GET /merchants/${A}/billing`]: () => ({ status: 200, body: {
        runningMode: 'live', paidStartDate: '2026-12-10',
        core: { subscription: { planCode: 'plus', interval: 'month', state: 'active', mode: 'live' } },
        usage: { effectivePlan: 'plus', source: 'subscription', pieces: 120, piecesLimit: 500, users: 2, locations: 1 },
        attempts: [{ createdAt: '2026-12-01T10:00:00Z', kind: 'first', status: 'succeeded', amountMinor: 99900, mode: 'live' }],
        receipts: [{ number: 'TRC-2026-000001', paidAt: '2026-12-01T10:00:00Z', amountMinor: 99900, sendStatus: 'sent' }],
        notices: [{ createdAt: '2026-12-03T10:00:00Z', kind: 'trial_reminder', key: 'T7:2026-12-10', sendStatus: 'failed', sendAttempts: 11, lastError: 'QUOTA 550' }],
        cards: [], periods: [], keepRuns: [], planHoldSyncs: [], webhooks: [],
        timeline: [{ at: '2026-12-01T10:00:00Z', type: 'first_payment_succeeded', actor: 'system', details: { plan_code: 'plus' } }],
      } }),
    })
    render(<AdminApp />)
    const billing = await screen.findByText('Billing', { selector: 'summary' })
    expect(calls).not.toContain(`GET /merchants/${A}/billing`)
    await userEvent.click(billing)
    expect(await screen.findByText('TRC-2026-000001')).toBeInTheDocument()
    expect(screen.getByRole('region', { name: 'Notices sent' })).toHaveTextContent('failed (QUOTA 550)')
    expect(screen.getByRole('region', { name: 'Timeline' })).toHaveTextContent('plan code: plus')
    expect(calls.filter((c) => c === `GET /merchants/${A}/billing`)).toHaveLength(1)
  })

  test('Health shows the Billing section and the billing alert titles', async () => {
    window.history.replaceState(null, '', '/health')
    stub({
      'GET /auth/session': SESSION,
      'GET /health': () => ({ status: 200, body: {
        asOf: new Date().toISOString(), alertsEnabled: true, platform: null, tenants: [], ignored: [],
        tiles: [{ key: 'billing', label: 'Billing (Kashier live)', level: 'red', lines: ['0 webhook(s) in 24 h · 0 failed read-back', '1 billing alert(s)'] }],
        alerts: [{ rule: 'billing_charge_stuck', tenantId: A, tenantName: 'Nile Threads', firing: true,
          firstFiredAt: new Date().toISOString(), lastSeenAt: new Date().toISOString(), numbers: { needs_review: 1 } }],
        billing: { switches: PAGE.switches, level: 'red', merchants: 3, withFacts: 3, testFlagged: 0,
          rules: [{ rule: 'billing_charge_stuck', title: 'Billing charge stuck', firing: [{ tenantId: A, tenantName: 'Nile Threads', numbers: { needs_review: 1 } }] },
            { rule: 'billing_failed_charges_spike', title: 'Spike of failed charges', firing: [] }] },
      } }),
    })
    render(<AdminApp />)
    const section = await screen.findByRole('region', { name: 'Billing' })
    expect(section).toHaveTextContent('Billing charge stuck')
    expect(section).toHaveTextContent('needs review: 1')
    expect(section).toHaveTextContent('3 of 3 merchant(s) checked')
    expect(screen.getByRole('region', { name: 'Founder alerts' })).toHaveTextContent('A billing charge with no outcome')
  })

  test('Health › Billing: renewals in dry run → the info line; none when charging', async () => {
    const health = (info?: string[]) => ({ status: 200, body: {
      asOf: new Date().toISOString(), alertsEnabled: true, platform: null, tenants: [], ignored: [], alerts: [], tiles: [],
      billing: { switches: { ...PAGE.switches, renewals: info ? 'dry_run' : 'on' }, ...(info ? { info } : {}), level: 'green',
        merchants: 1, withFacts: 1, testFlagged: 0,
        rules: [{ rule: 'billing_renewal_not_attempted', title: 'Renewal due but not attempted', firing: [] }] },
    } })
    window.history.replaceState(null, '', '/health')
    stub({ 'GET /auth/session': SESSION, 'GET /health': () => health(['Renewals in dry run — not charging']) })
    const { unmount } = render(<AdminApp />)
    const section = await screen.findByRole('region', { name: 'Billing' })
    expect(within(section).getByRole('note')).toHaveTextContent('Renewals in dry run — not charging')
    unmount()
    vi.unstubAllGlobals()
    stub({ 'GET /auth/session': SESSION, 'GET /health': () => health() })
    render(<AdminApp />)
    const again = await screen.findByRole('region', { name: 'Billing' })
    expect(within(again).queryByRole('note')).not.toBeInTheDocument()
  })
})
