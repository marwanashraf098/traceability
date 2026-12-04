import { test, expect, beforeAll, beforeEach, afterEach, vi } from 'vitest'
import { screen, render, cleanup, waitFor } from '@testing-library/react'
import { AppProvider as PolarisProvider } from '@shopify/polaris'
import polarisEn from '@shopify/polaris/locales/en.json'
import EmbeddedApp from '../embedded/EmbeddedApp'
import { onboardingCopy } from '../embedded/onboardingCopy'

/**
 * 2.3.1 follow-up (prod 2026-12-04, testmagiclink): the first embedded open after a reinstall showed
 * "Connect this store to Traced" over the Overview — the token exchange (which relinks the store) ran in PARALLEL
 * with GET /embedded/stores/status, which answered from before the relink committed ('disconnected') and was never
 * refetched. The exchange now runs first; every data call waits for it.
 *
 *   a  status would answer 'disconnected' until the (slow) exchange relinks → final render Connected, the banner in
 *      no render, /stores/status first called only after the exchange settled
 *   b  paused store (409 SHOPIFY_STORE_DISCONNECTED) → pause card, unchanged; no dashboard data fetched
 *   c  not provisioned (401 NOT_PROVISIONED) → onboarding, unchanged; no dashboard data fetched
 *   d  normal connected open → one exchange + each dashboard endpoint exactly once
 */

const SHOP = 'testmagiclink.myshopify.com'
const BANNER = 'Connect this store to Traced'
const DATA_PATHS = ['/stores/status', '/inventory/summary', '/orders/daily-counts', '/exceptions',
  '/orders/funnel', '/overview/late-to-pack', '/orders/list', '/embedded/setup']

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

function res(status: number, body: unknown) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => body,
  } as unknown as Response)
}

/** Real shapes: EmbeddedController.storesStatus rows, the dashboard endpoints' empty answers. */
function dashboard(url: string, storeStatus: () => string): Promise<Response> {
  if (url.includes('/stores/status')) {
    return res(200, [{ shop_domain: SHOP, status: storeStatus(), import_status: 'completed', last_sync_at: '2026-12-04T14:42:34Z' }])
  }
  if (url.includes('/inventory/summary'))     return res(200, { groupA: [], groupB: [] })
  if (url.includes('/orders/daily-counts'))   return res(200, [])
  if (url.includes('/exceptions'))            return res(200, { count: 0, exceptions: [] })
  if (url.includes('/orders/funnel'))         return res(200, { newCount: 0, picking: 0, packed: 0, courier: 0, delivered: 0 })
  if (url.includes('/overview/late-to-pack')) return res(200, { overdue: 0, over48: 0 })
  if (url.includes('/orders/list'))           return res(200, [])
  if (url.includes('/embedded/setup'))        return res(200, { setupStep: null })
  return res(404, {})
}

/** Records whether the banner text was EVER in the DOM, across every render. */
function watchBanner() {
  let seen = false
  const check = () => { if (document.body.textContent?.includes(BANNER)) seen = true }
  const obs = new MutationObserver(check)
  obs.observe(document.body, { childList: true, subtree: true, characterData: true })
  return { seen: () => { check(); return seen }, stop: () => obs.disconnect() }
}

function renderApp() {
  return render(<PolarisProvider i18n={polarisEn}><EmbeddedApp /></PolarisProvider>)
}

const calls = (fn: ReturnType<typeof vi.fn>, path: string) =>
  fn.mock.calls.filter(c => String(c[0]).includes(path)).length

beforeEach(() => {
  window.history.replaceState(null, '', '/?shop=' + SHOP)
  ;(globalThis as unknown as { shopify: { idToken(): Promise<string> } }).shopify = { idToken: async () => 'session-token' }
})

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  delete (globalThis as unknown as { shopify?: unknown }).shopify
})

test('a: reinstall — status says disconnected until the slow exchange relinks → Connected, banner never rendered', async () => {
  let relinked = false
  let exchangeSettled = false
  let releaseExchange!: () => void
  const exchangeGate = new Promise<void>(r => { releaseExchange = r })
  const statusCalledBeforeExchange: boolean[] = []

  const fn = vi.fn((url: string) => {
    if (url.includes('/embedded/token-exchange')) {
      // The relink commits inside the exchange; Shopify answers it last.
      return exchangeGate.then(() => { relinked = true; exchangeSettled = true; return res(204, {}) })
    }
    if (url.includes('/stores/status')) statusCalledBeforeExchange.push(!exchangeSettled)
    return dashboard(url, () => (relinked ? 'connected' : 'disconnected'))
  })
  vi.stubGlobal('fetch', fn)

  const banner = watchBanner()
  renderApp()
  // Let every request that does NOT wait for the exchange land (the old code's /stores/status answered here).
  await new Promise(r => setTimeout(r, 50))
  expect(banner.seen()).toBe(false)

  releaseExchange()
  expect(await screen.findByText(SHOP)).toBeInTheDocument()
  expect(screen.getByText('Connected')).toBeInTheDocument()
  expect(banner.seen()).toBe(false)
  banner.stop()

  expect(statusCalledBeforeExchange).toEqual([false])
})

test('b: paused store (409 SHOPIFY_STORE_DISCONNECTED) → pause card, no dashboard data fetched', async () => {
  const fn = vi.fn((url: string) => {
    if (url.includes('/embedded/token-exchange')) {
      return res(409, { error: 'SHOPIFY_STORE_DISCONNECTED',
        message: 'Store is disconnected — reconnect via Traced settings to resume sync', shop: SHOP })
    }
    return dashboard(url, () => 'disconnected')
  })
  vi.stubGlobal('fetch', fn)

  renderApp()
  expect(await screen.findByText('This store is disconnected from Traced')).toBeInTheDocument()
  expect(screen.queryByText(BANNER)).not.toBeInTheDocument()
  for (const p of DATA_PATHS) expect(calls(fn, p), p).toBe(0)
})

test('c: not provisioned (401 NOT_PROVISIONED) → onboarding, no dashboard data fetched', async () => {
  const fn = vi.fn((url: string) => {
    if (url.includes('/embedded/token-exchange')) return res(401, { error: 'NOT_PROVISIONED' })
    if (url.includes('/onboarding/prefill')) return res(200, { shopDomain: SHOP, shopName: 'Magic', email: 'owner@example.com' })
    return dashboard(url, () => 'disconnected')
  })
  vi.stubGlobal('fetch', fn)

  renderApp()
  expect(await screen.findByRole('button', { name: onboardingCopy.en.createTitle })).toBeInTheDocument()
  expect(screen.queryByText(BANNER)).not.toBeInTheDocument()
  for (const p of DATA_PATHS) expect(calls(fn, p), p).toBe(0)
})

test('d: normal connected open → one exchange, each dashboard endpoint exactly once', async () => {
  const fn = vi.fn((url: string) => {
    if (url.includes('/embedded/token-exchange')) return res(204, {})
    return dashboard(url, () => 'connected')
  })
  vi.stubGlobal('fetch', fn)

  renderApp()
  expect(await screen.findByText(SHOP)).toBeInTheDocument()
  await waitFor(() => expect(calls(fn, '/embedded/setup')).toBe(1))
  await new Promise(r => setTimeout(r, 50))
  expect(calls(fn, '/embedded/token-exchange')).toBe(1)
  for (const p of DATA_PATHS) expect(calls(fn, p), p).toBe(1)
  expect(fn.mock.calls.length).toBe(1 + DATA_PATHS.length)
})
