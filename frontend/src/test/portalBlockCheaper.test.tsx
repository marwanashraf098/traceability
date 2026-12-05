import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { Route, Routes } from 'react-router-dom'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import i18n from '../i18n'
import SettingsPage from '../pages/settings/SettingsPage'
import type { CustomerFeeSettings, PortalSettings } from '../api'
import { pricingBody, pricingDraftOf, pricingEdited } from '../pages/settings/portal/savePlan'
import { policySummary } from '../pages/settings/portal/policySummary'
import { refundMethodsApply } from '../pages/settings/portal/refundRules'

// V281 slice 3 — "Block cheaper exchanges" in Settings → Returns portal → Exchange pricing (fees shown only).
//   b1  save plan: sent only when changed (absent = kept); its own edited key
//   b2  summary: "can't pick cheaper"; with "Same price or lower only" → "exactly the price they paid"
//   b3  the switch: one change, Save sends blockCheaper:true; the exact-price note in lower-only mode; "Same-product
//       swaps can refund" hidden while on (value kept); refund methods stop applying with returns off
//   b4  fees hidden → no switch
//   b5  Arabic / RTL

vi.mock('../api', async importOriginal => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

let settings: PortalSettings
let fees: CustomerFeeSettings
let calls: Array<{ method: string; url: string; body?: Record<string, unknown> }>

function json(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data), text: async () => JSON.stringify(data),
  })
}

const PRICING = { anyProduct: true, sameOrLowerOnly: false, maxDifference: null, freeVariantSwaps: false, sameProductSwapRefunds: true }

beforeEach(async () => {
  settings = {
    slug: 'nourstudio', enabled: true, autoApprove: false, returnWindowDays: 14, logoUrl: null, brandColor: '#0F766E',
    policyText: null, pickupBooking: true, portalPickupBooking: true, returnLocationId: 'loc-1',
    returnLocationName: 'Maadi Warehouse', bostaConnected: true, exchangesEnabled: true, font: 'cairo', storeName: 'Nour Studio',
    refundMethods: ['cash'], requirePhotos: false, logo: null, refundsEnabled: true,
  } as PortalSettings
  fees = { visible: true, rules: { exchange: null, refund: null }, merchantFaultReasons: [], overrides: [],
    exchangePricing: { ...PRICING } } as CustomerFeeSettings
  calls = []
  stubFetchWithShellDefaults(vi.fn((url: string, opts: RequestInit = {}) => {
    const method = (opts.method ?? 'GET').toUpperCase()
    const body = typeof opts.body === 'string' ? JSON.parse(opts.body) : undefined
    calls.push({ method, url, body })
    if (url.includes('/customer-fees/areas')) return json([])
    if (url.endsWith('/customer-fees/exchange-pricing') && method === 'PUT') {
      fees = { ...fees, exchangePricing: { ...fees.exchangePricing, ...body } }
      return json(fees)
    }
    if (url.includes('/customer-fees')) return json(fees)
    if (url.includes('/other-couriers')) return json({ available: false, enabled: false, since: null })
    if (url.includes('/bosta/return-locations')) return json([{ id: 'loc-1', name: 'Maadi Warehouse', cityName: 'Cairo', isDefault: true }])
    if (url.endsWith('/tenant/portal-settings') && method === 'PUT') { settings = { ...settings, ...body }; return json(settings) }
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
  await screen.findByTestId('block-cheaper')
  return user
}
const pricingPut = () => calls.find(c => c.method === 'PUT' && c.url.endsWith('/exchange-pricing'))
const blockSwitch = () => screen.getByRole('switch', { name: 'Block cheaper exchanges' })

describe('Block cheaper exchanges', () => {
  test('b1 — save plan: only when changed, its own edited key', () => {
    const d = pricingDraftOf(PRICING)
    expect(d.blockCheaper).toBe(false)
    expect(pricingBody(d, PRICING)).not.toHaveProperty('blockCheaper')
    expect(pricingEdited(PRICING, d)).toEqual([])
    const on = { ...d, blockCheaper: true }
    expect(pricingBody(on, PRICING).blockCheaper).toBe(true)
    expect(pricingEdited(PRICING, on)).toEqual(['pricing.blockCheaper'])
    expect(pricingBody({ ...d, blockCheaper: false }, { ...PRICING, blockCheaper: true }).blockCheaper).toBe(false)
  })

  test('b2 — summary lines', () => {
    const base = { enabled: true, windowDays: 14, otherCouriers: null, requirePhotos: false, autoApprove: false, pickupBooking: false,
      exchanges: true, refundMethods: [] }
    const fee = (p: object) => ({ ...base, fees: { anyProduct: true, freeVariantSwaps: false, sameOrLowerOnly: false, maxDifference: null,
      rules: { exchange: null, refund: null }, ...p } })
    const keys = (p: object) => policySummary(fee(p)).map(l => l.key)
    expect(keys({})).not.toContain('cheaperBlocked')
    expect(keys({ blockCheaper: true })).toEqual(expect.arrayContaining(['priceNoLimit', 'cheaperBlocked']))
    expect(keys({ blockCheaper: true, sameOrLowerOnly: true })).toContain('priceExact')
    expect(keys({ blockCheaper: true, sameOrLowerOnly: true })).not.toContain('priceLower')
    expect(refundMethodsApply({ refundsOn: false, exchangesOn: true, pricing: { ...PRICING, blockCheaper: true } })).toBe(false)
  })

  test('b3 — the switch: save, exact note, same-product refunds hidden (kept)', async () => {
    const user = await open()
    expect(screen.getByRole('switch', { name: 'Same-product swaps can refund the customer' })).toBeChecked()
    await user.click(blockSwitch())
    expect(screen.getByText('1 unsaved change')).toBeInTheDocument()
    expect(screen.queryByRole('switch', { name: 'Same-product swaps can refund the customer' })).toBeNull()
    expect(screen.queryByTestId('block-cheaper-exact')).toBeNull()
    expect(screen.getAllByTestId('policy-line').map(l => l.textContent)).toContain("They can't pick an item that costs less than they paid.")
    await user.click(screen.getByRole('radio', { name: /^Same price or lower only/ }))
    expect(screen.getByTestId('block-cheaper-exact')).toHaveTextContent('Customers can only pick items at exactly the price they paid.')

    await user.click(screen.getByRole('button', { name: 'Save changes' }))
    await waitFor(() => expect(pricingPut()).toBeDefined())
    expect(pricingPut()!.body).toMatchObject({ blockCheaper: true, sameOrLowerOnly: true })
    expect(pricingPut()!.body).not.toHaveProperty('sameProductSwapRefunds')

    await user.click(blockSwitch())
    expect(screen.getByRole('switch', { name: 'Same-product swaps can refund the customer' })).toBeChecked()
  })

  test('b4 — fees hidden: no switch', async () => {
    fees = { ...fees, visible: false }
    renderWithProviders(
      <I18nextProvider i18n={i18n}><Routes><Route path="/settings" element={<SettingsPage />} /></Routes></I18nextProvider>,
      { initialEntries: ['/settings?tab=portal'] })
    await screen.findByDisplayValue('nourstudio')
    expect(screen.queryByTestId('block-cheaper')).toBeNull()
  })

  test('b5 — Arabic / RTL', async () => {
    await i18n.changeLanguage('ar')
    const user = await open()
    expect(document.documentElement.dir).toBe('rtl')
    await user.click(within(screen.getByTestId('block-cheaper')).getByRole('switch', { name: 'منع الاستبدال بمنتج أرخص' }))
    await user.click(screen.getByRole('radio', { name: /^بنفس السعر أو أقل فقط/ }))
    expect(screen.getByTestId('block-cheaper-exact')).toHaveTextContent('يمكن للعملاء اختيار منتجات بنفس السعر الذي دفعوه تمامًا فقط.')
  })
})
