import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { AlertCircle } from 'lucide-react'
import type { BillingPlan, BillingUsage } from '../../api'
import { Badge, Button, cn } from '../../components/ui'

/** Traced support on WhatsApp — the plan-change notes (changes off, upgrades soon). */
export const SUPPORT_PHONE = '+20 122 165 0074'

// Settings › Billing restyle (design "Traced — Settings › Billing restyle", boards Main / PastDue / Trial / Scheduled /
// Mobile). Presentation pieces shared by BillingTab, PlanChangePanel, KeepPanel and PaymentHistory — no data, no rules:
// every value comes from the caller.

export const PAID: BillingPlan['code'][] = ['plus', 'pro', 'max']

/** Whole EGP, no decimals, locale digits (ar-EG → Arabic-Indic). Every amount on the tab goes through this. */
export function egp(amountMinor: number, lang: string) {
  return new Intl.NumberFormat(lang.startsWith('ar') ? 'ar-EG' : 'en-EG', { maximumFractionDigits: 0 })
    .format(amountMinor / 100)
}

/** A day on the tab: Cairo time zone, long month ("5 January 2027"); ar-EG digits like the rest of the tab. */
export function cairoDate(iso: string, lang: string, withYear = true) {
  return new Intl.DateTimeFormat(lang.startsWith('ar') ? 'ar-EG' : 'en-GB', {
    day: 'numeric', month: 'long', ...(withYear ? { year: 'numeric' } : {}), timeZone: 'Africa/Cairo',
  }).format(new Date(iso))
}

/** The ONE error look on the tab (load, past due, plan change, keep, history, payment method). */
export function BillingError({ children, testId, className }: { children: ReactNode; testId?: string; className?: string }) {
  return (
    <div role="alert" data-testid={testId}
      className={cn('flex items-start gap-2 rounded-xl border border-danger/25 bg-danger/[0.06] px-3 py-2 text-small text-danger font-medium', className)}>
      <AlertCircle size={16} strokeWidth={2} aria-hidden="true" className="flex-shrink-0 mt-0.5" />
      <span className="min-w-0">{children}</span>
    </div>
  )
}

/** Section card (rounded, white, line border). */
export function BillingCard({ children, className, ...rest }: React.HTMLAttributes<HTMLElement> & { children: ReactNode }) {
  return (
    <section {...rest} className={cn('rounded-2xl border border-line bg-surface', className)}>
      {children}
    </section>
  )
}

/** Monthly / Yearly — a radiogroup (role "radio" per option), shared by Subscribe and Change plan. */
export function IntervalToggle({ value, onChange, className }: {
  value: 'month' | 'year'
  onChange: (v: 'month' | 'year') => void
  className?: string
}) {
  const { t } = useTranslation()
  return (
    <div role="radiogroup" aria-label={t('settings.billing.intervalLabel')}
      className={cn('inline-grid grid-cols-2 rounded-xl bg-elevated p-[3px] max-sm:w-full', className)}>
      {(['month', 'year'] as const).map(iv => (
        <button key={iv} type="button" role="radio" aria-checked={value === iv} onClick={() => onChange(iv)}
          className={cn('h-9 px-4 rounded-[10px] text-small font-semibold transition-colors',
            value === iv ? 'bg-surface text-primary shadow-e1' : 'text-muted hover:text-primary')}>
          {t(`settings.billing.interval.${iv}`)}
        </button>
      ))}
    </div>
  )
}

/** One paid plan. `marker`: the outlined "Your plan" / "On trial now" card; `action`: its button (or "Current"). */
export function PlanCard({ plan, marker, action, testId }: {
  plan: BillingPlan
  marker?: string
  action: { label: string; variant?: 'primary' | 'secondary'; onClick?: () => void; loading?: boolean; disabled?: boolean } | 'current'
  testId: string
}) {
  const { t, i18n } = useTranslation()
  const name = t(`settings.billing.plans.${plan.code}`, { defaultValue: plan.code })
  const features = [
    plan.limits.pieces == null ? t('settings.billing.unlimitedPieces') : t('settings.billing.pieces', { count: plan.limits.pieces }),
    plan.limits.users == null ? t('settings.billing.unlimitedUsers') : t('settings.billing.users', { count: plan.limits.users }),
    plan.limits.locations == null ? t('settings.billing.unlimitedLocations') : t('settings.billing.locations', { count: plan.limits.locations }),
    ...(plan.features.analytics ? [t('settings.billing.analytics')] : []),
    ...(plan.features.bazar_pos ? [t('settings.billing.bazar')] : []),
  ]
  return (
    <div data-testid={testId}
      className={cn('rounded-2xl bg-surface p-5 max-sm:p-4 flex flex-col gap-3.5 max-sm:gap-2.5',
        marker ? 'border-2 border-trace-blue' : 'border border-line')}>
      <div className="flex flex-col gap-1.5 sm:gap-1.5 max-sm:flex-row max-sm:items-baseline max-sm:justify-between">
        <div className="flex items-center justify-between gap-2">
          <h4 className="text-body font-semibold text-primary">{name}</h4>
          {marker && <Badge tone="info" label={marker} />}
        </div>
        <p className="text-primary">
          <span className="text-[26px] max-sm:text-[18px] font-bold leading-tight">
            {t('settings.billing.price', { amount: egp(plan.amountMinor, i18n.language) })}
          </span>
          <span className="text-small text-muted"> / {t(`settings.billing.per.${plan.interval}`)}</span>
        </p>
      </div>
      <ul className="flex-1 flex flex-col gap-2 text-small text-primary/80 max-sm:hidden">
        {features.map(f => <li key={f}>{f}</li>)}
      </ul>
      <p className="sm:hidden text-small text-primary/80">{features.join(' · ')}</p>
      {action === 'current' ? (
        <Button variant="secondary" disabled className="w-full">{t('settings.billing.change.current')}</Button>
      ) : (
        <Button variant={action.variant ?? 'primary'} onClick={action.onClick} loading={action.loading}
          disabled={action.disabled} className="w-full">
          {action.label}
        </Button>
      )}
    </div>
  )
}

/** Pieces / users / locations inside the plan card: 3 columns (1 on mobile); "At your limit" / "N over your plan". */
export function UsageGrid({ usage }: { usage: BillingUsage }) {
  const { t } = useTranslation()
  return (
    <div className="grid grid-cols-3 max-sm:grid-cols-1 gap-5 max-sm:gap-3.5 border-t border-line pt-5"
      data-testid="billing-usage" aria-label={t('planLimits.usage.title')} role="group">
      {(['pieces', 'users', 'locations'] as const).map(dim => {
        const { used, limit } = usage[dim]
        const pct = limit == null ? 0 : limit === 0 ? 100 : Math.min(100, Math.round(used * 100 / limit))
        const over = limit != null && used > limit
        const atLimit = limit != null && used === limit
        return (
          <div key={dim} className="flex flex-col gap-2" data-testid={`billing-usage-${dim}`}>
            <div className="flex justify-between gap-2 text-small">
              <span className="text-primary/80">{t(`planLimits.dimension.${dim}`)}</span>
              <span className={cn('font-semibold tabular-nums', over ? 'text-danger' : 'text-primary')}>
                {limit == null ? t('planLimits.usage.unlimited', { used }) : t('planLimits.usage.of', { used, limit })}
              </span>
            </div>
            {limit != null && (
              <div className="h-1.5 rounded-full bg-line overflow-hidden" role="progressbar"
                aria-valuemin={0} aria-valuemax={limit} aria-valuenow={used}
                aria-label={t(`planLimits.dimension.${dim}`)}>
                <div className={cn('h-full rounded-full', pct >= 100 ? 'bg-danger' : pct >= 80 ? 'bg-warning' : 'bg-trace-blue')}
                  style={{ width: `${pct}%` }} />
              </div>
            )}
            {atLimit && <span className="text-caption text-warning-text" data-testid={`billing-usage-${dim}-note`}>{t('planLimits.usage.atLimit')}</span>}
            {over && (
              <span className="text-caption text-danger" data-testid={`billing-usage-${dim}-note`}>
                {t('planLimits.usage.over', { count: used - limit })}
              </span>
            )}
          </div>
        )
      })}
    </div>
  )
}

/** Billing exemption (TRACED_BILLING_EXEMPT_TENANTS): the whole Billing tab — no plans, no checkout. */
export function ComplimentaryBillingCard() {
  const { t } = useTranslation()
  return (
    <BillingCard data-testid="billing-complimentary">
      <h2 className="text-body font-semibold text-primary">{t('settings.billing.complimentary.title')}</h2>
      <p className="mt-1 text-small text-muted">{t('settings.billing.complimentary.body')}</p>
    </BillingCard>
  )
}
