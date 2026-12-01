import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import { Routes, Route } from 'react-router-dom'
import { renderWithProviders, screen } from './renderWithProviders'
import * as api from '../api'
import TransferDetail from '../pages/TransferDetail'
import i18n from '../i18n'
import en from '../locales/en.json'
import ar from '../locales/ar.json'

// B2 follow-up (2026-12-01): a piece that left damaged and came back still damaged sits inside qty_condemned (the
// balance) but is NOT condemned at the vendor — the detail page's "Condemned" column leaves it out and shows it apart.
//   dd1 2 condemned of which 1 still damaged → "1" + "+ 1 still damaged"; outstanding unchanged
//   dd2 nothing sent damaged → unchanged (the plain count, no note)
//   dd3 the note and the renamed reconcile header have their Arabic twins

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return {
    ...actual,
    getTransfer: vi.fn(),
    listTransferDestinations: vi.fn(),
    listLocations: vi.fn(),
    getRoleFromToken: vi.fn(),
  }
})

const TID = 'transfer-1'

function detail(line: Partial<api.TransferLine>): api.TransferDetail {
  return {
    id: TID, transfer_type: 'repair', transfer_mode: 'round_trip', status: 'reconciling',
    note: null, expected_return_at: null, created_by: 'u1', created_at: new Date().toISOString(),
    closed_by: null, closed_at: null, sent_at: null, sent_by: null, cancelled_at: null,
    cancelled_by: null, reconcile_started_at: null, reconcile_started_by: null,
    destination_location_id: 'd1', destination_location_name: 'Factory',
    source_location_id: null, source_location_name: null,
    lines: [{ id: 'line-1', variant_id: 'v1', sku: 'SKU1', variant_title: 'M', product_title: 'Tee',
      qty_out: 4, qty_returned_good: 1, qty_condemned: 2, qty_sold: 0, qty_lost: 0, ...line }],
    outstandingCount: 1, piecesEverCount: 4,
  } as api.TransferDetail
}

function renderDetail() {
  return renderWithProviders(
    <Routes><Route path="/transfers/:id" element={<TransferDetail />} /></Routes>,
    { initialEntries: [`/transfers/${TID}`] },
  )
}

describe('Transfer detail — still damaged is not condemned', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.getRoleFromToken).mockReturnValue('owner')
    vi.mocked(api.listTransferDestinations).mockResolvedValue([])
    vi.mocked(api.listLocations).mockResolvedValue([])
  })
  afterEach(async () => { await i18n.changeLanguage('en') })

  test('dd1 — 2 counted, 1 still damaged: Condemned shows 1, the still-damaged piece apart', async () => {
    vi.mocked(api.getTransfer).mockResolvedValue(detail({ qty_sent_damaged: 1, qty_still_damaged: 1 }))
    renderDetail()
    const cell = await screen.findByTestId('detail-condemned-line-1')
    expect(cell.firstChild?.textContent).toBe('1')
    expect(screen.getByTestId('detail-still-damaged-line-1')).toHaveTextContent('+ 1 still damaged')
  })

  test('dd2 — nothing sent damaged: unchanged', async () => {
    vi.mocked(api.getTransfer).mockResolvedValue(detail({}))
    renderDetail()
    expect(await screen.findByTestId('detail-condemned-line-1')).toHaveTextContent(/^2$/)
    expect(screen.queryByTestId('detail-still-damaged-line-1')).not.toBeInTheDocument()
  })

  test('dd3 — the note has an Arabic twin', () => {
    expect(en.transfers.detail.stillDamagedCount).toBe('+ {{count}} still damaged')
    expect(ar.transfers.detail.stillDamagedCount).toBe('+ {{count}} لا تزال تالفة')
    expect(ar.transfers.reconcile.col.condemnedNotReturned).toBe('تالف / مفقود')
    expect(en.transfers.reconcile.col.condemnedNotReturned).toBe('Condemned / lost')
  })
})
