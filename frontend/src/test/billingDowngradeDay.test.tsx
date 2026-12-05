import { test, expect } from 'vitest'
import { downgradeTimeText } from '../components/BillingPastDueBar'

// The bar / panel name the same calendar day the 03:00 Cairo downgrade falls on as the emails
// (BillingNoticeDowngradeDayTest pins the same instants). 2026-12-07T01:00Z = 03:00 Cairo, Monday 7 December.
const AT = '2026-12-07T01:00:00Z'

test('downgrade_at 2026-12-07T01:00Z → Monday 7 December', () => {
  expect(downgradeTimeText(AT, 'en', new Date('2026-12-05T21:20:00Z'))).toBe('at 3:00 AM (Cairo time) on Monday 7 December')
  // ≤ 24 h: "tonight" (Mon 00:30 Cairo → 03:00 the same Monday)
  expect(downgradeTimeText(AT, 'en', new Date('2026-12-06T22:30:00Z'))).toBe('tonight at 3:00 AM (Cairo time)')
  expect(downgradeTimeText(AT, 'ar', new Date('2026-12-05T21:20:00Z'))).toMatch(/^الساعة 3 الفجر \(بتوقيت القاهرة\) يوم الاثنين،? 7 ديسمبر$/)
})
