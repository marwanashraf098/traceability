import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import { Routes, Route } from 'react-router-dom'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, waitFor } from './renderWithProviders'
import * as api from '../api'
import TransferScanOut from '../pages/TransferScanOut'
import TransferReconcile from '../pages/TransferReconcile'
import LookupPage from '../pages/Lookup'
import i18n from '../i18n'
import en from '../locales/en.json'
import ar from '../locales/ar.json'

// Damaged pieces on transfers (F1, 2026-12-01):
//   td1 scan-out: a piece that left damaged gets a "Damaged" badge on its line; a good piece doesn't
//   td2 reconcile: a line sent damaged is marked, the toggle reads Good / Damaged (no "Condemned"), a line whose
//       outstanding pieces all left damaged offers Lost only (no Sold, no Condemned), a scan back reads Back good /
//       Still damaged
//   td3 reconcile with nothing sent damaged: unchanged (Condemned, every input, no hint)
//   td4 Lookup: "Out on transfer · sent damaged" only when the server says sentDamaged
//   td5 RTL: scan-out and reconcile render under dir=rtl; every new string has an Arabic twin

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return {
    ...actual,
    getTransfer: vi.fn(),
    scanOutTransferPiece: vi.fn(),
    scanBackTransferPiece: vi.fn(),
    classifyTransferShortfall: vi.fn(),
    closeTransferSession: vi.fn(),
    lookup: vi.fn(),
    getRoleFromToken: vi.fn(() => 'owner'),
  }
})

const TR = 'tr-1'

function transfer(status: string, lineOver: Partial<api.TransferLine> = {}, outstanding = 2): api.TransferDetail {
  return {
    id: TR, transfer_type: 'repair', transfer_mode: 'round_trip', status, note: null, expected_return_at: null,
    created_by: 'u1', created_at: new Date().toISOString(), closed_by: null, closed_at: null,
    destination_location_id: 'dest-1', destination_location_name: 'Factory',
    lines: [{
      id: 'line-1', variant_id: 'v1', sku: 'SKU1', variant_title: 'M', product_title: 'Tee',
      qty_out: 2, qty_returned_good: 0, qty_condemned: 0, qty_sold: 0, qty_lost: 0, ...lineOver,
    }],
    outstandingCount: outstanding,
  } as api.TransferDetail
}

function renderAt(path: string, pattern: string, page: React.ReactNode) {
  return renderWithProviders(
    <Routes><Route path={pattern} element={page} /></Routes>,
    { initialEntries: [path] },
  )
}

async function scan(placeholder: string, code: string) {
  const input = await screen.findByPlaceholderText(placeholder)
  await userEvent.type(input, code)
  await userEvent.keyboard('{Enter}')
}

describe('Damaged pieces on transfers — F1', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.getRoleFromToken).mockReturnValue('owner')
  })
  afterEach(async () => { await i18n.changeLanguage('en') })

  test('td1 — scan-out: the damaged piece line shows a Damaged badge, the good one does not', async () => {
    vi.mocked(api.getTransfer).mockResolvedValue(transfer('preparing', { qty_out: 0 }, 0))
    vi.mocked(api.scanOutTransferPiece)
      .mockResolvedValueOnce({ success: true, code: 'SCANNED', message_en: null, message_ar: null, pieceId: 'p1',
        barcode: 'DMG-1', variantId: 'v1', lineId: 'line-1', qtyOut: 1, sentDamaged: true })
      .mockResolvedValueOnce({ success: true, code: 'SCANNED', message_en: null, message_ar: null, pieceId: 'p2',
        barcode: 'GOOD-1', variantId: 'v1', lineId: 'line-1', qtyOut: 2 })
    renderAt(`/transfers/${TR}/scan-out`, '/transfers/:id/scan-out', <TransferScanOut />)

    await scan('Scan piece barcode…', 'DMG-1')
    await waitFor(() => expect(screen.getAllByTestId('scan-damaged-badge')).toHaveLength(1))
    expect(screen.getByTestId('scan-damaged-badge')).toHaveTextContent('Damaged')
    await scan('Scan piece barcode…', 'GOOD-1')
    await waitFor(() => expect(api.scanOutTransferPiece).toHaveBeenCalledTimes(2))
    expect((await screen.findAllByText('GOOD-1')).length).toBeGreaterThan(0)
    expect(screen.getAllByTestId('scan-damaged-badge')).toHaveLength(1)
  })

  test('td2 — reconcile: sent-damaged line marked, Lost only, Back good / Still damaged', async () => {
    vi.mocked(api.getTransfer).mockResolvedValue(transfer('reconciling',
      { qty_sent_damaged: 2, outstanding_sent_damaged: 2, qty_still_damaged: 0 }))
    vi.mocked(api.scanBackTransferPiece)
      .mockResolvedValueOnce({ success: true, code: 'SCANNED', message_en: null, message_ar: null, pieceId: 'p1',
        barcode: 'DMG-1', variantId: 'v1', outcome: 'returned_damaged', sentDamaged: true })
      .mockResolvedValueOnce({ success: true, code: 'SCANNED', message_en: null, message_ar: null, pieceId: 'p2',
        barcode: 'DMG-2', variantId: 'v1', outcome: 'returned_good', sentDamaged: true })
    renderAt(`/transfers/${TR}/reconcile`, '/transfers/:id/reconcile', <TransferReconcile />)

    expect(await screen.findByTestId('sent-damaged-line-1')).toHaveTextContent('2 sent damaged')
    expect(screen.getByTestId('sent-damaged-hint')).toBeInTheDocument()
    expect(screen.getByTestId('condition-condemned-btn')).toHaveTextContent('Damaged')
    expect(screen.queryByText('Condemned')).not.toBeInTheDocument()
    expect(screen.getByTestId('shortfall-lost-line-1')).toBeInTheDocument()
    expect(screen.queryByTestId('shortfall-sold-line-1')).not.toBeInTheDocument()
    expect(screen.queryByTestId('shortfall-condemnedNotReturned-line-1')).not.toBeInTheDocument()
    expect(screen.getByTestId('lost-only-sold-line-1')).toHaveTextContent('Sent damaged — Lost only')

    await userEvent.click(screen.getByTestId('condition-condemned-btn'))
    await scan('Scan returned piece…', 'DMG-1')
    expect(await screen.findByTestId('last-scan-feedback')).toHaveTextContent('Still damaged')
    await userEvent.click(screen.getByTestId('condition-good-btn'))
    await scan('Scan returned piece…', 'DMG-2')
    await waitFor(() => expect(screen.getByTestId('last-scan-feedback')).toHaveTextContent('Back good'))
  })

  test('td3 — reconcile with nothing sent damaged: unchanged', async () => {
    vi.mocked(api.getTransfer).mockResolvedValue(transfer('reconciling'))
    renderAt(`/transfers/${TR}/reconcile`, '/transfers/:id/reconcile', <TransferReconcile />)

    expect(await screen.findByTestId('condition-condemned-btn')).toHaveTextContent('Condemned')
    expect(screen.queryByTestId('sent-damaged-hint')).not.toBeInTheDocument()
    expect(screen.queryByTestId('sent-damaged-line-1')).not.toBeInTheDocument()
    for (const f of ['sold', 'lost', 'condemnedNotReturned']) {
      expect(screen.getByTestId(`shortfall-${f}-line-1`)).toBeInTheDocument()
    }
  })

  test('td4 — Lookup: "Out on Transfer · sent damaged" only when sentDamaged', async () => {
    const base: api.PieceLookupResult = {
      type: 'piece', id: 'p1', barcode: 'PC-1', status: 'out_on_transfer', receivedAt: new Date().toISOString(),
      variant: { id: 'v1', productTitle: 'Tee', title: 'M', sku: 'SKU1' }, currentLocation: { id: 'l', name: 'Factory' },
      currentOrder: null, currentShipment: null, receivingSession: null, timeline: [],
    } as unknown as api.PieceLookupResult
    vi.mocked(api.lookup).mockResolvedValueOnce({ ...base, sentDamaged: true } as api.PieceLookupResult)
    const { unmount } = renderWithProviders(<LookupPage />)
    await userEvent.type(screen.getByRole('textbox'), 'PC-1')
    await userEvent.keyboard('{Enter}')
    expect(await screen.findByTestId('piece-sent-damaged')).toHaveTextContent('sent damaged')
    unmount()

    vi.mocked(api.lookup).mockResolvedValueOnce(base)
    renderWithProviders(<LookupPage />)
    await userEvent.type(screen.getByRole('textbox'), 'PC-1')
    await userEvent.keyboard('{Enter}')
    await screen.findByText('Tee')
    expect(screen.queryByTestId('piece-sent-damaged')).not.toBeInTheDocument()
  })

  test('td5 — RTL render of scan-out and reconcile; every new string has an Arabic twin', async () => {
    await i18n.changeLanguage('ar')
    vi.mocked(api.getTransfer).mockResolvedValue(transfer('reconciling',
      { qty_sent_damaged: 1, outstanding_sent_damaged: 1 }, 1))
    const r = renderAt(`/transfers/${TR}/reconcile`, '/transfers/:id/reconcile', <TransferReconcile />)
    expect(await screen.findByTestId('sent-damaged-line-1')).toBeInTheDocument()
    expect(document.documentElement.dir).toBe('rtl')
    r.unmount()
    vi.mocked(api.getTransfer).mockResolvedValue(transfer('preparing', { qty_out: 0 }, 0))
    renderAt(`/transfers/${TR}/scan-out`, '/transfers/:id/scan-out', <TransferScanOut />)
    expect(await screen.findByRole('textbox')).toBeInTheDocument()
    expect(document.documentElement.dir).toBe('rtl')

    const enR = en.transfers.reconcile as Record<string, unknown>, arR = ar.transfers.reconcile as Record<string, unknown>
    for (const k of ['backGood', 'stillDamaged', 'damaged', 'sentDamagedBadge', 'sentDamagedHint', 'sentDamagedLostOnly']) {
      expect(typeof enR[k]).toBe('string')
      expect(typeof arR[k]).toBe('string')
      expect(arR[k]).not.toEqual(enR[k])
    }
    expect(ar.transfers.scanOut.damagedBadge).toBe('تالفة')
    expect(ar.lookup.sentDamaged).toBe('أُرسلت تالفة')
    expect((ar.lookup.phrase as Record<string, string>).transfer_returned_damaged).toBeTruthy()
  })
})
