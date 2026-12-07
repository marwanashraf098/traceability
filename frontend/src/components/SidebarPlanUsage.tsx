import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import type { Me } from '../api'
import { cn } from './ui'

// Billing restyle (2026-12-07, design board "SidebarUsage") — the pieces card at the bottom of the dark sidebar, above
// the user. Owners and managers only, and only while /me carries planUsage (billing applies to the store — the server
// leaves it out otherwise). Pieces only: users and locations stay on Settings › Billing and in the over-limit bar.
// The whole card is one link to Settings › Billing; on the collapsed rail a 44 px ring with the percentage.

const HREF = '/settings?tab=billing'

export default function SidebarPlanUsage({ me, collapsed, tipProps }: {
  me: Me | null
  collapsed: boolean
  tipProps?: (label: string) => Record<string, unknown>
}) {
  const { t, i18n } = useTranslation()
  const u = me?.planUsage
  if (!u || (me?.role !== 'owner' && me?.role !== 'manager')) return null
  const num = (n: number) => new Intl.NumberFormat(i18n.language === 'ar' ? 'ar-EG' : 'en-US').format(n)

  const trial = u.state === 'trial'
  const { used, limit } = u.pieces
  const pct = limit == null ? null : limit === 0 ? 100 : Math.round(used * 100 / limit)
  const tone = pct == null ? 'none' : pct >= 100 ? 'red' : pct >= 80 ? 'amber' : 'blue'
  const plan = u.planCode ? t(`settings.billing.plans.${u.planCode}`, { defaultValue: u.planCode }) : null

  const header = trial ? t('planUsage.trialHeader', { plan: plan ?? 'Max' })
    : plan ? t('planUsage.planHeader', { plan }) : t('planUsage.noPlanHeader')
  const right = trial && u.trialDaysLeft != null ? t('planUsage.daysLeft', { count: u.trialDaysLeft })
    : tone === 'red' ? t('planUsage.limitReached') : tone === 'amber' ? `${num(pct!)}%` : null
  const cta = tone === 'red' ? t('planUsage.upgrade') : tone === 'amber' ? t('planUsage.seePlans')
    : trial ? t('planUsage.choosePlan') : null
  const label = trial ? t('planUsage.aria.trial', { plan: plan ?? 'Max', count: u.trialDaysLeft ?? 0 })
    : tone === 'red' ? t('planUsage.aria.reached', { plan: plan ?? '' })
    : tone === 'amber' ? t('planUsage.aria.near', { plan: plan ?? '' })
    : t('planUsage.aria.normal', { plan: plan ?? header })
  const valueColor = tone === 'red' ? 'text-[#f5a3a3]' : tone === 'amber' ? 'text-[#fcd34d]' : 'text-[#e5e7eb]'
  const barColor = tone === 'red' ? 'bg-[#ef4444]' : tone === 'amber' ? 'bg-[#f59e0b]' : 'bg-[#4f7cf0]'
  const ringColor = tone === 'red' ? '#ef4444' : tone === 'amber' ? '#f59e0b' : '#4f7cf0'

  return (
    <>
      <Link to={HREF} aria-label={label} data-testid="sidebar-plan-usage" data-tone={tone}
        className={cn('block mx-3 my-2.5 p-3.5 rounded-xl bg-[#1b1f2a] border border-[#2a2f3b] hover:border-[#3a4150] no-underline',
          'focus-visible:outline focus-visible:outline-2 focus-visible:outline-trace-blue',
          collapsed && 'min-[900px]:hidden')}>
        <span className="flex justify-between items-center gap-2 mb-2.5">
          <span className="text-[13px] font-semibold text-white truncate">{header}</span>
          {right && (
            <span className={cn('text-[12px] font-semibold whitespace-nowrap',
              trial ? 'text-[#c9d6f7]' : valueColor)} data-testid="sidebar-plan-usage-right">{right}</span>
          )}
        </span>
        <span className="flex justify-between text-[12px] text-[#9aa1ad] mb-1.5">
          <span>{t('planUsage.pieces')}</span>
          <span className={valueColor} dir="ltr" data-testid="sidebar-plan-usage-count">
            {limit == null ? t('planUsage.unlimited', { used: num(used) }) : `${num(used)} / ${num(limit)}`}
          </span>
        </span>
        {limit != null && (
          <span className="block h-1 rounded-full bg-[#2a2f3b] overflow-hidden" role="progressbar"
            aria-label={t('planUsage.pieces')} aria-valuemin={0} aria-valuemax={limit} aria-valuenow={used}>
            <span className={cn('block h-full', barColor)} style={{ width: `${Math.min(100, pct!)}%` }} />
          </span>
        )}
        {cta && <span className="block mt-3 text-[13px] font-semibold text-[#8fb0ff]">{cta}</span>}
      </Link>
      {collapsed && pct != null && (
        <Link to={HREF} aria-label={t('planUsage.aria.ring', { pct: num(pct) })} data-testid="sidebar-plan-usage-ring"
          {...(tipProps ? tipProps(label) : {})}
          className="hidden min-[900px]:grid place-items-center w-11 h-11 rounded-full mx-auto my-2.5 no-underline"
          style={{ background: `conic-gradient(${ringColor} 0 ${Math.min(100, pct)}%, #2a2f3b ${Math.min(100, pct)}% 100%)` }}>
          <span className="w-[34px] h-[34px] rounded-full bg-sidebar text-white text-[11px] font-semibold grid place-items-center" dir="ltr">
            {num(pct)}%
          </span>
        </Link>
      )}
    </>
  )
}
