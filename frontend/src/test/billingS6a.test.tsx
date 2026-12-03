import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { Route, Routes } from 'react-router-dom'
import SettingsPage from '../pages/settings/SettingsPage'
import BillingPastDueBar, { downgradeTimeText } from '../components/BillingPastDueBar'
import { resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'
import type { Me } from '../api'

// Kashier S6a — failed payments: the owner's past_due bar (/me billingNotice) and the Settings › Billing panel
// (Pay now with the saved card, Use another card, the exact 03:00 Cairo move-to-Free time), plus the history polish.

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
let calls: { url: string; method: string }[]

function backend(url: string, opts?: RequestInit) {
  calls.push({ url, method: opts?.method ?? 'GET' })
  if (url.endsWith('/billing')) return fakeResponse(overview)
  if (url.endsWith('/billing/pay-now')) return fakeResponse(payNow.body, payNow.status)
  if (url.endsWith('/billing/pay-now/session')) {
    return fakeResponse({ attemptId: 'a1', redirectUrl: 'https://payments.kashier.io/session/abc' })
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

describe('downgradeTimeText — the exact move-to-Free time in Cairo', () => {
  test('≤ 24 h away → "tonight at 3:00 AM"; otherwise the day', () => {
    const now = new Date('2026-12-03T10:00:00Z')
    expect(downgradeTimeText(DOWNGRADE_AT, 'en', now)).toBe('tonight at 3:00 AM (Cairo time)')
    expect(downgradeTimeText(DOWNGRADE_AT, 'ar', now)).toBe('الليلة الساعة 3 الفجر (بتوقيت القاهرة)')
    const earlier = new Date('2026-12-02T09:00:00Z')
    expect(downgradeTimeText(DOWNGRADE_AT, 'en', earlier)).toBe('at 3:00 AM (Cairo time) on Friday 4 December')
    expect(downgradeTimeText(DOWNGRADE_AT, 'ar', earlier)).toMatch(/^الساعة 3 الفجر \(بتوقيت القاهرة\) يوم .*4/)
  })
})

describe('owner past_due bar', () => {
  const base: Me = { name: 'O', email: null, role: 'owner' }

  test('absent without billingNotice, and for a manager', () => {
    const { unmount } = renderWithProviders(<BillingPastDueBar me={base} />)
    expect(screen.queryByTestId('billing-past-due-bar')).toBeNull()
    unmount()
    renderWithProviders(<BillingPastDueBar me={{ ...base, role: 'manager',
      billingNotice: { kind: 'past_due', reason: 'declined', downgradeAt: DOWNGRADE_AT } }} />)
    expect(screen.queryByTestId('billing-past-due-bar')).toBeNull()
  })

  test('declined: says when, links to Settings › Billing with "Pay now"', () => {
    renderWithProviders(<BillingPastDueBar me={{ ...base,
      billingNotice: { kind: 'past_due', reason: 'declined', downgradeAt: DOWNGRADE_AT } }} />)
    const bar = screen.getByTestId('billing-past-due-bar')
    expect(bar.textContent).toContain("We couldn't renew your subscription.")
    expect(bar.textContent).toContain('3:00 AM (Cairo time)')
    const link = screen.getByTestId('billing-past-due-bar-link')
    expect(link.getAttribute('href')).toBe('/settings?tab=billing')
    expect(link.textContent).toBe('Pay now')
  })
})

describe('Settings › Billing past_due panel', () => {
  test('shows the exact downgrade time, amount, card and both actions', async () => {
    renderSettings()
    const panel = await screen.findByTestId('billing-past-due')
    expect(panel.textContent).toContain('Your bank declined the renewal')
    expect(screen.getByTestId('billing-past-due-when').textContent).toContain('3:00 AM (Cairo time)')
    expect(panel.textContent).toContain('EGP 999')
    expect(panel.textContent).toContain('•••• 1019')
    expect(within(panel).getByTestId('billing-pay-now')).toBeTruthy()
    expect(within(panel).getByTestId('billing-another-card')).toBeTruthy()
  })

  test('Pay now: ONE POST /billing/pay-now, shows the result, reloads the page data', async () => {
    renderSettings()
    const btn = within(await screen.findByTestId('billing-pay-now')).getByRole('button')
    overview = { subscription: { state: 'active', planCode: 'plus', interval: 'month',
      currentPeriodEnd: '2027-01-02T08:00:00Z' }, plans: [] }
    await userEvent.click(btn)
    expect(await screen.findByTestId('billing-pay-result')).toHaveTextContent('your subscription is active again')
    expect(calls.filter(c => c.url.endsWith('/billing/pay-now') && c.method === 'POST')).toHaveLength(1)
    await waitFor(() => expect(screen.queryByTestId('billing-past-due')).toBeNull())
  })

  test('a refusal shows the server message (e.g. the daily limit)', async () => {
    payNow = { status: 429, body: { code: 'PAY_NOW_LIMIT',
      message_en: "You've tried your saved card 3 times today. Use another card, or try again tomorrow.",
      message_ar: 'x' } }
    renderSettings()
    await userEvent.click(within(await screen.findByTestId('billing-pay-now')).getByRole('button'))
    await waitFor(() => expect(document.body.textContent).toContain("You've tried your saved card 3 times today"))
  })

  test('no tries left today → no Pay now button, the limit note, Use another card still offered', async () => {
    overview = pastDueOverview({ savedCardTriesLeft: 0 })
    renderSettings()
    const panel = await screen.findByTestId('billing-past-due')
    expect(within(panel).queryByTestId('billing-pay-now')).toBeNull()
    expect(within(panel).getByTestId('billing-another-card')).toBeTruthy()
    expect(panel.textContent).toContain("You've tried your saved card 3 times today")
  })

  test('a payment being confirmed → no buttons', async () => {
    overview = pastDueOverview({ processing: true })
    renderSettings()
    const panel = await screen.findByTestId('billing-past-due')
    expect(panel.textContent).toContain('A payment is being confirmed')
    expect(within(panel).queryByTestId('billing-pay-now')).toBeNull()
    expect(within(panel).queryByTestId('billing-another-card')).toBeNull()
  })

  test('chargeback (reason other): contact us, no buttons', async () => {
    overview = pastDueOverview({ reason: 'other', canPay: false, amountMinor: undefined,
      processing: undefined, savedCardTriesLeft: undefined })
    renderSettings()
    const panel = await screen.findByTestId('billing-past-due')
    expect(panel.textContent).toContain("Your last payment wasn't collected")
    expect(panel.textContent).toContain('Contact us')
    expect(within(panel).queryByRole('button')).toBeNull()
  })

  test('Use another card leaves for Kashier only', async () => {
    const assign = vi.fn()
    vi.stubGlobal('location', { ...window.location, assign })
    renderSettings()
    await userEvent.click(within(await screen.findByTestId('billing-another-card')).getByRole('button'))
    await waitFor(() => expect(assign).toHaveBeenCalledWith('https://payments.kashier.io/session/abc'))
    expect(calls.filter(c => c.url.endsWith('/billing/pay-now/session') && c.method === 'POST')).toHaveLength(1)
  })
})

describe('Payment history polish (H)', () => {
  test('not charged: muted + line-through amount; charged back status; recovery description', async () => {
    overview = { subscription: { state: 'active', planCode: 'plus', interval: 'month' }, plans: [] }
    renderSettings()
    const row = await screen.findByTestId('billing-payment-n1')
    expect(within(row).getByTestId('billing-payment-amount').className).toContain('line-through')
    const cb = screen.getByTestId('billing-payment-c1')
    expect(cb.textContent).toContain('Charged back')
    expect(cb.textContent).toContain('renewal (another card)')
    expect(within(cb).getByTestId('billing-payment-amount').className).not.toContain('line-through')
  })
})
