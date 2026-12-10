import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import { renderWithProviders, screen } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { Route, Routes } from 'react-router-dom'
import SettingsPage from '../pages/settings/SettingsPage'
import { resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'
import ar from '../locales/ar.json'

// Billing exemption (TRACED_BILLING_EXEMPT_TENANTS, 2026-12-10) — /me's billingExempt (owner):
//   e1 Settings › Billing shows only "Your plan: complimentary — No payment needed.", never GET /billing
//   e2 without billingExempt or billing: no Billing tab (unchanged)
//   e3 Arabic copy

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

let calls: string[]

beforeEach(() => {
  calls = []
  setAccessToken('test-token-billing-exempt')
  resetCapabilitiesCache()
})

afterEach(() => {
  vi.unstubAllGlobals()
  clearAccessToken()
  resetCapabilitiesCache()
})

function renderSettings(me: Record<string, unknown>) {
  stubFetchWithShellDefaults(vi.fn((url: string) => { calls.push(url); return fakeResponse({}) }), { me })
  return renderWithProviders(
    <Routes><Route path="/settings" element={<SettingsPage />} /></Routes>,
    { initialEntries: ['/settings?tab=billing'] },
  )
}

describe('billing exempt', () => {
  test('e1 — complimentary card only, no billing calls', async () => {
    renderSettings({ billingExempt: true })
    const card = await screen.findByTestId('billing-complimentary')
    expect(card).toHaveTextContent('Your plan: complimentary')
    expect(card).toHaveTextContent('No payment needed.')
    expect(screen.queryByTestId('billing-plan-change')).toBeNull()
    expect(calls.some(u => u.includes('/billing'))).toBe(false)
  })

  test('e2 — neither key: no Billing tab', async () => {
    renderSettings({})
    await screen.findByText('Business')
    expect(screen.queryByTestId('billing-complimentary')).toBeNull()
  })

  test('e3 — Arabic copy', () => {
    expect(ar.settings.billing.complimentary).toEqual({ title: 'باقتك: مجانية', body: 'لا حاجة إلى الدفع.' })
  })
})
