import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { Route, Routes } from 'react-router-dom'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import i18n from '../i18n'
import SettingsPage from '../pages/settings/SettingsPage'
import type { CustomerFeeSettings, PortalSettings } from '../api'

// V281 slice 2 — Settings → Returns portal → "Allow returns (refunds)" (first row of Eligibility), in the one draft.
//   s1  turning it off: one unsaved change, Save sends refundsEnabled:false only; exchanges then locked on (note); the
//       approval note; the summary's returns-off line; refund methods greyed (fees hidden: never asked), values kept
//   s2  exchanges off in the draft → returns locked on (note); booking off would cascade exchanges off while returns
//       are off → booking locked (note)
//   s3  fees shown: the return fee row greyed with its note; methods apply again when another product is allowed
//   s4  the backend's 409 RETURNS_NEEDS_EXCHANGES lands on the switch
//   s5  Arabic / RTL

vi.mock('../api', async importOriginal => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

let settings: PortalSettings
let fees: CustomerFeeSettings
let putAnswer: [number, unknown] | null
let calls: Array<{ method: string; url: string; body?: Record<string, unknown> }>

function json(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data), text: async () => JSON.stringify(data),
  })
}

beforeEach(async () => {
  settings = {
    slug: 'nourstudio', enabled: true, autoApprove: true, returnWindowDays: 14, logoUrl: null, brandColor: '#0F766E',
    policyText: null, pickupBooking: true, portalPickupBooking: true, returnLocationId: 'loc-1',
    returnLocationName: 'Maadi Warehouse', bostaConnected: true, exchangesEnabled: true, font: 'cairo', storeName: 'Nour Studio',
    refundMethods: ['instapay'], requirePhotos: false, logo: null, refundsEnabled: true,
  } as PortalSettings
  fees = {
    visible: false, rules: { exchange: null, refund: null }, merchantFaultReasons: [], overrides: [],
    exchangePricing: { anyProduct: false, sameOrLowerOnly: false, maxDifference: null, freeVariantSwaps: true },
  } as CustomerFeeSettings
  putAnswer = null
  calls = []
  stubFetchWithShellDefaults(vi.fn((url: string, opts: RequestInit = {}) => {
    const method = (opts.method ?? 'GET').toUpperCase()
    const body = typeof opts.body === 'string' ? JSON.parse(opts.body) : undefined
    calls.push({ method, url, body })
    if (url.includes('/customer-fees/areas')) return json([])
    if (url.includes('/customer-fees')) return json(fees)
    if (url.includes('/other-couriers')) return json({ available: false, enabled: false, since: null })
    if (url.includes('/bosta/return-locations')) return json([{ id: 'loc-1', name: 'Maadi Warehouse', cityName: 'Cairo', isDefault: true }])
    if (url.endsWith('/tenant/portal-settings') && method === 'PUT') {
      if (putAnswer) return json(putAnswer[1], putAnswer[0])
      settings = { ...settings, ...body }
      return json(settings)
    }
    if (url.includes('/tenant/portal-settings')) return json(settings)
    if (url.includes('/variants?')) return json({ items: [], total: 0 })
    return json({})
  }))
  Element.prototype.scrollIntoView = vi.fn()
  await i18n.changeLanguage('en')
})

afterEach(async () => {
  vi.unstubAllGlobals()
  await i18n.changeLanguage('en')
  document.documentElement.dir = 'ltr'
})

async function open() {
  const user = userEvent.setup()
  renderWithProviders(
    <I18nextProvider i18n={i18n}><Routes><Route path="/settings" element={<SettingsPage />} /></Routes></I18nextProvider>,
    { initialEntries: ['/settings?tab=portal'] })
  await screen.findByDisplayValue('nourstudio')
  return user
}
const lastPut = () => [...calls].reverse().find(c => c.method === 'PUT' && c.url.endsWith('/tenant/portal-settings'))
const returnsSwitch = () => screen.getByRole('switch', { name: 'Allow returns (refunds)' })
const exchangesSwitch = () => screen.getByRole('switch', { name: 'Allow exchanges' })
const lines = () => screen.getAllByTestId('policy-line').map(l => l.textContent)

describe('Allow returns (refunds)', () => {
  test('s1 — off: one change, refundsEnabled:false sent; exchanges locked; approval note; summary; methods greyed', async () => {
    const user = await open()
    expect(within(document.getElementById('portal-eligibility')!).getByRole('switch', { name: 'Allow returns (refunds)' })).toBeChecked()
    expect(screen.queryByTestId('refund-methods-not-asked')).toBeNull()
    await user.click(returnsSwitch())
    expect(screen.getByText('1 unsaved change')).toBeInTheDocument()
    expect(screen.getByTestId('refunds-off')).toHaveTextContent('Returns are off. Customers can only ask for an exchange.')
    expect(exchangesSwitch()).toBeDisabled()
    expect(screen.getByTestId('exchanges-note')).toHaveTextContent('Turn on returns first')
    expect(screen.getByTestId('approval-exchanges-only')).toBeInTheDocument()
    expect(lines()).toContain('Returns are off — customers can only ask for an exchange.')
    expect(lines().some(l => /approved automatically/.test(l ?? ''))).toBe(false)
    expect(screen.getByTestId('refund-methods-not-asked')).toBeInTheDocument()
    const instapay = within(screen.getByTestId('refund-methods-settings')).getAllByRole('checkbox')
    expect(instapay.every(c => (c as HTMLInputElement).disabled)).toBe(true)
    expect(instapay.some(c => (c as HTMLInputElement).checked)).toBe(true)          // kept

    await user.click(screen.getByRole('button', { name: 'Save changes' }))
    await waitFor(() => expect(lastPut()).toBeDefined())
    expect(lastPut()!.body!.refundsEnabled).toBe(false)
    expect(lastPut()!.body).not.toHaveProperty('exchangesEnabled')
    expect(lastPut()!.body).not.toHaveProperty('refundMethods')
  })

  test('s2 — exchanges off locks returns on; with returns off, booking off (which would end exchanges) is locked', async () => {
    const user = await open()
    await user.click(exchangesSwitch())
    expect(returnsSwitch()).toBeDisabled()
    expect(screen.getByTestId('refunds-note')).toHaveTextContent('Turn on exchanges first')
    await user.click(exchangesSwitch())
    await user.click(returnsSwitch())
    const booking = screen.getByRole('switch', { name: 'Book Bosta pickups when I approve' })
    expect(booking).toBeDisabled()
    expect(screen.getByText(/Turning this off also turns off exchanges/)).toBeInTheDocument()
  })

  test('s3 — fees shown: the return fee is greyed; another product brings the methods back', async () => {
    fees = { ...fees, visible: true,
      rules: { exchange: null, refund: { kind: 'refund', enabled: true, mode: 'fixed', amount: 50, percent: null, minAmount: null,
        maxAmount: null, waiveMerchantFault: false, updatedAt: '2026-11-05T10:00:00Z' } } } as CustomerFeeSettings
    const user = await open()
    await screen.findByTestId('fee-rule-refund')
    await user.click(returnsSwitch())
    const row = screen.getByTestId('fee-rule-refund')
    expect(within(row).getByTestId('fee-refund-off')).toBeInTheDocument()
    expect(within(row).getByRole('switch')).toBeDisabled()
    expect(within(row).getByRole('switch')).toHaveAttribute('aria-checked', 'true')     // kept
    expect(within(screen.getByTestId('fee-rule-exchange')).getByRole('switch')).toBeEnabled()
    expect(screen.getByTestId('refund-methods-not-asked')).toBeInTheDocument()
    await user.click(screen.getByRole('radio', { name: /^Any product in stock/ }))
    expect(screen.queryByTestId('refund-methods-not-asked')).toBeNull()
  })

  test('s4 — the backend 409 lands on the switch', async () => {
    putAnswer = [409, { field: 'refundsEnabled', error: 'RETURNS_NEEDS_EXCHANGES' }]
    const user = await open()
    await user.click(returnsSwitch())
    await user.click(screen.getByRole('button', { name: 'Save changes' }))
    expect(await screen.findByTestId('error-refundsEnabled')).toHaveTextContent('Keep returns or exchanges on')
  })

  test('s5 — Arabic / RTL', async () => {
    await i18n.changeLanguage('ar')
    const user = await open()
    const sw = screen.getByRole('switch', { name: 'السماح بالإرجاع (استرداد المبلغ)' })
    await user.click(sw)
    expect(screen.getByTestId('refunds-off')).toHaveTextContent('الإرجاع متوقف. يمكن للعملاء طلب استبدال فقط.')
    expect(screen.getByTestId('exchanges-note')).toHaveTextContent('فعّل الإرجاع أولًا')
  })
})
