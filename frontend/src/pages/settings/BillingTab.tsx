import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { BillingOverview, BillingPlan, BillingUsage, PlanChangeStatus, ServerMessageError, getBillingOverview,
  getPlanChangeStatus, isKashierPaymentUrl, payNowAnotherCard, payNowSavedCard, startCheckout } from '../../api'
import { downgradeTimeText } from '../../components/BillingPastDueBar'
import { formatPaidDate } from '../../components/PaidPlansAnnouncement'
import { Button, Skeleton, cn } from '../../components/ui'
import PaymentHistory from './PaymentHistory'
import PlanChangePanel from './PlanChangePanel'
import KeepPanel from './KeepPanel'
import PaymentMethodCard from './PaymentMethodCard'

// Kashier billing S4 — Settings › Billing (owner only; the tab exists only while billing is on for the store).
// Current plan + the paid plans + Subscribe. Subscribe asks the server for a Kashier hosted page and leaves for it
// (full-page redirect); the price is always the server's. S7a: an active subscription changes plan in PlanChangePanel
// (shown only while the server's plan-change endpoints answer).

const PAID: BillingPlan['code'][] = ['plus', 'pro', 'max']

export function egp(amountMinor: number, lang: string) {
  return new Intl.NumberFormat(lang.startsWith('ar') ? 'ar-EG' : 'en-EG', { maximumFractionDigits: 0 })
    .format(amountMinor / 100)
}

export default function BillingTab() {
  const { t, i18n } = useTranslation()
  const [data, setData] = useState<BillingOverview | null>(null)
  const [loadError, setLoadError] = useState(false)
  const [interval, setBillingInterval] = useState<'month' | 'year'>('month')
  const [busy, setBusy] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  // Pay now / Use another card errors show inside the past-due panel, next to their buttons (2026-12-05: a failed
  // "Use another card" showed at the bottom of the tab and went unseen); every other error stays at the bottom.
  const [errorInPastDue, setErrorInPastDue] = useState(false)

  // S7a — null while plan changes are off (404) or not loaded.
  const [planChange, setPlanChange] = useState<PlanChangeStatus | null>(null)

  useEffect(() => {
    getBillingOverview().then(d => setData(d)).catch(() => setLoadError(true))
    getPlanChangeStatus().then(s => setPlanChange(s)).catch(() => setPlanChange(null))
  }, [])

  const [payMsg, setPayMsg] = useState<string | null>(null)

  function reload() {
    getBillingOverview().then(d => setData(d)).catch(() => setLoadError(true))
    getPlanChangeStatus().then(s => setPlanChange(s)).catch(() => setPlanChange(null))
  }

  // S6a — "Pay now" on the saved card: one charge of the declined renewal.
  async function payNow() {
    setBusy('pay-now')
    setError(null)
    setPayMsg(null)
    try {
      const r = await payNowSavedCard()
      setPayMsg(t(`billing.pastDue.result.${r.status}`))
      reload()
    } catch (e) {
      setError(e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('billing.pastDue.payError'))
      setErrorInPastDue(true)
      reload()
    } finally {
      setBusy(null)
    }
  }

  // S6a — "Use another card": Kashier's hosted page for the declined renewal (the new card replaces the saved one).
  async function anotherCard() {
    setBusy('another-card')
    setError(null)
    setPayMsg(null)
    try {
      const r = await payNowAnotherCard()
      if (!isKashierPaymentUrl(r.redirectUrl)) throw new Error('bad_redirect')
      window.location.assign(r.redirectUrl)
    } catch (e) {
      setError(e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('settings.billing.startError'))
      setErrorInPastDue(true)
      setBusy(null)
    }
  }

  async function subscribe(code: string) {
    setBusy(code)
    setError(null)
    setErrorInPastDue(false)
    try {
      const r = await startCheckout(code, interval)
      if (!isKashierPaymentUrl(r.redirectUrl)) throw new Error('bad_redirect')
      window.location.assign(r.redirectUrl)
    } catch (e) {
      setError(e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('settings.billing.startError'))
      setBusy(null)
    }
  }

  const sub = data?.subscription
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const paid = sub?.state === 'active' || sub?.state === 'past_due'
  const plans = (data?.plans ?? []).filter(p => p.interval === interval && PAID.includes(p.code))
    .sort((a, b) => PAID.indexOf(a.code) - PAID.indexOf(b.code))

  return (
    <div className="space-y-5 max-w-4xl" data-testid="billing-settings">
      <div>
        <h2 className="text-h3 text-primary">{t('settings.billing.title')}</h2>
        <p className="text-small text-muted mt-1">{t('settings.billing.subtitle')}</p>
      </div>

      {loadError && (
        <div role="alert" className="text-small text-danger bg-danger/10 border border-danger/25 rounded px-3 py-2">
          {t('settings.billing.loadError')}
        </div>
      )}
      {!data && !loadError && <Skeleton className="h-40 rounded-2xl" />}

      {data && sub && (
        <>
          <div className="rounded-2xl border border-line bg-surface px-4 py-3" data-testid="billing-current">
            <p className="text-caption uppercase tracking-wider text-muted">{t('settings.billing.currentPlan')}</p>
            <p className="text-body font-semibold text-primary mt-0.5">
              {t(`settings.billing.plans.${sub.planCode}`, { defaultValue: sub.planCode })}
              {sub.state === 'trialing' && <span className="text-muted font-normal"> · {t('settings.billing.trial')}</span>}
              {paid && sub.interval && <span className="text-muted font-normal"> · {t(`settings.billing.interval.${sub.interval}`)}</span>}
            </p>
            {paid && sub.currentPeriodEnd && (
              <p className="text-small text-muted mt-0.5">
                {t('settings.billing.renews', { date: new Date(sub.currentPeriodEnd).toLocaleDateString(
                  i18n.language === 'ar' ? 'ar-EG' : 'en-GB', { day: 'numeric', month: 'short', year: 'numeric' }) })}
              </p>
            )}
          </div>

          {/* Kashier S8 — the free trial / no trial / before paid start (absent while the trial switch is off). */}
          {data.trial && (
            <div className="rounded-2xl border border-trace-blue/25 bg-trace-blue/[0.06] px-4 py-3" data-testid="billing-trial">
              <p className="text-small text-primary">
                {t('billingTrial.panel.runs', { date: formatPaidDate(data.trial.lastDay, lang) })}{' '}
                {t('billingTrial.panel.then', { date: formatPaidDate(data.trial.paidStartDate, lang) })}
              </p>
              <p className="text-caption text-muted mt-1">
                {t('billingTrial.panel.payNow', { count: data.trial.daysLeft })}
              </p>
            </div>
          )}
          {data.noTrial === 'shop_already_claimed' && (
            <p className="text-small text-muted" data-testid="billing-no-trial">{t('billingTrial.panel.noTrial')}</p>
          )}
          {data.beforePaidStart && (
            <p className="text-small text-muted" data-testid="billing-before-paid-start">
              {t('billingTrial.panel.beforePaidStart', { date: formatPaidDate(data.beforePaidStart.paidStartDate, lang) })}
            </p>
          )}

          {data.usage && <UsageBars usage={data.usage} />}

          {data.pastDue && (
            <div role="alert" className="rounded-2xl border border-danger/30 bg-danger/[0.06] px-4 py-3 space-y-2"
              data-testid="billing-past-due">
              <p className="text-body font-semibold text-primary">
                {t(data.pastDue.reason === 'declined' ? 'billing.pastDue.panel.titleDeclined' : 'billing.pastDue.panel.titleOther')}
              </p>
              <p className="text-small text-primary" data-testid="billing-past-due-when">
                {t('billing.pastDue.panel.when', { when: downgradeTimeText(data.pastDue.downgradeAt, i18n.language === 'ar' ? 'ar' : 'en') })}
              </p>
              {data.pastDue.amountMinor != null && (
                <p className="text-small text-muted">
                  {t('billing.pastDue.panel.amount', { amount: egp(data.pastDue.amountMinor, i18n.language) })}
                  {data.pastDue.card?.last4 && <span dir="ltr"> · {(data.pastDue.card.brand ?? t('settings.billing.history.cardFallback'))} •••• {data.pastDue.card.last4}</span>}
                </p>
              )}
              {data.pastDue.reason !== 'declined' && (
                <p className="text-small text-muted">{t('billing.pastDue.panel.contact')}</p>
              )}
              {data.pastDue.processing && (
                <p role="status" className="text-small text-muted">{t('billing.pastDue.panel.processing')}</p>
              )}
              {data.pastDue.canPay && !data.pastDue.processing && (
                <div className="flex flex-wrap gap-2 pt-1">
                  {data.pastDue.card && (data.pastDue.savedCardTriesLeft ?? 0) > 0 && (
                    <span data-testid="billing-pay-now">
                      <Button onClick={payNow} loading={busy === 'pay-now'} disabled={busy !== null}>
                        {t('billing.pastDue.panel.payNow')}
                      </Button>
                    </span>
                  )}
                  <span data-testid="billing-another-card">
                    <Button variant="secondary" onClick={anotherCard} loading={busy === 'another-card'} disabled={busy !== null}>
                      {t('billing.pastDue.panel.anotherCard')}
                    </Button>
                  </span>
                </div>
              )}
              {error && errorInPastDue && (
                <p className="text-small text-danger font-medium" data-testid="billing-past-due-error">{error}</p>
              )}
              {data.pastDue.canPay && !data.pastDue.processing && data.pastDue.card && data.pastDue.savedCardTriesLeft === 0 && (
                <p className="text-caption text-muted">{t('billing.pastDue.panel.limit')}</p>
              )}
              <p className="text-caption text-muted">{t('billing.pastDue.panel.nothingDeleted')}</p>
            </div>
          )}

          {payMsg && <p role="status" className="text-small text-primary" data-testid="billing-pay-result">{payMsg}</p>}

          {/* Change card — present only while the server sends cardUpdate (TRACED_BILLING_CARD_UPDATE_ENABLED). */}
          {data.cardUpdate && <PaymentMethodCard data={data} />}

          {/* S7b — choose what to keep before a lower plan starts (renders nothing when nothing would be put aside). */}
          <KeepPanel onSaved={reload} />

          {data.checkout && data.checkout.status === 'checking' && (
            <p role="status" className="text-small text-muted">{t('settings.billing.checking')}</p>
          )}

          {sub.state === 'active' && planChange && sub.interval && (
            <PlanChangePanel plans={data.plans} status={planChange} currentPlan={sub.planCode}
              currentInterval={sub.interval} onChanged={reload} />
          )}

          {!paid && (
            <>
              {data.trial && (
                <p className="text-small text-muted" data-testid="billing-trial-checkout-note">
                  {t('billingTrial.panel.checkoutNote', { count: data.trial.daysLeft })}
                </p>
              )}
              <div role="radiogroup" aria-label={t('settings.billing.intervalLabel')} className="inline-flex rounded-lg border border-line p-0.5">
                {(['month', 'year'] as const).map(iv => (
                  <button key={iv} type="button" role="radio" aria-checked={interval === iv} onClick={() => setBillingInterval(iv)}
                    className={cn('px-3 h-8 rounded-md text-small',
                      interval === iv ? 'bg-trace-blue/10 text-trace-blue-hover font-semibold' : 'text-primary/80 hover:bg-elevated')}>
                    {t(`settings.billing.interval.${iv}`)}
                  </button>
                ))}
              </div>
              <div className="grid gap-3 sm:grid-cols-3">
                {plans.map(p => (
                  <div key={p.code} className="rounded-2xl border border-line bg-surface p-4 flex flex-col gap-2"
                    data-testid={`billing-plan-${p.code}`}>
                    <p className="text-body font-semibold text-primary">{t(`settings.billing.plans.${p.code}`)}</p>
                    <p className="text-h3 text-primary">
                      {t('settings.billing.price', { amount: egp(p.amountMinor, i18n.language) })}
                      <span className="text-small text-muted"> / {t(`settings.billing.per.${p.interval}`)}</span>
                    </p>
                    <ul className="text-small text-muted space-y-0.5 flex-1">
                      <li>{p.limits.pieces == null ? t('settings.billing.unlimitedPieces') : t('settings.billing.pieces', { count: p.limits.pieces })}</li>
                      <li>{p.limits.users == null ? t('settings.billing.unlimitedUsers') : t('settings.billing.users', { count: p.limits.users })}</li>
                      <li>{p.limits.locations == null ? t('settings.billing.unlimitedLocations') : t('settings.billing.locations', { count: p.limits.locations })}</li>
                      {p.features.analytics && <li>{t('settings.billing.analytics')}</li>}
                      {p.features.bazar_pos && <li>{t('settings.billing.bazar')}</li>}
                    </ul>
                    <Button onClick={() => subscribe(p.code)} loading={busy === p.code} disabled={busy !== null}>
                      {t('settings.billing.subscribe')}
                    </Button>
                  </div>
                ))}
              </div>
              <p className="text-caption text-muted">{t('settings.billing.kashierNote')}</p>
            </>
          )}

          {error && !(errorInPastDue && data.pastDue) && (
            <div role="alert" className="text-small text-danger bg-danger/10 border border-danger/25 rounded px-3 py-2">
              {error}
            </div>
          )}

          <PaymentHistory />
        </>
      )}
    </div>
  )
}

/** Kashier S6b — pieces / users / locations against the plan ("Unlimited" for Max, exempt stores, before paid plans). */
function UsageBars({ usage }: { usage: BillingUsage }) {
  const { t } = useTranslation()
  return (
    <div className="rounded-2xl border border-line bg-surface px-4 py-3 space-y-3" data-testid="billing-usage">
      <p className="text-caption uppercase tracking-wider text-muted">{t('planLimits.usage.title')}</p>
      {(['pieces', 'users', 'locations'] as const).map(dim => {
        const { used, limit } = usage[dim]
        const pct = limit == null ? 0 : limit === 0 ? 100 : Math.min(100, Math.round(used * 100 / limit))
        return (
          <div key={dim} data-testid={`billing-usage-${dim}`}>
            <div className="flex justify-between text-small">
              <span className="text-primary">{t(`planLimits.dimension.${dim}`)}</span>
              <span className="text-muted tabular-nums">
                {limit == null ? t('planLimits.usage.unlimited', { used }) : t('planLimits.usage.of', { used, limit })}
              </span>
            </div>
            {limit != null && (
              <div className="mt-1 h-1.5 rounded-full bg-line overflow-hidden" role="progressbar"
                aria-valuemin={0} aria-valuemax={limit} aria-valuenow={used}
                aria-label={t(`planLimits.dimension.${dim}`)}>
                <div className={cn('h-full rounded-full', pct >= 100 ? 'bg-danger' : pct >= 80 ? 'bg-warning' : 'bg-trace-blue')}
                  style={{ width: `${pct}%` }} />
              </div>
            )}
          </div>
        )
      })}
    </div>
  )
}
