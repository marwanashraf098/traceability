import { afterEach, describe, expect, test, vi } from 'vitest'
import { page, server } from 'vitest/browser'
import { cleanup, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import i18next from 'i18next'
import { MemoryRouter } from 'react-router-dom'
import '../index.css'
import '../portal/portal.css'
import PortalApp from '../portal/PortalApp'
import { createPortalI18n } from '../portal/i18n'
import ar from '../locales/ar.json'
import en from '../locales/en.json'
import { ToastProvider } from '../components/ui'
import { stubFetchWithShellDefaults } from '../test/mockShellFetch'
import ExchangesRefunds from '../pages/ExchangesRefunds'

// Merge exchange requests (2026-12-01) in a real browser (Chromium + WebKit), EN/LTR and AR/RTL: the To approve list's
// "2 requests on #3613" chip + Approve together, the request drawer's Approve together + its confirm dialog, and the
// portal's multi-item exchange screen — nothing scrolls sideways. Set VITE_MERGE_SHOTS=<dir> to save a screenshot of each.

const SHOTS = (import.meta.env.VITE_MERGE_SHOTS as string | undefined) || null

const json = (d: unknown, status = 200) =>
  Promise.resolve(new Response(JSON.stringify(d), { status, headers: { 'content-type': 'application/json' } }))

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  document.documentElement.dir = 'ltr'
  document.documentElement.lang = 'en'
})

async function settle(ms = 300) {
  await new Promise(r => setTimeout(r, ms))
}

function noSideScroll() {
  expect(document.documentElement.scrollWidth, 'page scrolls sideways').toBeLessThanOrEqual(window.innerWidth)
}

async function shot(name: string) {
  if (!SHOTS) return
  await settle()
  await page.screenshot({ path: `${SHOTS}/${server.browser}-${name}.png` })
}

const SAME = { count: 2, requestIds: ['rr-1', 'rr-2'], references: ['RR-7K3F9M', 'RR-Q2W8ZD'], canApproveTogether: true }

const kase = (id: string, reference: string, over: Record<string, unknown> = {}) => ({
  caseType: 'A', id, kind: 'exchange', reference, source: 'returns_page',
  customerName: 'Mariam Saleh', orderNumber: '#3613', stage: 'to_do', nextStep: 'approve', tone: 'action',
  overdueDays: null, status: 'requested',
  reason: { bookingStatus: null, bookingError: null, itemsCount: 1, arrivedCount: 0, awaitingCount: 1, candidateCount: 0,
    candidateReferences: null, trackingNumber: null, refundTotal: '0.00', currency: 'EGP', closeReason: null, inspectionState: null },
  alerts: [], itemsSummary: 'Linen Shirt White / M → White / L', itemsSummaryAr: 'Linen Shirt White / M → White / L',
  notScanned: false, updatedAt: new Date().toISOString(), legStatus: null,
  target: { requestId: id, exchangeId: null, shipmentId: null }, ...over,
})

const DETAIL = {
  id: 'rr-1', reference: 'RR-7K3F9M', orderId: 'order-1', orderNumber: '#3613', customerName: 'Mariam Saleh',
  customerPhone: '01012345678', type: 'exchange', status: 'requested', email: null, note: null,
  createdAt: '2026-11-28T10:00:00Z', deliveredAt: '2026-11-20T10:00:00Z', pickupCity: 'Cairo', pickupZone: 'Nasr City',
  pickupCityId: null, pickupCityName: null, pickupDistrictId: null, pickupDistrictName: null, pickupDistrictNameAr: null,
  decidedAt: null, decidedBy: null, decidedByName: null, rejectionReason: null, returnShipmentId: null,
  sameOrderRequests: SAME,
  items: [{ id: 'item-1', pieceId: 'piece-1', shortCode: 'P000245', variantId: 'v-white-m', productTitle: 'Linen Shirt',
    variantTitle: 'White / M', imageUrl: null, reasonCode: 'wrong_size', active: true,
    replacementVariantId: 'v-white-l', replacementVariantTitle: 'White / L', replacementAvailable: 3, replacementInStock: true }],
}

const PREVIEW = {
  ...SAME, survivorReference: 'RR-7K3F9M',
  requests: [
    { id: 'rr-1', reference: 'RR-7K3F9M', type: 'exchange', items: 1, createdAt: '2026-11-28T10:00:00Z' },
    { id: 'rr-2', reference: 'RR-Q2W8ZD', type: 'exchange', items: 1, createdAt: '2026-11-29T10:00:00Z' },
  ],
  amounts: { currency: 'EGP', fee: '50.00', priceDifference: '150.00', collect: '200.00', customerOwed: '0.00' },
}

function merchantBackend() {
  stubFetchWithShellDefaults(vi.fn((url: string) => {
    const u = new URL(url, 'http://x')
    if (u.pathname.endsWith('/returns-exchanges/counts')) {
      return json({ stages: { all: 3, to_do: 3, in_progress: 0, done: 0 },
        tiles: { toApprove: 3, replacementToChoose: 0, toLinkOrder: 0, refundToRecord: 0, bookingProblem: 0 } })
    }
    if (u.pathname.endsWith('/returns-exchanges')) {
      return json({ items: [
        kase('rr-1', 'RR-7K3F9M', { sameOrderRequests: SAME }),
        kase('rr-2', 'RR-Q2W8ZD', { sameOrderRequests: SAME, customerName: 'Mariam Saleh' }),
        kase('rr-3', 'RR-H4N2PL', { orderNumber: '#4001', customerName: 'Omar Fathy', sameOrderBooked: 'RR-T6Y1UX' }),
      ], nextCursor: null })
    }
    if (u.pathname.endsWith('/approve-together')) return json(PREVIEW)
    if (u.pathname.endsWith('/return-requests/rr-1')) return json(DETAIL)
    if (u.pathname.includes('/tenant/portal-settings')) return json({ pickupBooking: true })
    return json({})
  }))
}

async function merchantI18n(lng: 'en' | 'ar') {
  const i18n = i18next.createInstance()
  await i18n.use(initReactI18next).init({ lng, fallbackLng: 'en', initImmediate: false,
    resources: { ar: { translation: ar }, en: { translation: en } }, interpolation: { escapeValue: false } })
  document.documentElement.dir = lng === 'ar' ? 'rtl' : 'ltr'
  document.documentElement.lang = lng
  return i18n
}

function renderMerchant(i18n: typeof i18next, entries: string[], lng: 'en' | 'ar') {
  render(
    <MemoryRouter initialEntries={entries}>
      <I18nextProvider i18n={i18n}>
        <ToastProvider>
          <main dir={lng === 'ar' ? 'rtl' : 'ltr'} lang={lng} className="bg-base min-h-screen p-6">
            <ExchangesRefunds />
          </main>
        </ToastProvider>
      </I18nextProvider>
    </MemoryRouter>,
  )
}

const SHIRT = {
  variantId: 'v-white-m', productTitle: 'Linen Shirt', variantTitle: 'White / M', imageUrl: null,
  deliveredQuantity: 1, returnableQuantity: 1, nonReturnable: false,
  optionAxes: [{ name: null, kind: 'colour' }, { name: null, kind: 'size' }], currentOptions: ['White', 'M'],
  exchangeOptions: [
    { variantId: 'v-white-l', title: 'White / L', options: ['White', 'L'], inStock: true },
    { variantId: 'v-white-s', title: 'White / S', options: ['White', 'S'], inStock: false },
  ],
}
const PANTS = {
  variantId: 'v-pants-32', productTitle: 'Chino Pants', variantTitle: '32', imageUrl: null,
  deliveredQuantity: 1, returnableQuantity: 1, nonReturnable: false,
  optionAxes: [{ name: null, kind: 'size' }], currentOptions: ['32'],
  exchangeOptions: [
    { variantId: 'v-pants-30', title: '30', options: ['30'], inStock: true },
    { variantId: 'v-pants-34', title: '34', options: ['34'], inStock: true },
  ],
}

describe('merge exchange requests layout', () => {
  for (const lng of ['en', 'ar'] as const) {
    test(`merchant ${lng}: To approve list — "2 requests on #3613" chip + Approve together`, async () => {
      await page.viewport(1280, 800)
      merchantBackend()
      const i18n = await merchantI18n(lng)
      renderMerchant(i18n, ['/exchanges'], lng)
      const rows = await screen.findAllByTestId('case-row')
      const chip = within(rows[0]).getByTestId('same-order-chip')
      expect(chip).toHaveTextContent(lng === 'ar' ? '2 طلبات على #3613' : '2 requests on #3613')
      expect(within(rows[0]).getByTestId('approve-together')).toBeVisible()
      await settle()
      noSideScroll()
      await shot(`merchant-${lng}-1-list`)
    })

    test(`merchant ${lng}: drawer Approve together + confirm dialog`, async () => {
      await page.viewport(1280, 900)
      merchantBackend()
      const i18n = await merchantI18n(lng)
      const t = i18n.getFixedT(lng)
      renderMerchant(i18n, ['/exchanges?tab=requests&request=rr-1'], lng)
      const drawer = await screen.findByTestId('return-request-drawer')
      await within(drawer).findByTestId('exchange-swap')
      const together = within(drawer).getByRole('button', { name: t('exchangesRefunds.requests.merge.approveTogether') })
      await settle()
      noSideScroll()
      await shot(`merchant-${lng}-2-drawer`)
      await userEvent.click(together)
      const dialog = await screen.findByTestId('approve-together-dialog')
      await within(dialog).findByTestId('approve-together-requests')
      const r = dialog.getBoundingClientRect()
      expect(r.left).toBeGreaterThanOrEqual(0)
      expect(r.right).toBeLessThanOrEqual(window.innerWidth + 0.5)
      await shot(`merchant-${lng}-3-confirm-dialog`)
    })

    test(`portal ${lng}: multi-item exchange — pick several items, each its own replacement`, async () => {
      await page.viewport(390, 844)
      vi.stubGlobal('fetch', vi.fn((url: string) => {
        if (url.endsWith('/config')) {
          return json({ storeName: 'Nour Studio', returnWindowDays: 30, reasonCodes: ['wrong_size', 'damaged', 'other'],
            logoUrl: null, brandColor: '#1F5C4A', policyText: null, autoApprove: false, pickupBooking: false, exchangesEnabled: true })
        }
        if (url.endsWith('/lookup')) {
          return json({ token: 't', orderNumber: '#3613', deliveredAt: '2026-11-18T10:00:00Z', pickup: null, exchangeMaxItems: 10,
            combinedRequests: [{ reference: 'RR-AB12CD', combinedWith: 'RR-7K3F9M' }], lines: [SHIRT, PANTS] })
        }
        return json({}, 404)
      }))
      const i18n = createPortalI18n(lng)
      const t = i18n.getFixedT(lng)
      const user = userEvent.setup()
      render(<I18nextProvider i18n={i18n}><PortalApp slug="nourstudio" /></I18nextProvider>)
      await screen.findByRole('heading', { name: t('p1.title') })
      await user.type(screen.getByLabelText(t('p1.orderLabel')), '#3613')
      await user.type(screen.getByLabelText(t('p1.phoneLabel')), '010 1234 5678')
      await user.click(screen.getByRole('button', { name: t('p1.find') }))
      await user.click(await screen.findByRole('radio', { name: new RegExp(t('x1.exchange')) }))
      for (const i of [0, 1]) {
        const line = screen.getAllByTestId('exchange-line')[i]
        await user.click(within(line).getByRole('checkbox'))
        await user.selectOptions(within(screen.getAllByTestId('exchange-line')[i]).getByLabelText(t('x1.reasonLabel')), 'wrong_size')
      }
      await settle()
      noSideScroll()
      if (SHOTS) {
        await page.viewport(390, Math.max(844, Math.ceil(document.documentElement.scrollHeight)))
        await shot(`portal-${lng}-1-multi-select`)
        await page.viewport(390, 844)
      }
      await user.click(screen.getByRole('button', { name: t('p2.continue') }))
      const items = await screen.findAllByTestId('multi-item')
      await user.click(within(within(items[0]).getByRole('group', { name: t('x2.size') })).getByRole('radio', { name: 'L' }))
      await user.click(within(within(items[1]).getByRole('group', { name: t('x2.size') })).getByRole('radio', { name: '34' }))
      await settle()
      noSideScroll()
      if (SHOTS) {
        await page.viewport(390, Math.max(844, Math.ceil(document.documentElement.scrollHeight)))
        await shot(`portal-${lng}-2-multi-replacements`)
        await page.viewport(390, 844)
      }
    })
  }
})
