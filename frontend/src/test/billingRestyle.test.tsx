import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { Route, Routes } from 'react-router-dom'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import SettingsPage from '../pages/settings/SettingsPage'
import SidebarPlanUsage from '../components/SidebarPlanUsage'
import PlanLimitBar from '../components/PlanLimitBar'
import Layout from '../components/Layout'
import { resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'
import type { Me, PlanUsage } from '../api'

// Billing restyle (2026-12-07) — the allowed behaviour changes: the sidebar pieces card (/me planUsage), the
// over-limit bar listing every dimension (+ the keep link only with a pending boundary), Pay now's result inside the
// past-due panel, the locked note while past due, the plan-changes-off note, the contact line when the store can't
// pay, and Cairo dates on the tab.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

function fakeResponse(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
  })
}

const PLANS = [
  { code: 'plus', interval: 'month', amountMinor: 99900, limits: { pieces: 1000, users: 3, locations: 2 },
    features: { analytics: false, bazar_pos: false } },
  { code: 'pro', interval: 'month', amountMinor: 199900, limits: { pieces: 5000, users: 10, locations: 5 },
    features: { analytics: true, bazar_pos: true } },
]

let overview: Record<string, unknown>
let planChange: { status: number; body: unknown }
let keep: unknown

function backend(url: string, opts?: RequestInit) {
  if (url.endsWith('/billing')) return fakeResponse(overview)
  if (url.endsWith('/billing/plan-change')) return fakeResponse(planChange.body, planChange.status)
  if (url.endsWith('/billing/keep')) return fakeResponse(keep)
  if (url.endsWith('/billing/pay-now') && opts?.method === 'POST') return fakeResponse({ status: 'paid' })
  if (url.includes('/billing/payments')) return fakeResponse({ payments: [], page: 0, size: 20, hasMore: false })
  return fakeResponse({})
}

function renderSettings() {
  stubFetchWithShellDefaults(vi.fn(backend), { me: { billing: true } })
  return renderWithProviders(
    <Routes><Route path="/settings" element={<SettingsPage />} /></Routes>,
    { initialEntries: ['/settings?tab=billing'] },
  )
}

function pastDue(extra: Record<string, unknown> = {}) {
  return {
    subscription: { state: 'past_due', planCode: 'plus', interval: 'month', currentPeriodEnd: '2026-12-02T08:00:00Z',
      amountMinor: 99900 },
    plans: PLANS,
    pastDue: { since: '2026-12-02T08:00:00Z', downgradeAt: '2026-12-04T01:00:00Z', reason: 'declined',
      amountMinor: 99900, card: { brand: 'Visa', last4: '1019' }, canPay: true, processing: false, savedCardTriesLeft: 3,
      ...extra },
  }
}

beforeEach(() => {
  overview = { subscription: { state: 'active', planCode: 'plus', interval: 'month',
    currentPeriodEnd: '2026-12-31T23:30:00Z', amountMinor: 99900 }, plans: PLANS }
  planChange = { status: 200, body: { dryRun: false } }
  keep = { boundary: null }
  setAccessToken('test-token-billing-restyle')
  resetCapabilitiesCache()
})

afterEach(() => {
  vi.unstubAllGlobals()
  clearAccessToken()
  resetCapabilitiesCache()
})

describe('Settings › Billing — the restyle behaviour changes', () => {
  test('r1 Pay now: the result shows INSIDE the past-due panel, under the buttons', async () => {
    overview = pastDue()
    renderSettings()
    const panel = await screen.findByTestId('billing-past-due')
    await userEvent.click(within(panel).getByTestId('billing-pay-now').querySelector('button')!)
    const result = await within(panel).findByTestId('billing-pay-result')
    expect(result).toHaveTextContent('your subscription is active again')
    expect(screen.getAllByTestId('billing-pay-result')).toHaveLength(1)
  })

  test('r2 past due: the plan cards are replaced by the locked note; no cancel row', async () => {
    overview = pastDue()
    renderSettings()
    expect(await screen.findByTestId('billing-plan-locked'))
      .toHaveTextContent('You can change or cancel your plan once this payment is made.')
    expect(screen.queryByTestId('billing-plan-change')).toBeNull()
    expect(screen.queryByTestId('billing-plan-plus')).toBeNull()
    expect(screen.queryByTestId('billing-cancel')).toBeNull()
    expect(screen.getByTestId('billing-rules-note')).toHaveTextContent('Prices include VAT.')
  })

  test('r3 active, plan changes off (404): the note with the phone number; no plan cards', async () => {
    planChange = { status: 404, body: {} }
    renderSettings()
    const note = await screen.findByTestId('billing-plan-changes-off')
    expect(note).toHaveTextContent("Plan changes aren't available right now. Contact us on +20 122 165 0074")
    expect(screen.queryByTestId('billing-plan-change')).toBeNull()
    expect(screen.queryByTestId('billing-plan-locked')).toBeNull()
    expect(screen.getByTestId('billing-rules-note')).toHaveTextContent('Prices include VAT.')
  })

  test('r4 active with plan changes on: no plan-changes-off note, cards + cancel row', async () => {
    renderSettings()
    expect(await screen.findByTestId('billing-plan-change')).toBeInTheDocument()
    expect(screen.queryByTestId('billing-plan-changes-off')).toBeNull()
    expect(screen.getByTestId('billing-cancel')).toBeInTheDocument()
  })

  test('r5 declined but canPay false: the contact line (with the phone) shows; no pay buttons', async () => {
    overview = pastDue({ canPay: false })
    renderSettings()
    const panel = await screen.findByTestId('billing-past-due')
    expect(within(panel).getByTestId('billing-past-due-contact')).toHaveTextContent('Contact us')
    expect(within(panel).getByTestId('billing-past-due-contact')).toHaveTextContent('+20 122 165 0074')
    expect(within(panel).queryByTestId('billing-pay-now')).toBeNull()
  })

  test('r6 declined and canPay: no contact line', async () => {
    overview = pastDue()
    renderSettings()
    const panel = await screen.findByTestId('billing-past-due')
    expect(within(panel).queryByTestId('billing-past-due-contact')).toBeNull()
  })

  test('r7 dates are Cairo days with a long month: 23:30 UTC on 31 Dec renews "1 January 2027"', async () => {
    renderSettings()
    const card = await screen.findByTestId('billing-current')
    expect(card).toHaveTextContent('1 January 2027')
    expect(card).not.toHaveTextContent('31 December')
    expect(screen.getByTestId('billing-current-price')).toHaveTextContent('Monthly · EGP 999 / month')
  })

  test('r8 usage notes: "At your limit" at the limit, "N over your plan" past it', async () => {
    overview = { ...overview, usage: { source: 'subscription', planCode: 'plus',
      pieces: { used: 1000, limit: 1000 }, users: { used: 5, limit: 3 }, locations: { used: 1, limit: 2 } } }
    renderSettings()
    expect(await screen.findByTestId('billing-usage-pieces-note')).toHaveTextContent('At your limit')
    expect(screen.getByTestId('billing-usage-users-note')).toHaveTextContent('2 over your plan')
    expect(screen.queryByTestId('billing-usage-locations-note')).toBeNull()
  })

  // Review (2026-12-07): the saved card always shows for active / past_due; Change card only with cardUpdate.
  const CARD = { brand: 'Visa', last4: '1019', expMonth: 9, expYear: 2029, expiringSoon: false }

  test('r9 a saved card without cardUpdate: the Payment method card shows (active and past_due), no Change card', async () => {
    overview = { ...overview, card: CARD }
    const { unmount } = renderSettings()
    const card = await screen.findByTestId('billing-payment-method')
    expect(card).toHaveTextContent('Visa •••• 1019')
    expect(card).toHaveTextContent('09/2029')
    expect(within(card).queryByTestId('billing-change-card')).toBeNull()
    unmount()

    overview = { ...pastDue(), card: CARD }
    renderSettings()
    const pd = await screen.findByTestId('billing-payment-method')
    expect(pd).toHaveTextContent('Visa •••• 1019')
    expect(within(pd).queryByTestId('billing-change-card')).toBeNull()
  })

  test('r10 a saved card with cardUpdate: the Change card button too; no card and no cardUpdate: no section', async () => {
    overview = { ...overview, card: CARD, cardUpdate: { available: true, processing: false, amountMinor: 100 } }
    const { unmount } = renderSettings()
    const card = await screen.findByTestId('billing-payment-method')
    expect(within(card).getByTestId('billing-change-card')).toBeInTheDocument()
    unmount()

    overview = { subscription: { state: 'free', planCode: 'free' }, plans: PLANS, card: CARD }
    renderSettings()
    await screen.findByTestId('billing-current')
    expect(screen.queryByTestId('billing-payment-method')).toBeNull()   // a card on Free: not shown
  })

  test('r11 Free: no status pill next to "Free"; active keeps its pill', async () => {
    const active = overview
    overview = { subscription: { state: 'free', planCode: 'free' }, plans: PLANS }
    const { unmount } = renderSettings()
    const current = await screen.findByTestId('billing-current')
    expect(within(current).getAllByText('Free')).toHaveLength(1)
    unmount()

    overview = active
    renderSettings()
    expect(within(await screen.findByTestId('billing-current')).getByText('Active')).toBeInTheDocument()
  })
})

function me(usage: PlanUsage | undefined, role: Me['role'] = 'owner'): Me {
  return { name: 'O', email: null, role, planUsage: usage }
}

describe('sidebar pieces card', () => {
  const usage = (used: number, limit: number | null, extra: Partial<PlanUsage> = {}): PlanUsage =>
    ({ planCode: 'plus', state: 'subscription', pieces: { used, limit }, trialDaysLeft: null, ...extra })

  test('s1 normal (< 80 %): plan, "used / limit", a bar, no right label, no call to action', () => {
    renderWithProviders(<SidebarPlanUsage me={me(usage(250, 1000))} collapsed={false} />)
    const card = screen.getByTestId('sidebar-plan-usage')
    expect(card).toHaveAttribute('href', '/settings?tab=billing')
    expect(card).toHaveAttribute('aria-label', 'Pieces used on Plus, open Billing')
    expect(card).toHaveTextContent('Plus plan')
    expect(screen.getByTestId('sidebar-plan-usage-count')).toHaveTextContent('250 / 1,000')
    expect(within(card).getByRole('progressbar')).toBeInTheDocument()
    expect(screen.queryByTestId('sidebar-plan-usage-right')).toBeNull()
    expect(card).not.toHaveTextContent('→')
  })

  test('s2 ≥ 80 %: amber percentage + "See plans →"', () => {
    renderWithProviders(<SidebarPlanUsage me={me(usage(880, 1000))} collapsed={false} />)
    const card = screen.getByTestId('sidebar-plan-usage')
    expect(card).toHaveAttribute('data-tone', 'amber')
    expect(screen.getByTestId('sidebar-plan-usage-right')).toHaveTextContent('88%')
    expect(card).toHaveTextContent('See plans →')
    expect(card).toHaveAttribute('aria-label', 'Pieces near the Plus limit, open Billing')
  })

  test('s3 ≥ 100 %: "Limit reached" + "Upgrade plan →"', () => {
    renderWithProviders(<SidebarPlanUsage me={me(usage(150, 150, { planCode: 'free', state: 'free' }))} collapsed={false} />)
    const card = screen.getByTestId('sidebar-plan-usage')
    expect(card).toHaveAttribute('data-tone', 'red')
    expect(screen.getByTestId('sidebar-plan-usage-right')).toHaveTextContent('Limit reached')
    expect(card).toHaveTextContent('Upgrade plan →')
    expect(card).toHaveAttribute('aria-label', 'Pieces limit reached on Free, open Billing')
  })

  test('s4 trial: "Max · free trial", days left, "N · unlimited", no bar, "Choose a plan →"', () => {
    renderWithProviders(<SidebarPlanUsage collapsed={false}
      me={me(usage(212, null, { planCode: 'max', state: 'trial', trialDaysLeft: 3 }))} />)
    const card = screen.getByTestId('sidebar-plan-usage')
    expect(card).toHaveTextContent('Max · free trial')
    expect(screen.getByTestId('sidebar-plan-usage-right')).toHaveTextContent('3 days left')
    expect(screen.getByTestId('sidebar-plan-usage-count')).toHaveTextContent('212 · unlimited')
    expect(within(card).queryByRole('progressbar')).toBeNull()
    expect(card).toHaveTextContent('Choose a plan →')
    expect(card).toHaveAttribute('aria-label', 'Max free trial, 3 days left, open Billing')
  })

  test('s5 Max (paid): "N · unlimited", no bar, no call to action', () => {
    renderWithProviders(<SidebarPlanUsage me={me(usage(5000, null, { planCode: 'max' }))} collapsed={false} />)
    const card = screen.getByTestId('sidebar-plan-usage')
    expect(screen.getByTestId('sidebar-plan-usage-count')).toHaveTextContent('5,000 · unlimited')
    expect(within(card).queryByRole('progressbar')).toBeNull()
    expect(card).not.toHaveTextContent('→')
  })

  test('s6 absent when billing does not apply (no planUsage) and for a worker', () => {
    const { unmount } = renderWithProviders(<SidebarPlanUsage me={me(undefined)} collapsed={false} />)
    expect(screen.queryByTestId('sidebar-plan-usage')).toBeNull()
    unmount()
    renderWithProviders(<SidebarPlanUsage me={me(usage(880, 1000), 'worker')} collapsed={false} />)
    expect(screen.queryByTestId('sidebar-plan-usage')).toBeNull()
  })

  test('s7 a manager sees it; collapsed rail: the ring with the percentage, same link', () => {
    renderWithProviders(<SidebarPlanUsage me={me(usage(950, 1000), 'manager')} collapsed />)
    const ring = screen.getByTestId('sidebar-plan-usage-ring')
    expect(ring).toHaveAttribute('href', '/settings?tab=billing')
    expect(ring).toHaveTextContent('95%')
    expect(ring).toHaveAttribute('aria-label', 'Pieces 95 percent used, open Billing')
  })

  test('s8 in the shell: an owner gets it from /me; a worker does not', async () => {
    const shellMe = (role: string) => ({ name: 'O', role, planUsage: usage(880, 1000) })
    stubFetchWithShellDefaults(vi.fn(backend), { me: shellMe('owner') })
    const { unmount } = renderWithProviders(<Layout><p>page</p></Layout>, { initialEntries: ['/overview'] })
    expect(await screen.findByTestId('sidebar-plan-usage')).toBeInTheDocument()
    unmount()
    stubFetchWithShellDefaults(vi.fn(backend), { me: shellMe('worker') })
    renderWithProviders(<Layout><p>page</p></Layout>, { initialEntries: ['/overview'] })
    await screen.findAllByText('O')
    expect(screen.queryByTestId('sidebar-plan-usage')).toBeNull()
  })
})

describe('over-limit bar', () => {
  const restricted = (): Me => ({ name: 'O', email: null, role: 'owner', planLimitNotice: {
    kind: 'restricted', dimension: 'users', used: 5, limit: 1, planCode: 'free',
    over: [{ dimension: 'users', used: 5, limit: 1 }, { dimension: 'locations', used: 7, limit: 1 }] } })

  test('b1 lists every dimension over; Upgrade → #plans; no keep link without a pending boundary', async () => {
    const fetchMock = vi.fn(backend)
    stubFetchWithShellDefaults(fetchMock)
    renderWithProviders(<PlanLimitBar me={restricted()} />)
    const bar = screen.getByTestId('plan-limit-bar')
    expect(screen.getByTestId('plan-limit-bar-dims')).toHaveTextContent('Users 5 of 1 · Locations 7 of 1')
    expect(bar).toHaveTextContent("You're over the Free plan's limits.")
    expect(screen.getByTestId('plan-limit-bar-link')).toHaveAttribute('href', '/settings?tab=billing#plans')
    await waitFor(() => expect(fetchMock.mock.calls.some(c => String(c[0]).endsWith('/billing/keep'))).toBe(true))
    await new Promise(r => setTimeout(r, 20))   // let the keep answer render
    expect(screen.queryByTestId('plan-limit-bar-keep')).toBeNull()
  })

  test('b2 a pending keep boundary adds "Choose what to keep" → #keep', async () => {
    keep = { boundary: { trigger: 'past_due_free', key: 'k', at: '2026-12-10T01:00:00Z', planCode: 'free' } }
    stubFetchWithShellDefaults(vi.fn(backend))
    renderWithProviders(<PlanLimitBar me={restricted()} />)
    const link = await screen.findByTestId('plan-limit-bar-keep')
    expect(link).toHaveTextContent('Choose what to keep')
    expect(link).toHaveAttribute('href', '/settings?tab=billing#keep')
  })
})
