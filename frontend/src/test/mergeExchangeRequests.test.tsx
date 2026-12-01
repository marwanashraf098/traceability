import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import ExchangesRefunds from '../pages/ExchangesRefunds'
import i18n from '../i18n'
import type { ApproveTogetherPreview, ReturnCase, ReturnRequestDetail } from '../api'

// Merge exchange requests (2026-12-01) — merchant app. Fakes match the backend contract:
//  list rows (GET /returns-exchanges) of a still-requested request may carry sameOrderRequests
//  {count, requestIds, references, canApproveTogether, blockedReason?} and sameOrderBooked (a reference);
//  GET /return-requests/{id}/approve-together → the preview; POST … {requestIds} → {requestId, reference, mergedReferences};
//  409 bodies {code, message_en, message_ar}; detail keys mergedInto / mergedFrom / replacementToCancel /
//  bostaWaybillToCancel; POST /return-requests/{id}/cancel-replacement → 204 or 409 REPLACEMENT_LEFT.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

const SAME = { count: 2, requestIds: ['rr-1', 'rr-2'], references: ['RR-AAAA11', 'RR-BBBB22'], canApproveTogether: true }

function kase(id: string, over: Partial<ReturnCase> = {}): ReturnCase {
  return {
    caseType: 'A', id, kind: 'exchange', reference: `RR-${id.toUpperCase()}`, source: 'returns_page',
    customerName: 'Mariam Saleh', orderNumber: '#3613', stage: 'to_do', nextStep: 'approve', tone: 'action',
    overdueDays: null, status: 'requested',
    reason: {
      bookingStatus: null, bookingError: null, itemsCount: 1, arrivedCount: 0, awaitingCount: 1, candidateCount: 0,
      candidateReferences: null, trackingNumber: null, refundTotal: '0.00', currency: 'EGP', closeReason: null,
      inspectionState: null,
    },
    alerts: [], itemsSummary: 'Linen Shirt White / M → White / L', itemsSummaryAr: 'Linen Shirt White / M → White / L',
    notScanned: false, updatedAt: new Date().toISOString(), legStatus: null,
    target: { requestId: id, exchangeId: null, shipmentId: null },
    ...over,
  }
}

const PREVIEW: ApproveTogetherPreview = {
  ...SAME, survivorReference: 'RR-AAAA11',
  requests: [
    { id: 'rr-1', reference: 'RR-AAAA11', type: 'exchange', items: 1, createdAt: '2026-11-28T10:00:00Z' },
    { id: 'rr-2', reference: 'RR-BBBB22', type: 'exchange', items: 1, createdAt: '2026-11-29T10:00:00Z' },
  ],
  amounts: { currency: 'EGP', fee: '50.00', priceDifference: '150.00', collect: '200.00', customerOwed: '0.00' },
}

function detailOf(over: Partial<ReturnRequestDetail> = {}): ReturnRequestDetail {
  return {
    id: 'rr-1', reference: 'RR-AAAA11', orderId: 'order-1', orderNumber: '#3613', customerName: 'Mariam Saleh',
    customerPhone: '01012345678', type: 'exchange', status: 'requested', email: null, note: null,
    createdAt: '2026-11-28T10:00:00Z', deliveredAt: '2026-11-20T10:00:00Z',
    pickupCity: 'Cairo', pickupZone: 'Nasr City',
    pickupCityId: null, pickupCityName: null, pickupDistrictId: null, pickupDistrictName: null, pickupDistrictNameAr: null,
    decidedAt: null, decidedBy: null, decidedByName: null, rejectionReason: null, returnShipmentId: null,
    items: [{ id: 'item-1', pieceId: 'piece-1', shortCode: 'P000245', variantId: 'v-white-m', productTitle: 'Linen Shirt',
      variantTitle: 'White / M', imageUrl: null, reasonCode: 'wrong_size', active: true,
      replacementVariantId: 'v-white-l', replacementVariantTitle: 'White / L', replacementAvailable: 3, replacementInStock: true }],
    ...over,
  } as ReturnRequestDetail
}

let cases: ReturnCase[]
let details: Record<string, ReturnRequestDetail>
let previewStatus: number
let mergeStatus: number
let cancelStatus: number
let calls: Array<{ method: string; url: string; body?: unknown }>

function fakeResponse(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: status === 409 ? 'Conflict' : 'OK',
    headers: { get: (k: string) => (k === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data), text: async () => JSON.stringify(data),
  })
}

const MERGE_409 = { code: 'MERGE_NOT_REQUESTED', message_en: 'One of these requests was already decided.',
  message_ar: 'تم البت في أحد هذه الطلبات بالفعل.' }

function backend(url: string, opts: RequestInit = {}) {
  const method = (opts.method ?? 'GET').toUpperCase()
  const body = opts.body ? JSON.parse(opts.body as string) : undefined
  calls.push({ method, url, body })
  const path = url.split('?')[0]
  if (path.endsWith('/returns-exchanges/counts')) {
    return fakeResponse({ stages: { all: cases.length, to_do: cases.length, in_progress: 0, done: 0 },
      tiles: { toApprove: 0, replacementToChoose: 0, toLinkOrder: 0, refundToRecord: 0, bookingProblem: 0 } })
  }
  if (path.endsWith('/returns-exchanges')) return fakeResponse({ items: cases, nextCursor: null })
  const m = /\/return-requests\/([^/]+)\/approve-together$/.exec(path)
  if (m && method === 'GET') {
    return previewStatus === 200 ? fakeResponse(PREVIEW)
      : fakeResponse({ code: 'MERGE_TOO_FEW', message_en: 'Only one request is waiting now.', message_ar: 'طلب واحد فقط في الانتظار الآن.' }, 409)
  }
  if (m && method === 'POST') {
    if (mergeStatus !== 200) return fakeResponse(MERGE_409, 409)
    details['rr-1'] = { ...details['rr-1'], status: 'approved', sameOrderRequests: undefined, mergedFrom: ['RR-BBBB22'] }
    return fakeResponse({ requestId: 'rr-1', reference: 'RR-AAAA11', mergedReferences: ['RR-BBBB22'] })
  }
  const c = /\/return-requests\/([^/]+)\/cancel-replacement$/.exec(path)
  if (c && method === 'POST') {
    if (cancelStatus === 204) {
      details[c[1]] = { ...details[c[1]], replacementToCancel: undefined }
      return fakeResponse(null, 204)
    }
    return fakeResponse({ code: 'REPLACEMENT_LEFT', message_en: 'The replacement already left your warehouse.',
      message_ar: 'غادر الطلب البديل مخزنك بالفعل.' }, 409)
  }
  const d = /\/return-requests\/([^/?]+)$/.exec(path)
  if (d && method === 'GET' && details[d[1]]) return fakeResponse(details[d[1]])
  if (path.includes('/tenant/portal-settings')) return fakeResponse({ pickupBooking: true })
  return fakeResponse({})
}

beforeEach(async () => {
  await i18n.changeLanguage('en')
  cases = [
    kase('rr-1', { reference: 'RR-AAAA11', sameOrderRequests: SAME }),
    kase('rr-2', { reference: 'RR-BBBB22', sameOrderRequests: SAME }),
    kase('rr-3', { reference: 'RR-CCCC33', orderNumber: '#4000', sameOrderBooked: 'RR-DDDD44' }),
    kase('rr-4', { reference: 'RR-EEEE55', orderNumber: '#5000' }),
  ]
  details = { 'rr-1': detailOf({ sameOrderRequests: SAME }) }
  previewStatus = 200
  mergeStatus = 200
  cancelStatus = 204
  calls = []
  stubFetchWithShellDefaults(vi.fn(backend))
})

afterEach(async () => { await i18n.changeLanguage('en') })

function renderPage(entries = ['/exchanges']) {
  return renderWithProviders(<I18nextProvider i18n={i18n}><ExchangesRefunds /></I18nextProvider>, { initialEntries: entries })
}

function rowOf(rows: HTMLElement[], ref: string) {
  return rows.find(r => r.textContent?.includes(ref))!
}

describe('list — same-order chips and Approve together', () => {
  test('"2 requests on #3613" chip, booked chip, and the action only on rows that carry the keys', async () => {
    renderPage()
    const rows = await screen.findAllByTestId('case-row')
    const r1 = rowOf(rows, 'RR-AAAA11')
    expect(within(r1).getByTestId('same-order-chip')).toHaveTextContent('2 requests on #3613')
    expect(within(r1).getByRole('button', { name: 'Approve together' })).toBeEnabled()
    const r3 = rowOf(rows, 'RR-CCCC33')
    expect(within(r3).getByTestId('same-order-booked-chip')).toHaveTextContent('Same order — already booked (RR-DDDD44)')
    expect(within(r3).queryByTestId('same-order-chip')).toBeNull()
    expect(within(r3).queryByRole('button', { name: 'Approve together' })).toBeNull()
    const r4 = rowOf(rows, 'RR-EEEE55')
    expect(within(r4).queryByTestId('same-order-chips')).toBeNull()
    expect(within(r4).queryByTestId('approve-together-action')).toBeNull()
  })

  test('blocked: the action is disabled and says why', async () => {
    cases = [kase('rr-1', { reference: 'RR-AAAA11',
      sameOrderRequests: { ...SAME, canApproveTogether: false, blockedReason: 'MERGE_DIFFERENT_ADDRESS' } })]
    renderPage()
    const [row] = await screen.findAllByTestId('case-row')
    expect(within(row).getByRole('button', { name: 'Approve together' })).toBeDisabled()
    expect(within(row).getByTestId('approve-together-blocked')).toHaveTextContent('Different pickup addresses')
  })

  test('dialog: GET preview (references, survivor, COD), confirm POSTs the requestIds, then opens the survivor', async () => {
    const user = userEvent.setup()
    renderPage()
    const rows = await screen.findAllByTestId('case-row')
    await user.click(within(rowOf(rows, 'RR-AAAA11')).getByRole('button', { name: 'Approve together' }))
    const dialog = await screen.findByTestId('approve-together-dialog')
    // The row's own click (open the drawer) never fires.
    expect(screen.getByTestId('return-request-drawer')).toHaveAttribute('aria-hidden', 'true')
    await within(dialog).findByTestId('approve-together-requests')
    expect(calls.some(c => c.method === 'GET' && c.url.endsWith('/return-requests/rr-1/approve-together'))).toBe(true)
    expect(within(dialog).getAllByTestId('approve-together-request').map(r => r.textContent))
      .toEqual([expect.stringContaining('RR-AAAA11'), expect.stringContaining('RR-BBBB22')])
    expect(within(dialog).getByTestId('approve-together-survivor'))
      .toHaveTextContent('RR-AAAA11 keeps all items; the others are closed as combined.')
    expect(within(dialog).getByTestId('approve-together-collect')).toHaveTextContent('Bosta will collect EGP 200')

    await user.click(within(dialog).getByRole('button', { name: 'Approve together' }))
    await waitFor(() => expect(screen.queryByTestId('approve-together-dialog')).toBeNull())
    const post = calls.find(c => c.method === 'POST' && c.url.endsWith('/return-requests/rr-1/approve-together'))
    expect(post?.body).toEqual({ requestIds: ['rr-1', 'rr-2'] })
    const drawer = screen.getByTestId('return-request-drawer')
    await waitFor(() => expect(drawer).toHaveAttribute('aria-hidden', 'false'))
    expect(await within(drawer).findByTestId('merged-from')).toHaveTextContent('Includes RR-BBBB22 (combined)')
  })

  test('a 409 shows the server message in Arabic when the app is in Arabic', async () => {
    mergeStatus = 409
    await i18n.changeLanguage('ar')
    const user = userEvent.setup()
    renderPage()
    const rows = await screen.findAllByTestId('case-row')
    await user.click(within(rowOf(rows, 'RR-AAAA11')).getByRole('button', { name: 'الموافقة معًا' }))
    const dialog = await screen.findByTestId('approve-together-dialog')
    await within(dialog).findByTestId('approve-together-requests')
    await user.click(within(dialog).getByRole('button', { name: 'الموافقة معًا' }))
    expect(await within(dialog).findByTestId('approve-together-error')).toHaveTextContent('تم البت في أحد هذه الطلبات بالفعل.')
  })

  test('GET preview 409 MERGE_TOO_FEW: the dialog says so and confirm stays disabled', async () => {
    previewStatus = 409
    const user = userEvent.setup()
    renderPage()
    const rows = await screen.findAllByTestId('case-row')
    await user.click(within(rowOf(rows, 'RR-AAAA11')).getByRole('button', { name: 'Approve together' }))
    const dialog = await screen.findByTestId('approve-together-dialog')
    expect(await within(dialog).findByTestId('approve-together-load-error')).toHaveTextContent('Only one request is waiting now.')
    expect(within(dialog).getByRole('button', { name: 'Approve together' })).toBeDisabled()
  })
})

async function openDrawer(id = 'rr-1') {
  const user = userEvent.setup()
  renderPage([`/exchanges?tab=requests&request=${id}`])
  const drawer = await screen.findByTestId('return-request-drawer')
  await within(drawer).findByText(details[id].reference)
  return { user, drawer }
}

describe('drawer — Approve together and the soft warning', () => {
  test('Approve together sits next to Approve; plain Approve warns first and can still approve alone', async () => {
    const { user, drawer } = await openDrawer()
    await within(drawer).findByTestId('exchange-swap')
    expect(within(drawer).getByRole('button', { name: 'Approve together' })).toBeEnabled()
    await user.click(within(drawer).getByRole('button', { name: 'Approve exchange' }))
    const warn = await screen.findByTestId('approve-alone-dialog')
    expect(within(warn).getByTestId('approve-alone-warning')).toHaveTextContent(
      'This order has 2 requests waiting. Approving this one alone books a separate courier trip — use Approve together to send one.')
    expect(calls.some(c => c.url.endsWith('/approve'))).toBe(false)
    await user.click(within(warn).getByRole('button', { name: 'Approve this one only' }))
    await waitFor(() => expect(calls.some(c => c.method === 'POST' && c.url.endsWith('/return-requests/rr-1/approve'))).toBe(true))
  })

  test('without sameOrderRequests, Approve approves straight away (unchanged)', async () => {
    details['rr-1'] = detailOf()
    const { user, drawer } = await openDrawer()
    await within(drawer).findByTestId('exchange-swap')
    expect(within(drawer).queryByRole('button', { name: 'Approve together' })).toBeNull()
    await user.click(within(drawer).getByRole('button', { name: 'Approve exchange' }))
    await waitFor(() => expect(calls.some(c => c.method === 'POST' && c.url.endsWith('/return-requests/rr-1/approve'))).toBe(true))
    expect(screen.queryByTestId('approve-alone-dialog')).toBeNull()
  })
})

describe('drawer — merge notices', () => {
  test('mergedInto: "Combined with RR-…" opens that request; closeReason merged is never "rejected"', async () => {
    details['rr-2'] = detailOf({ id: 'rr-2', reference: 'RR-BBBB22', status: 'closed', closeReason: 'merged',
      mergedInto: { id: 'rr-1', reference: 'RR-AAAA11' } })
    const { user, drawer } = await openDrawer('rr-2')
    const notice = await within(drawer).findByTestId('merged-into')
    expect(notice).toHaveTextContent('Combined with RR-AAAA11')
    expect(within(drawer).getByTestId('request-close-reason')).toHaveTextContent('Combined into another request')
    expect(drawer.textContent).not.toMatch(/reject/i)
    const link = within(notice).getByTestId('merged-into-link')
    expect(link).toHaveAttribute('href', '/exchanges?tab=requests&request=rr-1')
    await user.click(link)
    await within(drawer).findByText('RR-AAAA11')
  })

  test('bostaWaybillToCancel: the notice names the AWB', async () => {
    details['rr-1'] = detailOf({ status: 'closed', closeReason: 'exchange_failed', bostaWaybillToCancel: '87654321' })
    const { drawer } = await openDrawer()
    expect(await within(drawer).findByTestId('bosta-waybill-to-cancel'))
      .toHaveTextContent("Cancel waybill 87654321 in Bosta — Traced can't cancel it.")
  })

  test('Close dialog of a booked exchange warns about the Bosta waybill before confirming', async () => {
    details['rr-1'] = detailOf({ status: 'pickup_booked', bookingStatus: 'booked', bostaTrackingNumber: '55512345',
      decidedAt: '2026-11-29T10:00:00Z' })
    const { user, drawer } = await openDrawer()
    await user.click(await within(drawer).findByRole('button', { name: 'Close request…' }))
    const dialog = await screen.findByTestId('close-dialog')
    expect(within(dialog).getByTestId('bosta-waybill-to-cancel')).toHaveTextContent('Cancel waybill 55512345 in Bosta')
  })

  test('replacementToCancel: warning + Cancel replacement order POST; refreshes', async () => {
    details['rr-1'] = detailOf({ status: 'closed', closeReason: 'exchange_failed',
      replacementToCancel: { orderId: 'o-9', number: '#3613-EX1' } })
    const { user, drawer } = await openDrawer()
    const box = await within(drawer).findByTestId('replacement-to-cancel')
    expect(box).toHaveTextContent("The replacement order #3613-EX1 wasn't cancelled because it was already packed or handed to the courier. Unpack it first, then cancel it.")
    await user.click(within(box).getByRole('button', { name: 'Cancel replacement order' }))
    await waitFor(() => expect(calls.some(c => c.method === 'POST' && c.url.endsWith('/return-requests/rr-1/cancel-replacement'))).toBe(true))
    await waitFor(() => expect(within(drawer).queryByTestId('replacement-to-cancel')).toBeNull())
  })

  test('Cancel replacement order 409 REPLACEMENT_LEFT shows the message in Arabic', async () => {
    cancelStatus = 409
    await i18n.changeLanguage('ar')
    details['rr-1'] = detailOf({ status: 'closed', closeReason: 'exchange_failed',
      replacementToCancel: { orderId: 'o-9', number: '#3613-EX1' } })
    const { user, drawer } = await openDrawer()
    const box = await within(drawer).findByTestId('replacement-to-cancel')
    await user.click(within(box).getByRole('button', { name: 'إلغاء الطلب البديل' }))
    expect(await within(box).findByTestId('cancel-replacement-error')).toHaveTextContent('غادر الطلب البديل مخزنك بالفعل.')
  })

  test('history labels: merged_from / item_added / replacement_not_cancelled', async () => {
    details['rr-3'] = detailOf({ id: 'rr-3', reference: 'RR-CCCC33', type: 'refund', status: 'refunded', refunds: [],
      history: [
        { type: 'merged_from', actorId: null, actorName: 'Nour', occurredAt: '2026-11-30T10:00:00Z',
          metadata: { references: ['RR-BBBB22'], items: 1 } },
        { type: 'item_added', actorId: null, actorName: null, occurredAt: '2026-11-29T10:00:00Z',
          metadata: { items: 2, total_items: 3 } },
        { type: 'replacement_not_cancelled', actorId: null, actorName: null, occurredAt: '2026-11-29T09:00:00Z', metadata: null },
      ] })
    const { drawer } = await openDrawer('rr-3')
    const entries = await within(drawer).findAllByTestId('history-entry')
    expect(entries.map(e => e.querySelector('p')?.textContent)).toEqual([
      'Combined with RR-BBBB22', 'Customer added 2 items', 'Replacement order not cancelled — already packed',
    ])
  })
})
