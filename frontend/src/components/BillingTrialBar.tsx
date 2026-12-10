import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { Sparkles, X } from 'lucide-react'
import { recordBillingTrialBarDismissed, type BillingTrial, type Me } from '../api'
import { formatPaidDate } from './PaidPlansAnnouncement'

// Kashier S8 — the free Max trial bar, from /me's billingTrial (the server sends it to the owner and managers while the
// trial runs; never to a worker). "Your free Max trial runs until the end of {lastDay}. From {paidStartDate} you'll be
// on Free unless you choose a plan." The owner gets "Choose a plan" (Settings › Billing); a manager doesn't. Dismissible
// per user (recorded on the server); it comes back 7, 3 and 1 days before the trial ends. Same look and routes as the
// paid plans bar (Layout: never on a scan flow, never in station mode).

type OnUpdate = (next: BillingTrial) => void

export default function BillingTrialBar({ me, onUpdate }: { me: Me | null; onUpdate: OnUpdate }) {
  const { t, i18n } = useTranslation()
  const [hidden, setHidden] = useState(false)
  const trial = me?.billingTrial
  if (!trial || !trial.showBar || hidden) return null
  if (me?.role !== 'owner' && me?.role !== 'manager') return null
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const lastDay = formatPaidDate(trial.lastDay, lang)
  const from = formatPaidDate(trial.paidStartDate, lang)

  function dismiss() {
    setHidden(true)   // gone now; the server keeps it gone on every device until a return day
    recordBillingTrialBarDismissed().then(onUpdate).catch(() => { /* it may show again next load */ })
  }

  return (
    <div role="status" data-testid="billing-trial-bar" dir={lang === 'ar' ? 'rtl' : 'ltr'}
      className="min-[900px]:order-first flex-shrink-0 border-b border-trace-blue/25 bg-trace-blue/[0.08] ps-[18px] pe-3 max-[899px]:ps-4 max-[899px]:pe-1 py-2.5 flex items-center max-[640px]:items-start gap-3.5 max-[640px]:gap-2.5">
      <Sparkles size={20} strokeWidth={2} aria-hidden="true"
        className="text-trace-blue flex-shrink-0 max-[640px]:mt-0.5 max-[640px]:w-[18px] max-[640px]:h-[18px]" />
      <p className="flex-1 min-w-0 m-0 text-small text-primary">
        <strong className="font-semibold">{t('billingTrial.bar.lead', { date: lastDay })}</strong>{' '}
        {t('billingTrial.bar.rest', { date: from })}
      </p>
      {trial.canChoosePlan && me?.role === 'owner' && (
        <Link to="/settings?tab=billing" data-testid="billing-trial-bar-link"
          className="flex-shrink-0 text-small font-semibold text-trace-blue hover:text-trace-blue-hover whitespace-nowrap">
          {t('billingTrial.bar.choose')}
        </Link>
      )}
      <button type="button" onClick={dismiss} aria-label={t('billingTrial.bar.dismiss')} data-testid="billing-trial-bar-dismiss"
        className="flex-shrink-0 w-8 h-8 max-[640px]:w-11 max-[640px]:h-11 max-[640px]:-mt-2.5 rounded-lg flex items-center justify-center text-muted hover:text-primary hover:bg-trace-blue/10 transition-colors">
        <X size={16} strokeWidth={2} />
      </button>
    </div>
  )
}

/**
 * Kashier S8 — ONE bar at a time (approved priority): failed payment > Free plan gate's Shopify date (2026-12-10) >
 * paid-start day (2026-12-09) > plan limit > trial > paid plans announcement. Each bar still decides for itself whether it has anything to show; this only says which one
 * may try.
 */
export type BillingBarKind = 'pastDue' | 'freeGate' | 'paidStartDay' | 'planLimit' | 'trial' | 'announcement' | null

export function billingBarFor(me: Me | null): BillingBarKind {
  if (!me) return null
  if (me.billingNotice && me.role === 'owner') return 'pastDue'
  if (me.freeGate?.state === 'scheduled' && (me.role === 'owner' || me.role === 'manager')) return 'freeGate'
  if (me.paidStartDay && (me.role === 'owner' || me.role === 'manager')) return 'paidStartDay'
  if (me.planLimitNotice && me.role === 'owner') return 'planLimit'
  if (me.billingTrial && me.billingTrial.showBar && (me.role === 'owner' || me.role === 'manager')) return 'trial'
  if (me.paidPlansAnnouncement && me.paidPlansAnnouncement.showBar) return 'announcement'
  return null
}
