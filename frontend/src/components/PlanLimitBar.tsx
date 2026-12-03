import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { Gauge } from 'lucide-react'
import type { Me } from '../api'

// Kashier S6b — the owner's plan-limit bar, from /me's planLimitNotice (the server sends it only to an owner of a
// billing-on store): "restricted" = on Free and over one of its limits (only adds are refused — "upgrade, or choose what
// to keep"; the picker is S7); limit_80 / limit_100 = how close the store is. Same look and routes as the paid plans bar
// (Layout: never on a scan flow, never in station mode). Not dismissible; it goes when usage or the plan changes.

export default function PlanLimitBar({ me }: { me: Me | null }) {
  const { t, i18n } = useTranslation()
  const n = me?.planLimitNotice
  if (!n || me?.role !== 'owner') return null
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const what = t(`planLimits.dimension.${n.dimension}`)
  const danger = n.kind !== 'limit_80'
  return (
    <div role="status" data-testid="plan-limit-bar" data-kind={n.kind} dir={lang === 'ar' ? 'rtl' : 'ltr'}
      className={`min-[900px]:order-first flex-shrink-0 border-b ${danger ? 'border-danger/25 bg-danger/[0.08]' : 'border-trace-blue/25 bg-trace-blue/[0.08]'} ps-[18px] pe-3 max-[899px]:ps-4 py-2.5 flex items-center max-[640px]:items-start gap-3.5 max-[640px]:gap-2.5`}>
      <Gauge size={20} strokeWidth={2} aria-hidden="true"
        className={`${danger ? 'text-danger' : 'text-trace-blue'} flex-shrink-0`} />
      <p className="flex-1 min-w-0 m-0 text-small text-primary">
        <strong className="font-semibold">{t(`planLimits.bar.${n.kind}`)}</strong>{' '}
        {t('planLimits.bar.usage', { what, used: n.used, limit: n.limit })}
      </p>
      <Link to="/settings?tab=billing" data-testid="plan-limit-bar-link"
        className="flex-shrink-0 text-small font-semibold text-trace-blue hover:text-trace-blue-hover whitespace-nowrap">
        {t('planLimits.bar.upgrade')}
      </Link>
    </div>
  )
}
