import { test, expect, describe, vi, beforeEach } from 'vitest'
import { Routes, Route } from 'react-router-dom'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import * as api from '../api'
import Transfers from '../pages/Transfers'
import TransferDetail from '../pages/TransferDetail'
import TransferScanOut from '../pages/TransferScanOut'
import LookupPage from '../pages/Lookup'
import VariantDrawer from '../pages/inventory/VariantDrawer'
import en from '../locales/en.json'
import ar from '../locales/ar.json'

// Damaged pieces on one-way moves (B3, 2026-12-01):
//   ow1 one-way move: a damaged piece scans in with the Damaged badge
//   ow2 bring-back: the scan goes through returnScanOut and a damaged piece gets the badge
//   ow3 one-way detail: "N moved as damaged" (only when a piece left damaged)
//   ow4 bring-back picker: a damaged piece is badged, a transferred_out one isn't
//   ow5 Lookup: "Damaged · <location>" only when damagedAway
//   ow6 stock by location (variant drawer): "N damaged" under On hand, only where there is one
//   ow7 every new string has an Arabic twin

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return {
    ...actual,
    getTransfer: vi.fn(),
    scanOutTransferPiece: vi.fn(),
    returnScanOutTransferPiece: vi.fn(),
    listOpenTransfers: vi.fn(),
    listTransferDestinations: vi.fn(),
    listLocations: vi.fn(),
    listReturnablePieces: vi.fn(),
    lookup: vi.fn(),
    getInventoryVariantBreakdown: vi.fn(),
    getRoleFromToken: vi.fn(() => 'owner'),
  }
})

const TID = 'tr-1'

function detail(mode: api.TransferMode, status: string, lines: Partial<api.TransferLine>[]): api.TransferDetail {
  return {
    id: TID, transfer_type: 'repair', transfer_mode: mode, status, note: null, expected_return_at: null,
    created_by: 'u1', created_at: new Date().toISOString(), closed_by: null, closed_at: null, sent_at: null, sent_by: null,
    cancelled_at: null, cancelled_by: null, reconcile_started_at: null, reconcile_started_by: null,
    destination_location_id: 'away', destination_location_name: 'Showroom',
    source_location_id: mode === 'relocate_return' ? 'away' : null,
    source_location_name: mode === 'relocate_return' ? 'Showroom' : null,
    lines: lines.map((l, i) => ({ id: `line-${i}`, variant_id: `v${i}`, sku: `SKU${i}`, variant_title: 'M', product_title: 'Tee',
      qty_out: 1, qty_returned_good: 0, qty_condemned: 0, qty_sold: 0, qty_lost: 0, ...l })),
    outstandingCount: 0, piecesEverCount: lines.length,
  } as api.TransferDetail
}

function renderAt(path: string) {
  return renderWithProviders(
    <Routes>
      <Route path="/transfers" element={<Transfers />} />
      <Route path="/transfers/:id" element={<TransferDetail />} />
      <Route path="/transfers/:id/scan-out" element={<TransferScanOut />} />
    </Routes>,
    { initialEntries: [path] },
  )
}

async function scan(code: string) {
  const input = await screen.findByPlaceholderText('Scan piece barcode…')
  await userEvent.type(input, code)
  await userEvent.keyboard('{Enter}')
}

const scanned = (over: Partial<api.TransferScanResult> = {}) => ({ success: true, code: 'SCANNED', message_en: null,
  message_ar: null, pieceId: 'p1', barcode: 'DMG-1', variantId: 'v0', lineId: 'line-0', qtyOut: 1, ...over }) as api.TransferScanResult

describe('Damaged pieces on one-way moves — B3', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.getRoleFromToken).mockReturnValue('owner')
    vi.mocked(api.listTransferDestinations).mockResolvedValue([])
    vi.mocked(api.listLocations).mockResolvedValue([])
  })

  test('ow1 — one-way move: the damaged piece line shows the Damaged badge', async () => {
    vi.mocked(api.getTransfer).mockResolvedValue(detail('relocate_out', 'preparing', [{ qty_out: 0 }]))
    vi.mocked(api.scanOutTransferPiece).mockResolvedValueOnce(scanned({ sentDamaged: true }))
    renderAt(`/transfers/${TID}/scan-out`)
    await scan('DMG-1')
    expect(await screen.findByTestId('scan-damaged-badge')).toHaveTextContent('Damaged')
    expect(api.scanOutTransferPiece).toHaveBeenCalledTimes(1)
  })

  test('ow2 — bring-back: returnScanOut, the damaged piece is badged', async () => {
    vi.mocked(api.getTransfer).mockResolvedValue(detail('relocate_return', 'preparing', [{ qty_out: 0 }]))
    vi.mocked(api.returnScanOutTransferPiece).mockResolvedValueOnce(scanned({ sentDamaged: true }))
    renderAt(`/transfers/${TID}/scan-out`)
    await scan('DMG-1')
    expect(await screen.findByTestId('scan-damaged-badge')).toBeInTheDocument()
    expect(api.returnScanOutTransferPiece).toHaveBeenCalledTimes(1)
    expect(api.scanOutTransferPiece).not.toHaveBeenCalled()
  })

  test('ow3 — one-way detail: "N moved as damaged" only when a piece left damaged', async () => {
    vi.mocked(api.getTransfer).mockResolvedValue(detail('relocate_out', 'closed',
      [{ qty_out: 3, qty_sent_damaged: 2 }, { qty_out: 1, qty_sent_damaged: 0 }]))
    const r = renderAt(`/transfers/${TID}`)
    expect(await screen.findByTestId('relocate-moved-damaged')).toHaveTextContent('2 moved as damaged')
    r.unmount()

    vi.mocked(api.getTransfer).mockResolvedValue(detail('relocate_out', 'closed', [{ qty_out: 3 }]))
    renderAt(`/transfers/${TID}`)
    await screen.findByTestId('relocate-lines-card')
    expect(screen.queryByTestId('relocate-moved-damaged')).not.toBeInTheDocument()
  })

  test('ow4 — bring-back picker: the damaged piece is badged', async () => {
    vi.mocked(api.listTransferDestinations).mockResolvedValue([{ id: 'w2', name: 'Warehouse 2', is_fulfillment: false }])
    vi.mocked(api.listLocations).mockResolvedValue([{ id: 'main', name: 'Main Warehouse', is_fulfillment: true } as api.LocationRow])
    vi.mocked(api.listOpenTransfers).mockImplementation(async (view) => view === 'all'
      ? [{ id: 't', transfer_type: 'showroom', transfer_mode: 'relocate_out', status: 'closed', note: null, expected_return_at: null,
           created_by: 'u1', created_at: new Date().toISOString(), destination_location_id: 'w2',
           destination_location_name: 'Warehouse 2', outstanding_count: 0 } as api.TransferSummary]
      : [])
    vi.mocked(api.listReturnablePieces).mockResolvedValue([
      { id: 'p1', barcode: 'PC-1', short_code: 'P000001', variant_id: 'v1', sku: 'SKU1', variant_title: 'Red', product_title: 'Scarf' },
      { id: 'p2', barcode: 'PC-2', short_code: 'P000002', variant_id: 'v2', sku: null, variant_title: 'Blue', product_title: 'Scarf',
        damaged: true },
    ])
    const user = userEvent.setup()
    renderAt('/transfers')
    const newBtn = (await screen.findAllByRole('button', { name: '+ New transfer' }))[0]
    await waitFor(() => expect(newBtn).not.toBeDisabled())
    await user.click(newBtn)
    await user.click(await screen.findByTestId('chooser-option-return'))
    await user.click(await screen.findByText('Select source location…'))
    await user.click(await screen.findByText('Warehouse 2'))
    const list = await screen.findByTestId('returnable-pieces')
    expect(within(list).getByTestId('returnable-damaged-p2')).toHaveTextContent('Damaged')
    expect(within(list).queryByTestId('returnable-damaged-p1')).not.toBeInTheDocument()
  })

  test('ow5 — Lookup: "Damaged · Showroom" only when damagedAway', async () => {
    const base = {
      type: 'piece', id: 'p1', barcode: 'PC-1', status: 'damaged', receivedAt: new Date().toISOString(),
      variant: { id: 'v1', productTitle: 'Tee', title: 'M', sku: 'SKU1' }, currentLocation: { id: 'away', name: 'Showroom' },
      currentOrder: null, currentShipment: null, receivingSession: null, timeline: [],
    } as unknown as api.PieceLookupResult
    vi.mocked(api.lookup).mockResolvedValueOnce({ ...base, damagedAway: true } as api.PieceLookupResult)
    const { unmount } = renderWithProviders(<LookupPage />)
    await userEvent.type(screen.getByRole('textbox'), 'PC-1')
    await userEvent.keyboard('{Enter}')
    expect(await screen.findByTestId('piece-damaged-away')).toHaveTextContent('· Showroom')
    unmount()

    vi.mocked(api.lookup).mockResolvedValueOnce(base)
    renderWithProviders(<LookupPage />)
    await userEvent.type(screen.getByRole('textbox'), 'PC-1')
    await userEvent.keyboard('{Enter}')
    await screen.findByText('Tee')
    expect(screen.queryByTestId('piece-damaged-away')).not.toBeInTheDocument()
  })

  test('ow6 — variant drawer: "N damaged" under On hand where there is one', async () => {
    vi.mocked(api.getInventoryVariantBreakdown).mockResolvedValue({
      variantId: 'v1', onHand: 3, committed: 0, available: 3, recentMovements: [],
      locations: [
        { locationId: 'main', locationName: 'Main Warehouse', available: 3, onHand: 3 },
        { locationId: 'away', locationName: 'Showroom', available: null, onHand: 1, damaged: 2 },
      ],
    } as api.InventoryVariantBreakdown)
    renderWithProviders(<VariantDrawer variant={{ id: 'v1', title: 'M', sku: 'SKU1', imageUrl: null }} onClose={() => {}} />)
    expect(await screen.findByTestId('loc-damaged-away')).toHaveTextContent('2 damaged')
    expect(screen.queryByTestId('loc-damaged-main')).not.toBeInTheDocument()
  })

  test('ow7 — every new string has an Arabic twin', () => {
    expect(en.transfers.detail.movedDamaged).toBe('{{count}} moved as damaged')
    expect(ar.transfers.detail.movedDamaged).toBe('{{count}} نُقلت تالفة')
    expect(en.inventory.drawer.damagedHere).toBe('{{count}} damaged')
    expect(ar.inventory.drawer.damagedHere).toBe('{{count}} تالفة')
    expect((en.lookup.phrase as Record<string, string>).moved_damaged).toBeTruthy()
    expect((ar.lookup.phrase as Record<string, string>).moved_damaged).not.toEqual(
      (en.lookup.phrase as Record<string, string>).moved_damaged)
  })
})
