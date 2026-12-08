import { afterEach, describe, expect, test, vi } from 'vitest'
import { page, server } from 'vitest/browser'
import { cleanup, render, screen } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import '../index.css'
import i18n from '../i18n'
import { ToastProvider } from '../components/ui'
import ShopifySyncState from '../pages/exchangesRefunds/ShopifySyncState'
import ShopifyReturnsSyncCard from '../pages/settings/ShopifyReturnsSyncCard'
import type { ReturnRequestDetail } from '../api'

// Returns → Shopify R4 (2026-12-09) in a real browser (Chromium + WebKit), EN/LTR and AR/RTL: the drawer's "Exchange
// item in Shopify" block (steps, Fulfil this in Shopify, the R4e warnings, a note) and the Settings "Put exchange items
// aside in Shopify" controls with the release select — nothing scrolls sideways, the tracking number stays LTR.
// Set VITE_R4_SHOTS=<dir> to save a screenshot of each.

const SHOTS = (import.meta.env.VITE_R4_SHOTS as string | undefined) || null

const json = (d: unknown) =>
  Promise.resolve(new Response(JSON.stringify(d), { status: 200, headers: { 'content-type': 'application/json' } }))

afterEach(async () => {
  cleanup()
  vi.unstubAllGlobals()
  await i18n.changeLanguage('en')
  document.documentElement.dir = 'ltr'
  document.documentElement.lang = 'en'
})

async function settle(ms = 300) { await new Promise(r => setTimeout(r, ms)) }
function noSideScroll() {
  expect(document.documentElement.scrollWidth, 'page scrolls sideways').toBeLessThanOrEqual(window.innerWidth)
}
async function shot(name: string) {
  if (!SHOTS) return
  await settle()
  await page.screenshot({ path: `${SHOTS}/${server.browser}-${name}.png` })
}

async function lang(l: 'en' | 'ar') {
  await i18n.changeLanguage(l)
  document.documentElement.dir = l === 'ar' ? 'rtl' : 'ltr'
  document.documentElement.lang = l
}

function wrap(node: React.ReactNode) {
  return render(<I18nextProvider i18n={i18n}><MemoryRouter><ToastProvider>
    <div style={{ maxWidth: 480, padding: 16 }}>{node}</div>
  </ToastProvider></MemoryRouter></I18nextProvider>)
}

describe.each(['en', 'ar'] as const)('R4 layout (%s)', (l) => {
  test('drawer — steps, action, warnings, note', async () => {
    await page.viewport(390, 844)
    await lang(l)
    vi.stubGlobal('fetch', vi.fn(() => json({})))
    wrap(<ShopifySyncState onChanged={vi.fn(async () => {})} detail={{ id: 'rr-1', reference: 'RR-ABCDEF', shopifySync: {
      status: 'created', exchangeHold: {
        steps: ['put_aside', 'released', 'shipped', 'undone'], trackingNumber: 'AR-OUT-9101123456',
        action: 'fulfil_in_shopify', note: 'released_not_approved', releaseDays: 3,
        warnings: [{ code: 'stale_balance', amount: '1414.90' }, { code: 'price_unmatched', amount: '100.00' },
          { code: 'processed_no_refund' }],
      } } } as unknown as ReturnRequestDetail} />)
    await screen.findByTestId('shopify-exchange-hold')
    const shipped = screen.getByTestId('shopify-exchange-hold-step-shipped')
    expect(shipped.querySelector('bdi[dir="ltr"]')).toHaveTextContent('AR-OUT-9101123456')
    expect(screen.getByTestId('shopify-exchange-hold-action-fulfil_in_shopify')).toBeVisible()
    expect(screen.getByTestId('shopify-exchange-hold-warning-stale_balance')).toBeVisible()
    expect(getComputedStyle(screen.getByTestId('shopify-exchange-hold')).direction).toBe(l === 'ar' ? 'rtl' : 'ltr')
    noSideScroll()
    await shot(`r4-drawer-${l}`)
  })

  test('settings — put aside switch + release select', async () => {
    await page.viewport(390, 844)
    await lang(l)
    vi.stubGlobal('fetch', vi.fn(() => json({ visible: true, enabled: true, since: '2026-12-01T10:00:00Z',
      permissionGranted: true, exchangeHold: { enabled: true, since: '2026-12-08T10:00:00Z', releaseDays: 3,
        permissionGranted: true } })))
    wrap(<ShopifyReturnsSyncCard owner />)
    const select = await screen.findByTestId('shopify-exchange-hold-release')
    expect(select).toBeVisible()
    expect((select as HTMLSelectElement).options.length).toBe(31)
    noSideScroll()
    await shot(`r4-settings-${l}`)
  })
})
