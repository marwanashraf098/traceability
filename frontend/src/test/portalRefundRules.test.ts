import { describe, expect, test } from 'vitest'
import i18next from 'i18next'
import en from '../locales/en.json'
import ar from '../locales/ar.json'
import type { PortalSettings } from '../api'
import { atLeastOneLocks, refundMethodsApply } from '../pages/settings/portal/refundRules'
import { PolicyInput, policySummary, renderPolicyLines } from '../pages/settings/portal/policySummary'
import { portalBody, portalDraftOf, portalEdited } from '../pages/settings/portal/savePlan'
import { describeFee } from '../pages/settings/CustomerFeesSection'

// V281 slice 2 — the pure rules behind "Allow returns (refunds)" in Settings:
//   rm  refundMethodsApply — THE refund-methods rule (when the portal can ask how to refund)
//   lk  atLeastOneLocks — which switch can't be turned off
//   ps  policy summary with returns off (EN + AR)
//   sp  save plan: refundsEnabled sent only when changed, the Edited tag follows

const P = (p: Partial<{ anyProduct: boolean; freeVariantSwaps: boolean; sameProductSwapRefunds: boolean; blockCheaper: boolean }> = {}) => ({
  anyProduct: false, freeVariantSwaps: true, sameProductSwapRefunds: false, ...p,
})

describe('rm — refundMethodsApply', () => {
  test('returns on → always', () => {
    expect(refundMethodsApply({ refundsOn: true, exchangesOn: false, pricing: null })).toBe(true)
    expect(refundMethodsApply({ refundsOn: true, exchangesOn: true, pricing: P({ blockCheaper: true }) })).toBe(true)
  })
  test('returns off: only when an exchange can leave the store owing money', () => {
    const off = (exchangesOn: boolean, pricing: ReturnType<typeof P> | null) => refundMethodsApply({ refundsOn: false, exchangesOn, pricing })
    expect(off(true, null)).toBe(false)                                                     // no pricing → never priced
    expect(off(true, P())).toBe(false)                                                      // same product, free swaps
    expect(off(true, P({ freeVariantSwaps: false }))).toBe(false)                           // cheaper size floored at 0
    expect(off(true, P({ freeVariantSwaps: false, sameProductSwapRefunds: true }))).toBe(true)
    expect(off(true, P({ anyProduct: true }))).toBe(true)                                   // another product, real difference
    expect(off(true, P({ anyProduct: true, blockCheaper: true }))).toBe(false)              // cheaper blocked
    expect(off(false, P({ anyProduct: true }))).toBe(false)                                 // exchanges off too
  })
})

describe('lk — atLeastOneLocks', () => {
  test('the last one on is locked', () => {
    expect(atLeastOneLocks({ refundsOn: true, exchangesOn: true })).toEqual({ refunds: false, exchanges: false })
    expect(atLeastOneLocks({ refundsOn: true, exchangesOn: false })).toEqual({ refunds: true, exchanges: false })
    expect(atLeastOneLocks({ refundsOn: false, exchangesOn: true })).toEqual({ refunds: false, exchanges: true })
  })
})

function i18n(lang: 'en' | 'ar') {
  const i = i18next.createInstance()
  i.init({ lng: lang, fallbackLng: 'en', initImmediate: false, resources: { en: { translation: en }, ar: { translation: ar } },
    interpolation: { escapeValue: false } })
  return i
}

describe('ps — policy summary with returns off', () => {
  const BASE: PolicyInput = {
    enabled: true, windowDays: 14, otherCouriers: null, requirePhotos: false, autoApprove: true, pickupBooking: true,
    exchanges: true, refundMethods: ['instapay'],
    fees: { anyProduct: false, freeVariantSwaps: true, sameOrLowerOnly: false, maxDifference: null,
      rules: { exchange: null, refund: { enabled: true, mode: 'fixed', amount: 50, percent: null, minAmount: null, maxAmount: null, waiveMerchantFault: false } } },
  }
  test('off: the returns-off line, exchange approval (never "automatic"), no refund fee, methods only when they apply', () => {
    const k = policySummary({ ...BASE, refunds: false, refundMethodsApply: false }).map(l => l.key)
    expect(k).toContain('refundsOff')
    expect(k).toContain('approveExchangesBooking')
    expect(k).not.toContain('autoBooking')
    expect(k).not.toContain('feeRefund')
    expect(k).toContain('noFees')
    expect(k).not.toContain('refundMethods')
    expect(policySummary({ ...BASE, refunds: false, refundMethodsApply: true }).map(l => l.key)).toContain('refundMethods')
  })
  test('on (absent): unchanged', () => {
    const k = policySummary(BASE).map(l => l.key)
    expect(k).not.toContain('refundsOff')
    expect(k).toContain('autoBooking')
    expect(k).toContain('feeRefund')
    expect(k).toContain('refundMethods')
  })
  test('EN + AR sentences', () => {
    const lines = policySummary({ ...BASE, refunds: false, refundMethodsApply: false })
    const e = i18n('en'), a = i18n('ar')
    expect(renderPolicyLines(lines, e.t.bind(e) as never, 'en', describeFee)).toContain('Returns are off — customers can only ask for an exchange.')
    expect(renderPolicyLines(lines, a.t.bind(a) as never, 'ar', describeFee)).toContain('الإرجاع متوقف — يمكن للعملاء طلب استبدال فقط.')
  })
})

describe('sp — save plan', () => {
  const saved = {
    slug: 's', enabled: true, autoApprove: false, returnWindowDays: 14, logoUrl: null, brandColor: null, policyText: null,
    returnLocationId: null, exchangesEnabled: true,
  } as unknown as PortalSettings
  test('absent saved value reads as on; sent only when changed', () => {
    const d = portalDraftOf(saved)
    expect(d.refundsOn).toBe(true)
    expect(portalBody(saved, d)).not.toHaveProperty('refundsEnabled')
    expect(portalEdited(saved, d)).not.toContain('refundsEnabled')
    const off = { ...d, refundsOn: false }
    expect(portalBody(saved, off).refundsEnabled).toBe(false)
    expect(portalEdited(saved, off)).toContain('refundsEnabled')
    const savedOff = { ...saved, refundsEnabled: false }
    expect(portalDraftOf(savedOff).refundsOn).toBe(false)
    expect(portalBody(savedOff, portalDraftOf(savedOff))).not.toHaveProperty('refundsEnabled')
  })
})
