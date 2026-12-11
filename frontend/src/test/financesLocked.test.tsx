import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { render, screen, waitFor } from '@testing-library/react'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { BROEK, analyticsFetch } from './analyticsFixtures'
import App from '../App'
import { setAccessToken, clearAccessToken } from '../auth'
import { clearAnalyticsCache } from '../analytics/useAnalyticsQuery'
import { resetCapabilitiesCache } from '../capabilities'

// Plan features (live bug 2026-12-10): Finances is Pro + Max only. On Free / Plus the Finances switch stays, its pages
// open the locked page (what it includes, Pro / Max prices, Upgrade or WhatsApp) and NO analytics request is sent.

function fakeJwt(role: 'owner' | 'manager' | 'worker'): string {
  return `h.${btoa(JSON.stringify({ role, exp: Math.floor(Date.now() / 1000) + 3600 }))}.s`
}

function json(body: unknown, status = 200) {
  const r = {
    ok: status >= 200 && status < 300, status, statusText: String(status),
    headers: { get: (k: string) => (k === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(body),
    clone: () => r,
  }
  return Promise.resolve(r)
}

const PLANS = [
  { code: 'free', interval: 'month', amountMinor: 0, limits: { pieces: 150, users: 1, locations: 1 },
    features: { analytics: false, bazar_pos: false, returns_portal: true } },
  { code: 'plus', interval: 'month', amountMinor: 99900, limits: { pieces: 1000, users: 2, locations: 1 },
    features: { analytics: false, bazar_pos: false, returns_portal: true } },
  { code: 'pro', interval: 'month', amountMinor: 199900, limits: { pieces: 5000, users: 5, locations: 3 },
    features: { analytics: true, bazar_pos: true, returns_portal: true } },
  { code: 'pro', interval: 'year', amountMinor: 1999000, limits: { pieces: 5000, users: 5, locations: 3 },
    features: { analytics: true, bazar_pos: true, returns_portal: true } },
  { code: 'max', interval: 'month', amountMinor: 399900, limits: { pieces: null, users: null, locations: null },
    features: { analytics: true, bazar_pos: true, returns_portal: true } },
]

const LOCKED_ME = { billing: true, planFeatures: { analytics: false, bazarPos: false } }

let calls: string[] = []

function stub(opts: { me: unknown; billing?: unknown; planChange?: unknown | null; analytics403?: boolean }) {
  calls = []
  const base = analyticsFetch(BROEK, calls, (url: string) => {
    const path = url.replace(/^.*\/api\/v1/, '').split('?')[0]
    if (path === '/billing') return opts.billing === undefined ? json({}, 404) : json(opts.billing)
    if (path === '/billing/plan-change') {
      return opts.planChange === null || opts.planChange === undefined ? json({}, 404) : json(opts.planChange)
    }
    if (opts.analytics403 && path.startsWith('/analytics/')) {
      return json({ code: 'PLAN_FEATURE_LOCKED', message_en: 'Finances is on the Pro and Max plans.',
                    details: { feature: 'analytics', plans: ['pro', 'max'] } }, 403)
    }
    return undefined
  })
  stubFetchWithShellDefaults(base as (url: string) => unknown, { me: opts.me })
}

function renderAppAt(path: string) {
  window.history.pushState({}, '', path)
  return render(<App />)
}

const analyticsCalls = () => calls.filter(u => /\/api\/v1\/analytics\//.test(u))

beforeEach(() => {
  clearAnalyticsCache()
  resetCapabilitiesCache()
  setAccessToken(fakeJwt('owner'))
  vi.stubEnv('VITE_ANALYTICS_ENABLED', 'true')
})

afterEach(() => {
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
  clearAccessToken()
  resetCapabilitiesCache()
})

describe('Finances on a plan without Analytics', () => {
  test('l1 Free: the switch stays, the locked page shows what it includes + Pro / Max prices + Upgrade; no analytics request', async () => {
    stub({ me: LOCKED_ME, billing: { subscription: { state: 'free', planCode: 'free' }, plans: PLANS } })
    renderAppAt('/analytics/summary')
    expect(await screen.findByTestId('finances-locked')).toBeInTheDocument()
    expect(screen.getByTestId('mode-switch')).toBeInTheDocument()
    expect(screen.getByTestId('finances-locked-includes').querySelectorAll('li')).toHaveLength(8)
    expect(await screen.findByTestId('finances-locked-price-pro')).toBeInTheDocument()
    expect(screen.getByTestId('finances-locked-price-max')).toBeInTheDocument()
    expect(screen.queryByTestId('finances-locked-price-plus')).toBeNull()
    expect(await screen.findByTestId('finances-locked-upgrade')).toBeInTheDocument()
    expect(screen.queryByTestId('finances-locked-whatsapp')).toBeNull()
    expect(screen.queryByTestId('analytics-summary')).toBeNull()
    expect(analyticsCalls()).toEqual([])

    await userEvent.click(screen.getByTestId('finances-locked-upgrade').querySelector('button')!)
    await waitFor(() => expect(window.location.pathname + window.location.search).toBe('/settings?tab=billing'))
  })

  test('l2 every Finances page is locked the same way', async () => {
    for (const page of ['revenue', 'orders', 'money', 'products', 'stock', 'delivery', 'customers']) {
      resetCapabilitiesCache()
      stub({ me: LOCKED_ME, billing: { subscription: { state: 'free', planCode: 'free' }, plans: PLANS } })
      const { unmount } = renderAppAt(`/analytics/${page}`)
      expect(await screen.findByTestId('finances-locked')).toBeInTheDocument()
      expect(analyticsCalls()).toEqual([])
      unmount()
    }
  })

  test('l3 Plus, upgrades unavailable (no plan changes) → WhatsApp, no Upgrade', async () => {
    stub({ me: LOCKED_ME, planChange: null,
           billing: { subscription: { state: 'active', planCode: 'plus', interval: 'month' }, plans: PLANS } })
    renderAppAt('/analytics/summary')
    expect(await screen.findByTestId('finances-locked-whatsapp')).toHaveTextContent('+20 122 165 0074')
    expect(screen.queryByTestId('finances-locked-upgrade')).toBeNull()
    expect(analyticsCalls()).toEqual([])
  })

  test('l4 Plus with no saved card + plan changes on → Upgrade (hosted page, 2026-12-11), no WhatsApp', async () => {
    stub({ me: LOCKED_ME, planChange: { dryRun: false },
           billing: { subscription: { state: 'active', planCode: 'plus' }, plans: PLANS, noSavedCard: 'save_card_off' } })
    renderAppAt('/analytics/summary')
    expect(await screen.findByTestId('finances-locked-upgrade')).toBeInTheDocument()
    expect(screen.queryByTestId('finances-locked-whatsapp')).toBeNull()
  })

  test('l5 Plus, plan changes on + a saved card → Upgrade', async () => {
    stub({ me: LOCKED_ME, planChange: { dryRun: false },
           billing: { subscription: { state: 'active', planCode: 'plus' }, plans: PLANS } })
    renderAppAt('/analytics/summary')
    expect(await screen.findByTestId('finances-locked-upgrade')).toBeInTheDocument()
  })

  test('l6 Pro / Max: no planFeatures → the pages and their data', async () => {
    stub({ me: { billing: true } })
    renderAppAt('/analytics/summary')
    expect(await screen.findByTestId('analytics-summary')).toBeInTheDocument()
    expect(screen.queryByTestId('finances-locked')).toBeNull()
    expect(analyticsCalls().length).toBeGreaterThan(0)
  })

  test('l7 the server says 403 PLAN_FEATURE_LOCKED (plan changed while open) → the locked page', async () => {
    stub({ me: { billing: true }, analytics403: true,
           billing: { subscription: { state: 'free', planCode: 'free' }, plans: PLANS } })
    renderAppAt('/analytics/summary')
    expect(await screen.findByTestId('finances-locked')).toBeInTheDocument()
  })
})
