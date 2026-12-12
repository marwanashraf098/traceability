import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import i18next from 'i18next'
import { renderWithProviders } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { Route, Routes } from 'react-router-dom'
import SettingsPage from '../pages/settings/SettingsPage'
import BillingReturn from '../pages/billing/BillingReturn'
import FreeGateHost, { resetFreeGateCache } from '../components/freegate/FreeGateHost'
import { resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'
import { FREE_GATE_EVENT, type FreeGateOwnerView } from '../api'
import App from '../App'
import { BROEK, analyticsFetch } from './analyticsFixtures'
import { clearAnalyticsCache } from '../analytics/useAnalyticsQuery'
import en from '../locales/en.json'
import ar from '../locales/ar.json'

// 2026-12-11 — yearly everywhere + plural copy (Part 1) and upgrades without a saved card (Part 2, the hosted page).
//   y1 Settings › Billing subscribe: Monthly / Yearly toggle with "2 months free"; Subscribe sends the chosen interval
//   y2 the gate's "Choose a plan" dialog: the toggle, yearly prices, Pay checks out yearly; fit badges on both
//   y3 a yearly paid gate offers yearly only (no toggle)
//   y4 Finances locked page: the toggle switches the prices; Upgrade on Yearly opens Billing on Yearly
//   p1 plural copy EN + AR ("1 location", "1 user"; Arabic one / two / few / many)
//   h1 Change plan without a saved card: Upgrade enabled, no WhatsApp; the hosted dialog copy; confirm → Kashier
//   h2 monthly → yearly hosted copy
//   h3 a quote that isn't hosted (saved card) keeps the saved-card copy and no redirect
//   h4 paid gate: upgrade without a card → the hosted dialog first, then Kashier
//   h5 /billing/return for an upgrade: its own copy

let role: 'owner' | 'manager' | 'worker' = 'owner'
vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => role) }
})

const LIMITS = {
  plus: { pieces: 1000, users: 2, locations: 1 },
  pro: { pieces: 5000, users: 5, locations: 3 },
  max: { pieces: null, users: null, locations: null },
}
const FEATURES = { analytics: false, bazar_pos: false, returns_portal: true }
const PLANS = [
  { code: 'plus', interval: 'month', amountMinor: 99900, limits: LIMITS.plus, features: FEATURES },
  { code: 'plus', interval: 'year', amountMinor: 999000, limits: LIMITS.plus, features: FEATURES },
  { code: 'pro', interval: 'month', amountMinor: 119900, limits: LIMITS.pro, features: FEATURES },
  { code: 'pro', interval: 'year', amountMinor: 1199000, limits: LIMITS.pro, features: FEATURES },
  { code: 'max', interval: 'month', amountMinor: 249900, limits: LIMITS.max, features: FEATURES },
  { code: 'max', interval: 'year', amountMinor: 2499000, limits: LIMITS.max, features: FEATURES },
]
const USAGE = { planCode: null, source: 'unlimited', pieces: { used: 1200, limit: null },
  users: { used: 3, limit: null }, locations: { used: 1, limit: null } }
const KASHIER = 'https://checkout.kashier.io/?sessionId=s1'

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
  clearAnalyticsCache()
  setAccessToken('test-token-yearly-hosted')
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
  clearAccessToken()
  resetCapabilitiesCache()
})

function stubLocation() {
  vi.stubGlobal('location', { ...window.location, assign, pathname: window.location.pathname,
    search: window.location.search, hash: window.location.hash })
}

function renderBilling(billing: unknown, extra: (path: string, method: string, body: unknown) => unknown = () => undefined,
                       entry = '/settings?tab=billing') {
  stubLocation()
  stubFetchWithShellDefaults(vi.fn((url: string, opts?: RequestInit) => {
    const path = url.replace(/^\/api\/v1/, '').split('?')[0]
    const method = (opts?.method ?? 'GET').toUpperCase()
    const body = opts?.body ? JSON.parse(String(opts.body)) : undefined
    calls.push({ method, path: url.replace(/^\/api\/v1/, ''), body })
    const e = extra(path, method, body)
    if (e !== undefined) return fakeResponse(e)
    if (path === '/billing') return fakeResponse(billing)
    if (path === '/billing/checkout') return fakeResponse({ attemptId: 'a1', redirectUrl: KASHIER, reused: false })
    if (path.startsWith('/billing/payments')) return fakeResponse({ payments: [], page: 0, size: 20, hasMore: false })
    return fakeResponse({})
  }), { me: { billing: true } })
  return renderWithProviders(<Routes><Route path="/settings" element={<SettingsPage />} /></Routes>,
    { initialEntries: [entry] })
}

// ── Part 1 — yearly everywhere ─────────────────────────────────────────────────

describe('yearly everywhere', () => {
  test('y1 subscribe: toggle with "2 months free"; Yearly prices; Subscribe sends year', async () => {
    const user = userEvent.setup()
    renderBilling({ subscription: { state: 'free', planCode: 'free' }, plans: PLANS, usage: USAGE })
    const plus = await screen.findByTestId('billing-plan-plus')
    expect(plus).toHaveTextContent('999')
    expect(screen.getByTestId('interval-year-saving')).toHaveTextContent('2 months free')
    await user.click(screen.getByRole('radio', { name: 'Yearly' }))
    expect(screen.getByTestId('billing-plan-plus')).toHaveTextContent('9,990')
    expect(screen.getByTestId('billing-plan-pro')).toHaveTextContent('11,990')
    expect(screen.getByTestId('billing-plan-max')).toHaveTextContent('24,990')
    // fit badges are the same on Yearly
    expect(within(screen.getByTestId('billing-plan-plus')).getByTestId('billing-plan-plus-nofit'))
      .toHaveTextContent("Doesn't fit your store — you have 3 users, 1200 pieces")
    expect(within(screen.getByTestId('billing-plan-pro')).getByTestId('billing-plan-pro-fits')).toBeInTheDocument()
    await user.click(within(screen.getByTestId('billing-plan-pro')).getByRole('button', { name: 'Subscribe' }))
    await waitFor(() => expect(calls.find(c => c.path === '/billing/checkout')?.body)
      .toEqual({ planCode: 'pro', interval: 'year' }))
    await waitFor(() => expect(assign).toHaveBeenCalledWith(KASHIER))
  })

  test('y1 plan cards list limits with plurals: "2 users", "1 location"', async () => {
    renderBilling({ subscription: { state: 'free', planCode: 'free' }, plans: PLANS })
    const plus = await screen.findByTestId('billing-plan-plus')
    expect(plus).toHaveTextContent('2 users')
    expect(plus).toHaveTextContent('1 location')
    expect(plus).not.toHaveTextContent('1 locations')
    expect(screen.getByTestId('billing-plan-pro')).toHaveTextContent('3 locations')
  })
})

// ── the gate ───────────────────────────────────────────────────────────────────

function gatePlans(codes: ('plus' | 'pro' | 'max')[]) {
  const month = { plus: 99900, pro: 119900, max: 249900 }
  const year = { plus: 999000, pro: 1199000, max: 2499000 }
  return codes.map(code => ({ code, interval: 'month', amountMinor: month[code], amountYearMinor: year[code],
    limits: LIMITS[code], removes: { users: 0, locations: 0, pieces: 0 }, fits: code !== 'plus' }))
}

function gateView(over: Partial<FreeGateOwnerView> = {}): FreeGateOwnerView {
  return {
    state: 'setup', step: 1, hideAt: '2026-12-17T01:00:00Z', defaultAt: '2026-12-17T01:00:00Z',
    counts: { users: 3, locations: 1, pieces: 1200 }, freeLimits: { users: 1, locations: 1, pieces: 150 },
    limits: { users: 1, locations: 1, pieces: 150 }, planCode: 'free',
    plans: gatePlans(['plus', 'pro', 'max']), recommendedPlan: 'pro',
    users: [{ id: 'u1', name: 'Mona Owner', role: 'owner', keeps: true, you: true }],
    locations: [{ id: 'l1', name: 'Main Warehouse', pieces: 1200, main: true, kept: true }],
    confirm: { keptLocation: 'Main Warehouse', keptLocations: ['Main Warehouse'], sellableKept: 150, alwaysKept: 0,
               total: 150, limit: 150, signedOut: 1, archived: 0, held: 1050, fits: false },
    ...over,
  } as FreeGateOwnerView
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
    if (path === '/me') return fakeResponse({ name: 'Mona', role: 'owner', freeGate: { state: 'setup', planCode: view().planCode } })
    if (path === '/free-gate') return fakeResponse(view())
    if (path === '/billing/checkout') return fakeResponse({ attemptId: 'a1', redirectUrl: KASHIER })
    return fakeResponse({})
  })
  const r = renderWithProviders(<FreeGateHost><p data-testid="the-page">page</p></FreeGateHost>, { initialEntries: ['/orders'] })
  act(() => { window.dispatchEvent(new Event(FREE_GATE_EVENT)) })
  return r
}

describe('gate plans dialog', () => {
  test('y2 Free gate: toggle, yearly prices, Pay checks out yearly; fit badges on both intervals', async () => {
    const user = userEvent.setup()
    renderGate(() => gateView())
    await user.click(await screen.findByTestId('free-gate-topbar-pay'))
    const list = await screen.findByTestId('free-gate-plans')
    expect(screen.getByTestId('free-gate-plans-interval')).toBeInTheDocument()
    expect(list).toHaveTextContent('EGP 1,199 / month')
    expect(list).toHaveTextContent('2 users · 1 location · 1000 pieces')
    expect(within(list).getByTestId('free-gate-plans-pro-fits')).toBeInTheDocument()
    await user.click(screen.getByRole('radio', { name: 'Yearly' }))
    expect(list).toHaveTextContent('EGP 11,990 / year')
    expect(list).toHaveTextContent('EGP 24,990 / year')
    expect(within(list).getByTestId('free-gate-plans-pro-fits')).toBeInTheDocument()
    expect(within(list).getByTestId('free-gate-plans-plus-nofit')).toBeInTheDocument()
    await user.click(within(list).getByRole('button', { name: 'Pay EGP 11,990' }))
    await waitFor(() => expect(calls.find(c => c.path === '/billing/checkout')?.body)
      .toEqual({ planCode: 'pro', interval: 'year' }))
    await waitFor(() => expect(assign).toHaveBeenCalledWith(KASHIER))
  })

  test('y2 a yearly plan that does not fit asks first, then checks out yearly', async () => {
    const user = userEvent.setup()
    renderGate(() => gateView())
    await user.click(await screen.findByTestId('free-gate-topbar-pay'))
    await user.click(screen.getByRole('radio', { name: 'Yearly' }))
    await user.click(within(screen.getByTestId('free-gate-plans')).getByRole('button', { name: 'Pay EGP 9,990' }))
    const ask = await screen.findByTestId('plan-fit-confirm')
    await user.click(within(ask).getByRole('button', { name: 'Continue with Plus' }))
    await waitFor(() => expect(calls.find(c => c.path === '/billing/checkout')?.body)
      .toEqual({ planCode: 'plus', interval: 'year' }))
  })

  test('y3 a yearly paid gate offers yearly only (no toggle) and upgrades yearly', async () => {
    const user = userEvent.setup()
    renderGate(() => gateView({ planCode: 'plus', planInterval: 'year', upgradesAvailable: true,
      limits: LIMITS.plus, plans: gatePlans(['pro', 'max']) }), (m, p) => {
      if (p.startsWith('/billing/plan-change/quote')) {
        return { kind: 'upgrade', fromPlanCode: 'plus', fromInterval: 'year', planCode: 'pro', interval: 'year',
          newPriceMinor: 1199000, chargeMinor: 100000, free: false, effectiveAt: '2026-12-11T00:00:00Z',
          periodEnd: '2027-06-01T00:00:00Z', renewsAt: '2027-06-01T00:00:00Z' }
      }
      if (m === 'POST' && p === '/billing/upgrade') return { status: 'upgraded' }
      return undefined
    })
    await user.click(await screen.findByTestId('free-gate-topbar-pay'))
    const list = await screen.findByTestId('free-gate-plans')
    expect(screen.queryByTestId('free-gate-plans-interval')).toBeNull()
    expect(list).toHaveTextContent('EGP 11,990 / year')
    await user.click(within(list).getAllByRole('button', { name: 'Upgrade to Pro' })[0])
    await waitFor(() => expect(calls.find(c => c.path.startsWith('/billing/plan-change/quote'))?.path)
      .toBe('/billing/plan-change/quote?plan=pro&interval=year'))
    await waitFor(() => expect(calls.find(c => c.path === '/billing/upgrade')?.body)
      .toEqual({ planCode: 'pro', interval: 'year', expectedAmountMinor: 100000 }))
  })
})

// ── Finances locked page ───────────────────────────────────────────────────────

function fakeJwt(r: 'owner' | 'manager' | 'worker'): string {
  return `h.${btoa(JSON.stringify({ role: r, exp: Math.floor(Date.now() / 1000) + 3600 }))}.s`
}

describe('Finances locked page', () => {
  test('y4 the toggle switches the prices; Upgrade on Yearly opens Billing on Yearly', async () => {
    const user = userEvent.setup()
    setAccessToken(fakeJwt('owner'))
    vi.stubEnv('VITE_ANALYTICS_ENABLED', 'true')
    const seen: string[] = []
    const base = analyticsFetch(BROEK, seen, (url: string) => {
      const path = url.replace(/^.*\/api\/v1/, '').split('?')[0]
      if (path === '/billing') return fakeResponse({ subscription: { state: 'free', planCode: 'free' }, plans: PLANS })
      if (path === '/billing/plan-change') return fakeResponse({}, 404)
      return undefined
    })
    stubFetchWithShellDefaults(base as (url: string) => unknown,
      { me: { billing: true, planFeatures: { analytics: false, bazarPos: false } } })
    window.history.pushState({}, '', '/analytics/summary')
    render(<App />)
    const pro = await screen.findByTestId('finances-locked-price-pro')
    expect(pro).toHaveTextContent('1,199')
    await user.click(screen.getByRole('radio', { name: 'Yearly' }))
    expect(screen.getByTestId('finances-locked-price-pro')).toHaveTextContent('11,990')
    expect(screen.getByTestId('finances-locked-price-max')).toHaveTextContent('24,990')
    await user.click(screen.getByTestId('finances-locked-upgrade').querySelector('button')!)
    await waitFor(() => expect(window.location.pathname + window.location.search).toBe('/settings?tab=billing&interval=year'))
    // Billing opens on Yearly
    expect(await screen.findByRole('radio', { name: 'Yearly' })).toHaveAttribute('aria-checked', 'true')
  })

  test('y4 an active Plus store without a saved card can upgrade (hosted page) — no WhatsApp', async () => {
    setAccessToken(fakeJwt('owner'))
    vi.stubEnv('VITE_ANALYTICS_ENABLED', 'true')
    const base = analyticsFetch(BROEK, [], (url: string) => {
      const path = url.replace(/^.*\/api\/v1/, '').split('?')[0]
      if (path === '/billing') {
        return fakeResponse({ subscription: { state: 'active', planCode: 'plus' }, plans: PLANS, noSavedCard: 'save_card_off' })
      }
      if (path === '/billing/plan-change') return fakeResponse({ dryRun: false })
      return undefined
    })
    stubFetchWithShellDefaults(base as (url: string) => unknown,
      { me: { billing: true, planFeatures: { analytics: false, bazarPos: false } } })
    window.history.pushState({}, '', '/analytics/summary')
    render(<App />)
    expect(await screen.findByTestId('finances-locked-upgrade')).toBeInTheDocument()
    expect(screen.queryByTestId('finances-locked-whatsapp')).toBeNull()
  })
})

// ── plural copy ────────────────────────────────────────────────────────────────

describe('plural copy', () => {
  test('p1 EN and AR plural forms for plan limits', () => {
    const i = i18next.createInstance()
    i.init({ lng: 'en', fallbackLng: 'en', initImmediate: false, interpolation: { escapeValue: false },
      resources: { en: { translation: en }, ar: { translation: ar } } })
    const tEn = i.getFixedT('en')
    expect(tEn('settings.billing.count.users', { count: 1 })).toBe('1 user')
    expect(tEn('settings.billing.count.users', { count: 2 })).toBe('2 users')
    expect(tEn('settings.billing.count.locations', { count: 1 })).toBe('1 location')
    expect(tEn('settings.billing.locations', { count: 1 })).toBe('1 location')
    expect(tEn('settings.billing.users', { count: 1 })).toBe('1 user')
    expect(tEn('settings.billing.fit.have.users', { count: 1 })).toBe('1 user')
    expect(tEn('freeGate.confirm.removeUsers', { count: 1 })).toBe('1 user')
    expect(tEn('freeGate.confirm.usersOut', { count: 1 })).toBe('1 user signed out')
    expect(tEn('freeGate.confirm.locationsArchived', { count: 2 })).toBe('2 locations archived')
    const tAr = i.getFixedT('ar')
    expect(tAr('settings.billing.count.users', { count: 1 })).toBe('مستخدم واحد')
    expect(tAr('settings.billing.count.users', { count: 2 })).toBe('مستخدمان')
    expect(tAr('settings.billing.count.users', { count: 5 })).toBe('5 مستخدمين')
    expect(tAr('settings.billing.count.users', { count: 11 })).toBe('11 مستخدمًا')
    expect(tAr('settings.billing.count.locations', { count: 1 })).toBe('موقع واحد')
    expect(tAr('settings.billing.count.locations', { count: 3 })).toBe('3 مواقع')
    expect(tAr('settings.billing.locations', { count: 1 })).toBe('موقع واحد')
  })
})

// ── Part 2 — hosted upgrades ───────────────────────────────────────────────────

const ACTIVE = { subscription: { state: 'active', planCode: 'plus', interval: 'month', currentPeriodEnd: '2027-01-10T00:00:00Z' },
  plans: PLANS }

function quote(over: Record<string, unknown> = {}) {
  return { kind: 'upgrade', fromPlanCode: 'plus', fromInterval: 'month', planCode: 'pro', interval: 'month',
    newPriceMinor: 119900, chargeMinor: 20000, creditMinor: 0, free: false, daysLeft: 16, daysTotal: 31,
    effectiveAt: '2026-12-11T00:00:00Z', periodEnd: '2027-01-10T00:00:00Z', renewsAt: '2027-01-10T00:00:00Z',
    dryRun: false, ...over }
}

function planChangeExtra(q: unknown, upgradeAnswer: unknown) {
  return (path: string, method: string) => {
    if (path === '/billing/plan-change') return { enabled: true, dryRun: false, scheduled: null, cancel: null }
    if (path === '/billing/plan-change/quote') return q
    if (method === 'POST' && path === '/billing/upgrade') return upgradeAnswer
    return undefined
  }
}

describe('hosted upgrades', () => {
  test('h1 no saved card: Upgrade enabled, no WhatsApp; hosted copy; confirm → Kashier', async () => {
    const user = userEvent.setup()
    renderBilling({ ...ACTIVE, noSavedCard: 'no_card' },
      planChangeExtra(quote({ hosted: true }), { status: 'redirect', redirectUrl: KASHIER }))
    const panel = await screen.findByTestId('billing-plan-change')
    expect(within(panel).queryByTestId('billing-upgrades-soon')).toBeNull()
    const up = within(within(panel).getByTestId('billing-change-pro')).getByRole('button', { name: 'Upgrade' })
    expect(up).toBeEnabled()
    await user.click(up)
    const body = await screen.findByTestId('billing-change-dialog-body')
    expect(body).toHaveTextContent(
      "You'll pay EGP 200 now for the rest of this period. Your renewal date stays 10 January 2027.")
    expect(body).not.toHaveTextContent('saved card')
    await user.click(within(screen.getByTestId('billing-change-confirm')).getByRole('button', { name: 'Continue to pay EGP 200' }))
    await waitFor(() => expect(calls.find(c => c.path === '/billing/upgrade')?.body)
      .toEqual({ planCode: 'pro', interval: 'month', expectedAmountMinor: 20000 }))
    await waitFor(() => expect(assign).toHaveBeenCalledWith(KASHIER))
  })

  test('h1 a redirect to a non-Kashier URL is refused', async () => {
    const user = userEvent.setup()
    renderBilling({ ...ACTIVE, noSavedCard: 'no_card' },
      planChangeExtra(quote({ hosted: true }), { status: 'redirect', redirectUrl: 'https://evil.example/x' }))
    const panel = await screen.findByTestId('billing-plan-change')
    await user.click(within(within(panel).getByTestId('billing-change-pro')).getByRole('button', { name: 'Upgrade' }))
    await user.click(within(await screen.findByTestId('billing-change-confirm')).getByRole('button'))
    await waitFor(() => expect(calls.some(c => c.path === '/billing/upgrade')).toBe(true))
    expect(assign).not.toHaveBeenCalled()
  })

  test('h2 monthly → yearly: the yearly hosted copy', async () => {
    const user = userEvent.setup()
    renderBilling({ ...ACTIVE, noSavedCard: 'save_card_off' }, planChangeExtra(quote({ hosted: true, interval: 'year',
      newPriceMinor: 1199000, chargeMinor: 1130000, creditMinor: 69000, newCycle: true,
      renewsAt: '2027-12-11T00:00:00Z' }), { status: 'redirect', redirectUrl: KASHIER }))
    const panel = await screen.findByTestId('billing-plan-change')
    await user.click(within(panel).getByRole('radio', { name: 'Yearly' }))
    await user.click(within(within(panel).getByTestId('billing-change-pro')).getByRole('button', { name: 'Upgrade' }))
    expect(await screen.findByTestId('billing-change-dialog-body')).toHaveTextContent(
      "You'll pay EGP 11,300 now for your first year — the yearly price minus EGP 690 for the unused days of this month. "
      + 'Your yearly plan starts today and renews on 11 December 2027.')
    expect(calls.find(c => c.path.startsWith('/billing/plan-change/quote'))?.path)
      .toBe('/billing/plan-change/quote?plan=pro&interval=year')
  })

  test('h3 a saved card (not hosted): the saved-card copy, upgraded in place, no redirect', async () => {
    const user = userEvent.setup()
    renderBilling(ACTIVE, planChangeExtra(quote(), { status: 'upgraded' }))
    const panel = await screen.findByTestId('billing-plan-change')
    await user.click(within(within(panel).getByTestId('billing-change-pro')).getByRole('button', { name: 'Upgrade' }))
    expect(await screen.findByTestId('billing-change-dialog-body')).toHaveTextContent('on your saved card')
    await user.click(within(screen.getByTestId('billing-change-confirm')).getByRole('button', { name: 'Upgrade and pay EGP 200' }))
    await waitFor(() => expect(calls.some(c => c.path === '/billing/upgrade')).toBe(true))
    expect(assign).not.toHaveBeenCalled()
  })

  test('h4 paid gate without a card: the hosted dialog first, then Kashier', async () => {
    const user = userEvent.setup()
    renderGate(() => gateView({ planCode: 'plus', planInterval: 'month', upgradesAvailable: true,
      limits: LIMITS.plus, plans: gatePlans(['pro', 'max']) }), (m, p) => {
      if (p.startsWith('/billing/plan-change/quote')) return quote({ hosted: true })
      if (m === 'POST' && p === '/billing/upgrade') return { status: 'redirect', redirectUrl: KASHIER }
      return undefined
    })
    const skip = await screen.findByTestId('free-gate-skip')
    expect(screen.queryByTestId('free-gate-skip-whatsapp')).toBeNull()
    await user.click(within(skip).getByTestId('free-gate-skip-pay'))
    const ask = await screen.findByTestId('free-gate-hosted-upgrade')
    expect(ask).toHaveTextContent("You'll pay EGP 200 now for the rest of this period. Your renewal date stays 10 January 2027.")
    expect(calls.some(c => c.path === '/billing/upgrade')).toBe(false)
    await user.click(within(ask).getByRole('button', { name: 'Continue to pay EGP 200' }))
    await waitFor(() => expect(calls.find(c => c.path === '/billing/upgrade')?.body)
      .toEqual({ planCode: 'pro', interval: 'month', expectedAmountMinor: 20000 }))
    await waitFor(() => expect(assign).toHaveBeenCalledWith(KASHIER))
  })

  test('h5 /billing/return after a hosted upgrade: its own copy', async () => {
    vi.stubGlobal('fetch', () => fakeResponse({ status: 'active', kind: 'upgrade', planCode: 'pro', interval: 'month' }))
    renderWithProviders(<Routes><Route path="/billing/return" element={<BillingReturn />} /></Routes>,
      { initialEntries: ['/billing/return'] })
    const page = await screen.findByTestId('billing-return')
    await waitFor(() => expect(page).toHaveAttribute('data-kind', 'upgrade'))
    expect(page).toHaveTextContent('Upgraded')
    expect(page).toHaveTextContent('Your payment is confirmed and your new plan is active now.')
  })

  test('h5 an expired hosted upgrade: "your plan hasn\'t changed"', async () => {
    vi.stubGlobal('fetch', () => fakeResponse({ status: 'expired', kind: 'upgrade' }))
    renderWithProviders(<Routes><Route path="/billing/return" element={<BillingReturn />} /></Routes>,
      { initialEntries: ['/billing/return'] })
    const page = await screen.findByTestId('billing-return')
    await waitFor(() => expect(page).toHaveTextContent("Nothing was charged and your plan hasn't changed."))
  })
})
