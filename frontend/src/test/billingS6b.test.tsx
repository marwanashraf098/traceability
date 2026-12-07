import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, waitFor } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { Route, Routes } from 'react-router-dom'
import SettingsPage from '../pages/settings/SettingsPage'
import PlanLimitBar from '../components/PlanLimitBar'
import LocationsTab from '../pages/settings/LocationsTab'
import { createUser, ServerMessageError, type Me } from '../api'
import { loadCapabilities, resetCapabilitiesCache } from '../capabilities'
import { setAccessToken, clearAccessToken } from '../auth'

// Kashier S6b — plan limits on screen: the owner's limit bar (restricted / 80 % / 100 %), Settings › Billing's usage
// bars ("Unlimited"), Locations' Archive (with the server's refusal shown), the user-limit message, /me planFeatures.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

function fakeResponse(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: status === 409 ? 'Conflict' : '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
  })
}

beforeEach(() => {
  setAccessToken('test-token-billing-s6b')
  resetCapabilitiesCache()
})

afterEach(() => {
  vi.unstubAllGlobals()
  clearAccessToken()
  resetCapabilitiesCache()
})

describe('owner plan-limit bar', () => {
  const base: Me = { name: 'O', email: null, role: 'owner' }

  test('absent without planLimitNotice, and for a manager', () => {
    const { unmount } = renderWithProviders(<PlanLimitBar me={base} />)
    expect(screen.queryByTestId('plan-limit-bar')).toBeNull()
    unmount()
    renderWithProviders(<PlanLimitBar me={{ ...base, role: 'manager',
      planLimitNotice: { kind: 'limit_100', dimension: 'pieces', used: 150, limit: 150 } }} />)
    expect(screen.queryByTestId('plan-limit-bar')).toBeNull()
  })

  test('restricted: over the Free plan limits, the usage, "Upgrade" to Settings › Billing #plans', () => {
    renderWithProviders(<PlanLimitBar me={{ ...base,
      planLimitNotice: { kind: 'restricted', dimension: 'pieces', used: 200, limit: 150, planCode: 'free',
        over: [{ dimension: 'pieces', used: 200, limit: 150 }] } }} />)
    const bar = screen.getByTestId('plan-limit-bar')
    expect(bar).toHaveTextContent("You're over the Free plan's limits.")
    expect(bar).toHaveTextContent('Pieces in stock 200 of 150.')
    expect(bar).toHaveTextContent("You can't add more until you upgrade or choose what to keep.")
    expect(screen.getByTestId('plan-limit-bar-link')).toHaveAttribute('href', '/settings?tab=billing#plans')
  })

  test('80 %: close to the limit', () => {
    renderWithProviders(<PlanLimitBar me={{ ...base,
      planLimitNotice: { kind: 'limit_80', dimension: 'pieces', used: 850, limit: 1000 } }} />)
    expect(screen.getByTestId('plan-limit-bar')).toHaveTextContent("You're close to your plan's limit.")
  })
})

describe('Settings › Billing usage bars', () => {
  function renderBilling(usage: unknown) {
    stubFetchWithShellDefaults(vi.fn((url: string) => {
      if (url.endsWith('/billing')) {
        return fakeResponse({ subscription: { state: 'active', planCode: 'plus', interval: 'month' }, plans: [], usage })
      }
      if (url.includes('/billing/payments')) return fakeResponse({ payments: [], page: 0, size: 20, hasMore: false })
      return fakeResponse({})
    }), { me: { billing: true } })
    return renderWithProviders(
      <Routes><Route path="/settings" element={<SettingsPage />} /></Routes>,
      { initialEntries: ['/settings?tab=billing'] },
    )
  }

  test('limited plan: "used of limit" with a bar per dimension', async () => {
    renderBilling({ planCode: 'plus', source: 'subscription', pieces: { used: 850, limit: 1000 },
      users: { used: 2, limit: 2 }, locations: { used: 1, limit: 1 } })
    expect(await screen.findByTestId('billing-usage-pieces')).toHaveTextContent('850 of 1000')
    expect(screen.getByTestId('billing-usage-users')).toHaveTextContent('2 of 2')
    expect(screen.getAllByRole('progressbar')).toHaveLength(3)
  })

  test('unlimited (Max / not billed yet): "Unlimited", no bars', async () => {
    renderBilling({ planCode: null, source: 'before_paid_start', pieces: { used: 3200, limit: null },
      users: { used: 4, limit: null }, locations: { used: 2, limit: null } })
    expect(await screen.findByTestId('billing-usage-pieces')).toHaveTextContent('3200 · Unlimited')
    expect(screen.queryAllByRole('progressbar')).toHaveLength(0)
  })
})

describe('Locations — Archive', () => {
  const rows = [
    { id: 'main', name: 'Main Warehouse', type: 'warehouse', is_default: true, is_fulfillment: true,
      shopify_location_id: null, shopify_sync_status: 'unsynced', shopify_sync_error: null, shopify_synced_at: null },
    { id: 'shop', name: 'Shop', type: 'warehouse', is_default: false, is_fulfillment: false, shopify_sync_mode: 'remove',
      shopify_location_id: null, shopify_sync_status: 'unsynced', shopify_sync_error: null, shopify_synced_at: null },
  ]

  test('no Archive on the main warehouse; a refusal shows the server message; success reloads', async () => {
    let archiveStatus = 409
    let lists = 0
    const fetchMock = vi.fn((url: string, opts?: RequestInit) => {
      if (url === '/api/v1/locations' && !opts?.method) { lists++; return fakeResponse(rows) }
      if (url === '/api/v1/locations/shop/archive') {
        return archiveStatus === 409
          ? fakeResponse({ code: 'LOCATION_NOT_EMPTY', message_en: 'This location still has 3 pieces. Move them first.',
              message_ar: 'ما زال به 3 قطع.' }, 409)
          : fakeResponse({ id: 'shop', archived: true })
      }
      return fakeResponse({})
    })
    vi.stubGlobal('fetch', fetchMock)
    const user = userEvent.setup()
    renderWithProviders(<LocationsTab />)
    await screen.findByTestId('archive-shop')
    expect(screen.queryByTestId('archive-main')).toBeNull()

    await user.click(screen.getByTestId('archive-shop'))
    expect(await screen.findByTestId('archive-error-shop')).toHaveTextContent('This location still has 3 pieces.')

    archiveStatus = 200
    await user.click(screen.getByTestId('archive-shop'))
    await waitFor(() => expect(lists).toBe(2))
  })

  test('adding past the plan: the LOCATION_LIMIT_REACHED message is shown', async () => {
    vi.stubGlobal('fetch', vi.fn((url: string, opts?: RequestInit) => {
      if (url === '/api/v1/locations' && opts?.method === 'POST') {
        return fakeResponse({ code: 'LOCATION_LIMIT_REACHED', message_en: 'Your plan allows 1 location.',
          message_ar: 'باقتك تسمح بـ 1 موقع.' }, 409)
      }
      if (url === '/api/v1/locations') return fakeResponse(rows)
      return fakeResponse({})
    }))
    const user = userEvent.setup()
    renderWithProviders(<LocationsTab />)
    await user.click(await screen.findByText('Add location'))
    await user.type(screen.getByRole('textbox'), 'Second')
    await user.click(screen.getByRole('button', { name: 'Create' }))
    expect(await screen.findByTestId('location-create-error')).toHaveTextContent('Your plan allows 1 location.')
  })
})

describe('user limit + /me planFeatures', () => {
  test('createUser: USER_LIMIT_REACHED → ServerMessageError with both languages; other refusals unchanged', async () => {
    vi.stubGlobal('fetch', vi.fn(() => fakeResponse({ code: 'USER_LIMIT_REACHED', message_en: 'Your plan allows 1 user.',
      message_ar: 'باقتك تسمح بـ 1 مستخدم.' }, 409)))
    const err = await createUser({ name: 'Mona', role: 'worker', pin: '1111' }).catch(e => e)
    expect(err).toBeInstanceOf(ServerMessageError)
    expect((err as ServerMessageError).messageFor('ar')).toBe('باقتك تسمح بـ 1 مستخدم.')

    vi.stubGlobal('fetch', vi.fn(() => fakeResponse({ code: 'EMAIL_TAKEN' }, 409)))
    const plain = await createUser({ name: 'Mona', role: 'manager', password: 'secret-pw' }).catch(e => e)
    expect(plain).not.toBeInstanceOf(ServerMessageError)
    expect((plain as Error).message).toBe('409: Conflict')
  })

  test('planFeatures: absent → everything allowed; present → read as sent', async () => {
    stubFetchWithShellDefaults(vi.fn(() => fakeResponse({})), { me: {} })
    expect((await loadCapabilities()).planFeatures).toEqual({ analytics: true, bazarPos: true })
    resetCapabilitiesCache()
    stubFetchWithShellDefaults(vi.fn(() => fakeResponse({})),
      { me: { planFeatures: { analytics: false, bazarPos: false } } })
    expect((await loadCapabilities()).planFeatures).toEqual({ analytics: false, bazarPos: false })
  })
})
