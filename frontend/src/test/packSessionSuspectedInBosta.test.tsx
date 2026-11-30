import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import PackSessionScreen from '../pages/fulfill/PackSessionScreen'
import type { PackOrderCard, PackSessionView } from '../api'

// S1 (ClickUp 123ru7v34j5): Bosta answered "Delivery not found" for the open waybill while the packer was on it
// (suspected, not yet confirmed). The next piece scan answers WAYBILL_SUSPECTED_IN_BOSTA — the server already set the
// order aside — so the screen drops the order card and says why, exactly like a confirmed deletion.

function json(data: unknown) {
  return Promise.resolve({
    ok: true, status: 200, statusText: '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
  })
}

const ORDER: PackOrderCard = {
  id: 'ord-1', number: '#19346', customer_name: 'Salma', payment_method: 'cod', cod_amount: '650.00',
  tracking_number: '6055238533', area: 'Nasr City, Cairo', courierType: 'delivery', batchNo: 4, batchPrintedAt: null,
  items: [{ id: 'li-1', variant_id: 'v-1', sku: 'AB-BLK-M', variant_title: 'Black / M', product_title: 'Abaya',
    imageUrl: null, quantity: 2, allocated: 1,
    allocatedPieces: [{ piece_id: 'pc-1', barcode: 'PC-1', allocation_status: 'active', piece_status: 'reserved' }] }],
}

const VIEW: PackSessionView = {
  id: 'sess-1', mode: 'waybill_scan', status: 'open', startedAt: '2026-11-24T19:40:00Z', workerName: 'Mona',
  counters: { packed: 3, setAside: 0, rejected: 0, left: 5 }, recent: [], openOrder: ORDER,
}

beforeEach(() => {
  vi.stubGlobal('localStorage', { getItem: vi.fn().mockReturnValue(null), setItem: vi.fn(), removeItem: vi.fn() })
  stubFetchWithShellDefaults(vi.fn((url: string) => {
    if (url.endsWith('/sess-1/orders/ord-1/scan')) {
      return json({ status: 'rejected', order: null, packed: null, failCode: null, failMessage: null,
        scan: { success: false, code: 'WAYBILL_SUSPECTED_IN_BOSTA',
          message: 'Bosta may have deleted this waybill — put it to one side and give it to a manager.',
          messageAr: 'قد تكون Bosta حذفت هذه البوليصة — ضعها جانباً وسلّمها للمدير.' } })
    }
    if (url.endsWith('/pack-sessions/sess-1')) return json({ ...VIEW, openOrder: null, counters: { ...VIEW.counters, setAside: 1 } })
    if (url.endsWith('/me')) return json({ name: 'Mona', email: null, role: 'worker' })
    return json({})
  }))
})
afterEach(() => { vi.unstubAllGlobals() })

describe('pack session — Bosta may have deleted the open waybill (suspected)', () => {
  test('the order card goes away and the screen says the order was set aside, and why', async () => {
    const user = userEvent.setup()
    renderWithProviders(<PackSessionScreen initial={VIEW} onEnded={() => {}} />)
    expect(await screen.findByText('#19346')).toBeTruthy()

    await user.type(screen.getByRole('textbox'), 'P004471{Enter}')

    const card = await screen.findByTestId('session-rejected')
    expect(within(card).getByTestId('rejected-title')).toHaveTextContent('Waybill may be deleted in Bosta')
    expect(within(card).getByTestId('rejected-suspected-in-bosta')).toHaveTextContent(
      'Order #19346 was set aside. Bosta may have deleted this waybill — put it to one side and give it to a manager.')
    expect(within(card).queryByTestId('rejected-deleted-in-bosta')).not.toBeInTheDocument()
    expect(screen.queryByText('Abaya')).not.toBeInTheDocument()
  })
})
