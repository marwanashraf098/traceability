import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import userEvent from '@testing-library/user-event'
import { render, screen, waitFor } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { Route, Routes } from 'react-router-dom'
import { renderWithProviders } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import i18n from '../i18n'
import SettingsPage from '../pages/settings/SettingsPage'
import PortalApp from '../portal/PortalApp'
import { createPortalI18n } from '../portal/i18n'
import { cleanPortalTitle, portalTitle, titleHasBadCharacters, titleLength } from '../portal/title'
import type { PortalSettings } from '../api'
import type { PortalConfig } from '../portal/api'

// V281 slice 1 — the portal title. Settings: two plain-text fields (EN, AR) in Branding, in the one Pass B draft — sent
// only when changed (cleaned, '' clears), Edited tags, the preview follows, client hints for > 60 / line breaks.
// Portal: the step-1 heading and the browser tab follow the active language's title, else the defaults.

vi.mock('../api', async importOriginal => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

function json(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data), text: async () => JSON.stringify(data),
  })
}

describe('title helpers', () => {
  test('clean, length in code points, bad characters, fallback per language', () => {
    expect(cleanPortalTitle('  Returns \u00a0 & exchanges ')).toBe('Returns & exchanges')
    expect(titleLength('😀'.repeat(3))).toBe(3)
    expect(titleHasBadCharacters('a\nb')).toBe(true)
    expect(titleHasBadCharacters('\u202eabc')).toBe(true)
    expect(titleHasBadCharacters('مرحبا\u200cبك')).toBe(false)
    expect(portalTitle({ titleEn: 'Swap it', titleAr: null }, 'en', 'Start a return')).toBe('Swap it')
    expect(portalTitle({ titleEn: 'Swap it', titleAr: '  ' }, 'ar', 'ابدأ الإرجاع')).toBe('ابدأ الإرجاع')
  })
})

describe('Settings → Returns portal → Portal title', () => {
  let settings: PortalSettings
  let calls: Array<{ method: string; url: string; body?: Record<string, unknown> }>

  beforeEach(async () => {
    settings = {
      slug: 'nourstudio', enabled: true, autoApprove: false, returnWindowDays: 14, logoUrl: null, brandColor: '#0F766E',
      policyText: null, pickupBooking: true, portalPickupBooking: true, returnLocationId: 'loc-1',
      returnLocationName: 'Maadi Warehouse', bostaConnected: true, exchangesEnabled: true, font: 'cairo', storeName: 'Nour Studio',
      refundMethods: [], requirePhotos: false, logo: null, titleEn: null, titleAr: 'ارجع براحتك',
    } as PortalSettings
    calls = []
    stubFetchWithShellDefaults(vi.fn((url: string, opts: RequestInit = {}) => {
      const method = (opts.method ?? 'GET').toUpperCase()
      const body = typeof opts.body === 'string' ? JSON.parse(opts.body) : undefined
      calls.push({ method, url, body })
      if (url.includes('/customer-fees')) return json({ visible: false, rules: { exchange: null, refund: null }, merchantFaultReasons: [],
        overrides: [], exchangePricing: { anyProduct: false, sameOrLowerOnly: false, maxDifference: null, freeVariantSwaps: true } })
      if (url.includes('/other-couriers')) return json({ available: false, enabled: false, since: null })
      if (url.includes('/bosta/return-locations')) return json([])
      if (url.endsWith('/tenant/portal-settings') && method === 'PUT') {
        const next = { ...settings, ...body }
        for (const k of ['titleEn', 'titleAr'] as const) if (next[k] === '') next[k] = null
        settings = next as PortalSettings
        return json(settings)
      }
      if (url.includes('/tenant/portal-settings')) return json(settings)
      if (url.includes('/variants?')) return json({ items: [], total: 0 })
      return json({})
    }))
    Element.prototype.scrollIntoView = vi.fn()
    await i18n.changeLanguage('en')
  })

  afterEach(async () => {
    vi.unstubAllGlobals()
    await i18n.changeLanguage('en')
    document.documentElement.dir = 'ltr'
  })

  async function open() {
    const user = userEvent.setup()
    renderWithProviders(
      <I18nextProvider i18n={i18n}><Routes><Route path="/settings" element={<SettingsPage />} /></Routes></I18nextProvider>,
      { initialEntries: ['/settings?tab=portal'] })
    await screen.findByDisplayValue('nourstudio')
    return user
  }
  const lastPut = () => [...calls].reverse().find(c => c.method === 'PUT' && c.url.endsWith('/tenant/portal-settings'))

  test('ti1 — typing a title is one unsaved change; Save sends only that title, cleaned; the preview follows', async () => {
    const user = await open()
    const en = screen.getByTestId('portal-titleEn')
    expect(en).toHaveAttribute('placeholder', 'Start a return')
    expect(screen.getByTestId('portal-titleAr')).toHaveValue('ارجع براحتك')
    await user.type(en, '  Swap   your size ')
    expect(screen.getByText('1 unsaved change')).toBeInTheDocument()
    expect(screen.getByTestId('preview-en-title')).toHaveTextContent('Swap your size')
    await user.click(screen.getByRole('button', { name: 'Save changes' }))
    await waitFor(() => expect(lastPut()).toBeDefined())
    expect(lastPut()!.body!.titleEn).toBe('Swap your size')
    expect(lastPut()!.body).not.toHaveProperty('titleAr')
  })

  test('ti2 — clearing the Arabic title sends "" (the default comes back); spaces alone are no change', async () => {
    const user = await open()
    const en = screen.getByTestId('portal-titleEn')
    await user.type(en, '   ')
    expect(screen.queryByText('1 unsaved change')).toBeNull()
    await user.clear(screen.getByTestId('portal-titleAr'))
    await user.click(screen.getByRole('button', { name: 'Save changes' }))
    await waitFor(() => expect(lastPut()).toBeDefined())
    expect(lastPut()!.body!.titleAr).toBe('')
    expect(lastPut()!.body).not.toHaveProperty('titleEn')
    await waitFor(() => expect(screen.getByTestId('portal-titleAr')).toHaveAttribute('placeholder', 'ابدأ الإرجاع'))
  })

  test('ti3 — over 60 characters shows the limit next to the field; the backend error lands on the field', async () => {
    const user = await open()
    await user.type(screen.getByTestId('portal-titleEn'), 'x'.repeat(61))
    expect(screen.getByTestId('error-titleEn')).toHaveTextContent('Use at most 60 characters.')
    expect(screen.getByText('61 / 60')).toBeInTheDocument()
  })

  test('ti4 — Arabic UI, RTL', async () => {
    await i18n.changeLanguage('ar')
    await open()
    expect(screen.getByText('عنوان صفحة الإرجاع')).toBeInTheDocument()
    expect(screen.getByLabelText('بالعربية')).toHaveValue('ارجع براحتك')
    expect(screen.getByTestId('portal-titleAr')).toHaveAttribute('dir', 'auto')
  })
})

describe('Portal — the heading and the browser tab', () => {
  let config: PortalConfig
  beforeEach(() => {
    config = { storeName: 'Nour Studio', returnWindowDays: 30, reasonCodes: ['wrong_size'], logoUrl: null, brandColor: null,
      policyText: null, autoApprove: false, pickupBooking: false }
    localStorage.clear()
    document.title = 'Returns'
    vi.stubGlobal('fetch', vi.fn((url: string) => url.endsWith('/config') ? json(config) : json({}, 404)))
  })
  afterEach(() => {
    vi.unstubAllGlobals()
    document.documentElement.dir = 'ltr'
    document.documentElement.lang = 'en'
    document.title = 'Returns'
  })

  test('pt1 — no title: the defaults ("Start a return", tab "Returns")', async () => {
    render(<I18nextProvider i18n={createPortalI18n('en')}><PortalApp slug="nourstudio" /></I18nextProvider>)
    expect(await screen.findByRole('heading', { name: 'Start a return' })).toBeInTheDocument()
    expect(document.title).toBe('Returns')
  })

  test('pt2 — EN title in English; the language switch shows the Arabic one (RTL), the tab follows', async () => {
    config = { ...config, titleEn: 'Swap your size', titleAr: 'بدّل مقاسك' }
    const user = userEvent.setup()
    render(<I18nextProvider i18n={createPortalI18n('en')}><PortalApp slug="nourstudio" /></I18nextProvider>)
    expect(await screen.findByRole('heading', { name: 'Swap your size' })).toBeInTheDocument()
    await waitFor(() => expect(document.title).toBe('Swap your size'))
    await user.click(screen.getByRole('button', { name: 'Switch to Arabic' }))
    expect(await screen.findByRole('heading', { name: 'بدّل مقاسك' })).toBeInTheDocument()
    expect(document.documentElement.dir).toBe('rtl')
    await waitFor(() => expect(document.title).toBe('بدّل مقاسك'))
  })

  test('pt3 — only an English title: Arabic shows its default heading and tab "Returns"', async () => {
    config = { ...config, titleEn: 'Swap your size' }
    render(<I18nextProvider i18n={createPortalI18n('ar')}><PortalApp slug="nourstudio" /></I18nextProvider>)
    expect(await screen.findByRole('heading', { name: 'ابدأ الإرجاع' })).toBeInTheDocument()
    expect(document.title).toBe('Returns')
  })
})
