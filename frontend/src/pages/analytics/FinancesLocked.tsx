import { useEffect, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import { Lock, Check } from 'lucide-react'
import { getBillingOverview, getPlanChangeStatus, type BillingOverview, type BillingPlan } from '../../api'
import { Button, Card } from '../../components/ui'
import { IntervalToggle, SUPPORT_PHONE, egp } from '../settings/billingUi'

/** The Finances pages the plan unlocks, in nav order. */
const INCLUDES = ['summary', 'revenue', 'orders', 'money', 'products', 'stock', 'delivery', 'customers'] as const
const LOCKED_PLANS: BillingPlan['code'][] = ['pro', 'max']

/**
 * Plan features (2026-12-10) — the Finances section on a plan without Analytics (Free / Plus): what it includes, the
 * Pro / Max prices and Upgrade (Settings › Billing) — or "Contact us on WhatsApp" while an upgrade can't be bought here.
 * Sends no analytics request: only GET /billing (owner, billing on) and, for an active plan, GET /billing/plan-change.
 * Upgrade is offered when a first plan can be checked out (Free / no paid plan) or an active plan can be changed now
 * (plan changes on, not dry run) — since 2026-12-11 a store without a usable saved card pays the difference on
 * Kashier's hosted page, so no card is needed. The Monthly / Yearly toggle picks the prices shown and the interval
 * Settings › Billing opens with.
 */
export default function FinancesLocked({ billing }: { billing: boolean }) {
  const { t, i18n } = useTranslation()
  const navigate = useNavigate()
  const [overview, setOverview] = useState<BillingOverview | null | undefined>(billing ? undefined : null)
  const [canChange, setCanChange] = useState(false)
  const [interval, setBillingInterval] = useState<'month' | 'year'>('month')

  useEffect(() => {
    if (!billing) return
    let cancelled = false
    getBillingOverview()
      .then(o => {
        if (cancelled) return
        setOverview(o)
        if (o.subscription.state === 'active') {
          getPlanChangeStatus()
            .then(s => { if (!cancelled) setCanChange(s !== null && !s.dryRun) })
            .catch(() => { /* WhatsApp */ })
        }
      })
      .catch(() => { if (!cancelled) setOverview(null) })
    return () => { cancelled = true }
  }, [billing])

  const state = overview?.subscription.state
  const canUpgrade = !!overview && (state === 'free' || state === 'trialing' || (state === 'active' && canChange))
  const plans = (overview?.plans ?? []).filter(p => LOCKED_PLANS.includes(p.code))
  const price = (code: BillingPlan['code'], interval: 'month' | 'year') =>
    plans.find(p => p.code === code && p.interval === interval)

  return (
    <div className="max-w-3xl mx-auto py-8 px-4" data-testid="finances-locked">
      <Card className="p-6 sm:p-8">
        <div className="flex items-center gap-3">
          <span className="inline-flex h-10 w-10 items-center justify-center rounded-full bg-primary/10 text-primary">
            <Lock size={20} aria-hidden />
          </span>
          <h1 className="text-h2 font-semibold">{t('analytics.locked.title')}</h1>
        </div>
        <p className="mt-3 text-body text-muted">{t('analytics.locked.intro')}</p>

        <ul className="mt-5 grid gap-3 sm:grid-cols-2" data-testid="finances-locked-includes">
          {INCLUDES.map(k => (
            <li key={k} className="flex gap-2">
              <Check size={18} className="mt-0.5 shrink-0 text-success" aria-hidden />
              <span>
                <span className="font-medium">{t(`analytics.pages.${k}.nav`)}</span>
                <span className="block text-small text-muted">{t(`analytics.locked.includes.${k}`)}</span>
              </span>
            </li>
          ))}
        </ul>

        {plans.length > 0 && (
          <div className="mt-6 flex justify-start" data-testid="finances-locked-interval">
            <IntervalToggle value={interval} onChange={setBillingInterval} />
          </div>
        )}
        {plans.length > 0 && (
          <div className="mt-3 grid gap-3 sm:grid-cols-2" data-testid="finances-locked-prices">
            {LOCKED_PLANS.map(code => {
              const shown = price(code, interval)
              if (!shown) return null
              return (
                <div key={code} className="rounded-xl border border-border p-4" data-testid={`finances-locked-price-${code}`}>
                  <div className="font-semibold">{t(`settings.billing.plans.${code}`)}</div>
                  <div className="text-h3 font-semibold mt-1">
                    {t(interval === 'year' ? 'analytics.locked.perYear' : 'analytics.locked.perMonth',
                      { amount: egp(shown.amountMinor, i18n.language) })}
                  </div>
                </div>
              )
            })}
          </div>
        )}

        <div className="mt-6">
          {overview === undefined ? null : canUpgrade ? (
            <span data-testid="finances-locked-upgrade">
              <Button onClick={() => navigate(interval === 'year' ? '/settings?tab=billing&interval=year#plans'
                : '/settings?tab=billing')}>{t('analytics.locked.upgrade')}</Button>
            </span>
          ) : (
            <p className="text-body" data-testid="finances-locked-whatsapp">
              {t('analytics.locked.whatsapp')}{' '}
              <span dir="ltr" className="font-semibold whitespace-nowrap">{SUPPORT_PHONE}</span>
            </p>
          )}
        </div>
      </Card>
    </div>
  )
}
