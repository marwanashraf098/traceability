import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import * as api from '../api'
import KeepPanel from '../pages/settings/KeepPanel'

// Location archive guard fix, 2026-12-12 — a location not kept also shows how many pieces are physically there
// (piecesHere, LocationOccupancy — the rule the Archive guard uses). Present only when > 0; hidden while ticked.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return {
    ...actual,
    getKeepView: vi.fn(),
    getKeepPieces: vi.fn(),
    saveKeepChoice: vi.fn(),
    lookup: vi.fn(),
    getInventoryBreakdown: vi.fn(),
    getStatusTotals: vi.fn(),
    getRoleFromToken: vi.fn(() => 'owner' as const),
  }
})

function view(over: Partial<api.KeepView> = {}): api.KeepView {
  return {
    boundary: { trigger: 'cancel', key: 'cancel:1766793600', at: '2026-12-27T08:00:00Z', planCode: 'free' },
    applies: true,
    chosen: false,
    limits: { pieces: 150, users: 1, locations: 1 },
    users: [
      { id: 'u-owner', name: 'Mona Owner', role: 'owner', keep: true, locked: true },
      { id: 'u-mgr', name: 'Sam Manager', role: 'manager', keep: false },
    ],
    locations: [
      { id: 'l-main', name: 'Main Warehouse', pieces: 160, keep: true, main: true, locked: true },
    ],
    pieces: {
      counted: 163, notHoldable: 3, lostDestroyed: 3,
      variants: [
        { variantId: 'vx', productTitle: 'Linen Shirt', variantTitle: 'White / M', sku: 'X', inStock: 100, minKeep: 0, keep: 100 },
        { variantId: 'vy', productTitle: 'Silk Scarf', variantTitle: 'Default Title', sku: 'Y', inStock: 60, minKeep: 2, keep: 47 },
      ],
    },
    ...over,
  }
}

const appFetch = vi.fn()

/** Free plan gate (2026-12-10): the pieces section is the shared 3-method picker (KeepPiecesPicker). */
function pickerView(): api.KeepPiecesView {
  return {
    target: { planCode: 'free', pieceLimit: 150, at: '2026-12-27T08:00:00Z', onFree: false },
    location: { id: 'l-main', name: 'Main Warehouse' }, method: 'variants', limit: 150, alwaysKept: 3,
    alwaysKeptBreakdown: { reserved: 0, packed: 0, damaged: 0, lost: 3, other: 0 },
    room: 147, sellable: 160, kept: 147, aside: 13, asideElsewhere: 0, roomLeft: 0, stillToPutAside: 0, fits: true,
    keepScans: 0, asideScans: 0,
    variants: [
      { variantId: 'vx', productTitle: 'Linen Shirt', variantTitle: 'White / M', sku: 'X', inStock: 100, kept: 100,
        aside: 0, keepScanned: 0, asideScanned: 0, ticked: true, tooBig: false },
      { variantId: 'vy', productTitle: 'Silk Scarf', variantTitle: 'Default Title', sku: 'Y', inStock: 60, kept: 47,
        aside: 13, keepScanned: 0, asideScanned: 0, ticked: false, tooBig: true },
    ],
  }
}


describe('KeepPanel pieces at a location', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.getKeepPieces).mockResolvedValue(pickerView())
    stubFetchWithShellDefaults(appFetch)
  })
  afterEach(() => vi.unstubAllGlobals())

  test('ph1 unticked shows the pieces still there; ticked hides it; absent key shows nothing', async () => {
    vi.mocked(api.getKeepView).mockResolvedValue(view({
      boundary: { trigger: 'scheduled_change', key: 'scheduled_change:1766793600', at: '2026-12-27T08:00:00Z', planCode: 'plus' },
      locations: [
        { id: 'l-main', name: 'Main Warehouse', pieces: 160, keep: true, main: true, locked: true },
        { id: 'l-k', name: 'Lokaminia', pieces: 0, keep: true, piecesHere: 8 },
        { id: 'l-e', name: 'Empty shop', pieces: 0, keep: true },
      ],
    }))
    renderWithProviders(<KeepPanel />)
    const box = await screen.findByRole('checkbox', { name: /Lokaminia/ })
    expect(screen.queryByTestId('billing-keep-pieces-here-l-k')).toBeNull()
    await userEvent.click(box)
    expect(screen.getByTestId('billing-keep-pieces-here-l-k')).toHaveTextContent('8 pieces are still at this location')
    await userEvent.click(screen.getByRole('checkbox', { name: /Empty shop/ }))
    expect(screen.queryByTestId('billing-keep-pieces-here-l-e')).toBeNull()
    await userEvent.click(box)
    expect(screen.queryByTestId('billing-keep-pieces-here-l-k')).toBeNull()
  })
})
