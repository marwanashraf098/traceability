import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { renderWithProviders, screen, waitFor } from './renderWithProviders'
import ShopifySyncState from '../pages/exchangesRefunds/ShopifySyncState'
import type { ReturnRequestDetail, ShopifySyncState as Sync } from '../api'
import i18n from '../i18n'

// Returns → Shopify R2 (2026-12-06): the drawer's Shopify row says why the return isn't closed yet (endBlockers) and
// offers "Try again" for a stuck close / cancel (canRetryEnd) — EN + AR. Both keys are absent otherwise.

let answer: { status: number; body: unknown }
let calls: string[]

function fakeResponse(data: unknown, status: number) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: (k: string) => (k === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data), text: async () => JSON.stringify(data),
  })
}

beforeEach(() => {
  calls = []
  answer = { status: 202, body: { status: 'queued', fromStatus: 'failed_ambiguous' } }
  vi.stubGlobal('fetch', vi.fn((url: string) => { calls.push(url); return fakeResponse(answer.body, answer.status) }))
})
afterEach(async () => { await i18n.changeLanguage('en'); document.documentElement.dir = 'ltr' })

function render(sync: Sync) {
  const onChanged = vi.fn(async () => {})
  renderWithProviders(<I18nextProvider i18n={i18n}><ShopifySyncState
    detail={{ id: 'rr-1', reference: 'RR-ABCDEF', shopifySync: sync } as unknown as ReturnRequestDetail}
    onChanged={onChanged} /></I18nextProvider>)
  return onChanged
}

describe('drawer — ending the Shopify return (R2)', () => {
  test('e1 endBlockers item_pending → the reason, no Try again (EN)', async () => {
    await i18n.changeLanguage('en')
    render({ status: 'created', endBlockers: ['item_pending'] })
    expect(screen.getByTestId('shopify-sync-end-blocker-item_pending'))
      .toHaveTextContent('Waiting for items to be graded before closing in Shopify.')
    expect(screen.queryByRole('button', { name: 'Try again' })).toBeNull()
  })

  test('e2 AR / RTL: the same reason in Arabic', async () => {
    await i18n.changeLanguage('ar')
    document.documentElement.dir = 'rtl'
    render({ status: 'created', endBlockers: ['item_pending'] })
    expect(screen.getByTestId('shopify-sync-end-blocker-item_pending'))
      .toHaveTextContent('في انتظار فحص القطع قبل إغلاق المرتجع في شوبيفاي.')
  })

  test('e3 an unknown blocker code is not shown; no keys → nothing new', async () => {
    render({ status: 'created', endBlockers: ['some_future_blocker'] })
    expect(screen.queryByTestId(/shopify-sync-end-blocker/)).toBeNull()
    expect(screen.queryByTestId('shopify-sync-end-stuck')).toBeNull()
  })

  test('e3b R4 exchange_fo_open → its reason (EN)', async () => {
    render({ status: 'created', endBlockers: ['exchange_fo_open'] })
    expect(screen.getByTestId('shopify-sync-end-blocker-exchange_fo_open'))
      .toHaveTextContent('Waiting for the exchange item to be shipped or released in Shopify before closing.')
  })

  test('e4 canRetryEnd → explanation + Try again → POST …/retry, refreshed', async () => {
    const onChanged = render({ status: 'created', canRetryEnd: true })
    expect(screen.getByTestId('shopify-sync-end-stuck')).toHaveTextContent("wasn't confirmed")
    await userEvent.click(screen.getByRole('button', { name: 'Try again' }))
    await waitFor(() => expect(onChanged).toHaveBeenCalled())
    expect(calls.some(u => u.endsWith('/return-requests/rr-1/shopify-sync/retry'))).toBe(true)
  })

  test('e5 already ended in Shopify → says it was only recorded (AR button label)', async () => {
    await i18n.changeLanguage('ar')
    answer = { status: 202, body: { status: 'already_ended', shopifyStatus: 'CANCELED' } }
    const onChanged = render({ status: 'created', canRetryEnd: true })
    await userEvent.click(screen.getByRole('button', { name: 'حاول مرة أخرى' }))
    await waitFor(() => expect(onChanged).toHaveBeenCalled())
    expect(await screen.findByText('يظهر المرتجع منتهيًا بالفعل في شوبيفاي — تم التسجيل، ولم يُرسل شيء.')).toBeInTheDocument()
  })
})
