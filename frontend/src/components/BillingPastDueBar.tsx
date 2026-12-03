import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { AlertTriangle } from 'lucide-react'
import type { Me } from '../api'

// Kashier S6a — the owner's "renewal failed" bar, from /me's billingNotice (the server sends it only to an owner, only
// while the subscription is past_due and Pay now is switched on). It names the EXACT move-to-Free time in Cairo
// ("tonight at 3:00 AM" / "الليلة الساعة 3 الفجر") and links to Settings › Billing. Not dismissible. Rendered by Layout
// on the same routes as the paid plans bar (never on a scan flow, never in station mode).

const CAIRO = 'Africa/Cairo'

/** "tonight at 3:00 AM (Cairo time)" when ≤ 24 h away, else "at 3:00 AM (Cairo time) on Friday 4 December". */
export function downgradeTimeText(iso: string, lang: string, now: Date = new Date()): string {
  const at = new Date(iso)
  if (Number.isNaN(at.getTime())) return ''
  const ms = at.getTime() - now.getTime()
  const tonight = ms >= 0 && ms <= 24 * 3600 * 1000
  const ar = lang === 'ar'
  const day = at.toLocaleDateString(ar ? 'ar-EG-u-nu-latn' : 'en-GB',
    { weekday: 'long', day: 'numeric', month: 'long', timeZone: CAIRO })
  if (ar) return tonight ? 'الليلة الساعة 3 الفجر (بتوقيت القاهرة)' : `الساعة 3 الفجر (بتوقيت القاهرة) يوم ${day}`
  return tonight ? 'tonight at 3:00 AM (Cairo time)' : `at 3:00 AM (Cairo time) on ${day}`
}

export default function BillingPastDueBar({ me }: { me: Me | null }) {
  const { t, i18n } = useTranslation()
  const n = me?.billingNotice
  if (!n || me?.role !== 'owner') return null
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const when = downgradeTimeText(n.downgradeAt, lang)
  return (
    <div role="alert" data-testid="billing-past-due-bar" dir={lang === 'ar' ? 'rtl' : 'ltr'}
      className="min-[900px]:order-first flex-shrink-0 border-b border-danger/25 bg-danger/[0.08] ps-[18px] pe-3 max-[899px]:ps-4 py-2.5 flex items-center max-[640px]:items-start gap-3.5 max-[640px]:gap-2.5">
      <AlertTriangle size={20} strokeWidth={2} aria-hidden="true" className="text-danger flex-shrink-0" />
      <p className="flex-1 min-w-0 m-0 text-small text-primary">
        <strong className="font-semibold">
          {t(n.reason === 'declined' ? 'billing.pastDue.bar.declined' : 'billing.pastDue.bar.other')}
        </strong>{' '}
        {t('billing.pastDue.bar.when', { when })}
      </p>
      <Link to="/settings?tab=billing" data-testid="billing-past-due-bar-link"
        className="flex-shrink-0 text-small font-semibold text-trace-blue hover:text-trace-blue-hover whitespace-nowrap">
        {t(n.reason === 'declined' ? 'billing.pastDue.bar.payNow' : 'billing.pastDue.bar.details')}
      </Link>
    </div>
  )
}
