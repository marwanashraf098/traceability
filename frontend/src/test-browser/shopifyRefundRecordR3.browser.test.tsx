import { afterEach, describe, expect, test } from 'vitest'
import { page } from 'vitest/browser'
import { cleanup, render } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import i18next from 'i18next'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import '../index.css'
import ar from '../locales/ar.json'
import en from '../locales/en.json'
import { ToastProvider } from '../components/ui'
import ShopifySyncState from '../pages/exchangesRefunds/ShopifySyncState'
import type { ReturnRequestDetail, ShopifySyncState as Sync } from '../api'

// Returns → Shopify R3 (2026-12-07) — the drawer's refund-record lines in a real browser (Chromium + WebKit), EN/LTR
// and AR/RTL, at the drawer's width: every state, the end blocker and "I recorded it in Shopify" render with their real
// strings and nothing overflows sideways.

function i18n(lang: 'en' | 'ar') {
  const i = i18next.createInstance()
  i.use(initReactI18next).init({ lng: lang, fallbackLng: 'en', initImmediate: false,
    resources: { en: { translation: en }, ar: { translation: ar } }, interpolation: { escapeValue: false } })
  return i
}

function mount(lang: 'en' | 'ar', sync: Sync) {
  document.documentElement.dir = lang === 'ar' ? 'rtl' : 'ltr'
  return render(
    <I18nextProvider i18n={i18n(lang)}>
      <MemoryRouter>
        <ToastProvider>
          <div dir={lang === 'ar' ? 'rtl' : 'ltr'} className="p-6" style={{ width: 420 }} data-testid="frame">
            <ShopifySyncState onChanged={async () => {}}
              detail={{ id: 'rr-1', reference: 'RR-ABCDEF', shopifySync: sync } as unknown as ReturnRequestDetail} />
          </div>
        </ToastProvider>
      </MemoryRouter>
    </I18nextProvider>)
}

afterEach(() => { cleanup(); document.documentElement.dir = 'ltr' })

const row = (state: string, amount = '900.00') => ({ id: `f-${state}`, amount, currency: 'EGP', state } as never)

const all: Sync = {
  status: 'created', returnName: '#1043-R1', endBlockers: ['refund_not_recorded'], canMarkRefundRecorded: true,
  refunds: [row('recorded'), row('waiting', '149.50'), row('record_yourself_payment'), row('record_yourself_permission'),
    row('unconfirmed')],
}
const voided: Sync = { status: 'created', returnName: '#1043-R1', refundVoidedAfterRecorded: true, canMarkChecked: true }

describe('drawer Shopify row — R3 refund record', () => {
  for (const lang of ['en', 'ar'] as const) {
    test(`${lang}: every refund state, blocker, button — real strings, no sideways overflow`, async () => {
      const { getByTestId } = mount(lang, all)
      const frame = getByTestId('frame')
      const text = frame.textContent ?? ''
      expect(text).toContain(lang === 'en' ? 'Refund recorded in Shopify (EGP 900)' : 'تم تسجيل الاسترداد في شوبيفاي (900 ج.م)')
      expect(text).toContain(lang === 'en' ? 'I recorded it in Shopify' : 'سجّلته في شوبيفاي')
      expect(text).toContain(lang === 'en' ? 'Waiting for the refund to be recorded' : 'في انتظار تسجيل الاسترداد')
      expect(frame.scrollWidth).toBeLessThanOrEqual(frame.clientWidth + 1)
      await page.screenshot({ element: frame, save: false })
    })
    test(`${lang}: voided after recorded`, async () => {
      const { getByTestId } = mount(lang, voided)
      const frame = getByTestId('frame')
      expect(frame.textContent).toContain(lang === 'en' ? 'voided in Traced' : 'تم إلغاء هذا الاسترداد')
      expect(frame.scrollWidth).toBeLessThanOrEqual(frame.clientWidth + 1)
      await page.screenshot({ element: frame, save: false })
    })
  }
})
