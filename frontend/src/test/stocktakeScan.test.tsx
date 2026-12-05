import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import { Routes, Route, MemoryRouter } from 'react-router-dom'
import { render } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { ToastProvider } from '../components/ui'
import { StationProvider } from '../components/StationProvider'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, waitFor } from './renderWithProviders'
import * as api from '../api'
import StockTakeScan from '../pages/StockTakeScan'
import i18n from '../i18n'

// ── Mock ─────────────────────────────────────────────────────────────────────

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return {
    ...actual,
    getStockTakeSession: vi.fn(),
    scanStockTakePiece:  vi.fn(),
    unscanStockTakePiece: vi.fn(),
    cancelStockTake: vi.fn(),
  }
})

const SESSION_ID = 'session-001'

function renderScan() {
  return renderWithProviders(
    <Routes>
      <Route path="/stock-take/:id/scan" element={<StockTakeScan />} />
    </Routes>,
    { initialEntries: [`/stock-take/${SESSION_ID}/scan`] },
  )
}

function makeSessionDetail(): api.StockTakeSessionDetail {
  return {
    sessionId: SESSION_ID,
    status: 'open',
    scopeType: 'all',
    locationId: 'loc-1',
    completeCount: false,
    openedBy: 'user-1',
    openedByName: 'Owner',
    openedAt: new Date().toISOString(),
    finalizedBy: null,
    finalizedByName: null,
    finalizedAt: null,
    note: null,
    shopifySync: null,
  }
}

function makeScanResult(overrides: Partial<api.StockTakeScanResult> = {}): api.StockTakeScanResult {
  return {
    sessionId: SESSION_ID,
    barcode: 'PC-ABC123',
    pieceId: 'piece-1',
    classification: 'match',
    alreadyScanned: false,
    ...overrides,
  }
}

// ── Tests ─────────────────────────────────────────────────────────────────────

describe('FR-21 Step 6.3 — Stock Take Scan screen', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.getStockTakeSession).mockResolvedValue(makeSessionDetail())
  })

  // sts1: default condition is GOOD; scanning sends condition='good'
  test('sts1 — default condition GOOD is sent on scan', async () => {
    vi.mocked(api.scanStockTakePiece).mockResolvedValue(makeScanResult())
    renderScan()

    const input = await screen.findByPlaceholderText('Scan barcode…')
    await userEvent.type(input, 'PC-ABC123')
    await userEvent.keyboard('{Enter}')

    await waitFor(() =>
      expect(api.scanStockTakePiece).toHaveBeenCalledWith(SESSION_ID, 'PC-ABC123', 'good')
    )
  })

  // sts2: mode toggle flips condition — subsequent scans send 'damaged'
  test('sts2 — condition mode toggle sets condition on scan', async () => {
    vi.mocked(api.scanStockTakePiece).mockResolvedValue(makeScanResult({ classification: 'condition_mismatch' }))
    renderScan()

    const damagedBtn = await screen.findByTestId('condition-damaged-btn')
    await userEvent.click(damagedBtn)

    const input = await screen.findByPlaceholderText('Scan barcode…')
    await userEvent.type(input, 'PC-XYZ999')
    await userEvent.keyboard('{Enter}')

    await waitFor(() =>
      expect(api.scanStockTakePiece).toHaveBeenCalledWith(SESSION_ID, 'PC-XYZ999', 'damaged')
    )
  })

  // sts3: match classification -> counted increments, success feedback shown
  test('sts3 — match classification counts and shows success feedback', async () => {
    vi.mocked(api.scanStockTakePiece).mockResolvedValue(makeScanResult({ classification: 'match' }))
    renderScan()

    const input = await screen.findByPlaceholderText('Scan barcode…')
    await userEvent.type(input, 'PC-ABC123')
    await userEvent.keyboard('{Enter}')

    await waitFor(() => expect(screen.getByTestId('counted-display')).toHaveTextContent('1'))
    const feedback = await screen.findByTestId('last-scan-feedback')
    expect(feedback).toHaveTextContent('Match')
    await waitFor(() => expect(screen.getByTestId('tally-matched')).toHaveTextContent('1'))
  })

  // sts4: unknown classification -> NOT counted, distinct "unknown barcode" feedback shown
  test('sts4 — unknown classification does not count, shows unknown-barcode feedback', async () => {
    vi.mocked(api.scanStockTakePiece).mockResolvedValue(
      makeScanResult({ classification: 'unknown', pieceId: null })
    )
    renderScan()

    const input = await screen.findByPlaceholderText('Scan barcode…')
    await userEvent.type(input, 'GARBAGE')
    await userEvent.keyboard('{Enter}')

    const feedback = await screen.findByTestId('last-scan-feedback')
    expect(feedback).toHaveTextContent('Unknown barcode')
    expect(screen.getByTestId('counted-display')).toHaveTextContent('0')
    await waitFor(() => expect(screen.getByTestId('tally-unknown')).toHaveTextContent('1'))
  })

  // sts7: unexpected_resurfaced and out_of_scope land in SEPARATE tally buckets — the
  // 4->5 split approved in this restyle. Neither one is the blind-count leak (both stay
  // outcomes-only, no denominator).
  test('sts7 — resurfaced and out-of-scope tally into distinct buckets, not merged', async () => {
    vi.mocked(api.scanStockTakePiece)
      .mockResolvedValueOnce(makeScanResult({ classification: 'unexpected_resurfaced', pieceId: 'piece-r' }))
      .mockResolvedValueOnce(makeScanResult({ classification: 'out_of_scope', pieceId: 'piece-o', barcode: 'PC-OOS999' }))
    renderScan()

    const input = await screen.findByPlaceholderText('Scan barcode…')
    await userEvent.type(input, 'PC-ABC123')
    await userEvent.keyboard('{Enter}')
    await waitFor(() => expect(screen.getByTestId('tally-resurfaced')).toHaveTextContent('1'))
    expect(screen.getByTestId('tally-outOfScope')).toHaveTextContent('0')

    await userEvent.clear(input)
    await userEvent.type(input, 'PC-OOS999')
    await userEvent.keyboard('{Enter}')
    await waitFor(() => expect(screen.getByTestId('tally-outOfScope')).toHaveTextContent('1'))
    expect(screen.getByTestId('tally-resurfaced')).toHaveTextContent('1')
  })

  // sts8: Abandon count opens a confirm modal and, on confirm, calls cancelStockTake ONLY —
  // never scanStockTakePiece or any resolve/finalize endpoint. This is the UI's first entry
  // point to cancel(); it must never bleed into the write-off path.
  test('sts8 — abandon count confirms and calls cancelStockTake only', async () => {
    vi.mocked(api.cancelStockTake).mockResolvedValue(undefined)
    renderScan()

    const abandonLink = await screen.findByTestId('abandon-link')
    await userEvent.click(abandonLink)

    expect(await screen.findByText('Abandon this count?')).toBeInTheDocument()

    const confirmBtn = screen.getByTestId('confirm-abandon')
    await userEvent.click(confirmBtn)

    await waitFor(() => expect(api.cancelStockTake).toHaveBeenCalledWith(SESSION_ID))
    expect(api.scanStockTakePiece).not.toHaveBeenCalled()
  })

  // sts5: unscan calls the API and decrements the tally/counted
  test('sts5 — unscan removes the entry and decrements counted', async () => {
    vi.mocked(api.scanStockTakePiece).mockResolvedValue(makeScanResult({ classification: 'match', pieceId: 'piece-9' }))
    vi.mocked(api.unscanStockTakePiece).mockResolvedValue(undefined)
    renderScan()

    const input = await screen.findByPlaceholderText('Scan barcode…')
    await userEvent.type(input, 'PC-ABC123')
    await userEvent.keyboard('{Enter}')

    await waitFor(() => expect(screen.getByTestId('counted-display')).toHaveTextContent('1'))

    const unscanBtns = await screen.findAllByTitle('Unscan')
    await userEvent.click(unscanBtns[0])

    await waitFor(() =>
      expect(api.unscanStockTakePiece).toHaveBeenCalledWith(SESSION_ID, 'piece-9')
    )
    await waitFor(() => expect(screen.getByTestId('counted-display')).toHaveTextContent('0'))
  })

  // sts6: idempotent re-scan (alreadyScanned=true) does not inflate the count
  test('sts6 — alreadyScanned result does not increment counted again', async () => {
    vi.mocked(api.scanStockTakePiece).mockResolvedValue(
      makeScanResult({ classification: 'match', alreadyScanned: true })
    )
    renderScan()

    const input = await screen.findByPlaceholderText('Scan barcode…')
    await userEvent.type(input, 'PC-ABC123')
    await userEvent.keyboard('{Enter}')

    await waitFor(() => expect(api.scanStockTakePiece).toHaveBeenCalled())
    expect(screen.getByTestId('counted-display')).toHaveTextContent('0')
  })
})

// ── 123ru7v3w65 — why a piece is "Out of scope", and re-scans that move it ──────

describe('123ru7v3w65 — out-of-scope reasons on the scan screen', () => {
  const INBOUND: api.StockTakeScanResult['transfer'] = {
    id: '572a4af9-bb2d-4a7b-8bf2-368a26ec3aa8', mode: 'relocate_return', status: 'preparing',
    from: 'Lokaminia', to: 'Main Warehouse', canReceivePiece: false,
  }

  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.getStockTakeSession).mockResolvedValue(makeSessionDetail())
  })
  afterEach(async () => { await i18n.changeLanguage('en') })

  /** The real i18n instance (EN + AR) — renderWithProviders' test instance carries English only. */
  function renderScanI18n() {
    return render(
      <StationProvider>
        <MemoryRouter initialEntries={[`/stock-take/${SESSION_ID}/scan`]}>
          <I18nextProvider i18n={i18n}>
            <ToastProvider>
              <Routes><Route path="/stock-take/:id/scan" element={<StockTakeScan />} /></Routes>
            </ToastProvider>
          </I18nextProvider>
        </MemoryRouter>
      </StationProvider>,
    )
  }

  async function scanCode(code: string) {
    const input = await screen.findByPlaceholderText(i18n.t('stocktake.scan.placeholder'))
    await userEvent.clear(input)
    await userEvent.type(input, code)
    await userEvent.keyboard('{Enter}')
  }

  test('oos1 — on an unreceived bring-back: the reason names where it comes from, with an Open transfer link', async () => {
    vi.mocked(api.scanStockTakePiece).mockResolvedValue(makeScanResult({
      barcode: 'P002243', pieceId: 'piece-2243', classification: 'out_of_scope',
      reason: 'ON_TRANSFER_INBOUND', transfer: INBOUND,
    }))
    renderScan()
    await scanCode('P002243')

    const line = await screen.findByTestId('last-scan-feedback')
    await waitFor(() => expect(line).toHaveTextContent(
      "On a transfer from Lokaminia that hasn't been received yet. Receive the transfer, then scan again."))
    expect(screen.getByTestId('last-scan-open-transfer')).toHaveAttribute('href', `/transfers/${INBOUND!.id}`)
    expect(screen.getByTestId('tally-outOfScope')).toHaveTextContent('1')
  })

  test('oos2 — every reason has its words in EN and AR, statuses through the piece-status labels', async () => {
    const cases: [Partial<api.StockTakeScanResult>, string, string][] = [
      [{ reason: 'ON_TRANSFER_OUTBOUND', transfer: { ...INBOUND!, mode: 'round_trip', from: 'Main Warehouse', to: 'Showroom' } },
        "On a transfer to Showroom that hasn't been sent yet — not counted here.",
        'على عملية نقل إلى Showroom لم تُرسل بعد — لا تُحتسب هنا.'],
      [{ reason: 'LEFT_CUSTODY', pieceStatus: 'sold' },
        'Recorded as Sold (Off-book) — not expected on the shelf.', 'مسجّلة كـ '],
      [{ reason: 'WRITTEN_OFF', pieceStatus: 'destroyed' }, 'Recorded as Destroyed.', 'مسجّلة كـ '],
      [{ reason: 'MOVED_AWAY', locationName: 'Lokaminia' }, 'Moved to Lokaminia.', 'نُقلت إلى Lokaminia.'],
      [{ reason: 'OTHER_LOCATION', locationName: 'Showroom' }, 'Recorded at Showroom, not here.', 'مسجّلة في Showroom وليس هنا.'],
      [{ reason: 'OTHER_VARIANT' }, 'Not one of the products in this count.', 'ليست من المنتجات ضمن هذا الجرد.'],
    ]
    for (const lang of ['en', 'ar'] as const) {
      await i18n.changeLanguage(lang)
      for (const [i, [extra, en, ar]] of cases.entries()) {
        vi.mocked(api.scanStockTakePiece).mockResolvedValueOnce(makeScanResult({
          barcode: `P00440${i}`, pieceId: `piece-${lang}-${i}`, classification: 'out_of_scope', ...extra,
        }))
        const r = renderScanI18n()
        await scanCode(`P00440${i}`)
        const line = await screen.findByTestId('last-scan-feedback')
        await waitFor(() => expect(line).toHaveTextContent(lang === 'en' ? en : ar))
        expect(line.textContent).not.toMatch(/sold|destroyed|_/)   // never a raw status value
        r.unmount()
      }
    }
    expect(document.documentElement.dir).toBe('rtl')
  })

  test('oos3 — no reason from the server: today\'s "Out of scope" (EN + AR)', async () => {
    vi.mocked(api.scanStockTakePiece).mockResolvedValue(makeScanResult({
      barcode: 'P004999', pieceId: 'piece-4999', classification: 'out_of_scope',
    }))
    const r = renderScanI18n()
    await scanCode('P004999')
    await waitFor(() => expect(screen.getByTestId('last-scan-feedback')).toHaveTextContent('Out of scope'))
    expect(screen.queryByTestId('last-scan-open-transfer')).not.toBeInTheDocument()
    r.unmount()

    await i18n.changeLanguage('ar')
    renderScanI18n()
    await scanCode('P004999')
    await waitFor(() => expect(screen.getByTestId('last-scan-feedback')).toHaveTextContent('خارج النطاق'))
  })

  test('oos4 — re-scan after the transfer was received: moves the piece from Out of scope to Match, one line, no double count', async () => {
    vi.mocked(api.scanStockTakePiece)
      .mockResolvedValueOnce(makeScanResult({ barcode: 'P002243', pieceId: 'piece-2243', classification: 'out_of_scope',
        reason: 'ON_TRANSFER_INBOUND', transfer: INBOUND }))
      .mockResolvedValueOnce(makeScanResult({ barcode: 'P002243', pieceId: 'piece-2243', classification: 'match',
        alreadyScanned: true }))
      .mockResolvedValueOnce(makeScanResult({ barcode: 'P002243', pieceId: 'piece-2243', classification: 'match',
        alreadyScanned: true }))
    renderScan()

    await scanCode('P002243')
    await waitFor(() => expect(screen.getByTestId('tally-outOfScope')).toHaveTextContent('1'))
    expect(screen.getByTestId('counted-display')).toHaveTextContent('0')

    await scanCode('P002243')
    await waitFor(() => expect(screen.getByTestId('tally-matched')).toHaveTextContent('1'))
    expect(screen.getByTestId('tally-outOfScope')).toHaveTextContent('0')
    expect(screen.getByTestId('counted-display')).toHaveTextContent('1')
    expect(screen.getByTestId('last-scan-feedback')).toHaveTextContent('Match')
    expect(screen.getAllByTitle('Unscan')).toHaveLength(1)   // one line for the piece

    await scanCode('P002243')                                  // the same answer again: nothing moves
    await waitFor(() => expect(api.scanStockTakePiece).toHaveBeenCalledTimes(3))
    expect(screen.getByTestId('tally-matched')).toHaveTextContent('1')
    expect(screen.getByTestId('counted-display')).toHaveTextContent('1')

    vi.mocked(api.unscanStockTakePiece).mockResolvedValue(undefined)
    await userEvent.click(screen.getByTitle('Unscan'))        // unscan takes it out of the bucket it is in NOW
    await waitFor(() => expect(screen.getByTestId('tally-matched')).toHaveTextContent('0'))
    expect(screen.getByTestId('tally-outOfScope')).toHaveTextContent('0')
    expect(screen.getByTestId('counted-display')).toHaveTextContent('0')
  })

  test('oos5 — the scan screen shows the open-transfers banner with links (information only)', async () => {
    vi.mocked(api.getStockTakeSession).mockResolvedValue({ ...makeSessionDetail(), openTransfers: [
      { id: INBOUND!.id, mode: 'relocate_return', status: 'preparing', direction: 'inbound',
        from: 'Lokaminia', to: 'Main Warehouse', pieceCount: 30 },
    ] })
    renderScan()
    const banner = await screen.findByTestId('stocktake-open-transfers')
    expect(banner).toHaveTextContent('Coming from Lokaminia — not received yet · Pieces: 30')
    expect(banner.querySelector('a')).toHaveAttribute('href', `/transfers/${INBOUND!.id}`)
    expect(await screen.findByPlaceholderText('Scan barcode…')).toBeInTheDocument()
  })

  test('oos6 — the recent-scans line carries the reason too (it is the label describe() sends to the phone)', async () => {
    // describe() for a not-counted scan is the label itself; the label is what the line shows.
    vi.mocked(api.scanStockTakePiece).mockResolvedValue(makeScanResult({
      barcode: 'P002238', pieceId: 'piece-2238', classification: 'out_of_scope', reason: 'OTHER_LOCATION',
      locationName: 'Lokaminia',
    }))
    renderScan()
    await scanCode('P002238')
    await waitFor(() => expect(screen.getByTestId('last-scan-feedback')).toHaveTextContent('Recorded at Lokaminia, not here.'))
    const recent = screen.getAllByTitle('Unscan')[0].parentElement!
    expect(recent).toHaveTextContent('Recorded at Lokaminia, not here.')
  })
})
