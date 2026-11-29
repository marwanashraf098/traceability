import { test, expect, vi, beforeEach, afterEach } from 'vitest'
import { screen, waitFor, within } from '@testing-library/react'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { renderWithProviders } from './renderWithProviders'
import { BROEK, FEMINE, analyticsFetch, type AnalyticsFixture } from './analyticsFixtures'
import Layout from '../components/Layout'
import StockPage from '../pages/analytics/StockPage'
import ProductsPage from '../pages/analytics/ProductsPage'
import { setAccessToken, clearAccessToken } from '../auth'
import { clearAnalyticsCache } from '../analytics/useAnalyticsQuery'

// 2026-11-28 — analytics cleanup (slice 5): "Most returned" filters on the same 90 days it ranks (#20); best SKU,
// losing count and dead stock come from the server over every row (#17); stock value at cost says it is partial (#9).

function fakeJwt(): string {
  return `h.${btoa(JSON.stringify({ role: 'owner', exp: Math.floor(Date.now() / 1000) + 3600 }))}.s`
}
beforeEach(() => {
  clearAnalyticsCache()
  setAccessToken(fakeJwt())
  vi.stubEnv('VITE_ANALYTICS_ENABLED', 'true')
})
afterEach(() => {
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
  clearAccessToken()
})

function render(f: AnalyticsFixture, ui: JSX.Element, path: string) {
  stubFetchWithShellDefaults(analyticsFetch(f, []) as (url: string) => unknown)
  return renderWithProviders(<Layout>{ui}</Layout>, { initialEntries: [path] })
}

test('Most returned ranks on 90-day deliveries: a SKU busy in 30 days but small over 90 is left out, one quiet now but big over 90 is in', async () => {
  const [a, b, ...rest] = BROEK.stockVariants.variants
  const variants = [
    // Sold 40 in the last 30 days but only 5 delivered over the 90 days its returns cover → below the 20 minimum.
    { ...a, productTitle: 'Busy Lately', variantTitle: 'M', soldUnits30: 40, deliveredUnits90: 5, returnedUnits90: 4, exchangedUnits90: 0 },
    // Sold nothing in 30 days, 30 delivered over the 90 → ranked.
    { ...b, productTitle: 'Steady Seller', variantTitle: 'L', soldUnits30: 0, deliveredUnits90: 30, returnedUnits90: 3, exchangedUnits90: 0 },
    ...rest.map(v => ({ ...v, returnedUnits90: 0, exchangedUnits90: 0 })),
  ]
  render({ ...BROEK, stockVariants: { ...BROEK.stockVariants, variants } }, <StockPage />, '/analytics/stock')
  const card = await screen.findByTestId('card-returned')
  await waitFor(() => expect(card).toHaveTextContent('Steady Seller · L'))
  expect(card).not.toHaveTextContent('Busy Lately')
  expect(card).toHaveTextContent('delivered in those 90 days')
})

test('stock value at cost says it is partial, by pieces', async () => {
  render({ ...BROEK, stockSummary: { ...BROEK.stockSummary, valueAtCost: 41000, costedVariants: 12, costedPieces: 180 } },
    <StockPage />, '/analytics/stock')
  const kpi = await screen.findByTestId('kpi-value-cost')
  await waitFor(() => expect(kpi).toHaveTextContent('Partial: 180 of 640 pieces have a cost'))
})

test('best SKU, losing count and dead stock come from the server — even when the best SKU is not among the rows returned', async () => {
  const f = FEMINE
  const top = { ...f.profitSkus.skus[0], variantId: 'not-in-rows', productTitle: 'Server Best', variantTitle: 'XL', trueNet: 99999 }
  render({ ...f, profitSkus: { ...f.profitSkus, best: top, losingCount: 7 },
           stockVariants: { ...f.stockVariants, deadStockCount: 42 } }, <ProductsPage />, '/analytics/products')
  await waitFor(() => expect(screen.getByTestId('kpi-best')).toHaveTextContent('Server Best · XL'))
  expect(within(screen.getByTestId('kpi-losing')).getByText('7')).toBeInTheDocument()
})
