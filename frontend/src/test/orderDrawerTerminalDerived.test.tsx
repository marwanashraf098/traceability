import { test, expect, afterEach, vi } from 'vitest'
import i18next from 'i18next'
import { initReactI18next, I18nextProvider } from 'react-i18next'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router-dom'
import en from '../locales/en.json'
import ar from '../locales/ar.json'
import OrderDrawer from '../components/OrderDrawer'
import type { OrderDetail } from '../api'

// Order status follows the waybill (ClickUp 123ru7v3w2k, 2026-12-06): the drawer's Hold / Cancel row hides on a
// terminal DERIVED status (OrderStatusDeriver's key), never on the stored order.status — on prod most courier orders
// keep 'awaiting_pickup' (or 'new', when packed outside Traced) after Bosta delivered / returned them. Revert-checked:
// reading order.status again fails d1, d2 and d4.

afterEach(() => vi.unstubAllGlobals())

function jsonOk(data: unknown) {
  return Promise.resolve({
    ok: true,
    status: 200,
    headers: { get: (k: string) => (k === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
  })
}

function makeOrder(stored: string, derivedKey: string, overrides: Partial<OrderDetail> = {}): OrderDetail {
  return {
    id: 'order-1', number: '#2212094474', customerName: 'Habiba Ali', customerPhone: '01211000010',
    address: null, paymentMethod: 'cod', codAmount: 990, status: stored, onHold: false,
    holdReason: null, placedAt: '2026-11-20T10:42:00Z', createdAt: '2026-11-20T10:42:00Z',
    items: [{ id: 'item-1', productTitle: 'Bikini Pink', variantTitle: 'M', sku: 'SN-BIK-PNK-M', quantity: 1, imageUrl: null, allocatedPieces: [] }],
    shipments: [],
    bostaLinkStatus: 'linked', notTracedAt: null, isExchange: false, shopifyOrderUrl: null,
    derivedStatus: {
      primaryKey: derivedKey, tone: 'INFO', healthChips: [], historicalNote: null,
      conflictKey: null, notTraced: false, packedConfirmed: false,
      fulfillmentKey: 'status.fulfilled', fulfillmentTone: 'SUCCESS',
    },
    physicallyWithCourier: false,
    ...overrides,
  }
}

function stubFetch(initial: OrderDetail) {
  let order = initial
  const cancelCalls: string[] = []
  const fn = vi.fn((url: string, init?: RequestInit) => {
    if (url.includes('/cancel') && init?.method === 'POST') {
      cancelCalls.push(url)
      // What the server answers after a cancel: the deriver's cancelled branch. The stored status is left as it
      // was on purpose — the drawer must follow the derived key alone.
      order = { ...order, derivedStatus: { ...order.derivedStatus, primaryKey: 'status.cancelled', tone: 'NEUTRAL' } }
      return jsonOk({ status: 'cancelled', message: 'Order cancelled', remainingPacked: 0 })
    }
    if (url.includes('/notes')) return jsonOk([])
    if (url.includes('/timeline')) return jsonOk([])
    if (url.includes('/orders/')) return jsonOk(order)
    return jsonOk({})
  })
  return { fn, cancelCalls }
}

function renderDrawer(fetchImpl: ReturnType<typeof vi.fn>) {
  const testI18n = i18next.createInstance()
  testI18n.use(initReactI18next).init({
    lng: 'en', fallbackLng: 'en',
    resources: { en: { translation: en }, ar: { translation: ar } },
    interpolation: { escapeValue: false },
  })
  vi.stubGlobal('fetch', fetchImpl)
  return render(
    <MemoryRouter>
      <I18nextProvider i18n={testI18n}>
        <OrderDrawer orderId="order-1" onClose={() => {}} />
      </I18nextProvider>
    </MemoryRouter>
  )
}

test('d1: stored awaiting_pickup, delivered by Bosta — no Hold / Cancel', async () => {
  renderDrawer(stubFetch(makeOrder('awaiting_pickup', 'status.delivered')).fn)
  await screen.findByText('#2212094474')
  expect(screen.queryByRole('button', { name: 'Hold order' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Cancel order' })).not.toBeInTheDocument()
})

test('d2: stored new (packed outside Traced), returned to the merchant — no Hold / Cancel', async () => {
  renderDrawer(stubFetch(makeOrder('new', 'status.returned')).fn)
  await screen.findByText('#2212094474')
  expect(screen.queryByRole('button', { name: 'Hold order' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Cancel order' })).not.toBeInTheDocument()
})

test('d3: control — stored new, still in transit — Hold and Cancel shown', async () => {
  renderDrawer(stubFetch(makeOrder('new', 'status.in_transit')).fn)
  await screen.findByText('#2212094474')
  expect(screen.getByRole('button', { name: 'Hold order' })).toBeEnabled()
  expect(screen.getByRole('button', { name: 'Cancel order' })).toBeEnabled()
})

test('d4: Cancel with userEvent — the row hides once the refetched DERIVED status is cancelled', async () => {
  const { fn, cancelCalls } = stubFetch(makeOrder('new', 'status.ready_to_pack'))
  const user = userEvent.setup()
  renderDrawer(fn)

  await screen.findByText('#2212094474')
  await user.click(screen.getByRole('button', { name: 'Cancel order' }))
  const bodyText = await screen.findByText("Are you sure you want to cancel this order? This can't be undone.")
  const modal = bodyText.closest('.bg-surface') as HTMLElement
  await user.click(within(modal).getByRole('button', { name: 'Cancel order' }))

  await waitFor(() => expect(cancelCalls).toEqual(['/api/v1/fulfill/order-1/cancel']))
  await waitFor(() => expect(screen.queryByRole('button', { name: 'Cancel order' })).not.toBeInTheDocument())
  expect(screen.queryByRole('button', { name: 'Hold order' })).not.toBeInTheDocument()
})
