import { describe, test, expect, beforeAll, beforeEach, afterEach, vi } from 'vitest'
import { screen, render, cleanup } from '@testing-library/react'
import { AppProvider as PolarisProvider } from '@shopify/polaris'
import polarisEn from '@shopify/polaris/locales/en.json'
import EmbeddedApp, { FreeGateCard } from '../embedded/EmbeddedApp'

// Free plan gate (2026-12-10) — the embedded Shopify app. The server answers 423 FREE_PLAN_SETUP_REQUIRED to every
// embedded data read of a gated store (FreeGateFilter.EMBEDDED_ALLOWED keeps only token-exchange / setup /
// stores/status / onboarding); the app then shows the Free plan card in place of the dashboard.
//   e1 a 423 on the data reads → the card (EN), no dashboard
//   e2 Arabic copy, RTL
//   e3 not gated → the dashboard as before (no card)

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: (query: string) => ({
      matches: false, media: query, onchange: null,
      addListener: () => {}, removeListener: () => {}, addEventListener: () => {}, removeEventListener: () => {},
      dispatchEvent: () => false,
    }),
  })
})

function jsonResponse(status: number, body: unknown) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => body,
  } as Response)
}

function mockFetch(gated: boolean) {
  vi.stubGlobal('fetch', vi.fn((url: string) => {
    if (url.includes('/embedded/token-exchange')) return jsonResponse(204, null)
    if (url.includes('/embedded/stores/status')) {
      return jsonResponse(200, [{ shop_domain: 'gate-shop.myshopify.com', status: 'connected', import_status: 'completed', last_sync_at: null }])
    }
    if (url.includes('/embedded/setup')) return jsonResponse(200, { setupStep: null })
    if (gated) return jsonResponse(423, { code: 'FREE_PLAN_SETUP_REQUIRED', error: 'FREE_PLAN_SETUP_REQUIRED' })
    return jsonResponse(500, {})   // not gated: each section shows its own error, the dashboard stays
  }))
}

describe('EmbeddedApp — Free plan gate', () => {
  beforeEach(() => {
    ;(globalThis as unknown as { shopify: { idToken(): Promise<string> } }).shopify = { idToken: async () => 'fake' }
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    delete (globalThis as unknown as { shopify?: unknown }).shopify
  })

  test('e1 a 423 on the data reads → the Free plan card, no dashboard', async () => {
    mockFetch(true)
    render(<PolarisProvider i18n={polarisEn}><EmbeddedApp /></PolarisProvider>)
    expect(await screen.findByTestId('embedded-free-gate')).toBeInTheDocument()
    expect(screen.getByText('Your store moved to the Free plan')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: /Open Traced/ })).toHaveAttribute('href', 'https://app.tracedtech.com')
    expect(screen.queryByText('Inventory &amp; fulfilment overview — read-only')).toBeNull()
  })

  test('e2 Arabic copy, RTL', () => {
    render(<PolarisProvider i18n={polarisEn}><FreeGateCard lang="ar" /></PolarisProvider>)
    expect(screen.getByText('انتقل متجرك إلى الباقة المجانية')).toBeInTheDocument()
    expect(document.documentElement.dir).toBe('rtl')
  })

  test('e3 not gated → no card', async () => {
    mockFetch(false)
    render(<PolarisProvider i18n={polarisEn}><EmbeddedApp /></PolarisProvider>)
    expect(await screen.findByText('Overview')).toBeInTheDocument()
    expect(screen.queryByTestId('embedded-free-gate')).toBeNull()
  })
})
