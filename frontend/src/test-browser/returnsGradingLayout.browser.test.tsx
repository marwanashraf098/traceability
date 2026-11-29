import { afterEach, describe, expect, test, vi } from 'vitest'
import { page } from 'vitest/browser'
import { cleanup, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import i18next from 'i18next'
import { MemoryRouter } from 'react-router-dom'
import type { ReactElement } from 'react'
import '../index.css'
import ar from '../locales/ar.json'
import en from '../locales/en.json'
import { ToastProvider } from '../components/ui'
import { StationProvider } from '../components/StationProvider'
import { stubFetchWithShellDefaults } from '../test/mockShellFetch'
import * as apiModule from '../api'
import type { ReturnRequestDetail } from '../api'
import Returns from '../pages/Returns'
import ExceptionsPage from '../pages/Exceptions'
import { ReplacementCameBack } from '../pages/exchangesRefunds/RequestLifecycle'

// Defect replacement S5 in a real browser (Chromium + WebKit), phone 390, EN/LTR and AR/RTL: the Scan returns rows
// (a damaged replacement with Damaged first and its restock confirm; the exchange's outgoing piece, delivered with its
// confirm and with the courier with the warning only), the exchange_replacement_returned alert on the Alerts page and
// the drawer note — nothing scrolls sideways and every new block stays inside the page.
// Set VITE_S5_SHOTS=<dir> to also save a screenshot of each state.

const SHOTS = (import.meta.env.VITE_S5_SHOTS as string | undefined) || null

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

const json = (data: unknown, status = 200) => Promise.resolve({
  ok: status < 400, status, statusText: '',
  headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : k.toLowerCase() === 'content-length' ? '10' : null) },
  json: async () => structuredClone(data),
})

const row = (id: string, over: Record<string, unknown> = {}) => ({ id: `it-${id}`, piece_id: `piece-${id}`,
  barcode: `G00421${id.length}`, status: 'return_pending_inspection', variant_title: 'White / M',
  product_title: 'Linen Shirt', sku: 'LS-WM', disposition: 'pending', unexpected: false, damage_reason: null,
  via_phone: false, order_number: '#1047', scanned_at: '2026-11-28T11:02:00Z', ...over })

const ITEMS = [
  row('d', { barcode: 'G004211', replacementDefect: { reason: 'damaged', requestReference: 'RR-7K3F9M' } }),
  row('o', { barcode: 'G004212', order_number: 'EXC-4955034034',
    outgoingExchange: { orderNumber: 'EXC-4955034034', originalOrderNumber: '#1047', requestReference: 'RR-7K3F9M', confirmRequired: true, courier: 'bosta' } }),
  row('w', { barcode: 'G004213', order_number: 'EXC-RR-1',
    outgoingExchange: { orderNumber: 'EXC-RR-1', originalOrderNumber: '#1052', requestReference: 'RR-2B8D4Q', confirmRequired: false } }),
]

const ALERT = {
  type: 'exchange_replacement_returned', severity: 'MEDIUM', subject_type: 'piece',
  subject_key: 'exchange_replacement_returned:event:e1', piece_id: 'piece-o', order_id: 'o-1', order_number: '#1047',
  ageSeconds: 600, suggestedAction: 'rebook_or_refund', actionUrl: '/exchanges?tab=requests&request=rr-1',
  descriptionEn: "Customer didn't get the replacement — rebook or refund. The new piece G004212 (Linen Shirt / White / M) sent for order #1047 (request RR-7K3F9M) came back in Scan returns.",
  descriptionAr: 'لم يستلم العميل البديل — أعِد الحجز أو استرد المبلغ. القطعة الجديدة G004212 (Linen Shirt / White / M) المرسلة للطلب #1047 (الطلب RR-7K3F9M) عادت في مسح المرتجعات.',
}

function backend(url: string, opts: RequestInit = {}) {
  const method = (opts.method ?? 'GET').toUpperCase()
  if (url.includes('/returns/awaiting-scan')) return json({ count: 0, items: [] })
  if (url.includes('/returns/sessions?')) return json({ items: [], total: 0 })
  if (url.endsWith('/returns/analytics')) return json({ totalReturns: 0, restockedCount: 0, damagedCount: 0, mismatchCount: 0,
    expectedNotScannedCount: 0, unassignedPendingCount: 0, unassignedPending: [] })
  if (url.endsWith('/returns/sessions') && method === 'POST') return json({ sessionId: 'rs-1' })
  if (url.endsWith('/returns/sessions/rs-1') && method === 'GET') return json({ id: 'rs-1', status: 'open', opened_by: 'u',
    opened_at: '2026-11-28T11:00:00Z', closed_by: null, closed_at: null, note: null, items: ITEMS, expectedPieces: [],
    parcels: [], lastScan: null })
  if (url.includes('/exceptions?')) return json({ total: 1, page: 0, size: 25, items: [ALERT],
    counts: { critical: 0, high: 0, medium: 1, low: 0 } })
  return json({})
}

async function i18nFor(lng: 'en' | 'ar') {
  const i18n = i18next.createInstance()
  await i18n.use(initReactI18next).init({ lng, fallbackLng: 'en', initImmediate: false,
    resources: { ar: { translation: ar }, en: { translation: en } }, interpolation: { escapeValue: false } })
  document.documentElement.dir = lng === 'ar' ? 'rtl' : 'ltr'
  document.documentElement.lang = lng
  return i18n
}

async function mount(lng: 'en' | 'ar', ui: ReactElement, path = '/') {
  const i18n = await i18nFor(lng)
  return render(
    <StationProvider>
      <MemoryRouter initialEntries={[path]}>
        <I18nextProvider i18n={i18n}>
          <ToastProvider>
            <main dir={lng === 'ar' ? 'rtl' : 'ltr'} lang={lng} className="bg-base min-h-screen">{ui}</main>
          </ToastProvider>
        </I18nextProvider>
      </MemoryRouter>
    </StationProvider>,
  )
}

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  document.documentElement.dir = 'ltr'
  document.documentElement.lang = 'en'
})

async function settle() { await new Promise(r => setTimeout(r, 250)) }

function fitsSideways(el: HTMLElement | null) {
  expect(document.documentElement.scrollWidth, 'page scrolls sideways').toBeLessThanOrEqual(window.innerWidth)
  if (!el) return
  const r = el.getBoundingClientRect()
  expect(r.left).toBeGreaterThanOrEqual(-0.5)
  expect(r.right).toBeLessThanOrEqual(window.innerWidth + 0.5)
}

async function shot(name: string) {
  if (!SHOTS) return
  await page.viewport(390, Math.max(844, Math.ceil(document.documentElement.scrollHeight)))
  await settle()
  await page.screenshot({ path: `${SHOTS}/${name}.png` })
  await page.viewport(390, 844)
}

const btn = (id: string) => screen.getByTestId(id).querySelector('button') as HTMLButtonElement

describe('S5 grading layout', () => {
  for (const lng of ['en', 'ar'] as const) {
    test(`Scan returns ${lng}: damaged replacement, outgoing piece delivered / with the courier`, async () => {
      await page.viewport(390, 844)
      vi.stubGlobal('AudioContext', undefined)
      vi.mocked(apiModule.getRoleFromToken).mockReturnValue('owner')
      stubFetchWithShellDefaults(vi.fn(backend))
      const user = userEvent.setup()
      await mount(lng, <Returns />, '/returns')
      await user.click(await screen.findByTestId('open-session-button'))
      await screen.findByTestId('item-piece-d')
      await settle()
      for (const id of ['defect-note-piece-d', 'outgoing-piece-o', 'outgoing-piece-w']) fitsSideways(screen.getByTestId(id))
      fitsSideways(screen.getByTestId('item-piece-d'))
      // Damaged first on the damaged replacement (in reading order: left in LTR, right in RTL).
      const damage = btn('damage-piece-d').getBoundingClientRect()
      const restock = btn('restock-piece-d').getBoundingClientRect()
      expect(lng === 'ar' ? damage.left > restock.left : damage.left < restock.left, 'Damaged comes first').toBe(true)
      await shot(`scan-${lng}-1-rows`)

      await user.click(btn('restock-piece-d'))
      fitsSideways(await screen.findByTestId('restock-confirm-piece-d'))
      await shot(`scan-${lng}-2-damaged-replacement-confirm`)

      await user.click(btn('restock-piece-o'))
      fitsSideways(await screen.findByTestId('restock-confirm-piece-o'))
      expect(screen.queryByTestId('restock-confirm-piece-d'), 'one confirm at a time').toBeNull()
      await shot(`scan-${lng}-3-outgoing-delivered-confirm`)
      expect(within(screen.getByTestId('item-piece-w')).queryByTestId('restock-confirm-piece-w')).toBeNull()
    })

    test(`Alerts ${lng}: Customer didn't get the replacement`, async () => {
      await page.viewport(390, 844)
      stubFetchWithShellDefaults(vi.fn(backend))
      await mount(lng, <div className="p-4"><ExceptionsPage /></div>, '/exceptions')
      const text = lng === 'ar' ? 'لم يستلم العميل البديل' : "Customer Didn’t Get The Replacement"
      await expect.poll(() => document.body.textContent?.includes(text)).toBe(true)
      await settle()
      fitsSideways(null)
      await shot(`alert-${lng}`)
    })

    test(`drawer note ${lng}`, async () => {
      await page.viewport(390, 844)
      const detail = { id: 'rr-1', status: 'pickup_booked', replacementCameBack: [
        { pieceId: 'p1', shortCode: 'G004212', productTitle: 'Linen Shirt', variantTitle: 'White / M', at: '2026-11-28T11:02:00Z' }],
      } as unknown as ReturnRequestDetail
      await mount(lng, <div className="p-6 bg-surface"><ReplacementCameBack detail={detail} /></div>)
      const note = await screen.findByTestId('replacement-came-back')
      await settle()
      fitsSideways(note)
      await shot(`drawer-note-${lng}`)
    })
  }
})
