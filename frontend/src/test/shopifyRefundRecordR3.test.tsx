import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { renderWithProviders, screen, waitFor } from './renderWithProviders'
import ShopifySyncState from '../pages/exchangesRefunds/ShopifySyncState'
import type { ReturnRequestDetail, ShopifySyncState as Sync } from '../api'
import i18n from '../i18n'

// Returns → Shopify R3 (2026-12-07): the drawer's Shopify row shows each refund's record in Shopify, the
// refund_not_recorded end blocker, the "voided after recorded" warning, and "I recorded it in Shopify" — EN + AR.

let calls: string[]

function fakeResponse(status: number) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: '',
    headers: { get: () => null }, json: async () => ({}), text: async () => '',
  })
}

beforeEach(() => {
  calls = []
  vi.stubGlobal('fetch', vi.fn((url: string) => { calls.push(url); return fakeResponse(204) }))
})
afterEach(async () => { await i18n.changeLanguage('en'); document.documentElement.dir = 'ltr' })

function render(sync: Sync) {
  const onChanged = vi.fn(async () => {})
  renderWithProviders(<I18nextProvider i18n={i18n}><ShopifySyncState
    detail={{ id: 'rr-1', reference: 'RR-ABCDEF', shopifySync: sync } as unknown as ReturnRequestDetail}
    onChanged={onChanged} /></I18nextProvider>)
  return onChanged
}

const row = (state: string, amount = '900.00') => ({ id: `f-${state}`, amount, currency: 'EGP', state } as never)

describe('drawer — refund recorded in Shopify (R3)', () => {
  test('r1 every state, EN', async () => {
    render({ status: 'created', refunds: [row('recorded'), row('waiting', '149.50'), row('record_yourself_payment'),
      row('record_yourself_permission'), row('unconfirmed')] })
    expect(screen.getByTestId('shopify-sync-refund-recorded')).toHaveTextContent('Refund recorded in Shopify (EGP 900)')
    expect(screen.getByTestId('shopify-sync-refund-waiting')).toHaveTextContent('Recording the refund in Shopify…')
    expect(screen.getByTestId('shopify-sync-refund-record_yourself_payment')).toHaveTextContent(
      "Record the refund in Shopify yourself — this order wasn't paid by cash on delivery or marked paid.")
    expect(screen.getByTestId('shopify-sync-refund-record_yourself_permission')).toHaveTextContent(
      "Record the refund in Shopify yourself — Traced doesn't have permission yet.")
    expect(screen.getByTestId('shopify-sync-refund-unconfirmed')).toHaveTextContent(
      "We couldn't confirm the refund in Shopify. Check the order, then confirm.")
    expect(screen.queryByRole('button', { name: 'I recorded it in Shopify' })).toBeNull()
  })

  test('r2 every state, AR / RTL', async () => {
    await i18n.changeLanguage('ar')
    document.documentElement.dir = 'rtl'
    render({ status: 'created', refunds: [row('recorded'), row('waiting'), row('record_yourself_payment'),
      row('record_yourself_permission'), row('unconfirmed')], canMarkRefundRecorded: true,
      endBlockers: ['refund_not_recorded'] })
    expect(screen.getByTestId('shopify-sync-refund-recorded')).toHaveTextContent('تم تسجيل الاسترداد في شوبيفاي (900 ج.م)')
    expect(screen.getByTestId('shopify-sync-refund-waiting')).toHaveTextContent('جارٍ تسجيل الاسترداد في شوبيفاي…')
    expect(screen.getByTestId('shopify-sync-refund-record_yourself_payment')).toHaveTextContent(
      'سجّل الاسترداد في شوبيفاي بنفسك — هذا الطلب لم يُدفع عند الاستلام أو لم يُعلَّم كمدفوع.')
    expect(screen.getByTestId('shopify-sync-refund-record_yourself_permission')).toHaveTextContent(
      'سجّل الاسترداد في شوبيفاي بنفسك — Traced ليس لديه الصلاحية بعد.')
    expect(screen.getByTestId('shopify-sync-refund-unconfirmed')).toHaveTextContent(
      'لم نتمكن من تأكيد الاسترداد في شوبيفاي. راجع الطلب ثم أكّد.')
    expect(screen.getByTestId('shopify-sync-end-blocker-refund_not_recorded')).toHaveTextContent(
      'في انتظار تسجيل الاسترداد قبل إغلاق المرتجع في شوبيفاي.')
    expect(screen.getByRole('button', { name: 'سجّلته في شوبيفاي' })).toBeInTheDocument()
  })

  test('r3 the end blocker, EN', () => {
    render({ status: 'created', endBlockers: ['refund_not_recorded'] })
    expect(screen.getByTestId('shopify-sync-end-blocker-refund_not_recorded')).toHaveTextContent(
      'Waiting for the refund to be recorded before closing in Shopify.')
  })

  test('r4 "I recorded it in Shopify" posts to …/refund-recorded and reloads', async () => {
    const onChanged = render({ status: 'created', refunds: [row('record_yourself_payment')], canMarkRefundRecorded: true })
    await userEvent.click(screen.getByRole('button', { name: 'I recorded it in Shopify' }))
    await waitFor(() => expect(onChanged).toHaveBeenCalled())
    expect(calls.some(u => u.endsWith('/return-requests/rr-1/shopify-sync/refund-recorded'))).toBe(true)
  })

  test('r5 voided after recorded → the warning (EN + AR); no R3 keys → nothing new', async () => {
    render({ status: 'created', refundVoidedAfterRecorded: true, canMarkChecked: true })
    expect(screen.getByTestId('shopify-sync-refund-voided')).toHaveTextContent(
      'This refund was voided in Traced but is still recorded in Shopify — fix it in Shopify.')
    await i18n.changeLanguage('ar')
    render({ status: 'created', refundVoidedAfterRecorded: true })
    expect(screen.getAllByTestId('shopify-sync-refund-voided')[1]).toHaveTextContent(
      'تم إلغاء هذا الاسترداد في Traced لكنه ما زال مسجلاً في شوبيفاي — صحّحه في شوبيفاي.')
    await i18n.changeLanguage('en')
    render({ status: 'created' })
    expect(screen.queryAllByTestId(/shopify-sync-refund-/)).toHaveLength(2)
  })
})
