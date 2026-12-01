import { afterEach, describe, expect, test, vi } from 'vitest'
import { page, userEvent } from 'vitest/browser'
import { cleanup, render } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import i18next from 'i18next'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import '../index.css'
import ar from '../locales/ar.json'
import en from '../locales/en.json'
import { setAccessToken, clearAccessToken } from '../auth'
import { ToastProvider } from '../components/ui'
import TransferReconcile from '../pages/TransferReconcile'
import TransferScanOut from '../pages/TransferScanOut'

// Damaged pieces on transfers (F1, 2026-12-01) — in a real browser (Chromium + WebKit), EN/LTR and AR/RTL: the
// reconcile screen's "N sent damaged" badge, hint, Good / Damaged toggle and "Lost only" cells, and the scan-out line's
// Damaged badge, render with their real strings inside the viewport width (nothing overflows sideways).

const json = (data: unknown) => Promise.resolve({ ok: true, status: 200, statusText: '',
  headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
  json: async () => structuredClone(data), text: async () => JSON.stringify(data) })

const line = (over: Record<string, unknown>) => ({ id: 'line-1', variant_id: 'v1', sku: 'TEE-M', variant_title: 'M',
  product_title: 'Linen shirt', qty_out: 2, qty_returned_good: 0, qty_condemned: 0, qty_sold: 0, qty_lost: 0, phone_scans: 0,
  ...over })
const transfer = (status: string, l: Record<string, unknown>, outstanding: number) => ({ id: 'tr-1', transfer_type: 'repair',
  transfer_mode: 'round_trip', status, note: null, expected_return_at: null, created_by: 'u1', created_at: '2026-12-01T07:00:00Z',
  closed_by: null, closed_at: null, sent_at: null, sent_by: null, cancelled_at: null, cancelled_by: null,
  reconcile_started_at: null, reconcile_started_by: null, destination_location_id: 'loc-2', destination_location_name: 'Factory',
  source_location_id: null, source_location_name: null, lines: [line(l)], outstandingCount: outstanding, piecesEverCount: 2,
  phoneScanCount: 0 })

function i18n(lang: 'en' | 'ar') {
  const i = i18next.createInstance()
  i.use(initReactI18next).init({ lng: lang, fallbackLng: 'en', initImmediate: false,
    resources: { en: { translation: en }, ar: { translation: ar } }, interpolation: { escapeValue: false } })
  return i
}

function mount(lang: 'en' | 'ar', path: string) {
  document.documentElement.dir = lang === 'ar' ? 'rtl' : 'ltr'
  return render(
    <I18nextProvider i18n={i18n(lang)}>
      <MemoryRouter initialEntries={[path]}>
        <ToastProvider>
          <div dir={lang === 'ar' ? 'rtl' : 'ltr'} className="p-6" data-testid="frame">
            <Routes>
              <Route path="/transfers/:id/reconcile" element={<TransferReconcile />} />
              <Route path="/transfers/:id/scan-out" element={<TransferScanOut />} />
            </Routes>
          </div>
        </ToastProvider>
      </MemoryRouter>
    </I18nextProvider>)
}

function insideViewport(el: Element) {
  const r = el.getBoundingClientRect()
  return r.left >= -1 && r.right <= window.innerWidth + 1 && r.width > 0
}

describe('damaged pieces on transfers — layout', () => {
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    clearAccessToken()
    document.documentElement.dir = 'ltr'
  })

  for (const lang of ['en', 'ar'] as const) {
    test(`reconcile: badge, hint, toggle and Lost-only cells (${lang})`, async () => {
      await page.viewport(1280, 800)
      setAccessToken('h.' + btoa(JSON.stringify({ role: 'owner', exp: 9999999999 })) + '.s')
      vi.stubGlobal('fetch', vi.fn((url: string) => json(url.endsWith('/transfers/tr-1')
        ? transfer('reconciling', { qty_sent_damaged: 2, outstanding_sent_damaged: 2, qty_still_damaged: 0 }, 2) : {})))
      const { findByTestId, getByTestId } = mount(lang, '/transfers/tr-1/reconcile')
      const tr = lang === 'ar' ? ar.transfers.reconcile : en.transfers.reconcile

      const badge = await findByTestId('sent-damaged-line-1')
      expect(badge.textContent).toBe(tr.sentDamagedBadge.replace('{{count}}', '2'))
      expect(getByTestId('sent-damaged-hint').textContent).toBe(tr.sentDamagedHint)
      expect(getByTestId('condition-condemned-btn').textContent).toBe(tr.damaged)
      expect(getByTestId('lost-only-sold-line-1').textContent).toBe(tr.sentDamagedLostOnly)
      for (const el of [badge, getByTestId('sent-damaged-hint'), getByTestId('condition-condemned-btn'),
                        getByTestId('shortfall-lost-line-1')]) {
        expect(insideViewport(el), `${el.getAttribute('data-testid')} inside the viewport`).toBe(true)
      }
      expect(document.documentElement.scrollWidth).toBeLessThanOrEqual(window.innerWidth + 1)
    })

    test(`scan-out: the Damaged badge on a scanned line (${lang})`, async () => {
      await page.viewport(1280, 800)
      setAccessToken('h.' + btoa(JSON.stringify({ role: 'owner', exp: 9999999999 })) + '.s')
      vi.stubGlobal('fetch', vi.fn((url: string, opts: RequestInit = {}) => {
        if (url.endsWith('/transfers/tr-1/scan-out') && (opts.method ?? 'GET') === 'POST') {
          return json({ success: true, code: 'SCANNED', message_en: null, message_ar: null, pieceId: 'p1', barcode: 'DMG-0001',
            variantId: 'v1', lineId: 'line-1', qtyOut: 1, sentDamaged: true })
        }
        return json(url.endsWith('/transfers/tr-1') ? transfer('preparing', { qty_out: 1 }, 0) : {})
      }))
      const { findByTestId, findByPlaceholderText } = mount(lang, '/transfers/tr-1/scan-out')
      const input = await findByPlaceholderText((lang === 'ar' ? ar : en).transfers.scanOut.placeholder)
      await userEvent.click(input)
      await userEvent.type(input, 'DMG-0001')
      await userEvent.keyboard('{Enter}')
      const badge = await findByTestId('scan-damaged-badge')
      expect(badge.textContent).toBe((lang === 'ar' ? ar : en).transfers.scanOut.damagedBadge)
      expect(insideViewport(badge)).toBe(true)
      expect(document.documentElement.scrollWidth).toBeLessThanOrEqual(window.innerWidth + 1)
    })
  }
})
