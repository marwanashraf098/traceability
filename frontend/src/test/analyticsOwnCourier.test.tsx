import { test, expect, vi, beforeEach, afterEach } from 'vitest'
import { screen, waitFor } from '@testing-library/react'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { renderWithProviders } from './renderWithProviders'
import { BROEK, HIGH_LINE, analyticsFetch, type AnalyticsFixture } from './analyticsFixtures'
import Layout from '../components/Layout'
import DeliveryPage from '../pages/analytics/DeliveryPage'
import RevenuePage from '../pages/analytics/RevenuePage'
import ProductsPage from '../pages/analytics/ProductsPage'
import { setAccessToken, clearAccessToken } from '../auth'
import { clearAnalyticsCache } from '../analytics/useAnalyticsQuery'

// 2026-11-28 (slice 6) — a store with no Bosta account that ships with its own courier (Settings → Couriers on) gets
// its deliveries measured: the Delivery page, realized mode and ABC. A store with neither keeps the Connect-Bosta
// card, booked-only figures and no ABC. A Bosta store never asks for the courier settings.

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

const couriers = (enabled: boolean) => Promise.resolve({
  ok: true, status: 200,
  headers: { get: (k: string) => (k === 'content-type' ? 'application/json' : null) },
  json: async () => ({ enabled, defaultCarrier: enabled ? 'Mylerz' : null, suggestions: [], bostaConnected: false }),
})

let calls: string[]
function render(f: AnalyticsFixture, ownCourier: boolean, ui: JSX.Element, path: string) {
  calls = []
  stubFetchWithShellDefaults(analyticsFetch(f, calls, url => (url.includes('/settings/couriers') ? couriers(ownCourier) : undefined)) as (url: string) => unknown)
  return renderWithProviders(<Layout>{ui}</Layout>, { initialEntries: [path] })
}

/** Once the courier settings answered, the page has settled (its own queries start only then). */
async function settled() {
  await waitFor(() => expect(calls.some(u => u.includes('/settings/couriers'))).toBe(true))
  await new Promise(r => setTimeout(r, 50))
}

test('own-courier store: the Delivery page shows its KPIs, not the Connect Bosta card', async () => {
  render(HIGH_LINE, true, <DeliveryPage />, '/analytics/delivery')
  await settled()
  await waitFor(() => expect(calls.some(u => u.includes('/analytics/delivery/summary'))).toBe(true))
  expect(screen.getByTestId('kpi-success')).toBeInTheDocument()
  expect(screen.queryByTestId('connect-bosta')).toBeNull()
  // The Bosta-only customers-to-watch card says why it is empty (it never loads without Bosta).
  expect(screen.getByTestId('card-watch')).toHaveTextContent('connect Bosta to see customers who refuse')
})

test('a store with neither Bosta nor its own courier keeps the Connect Bosta card', async () => {
  render(HIGH_LINE, false, <DeliveryPage />, '/analytics/delivery')
  await screen.findByTestId('connect-bosta')
  expect(screen.queryByTestId('kpi-success')).toBeNull()
})

test('own-courier store: Revenue offers realized and shows the realized KPI', async () => {
  render(HIGH_LINE, true, <RevenuePage />, '/analytics/revenue')
  await settled()
  await waitFor(() => expect(screen.getByRole('button', { name: 'Realized' })).toBeInTheDocument())
  expect(screen.getByTestId('kpi-realized')).not.toHaveTextContent('—')
})

test('no Bosta, no own courier: Products has no booked / realized switch and no ABC column', async () => {
  render(HIGH_LINE, false, <ProductsPage />, '/analytics/products')
  await screen.findByTestId('sku-table')
  await waitFor(() => expect(screen.queryByRole('button', { name: 'Realized' })).toBeNull())
  expect(screen.queryByRole('columnheader', { name: /ABC/ })).toBeNull()
})

test('own-courier store: Products keeps the switch and the ABC column', async () => {
  render(HIGH_LINE, true, <ProductsPage />, '/analytics/products')
  await screen.findByTestId('sku-table')
  await waitFor(() => expect(screen.getAllByRole('button', { name: 'Realized' }).length).toBeGreaterThan(0))
  expect(screen.getByRole('columnheader', { name: /ABC/ })).toBeInTheDocument()
})

test('a Bosta store never asks for the courier settings', async () => {
  render(BROEK, false, <DeliveryPage />, '/analytics/delivery')
  await screen.findByTestId('kpi-success')
  expect(calls.some(u => u.includes('/settings/couriers'))).toBe(false)
})
