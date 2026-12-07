import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { Gauge } from 'lucide-react'
import { getKeepView, type Me } from '../api'

// Kashier S6b — the owner's plan-limit bar, from /me's planLimitNotice (the server sends it only to an owner of a
// billing-on store): "restricted" = on Free and over its limits (only adds are refused); limit_80 / limit_100 = how
// close the store is. Same look and routes as the paid plans bar (Layout: never on a scan flow, never in station mode).
// Not dismissible; it goes when usage or the plan changes.
//
// Restyle (2026-12-07): "restricted" lists EVERY dimension over (/me's `over`), and offers "Choose what to keep"
// (only while /billing/keep has a pending boundary → #keep) next to "Upgrade" (→ #plans).

export default function PlanLimitBar({ me }: { me: Me | null }) {
  const { t, i18n } = useTranslation()
  const n = me?.planLimitNotice
  const show = !!n && me?.role === 'owner'
  const restricted = show && n!.kind === 'restricted'
  const [keepPending, setKeepPending] = useState(false)

  useEffect(() => {
    if (!restricted) { setKeepPending(false); return }
    let live = true
    getKeepView().then(v => { if (live) setKeepPending(!!v?.boundary) }).catch(() => { if (live) setKeepPending(false) })
    return () => { live = false }
  }, [restricted])

  if (!show) return null
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const danger = n!.kind !== 'limit_80'
  const plan = t(`settings.billing.plans.${n!.planCode ?? 'free'}`, { defaultValue: n!.planCode ?? 'free' })
  const over = n!.over && n!.over.length > 0 ? n!.over : [{ dimension: n!.dimension, used: n!.used, limit: n!.limit }]
  return (
    <div role="status" data-testid="plan-limit-bar" data-kind={n!.kind} dir={lang === 'ar' ? 'rtl' : 'ltr'}
      className={`min-[900px]:order-first flex-shrink-0 border-b ${danger ? 'border-danger/25 bg-danger/[0.08]' : 'border-trace-blue/25 bg-trace-blue/[0.08]'} ps-[18px] pe-3 max-[899px]:ps-4 py-2.5 flex items-center max-[640px]:flex-wrap max-[640px]:items-start gap-3.5 max-[640px]:gap-2.5`}>
      <Gauge size={20} strokeWidth={2} aria-hidden="true"
        className={`${danger ? 'text-danger' : 'text-trace-blue'} flex-shrink-0`} />
      {restricted ? (
        <p className="flex-1 min-w-0 m-0 text-small text-primary">
          <strong className="font-semibold">{t('planLimits.bar.restrictedTitle', { plan })}</strong>{' '}
          <span data-testid="plan-limit-bar-dims">
            {over.map(o => `${t(`planLimits.dimension.${o.dimension}`)} ${t('planLimits.usage.of', { used: o.used, limit: o.limit })}`)
              .join(' · ')}
          </span>
          {'. '}
          {t('planLimits.bar.restrictedHint')}
        </p>
      ) : (
        <p className="flex-1 min-w-0 m-0 text-small text-primary">
          <strong className="font-semibold">{t(`planLimits.bar.${n!.kind}`)}</strong>{' '}
          {t('planLimits.bar.usage', { what: t(`planLimits.dimension.${n!.dimension}`), used: n!.used, limit: n!.limit })}
        </p>
      )}
      {restricted ? (
        <div className="flex items-center gap-3 flex-shrink-0 max-[640px]:w-full max-[640px]:ps-[34px]">
          {keepPending && (
            <Link to="/settings?tab=billing#keep" data-testid="plan-limit-bar-keep"
              className="text-small font-semibold text-danger hover:underline whitespace-nowrap">
              {t('planLimits.bar.keep')}
            </Link>
          )}
          <Link to="/settings?tab=billing#plans" data-testid="plan-limit-bar-link"
            className="inline-flex items-center h-8 px-3.5 rounded-lg bg-danger text-white text-small font-semibold hover:bg-danger/90 whitespace-nowrap">
            {t('planLimits.bar.upgrade')}
          </Link>
        </div>
      ) : (
        <Link to="/settings?tab=billing" data-testid="plan-limit-bar-link"
          className="flex-shrink-0 text-small font-semibold text-trace-blue hover:text-trace-blue-hover whitespace-nowrap">
          {t('planLimits.bar.upgrade')}
        </Link>
      )}
    </div>
  )
}
