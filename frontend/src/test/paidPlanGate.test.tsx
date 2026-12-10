import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { act, screen, waitFor, within } from '@testing-library/react'
import { renderWithProviders } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { Route, Routes } from 'react-router-dom'
import SettingsPage from '../pages/settings/SettingsPage'
import FreeGateHost, { resetFreeGateCache } from '../components/freegate/FreeGateHost'
import { resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'
import { FREE_GATE_EVENT, type FreeGateOwnerView } from '../api'

// Paid plan gate (2026-12-10) — the screens; the server is the guard (PaidPlanGateHttpAppUserTest).
//   f1 Settings › Billing plan cards: "Doesn't fit your store — you have <only the missed limits>" and the smallest
//      fitting plan's "Fits your store"; no badge without usage
//   f2 a plan that doesn't fit asks first: "Choose Pro instead" checks out Pro; "Continue with Plus" checks out Plus;
//      a fitting plan goes straight through
//   f3 active store, Change plan: the same badges + the confirm before the quote
//   g1 paid gate owner screen: "Choose what to keep on Plus", users picked up to the limit (PUT /free-gate/users),
//      the box of a user past the limit disabled
//   g2 upgrades unavailable → the skip panel says WhatsApp +20 122 165 0074, no pay buttons
//   g3 upgrades available → the smallest fitting plan with the existing upgrade flow (quote, then upgrade with that
//      amount); a plan that doesn't fit asks first
//   g4 Pro gate: locations picked up to the limit (main locked)
//   g5 Arabic title

let role: 'owner' | 'manager' | 'worker' = 'owner'
vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => role) }
})

const PLANS = [
  { code: 'plus', interval: 'month', amountMinor: 99900, limits: { pieces: 1000, users: 2, locations: 1 },
    features: { analytics: false, bazar_pos: false, returns_portal: true } },
  { code: 'pro', interval: 'month', amountMinor: 199900, limits: { pieces: 5000, users: 5, locations: 3 },
    features: { analytics: true, bazar_pos: true, returns_portal: true } },
  { code: 'max', interval: 'month', amountMinor: 399900, limits: { pieces: null, users: null, locations: null },
    features: { analytics: true, bazar_pos: true, returns_portal: true } },
]

const USAGE = { planCode: null, source: 'unlimited', pieces: { used: 1200, limit: null },
  users: { used: 3, limit: null }, locations: { used: 1, limit: null } }

function fakeResponse(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
    clone() { return fakeResponse(data, status) },
  })
}

type Call = { method: string; path: string; body: unknown }
let calls: Call[] = []
const assign = vi.fn()

beforeEach(() => {
  role = 'owner'
  calls = []
  assign.mockReset()
  resetFreeGateCache()
  resetCapabilitiesCache()
  setAccessToken('test-token-paid-gate')
})

afterEach(() => {
  vi.unstubAllGlobals()
  clearAccessToken()
  resetCapabilitiesCache()
})

function stubLocation() {
  vi.stubGlobal('location', { ...window.location, assign, pathname: window.location.pathname,
    search: window.location.search, hash: window.location.hash })
}

function renderBilling(billing: unknown, extra: (path: string, method: string) => unknown = () => undefined) {
  stubLocation()
  stubFetchWithShellDefaults(vi.fn((url: string, opts?: RequestInit) => {
    const path = url.replace(/^\/api\/v1/, '').split('?')[0]
    const method = (opts?.method ?? 'GET').toUpperCase()
    calls.push({ method, path: url.replace(/^\/api\/v1/, ''), body: opts?.body ? JSON.parse(String(opts.body)) : undefined })
    const e = extra(path, method)
    if (e !== undefined) return fakeResponse(e)
    if (path === '/billing') return fakeResponse(billing)
    if (path === '/billing/checkout') {
      return fakeResponse({ attemptId: 'a1', redirectUrl: 'https://payments.kashier.io/session/x', reused: false })
    }
    if (path.startsWith('/billing/payments')) return fakeResponse({ payments: [], page: 0, size: 20, hasMore: false })
    return fakeResponse({})
  }), { me: { billing: true } })
  return renderWithProviders(
    <Routes><Route path="/settings" element={<SettingsPage />} /></Routes>,
    { initialEntries: ['/settings?tab=billing'] },
  )
}

describe('plans screen', () => {
  test('f1 fit badges: only the missed limits; the smallest fitting plan "Fits your store"', async () => {
    renderBilling({ subscription: { state: 'free', planCode: 'free' }, plans: PLANS, usage: USAGE })
    const plus = await screen.findByTestId('billing-plan-plus')
    expect(within(plus).getByTestId('billing-plan-plus-nofit'))
      .toHaveTextContent("Doesn't fit your store — you have 3 users, 1200 pieces")
    expect(within(plus).getByTestId('billing-plan-plus-nofit')).not.toHaveTextContent('location')
    expect(within(screen.getByTestId('billing-plan-pro')).getByTestId('billing-plan-pro-fits'))
      .toHaveTextContent('Fits your store')
    expect(within(screen.getByTestId('billing-plan-max')).queryByTestId('billing-plan-max-fits')).toBeNull()
    expect(within(screen.getByTestId('billing-plan-max')).queryByTestId('billing-plan-max-nofit')).toBeNull()
  })

  test('f1 no usage block → no badges', async () => {
    renderBilling({ subscription: { state: 'free', planCode: 'free' }, plans: PLANS })
    await screen.findByTestId('billing-plan-plus')
    expect(screen.queryByTestId('billing-plan-plus-nofit')).toBeNull()
    expect(screen.queryByTestId('billing-plan-pro-fits')).toBeNull()
  })

  test('f2 a plan that does not fit asks first; Choose Pro instead / Continue with Plus', async () => {
    const user = userEvent.setup()
    renderBilling({ subscription: { state: 'free', planCode: 'free' }, plans: PLANS, usage: USAGE })
    const plus = await screen.findByTestId('billing-plan-plus')
    await user.click(within(plus).getByRole('button', { name: 'Subscribe' }))
    const dialog = await screen.findByTestId('plan-fit-confirm')
    expect(dialog).toHaveTextContent(
      "Plus allows 1000 pieces, 2 users and 1 locations. After paying you'll choose what to keep; the rest is put aside.")
    expect(calls.some(c => c.path === '/billing/checkout')).toBe(false)
    await user.click(within(dialog).getByRole('button', { name: 'Choose Pro instead' }))
    await waitFor(() => expect(calls.find(c => c.path === '/billing/checkout')?.body)
      .toEqual({ planCode: 'pro', interval: 'month' }))
    expect(screen.queryByTestId('plan-fit-confirm')).toBeNull()
  })

  test('f2 Continue with Plus checks out Plus; a fitting plan goes straight through', async () => {
    const user = userEvent.setup()
    renderBilling({ subscription: { state: 'free', planCode: 'free' }, plans: PLANS, usage: USAGE })
    const plus = await screen.findByTestId('billing-plan-plus')
    await user.click(within(plus).getByRole('button', { name: 'Subscribe' }))
    await user.click(within(await screen.findByTestId('plan-fit-confirm')).getByRole('button', { name: 'Continue with Plus' }))
    await waitFor(() => expect(calls.find(c => c.path === '/billing/checkout')?.body)
      .toEqual({ planCode: 'plus', interval: 'month' }))
    calls = []
    await waitFor(() => expect(screen.queryByTestId('plan-fit-confirm')).toBeNull())
  })

  test('f2 a fitting plan: no dialog', async () => {
    const user = userEvent.setup()
    renderBilling({ subscription: { state: 'free', planCode: 'free' }, plans: PLANS, usage: USAGE })
    const pro = await screen.findByTestId('billing-plan-pro')
    await user.click(within(pro).getByRole('button', { name: 'Subscribe' }))
    await waitFor(() => expect(calls.find(c => c.path === '/billing/checkout')?.body)
      .toEqual({ planCode: 'pro', interval: 'month' }))
    expect(screen.queryByTestId('plan-fit-confirm')).toBeNull()
  })

  test('f3 active store, Change plan: badges + the confirm before any quote', async () => {
    const user = userEvent.setup()
    const usage = { planCode: 'pro', source: 'subscription', pieces: { used: 1200, limit: 5000 },
      users: { used: 3, limit: 5 }, locations: { used: 1, limit: 3 } }
    renderBilling({ subscription: { state: 'active', planCode: 'pro', interval: 'month', currentPeriodEnd: '2027-01-10T00:00:00Z' },
      plans: PLANS, usage }, (path) => {
      if (path === '/billing/plan-change') return { enabled: true, dryRun: false, scheduled: null, cancel: null }
      if (path === '/billing/plan-change/quote') {
        return { kind: 'scheduled', fromPlanCode: 'pro', fromInterval: 'month', planCode: 'plus', interval: 'month',
          newPriceMinor: 99900, chargeMinor: 0, free: false, effectiveAt: '2027-01-10T00:00:00Z' }
      }
      return undefined
    })
    const plus = await screen.findByTestId('billing-change-plus')
    expect(within(plus).getByTestId('billing-change-plus-nofit')).toHaveTextContent('you have 3 users, 1200 pieces')
    expect(within(screen.getByTestId('billing-change-pro')).getByTestId('billing-change-pro-fits')).toBeInTheDocument()
    await user.click(within(plus).getByRole('button'))
    expect(await screen.findByTestId('plan-fit-confirm')).toBeInTheDocument()
    expect(calls.some(c => c.path.startsWith('/billing/plan-change/quote'))).toBe(false)
    await user.click(screen.getByRole('button', { name: 'Continue with Plus' }))
    await waitFor(() => expect(calls.some(c => c.path.startsWith('/billing/plan-change/quote?plan=plus'))).toBe(true))
  })
})

// ── the paid gate screen ──────────────────────────────────────────────────────

function gatePlans() {
  return [
    { code: 'pro', interval: 'month', amountMinor: 199900, limits: { pieces: 5000, users: 5, locations: 3 },
      removes: { users: 0, locations: 0, pieces: 0 }, fits: true },
    { code: 'max', interval: 'month', amountMinor: 399900, limits: { pieces: null, users: null, locations: null },
      removes: { users: 0, locations: 0, pieces: 0 }, fits: true },
  ]
}

function paidView(over: Partial<FreeGateOwnerView> = {}): FreeGateOwnerView {
  return {
    state: 'setup', step: 1, hideAt: '2026-12-17T01:00:00Z', defaultAt: '2026-12-17T01:00:00Z',
    counts: { users: 3, locations: 1, pieces: 1200 }, freeLimits: { users: 2, locations: 1, pieces: 1000 },
    limits: { users: 2, locations: 1, pieces: 1000 }, planCode: 'plus', planInterval: 'month',
    upgradesAvailable: false, canPickUsers: true, canPickLocations: false,
    plans: gatePlans(), recommendedPlan: 'pro',
    users: [
      { id: 'u1', name: 'Mona Owner', role: 'owner', keeps: true, you: true },
      { id: 'u2', name: 'Sam Manager', role: 'manager', keeps: true },
      { id: 'u3', name: 'Walid Worker', role: 'worker', keeps: false },
    ],
    locations: [{ id: 'l1', name: 'Main Warehouse', pieces: 1200, main: true, kept: true }],
    confirm: { keptLocation: 'Main Warehouse', keptLocations: ['Main Warehouse'], sellableKept: 1000, alwaysKept: 0,
               total: 1000, limit: 1000, signedOut: 1, archived: 0, held: 200, fits: true },
    ...over,
  }
}

function renderGate(view: () => FreeGateOwnerView, extra: (m: string, p: string, b: unknown) => unknown = () => undefined) {
  stubLocation()
  vi.stubGlobal('fetch', (url: string, opts?: RequestInit) => {
    const path = url.replace(/^\/api\/v1/, '')
    const method = (opts?.method ?? 'GET').toUpperCase()
    const body = opts?.body ? JSON.parse(String(opts.body)) : undefined
    calls.push({ method, path, body })
    const e = extra(method, path, body)
    if (e !== undefined) return fakeResponse(e)
    if (path === '/me') return fakeResponse({ name: 'Mona', role: 'owner', freeGate: { state: 'setup', planCode: 'plus' } })
    if (path === '/free-gate') return fakeResponse(view())
    return fakeResponse({})
  })
  const r = renderWithProviders(<FreeGateHost><p data-testid="the-page">page</p></FreeGateHost>, { initialEntries: ['/orders'] })
  act(() => { window.dispatchEvent(new Event(FREE_GATE_EVENT)) })
  return r
}

describe('paid gate', () => {
  test('g1 "Choose what to keep on Plus"; users up to the limit', async () => {
    const user = userEvent.setup()
    let v = paidView()
    renderGate(() => v, (m, p, b) => {
      if (m === 'PUT' && p === '/free-gate/users') {
        const ids = (b as { userIds: string[] }).userIds
        v = paidView({ users: v.users.map(u => (u.you ? u : { ...u, keeps: ids.includes(u.id) })) })
        return { userIds: ['u1', ...ids] }
      }
      return undefined
    })
    expect(await screen.findByTestId('free-gate-title')).toHaveTextContent('Choose what to keep on Plus')
    const step = screen.getByTestId('free-gate-step-users')
    expect(step).toHaveTextContent('Plus has 2 users. You always keep access')
    expect(screen.getByTestId('free-gate-users-count')).toHaveTextContent('2 of 2 kept')
    const walid = within(screen.getByTestId('free-gate-user-u3')).getByRole('checkbox')
    expect(walid).toBeDisabled()                                // at the limit
    await user.click(within(screen.getByTestId('free-gate-user-u2')).getByRole('checkbox'))
    await waitFor(() => expect(calls.find(c => c.method === 'PUT' && c.path === '/free-gate/users')?.body)
      .toEqual({ userIds: [] }))
    await waitFor(() => expect(within(screen.getByTestId('free-gate-user-u3')).getByRole('checkbox')).toBeEnabled())
    await user.click(within(screen.getByTestId('free-gate-user-u3')).getByRole('checkbox'))
    await waitFor(() => expect(calls.filter(c => c.method === 'PUT' && c.path === '/free-gate/users').at(-1)?.body)
      .toEqual({ userIds: ['u3'] }))
    expect(screen.queryByTestId('free-gate-users-nudge')).toBeNull()
  })

  test('g2 upgrades unavailable → WhatsApp, no pay buttons', async () => {
    renderGate(() => paidView())
    const skip = await screen.findByTestId('free-gate-skip')
    expect(within(skip).getByTestId('free-gate-skip-whatsapp'))
      .toHaveTextContent('Need a bigger plan? Contact us on WhatsApp +20 122 165 0074')
    expect(screen.queryByTestId('free-gate-skip-pay')).toBeNull()
    expect(screen.queryByTestId('free-gate-topbar-pay')).toBeNull()
    expect(screen.getByTestId('free-gate-topbar')).toHaveTextContent('+20 122 165 0074')
  })

  test('g3 upgrades available → smallest fitting plan via quote + upgrade', async () => {
    const user = userEvent.setup()
    let upgraded = false
    renderGate(() => paidView({ upgradesAvailable: true }), (m, p, b) => {
      if (p.startsWith('/billing/plan-change/quote')) {
        return { kind: 'upgrade', fromPlanCode: 'plus', fromInterval: 'month', planCode: 'pro', interval: 'month',
          newPriceMinor: 199900, chargeMinor: 54321, free: false }
      }
      if (m === 'POST' && p === '/billing/upgrade') {
        expect(b).toEqual({ planCode: 'pro', interval: 'month', expectedAmountMinor: 54321 })
        upgraded = true
        return { status: 'upgraded' }
      }
      if (p === '/me' && upgraded) return { name: 'Mona', role: 'owner' }
      return undefined
    })
    const skip = await screen.findByTestId('free-gate-skip')
    expect(skip).toHaveTextContent('Pro fits your store as it is today — 3 users, 1 locations, 1200 pieces.')
    await user.click(within(skip).getByTestId('free-gate-skip-pay'))
    expect(screen.queryByTestId('plan-fit-confirm')).toBeNull()   // Pro fits: straight to the upgrade
    await waitFor(() => expect(upgraded).toBe(true))
    expect(calls.some(c => c.path === '/billing/checkout')).toBe(false)
    expect(await screen.findByTestId('the-page')).toBeInTheDocument()
  })

  test('g3 a plan in See all plans that does not fit asks first', async () => {
    const user = userEvent.setup()
    const plans = [{ code: 'pro', interval: 'month', amountMinor: 199900, limits: { pieces: 1100, users: 5, locations: 3 },
      removes: { users: 0, locations: 0, pieces: 100 }, fits: false }, ...gatePlans().slice(1)]
    renderGate(() => paidView({ upgradesAvailable: true, plans }))
    await user.click(await screen.findByTestId('free-gate-topbar-pay'))
    const list = await screen.findByTestId('free-gate-plans')
    expect(within(list).getByTestId('free-gate-plans-pro-nofit')).toHaveTextContent('you have 1200 pieces')
    expect(within(list).getByTestId('free-gate-plans-max-fits')).toHaveTextContent('Fits your store')
    await user.click(within(list).getAllByRole('button', { name: 'Upgrade to Pro' })[0])
    const dialog = await screen.findByTestId('plan-fit-confirm')
    expect(within(dialog).getByRole('button', { name: 'Choose Max instead' })).toBeInTheDocument()
    expect(within(dialog).getByRole('button', { name: 'Continue with Pro' })).toBeInTheDocument()
  })

  test('g4 Pro gate: locations up to the limit, main locked', async () => {
    const user = userEvent.setup()
    const v = paidView({ step: 2, planCode: 'pro', limits: { users: 5, locations: 3, pieces: 5000 },
      freeLimits: { users: 5, locations: 3, pieces: 5000 }, canPickLocations: true, plans: gatePlans().slice(1),
      recommendedPlan: 'max', counts: { users: 3, locations: 4, pieces: 100 },
      locations: [
        { id: 'l1', name: 'Main Warehouse', pieces: 50, main: true, kept: true },
        { id: 'l2', name: 'Branch A', pieces: 20, main: false, kept: true },
        { id: 'l3', name: 'Branch B', pieces: 20, main: false, kept: true },
        { id: 'l4', name: 'Branch C', pieces: 10, main: false, kept: false },
      ] })
    renderGate(() => v)
    expect(await screen.findByTestId('free-gate-title')).toHaveTextContent('Choose what to keep on Pro')
    expect(screen.getByTestId('free-gate-locations-count')).toHaveTextContent('3 of 3 kept')
    expect(screen.getByTestId('free-gate-location-pick-l1')).toBeDisabled()
    expect(screen.getByTestId('free-gate-location-pick-l4')).toBeDisabled()
    await user.click(screen.getByTestId('free-gate-location-pick-l3'))
    await waitFor(() => expect(calls.find(c => c.method === 'PUT' && c.path === '/free-gate/locations')?.body)
      .toEqual({ locationIds: ['l2'] }))
  })
})

describe('Arabic', () => {
  test('g5 the paid gate title', async () => {
    const { default: i18n } = await import('../i18n')
    const before = i18n.language
    expect(i18n.getFixedT('ar')('freeGate.paid.title', { plan: 'Plus' })).toBe('اختر ما تحتفظ به على باقة Plus')
    expect(i18n.getFixedT('ar')('settings.billing.fit.fits')).toBe('تتسع لمتجرك')
    expect(i18n.language).toBe(before)
  })
})
