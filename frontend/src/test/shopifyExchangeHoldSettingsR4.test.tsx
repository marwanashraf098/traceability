import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import ShopifyReturnsSyncCard from '../pages/settings/ShopifyReturnsSyncCard'
import { I18nextProvider } from 'react-i18next'
import i18n from '../i18n'

// Returns → Shopify R4d (2026-12-09): Settings › Returns portal — "Put exchange items aside in Shopify" and "Release
// held exchange items if not approved within N days" (1–30) / "Keep them held until I act". EN + AR. Absent when the
// backend sends no exchangeHold (the S5a card is unchanged).

let calls: Array<{ method: string; url: string; body?: unknown }>
let settings: Record<string, unknown>

function fakeResponse(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data), text: async () => JSON.stringify(data),
  })
}

beforeEach(() => {
  calls = []
  settings = { visible: true, enabled: true, since: '2026-12-01T10:00:00Z', permissionGranted: true,
    exchangeHold: { enabled: false, since: null, releaseDays: 3, permissionGranted: true } }
  vi.stubGlobal('fetch', vi.fn((url: string, opts: RequestInit = {}) => {
    const method = (opts.method ?? 'GET').toUpperCase()
    const body = opts.body ? JSON.parse(opts.body as string) : undefined
    calls.push({ method, url, body })
    if (url.includes('/tenant/shopify-returns-sync/exchange-hold') && method === 'PUT') {
      settings = { ...settings, exchangeHold: { ...(settings.exchangeHold as object), enabled: body.enabled, releaseDays: body.releaseDays } }
      return fakeResponse(settings)
    }
    if (url.includes('/tenant/shopify-returns-sync')) return fakeResponse(settings)
    return fakeResponse({})
  }))
})
afterEach(async () => { await i18n.changeLanguage('en'); document.documentElement.dir = 'ltr' })

function holdSwitch() {
  return within(screen.getByTestId('shopify-exchange-hold')).getByRole('switch')
}

describe('Settings — put exchange items aside in Shopify (R4)', () => {
  test('s1 owner turns it on; the release setting appears with 3 days', async () => {
    renderWithProviders(<ShopifyReturnsSyncCard owner />)
    await screen.findByTestId('shopify-exchange-hold')
    expect(screen.getByText('Put exchange items aside in Shopify', { selector: 'p' })).toBeInTheDocument()
    expect(screen.queryByTestId('shopify-exchange-hold-release')).toBeNull()
    await userEvent.click(holdSwitch())
    await waitFor(() => expect(holdSwitch()).toHaveAttribute('aria-checked', 'true'))
    expect(calls.find(c => c.method === 'PUT')).toEqual(expect.objectContaining({
      url: expect.stringContaining('/tenant/shopify-returns-sync/exchange-hold'), body: { enabled: true, releaseDays: 3 } }))
    const select = screen.getByTestId('shopify-exchange-hold-release') as HTMLSelectElement
    expect(select.value).toBe('3')
    expect(select.selectedOptions[0]).toHaveTextContent('Release held exchange items if not approved within 3 days')
    expect(select.options).toHaveLength(31)
    expect(select.options[0]).toHaveTextContent('within 1 day')
  })

  test('s2 "Keep them held until I act" saves releaseDays null', async () => {
    settings.exchangeHold = { enabled: true, since: '2026-12-02T10:00:00Z', releaseDays: 3, permissionGranted: true }
    renderWithProviders(<ShopifyReturnsSyncCard owner />)
    const select = await screen.findByTestId('shopify-exchange-hold-release')
    await userEvent.selectOptions(select, 'keep')
    await waitFor(() => expect(calls.some(c => c.method === 'PUT')).toBe(true))
    expect(calls.find(c => c.method === 'PUT')?.body).toEqual({ enabled: true, releaseDays: null })
    await waitFor(() => expect((screen.getByTestId('shopify-exchange-hold-release') as HTMLSelectElement).value).toBe('keep'))
    expect(screen.getByRole('option', { name: 'Keep them held until I act' })).toBeInTheDocument()
  })

  test('s3 manager sees it but cannot change it; the permission note when scopes are missing', async () => {
    settings.exchangeHold = { enabled: true, since: null, releaseDays: 7, permissionGranted: false }
    renderWithProviders(<ShopifyReturnsSyncCard owner={false} />)
    await screen.findByTestId('shopify-exchange-hold')
    expect(holdSwitch()).toBeDisabled()
    expect(screen.getByTestId('shopify-exchange-hold-release')).toBeDisabled()
    expect(screen.getByTestId('shopify-exchange-hold-permission')).toHaveTextContent("Approve Traced's new Shopify permissions first")
  })

  test('s4 needs "Create returns in Shopify" on first', async () => {
    settings.enabled = false
    renderWithProviders(<ShopifyReturnsSyncCard owner />)
    await screen.findByTestId('shopify-exchange-hold')
    expect(holdSwitch()).toBeDisabled()
    expect(screen.getByTestId('shopify-exchange-hold-needs-returns')).toHaveTextContent('Turn on "Create returns in Shopify" first.')
  })

  test('s5 AR / RTL — Arabic copy and plurals', async () => {
    await i18n.changeLanguage('ar')
    document.documentElement.dir = 'rtl'
    settings.exchangeHold = { enabled: true, since: null, releaseDays: 2, permissionGranted: true }
    renderWithProviders(<I18nextProvider i18n={i18n}><ShopifyReturnsSyncCard owner /></I18nextProvider>)
    const select = await screen.findByTestId('shopify-exchange-hold-release') as HTMLSelectElement
    expect(screen.getByText('حجز قطع الاستبدال في شوبيفاي', { selector: 'p' })).toBeInTheDocument()
    expect(select.selectedOptions[0]).toHaveTextContent('فك حجز قطع الاستبدال إذا لم تتم الموافقة خلال يومين')
    expect(select.options[0]).toHaveTextContent('خلال يوم واحد')
    expect(screen.getByRole('option', { name: 'أبقِها محجوزة حتى أتصرّف' })).toBeInTheDocument()
  })

  test('s6 no exchangeHold key → the S5a card exactly as before', async () => {
    delete settings.exchangeHold
    renderWithProviders(<ShopifyReturnsSyncCard owner />)
    await screen.findByTestId('shopify-returns-sync-card')
    expect(screen.queryByTestId('shopify-exchange-hold')).toBeNull()
    expect(screen.getAllByRole('switch')).toHaveLength(1)
  })
})
