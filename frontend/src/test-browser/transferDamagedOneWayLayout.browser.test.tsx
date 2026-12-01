import { afterEach, describe, expect, test, vi } from 'vitest'
import { page } from 'vitest/browser'
import { cleanup, render } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import i18next from 'i18next'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import '../index.css'
import ar from '../locales/ar.json'
import en from '../locales/en.json'
import { setAccessToken, clearAccessToken } from '../auth'
import { ToastProvider } from '../components/ui'
import TransferDetail from '../pages/TransferDetail'
import VariantDrawer from '../pages/inventory/VariantDrawer'

// Damaged pieces on one-way moves (B3, 2026-12-01) — in a real browser (Chromium + WebKit), EN/LTR and AR/RTL: the one-way
// detail's "N moved as damaged" and the variant drawer's "N damaged" render with their real strings inside the viewport.

const json = (data: unknown) => Promise.resolve({ ok: true, status: 200, statusText: '',
  headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
  json: async () => structuredClone(data), text: async () => JSON.stringify(data) })

const transfer = { id: 'tr-1', transfer_type: 'repair', transfer_mode: 'relocate_out', status: 'closed', note: null,
  expected_return_at: null, created_by: 'u1', created_at: '2026-12-01T07:00:00Z', closed_by: null, closed_at: null,
  sent_at: null, sent_by: null, cancelled_at: null, cancelled_by: null, reconcile_started_at: null, reconcile_started_by: null,
  destination_location_id: 'loc-2', destination_location_name: 'Showroom', source_location_id: null, source_location_name: null,
  lines: [{ id: 'line-1', variant_id: 'v1', sku: 'TEE-M', variant_title: 'M', product_title: 'Linen shirt', qty_out: 3,
    qty_returned_good: 0, qty_condemned: 0, qty_sold: 0, qty_lost: 0, qty_sent_damaged: 2 }],
  outstandingCount: 0, piecesEverCount: 3, phoneScanCount: 0 }

const breakdown = { variantId: 'v1', onHand: 3, committed: 0, available: 3, recentMovements: [],
  locations: [{ locationId: 'main', locationName: 'Main Warehouse', available: 3, onHand: 3 },
              { locationId: 'away', locationName: 'Showroom', available: null, onHand: 1, damaged: 2 }] }

function i18n(lang: 'en' | 'ar') {
  const i = i18next.createInstance()
  i.use(initReactI18next).init({ lng: lang, fallbackLng: 'en', initImmediate: false,
    resources: { en: { translation: en }, ar: { translation: ar } }, interpolation: { escapeValue: false } })
  return i
}

function mount(lang: 'en' | 'ar', node: React.ReactNode) {
  document.documentElement.dir = lang === 'ar' ? 'rtl' : 'ltr'
  return render(
    <I18nextProvider i18n={i18n(lang)}>
      <MemoryRouter initialEntries={['/transfers/tr-1']}>
        <ToastProvider>
          <div dir={lang === 'ar' ? 'rtl' : 'ltr'} className="p-6">{node}</div>
        </ToastProvider>
      </MemoryRouter>
    </I18nextProvider>)
}

function insideViewport(el: Element) {
  const r = el.getBoundingClientRect()
  return r.left >= -1 && r.right <= window.innerWidth + 1 && r.width > 0
}

describe('damaged pieces on one-way moves — layout', () => {
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    clearAccessToken()
    document.documentElement.dir = 'ltr'
  })

  for (const lang of ['en', 'ar'] as const) {
    const L = lang === 'ar' ? ar : en
    test(`one-way detail: "N moved as damaged" (${lang})`, async () => {
      await page.viewport(1280, 800)
      setAccessToken('h.' + btoa(JSON.stringify({ role: 'owner', exp: 9999999999 })) + '.s')
      vi.stubGlobal('fetch', vi.fn((url: string) => json(url.endsWith('/transfers/tr-1') ? transfer : {})))
      const { findByTestId } = mount(lang, <Routes><Route path="/transfers/:id" element={<TransferDetail />} /></Routes>)
      const el = await findByTestId('relocate-moved-damaged')
      expect(el.textContent).toBe(L.transfers.detail.movedDamaged.replace('{{count}}', '2'))
      expect(insideViewport(el)).toBe(true)
      expect(document.documentElement.scrollWidth).toBeLessThanOrEqual(window.innerWidth + 1)
    })

    test(`variant drawer: "N damaged" at the other location (${lang})`, async () => {
      await page.viewport(1280, 800)
      setAccessToken('h.' + btoa(JSON.stringify({ role: 'owner', exp: 9999999999 })) + '.s')
      vi.stubGlobal('fetch', vi.fn((url: string) => json(url.includes('/breakdown') ? breakdown : {})))
      const { findByTestId } = mount(lang, <VariantDrawer variant={{ id: 'v1', title: 'M', sku: 'TEE-M', imageUrl: null }} onClose={() => {}} />)
      const el = await findByTestId('loc-damaged-away')
      expect(el.textContent).toBe(L.inventory.drawer.damagedHere.replace('{{count}}', '2'))
      expect(insideViewport(el)).toBe(true)
    })
  }
})
