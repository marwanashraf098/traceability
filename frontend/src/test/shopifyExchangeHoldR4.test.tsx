import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import { I18nextProvider } from 'react-i18next'
import { renderWithProviders, screen } from './renderWithProviders'
import ShopifySyncState from '../pages/exchangesRefunds/ShopifySyncState'
import type { ReturnRequestDetail, ShopifySyncState as Sync } from '../api'
import i18n from '../i18n'

// Returns → Shopify R4 (2026-12-08): the drawer's Shopify row shows the exchange item Traced put aside in Shopify —
// its steps (Put aside / Released / Shipped with tracking / Undone), what a person must do ("Fulfil this in Shopify"),
// and what Shopify shows that Traced doesn't (R4e warnings). EN + AR; the key is absent for every other request.

beforeEach(() => { vi.stubGlobal('fetch', vi.fn()) })
afterEach(async () => { await i18n.changeLanguage('en'); document.documentElement.dir = 'ltr' })

function render(sync: Sync) {
  renderWithProviders(<I18nextProvider i18n={i18n}><ShopifySyncState
    detail={{ id: 'rr-1', reference: 'RR-ABCDEF', shopifySync: sync } as unknown as ReturnRequestDetail}
    onChanged={vi.fn(async () => {})} /></I18nextProvider>)
}

describe('drawer — the exchange item in Shopify (R4)', () => {
  test('x1 put aside → released → shipped with tracking (EN)', () => {
    render({ status: 'created', exchangeHold: { steps: ['put_aside', 'released', 'shipped'], trackingNumber: 'AR-OUT-9101' } })
    expect(screen.getByTestId('shopify-exchange-hold')).toHaveTextContent('Exchange item in Shopify')
    expect(screen.getByTestId('shopify-exchange-hold-step-put_aside')).toHaveTextContent('Put aside in Shopify')
    expect(screen.getByTestId('shopify-exchange-hold-step-released')).toHaveTextContent('Released')
    expect(screen.getByTestId('shopify-exchange-hold-step-shipped')).toHaveTextContent('Shipped with tracking AR-OUT-9101')
    expect(screen.queryByRole('alert')).toBeNull()
  })

  test('x2 AR / RTL: the steps in Arabic, the tracking number stays LTR', async () => {
    await i18n.changeLanguage('ar')
    document.documentElement.dir = 'rtl'
    render({ status: 'created', exchangeHold: { steps: ['put_aside', 'shipped'], trackingNumber: 'AR-OUT-9101' } })
    expect(screen.getByTestId('shopify-exchange-hold-step-put_aside')).toHaveTextContent('محجوزة في شوبيفاي')
    const shipped = screen.getByTestId('shopify-exchange-hold-step-shipped')
    expect(shipped).toHaveTextContent('تم الشحن برقم التتبع')
    expect(shipped.querySelector('bdi[dir="ltr"]')).toHaveTextContent('AR-OUT-9101')
  })

  test('x3 fulfil failed → "Fulfil this in Shopify" (EN)', () => {
    render({ status: 'created', exchangeHold: { steps: ['put_aside'], action: 'fulfil_in_shopify' } })
    expect(screen.getByTestId('shopify-exchange-hold-action-fulfil_in_shopify')).toHaveTextContent('Fulfil this in Shopify')
  })

  test('x4 undone (AR)', async () => {
    await i18n.changeLanguage('ar')
    render({ status: 'created', exchangeHold: { steps: ['put_aside', 'undone'] } })
    expect(screen.getByTestId('shopify-exchange-hold-step-undone')).toHaveTextContent('تم الإلغاء — لم تعد محجوزة في شوبيفاي')
  })

  test('x5 warnings: stale balance / price unmatched / processed with no refund, amounts in Latin digits', () => {
    render({ status: 'created', exchangeHold: { steps: ['put_aside', 'undone'], warnings: [
      { code: 'stale_balance', amount: '150.00' }, { code: 'price_unmatched', amount: '100.00' }, { code: 'processed_no_refund' },
    ] } })
    expect(screen.getByTestId('shopify-exchange-hold-warning-stale_balance'))
      .toHaveTextContent('Shopify may still show EGP 150 owed; nothing is owed.')
    expect(screen.getByTestId('shopify-exchange-hold-warning-price_unmatched'))
      .toHaveTextContent('Shopify shows a refund of EGP 100; Traced owes 0.')
    expect(screen.getByTestId('shopify-exchange-hold-warning-processed_no_refund')).toHaveTextContent('closed with no refund')
  })

  test('x6 no exchangeHold key → nothing new; unknown codes are not shown', () => {
    render({ status: 'created' })
    expect(screen.queryByTestId('shopify-exchange-hold')).toBeNull()
  })

  test('x7 an unknown step / action / warning code is never shown', () => {
    render({ status: 'created', exchangeHold: { steps: ['teleported' as never], action: 'x' as never, warnings: [{ code: 'y' as never }] } })
    expect(screen.queryByTestId(/shopify-exchange-hold-step/)).toBeNull()
    expect(screen.queryByTestId(/shopify-exchange-hold-action/)).toBeNull()
    expect(screen.queryByTestId(/shopify-exchange-hold-warning/)).toBeNull()
  })

  test('x8 released by Traced (not approved in 3 days) / kept-held store, EN + AR', async () => {
    render({ status: 'created', exchangeHold: { steps: ['put_aside', 'undone'], note: 'released_not_approved', releaseDays: 3 } })
    expect(screen.getByTestId('shopify-exchange-hold-note-released_not_approved'))
      .toHaveTextContent("Released after 3 days without approval — approving puts it aside again if it's in stock.")
    await i18n.changeLanguage('ar')
    render({ status: 'created', exchangeHold: { steps: ['put_aside', 'undone'], note: 'released_not_approved' } })
    expect(screen.getAllByTestId('shopify-exchange-hold-note-released_not_approved')[1])
      .toHaveTextContent('تم فك الحجز — الموافقة تحجزها مجدداً إذا كانت متوفرة في المخزون.')
  })

  test('x9 a fresh return is coming (merge / added item)', () => {
    render({ status: 'created', exchangeHold: { steps: ['put_aside', 'undone'], note: 'new_return_coming' } })
    expect(screen.getByTestId('shopify-exchange-hold-note-new_return_coming')).toHaveTextContent('Traced is replacing the return')
  })
})
