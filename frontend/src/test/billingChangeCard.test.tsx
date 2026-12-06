import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { Route, Routes } from 'react-router-dom'
import SettingsPage from '../pages/settings/SettingsPage'
import BillingReturn from '../pages/billing/BillingReturn'
import { resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'

// Change card — Settings › Billing › Payment method (active subscribers) and the return page's card_update copy.
// Revert checks: the card rendered without `cardUpdate` → p5 red; the confirm dialog skipped (straight to Kashier)
// → p2 red; the error shown at the bottom instead of inside the card → p3 red; the past-due card given a button → p4
// red; BillingReturn's card_update branch removed → r1 / r2 red.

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

let overview: Record<string, unknown>
let cardStart: { status: number; body: unknown }
let current: Record<string, unknown>
let calls: { url: string; method: string; body?: string }[]

function backend(url: string, opts?: RequestInit) {
  calls.push({ url, method: opts?.method ?? 'GET', body: typeof opts?.body === 'string' ? opts.body : undefined })
  if (url.endsWith('/billing')) return fakeResponse(overview)
  if (url.endsWith('/billing/card')) return fakeResponse(cardStart.body, cardStart.status)
  if (url.endsWith('/billing/checkout/current')) return fakeResponse(current)
  if (url.includes('/billing/payments')) return fakeResponse({ payments: [], page: 0, size: 20, hasMore: false })
  return fakeResponse({})
}

const CARD_UPDATE = { available: true, processing: false, amountMinor: 100 }

function activeOverview(extra: Record<string, unknown> = {}) {
  return {
    subscription: { state: 'active', planCode: 'plus', interval: 'month', currentPeriodEnd: '2027-01-05T08:00:00Z' },
    plans: [],
    card: { brand: 'Visa', last4: '1019', expMonth: 9, expYear: 2029, expiringSoon: false },
    cardUpdate: CARD_UPDATE,
    ...extra,
  }
}

beforeEach(() => {
  calls = []
  overview = activeOverview()
  cardStart = { status: 200, body: { attemptId: 'a1', redirectUrl: 'https://payments.kashier.io/session/abc' } }
  current = { status: 'confirming', kind: 'card_update' }
  setAccessToken('test-token-change-card')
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

function renderReturn() {
  stubFetchWithShellDefaults(vi.fn(backend))
  return renderWithProviders(<Routes><Route path="/billing/return" element={<BillingReturn />} /></Routes>,
    { initialEntries: ['/billing/return'] })
}

describe('Settings › Billing › Payment method', () => {
  test('p1: active — the saved card, a secondary Change card, the section anchor', async () => {
    renderSettings()
    const card = await screen.findByTestId('billing-payment-method')
    expect(card.id).toBe('payment-method')
    expect(within(card).getByText('Visa •••• 1019')).toBeInTheDocument()
    expect(within(card).getByText('Expires 09/2029')).toBeInTheDocument()
    expect(within(card).queryByTestId('billing-card-expiring')).toBeNull()
    expect(within(card).getByTestId('billing-change-card').querySelector('button')?.disabled).toBe(false)
    // the existing sections are still there
    expect(screen.getByTestId('billing-current')).toBeInTheDocument()
  })

  test('p2: Change card → the confirm dialog (EGP 1, kept) → Continue → POST /billing/card → Kashier', async () => {
    const assign = vi.fn()
    vi.stubGlobal('location', { ...window.location, assign })
    renderSettings()
    await userEvent.click(within(await screen.findByTestId('billing-change-card')).getByRole('button'))
    expect(calls.some(c => c.url.endsWith('/billing/card'))).toBe(false)   // nothing sent before confirming
    const dialog = screen.getByTestId('billing-change-card-dialog')
    expect(within(dialog).getByText("We charge EGP 1 to check your card. It isn't refunded.")).toBeInTheDocument()
    expect(within(dialog).getByText('Visa •••• 1019 is removed once the new card is saved.')).toBeInTheDocument()
    await userEvent.click(within(screen.getByTestId('billing-change-card-continue')).getByRole('button'))
    const post = calls.find(c => c.url.endsWith('/billing/card'))
    expect(post?.method).toBe('POST')
    expect(post?.body).toBeUndefined()   // no amount, no card — the server decides
    expect(assign).toHaveBeenCalledWith('https://payments.kashier.io/session/abc')
  })

  test('p3: refused → the message inside the card, never a redirect', async () => {
    cardStart = { status: 429, body: { code: 'CARD_UPDATE_LIMIT',
      message_en: "You've started a card change 3 times today. Try again tomorrow.", message_ar: 'x' } }
    const assign = vi.fn()
    vi.stubGlobal('location', { ...window.location, assign })
    renderSettings()
    await userEvent.click(within(await screen.findByTestId('billing-change-card')).getByRole('button'))
    await userEvent.click(within(screen.getByTestId('billing-change-card-continue')).getByRole('button'))
    const card = screen.getByTestId('billing-payment-method')
    expect((await within(card).findByTestId('billing-payment-method-error')).textContent)
      .toBe("You've started a card change 3 times today. Try again tomorrow.")
    expect(screen.getAllByText("You've started a card change 3 times today. Try again tomorrow.")).toHaveLength(1)
    expect(screen.queryByTestId('billing-change-card-dialog')).toBeNull()
    expect(assign).not.toHaveBeenCalled()
  })

  test('p3b: a redirect that is not Kashier is never followed', async () => {
    cardStart = { status: 200, body: { attemptId: 'a1', redirectUrl: 'https://evil.example/x' } }
    const assign = vi.fn()
    vi.stubGlobal('location', { ...window.location, assign })
    renderSettings()
    await userEvent.click(within(await screen.findByTestId('billing-change-card')).getByRole('button'))
    await userEvent.click(within(screen.getByTestId('billing-change-card-continue')).getByRole('button'))
    expect(await screen.findByTestId('billing-payment-method-error')).toBeInTheDocument()
    expect(assign).not.toHaveBeenCalled()
  })

  test('p4: expiring soon — amber, the renewal date, Change card primary; past_due — read-only', async () => {
    overview = activeOverview({ card: { brand: 'Visa', last4: '1019', expMonth: 11, expYear: 2026, expiringSoon: true } })
    const { unmount } = renderSettings()
    const row = await screen.findByTestId('billing-card-expiring')
    expect(row.textContent).toContain('Expires 11/2026 — before your renewal on 5 January')
    expect(screen.getByText("Change it now so your renewal doesn't fail. We also email you about this.")).toBeInTheDocument()
    unmount()

    overview = { ...activeOverview({ cardUpdate: { ...CARD_UPDATE, available: false } }),
      subscription: { state: 'past_due', planCode: 'plus', interval: 'month', currentPeriodEnd: '2026-12-02T08:00:00Z' },
      pastDue: { since: '2026-12-02T08:00:00Z', downgradeAt: '2026-12-04T01:00:00Z', reason: 'declined',
        amountMinor: 99900, card: { brand: 'Visa', last4: '1019' }, canPay: true, processing: false, savedCardTriesLeft: 3 } }
    renderSettings()
    const card = await screen.findByTestId('billing-payment-method')
    expect(within(card).getByText('Visa •••• 1019')).toBeInTheDocument()
    expect(within(card).queryByTestId('billing-change-card')).toBeNull()
    expect(within(card).queryByTestId('billing-card-expiring')).toBeNull()
    expect(screen.getByTestId('billing-another-card')).toBeInTheDocument()   // the action stays in the past-due panel
  })

  test('p5: no card (trial / Free) — the dashed note; switch off (no cardUpdate) — no section at all', async () => {
    overview = { subscription: { state: 'trialing', planCode: 'max' }, plans: [],
      cardUpdate: { ...CARD_UPDATE, available: false } }
    const { unmount } = renderSettings()
    const card = await screen.findByTestId('billing-payment-method')
    expect(within(card).getByText("No card saved. You add one on Kashier's page when you choose a plan.")).toBeInTheDocument()
    expect(within(card).queryByTestId('billing-change-card')).toBeNull()
    unmount()

    overview = { subscription: { state: 'active', planCode: 'plus', interval: 'month' }, plans: [] }
    renderSettings()
    await screen.findByTestId('billing-current')
    expect(screen.queryByTestId('billing-payment-method')).toBeNull()
  })

  test('p6: a payment in progress — Change card disabled with a note', async () => {
    overview = activeOverview({ cardUpdate: { ...CARD_UPDATE, processing: true } })
    renderSettings()
    const card = await screen.findByTestId('billing-payment-method')
    expect(within(card).getByTestId('billing-change-card').querySelector('button')?.disabled).toBe(true)
    expect(within(card).getByRole('status')).toBeInTheDocument()
  })
})

describe('Billing return — card update', () => {
  test('r1: saved → "Card updated" with the new card, back to the payment method', async () => {
    current = { status: 'active', kind: 'card_update', card: { brand: 'Mastercard', last4: '4444' } }
    renderReturn()
    expect(await screen.findByText('Card updated. Your renewals now use Mastercard •••• 4444.')).toBeInTheDocument()
    expect(screen.queryByText("You're all set")).toBeNull()
    expect(screen.getByRole('link', { name: 'Back to Billing' }))
      .toHaveAttribute('href', '/settings?tab=billing#payment-method')
  })

  test('r2: not saved → nothing changed, the old card stays', async () => {
    current = { status: 'declined', kind: 'card_update' }
    renderReturn()
    expect(await screen.findByText("The new card wasn't saved")).toBeInTheDocument()
    expect(screen.getByText(/nothing changed — your renewals still use your saved card/)).toBeInTheDocument()
    expect(screen.queryByText('Payment declined')).toBeNull()
  })

  test('r3: a first payment keeps its own copy', async () => {
    current = { status: 'active', planCode: 'plus', interval: 'month' }
    renderReturn()
    expect(await screen.findByText("You're all set")).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Back to Billing' })).toHaveAttribute('href', '/settings?tab=billing')
  })
})
