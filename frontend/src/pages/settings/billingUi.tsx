import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import type { TFunction } from 'i18next'
import { AlertCircle } from 'lucide-react'
import type { BillingPlan, BillingUsage } from '../../api'
import { Badge, Button, Modal, cn } from '../../components/ui'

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
/** `?interval=year` on the Billing URL (the Finances locked page's Yearly → Upgrade): open the plans on Yearly. */
export function requestedInterval(): 'month' | 'year' | null {
  try {
    const v = new URLSearchParams(window.location.search).get('interval')
    return v === 'year' || v === 'month' ? v : null
  } catch {
    return null
  }
}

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
          aria-label={t(`settings.billing.interval.${iv}`)}
          className={cn('h-9 px-4 rounded-[10px] text-small font-semibold transition-colors inline-flex items-center justify-center gap-1.5',
            value === iv ? 'bg-surface text-primary shadow-e1' : 'text-muted hover:text-primary')}>
          {t(`settings.billing.interval.${iv}`)}
          {iv === 'year' && (
            <span className="text-caption font-semibold text-success whitespace-nowrap" data-testid="interval-year-saving">
              {t('settings.billing.twoMonthsFree')}
            </span>
          )}
        </button>
      ))}
    </div>
  )
}

// ── Plan fit (paid plan gate, 2026-12-10) ───────────────────────────────────

export type FitDim = 'users' | 'locations' | 'pieces'
type Limits = { pieces: number | null; users: number | null; locations: number | null }
/** What the store has today (GET /billing usage, or the gate's counts). */
export type StoreCounts = Record<FitDim, number>

/** The limits a plan misses for this store, with what the store has (empty = it fits). */
export function planMisses(limits: Limits, counts: StoreCounts): { dim: FitDim; used: number }[] {
  return (['users', 'locations', 'pieces'] as const)
    .filter(d => limits[d] != null && counts[d] > (limits[d] as number))
    .map(d => ({ dim: d, used: counts[d] }))
}

/** The smallest paid plan (Plus < Pro < Max) that fits; null when none does. */
export function smallestFitting<P extends { code: string; limits: Limits }>(plans: P[], counts: StoreCounts): P | null {
  const sorted = [...plans].filter(p => PAID.includes(p.code as BillingPlan['code']))
    .sort((a, b) => PAID.indexOf(a.code as BillingPlan['code']) - PAID.indexOf(b.code as BillingPlan['code']))
  return sorted.find(p => planMisses(p.limits, counts).length === 0) ?? null
}

/** GET /billing usage → the store's counts (null when there's no usage block). */
export function countsFromUsage(usage?: BillingUsage | null): StoreCounts | null {
  if (!usage) return null
  return { users: usage.users.used, locations: usage.locations.used, pieces: usage.pieces.used }
}

/** "3 users, 2 locations" — only the limits a plan misses. */
export function missesText(misses: { dim: FitDim; used: number }[], t: TFunction) {
  return misses.map(m => t(`settings.billing.fit.have.${m.dim}`, { count: m.used })).join(t('settings.billing.fit.sep'))
}

/**
 * "1 user", "2 locations", "unlimited pieces" — THE plan-limit phrase, with plural forms (EN one / other, AR zero …
 * other). Every place that lists plan limits builds its counts through this (2026-12-11: no more "1 locations").
 */
export function countText(dim: FitDim, n: number | null | undefined, t: TFunction): string {
  if (n == null) {
    return t(`settings.billing.count.unlimited${dim.charAt(0).toUpperCase()}${dim.slice(1)}`)
  }
  return t(`settings.billing.count.${dim}`, { count: n })
}

/** The three phrases for a plan's limits (or a store's counts), ready for a template. */
export function countTexts(c: { users: number | null | undefined; locations: number | null | undefined;
                                pieces: number | null | undefined }, t: TFunction) {
  return { users: countText('users', c.users, t), locations: countText('locations', c.locations, t),
           pieces: countText('pieces', c.pieces, t) }
}

/**
 * Before Kashier's hosted page opens for an upgrade (2026-12-11, no usable saved card): "You'll pay EGP X now for the
 * rest of this period. Your renewal date stays <date>." — or the yearly equivalent for monthly → yearly.
 */
export function hostedUpgradeText(q: { chargeMinor: number; creditMinor?: number; newCycle?: boolean; renewsAt?: string;
                                       periodEnd: string }, t: TFunction, lang: string) {
  const amount = egp(q.chargeMinor, lang)
  const date = cairoDate(q.renewsAt ?? q.periodEnd, lang === 'ar' ? 'ar' : 'en')
  const lead = q.newCycle
    ? t('settings.billing.change.upgradeHostedYearly', { amount, credit: egp(q.creditMinor ?? 0, lang), date })
    : t('settings.billing.change.upgradeHosted', { amount, date })
  return `${lead} ${t('settings.billing.change.upgradeHostedNote')}`
}

/** "1,000 pieces, 2 users and 1 location" — a plan's limits for the confirm dialog. */
export function limitsText(limits: Limits, t: TFunction) {
  return t('settings.billing.fit.limits', countTexts(limits, t))
}

/** A plan card's fit line: "Fits your store" (the smallest fitting plan) or "Doesn't fit your store — you have …". */
export function FitNote({ plan, counts, smallest, testId }: {
  plan: { code: string; limits: Limits }
  counts: StoreCounts | null
  smallest: string | null
  testId: string
}) {
  const { t } = useTranslation()
  if (!counts) return null
  const misses = planMisses(plan.limits, counts)
  if (misses.length > 0) {
    return (
      <p className="text-caption text-danger font-medium" data-testid={`${testId}-nofit`}>
        {t('settings.billing.fit.doesntFit', { have: missesText(misses, t) })}
      </p>
    )
  }
  if (plan.code === smallest) return <span data-testid={`${testId}-fits`}><Badge tone="success" label={t('settings.billing.fit.fits')} /></span>
  return null
}

/**
 * Choosing a plan that doesn't fit: "<Plan> allows <limits>. After paying you'll choose what to keep; the rest is
 * put aside." → "Choose <fitting plan> instead" (when one fits) / "Continue with <Plan>".
 */
export function FitConfirmDialog<P extends { code: string; limits: Limits }>({ plan, fitting, onFitting, onContinue, onClose }: {
  plan: P
  fitting: P | null
  onFitting: (p: P) => void
  onContinue: (p: P) => void
  onClose: () => void
}) {
  const { t } = useTranslation()
  const name = (c: string) => t(`settings.billing.plans.${c}`, { defaultValue: c })
  return (
    <Modal title={t('settings.billing.fit.dialogTitle', { plan: name(plan.code) })} onClose={onClose}>
      <div className="flex flex-col gap-4" data-testid="plan-fit-confirm">
        <p className="text-small text-primary">
          {t('settings.billing.fit.dialogBody', { plan: name(plan.code), limits: limitsText(plan.limits, t) })}
        </p>
        <div className="flex flex-wrap justify-end gap-2">
          {fitting && (
            <span data-testid="plan-fit-choose-fitting">
              <Button variant="primary" onClick={() => onFitting(fitting)}>
                {t('settings.billing.fit.chooseInstead', { plan: name(fitting.code) })}
              </Button>
            </span>
          )}
          <span data-testid="plan-fit-continue">
            <Button variant="secondary" onClick={() => onContinue(plan)}>
              {t('settings.billing.fit.continueWith', { plan: name(plan.code) })}
            </Button>
          </span>
        </div>
      </div>
    </Modal>
  )
}

/** One paid plan. `marker`: the outlined "Your plan" / "On trial now" card; `action`: its button (or "Current"). */
export function PlanCard({ plan, marker, action, testId, fit }: {
  plan: BillingPlan
  marker?: string
  /** Paid plan gate: the store's counts + the smallest fitting plan → "Fits your store" / "Doesn't fit…". */
  fit?: { counts: StoreCounts | null; smallest: string | null }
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
      {fit && <FitNote plan={plan} counts={fit.counts} smallest={fit.smallest} testId={testId} />}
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
