import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { renderWithProviders, screen, waitFor } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { Route, Routes } from 'react-router-dom'
import SettingsPage from '../pages/settings/SettingsPage'
import BillingReturn from '../pages/billing/BillingReturn'
import { stripBillingReturnQuery } from '../billingReturnStrip'
import { resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'

// Kashier billing S4 — Settings › Billing (owner, billing on) and the /billing/return page. The return page never
// reads or sends Kashier's query (it carries the card token); the query is stripped by a module main.tsx imports
// FIRST, before any other module (React, i18n, fonts — and never a third-party script) runs.

let role: 'owner' | 'manager' | 'worker' = 'owner'
vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => role) }
})

const PLANS = [
  { code: 'free', interval: 'month', amountMinor: 0, limits: { pieces: 150, users: 1, locations: 1 },
    features: { analytics: false, bazar_pos: false, returns_portal: true } },
  { code: 'plus', interval: 'month', amountMinor: 99900, limits: { pieces: 1000, users: 2, locations: 1 },
    features: { analytics: false, bazar_pos: false, returns_portal: true } },
  { code: 'plus', interval: 'year', amountMinor: 999000, limits: { pieces: 1000, users: 2, locations: 1 },
    features: { analytics: false, bazar_pos: false, returns_portal: true } },
  { code: 'pro', interval: 'month', amountMinor: 119900, limits: { pieces: 5000, users: 5, locations: 3 },
    features: { analytics: true, bazar_pos: true, returns_portal: true } },
  { code: 'max', interval: 'month', amountMinor: 249900, limits: { pieces: null, users: null, locations: null },
    features: { analytics: true, bazar_pos: true, returns_portal: true } },
]

let calls: { url: string; body?: string }[]
let redirectUrl: string
let current: unknown

function fakeResponse(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
  })
}

function backend(url: string, opts?: RequestInit) {
  calls.push({ url, body: typeof opts?.body === 'string' ? opts.body : undefined })
  if (url.endsWith('/billing')) return fakeResponse({ subscription: { state: 'free', planCode: 'free' }, plans: PLANS })
  if (url.endsWith('/billing/checkout')) return fakeResponse({ attemptId: 'a1', redirectUrl, reused: false })
  if (url.endsWith('/billing/checkout/current')) return fakeResponse(current)
  return fakeResponse({})
}

const assign = vi.fn()

beforeEach(() => {
  role = 'owner'
  calls = []
  redirectUrl = 'https://payments.kashier.io/session/abc?mode=test'
  current = { status: 'confirming' }
  assign.mockReset()
  vi.stubGlobal('location', { ...window.location, assign, pathname: window.location.pathname,
    search: window.location.search, hash: window.location.hash })
  setAccessToken('test-token-billing')
  resetCapabilitiesCache()
})

afterEach(() => {
  vi.unstubAllGlobals()
  clearAccessToken()
  resetCapabilitiesCache()
})

function renderSettings(me: unknown) {
  stubFetchWithShellDefaults(vi.fn(backend), { me })
  return renderWithProviders(
    <Routes><Route path="/settings" element={<SettingsPage />} /></Routes>,
    { initialEntries: ['/settings?tab=billing'] },
  )
}

describe('Settings › Billing', () => {
  test('owner with billing on: plans from the server, Subscribe sends a plan only and leaves for Kashier', async () => {
    const user = userEvent.setup()
    renderSettings({ billing: true })
    const plus = await screen.findByTestId('billing-plan-plus')
    expect(plus).toHaveTextContent('Plus')
    expect(plus).toHaveTextContent('999')
    expect(screen.queryByTestId('billing-plan-free')).not.toBeInTheDocument()

    await user.click(plus.querySelector('button')!)
    await waitFor(() => expect(assign).toHaveBeenCalledWith('https://payments.kashier.io/session/abc?mode=test'))
    const post = calls.find(c => c.url.endsWith('/billing/checkout'))!
    expect(JSON.parse(post.body!)).toEqual({ planCode: 'plus', interval: 'month' })
  })

  test('never leaves for a page that is not Kashier', async () => {
    redirectUrl = 'https://evil.example/pay'
    const user = userEvent.setup()
    renderSettings({ billing: true })
    const plus = await screen.findByTestId('billing-plan-plus')
    await user.click(plus.querySelector('button')!)
    expect(await screen.findByRole('alert')).toHaveTextContent("couldn't be opened")
    expect(assign).not.toHaveBeenCalled()
  })

  test('no billing key (billing off) → no tab, no billing call; a manager never gets it', async () => {
    renderSettings({})
    await screen.findByRole('heading', { name: 'Settings' })
    expect(screen.queryByRole('button', { name: 'Billing' })).not.toBeInTheDocument()
    expect(calls.some(c => c.url.includes('/billing'))).toBe(false)
  })

  test('manager: no Billing tab even if /me said billing', async () => {
    role = 'manager'
    renderSettings({ billing: true })
    await screen.findByRole('heading', { name: 'Settings' })
    expect(screen.queryByRole('button', { name: 'Billing' })).not.toBeInTheDocument()
  })
})

describe('/billing/return', () => {
  test('strip: the query and hash are removed on /billing/return only', () => {
    const replaceState = vi.fn()
    const hist = { replaceState } as unknown as History
    expect(stripBillingReturnQuery({ pathname: '/billing/return', search: '?cardDataToken=SECRET&paymentStatus=SUCCESS',
      hash: '' } as Location, hist)).toBe(true)
    expect(replaceState).toHaveBeenCalledWith(null, '', '/billing/return')
    expect(stripBillingReturnQuery({ pathname: '/settings', search: '?tab=billing', hash: '' } as Location, hist)).toBe(false)
    expect(stripBillingReturnQuery({ pathname: '/billing/return', search: '', hash: '' } as Location, hist)).toBe(false)
    expect(replaceState).toHaveBeenCalledTimes(1)
  })

  test('main.tsx imports the stripper FIRST, and the stripper imports nothing', () => {
    const main = readFileSync(resolve(__dirname, '../main.tsx'), 'utf8')
    const firstImport = main.split('\n').find(l => l.startsWith('import '))
    expect(firstImport).toBe("import './billingReturnStrip'")
    const strip = readFileSync(resolve(__dirname, '../billingReturnStrip.ts'), 'utf8')
    expect(strip).not.toMatch(/^\s*import\s/m)
    // no third-party script anywhere in the return page's own code
    const page = readFileSync(resolve(__dirname, '../pages/billing/BillingReturn.tsx'), 'utf8')
    expect(page).not.toMatch(/metaPixel|fbq|mixpanel|gtag|<script/i)
  })

  test('the page asks the server — never sends the query — and shows the outcome', async () => {
    window.history.replaceState(null, '', '/billing/return?cardDataToken=SECRET-TOKEN-1&paymentStatus=SUCCESS')
    vi.unstubAllGlobals()
    current = { status: 'active', planCode: 'plus', interval: 'month' }
    stubFetchWithShellDefaults(vi.fn(backend))
    renderWithProviders(<Routes><Route path="/billing/return" element={<BillingReturn />} /></Routes>,
      { initialEntries: ['/billing/return'] })
    expect(window.location.search).toBe('')
    expect(await screen.findByText("You're all set")).toBeInTheDocument()
    expect(calls.some(c => c.url.endsWith('/billing/checkout/current'))).toBe(true)
    expect(calls.every(c => !c.url.includes('SECRET') && !(c.body ?? '').includes('SECRET'))).toBe(true)
  })

  test('declined / still confirming states', async () => {
    current = { status: 'declined' }
    stubFetchWithShellDefaults(vi.fn(backend))
    renderWithProviders(<Routes><Route path="/billing/return" element={<BillingReturn />} /></Routes>,
      { initialEntries: ['/billing/return'] })
    expect(await screen.findByText('Payment declined')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Back to Billing' })).toHaveAttribute('href', '/settings?tab=billing')
  })
})
