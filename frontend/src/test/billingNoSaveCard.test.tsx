import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { Route, Routes } from 'react-router-dom'
import SettingsPage from '../pages/settings/SettingsPage'
import Layout from '../components/Layout'
import { resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'
import type { Me } from '../api'
import en from '../locales/en.json'
import ar from '../locales/ar.json'

// Phase A no-save-card fallback (2026-12-10) — GET /billing's `noSavedCard`:
//   u1 an immediate upgrade's button is disabled and "Upgrades will be available soon — contact us on WhatsApp
//      +20 122 165 0074" shows; Switch at renewal and Cancel still work
//   u2 without noSavedCard: no note, Upgrade enabled (unchanged)
//   c1 no Change card button while noSavedCard is set, even if cardUpdate were sent
//   a1 Arabic note (formal, Latin digits in the number)
//   l1 the announcement's launch-day copy follows the server's launchDate (TRACED_BILLING_PAID_START_DATE)

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

const PERIOD_END = '2026-12-24T08:00:00Z'
const FEATURES = { analytics: true, bazar_pos: true, returns_portal: true }
const PLANS = (['plus', 'pro', 'max'] as const).flatMap((code, i) => (['month', 'year'] as const).map(interval => ({
  code, interval, amountMinor: (interval === 'month' ? 99900 : 999000) * (i + 1),
  limits: { pieces: null, users: null, locations: null }, features: FEATURES,
})))

function fakeResponse(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
  })
}

let overview: Record<string, unknown>

function backend(url: string) {
  if (url.endsWith('/billing')) return fakeResponse(overview)
  if (url.endsWith('/billing/plan-change')) return fakeResponse({ dryRun: false })
  if (url.includes('/billing/payments')) return fakeResponse({ payments: [], page: 0, size: 20, hasMore: false })
  return fakeResponse({})
}

beforeEach(() => {
  overview = {
    subscription: { state: 'active', planCode: 'pro', interval: 'month', currentPeriodEnd: PERIOD_END, amountMinor: 199800 },
    plans: PLANS,
    card: { brand: 'Visa', last4: '1019', expMonth: 12, expYear: 2030, expiringSoon: false },
    noSavedCard: 'save_card_off',
  }
  setAccessToken('test-token-no-save-card')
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

describe('no saved card', () => {
  test('u1 — upgrade disabled with the WhatsApp note; switch at renewal and cancel still offered', async () => {
    renderSettings()
    const panel = await screen.findByTestId('billing-plan-change')
    const up = within(within(panel).getByTestId('billing-change-max')).getByRole('button', { name: 'Upgrade' })
    expect(up).toBeDisabled()
    expect(within(panel).getByTestId('billing-upgrades-soon')).toHaveTextContent(
      'Upgrades will be available soon — contact us on WhatsApp +20 122 165 0074')
    expect(within(within(panel).getByTestId('billing-change-plus')).getByRole('button', { name: 'Switch at renewal' }))
      .toBeEnabled()
    expect(screen.getByTestId('billing-cancel')).toBeEnabled()
  })

  test('u2 — without noSavedCard: no note, Upgrade enabled', async () => {
    delete overview.noSavedCard
    renderSettings()
    const panel = await screen.findByTestId('billing-plan-change')
    expect(within(within(panel).getByTestId('billing-change-max')).getByRole('button', { name: 'Upgrade' })).toBeEnabled()
    expect(within(panel).queryByTestId('billing-upgrades-soon')).toBeNull()
  })

  test('c1 — no Change card button while noSavedCard is set', async () => {
    overview.cardUpdate = { available: true, processing: false, amountMinor: 100 }
    renderSettings()
    await screen.findByTestId('billing-payment-method')
    expect(screen.queryByTestId('billing-change-card')).toBeNull()
  })

  test('c1 — the same overview without noSavedCard shows Change card (control)', async () => {
    delete overview.noSavedCard
    overview.cardUpdate = { available: true, processing: false, amountMinor: 100 }
    renderSettings()
    await screen.findByTestId('billing-payment-method')
    await waitFor(() => expect(screen.queryByTestId('billing-change-card')).not.toBeNull())
  })

  test('a1 — Arabic note (renderWithProviders renders English, so the locale strings are checked directly)', () => {
    expect(ar.settings.billing.change.upgradesSoon).toBe('ستتوفر الترقية قريبًا — تواصل معنا عبر واتساب على')
    expect(en.settings.billing.change.upgradesSoon).toBe('Upgrades will be available soon — contact us on WhatsApp')
  })
})

describe('configured paid start date', () => {
  function shell(ann: Record<string, unknown>) {
    setAccessToken(`h.${btoa(JSON.stringify({ role: 'worker', exp: Math.floor(Date.now() / 1000) + 3600 }))}.s`)
    stubFetchWithShellDefaults(() => fakeResponse({}),
      { me: { name: 'W', email: 'w@x.y', role: 'worker', paidPlansAnnouncement: ann } as unknown as Me })
    return renderWithProviders(<Layout><p>page</p></Layout>, { initialEntries: ['/orders'] })
  }

  test('l1 — launchDate 14 Dec: a 14 Dec store gets the launch-day copy', async () => {
    shell({ paidStartDate: '2026-12-14', launchDate: '2026-12-14', showBar: true, showPopup: false })
    expect(await screen.findByTestId('paid-plans-bar')).toHaveTextContent('Paid plans start on 14 December 2026.')
  })

  test('l1 — no launchDate (older server): 14 Dec reads as "for your account"', async () => {
    shell({ paidStartDate: '2026-12-14', showBar: true, showPopup: false })
    expect(await screen.findByTestId('paid-plans-bar')).toHaveTextContent(
      'Paid plans start for your account on 14 December 2026.')
  })
})
