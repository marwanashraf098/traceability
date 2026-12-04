import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { Route, Routes } from 'react-router-dom'
import SettingsPage from '../pages/settings/SettingsPage'
import { resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'

// Kashier S7a — Settings › Billing plan changes for an ACTIVE subscription: the plan cards (Upgrade / Switch at
// renewal / Cancel), each dialog showing the server's exact charge or date, the upgrade sending back the amount it
// showed, and the scheduled-change / cancel banners with Undo. Plan changes off (404) → no panel at all.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

const PERIOD_END = '2026-12-24T08:00:00Z'

function fakeResponse(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
  })
}

const PLANS = [
  { code: 'plus', interval: 'month', amountMinor: 99900, limits: { pieces: 1000, users: 2, locations: 1 },
    features: { analytics: false, bazar_pos: false, returns_portal: true } },
  { code: 'pro', interval: 'month', amountMinor: 119900, limits: { pieces: 5000, users: 5, locations: 3 },
    features: { analytics: true, bazar_pos: true, returns_portal: true } },
  { code: 'max', interval: 'month', amountMinor: 249900, limits: { pieces: null, users: null, locations: null },
    features: { analytics: true, bazar_pos: true, returns_portal: true } },
  { code: 'plus', interval: 'year', amountMinor: 999000, limits: { pieces: 1000, users: 2, locations: 1 },
    features: { analytics: false, bazar_pos: false, returns_portal: true } },
  { code: 'pro', interval: 'year', amountMinor: 1199000, limits: { pieces: 5000, users: 5, locations: 3 },
    features: { analytics: true, bazar_pos: true, returns_portal: true } },
  { code: 'max', interval: 'year', amountMinor: 2499000, limits: { pieces: null, users: null, locations: null },
    features: { analytics: true, bazar_pos: true, returns_portal: true } },
]

let status: { code: number; body: unknown }
let quotes: Record<string, unknown>
let calls: { url: string; method: string; body?: string }[]

function backend(url: string, opts?: RequestInit) {
  const method = opts?.method ?? 'GET'
  calls.push({ url, method, body: typeof opts?.body === 'string' ? opts.body : undefined })
  if (url.endsWith('/billing')) {
    return fakeResponse({ subscription: { state: 'active', planCode: 'pro', interval: 'month', currentPeriodEnd: PERIOD_END },
      plans: PLANS })
  }
  if (url.endsWith('/billing/plan-change')) return fakeResponse(status.body, status.code)
  const q = url.match(/\/billing\/plan-change\/quote\?plan=(\w+)&interval=(\w+)/)
  if (q) return fakeResponse(quotes[`${q[1]}:${q[2]}`])
  if (url.endsWith('/billing/upgrade')) return fakeResponse({ status: 'upgraded' })
  if (url.endsWith('/billing/scheduled-change') && method === 'POST') return fakeResponse({ status: 'scheduled', effectiveAt: PERIOD_END })
  if (url.endsWith('/billing/scheduled-change') && method === 'DELETE') return fakeResponse({ status: 'scheduled', effectiveAt: PERIOD_END })
  if (url.endsWith('/billing/cancel')) return fakeResponse({ status: 'scheduled', effectiveAt: PERIOD_END })
  if (url.includes('/billing/payments')) return fakeResponse({ payments: [], page: 0, size: 20, hasMore: false })
  return fakeResponse({})
}

beforeEach(() => {
  calls = []
  status = { code: 200, body: { dryRun: false } }
  quotes = {
    'max:month': { kind: 'upgrade', fromPlanCode: 'pro', fromInterval: 'month', planCode: 'max', interval: 'month',
      newPriceMinor: 249900, chargeMinor: 69300, free: false, daysLeft: 16, daysTotal: 30,
      effectiveAt: '2026-12-08T10:00:00Z', periodEnd: PERIOD_END, dryRun: false },
    'plus:month': { kind: 'scheduled', fromPlanCode: 'pro', fromInterval: 'month', planCode: 'plus', interval: 'month',
      newPriceMinor: 99900, chargeMinor: 0, free: true, effectiveAt: PERIOD_END, periodEnd: PERIOD_END, dryRun: false },
    'free:month': { kind: 'cancel', fromPlanCode: 'pro', fromInterval: 'month', chargeMinor: 0, free: true,
      effectiveAt: PERIOD_END, periodEnd: PERIOD_END, dryRun: false },
    'pro:year': { kind: 'upgrade', fromPlanCode: 'pro', fromInterval: 'month', planCode: 'pro', interval: 'year',
      newPriceMinor: 1199000, chargeMinor: 1135000, creditMinor: 63946, free: false, daysLeft: 16, daysTotal: 30,
      effectiveAt: '2026-12-08T10:00:00Z', periodEnd: PERIOD_END, newCycle: true, dryRun: false },
  }
  setAccessToken('test-token-billing-s7a')
  resetCapabilitiesCache()
})

afterEach(() => {
  vi.unstubAllGlobals()
  clearAccessToken()
  resetCapabilitiesCache()
})

function renderSettings() {
  stubFetchWithShellDefaults(vi.fn(backend), { me: { billing: true } })
  return renderWithProviders(
    <Routes><Route path="/settings" element={<SettingsPage />} /></Routes>,
    { initialEntries: ['/settings?tab=billing'] },
  )
}

describe('S7a plan changes', () => {
  test('plan changes off (404) → no panel', async () => {
    status = { code: 404, body: {} }
    renderSettings()
    await screen.findByTestId('billing-current')
    await waitFor(() => expect(calls.some(c => c.url.endsWith('/billing/plan-change'))).toBe(true))
    expect(screen.queryByTestId('billing-plan-change')).toBeNull()
  })

  test('cards: current plan marked; a higher plan says Upgrade, a lower one Switch at renewal', async () => {
    renderSettings()
    const panel = await screen.findByTestId('billing-plan-change')
    expect(within(within(panel).getByTestId('billing-change-pro')).getByText('Current')).toBeTruthy()
    expect(within(within(panel).getByTestId('billing-change-max')).getByRole('button', { name: 'Upgrade' })).toBeTruthy()
    expect(within(within(panel).getByTestId('billing-change-plus')).getByRole('button', { name: 'Switch at renewal' })).toBeTruthy()
  })

  test('upgrade: the dialog shows the exact charge and the POST sends back that amount', async () => {
    const user = userEvent.setup()
    renderSettings()
    const panel = await screen.findByTestId('billing-plan-change')
    await user.click(within(within(panel).getByTestId('billing-change-max')).getByRole('button', { name: 'Upgrade' }))
    const body = await screen.findByTestId('billing-change-dialog-body')
    expect(body.textContent).toContain('EGP 693')
    expect(body.textContent).toContain('16 days')
    expect(body.textContent).toContain('24 December 2026')
    await user.click(within(screen.getByTestId('billing-change-confirm')).getByRole('button'))
    await screen.findByTestId('billing-change-result')
    const post = calls.find(c => c.url.endsWith('/billing/upgrade'))!
    expect(JSON.parse(post.body!)).toEqual({ planCode: 'max', interval: 'month', expectedAmountMinor: 69300 })
    expect(screen.getByTestId('billing-change-result').textContent).toContain('Upgraded')
  })

  test('monthly → yearly: the credit for the unused days is shown, never cash', async () => {
    const user = userEvent.setup()
    renderSettings()
    const panel = await screen.findByTestId('billing-plan-change')
    await user.click(within(panel).getByRole('radio', { name: 'Yearly' }))
    await user.click(within(within(panel).getByTestId('billing-change-pro')).getByRole('button', { name: 'Upgrade' }))
    const body = await screen.findByTestId('billing-change-dialog-body')
    expect(body.textContent).toContain('EGP 11,350')
    expect(body.textContent).toContain('EGP 639')
    expect(body.textContent).toContain('starts today')
  })

  test('downgrade: scheduled for the period end, nothing charged now', async () => {
    const user = userEvent.setup()
    renderSettings()
    const panel = await screen.findByTestId('billing-plan-change')
    await user.click(within(within(panel).getByTestId('billing-change-plus')).getByRole('button', { name: 'Switch at renewal' }))
    const body = await screen.findByTestId('billing-change-dialog-body')
    expect(body.textContent).toContain('24 December 2026')
    expect(body.textContent).toContain('Nothing is charged now')
    await user.click(within(screen.getByTestId('billing-change-confirm')).getByRole('button'))
    await screen.findByTestId('billing-change-result')
    const post = calls.find(c => c.url.endsWith('/billing/scheduled-change') && c.method === 'POST')!
    expect(JSON.parse(post.body!)).toEqual({ planCode: 'plus', interval: 'month' })
    expect(calls.some(c => c.url.endsWith('/billing/upgrade'))).toBe(false)
  })

  test('cancel: the dialog says Free on the period end and no refund', async () => {
    const user = userEvent.setup()
    renderSettings()
    await screen.findByTestId('billing-plan-change')
    await user.click(screen.getByTestId('billing-cancel'))
    const body = await screen.findByTestId('billing-change-dialog-body')
    expect(body.textContent).toContain('24 December 2026')
    expect(body.textContent).toContain("aren't refunded")
    await user.click(within(screen.getByTestId('billing-change-confirm')).getByRole('button'))
    await screen.findByTestId('billing-change-result')
    expect(calls.some(c => c.url.endsWith('/billing/cancel') && c.method === 'POST')).toBe(true)
  })

  test('scheduled banner shows plan, date and price; Undo sends DELETE', async () => {
    status = { code: 200, body: { dryRun: false, scheduled: { planCode: 'plus', interval: 'month',
      effectiveAt: PERIOD_END, amountMinor: 99900 } } }
    const user = userEvent.setup()
    renderSettings()
    const banner = await screen.findByTestId('billing-scheduled-banner')
    expect(banner.textContent).toContain('Plus')
    expect(banner.textContent).toContain('24 December 2026')
    expect(banner.textContent).toContain('999')
    await user.click(within(banner).getByRole('button', { name: 'Undo' }))
    await waitFor(() => expect(calls.some(c => c.url.endsWith('/billing/scheduled-change') && c.method === 'DELETE')).toBe(true))
  })

  test('cancel banner (Shopify uninstall wording) with Undo; no second Cancel link', async () => {
    status = { code: 200, body: { dryRun: false, cancel: { effectiveAt: PERIOD_END, source: 'shopify_uninstall' } } }
    renderSettings()
    const banner = await screen.findByTestId('billing-cancel-banner')
    expect(banner.textContent).toContain('Shopify')
    expect(within(banner).getByRole('button', { name: 'Undo' })).toBeTruthy()
    expect(screen.queryByTestId('billing-cancel')).toBeNull()
  })
})
