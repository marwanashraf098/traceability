import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { render, screen, waitFor, cleanup } from '@testing-library/react'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import i18next from 'i18next'
import en from '../locales/en.json'
import ar from '../locales/ar.json'
import * as api from '../api'
import { ConnectedSummary } from '../pages/onboarding/OnboardingGate'
import { renderWithProviders } from './renderWithProviders'
import ConnectionsTab from '../pages/settings/ConnectionsTab'

// Shopify 2.2.2, PR 1 / S4 — with the legacy install flow the server sends reconnect / marketsReconnect in place of
// openAppUrl / marketsRequestUrl, and the owner's Reconnect asks Shopify for the permissions.
//
//   r1 notice: "Reconnect to approve" → shopifyInitiate() with no withMarkets → the browser goes to Shopify
//   r2 notice: "Reconnect to allow" (read_markets) → shopifyInitiate({ withMarkets: true })
//   r3 a manager sees neither button
//   r4 Reconnect fails → an error line, the button usable again
//   r5 onboarding gate (market-driven, owner): the read_markets ask is a Reconnect button with withMarkets
//   r6 Arabic copy (onboarding gate)
//   r7 managed install (openAppUrl / marketsRequestUrl) is unchanged: links, no Reconnect button
//
// Revert checks (run 2026-12-12): NewPermissionsNotice back to the openAppUrl / marketsRequestUrl-only version →
// r1, r2, r4 red; ShippingRatesInstruction without the Reconnect block → r5, r6 red.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return {
    ...actual,
    getConnections: vi.fn(),
    listLocations: vi.fn(),
    getRoleFromToken: vi.fn(),
    shopifyInitiate: vi.fn(),
  }
})

const CONSENT = 'https://legacy-test.myshopify.com/admin/oauth/authorize?client_id=c&scope=read_products,read_markets'

function i18nFor(lng: 'en' | 'ar') {
  const inst = i18next.createInstance()
  inst.use(initReactI18next).init({
    lng, fallbackLng: 'en', initImmediate: false,
    resources: { en: { translation: en }, ar: { translation: ar } }, interpolation: { escapeValue: false },
  })
  return inst
}

function connections(shopify: Partial<api.ConnectionsStatus['shopify']>): api.ConnectionsStatus {
  return {
    shopify: { connected: true, storeId: 's', shopDomain: 'legacy-test.myshopify.com', connectionType: 'oauth',
      status: 'connected', importStatus: 'completed', lastSyncAt: '2026-12-11T00:00:00Z', locationState: 'active',
      tracedLocationNumber: '115488981283', ...shopify },
    bosta: { connected: false, businessName: null, pickupMode: null, awbFormat: null, awbLang: null },
    customAppAvailable: false, oauthAvailable: true,
    shopifySetup: { appUrl: '', redirectUrl: '', webhookApiVersion: '', scopes: [] },
  } as api.ConnectionsStatus
}

let hrefSet: string | null
const realLocation = window.location

beforeEach(() => {
  cleanup(); vi.clearAllMocks()
  document.documentElement.dir = 'ltr'
  hrefSet = null
  Object.defineProperty(window, 'location', {
    configurable: true,
    value: { ...realLocation, get href() { return 'http://localhost/' }, set href(v: string) { hrefSet = v } },
  })
  vi.mocked(api.getRoleFromToken).mockReturnValue('owner')
  vi.mocked(api.listLocations).mockResolvedValue([])
  vi.mocked(api.shopifyInitiate).mockResolvedValue({ consentUrl: CONSENT })
})

afterEach(() => {
  Object.defineProperty(window, 'location', { configurable: true, value: realLocation })
})

describe('connections notice — legacy install flow', () => {
  test('r1 Reconnect to approve → initiate without withMarkets → Shopify', async () => {
    vi.mocked(api.getConnections).mockResolvedValue(connections({ newPermissions: { reconnect: true } }))
    renderWithProviders(<ConnectionsTab readOnly={false} />)
    const btn = await screen.findByTestId('shopify-new-permissions-reconnect')
    expect(screen.getByTestId('shopify-new-permissions'))
      .toHaveTextContent('Reconnect your store and approve them in Shopify')
    await userEvent.click(btn)
    await waitFor(() => expect(hrefSet).toBe(CONSENT))
    expect(api.shopifyInitiate).toHaveBeenCalledWith(undefined)
    expect(screen.queryByTestId('shopify-markets-permission')).toBeNull()
  })

  test('r2 Reconnect to allow → initiate withMarkets', async () => {
    vi.mocked(api.getConnections).mockResolvedValue(connections({ newPermissions: { marketsReconnect: true } }))
    renderWithProviders(<ConnectionsTab readOnly={false} />)
    await userEvent.click(await screen.findByTestId('shopify-markets-permission-reconnect'))
    await waitFor(() => expect(hrefSet).toBe(CONSENT))
    expect(api.shopifyInitiate).toHaveBeenCalledWith({ withMarkets: true })
    expect(screen.queryByTestId('shopify-new-permissions')).toBeNull()
  })

  test('r3 a manager sees neither button', async () => {
    vi.mocked(api.getRoleFromToken).mockReturnValue('manager')
    vi.mocked(api.getConnections).mockResolvedValue(connections({
      newPermissions: { reconnect: true, marketsReconnect: true } }))
    renderWithProviders(<ConnectionsTab readOnly={false} />)
    await waitFor(() => expect(api.getConnections).toHaveBeenCalled())
    await waitFor(() => expect(screen.queryByText('legacy-test.myshopify.com')).toBeTruthy())
    expect(screen.queryByTestId('shopify-new-permissions-reconnect')).toBeNull()
    expect(screen.queryByTestId('shopify-markets-permission-reconnect')).toBeNull()
  })

  test('r4 Reconnect fails → an error line, the button usable again', async () => {
    vi.mocked(api.shopifyInitiate).mockRejectedValue(new Error('x'))
    vi.mocked(api.getConnections).mockResolvedValue(connections({ newPermissions: { reconnect: true } }))
    renderWithProviders(<ConnectionsTab readOnly={false} />)
    const btn = await screen.findByTestId('shopify-new-permissions-reconnect')
    await userEvent.click(btn)
    expect(await screen.findByTestId('shopify-new-permissions-error')).toHaveTextContent("Couldn't open Shopify")
    expect(btn).not.toBeDisabled()
    expect(hrefSet).toBeNull()
  })

  test('r6 Arabic copy on the onboarding gate', async () => {
    vi.mocked(api.getConnections).mockResolvedValue(connections({ tracedMainShipping: 'add_to_shipping_rates',
      tracedShippingModel: 'market_driven', newPermissions: { marketsReconnect: true } }))
    render(<I18nextProvider i18n={i18nFor('ar')}><ConnectedSummary name="Mona" onContinue={() => {}} /></I18nextProvider>)
    const btn = await screen.findByTestId('traced-shipping-allow-markets-reconnect')
    expect(btn.textContent).toBe(ar.connections.shopify.newPermissions.marketsReconnectCta)
    expect(ar.connections.shopify.newPermissions.marketsReconnectCta)
      .not.toBe(en.connections.shopify.newPermissions.marketsReconnectCta)
  })

  test('r7 managed install keeps the links and shows no Reconnect button', async () => {
    vi.mocked(api.getConnections).mockResolvedValue(connections({
      newPermissions: { openAppUrl: 'https://admin.shopify.com/store/x/apps/traced',
        marketsRequestUrl: 'https://admin.shopify.com/store/x/oauth/install?optional_scopes=read_markets' } }))
    renderWithProviders(<ConnectionsTab readOnly={false} />)
    await screen.findByTestId('shopify-markets-permission-link')
    expect(screen.queryByTestId('shopify-new-permissions-reconnect')).toBeNull()
    expect(screen.queryByTestId('shopify-markets-permission-reconnect')).toBeNull()
    expect(api.shopifyInitiate).not.toHaveBeenCalled()
  })
})

describe('onboarding gate — legacy install flow', () => {
  test('r5 market-driven: the read_markets ask is a Reconnect button with withMarkets', async () => {
    vi.mocked(api.getConnections).mockResolvedValue(connections({ tracedMainShipping: 'add_to_shipping_rates',
      tracedShippingModel: 'market_driven', newPermissions: { marketsReconnect: true } }))
    render(<I18nextProvider i18n={i18nFor('en')}><ConnectedSummary name="Mona" onContinue={() => {}} /></I18nextProvider>)
    const btn = await screen.findByTestId('traced-shipping-allow-markets-reconnect')
    expect(screen.queryByTestId('traced-shipping-allow-markets-link')).toBeNull()
    await userEvent.click(btn)
    await waitFor(() => expect(hrefSet).toBe(CONSENT))
    expect(api.shopifyInitiate).toHaveBeenCalledWith({ withMarkets: true })
  })
})
