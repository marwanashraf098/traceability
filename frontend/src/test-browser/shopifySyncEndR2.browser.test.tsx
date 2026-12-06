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

// Returns → Shopify R2 (2026-12-06) — the drawer's Shopify row in a real browser (Chromium + WebKit), EN/LTR and
// AR/RTL, at the drawer's width: the end blocker line, the stuck-end explanation and its Try again render with their
// real strings and nothing overflows sideways.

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

const cases: Array<[string, Sync]> = [
  ['blocked', { status: 'created', returnName: '#1043-R1', endBlockers: ['item_pending'] }],
  ['stuck', { status: 'created', returnName: '#1043-R1', canRetryEnd: true }],
]

describe('drawer Shopify row — R2', () => {
  for (const lang of ['en', 'ar'] as const) {
    for (const [name, sync] of cases) {
      test(`${lang} ${name}: real strings, no sideways overflow`, async () => {
        const { getByTestId } = mount(lang, sync)
        const frame = getByTestId('frame')
        const text = frame.textContent ?? ''
        if (name === 'blocked') {
          expect(text).toContain(lang === 'en' ? 'Waiting for items to be graded' : 'في انتظار فحص القطع')
        } else {
          expect(text).toContain(lang === 'en' ? 'Try again' : 'حاول مرة أخرى')
        }
        expect(frame.scrollWidth).toBeLessThanOrEqual(frame.clientWidth + 1)
        await page.screenshot({ element: frame, save: false })
      })
    }
  }
})
