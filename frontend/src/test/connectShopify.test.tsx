import { describe, test, expect, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { render, screen, waitFor, cleanup } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import i18next from 'i18next'
import en from '../locales/en.json'
import ar from '../locales/ar.json'
import * as api from '../api'
import { clearAccessToken, getAccessToken, setAccessToken } from '../auth'
import ConnectShopify, { PENDING_LINK_STORAGE_KEY } from '../pages/connect/ConnectShopify'

// /connect/shopify#link=<nonce>[&from=shopify_admin] (Build D + Shopify 2.2.2).
//   Signed in  → confirm the store; from Shopify admin → back there, otherwise → Settings › Connections.
//   Signed out → sign up with the store linked, or "Sign in" (the link survives the trip through /login).
// The link is a secret: read from the fragment, kept in sessionStorage, stripped from the address bar at once.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return {
    ...actual,
    shopifyPendingLinkPreview: vi.fn(), shopifyPendingLinkConfirm: vi.fn(),
    shopifyPendingLinkPublicPreview: vi.fn(), shopifyPendingLinkSignup: vi.fn(), refreshAccessToken: vi.fn(),
  }
})

const preview = vi.mocked(api.shopifyPendingLinkPreview)
const confirm = vi.mocked(api.shopifyPendingLinkConfirm)
const publicPreview = vi.mocked(api.shopifyPendingLinkPublicPreview)
const signup = vi.mocked(api.shopifyPendingLinkSignup)
const refresh = vi.mocked(api.refreshAccessToken)

function i18n(lng: 'en' | 'ar') {
  const inst = i18next.createInstance()
  inst.use(initReactI18next).init({
    lng, fallbackLng: 'en', initImmediate: false,
    resources: { en: { translation: en }, ar: { translation: ar } }, interpolation: { escapeValue: false },
  })
  return inst
}

let routerLocation = ''
function Where() {
  const l = useLocation()
  routerLocation = l.pathname + l.search
  return <div data-testid="elsewhere">{l.pathname + l.search}</div>
}

function renderPage(lng: 'en' | 'ar', onNavigate = vi.fn()) {
  render(
    <MemoryRouter initialEntries={['/connect/shopify']}>
      <I18nextProvider i18n={i18n(lng)}>
        <Routes>
          <Route path="/connect/shopify" element={<ConnectShopify onNavigate={onNavigate} />} />
          <Route path="*" element={<Where />} />
        </Routes>
      </I18nextProvider>
    </MemoryRouter>,
  )
  return onNavigate
}

const cmd = (code: string, en = 'backend message', arMsg = 'رسالة') =>
  new api.TransferCommandError({ code, message_en: en, message_ar: arMsg })

const ADMIN_BACK = 'https://admin.shopify.com/store/abc123/apps/trace-3?traced_connected=1'

beforeEach(() => {
  window.history.replaceState(null, '', '/connect/shopify#link=nonce-1&from=shopify_admin')
  sessionStorage.clear()
  routerLocation = ''
  for (const m of [preview, confirm, publicPreview, signup, refresh]) m.mockReset()
  refresh.mockRejectedValue(new Error('refresh_failed'))
  setAccessToken('signed-in-token')
})
afterEach(() => { cleanup(); clearAccessToken() })

describe('the link in the URL', () => {
  test('f1 read from the fragment, stripped from the address bar at once, kept in sessionStorage', async () => {
    window.history.replaceState(null, '', '/connect/shopify#link=nonce-xyz')
    preview.mockResolvedValue({ shopDomain: 'abc123.myshopify.com', businessName: 'Co' })
    renderPage('en')
    expect(window.location.hash).toBe('')
    expect(window.location.search).toBe('')
    expect(window.location.href).not.toContain('nonce-xyz')
    expect(JSON.parse(sessionStorage.getItem(PENDING_LINK_STORAGE_KEY)!)).toEqual({ link: 'nonce-xyz', fromShopifyAdmin: false })
    await waitFor(() => expect(preview).toHaveBeenCalledWith('nonce-xyz'))
  })

  test('f2 the old ?link= query (a tab already open) still works and is stripped too', async () => {
    window.history.replaceState(null, '', '/connect/shopify?link=nonce-old')
    preview.mockResolvedValue({ shopDomain: 'abc123.myshopify.com', businessName: 'Co' })
    renderPage('en')
    expect(window.location.search).toBe('')
    await waitFor(() => expect(preview).toHaveBeenCalledWith('nonce-old'))
  })

  test('f3 back from /login with nothing in the URL → the saved link is used', async () => {
    window.history.replaceState(null, '', '/connect/shopify')
    sessionStorage.setItem(PENDING_LINK_STORAGE_KEY, JSON.stringify({ link: 'nonce-saved', fromShopifyAdmin: true }))
    preview.mockResolvedValue({ shopDomain: 'abc123.myshopify.com', businessName: 'Co' })
    renderPage('en')
    await waitFor(() => expect(preview).toHaveBeenCalledWith('nonce-saved'))
  })
})

for (const lng of ['en', 'ar'] as const) {
  const t = (lng === 'en' ? en : ar).connectShopify
  const s = (lng === 'en' ? en : ar).signup
  describe(`connect shopify, signed in — ${lng.toUpperCase()}`, () => {
    test('from Shopify admin: shows the store and business, links, then returns to Shopify admin', async () => {
      preview.mockResolvedValue({ shopDomain: 'abc123.myshopify.com', businessName: "Mona's Linen" })
      confirm.mockResolvedValue({ shopDomain: 'abc123.myshopify.com', redirectUrl: ADMIN_BACK })
      const nav = renderPage(lng)
      expect(await screen.findByTestId('connect-shopify-shop')).toHaveTextContent('abc123.myshopify.com')
      expect(screen.getByText(t.question.replace('{{shop}}', 'abc123.myshopify.com').replace('{{business}}', "Mona's Linen")))
        .toBeInTheDocument()
      expect(preview).toHaveBeenCalledWith('nonce-1')
      expect(publicPreview).not.toHaveBeenCalled()
      expect(screen.queryByRole('textbox')).not.toBeInTheDocument()   // nothing typed
      await userEvent.setup().click(screen.getByRole('button', { name: t.connect }))
      await waitFor(() => expect(nav).toHaveBeenCalledWith(ADMIN_BACK))
      expect(confirm).toHaveBeenCalledWith('nonce-1')
      expect(sessionStorage.getItem(PENDING_LINK_STORAGE_KEY)).toBeNull()
    })

    test('an install outside Shopify admin (no from): stays in Traced → Settings › Connections', async () => {
      window.history.replaceState(null, '', '/connect/shopify#link=nonce-1')
      preview.mockResolvedValue({ shopDomain: 'abc123.myshopify.com', businessName: 'Co' })
      confirm.mockResolvedValue({ shopDomain: 'abc123.myshopify.com', redirectUrl: ADMIN_BACK })
      const nav = renderPage(lng)
      await userEvent.setup().click(await screen.findByRole('button', { name: t.connect }))
      await waitFor(() => expect(routerLocation).toBe('/settings?tab=connections'))
      expect(nav).not.toHaveBeenCalled()
    })

    test('signed out in memory but the refresh cookie is good → signed in, no signup form', async () => {
      clearAccessToken()
      refresh.mockResolvedValue('fresh-token')
      preview.mockResolvedValue({ shopDomain: 'abc123.myshopify.com', businessName: 'Co' })
      renderPage(lng)
      expect(await screen.findByRole('button', { name: t.connect })).toBeInTheDocument()
      expect(getAccessToken()).toBe('fresh-token')
      expect(publicPreview).not.toHaveBeenCalled()
    })

    test('expired or used link → "Start again from Shopify", the saved link forgotten', async () => {
      preview.mockRejectedValue(cmd('PENDING_LINK_INVALID'))
      renderPage(lng)
      expect(await screen.findByText(t.invalidTitle)).toBeInTheDocument()
      expect(screen.getByRole('link', { name: t.startAgain })).toHaveAttribute('href', 'https://admin.shopify.com')
      expect(sessionStorage.getItem(PENDING_LINK_STORAGE_KEY)).toBeNull()
    })

    test('no link in the URL or storage → the same message, no API call', async () => {
      window.history.replaceState(null, '', '/connect/shopify')
      renderPage(lng)
      expect(await screen.findByText(t.invalidTitle)).toBeInTheDocument()
      expect(preview).not.toHaveBeenCalled()
      expect(publicPreview).not.toHaveBeenCalled()
    })

    test('bound to another shop → the server message (names the linked shop)', async () => {
      preview.mockRejectedValue(cmd('SHOPIFY_SHOP_MISMATCH', 'This account is linked to other.myshopify.com.', 'هذا الحساب مرتبط بالمتجر other.myshopify.com.'))
      renderPage(lng)
      expect(await screen.findByText(lng === 'en' ? 'This account is linked to other.myshopify.com.' : 'هذا الحساب مرتبط بالمتجر other.myshopify.com.'))
        .toBeInTheDocument()
    })

    test('not the owner → "Only the account owner can connect a store."', async () => {
      preview.mockRejectedValue(new Error('403: Forbidden'))
      renderPage(lng)
      expect(await screen.findByText(t.notOwnerTitle)).toBeInTheDocument()
    })

    test('a confirm that fails after preview (link used meanwhile) → start again', async () => {
      preview.mockResolvedValue({ shopDomain: 'abc123.myshopify.com', businessName: 'Co' })
      confirm.mockRejectedValue(cmd('PENDING_LINK_INVALID'))
      const nav = renderPage(lng)
      await userEvent.setup().click(await screen.findByRole('button', { name: t.connect }))
      expect(await screen.findByText(t.invalidTitle)).toBeInTheDocument()
      expect(nav).not.toHaveBeenCalled()
    })
  })

  describe(`connect shopify, signed out — ${lng.toUpperCase()}`, () => {
    beforeEach(() => {
      clearAccessToken()
      window.history.replaceState(null, '', '/connect/shopify#link=nonce-2')
      publicPreview.mockResolvedValue({ shopDomain: 'abc123.myshopify.com' })
    })

    async function fillForm(user: ReturnType<typeof userEvent.setup>, opts: { password?: string } = {}) {
      await user.type(await screen.findByLabelText(s.businessName), "Mona's Linen")
      await user.type(screen.getByLabelText(s.ownerName), 'Mona Adel')
      await user.type(screen.getByLabelText(s.email), 'mona@example.com')
      await user.type(screen.getByLabelText(s.phone), '1012345678')
      await user.type(screen.getByLabelText(s.password), opts.password ?? 'longenough1')
      await user.click(screen.getByRole('checkbox'))
    }

    test('shows the store and a signup form — and no shop field', async () => {
      renderPage(lng)
      expect(await screen.findByText(t.signupTitle)).toBeInTheDocument()
      expect(screen.getByTestId('connect-shopify-shop')).toHaveTextContent('abc123.myshopify.com')
      expect(publicPreview).toHaveBeenCalledWith('nonce-2')
      expect(preview).not.toHaveBeenCalled()
      const form = screen.getByTestId('connect-shopify-signup')
      expect(form.querySelector('input[placeholder*="myshopify"]')).toBeNull()
      expect(screen.queryByLabelText(/shop|store domain|myshopify/i)).toBeNull()
    })

    test('sign up → signed in with the new token, link forgotten, into the app (the setup gate takes over)', async () => {
      signup.mockResolvedValue({ accessToken: 'new-owner-token', shopDomain: 'abc123.myshopify.com' })
      const user = userEvent.setup()
      renderPage(lng)
      await fillForm(user)
      await user.click(screen.getByRole('button', { name: t.createAndConnect }))
      await waitFor(() => expect(routerLocation).toBe('/'))
      expect(signup).toHaveBeenCalledWith('nonce-2', {
        tenantName: "Mona's Linen", name: 'Mona Adel', email: 'mona@example.com',
        phone: '+201012345678', password: 'longenough1', consent: true,
      })
      expect(getAccessToken()).toBe('new-owner-token')
      expect(sessionStorage.getItem(PENDING_LINK_STORAGE_KEY)).toBeNull()
    })

    test('a short password is refused before anything is sent', async () => {
      const user = userEvent.setup()
      renderPage(lng)
      await fillForm(user, { password: 'short' })
      await user.click(screen.getByRole('button', { name: t.createAndConnect }))
      expect(await screen.findByText(s.errors.passwordShort)).toBeInTheDocument()
      expect(signup).not.toHaveBeenCalled()
    })

    test('email already used → "Sign in instead", the form and link kept', async () => {
      signup.mockRejectedValue(cmd('EMAIL_TAKEN'))
      const user = userEvent.setup()
      renderPage(lng)
      await fillForm(user)
      await user.click(screen.getByRole('button', { name: t.createAndConnect }))
      expect(await screen.findByText(t.emailTaken)).toBeInTheDocument()
      expect(sessionStorage.getItem(PENDING_LINK_STORAGE_KEY)).not.toBeNull()
      expect(getAccessToken()).toBeNull()
    })

    test('store linked to another account meanwhile / rate limited → the server message', async () => {
      signup.mockRejectedValue(cmd('SHOP_LINKED_ELSEWHERE', 'This store is already connected to another Traced account.', 'هذا المتجر مرتبط بحساب آخر.'))
      const user = userEvent.setup()
      renderPage(lng)
      await fillForm(user)
      await user.click(screen.getByRole('button', { name: t.createAndConnect }))
      expect(await screen.findByText(lng === 'en' ? 'This store is already connected to another Traced account.' : 'هذا المتجر مرتبط بحساب آخر.'))
        .toBeInTheDocument()
    })

    test('link expired while filling the form → start again', async () => {
      signup.mockRejectedValue(cmd('PENDING_LINK_INVALID'))
      const user = userEvent.setup()
      renderPage(lng)
      await fillForm(user)
      await user.click(screen.getByRole('button', { name: t.createAndConnect }))
      expect(await screen.findByText(t.invalidTitle)).toBeInTheDocument()
      expect(sessionStorage.getItem(PENDING_LINK_STORAGE_KEY)).toBeNull()
    })

    test('"Sign in" goes to /login and keeps the link for the way back', async () => {
      const user = userEvent.setup()
      renderPage(lng)
      await user.click(await screen.findByTestId('connect-shopify-sign-in'))
      await waitFor(() => expect(routerLocation).toBe('/login'))
      expect(JSON.parse(sessionStorage.getItem(PENDING_LINK_STORAGE_KEY)!).link).toBe('nonce-2')
    })

    test('expired link on the first look → start again, no form', async () => {
      publicPreview.mockReset()
      publicPreview.mockRejectedValue(cmd('PENDING_LINK_INVALID'))
      renderPage(lng)
      expect(await screen.findByText(t.invalidTitle)).toBeInTheDocument()
      expect(screen.queryByTestId('connect-shopify-signup')).toBeNull()
    })
  })
}
