import { test, expect, describe, vi, beforeAll, beforeEach, afterEach } from 'vitest'
import { render, screen, waitFor, cleanup } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Routes, Route, useLocation } from 'react-router-dom'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import i18next from 'i18next'
import en from '../locales/en.json'
import * as api from '../api'
import { setAccessToken, clearAccessToken } from '../auth'
import { RequireAuth } from '../App'
import Login from '../pages/Login'
import { returnPath } from '../pages/loginReturnPath'
import { StationProvider } from '../components/StationProvider'

/**
 * Review mode S7, fix A — signing in comes back to the page RequireAuth sent us from. (The ?shop= prefill of the
 * Shopify connect form was removed with App Store requirement 2.3.1 — no typed shop anywhere. The embedded
 * "not connected" card's deep link here was replaced by Build D's pending link —
 * embeddedOnboarding.test.tsx / connectShopify.test.tsx.)
 */

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getConnections: vi.fn(), listLocations: vi.fn(), login: vi.fn() }
})

const testI18n = i18next.createInstance()
testI18n.use(initReactI18next).init({
  lng: 'en', fallbackLng: 'en', initImmediate: false,
  resources: { en: { translation: en } }, interpolation: { escapeValue: false },
})

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: (query: string) => ({ matches: false, media: query, onchange: null, addListener: () => {},
      removeListener: () => {}, addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false }),
  })
})

afterEach(() => {
  cleanup()
  clearAccessToken()
  vi.unstubAllGlobals()
  vi.clearAllMocks()
})

// ── signing in comes back ─────────────────────────────────────────────────────

describe('login returns to where RequireAuth sent it from', () => {
  test('returnPath: only an in-app path', () => {
    expect(returnPath({ from: '/settings?tab=connections&shop=a.myshopify.com' }))
      .toBe('/settings?tab=connections&shop=a.myshopify.com')
    expect(returnPath({ from: '//evil.example.com' })).toBeNull()
    expect(returnPath({ from: '/\\evil.example.com' })).toBeNull()
    expect(returnPath({ from: 'https://evil.example.com' })).toBeNull()
    expect(returnPath({ from: '/login' })).toBeNull()
    expect(returnPath(null)).toBeNull()
    expect(returnPath({ from: 42 })).toBeNull()
  })

  function Where() {
    const location = useLocation()
    return <div data-testid="where">{location.pathname + location.search}</div>
  }

  test('signed out at /settings?tab=connections&shop=… → /login → sign in → back at that URL', async () => {
    vi.stubGlobal('fetch', vi.fn((url: string) => Promise.resolve({
      ok: false, status: 401, statusText: '', headers: { get: () => 'application/json' }, json: async () => ({}),
      url,
    })))
    vi.mocked(api.login).mockResolvedValue({ accessToken: 'h.' + btoa(JSON.stringify({ role: 'owner', tenant: 't' })) + '.s' } as never)
    const target = '/settings?tab=connections&shop=review-store.myshopify.com'
    const { container } = render(
      <StationProvider>
        <MemoryRouter initialEntries={[target]}>
          <I18nextProvider i18n={testI18n}>
            <Routes>
              <Route path="/settings" element={<RequireAuth><Where /></RequireAuth>} />
              <Route path="/login" element={<Login />} />
              <Route path="/overview" element={<div data-testid="where">/overview</div>} />
            </Routes>
          </I18nextProvider>
        </MemoryRouter>
      </StationProvider>,
    )
    const user = userEvent.setup()
    await screen.findByRole('button', { name: 'Sign in' })
    await user.type(container.querySelector('input[type="email"]')!, 'reviewer@tracedtech.com')
    await user.type(container.querySelector('input[type="password"]')!, 'pw-test-123456')
    await user.click(screen.getByRole('button', { name: 'Sign in' }))
    await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent(target))
  })
})
