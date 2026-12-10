import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import * as api from '../api'
import KeepPanel from '../pages/settings/KeepPanel'
import LookupPage from '../pages/Lookup'
import BreakdownTab from '../pages/inventory/BreakdownTab'

// Kashier S7b — "Choose what to keep" (Settings › Billing), the Lookup "Held by plan" chip and the stock page's
// "held by plan" count. KeepPanel renders only while a boundary is coming up AND something is over the new limits;
// the owner is locked, the main warehouse is locked, the per-variant keep is clamped between minKeep and in stock, and
// Save sends exactly the boundary key the server showed.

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

describe('KeepPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.getKeepPieces).mockResolvedValue(pickerView())
    stubFetchWithShellDefaults(appFetch)
  })
  afterEach(() => vi.unstubAllGlobals())

  test('k1 renders nothing when billing is off (404 → null), no boundary, or nothing is over a limit', async () => {
    vi.mocked(api.getKeepView).mockResolvedValueOnce(null)
    const a = renderWithProviders(<KeepPanel />)
    await waitFor(() => expect(api.getKeepView).toHaveBeenCalled())
    expect(screen.queryByTestId('billing-keep')).toBeNull()
    a.unmount()

    vi.mocked(api.getKeepView).mockResolvedValueOnce({ boundary: null })
    const b = renderWithProviders(<KeepPanel />)
    await waitFor(() => expect(api.getKeepView).toHaveBeenCalledTimes(2))
    expect(screen.queryByTestId('billing-keep')).toBeNull()
    b.unmount()

    vi.mocked(api.getKeepView).mockResolvedValueOnce(view({
      limits: { pieces: 1000, users: 2, locations: 1 },
      pieces: { counted: 163, notHoldable: 3, lostDestroyed: 0, variants: [] },
    }))
    renderWithProviders(<KeepPanel />)
    await waitFor(() => expect(api.getKeepView).toHaveBeenCalledTimes(3))
    expect(screen.queryByTestId('billing-keep')).toBeNull()
  })

  test('k2 over limits: owner + main locked, lost/destroyed note, the 3-method picker, save sends the key', async () => {
    vi.mocked(api.getKeepView).mockResolvedValue(view())
    vi.mocked(api.saveKeepChoice).mockResolvedValue(view({ chosen: true }))
    const onSaved = vi.fn()
    renderWithProviders(<KeepPanel onSaved={onSaved} />)
    const panel = await screen.findByTestId('billing-keep')

    const users = within(panel).getByTestId('billing-keep-users')
    const owner = within(users).getByRole('checkbox', { name: /Mona Owner/ })
    expect(owner).toBeChecked()
    expect(owner).toBeDisabled()
    expect(within(users).getByRole('checkbox', { name: /Sam Manager/ })).not.toBeChecked()
    // one location, at its limit → its section isn't shown
    expect(within(panel).queryByTestId('billing-keep-locations')).toBeNull()

    expect(within(panel).getByTestId('billing-keep-lost-note')).toHaveTextContent('3 lost or destroyed pieces')
    const pieces = within(panel).getByTestId('billing-keep-pieces')
    // Free plan gate: the per-variant number boxes were replaced by the shared picker (whole variants / scan to keep /
    // scan to put aside), loaded from /billing/keep/pieces and saved per action.
    expect(await within(pieces).findByTestId('keep-pieces-picker')).toBeInTheDocument()
    expect(within(pieces).getByTestId('keep-variant-vx')).toBeInTheDocument()
    expect(within(pieces).queryByRole('spinbutton')).toBeNull()

    await userEvent.click(within(panel).getByRole('button', { name: 'Save my choice' }))
    await waitFor(() => expect(api.saveKeepChoice).toHaveBeenCalledTimes(1))
    expect(vi.mocked(api.saveKeepChoice).mock.calls[0][0]).toEqual({
      boundaryKey: 'cancel:1766793600', userIds: ['u-owner'], locationIds: ['l-main'], pieces: { vx: 100, vy: 47 },
    })
    expect(await screen.findByTestId('billing-keep-chosen')).toBeInTheDocument()
    expect(onSaved).toHaveBeenCalled()
  })

  test('k3 a refused save shows the server message (e.g. the boundary changed)', async () => {
    vi.mocked(api.getKeepView).mockResolvedValue(view())
    vi.mocked(api.saveKeepChoice).mockRejectedValue(
      new api.ServerMessageError(409, 'KEEP_BOUNDARY_CHANGED', 'Your plan change was updated — check your choice again.'))
    renderWithProviders(<KeepPanel />)
    await userEvent.click(await screen.findByRole('button', { name: 'Save my choice' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('Your plan change was updated')
  })
})

describe('Lookup — held by plan', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    stubFetchWithShellDefaults(appFetch)
  })
  afterEach(() => vi.unstubAllGlobals())

  test('l1 a plan_held piece shows the chip + the upgrade hint and no adjust actions', async () => {
    vi.mocked(api.lookup).mockResolvedValue({
      type: 'piece', id: '01JC8ZQ4M7T2V9X3K5N6P8R0SW', barcode: 'PC-1', shortCode: 'P000123', status: 'plan_held',
      canReprint: true, condition: 'good', receivedAt: '2026-10-01T09:00:00Z',
      variant: { id: 'v1', productTitle: 'Linen Shirt', title: 'White / M', sku: 'LIN-WHT-M' },
      currentLocation: { id: 'loc1', name: 'Main Warehouse' },
      currentOrder: null, currentShipment: null, receivingSession: null, timeline: [],
    } as api.PieceLookupResult)
    renderWithProviders(<LookupPage />)
    await userEvent.type(screen.getByRole('textbox'), 'P000123')
    await userEvent.keyboard('{Enter}')
    const chip = await screen.findByTestId('piece-plan-held')
    expect(chip).toHaveTextContent('Held by plan')
    expect(chip).toHaveTextContent('Held by your plan — upgrade to sell it')
    expect(screen.queryByRole('button', { name: /^Sold/ })).toBeNull()
  })
})

describe('Stock breakdown — held by plan', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    stubFetchWithShellDefaults(appFetch)
    vi.mocked(api.getStatusTotals).mockResolvedValue({ statusCounts: { available: 150 } })
  })
  afterEach(() => vi.unstubAllGlobals())

  test('b1 the count shows only when > 0', async () => {
    vi.mocked(api.getInventoryBreakdown).mockResolvedValueOnce(
      { inWarehouse: 150, onTheWayOut: 0, delivered: 0, comingBack: 0, problem: 0, heldByPlan: 10 })
    const a = renderWithProviders(<BreakdownTab />)
    expect(await screen.findByTestId('breakdown-held-by-plan')).toHaveTextContent('10')
    a.unmount()

    vi.mocked(api.getInventoryBreakdown).mockResolvedValueOnce(
      { inWarehouse: 150, onTheWayOut: 0, delivered: 0, comingBack: 0, problem: 0 })
    renderWithProviders(<BreakdownTab />)
    await waitFor(() => expect(api.getInventoryBreakdown).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(screen.queryAllByText(/150/).length).toBeGreaterThan(0))
    expect(screen.queryByTestId('breakdown-held-by-plan')).toBeNull()
  })
})
