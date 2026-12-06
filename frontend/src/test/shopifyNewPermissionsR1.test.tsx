import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import { I18nextProvider } from 'react-i18next'
import { renderWithProviders, screen } from './renderWithProviders'
import * as api from '../api'
import i18n from '../i18n'
import ShopifyConnectionCard from '../pages/settings/connections/ShopifyConnectionCard'

/**
 * Returns → Shopify R1 (2026-12-06) — the owner's "new permissions" notice now covers the write scopes (returns,
 * exchanges, refunds in Shopify). Title and button unchanged (shopifyNewPermissions.test.tsx); the body says what
 * the new permissions are for and that nothing stops working before they are approved.
 *   r1 — English body
 *   r2 — Arabic body
 */

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, listLocations: vi.fn(), getShopifyInventoryReconcileReport: vi.fn(), getRoleFromToken: vi.fn() }
})

const URL = 'https://admin.shopify.com/store/broek/apps/trace'

function card() {
  const s: api.ConnectionsStatus['shopify'] = {
    connected: true, storeId: 's1', shopDomain: 'broek.myshopify.com', connectionType: 'oauth',
    status: 'connected', importStatus: 'completed', lastSyncAt: null, locationState: 'active', resendableFailed: 0,
    newPermissions: { openAppUrl: URL },
  }
  renderWithProviders(
    <I18nextProvider i18n={i18n}>
      <ShopifyConnectionCard shopify={s} customAppAvailable={false} oauthAvailable={false}
                             shopifySetup={{ appUrl: 'x', redirectUrl: 'y', webhookApiVersion: '2026-04', scopes: [] }}
                             reload={vi.fn(async () => {})} />
    </I18nextProvider>)
}

describe('Shopify card — R1 permissions notice', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.listLocations).mockResolvedValue([])
    vi.mocked(api.getRoleFromToken).mockReturnValue('owner')
  })
  afterEach(async () => { await i18n.changeLanguage('en') })

  test('r1 — English body', () => {
    card()
    const n = screen.getByTestId('shopify-new-permissions')
    expect(n).toHaveTextContent('create returns, exchanges and refunds in Shopify for you')
    expect(n).toHaveTextContent("until you do, Traced keeps working as today but won't update returns in Shopify")
    expect(n).not.toHaveTextContent('read access to returns')
    expect(screen.getByRole('link', { name: /open traced in shopify/i })).toHaveAttribute('href', URL)
  })

  test('r2 — Arabic body', async () => {
    await i18n.changeLanguage('ar')
    card()
    const n = screen.getByTestId('shopify-new-permissions')
    expect(n).toHaveTextContent('لينشئ المرتجعات والاستبدالات والمبالغ المستردة في شوبيفاي نيابةً عنك')
    expect(n).toHaveTextContent('لن يحدّث المرتجعات في شوبيفاي')
  })
})
