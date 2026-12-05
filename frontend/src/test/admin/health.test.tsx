import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import AdminApp from '../../admin/AdminApp'

// Super admin A3b — Health: tiles with their level, needs-attention rows (stall / poll / disconnected store /
// unavailable), founder alerts (firing + resolved), ignored merchants collapsed, the database / jobs block.

type Reply = { status: number; body?: unknown }
function stub(routes: Record<string, () => Reply>) {
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const method = init?.method ?? 'GET'
    const path = url.replace(/^\/admin-api/, '').split('?')[0]
    const r = routes[`${method} ${path}`]?.() ?? { status: 404 }
    return new Response(r.body === undefined ? '' : JSON.stringify(r.body), { status: r.status })
  }))
}

const T1 = 'a1a1a1a1-0000-4000-8000-0000000000a1'
const T2 = 'b2b2b2b2-0000-4000-8000-0000000000b2'
const PAGE = {
  asOf: '2026-12-05T10:00:00Z', alertsEnabled: true,
  tiles: [
    { key: 'shopify', label: 'Shopify webhooks', level: 'red', lines: ['6 of 7 processed in the last hour', '1 merchant(s) stalled > 5 min'] },
    { key: 'bosta', label: 'Bosta webhooks + polling', level: 'amber', lines: ['1 error(s)', '0 merchant(s) polled > 30 min ago'] },
    { key: 'jobs', label: 'Background jobs', level: 'green', lines: ['1 server(s) · heartbeat 4 s ago', '0 failed in 15 min · 0 in 24 h'] },
    { key: 'database', label: 'Database', level: 'grey', lines: ['Not available', ''] },
  ],
  tenants: [
    { tenantId: T1, name: 'Nile Threads', level: 'red',
      shopify: { level: 'red', received15m: 2, processed15m: 1, received1h: 3, processed1h: 2, failed1h: 0, oldestUnprocessedMinutes: 9 },
      bosta: { level: 'amber', account: true, keyRejected: false, pollNeeded: true, minutesSincePoll: 20, errors1h: 1 },
      disconnectedStores: [{ shopDomain: 'old.myshopify.com', webhooksLastHour: 2 }] },
    { tenantId: T2, name: 'Broken Co', level: 'grey', unavailable: true },
  ],
  ignored: [{ tenantId: 'c3', name: 'The Snouts' }],
  alerts: [
    { rule: 'webhook_stall', tenantId: T1, tenantName: 'Nile Threads', firing: true, firstFiredAt: new Date().toISOString(),
      lastSeenAt: new Date().toISOString(), numbers: { oldest_unprocessed_minutes: 9, threshold_minutes: 5 } },
    { rule: 'failed_jobs', firing: false, firstFiredAt: new Date().toISOString(), lastSeenAt: new Date().toISOString(),
      resolvedAt: new Date().toISOString(), numbers: { failed_last_15m: 12 } },
  ],
  platform: { db_size_bytes: 3 * 1024 ** 3, max_connections: 100, connections_by_state: { active: 3, idle: 9 },
    longest_active_query_seconds: 2, oldest_idle_in_transaction_seconds: null, statements: null,
    jobrunr: { servers: 1, jobs_by_state: { SUCCEEDED: 40, FAILED: 2 }, top_failing: [{ signature: 'com.x.Foo.run', count: 2 }] } },
}

beforeEach(() => window.history.replaceState(null, '', '/health'))
afterEach(() => vi.unstubAllGlobals())

describe('Health', () => {
  test('tiles, attention, alerts, ignored, platform', async () => {
    stub({
      'GET /auth/session': () => ({ status: 200, body: { email: 'a@founders.test', stage: 'full', steppedUp: false } }),
      'GET /health': () => ({ status: 200, body: PAGE }),
    })
    render(<AdminApp />)
    const tiles = await screen.findByRole('list', { name: 'Health tiles' })
    expect(within(tiles).getByRole('listitem', { name: 'Shopify webhooks' })).toHaveTextContent('Problem')
    expect(within(tiles).getByRole('listitem', { name: 'Bosta webhooks + polling' })).toHaveTextContent('Watch')
    expect(within(tiles).getByRole('listitem', { name: 'Database' })).toHaveTextContent('Unknown')
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Health')

    const att = screen.getByRole('region', { name: 'Needs attention' })
    expect(att).toHaveTextContent('Shopify webhook waiting 9 min')
    expect(att).toHaveTextContent('Bosta last polled 20 min ago')
    expect(att).toHaveTextContent('old.myshopify.com disconnected but sent 2 webhook(s) in the last hour')
    expect(att).toHaveTextContent('Couldn’t be checked')

    const al = screen.getByRole('region', { name: 'Founder alerts' })
    expect(al).toHaveTextContent('Shopify webhooks stalled (> 5 min)')
    expect(al).toHaveTextContent('Firing')
    expect(al).toHaveTextContent('oldest unprocessed minutes: 9')
    expect(al).not.toHaveTextContent('threshold')
    expect(al).toHaveTextContent('Resolved')
    expect(al).toHaveTextContent('E-mails on')

    expect(screen.getByText('1 merchant(s) ignored in health checks')).toBeInTheDocument()
    expect(screen.getByText('3.0 GB')).toBeInTheDocument()
    expect(screen.getByText('com.x.Foo.run × 2')).toBeInTheDocument()
  })
})
