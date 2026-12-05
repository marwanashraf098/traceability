import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { Route, Routes } from 'react-router-dom'
import SettingsPage from '../pages/settings/SettingsPage'
import { resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'

// 2026-12-05 E2E: a failed "Use another card" (Kashier refused the session → 502 PAYMENT_PAGE_UNAVAILABLE) showed its
// error at the bottom of Settings › Billing, below the keep panel, and went unseen. Pay now / Use another card errors
// now show INSIDE the past-due panel, next to their buttons; other errors stay at the bottom.
// Revert check: render the error only at the bottom again → e1 / e2 red.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

// 2026-12-03 01:00 UTC = 03:00 Cairo on Thursday 3 December … the next 03:00 is Friday 4 December 01:00 UTC.
const DOWNGRADE_AT = '2026-12-04T01:00:00Z'

function fakeResponse(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
  })
}

let overview: Record<string, unknown>
let payNow: { status: number; body: unknown }
let session: { status: number; body: unknown }
let calls: { url: string; method: string }[]

function backend(url: string, opts?: RequestInit) {
  calls.push({ url, method: opts?.method ?? 'GET' })
  if (url.endsWith('/billing')) return fakeResponse(overview)
  if (url.endsWith('/billing/pay-now')) return fakeResponse(payNow.body, payNow.status)
  if (url.endsWith('/billing/pay-now/session')) {
    return fakeResponse(session.body, session.status)
  }
  if (url.includes('/billing/payments')) {
    return fakeResponse({ payments: [
      { id: 'n1', date: '2026-12-02T10:00:00Z', kind: 'renewal', planCode: 'plus', interval: 'month', amountMinor: 99900,
        currency: 'EGP', status: 'not_charged', test: false },
      { id: 'c1', date: '2026-11-02T10:00:00Z', kind: 'recovery', planCode: 'plus', interval: 'month', amountMinor: 99900,
        currency: 'EGP', status: 'charged_back', test: false },
    ], page: 0, size: 20, hasMore: false })
  }
  return fakeResponse({})
}

function pastDueOverview(extra: Record<string, unknown> = {}) {
  return {
    subscription: { state: 'past_due', planCode: 'plus', interval: 'month', currentPeriodEnd: '2026-12-02T08:00:00Z' },
    plans: [],
    pastDue: { since: '2026-12-02T08:00:00Z', downgradeAt: DOWNGRADE_AT, reason: 'declined', amountMinor: 99900,
      card: { brand: 'Visa', last4: '1019' }, canPay: true, processing: false, savedCardTriesLeft: 3, ...extra },
  }
}

beforeEach(() => {
  calls = []
  overview = pastDueOverview()
  payNow = { status: 200, body: { status: 'paid' } }
  session = { status: 200, body: { attemptId: 'a1', redirectUrl: 'https://payments.kashier.io/session/abc' } }
  setAccessToken('test-token-billing-s6a')
  resetCapabilitiesCache()
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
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

const UNAVAILABLE = {
  code: 'PAYMENT_PAGE_UNAVAILABLE',
  message_en: "The payment page couldn't be opened. Nothing was charged — try again.",
  message_ar: 'تعذّر فتح صفحة الدفع. لم يتم خصم أي مبلغ — حاول مرة أخرى.',
}

describe('Settings › Billing past_due panel — errors next to the buttons', () => {
  test('e1: Use another card refused (502) → the message inside the past-due panel, not at the bottom', async () => {
    session = { status: 502, body: UNAVAILABLE }
    const assign = vi.fn()
    vi.stubGlobal('location', { ...window.location, assign })
    renderSettings()
    await userEvent.click(within(await screen.findByTestId('billing-another-card')).getByRole('button'))
    const panel = screen.getByTestId('billing-past-due')
    const err = await within(panel).findByTestId('billing-past-due-error')
    expect(err.textContent).toBe(UNAVAILABLE.message_en)
    expect(assign).not.toHaveBeenCalled()
    // shown once — not also at the bottom
    expect(screen.getAllByText(UNAVAILABLE.message_en)).toHaveLength(1)
    // the button is usable again
    expect(within(panel).getByTestId('billing-another-card').querySelector('button')?.disabled).toBe(false)
  })

  test('e2: Pay now refused → the message inside the panel', async () => {
    payNow = { status: 409, body: { code: 'PAYMENT_IN_PROGRESS',
      message_en: 'A payment is already being processed. Wait a few minutes and check again.' } }
    renderSettings()
    await userEvent.click(within(await screen.findByTestId('billing-pay-now')).getByRole('button'))
    const panel = screen.getByTestId('billing-past-due')
    expect((await within(panel).findByTestId('billing-past-due-error')).textContent)
      .toBe('A payment is already being processed. Wait a few minutes and check again.')
  })

  test('e3: a session that fails without a JSON body → the generic message, still in the panel', async () => {
    session = { status: 502, body: null }
    renderSettings()
    await userEvent.click(within(await screen.findByTestId('billing-another-card')).getByRole('button'))
    const panel = screen.getByTestId('billing-past-due')
    const err = await within(panel).findByTestId('billing-past-due-error')
    expect(err.textContent?.length ?? 0).toBeGreaterThan(0)
  })
})
