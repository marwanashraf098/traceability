import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { Route, Routes } from 'react-router-dom'
import SettingsPage from '../pages/settings/SettingsPage'
import { resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'
import en from '../locales/en.json'
import ar from '../locales/ar.json'

// Kashier billing S5b — Settings › Billing › Payment history: rows from GET /billing/payments, newest first as the
// server sends them, a "Test" chip on test-mode charges, a dash for payments made before receipts existed, and paging.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

const PAID = {
  id: 'p1', date: '2026-12-02T10:00:00Z', kind: 'renewal', planCode: 'plus', interval: 'month',
  periodFrom: '2026-12-02', periodTo: '2027-01-01', amountMinor: 99900, currency: 'EGP',
  card: { brand: 'Visa', last4: '1019' }, status: 'paid', receiptNumber: 'TRC-TEST-2026-000002', test: true,
}
const DECLINED = {
  id: 'p2', date: '2026-11-02T10:00:00Z', kind: 'renewal', planCode: 'plus', interval: 'month', amountMinor: 99900,
  currency: 'EGP', card: { last4: '4242' }, status: 'declined', test: false,
}
const OLD_PAID = {
  id: 'p3', date: '2026-11-01T10:00:00Z', kind: 'first', planCode: 'plus', interval: 'month',
  periodFrom: '2026-11-01', periodTo: '2026-12-01', amountMinor: 99900, currency: 'EGP', status: 'paid', test: false,
}

let pages: Record<number, unknown>
let calls: string[]

function fakeResponse(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
  })
}

function backend(url: string) {
  calls.push(url)
  if (url.endsWith('/billing')) {
    return fakeResponse({ subscription: { state: 'active', planCode: 'plus', interval: 'month',
      currentPeriodEnd: '2027-01-02T00:00:00Z' }, plans: [] })
  }
  const m = url.match(/\/billing\/payments\?page=(\d+)&size=20$/)
  if (m) return fakeResponse(pages[Number(m[1])] ?? { payments: [], page: Number(m[1]), size: 20, hasMore: false })
  return fakeResponse({})
}

beforeEach(() => {
  calls = []
  pages = { 0: { payments: [PAID, DECLINED], page: 0, size: 20, hasMore: true },
            1: { payments: [OLD_PAID], page: 1, size: 20, hasMore: false } }
  setAccessToken('test-token-billing-s5b')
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

describe('Settings › Billing › Payment history', () => {
  test('rows: date, description, period, amount, card, status, receipt; Test chip; dash without a receipt', async () => {
    renderSettings()
    const paid = await screen.findByTestId('billing-payment-p1')
    expect(paid).toHaveTextContent('2 Dec 2026')
    expect(paid).toHaveTextContent('Plus · Monthly · renewal')
    expect(paid).toHaveTextContent('2 Dec 2026 – 1 Jan 2027')
    expect(paid).toHaveTextContent('EGP 999.00')
    expect(paid).toHaveTextContent('Visa •••• 1019')
    expect(paid).toHaveTextContent('Paid')
    expect(paid).toHaveTextContent('TRC-TEST-2026-000002')
    expect(within(paid).getByTestId('billing-payment-test')).toHaveTextContent('Test')

    const declined = screen.getByTestId('billing-payment-p2')
    expect(declined).toHaveTextContent('Declined')
    expect(declined).toHaveTextContent('Card •••• 4242')
    expect(within(declined).queryByTestId('billing-payment-test')).not.toBeInTheDocument()
    expect(declined).toHaveTextContent('—')
  })

  test('paging: Older loads page 1, Newer goes back', async () => {
    const user = userEvent.setup()
    renderSettings()
    await screen.findByTestId('billing-payment-p1')
    expect(screen.getByRole('button', { name: 'Newer' })).toBeDisabled()
    await user.click(screen.getByRole('button', { name: 'Older' }))
    const old = await screen.findByTestId('billing-payment-p3')
    expect(old).toHaveTextContent('first payment')
    expect(old).toHaveTextContent('—')
    expect(screen.queryByTestId('billing-payment-p1')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Older' })).toBeDisabled()
    await user.click(screen.getByRole('button', { name: 'Newer' }))
    await screen.findByTestId('billing-payment-p1')
    expect(calls.filter(c => c.includes('/billing/payments'))).toEqual([
      expect.stringContaining('page=0&size=20'), expect.stringContaining('page=1&size=20'),
      expect.stringContaining('page=0&size=20')])
  })

  test('no payments → empty line', async () => {
    pages = { 0: { payments: [], page: 0, size: 20, hasMore: false } }
    renderSettings()
    expect(await screen.findByText('No payments yet.')).toBeInTheDocument()
  })

  test('Arabic has every payment-history string English has', () => {
    const keys = (o: Record<string, unknown>, prefix = ''): string[] => Object.entries(o).flatMap(([k, v]) =>
      v && typeof v === 'object' ? keys(v as Record<string, unknown>, `${prefix}${k}.`) : [`${prefix}${k}`])
    const enH = (en as { settings: { billing: { history: Record<string, unknown> } } }).settings.billing.history
    const arH = (ar as { settings: { billing: { history: Record<string, unknown> } } }).settings.billing.history
    expect(keys(arH).sort()).toEqual(keys(enH).sort())
    expect((arH.status as Record<string, string>).paid).toBe('مدفوع')
  })
})
