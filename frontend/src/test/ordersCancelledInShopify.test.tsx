import { test, expect, vi, beforeEach, afterEach } from 'vitest'
import { renderWithProviders, screen } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import Orders from '../pages/Orders'
import type { OrderSummary, OrderTabCounts } from '../api'

// 2026-11-28 — refused → returned → cancelled in Shopify: the row sits in the Cancelled tab while the status badge
// (OrderStatusDeriver, unchanged) still reads the leg; a "Cancelled in Shopify" chip beside it says why.

const json = (data: unknown) => Promise.resolve({
  ok: true, status: 200,
  headers: { get: (k: string) => (k === 'content-type' ? 'application/json' : null) },
  json: async () => structuredClone(data),
})

const derived = (over: Record<string, unknown> = {}) => ({
  primaryKey: 'status.returned', tone: 'WARNING', healthChips: [], historicalNote: null, conflictKey: null,
  notTraced: false, packedConfirmed: true, fulfillmentKey: 'status.fulfilled', fulfillmentTone: 'SUCCESS', ...over,
})
const row = (id: string, number: string, over: Partial<OrderSummary> = {}): OrderSummary => ({
  id, number, customerName: 'Mona Said', customerPhone: '0102', status: 'awaiting_pickup', onHold: false,
  codAmount: 540, placedAt: '2026-11-18T09:12:00Z', trackingNumber: '7183920451', deliveryState: 'returned',
  exceptionReason: null, bostaLinkStatus: 'linked', failedDeliveryAttempts: 0, isDelayed: null, slaBreached: null,
  notTracedAt: null, isExchange: false, derivedStatus: derived() as OrderSummary['derivedStatus'],
  shippingBadge: null, attentionReasons: [], ...over,
})

const COUNTS: OrderTabCounts = {
  all: 3, attention: 0, toShip: 0, inTransit: 0, delivered: 0, returned: 1, cancelled: 2,
  reasonCounts: { cant_ship: 0, no_courier_update: 0, delivery_failed: 0, cancelled_shipped: 0, return_to_handle: 0, other: 0 },
}

let rows: OrderSummary[]
function backend(url: string) {
  if (url.includes('/orders/summary')) return json({ total: 3, processing: 0, withCourier: 0, delivered: 0, returned: 1, needsAttention: 0 })
  if (url.includes('/orders/counts?')) return json(COUNTS)
  if (url.includes('/orders?')) return json({ items: rows, page: 0, size: 20, total: rows.length, counts: COUNTS })
  return json({})
}

beforeEach(() => {
  rows = [
    row('o1', '#46818', { shopifyCancelledAt: '2026-11-20T08:15:00Z' }),
    row('o2', '#46819'),                                        // returned, not cancelled in Shopify
  ]
  vi.stubGlobal('localStorage', { getItem: vi.fn().mockReturnValue(null), setItem: vi.fn(), removeItem: vi.fn() })
  stubFetchWithShellDefaults(vi.fn(backend))
})
afterEach(() => { vi.unstubAllGlobals() })

test('a row Shopify cancelled after it came back shows the chip beside its badge, with the cancel date', async () => {
  renderWithProviders(<Orders />, { initialEntries: ['/orders?tab=cancelled'] })
  await screen.findByText('#46818')
  const chip = screen.getByTestId('orders-cancelled-in-shopify-#46818')
  expect(chip).toHaveTextContent('Cancelled in Shopify')
  expect(chip.getAttribute('title')).toContain('Shopify cancelled this order on')
  expect(chip.getAttribute('title')).toContain(new Date('2026-11-20T08:15:00Z').toLocaleDateString())
  // The row without a Shopify cancel time has no chip.
  expect(screen.queryByTestId('orders-cancelled-in-shopify-#46819')).toBeNull()
})
