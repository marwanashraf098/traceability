import { afterEach, describe, expect, test, vi } from 'vitest'
import { page } from 'vitest/browser'
import { cleanup, render } from '@testing-library/react'
import i18next from 'i18next'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import '../index.css'
import ar from '../locales/ar.json'
import en from '../locales/en.json'
import { NewPermissionsNotice } from '../pages/settings/connections/ShopifyConnectionCard'

// Returns → Shopify R1 (2026-12-06) — the owner's "Approve Traced's new Shopify permissions" notice with its new
// body, in a real browser with the app's CSS (Chromium + WebKit), EN/LTR and AR/RTL, desktop and phone: the text
// wraps inside the card (nothing scrolls sideways) and the open-app link stays inside it.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: () => 'owner' }
})

const URL = 'https://admin.shopify.com/store/broek/apps/traced'
const SIZES: [string, number, number][] = [['desktop', 1280, 800], ['phone', 390, 844]]

async function show(lang: 'en' | 'ar') {
  const i18n = i18next.createInstance()
  await i18n.use(initReactI18next).init({
    lng: lang, fallbackLng: 'en', resources: { en: { translation: en }, ar: { translation: ar } },
    interpolation: { escapeValue: false },
  })
  document.documentElement.lang = lang
  document.documentElement.dir = lang === 'ar' ? 'rtl' : 'ltr'
  render(
    <I18nextProvider i18n={i18n}>
      <div style={{ padding: 16 }}>
        <NewPermissionsNotice shopify={{
          connected: true, storeId: 's1', shopDomain: 'broek.myshopify.com', connectionType: 'oauth',
          status: 'connected', importStatus: 'completed', lastSyncAt: null, locationState: 'active',
          resendableFailed: 0, newPermissions: { openAppUrl: URL },
        }} />
      </div>
    </I18nextProvider>)
}

describe('new permissions notice (R1)', () => {
  afterEach(() => { cleanup(); document.documentElement.dir = 'ltr'; document.documentElement.lang = 'en' })

  for (const lang of ['en', 'ar'] as const) {
    for (const [name, w, h] of SIZES) {
      test(`${lang} ${name}`, async () => {
        await page.viewport(w, h)
        await show(lang)
        const card = document.querySelector<HTMLElement>('[data-testid="shopify-new-permissions"]')!
        expect(card).not.toBeNull()
        expect(getComputedStyle(card).direction).toBe(lang === 'ar' ? 'rtl' : 'ltr')
        expect(document.documentElement.scrollWidth).toBeLessThanOrEqual(w)
        const c = card.getBoundingClientRect()
        const link = card.querySelector('a')!.getBoundingClientRect()
        expect(link.left).toBeGreaterThanOrEqual(c.left)
        expect(link.right).toBeLessThanOrEqual(c.right)
        expect(card.textContent).toContain(lang === 'en' ? 'create returns, exchanges and refunds' : 'المبالغ المستردة')
      })
    }
  }
})
