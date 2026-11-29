import { test, expect, vi, beforeEach, afterEach } from 'vitest'
import { screen, within } from '@testing-library/react'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { renderWithProviders } from './renderWithProviders'
import { BROEK, analyticsFetch, type AnalyticsFixture } from './analyticsFixtures'
import Layout from '../components/Layout'
import SummaryPage from '../pages/analytics/SummaryPage'
import { setAccessToken, clearAccessToken } from '../auth'
import { clearAnalyticsCache } from '../analytics/useAnalyticsQuery'

// 2026-11-28 — a line with no stored price counts 0 and is flagged "price unknown" (never today's catalog price).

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

function render(f: AnalyticsFixture) {
  stubFetchWithShellDefaults(analyticsFetch(f, []) as (url: string) => unknown)
  return renderWithProviders(<Layout><SummaryPage /></Layout>, { initialEntries: ['/analytics/summary'] })
}

test('the revenue KPI says "price unknown" with the number of unpriced lines', async () => {
  render({ ...BROEK, revenue: { ...BROEK.revenue, current: { ...BROEK.revenue.current, approximateLines: 15 } } })
  const kpi = await screen.findByTestId('kpi-revenue')
  const chip = await within(kpi).findByTestId('price-unknown-chip')
  expect(chip).toHaveTextContent('price unknown')
  expect(chip.querySelector('[title]')?.getAttribute('title'))
    .toBe("15 order lines have no stored price — they count 0 here, never today's catalog price.")
})

test('no chip when every line has a price', async () => {
  render(BROEK)
  const kpi = await screen.findByTestId('kpi-revenue')
  expect(within(kpi).queryByTestId('price-unknown-chip')).toBeNull()
})
