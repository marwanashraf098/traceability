import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, within, cleanup } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Routes, Route } from 'react-router-dom'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import i18next from 'i18next'
import en from '../locales/en.json'
import ar from '../locales/ar.json'
import * as api from '../api'
import StockTakeReview from '../pages/StockTakeReview'
import { ToastProvider } from '../components/ui'
import { StationProvider } from '../components/StationProvider'

// Stock take — moved or received during the count (ClickUp 123ru7v2cc0, D3):
//   md1 the review shows ONE section "Moved or received during the count" with each row's reason, a "Scan to count"
//       button (opens the existing scan overlay) and a Lookup link — no other action
//   md2 the section is absent when the reconciliation has no such pieces (unchanged screen)
//   md3 the finalize confirm shows the new total with its one line (and not the old drift line)
//   md4 Arabic: the section, its buttons and the confirm line in Arabic, RTL page; codes stay LTR
//   md5 finalized session: no section and no "Scan to count" (the scan loop is open-session only)

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return {
    ...actual,
    getStockTakeReconciliation: vi.fn(),
    getStockTakeSession:        vi.fn(),
    finalizeStockTake:          vi.fn(),
    getRoleFromToken:           vi.fn(() => 'owner'),
  }
})
vi.mock('../phone/relayStream', () => ({ openRelayStream: () => () => {} }))

const SESSION_ID = 'st-md'

function i18nFor(lng: 'en' | 'ar') {
  const inst = i18next.createInstance()
  inst.use(initReactI18next).init({
    lng, fallbackLng: 'en', initImmediate: false,
    resources: { en: { translation: en }, ar: { translation: ar } }, interpolation: { escapeValue: false },
  })
  return inst
}

function renderReview(lng: 'en' | 'ar' = 'en') {
  document.documentElement.dir = lng === 'ar' ? 'rtl' : 'ltr'
  return render(
    <StationProvider>
      <MemoryRouter initialEntries={[`/stock-take/${SESSION_ID}/review`]}>
        <I18nextProvider i18n={i18nFor(lng)}>
          <ToastProvider>
            <Routes>
              <Route path="/stock-take/:id/review" element={<StockTakeReview />} />
            </Routes>
          </ToastProvider>
        </I18nextProvider>
      </MemoryRouter>
    </StationProvider>,
  )
}

function session(overrides: Partial<api.StockTakeSessionDetail> = {}): api.StockTakeSessionDetail {
  return {
    sessionId: SESSION_ID, status: 'open', scopeType: 'all', locationId: 'loc-1', completeCount: true,
    openedBy: 'u1', openedByName: 'Owner', openedAt: '2026-11-30T07:00:00Z',
    finalizedBy: null, finalizedByName: null, finalizedAt: null, note: 'Main', shopifySync: null,
    ...overrides,
  }
}

const row = (pieceId: string, shortCode: string, why: 'moved' | 'received', productTitle: string): api.StockTakePieceRow => ({
  pieceId, shortCode, why, productTitle, variantId: 'v1', variantTitle: 'Blue / M', sku: 'TEE-BM', liveStatus: 'available',
})

function plan(overrides: Partial<api.StockTakeFinalizePlan> = {}): api.StockTakeFinalizePlan {
  return {
    scans: 10, expectedFree: 11, scannedFree: 10, coveragePercent: 90.9, writeOffs: 1, writeOffPieces: [],
    damageCorrections: 0, founds: 0, foundIncrements: 0, driftSkipped: 1, movedOrReceivedDuringCount: 2,
    alreadyWrittenOff: 0, shopifyDecrement: 1, byVariant: [], requiresTypedConfirmation: false,
    minCoveragePercent: 80, maxWriteOffPercent: 10, blockedReason: null,
    ...overrides,
  }
}

function reconciliation(overrides: Partial<api.StockTakeReconciliation> = {}): api.StockTakeReconciliation {
  return {
    sessionId: SESSION_ID, status: 'open', completeCount: true, coveragePercent: 90.9,
    buckets: {
      on_shelf_counted: [], on_shelf_uncounted: [], committed_to_orders: [], with_courier_or_delivered: [],
      returns_bench: [], damaged: [], previously_written_off: [], unexpected_finds: [],
    },
    movedOrReceivedDuringCount: [row('p-moved', 'S000101', 'moved', 'Tee'), row('p-recv', 'S000202', 'received', 'Hoodie')],
    variantRollup: [],
    finalizePlan: plan(),
    ...overrides,
  }
}

describe('Stock take review — moved or received during the count', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.stubGlobal('fetch', vi.fn(() => Promise.resolve({
      ok: true, status: 200, statusText: '', headers: { get: () => 'application/json' }, json: async () => ({}),
    })))
    vi.mocked(api.getStockTakeSession).mockResolvedValue(session())
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    document.documentElement.dir = 'ltr'
  })

  test('md1 — one section, each row with its reason, Scan to count opens the scan overlay, Lookup link', async () => {
    vi.mocked(api.getStockTakeReconciliation).mockResolvedValue(reconciliation())
    renderReview()

    const section = await screen.findByTestId('moved-or-received')
    expect(within(section).getByText('Moved or received during the count')).toBeInTheDocument()
    expect(section).toHaveTextContent("These pieces moved or arrived while you were counting, so they won't be marked lost.")
    const moved = within(section).getByTestId('moved-row-p-moved')
    expect(moved).toHaveTextContent('Moved during the count')
    expect(within(section).getByTestId('moved-row-p-recv')).toHaveTextContent('Received during the count')
    expect(within(moved).getByRole('link', { name: 'Open in Lookup' })).toHaveAttribute('href', '/lookup?q=p-moved')
    // No new action: only the scan loop and the Lookup link.
    expect(within(moved).getAllByRole('button').map(b => b.textContent)).toEqual(['Scan to count'])

    expect(screen.queryByTestId('review-scan-overlay')).toBeNull()
    await userEvent.click(within(moved).getByRole('button', { name: 'Scan to count' }))
    expect(await screen.findByTestId('review-scan-overlay')).toBeInTheDocument()
  })

  test('md2 — no such pieces: no section', async () => {
    vi.mocked(api.getStockTakeReconciliation).mockResolvedValue(reconciliation({ movedOrReceivedDuringCount: [] }))
    renderReview()
    await screen.findByText('Finalize')
    expect(screen.queryByTestId('moved-or-received')).toBeNull()
  })

  test('md3 — the finalize confirm shows the new total with its one line', async () => {
    vi.mocked(api.getStockTakeReconciliation).mockResolvedValue(reconciliation())
    renderReview()
    await userEvent.click(await screen.findByText('Finalize'))
    const line = await screen.findByTestId('finalize-moved-or-received')
    expect(line).toHaveTextContent("2 piece(s): These pieces moved or arrived while you were counting, so they won't be marked lost.")
    expect(screen.queryByText('1 piece(s) changed status during the count and are left as they are.')).toBeNull()
  })

  test('md4 — Arabic, RTL', async () => {
    vi.mocked(api.getStockTakeReconciliation).mockResolvedValue(reconciliation())
    renderReview('ar')

    const section = await screen.findByTestId('moved-or-received')
    expect(document.documentElement.dir).toBe('rtl')
    expect(within(section).getByText('قطع نُقلت أو استُلمت أثناء الجرد')).toBeInTheDocument()
    const moved = within(section).getByTestId('moved-row-p-moved')
    expect(moved).toHaveTextContent('نُقلت أثناء الجرد')
    expect(within(section).getByTestId('moved-row-p-recv')).toHaveTextContent('استُلمت أثناء الجرد')
    expect(within(moved).getByRole('button', { name: 'امسح لتُحسب' })).toBeInTheDocument()
    expect(within(moved).getByRole('link', { name: 'افتح في البحث' })).toBeInTheDocument()
    expect(within(moved).getByText('S000101')).toHaveAttribute('dir', 'ltr')

    await userEvent.click(screen.getByRole('button', { name: ar.stocktake.review.finalizeButton }))
    expect(await screen.findByTestId('finalize-moved-or-received'))
      .toHaveTextContent('2 قطعة: هذه القطع نُقلت أو وصلت أثناء الجرد، لذلك لن تُسجَّل مفقودة.')
  })

  test('md5 — finalized: no section, no Scan to count', async () => {
    vi.mocked(api.getStockTakeSession).mockResolvedValue(session({ status: 'finalized', finalizedAt: '2026-11-30T09:00:00Z' }))
    vi.mocked(api.getStockTakeReconciliation).mockResolvedValue(reconciliation({ status: 'finalized', finalizePlan: undefined }))
    renderReview()
    await screen.findByText('Shopify sync')
    // Finalized reviews show the read-only lists; the section is part of the open review only.
    expect(screen.queryByTestId('moved-or-received')).toBeNull()
    expect(screen.queryByRole('button', { name: 'Scan to count' })).toBeNull()
  })
})
