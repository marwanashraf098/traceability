import { readFileSync, readdirSync, statSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { test, expect, describe, vi, beforeAll, beforeEach, afterEach } from 'vitest'
import { render, screen, waitFor, cleanup, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Routes, Route } from 'react-router-dom'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import i18next from 'i18next'
import en from '../locales/en.json'
import ar from '../locales/ar.json'
import { setAccessToken, clearAccessToken } from '../auth'
import { OwnerOnlyRoute } from '../App'
import { StationProvider } from '../components/StationProvider'
import { ToastProvider } from '../components/ui'
import { refreshSetupStep } from '../setupGate'
import ConnectionsTab from '../pages/settings/ConnectionsTab'

/**
 * App Store requirement 2.3.1 (2026-12-03): Traced never asks for a shop domain.
 *   n1  Settings card, no store, listing URL set → "Install from the Shopify App Store" link to that URL; no input at all
 *   n2  listing URL unset (null) → no button; the copy says to install from the Shopify App Store
 *   n3  a bound (disconnected) store → one-click reconnect; the click sends NO shop; a refusal is shown as sent
 *   n4  a review tenant (/connections hides its old disconnected rows → shopDomain null) → install, never an old shop
 *   n5  onboarding gate step 1 → the install button + the "you'll come back here" line; no input
 *   n6  gate with the listing unset → no button
 *   n7  gate in Arabic, RTL
 *   n8  source: no StoreFinder / resolve-store / custom-connect / myshopify placeholder left; /connect/shopify is
 *       outside SetupGate
 * Fetch is stubbed with the backend's real response shapes (ConnectionsController), so the real api client parses them.
 */

const LISTING = 'https://apps.shopify.com/traced'

function i18nFor(lng: 'en' | 'ar') {
  const inst = i18next.createInstance()
  inst.use(initReactI18next).init({
    lng, fallbackLng: 'en', initImmediate: false,
    resources: { en: { translation: en }, ar: { translation: ar } }, interpolation: { escapeValue: false },
  })
  return inst
}

function token(role: string) {
  return 'h.' + btoa(JSON.stringify({ role, tenant: 't', exp: Math.floor(Date.now() / 1000) + 3600 })) + '.s'
}

function json(status: number, body: unknown) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(body),
    text: async () => JSON.stringify(body),
  })
}

/** GET /api/v1/connections exactly as ConnectionsController writes it for a tenant with no live store. */
function connections(over: { shopDomain?: string | null; listing?: string | null } = {}) {
  const shopDomain = over.shopDomain ?? null
  return {
    shopify: shopDomain
      ? { connected: false, storeId: '7f0c1d9e-0000-4000-8000-000000000001', shopDomain, connectionType: 'oauth',
          status: 'disconnected', importStatus: 'completed', lastSyncAt: null,
          locationState: null, tracedMainShipping: null, tracedLocationNumber: null, tracedShippingModel: null,
          tracedCoveredBy: null, tracedNotAddedFor: [], deliveryProfileNumber: null, tracedMarketCheck: null,
          resendableFailed: 0 }
      : { connected: false, storeId: null, shopDomain: null, connectionType: null, status: 'disconnected',
          importStatus: null, lastSyncAt: null,
          locationState: null, tracedMainShipping: null, tracedLocationNumber: null, tracedShippingModel: null,
          tracedCoveredBy: null, tracedNotAddedFor: [], deliveryProfileNumber: null, tracedMarketCheck: null,
          resendableFailed: 0 },
    bosta: { connected: false, businessName: null, pickupMode: null, awbFormat: null, awbLang: null },
    oauthAvailable: true,
    appStoreListingUrl: over.listing === undefined ? LISTING : over.listing,
  }
}

type Calls = { url: string; init?: RequestInit }[]

function stubApi(opts: { me?: unknown; connections?: unknown; initiate?: { status: number; body: unknown } }): Calls {
  const calls: Calls = []
  vi.stubGlobal('fetch', vi.fn((url: string, init?: RequestInit) => {
    calls.push({ url, init })
    if (url.endsWith('/me')) return json(200, opts.me ?? { role: 'owner', setupStep: null })
    if (url.includes('/connections')) return json(200, opts.connections ?? connections())
    if (url.includes('/shopify/oauth/initiate')) return json(opts.initiate?.status ?? 200, opts.initiate?.body ?? {})
    if (url.includes('/locations')) return json(200, [])
    if (url.includes('/exceptions/count')) return json(200, { count: 0 })
    return json(200, {})
  }))
  return calls
}

function renderCard(lng: 'en' | 'ar' = 'en') {
  return render(
    <StationProvider>
      <MemoryRouter initialEntries={['/settings?tab=connections']}>
        <I18nextProvider i18n={i18nFor(lng)}>
          <ToastProvider>
            <ConnectionsTab readOnly={false} />
          </ToastProvider>
        </I18nextProvider>
      </MemoryRouter>
    </StationProvider>,
  )
}

function renderGate(lng: 'en' | 'ar' = 'en') {
  return render(
    <StationProvider>
      <MemoryRouter initialEntries={['/overview']}>
        <I18nextProvider i18n={i18nFor(lng)}>
          <ToastProvider>
            <Routes>
              <Route path="/overview" element={<OwnerOnlyRoute><div data-testid="screen">overview</div></OwnerOnlyRoute>} />
            </Routes>
          </ToastProvider>
        </I18nextProvider>
      </MemoryRouter>
    </StationProvider>,
  )
}

/** No text input of any kind — textbox role, a raw <input>, a textarea. */
function expectNoInputs(root: HTMLElement) {
  expect(within(root).queryAllByRole('textbox')).toHaveLength(0)
  expect(root.querySelectorAll('input:not([type="hidden"]), textarea')).toHaveLength(0)
}

function shopifyCard(): HTMLElement {
  return screen.getByRole('heading', { name: 'Shopify' }).closest('.card') as HTMLElement
}

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: (query: string) => ({ matches: false, media: query, onchange: null, addListener: () => {},
      removeListener: () => {}, addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false }),
  })
})

beforeEach(() => {
  refreshSetupStep()
  localStorage.removeItem('stationMode')
  setAccessToken(token('owner'))
})

afterEach(() => {
  cleanup()
  clearAccessToken()
  vi.unstubAllGlobals()
  document.documentElement.dir = 'ltr'
})

describe('Settings › Connections — Shopify card', () => {
  test('n1 no store + listing URL → the App Store install link, and no input anywhere in the card', async () => {
    stubApi({})
    renderCard()
    const link = await screen.findByRole('link', { name: /Install from the Shopify App Store/ })
    expect(link).toHaveAttribute('href', LISTING)
    expect(link).not.toHaveAttribute('target')
    const card = shopifyCard()
    expectNoInputs(card)
    expect(card.textContent).not.toMatch(/myshopify/i)
    expect(within(card).queryByRole('button', { name: /Find my store|Set it up myself|Connect my store/ })).toBeNull()
  })

  test('n2 listing URL unset → no button; the copy says where to install from', async () => {
    stubApi({ connections: connections({ listing: null }) })
    renderCard()
    expect(await screen.findByTestId('shopify-install')).toHaveTextContent('Install Traced from the Shopify App Store.')
    expect(screen.queryByTestId('shopify-install-button')).toBeNull()
    expect(screen.queryByRole('link', { name: /Install from the Shopify App Store/ })).toBeNull()
    expectNoInputs(shopifyCard())
  })

  test('n3 a bound store → one-click reconnect that sends no shop; a refusal is shown as sent', async () => {
    const calls = stubApi({
      connections: connections({ shopDomain: 'bound-shop.myshopify.com' }),
      initiate: { status: 409, body: { code: 'STORE_GONE_TEST', message_en: 'Shopify refused this test.', message_ar: 'رفض.' } },
    })
    const user = userEvent.setup()
    renderCard()
    expect(await screen.findByTestId('shopify-linked-shop')).toHaveTextContent('bound-shop.myshopify.com')
    expect(screen.queryByTestId('shopify-install')).toBeNull()
    expectNoInputs(shopifyCard())

    await user.click(screen.getByRole('button', { name: 'Connect with Shopify' }))

    const init = calls.find(c => c.url.includes('/shopify/oauth/initiate'))
    expect(init).toBeDefined()
    expect(init!.init?.method).toBe('POST')
    expect(JSON.parse(String(init!.init?.body))).toEqual({})
    expect(await screen.findByRole('alert')).toHaveTextContent('Shopify refused this test.')
  })

  test('n4 a review tenant (old rows hidden by /connections) sees the install button, never an old shop', async () => {
    stubApi({ connections: connections({ shopDomain: null }) })
    renderCard()
    await screen.findByRole('link', { name: /Install from the Shopify App Store/ })
    expect(screen.queryByTestId('shopify-linked-shop')).toBeNull()
    expect(screen.queryByTestId('shopify-reconnect')).toBeNull()
  })
})

describe('Onboarding gate — step 1', () => {
  test('n5 the install button and the come-back line; no input', async () => {
    stubApi({ me: { role: 'owner', setupStep: 'shopify' } })
    renderGate()
    const step = await screen.findByTestId('onboarding-step-shopify')
    const link = await within(step).findByRole('link', { name: /Install from the Shopify App Store/ })
    expect(link).toHaveAttribute('href', LISTING)
    expect(screen.getByTestId('onboarding-install-come-back'))
      .toHaveTextContent("After you approve Traced in Shopify, you'll come back here to finish setup.")
    expectNoInputs(step)
    expect(screen.queryByTestId('store-finder')).toBeNull()
    expect(screen.queryByTestId('screen')).toBeNull()
  })

  test('n6 listing URL unset → no button, still no input', async () => {
    stubApi({ me: { role: 'owner', setupStep: 'shopify' }, connections: connections({ listing: null }) })
    renderGate()
    const step = await screen.findByTestId('onboarding-step-shopify')
    await waitFor(() => expect(screen.getByTestId('onboarding-install')).toHaveTextContent('Install Traced from the Shopify App Store.'))
    expect(screen.queryByTestId('onboarding-install-button')).toBeNull()
    expectNoInputs(step)
  })

  test('n6b a bound tenant reconnects with one button — no install, no input', async () => {
    stubApi({ me: { role: 'owner', setupStep: 'shopify' }, connections: connections({ shopDomain: 'old-shop.myshopify.com' }) })
    renderGate()
    const step = await screen.findByTestId('onboarding-step-shopify')
    expect(await screen.findByTestId('onboarding-reconnect')).toBeInTheDocument()
    expect(screen.getByTestId('onboarding-linked-shop')).toHaveTextContent('old-shop.myshopify.com')
    expect(screen.queryByTestId('onboarding-install')).toBeNull()
    expectNoInputs(step)
  })

  test('n7 Arabic, RTL', async () => {
    stubApi({ me: { role: 'owner', setupStep: 'shopify' } })
    renderGate('ar')
    const step = await screen.findByTestId('onboarding-step-shopify')
    expect(await within(step).findByRole('link', { name: /التثبيت من متجر تطبيقات Shopify/ })).toHaveAttribute('href', LISTING)
    expect(screen.getByTestId('onboarding-install-come-back')).toHaveTextContent('ستعود إلى هنا لإكمال الإعداد')
    expectNoInputs(step)
  })
})

describe('source', () => {
  const SRC = resolve(__dirname, '..')
  function files(dir: string): string[] {
    return readdirSync(dir).flatMap(f => {
      const p = join(dir, f)
      if (statSync(p).isDirectory()) return f === 'test' || f === 'test-browser' ? [] : files(p)
      return /\.(tsx?|json)$/.test(f) ? [p] : []
    })
  }

  test('n8 nothing asks for a shop domain; /connect/shopify is outside SetupGate', () => {
    for (const f of files(SRC)) {
      const s = readFileSync(f, 'utf8')
      expect(s, f).not.toMatch(/StoreFinder|resolve-store|custom-connect|shopifyCustomConnect|shopifyResolveStore/)
      expect(s, f).not.toMatch(/placeholder[^\n]{0,80}myshopify|"[a-zA-Z]*[Pp]laceholder":\s*"[^"]*myshopify/)
    }
    const app = readFileSync(resolve(SRC, 'App.tsx'), 'utf8')
    const route = app.match(/path="\/connect\/shopify"[^\n]*/)
    expect(route).not.toBeNull()
    expect(route![0]).not.toMatch(/SetupGate/)
  })
})
