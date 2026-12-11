import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { useLocation } from 'react-router-dom'
import { AlertTriangle, Lock } from 'lucide-react'
import { BillingOverview, PlanChangeStatus, ServerMessageError, getBillingOverview,
  getPlanChangeStatus, isKashierPaymentUrl, payNowAnotherCard, payNowSavedCard, startCheckout } from '../../api'
import { downgradeTimeText } from '../../components/BillingPastDueBar'
import { formatPaidDate } from '../../components/PaidPlansAnnouncement'
import { Badge, Button, Skeleton } from '../../components/ui'
import PaymentHistory from './PaymentHistory'
import PlanChangePanel, { CancelRow, PlanChangeBanner, PlanChangeDialog, usePlanChange } from './PlanChangePanel'
import KeepPanel from './KeepPanel'
import PaymentMethodCard from './PaymentMethodCard'
import { BillingCard, BillingError, FitConfirmDialog, IntervalToggle, requestedInterval, PAID, PlanCard, SUPPORT_PHONE, UsageGrid, cairoDate,
  countsFromUsage, egp, planMisses, smallestFitting } from './billingUi'
import type { BillingPlan } from '../../api'

// Kashier S4 — Settings › Billing (owner only; the tab exists only while billing is on for the store).
// Current plan + the paid plans + Subscribe. Subscribe asks the server for a Kashier hosted page and leaves for it
// (full-page redirect); the price is always the server's. S7a: an active subscription changes plan through
// PlanChangePanel (shown only while the server's plan-change endpoints answer).
//
// Restyle (2026-12-07, design "Traced — Settings › Billing restyle"): header → attention area (past due / scheduled
// change or cancel + its KeepPanel / checking lines) → current plan card (status, renewal, trial, usage) → payment
// method → plans → payment history → cancel row. Anchors #keep, #plans, #payment-method (scrolled to on load).

export { egp }

/** Plan changes and cancel from a past_due store, and the plan-changes-off note: who to call. */
export { SUPPORT_PHONE } from './billingUi'

export default function BillingTab() {
  const { t, i18n } = useTranslation()
  const { hash } = useLocation()
  const [data, setData] = useState<BillingOverview | null>(null)
  const [loadError, setLoadError] = useState(false)
  const [interval, setBillingInterval] = useState<'month' | 'year'>(() => requestedInterval() ?? 'month')
  const [busy, setBusy] = useState<string | null>(null)
  const [fitAsk, setFitAsk] = useState<BillingPlan | null>(null)
  const [error, setError] = useState<string | null>(null)
  // Pay now / Use another card errors show inside the past-due panel, next to their buttons (2026-12-05); a Subscribe
  // error shows under the plan cards.
  const [errorInPastDue, setErrorInPastDue] = useState(false)

  // S7a — null while plan changes are off (404) or not loaded; planChangeLoaded tells the two apart.
  const [planChange, setPlanChange] = useState<PlanChangeStatus | null>(null)
  const [planChangeLoaded, setPlanChangeLoaded] = useState(false)
  const [keepReady, setKeepReady] = useState(false)

  function reload() {
    getBillingOverview().then(d => setData(d)).catch(() => setLoadError(true))
    getPlanChangeStatus().then(s => setPlanChange(s)).catch(() => setPlanChange(null))
      .finally(() => setPlanChangeLoaded(true))
  }

  useEffect(() => { reload() }, []) // eslint-disable-line react-hooks/exhaustive-deps

  // #keep / #plans / #payment-method (the shell bars and the card-expiry email link here): scroll once it exists.
  useEffect(() => {
    if (!data || !hash || hash.length < 2) return
    if (hash === '#keep' && !keepReady) return
    document.getElementById(hash.slice(1))?.scrollIntoView?.({ block: 'start' })
  }, [data, hash, keepReady])

  const [payMsg, setPayMsg] = useState<string | null>(null)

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
  // Paid plan gate (2026-12-10): each card says whether it fits what the store has; choosing one that doesn't asks first.
  const counts = countsFromUsage(data?.usage)
  const smallest = counts ? smallestFitting(plans, counts) : null
  function choose(p: BillingPlan) {
    if (counts && planMisses(p.limits, counts).length > 0) { setFitAsk(p); return }
    subscribe(p.code)
  }

  const pc = usePlanChange({
    status: planChange ?? ({} as PlanChangeStatus),
    currentPlan: sub?.planCode ?? 'free',
    currentInterval: sub?.interval ?? 'month',
    onChanged: reload,
  })
  const showPlanChange = sub?.state === 'active' && !!planChange && !!sub.interval
  const hasBanner = showPlanChange && !!(planChange?.scheduled || planChange?.cancel)
  const keep = <KeepPanel onSaved={reload} onReady={() => setKeepReady(true)} bare={hasBanner} />
  const pastDueError = error && errorInPastDue

  return (
    <div className="max-w-4xl flex flex-col gap-5" data-testid="billing-settings">
      <header>
        <h2 className="text-[26px] max-sm:text-[22px] font-bold tracking-tight text-primary">{t('settings.billing.title')}</h2>
        <p className="text-small text-muted mt-1.5">{t('settings.billing.subtitle')}</p>
      </header>

      {loadError && <BillingError>{t('settings.billing.loadError')}</BillingError>}
      {!data && !loadError && <Skeleton className="h-40 rounded-2xl" />}

      {data && sub && (
        <>
          {/* ── Attention area ─────────────────────────────────────────────── */}
          {data.pastDue && (
            <section role="alert" aria-labelledby="billing-past-due-title" data-testid="billing-past-due"
              className="rounded-2xl border border-danger/30 bg-surface overflow-hidden">
              <div className="bg-danger/[0.07] px-6 max-sm:px-4 py-4 flex gap-3.5 items-start">
                <AlertTriangle size={22} strokeWidth={2} aria-hidden="true" className="text-danger flex-shrink-0 mt-0.5" />
                <div className="flex flex-col gap-1 min-w-0">
                  <h3 id="billing-past-due-title" className="text-[18px] font-bold text-danger-muted">
                    {t(data.pastDue.reason === 'declined' ? 'billing.pastDue.panel.titleDeclined' : 'billing.pastDue.panel.titleOther')}
                  </h3>
                  <p className="text-small text-danger-muted" data-testid="billing-past-due-when">
                    {t('billing.pastDue.panel.when', { when: downgradeTimeText(data.pastDue.downgradeAt, lang) })}
                  </p>
                </div>
              </div>
              <div className="px-6 max-sm:px-4 py-5 flex flex-col gap-4">
                {data.pastDue.amountMinor != null && (
                  <div className="flex flex-wrap items-baseline gap-x-6 gap-y-1">
                    <p className="text-body font-bold text-primary">
                      {t('billing.pastDue.panel.amount', { amount: egp(data.pastDue.amountMinor, i18n.language) })}
                    </p>
                    {data.pastDue.card?.last4 && (
                      <p className="text-small font-semibold text-primary/80" dir="ltr">
                        {(data.pastDue.card.brand ?? t('settings.billing.history.cardFallback'))} •••• {data.pastDue.card.last4}
                      </p>
                    )}
                  </div>
                )}
                {(data.pastDue.reason !== 'declined' || !data.pastDue.canPay) && (
                  <p className="text-small text-primary/80" data-testid="billing-past-due-contact">
                    {t('billing.pastDue.panel.contact')} <span dir="ltr" className="font-semibold whitespace-nowrap">{SUPPORT_PHONE}</span>
                  </p>
                )}
                {data.pastDue.processing && (
                  <p role="status" className="text-small text-muted">{t('billing.pastDue.panel.processing')}</p>
                )}
                {data.pastDue.canPay && !data.pastDue.processing && (
                  <div className="flex flex-wrap gap-2.5">
                    {data.pastDue.card && (data.pastDue.savedCardTriesLeft ?? 0) > 0 && (
                      <span data-testid="billing-pay-now">
                        <Button variant="danger" onClick={payNow} loading={busy === 'pay-now'} disabled={busy !== null}>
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
                {payMsg && (
                  <p role="status" data-testid="billing-pay-result"
                    className="text-small text-primary rounded-xl border border-line bg-elevated px-3 py-2">{payMsg}</p>
                )}
                {pastDueError && <BillingError testId="billing-past-due-error">{error}</BillingError>}
                {data.pastDue.canPay && !data.pastDue.processing && data.pastDue.card && data.pastDue.savedCardTriesLeft === 0 && (
                  <p className="text-caption text-muted">{t('billing.pastDue.panel.limit')}</p>
                )}
                <p className="text-caption text-muted">{t('billing.pastDue.panel.nothingDeleted')}</p>
              </div>
            </section>
          )}
          {/* The pay result / error after the store left past_due (the panel is gone on reload). */}
          {!data.pastDue && payMsg && <p role="status" className="text-small text-primary" data-testid="billing-pay-result">{payMsg}</p>}
          {!data.pastDue && pastDueError && <BillingError testId="billing-past-due-error">{error}</BillingError>}

          {showPlanChange ? <PlanChangeBanner pc={pc}>{hasBanner ? keep : null}</PlanChangeBanner> : null}
          {!hasBanner && keep}

          {data.checkout && data.checkout.status === 'checking' && (
            <p role="status" className="text-small text-muted">{t('settings.billing.checking')}</p>
          )}
          {showPlanChange && planChange?.upgrade?.status === 'checking' && (
            <p role="status" className="text-small text-muted">{t('settings.billing.change.result.checking')}</p>
          )}

          {/* ── Current plan ──────────────────────────────────────────────── */}
          <CurrentPlanCard data={data} planChange={showPlanChange ? planChange : null} />

          {/* Payment method — the saved card of an active / past_due subscription always; with Change card on
              (cardUpdate sent) also the "no card" note. The Change card button itself needs cardUpdate. */}
          {((data.cardUpdate && !data.noSavedCard) || (data.card && (sub.state === 'active' || sub.state === 'past_due')))
            && <PaymentMethodCard data={data} />}

          {/* ── Plans ─────────────────────────────────────────────────────── */}
          {!paid && (
            <section id="plans" aria-labelledby="billing-subscribe-title" className="flex flex-col gap-3.5 scroll-mt-4">
              <div className="flex flex-wrap items-end justify-between gap-3">
                <div className="flex flex-col gap-1">
                  <h3 id="billing-subscribe-title" className="text-[18px] font-bold text-primary">{t('settings.billing.choosePlan')}</h3>
                  {data.trial && (
                    <p className="text-small text-muted" data-testid="billing-trial-checkout-note">
                      {t('billingTrial.panel.checkoutNote', { count: data.trial.daysLeft })}
                    </p>
                  )}
                </div>
                <IntervalToggle value={interval} onChange={setBillingInterval} />
              </div>
              <div className="grid gap-3.5 sm:grid-cols-3">
                {plans.map(p => (
                  <PlanCard key={p.code} plan={p} testId={`billing-plan-${p.code}`}
                    fit={counts ? { counts, smallest: smallest?.code ?? null } : undefined}
                    marker={sub.state === 'trialing' && p.code === sub.planCode ? t('settings.billing.onTrialNow') : undefined}
                    action={{ label: t('settings.billing.subscribe'), onClick: () => choose(p),
                      loading: busy === p.code, disabled: busy !== null }} />
                ))}
              </div>
              <p className="text-small text-muted">{t('settings.billing.kashierNote')}</p>
              {error && !errorInPastDue && <BillingError>{error}</BillingError>}
              {fitAsk && (
                <FitConfirmDialog plan={fitAsk} fitting={smallest} onClose={() => setFitAsk(null)}
                  onFitting={p => { setFitAsk(null); subscribe(p.code) }}
                  onContinue={p => { setFitAsk(null); subscribe(p.code) }} />
              )}
            </section>
          )}
          {showPlanChange && planChange && <PlanChangePanel pc={pc} plans={data.plans} counts={counts} />}
          {sub.state === 'active' && planChangeLoaded && !planChange && (
            <LockedNote id="plans" testId="billing-plan-changes-off">
              {t('settings.billing.changesOff')} <span dir="ltr" className="font-semibold whitespace-nowrap">{SUPPORT_PHONE}</span>
            </LockedNote>
          )}
          {sub.state === 'past_due' && (
            <LockedNote id="plans" testId="billing-plan-locked">{t('settings.billing.lockedPastDue')}</LockedNote>
          )}
          {((sub.state === 'active' && planChangeLoaded && !planChange) || sub.state === 'past_due') && (
            <p className="text-small text-muted -mt-2" data-testid="billing-rules-note">{t('settings.billing.rulesNote')}</p>
          )}

          <PaymentHistory />

          {showPlanChange && <CancelRow pc={pc} periodEnd={sub.currentPeriodEnd} />}
          <PlanChangeDialog pc={pc} />
        </>
      )}
    </div>
  )
}

function LockedNote({ id, testId, children }: { id: string; testId: string; children: React.ReactNode }) {
  return (
    <BillingCard id={id} data-testid={testId} className="bg-elevated/60 px-6 max-sm:px-4 py-4 flex items-center gap-3.5 scroll-mt-4">
      <Lock size={20} strokeWidth={2} aria-hidden="true" className="text-muted flex-shrink-0" />
      <p className="text-small text-primary/80">{children}</p>
    </BillingCard>
  )
}

/** Plan name + status, interval, renewal + card, the trial (days-left bar) and usage — one card. */
function CurrentPlanCard({ data, planChange }: { data: BillingOverview; planChange: PlanChangeStatus | null }) {
  const { t, i18n } = useTranslation()
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const sub = data.subscription
  const paid = sub.state === 'active' || sub.state === 'past_due'
  const planName = (code: string) => t(`settings.billing.plans.${code}`, { defaultValue: code })
  const card = data.card ?? data.pastDue?.card
  const cardText = card?.last4 ? `${card.brand ?? t('settings.billing.history.cardFallback')} •••• ${card.last4}` : null
  const renewal = sub.state === 'active' && sub.currentPeriodEnd ? cairoDate(sub.currentPeriodEnd, lang) : null
  const ending = !!planChange?.cancel
  const next = planChange?.scheduled
    ? { plan: planChange.scheduled.planCode, at: planChange.scheduled.effectiveAt }
    : planChange?.cancel ? { plan: 'free', at: planChange.cancel.effectiveAt } : null
  const status = sub.state === 'active' ? { tone: 'success' as const, key: 'active' }
    : sub.state === 'past_due' ? { tone: 'critical' as const, key: 'past_due' }
    : sub.state === 'trialing' ? { tone: 'info' as const, key: 'trialing' }
    : { tone: 'neutral' as const, key: 'free' }
  const trial = data.trial
  const trialTotal = trial ? Math.max(14, trial.daysLeft) : 0

  return (
    <BillingCard aria-labelledby="billing-current-title" data-testid="billing-current"
      className="px-6 max-sm:px-4 py-6 max-sm:py-5 flex flex-col gap-5">
      <div className="flex flex-wrap items-start justify-between gap-4">
        <div className="flex flex-col gap-1.5 min-w-0">
          <p className="text-caption font-semibold uppercase tracking-wider text-muted">{t('settings.billing.currentPlan')}</p>
          <div className="flex flex-wrap items-center gap-2.5">
            <h3 id="billing-current-title" className="text-[24px] max-sm:text-[22px] font-bold text-primary">{planName(sub.planCode)}</h3>
            {status.key !== 'free' && <Badge tone={status.tone} label={t(`settings.billing.status.${status.key}`)} />}
            {next && (
              <Badge tone="warning" label={t('settings.billing.status.from', {
                plan: planName(next.plan), date: cairoDate(next.at, lang, false) })} />
            )}
          </div>
          {paid && sub.interval && (
            <p className="text-small text-primary/80" data-testid="billing-current-price">
              {t(`settings.billing.interval.${sub.interval}`)}
              {sub.amountMinor != null && <> · {t('settings.billing.price', { amount: egp(sub.amountMinor, i18n.language) })}
                {' '}/ {t(`settings.billing.per.${sub.interval}`)}</>}
            </p>
          )}
          {renewal && (
            <p className="sm:hidden text-small text-muted">
              {t(ending ? 'settings.billing.endsOnLine' : 'settings.billing.renews', { date: renewal })}
              {cardText && <> · <span dir="ltr">{cardText}</span></>}
            </p>
          )}
        </div>
        {renewal && (
          <div className="max-sm:hidden flex flex-col gap-1 text-end text-small">
            <span className="text-muted">{t(ending ? 'settings.billing.endsOn' : 'settings.billing.nextRenewal')}</span>
            <span className="font-semibold text-primary">
              {renewal}
              {!ending && planChange?.scheduled?.amountMinor != null && (
                <> · {t('settings.billing.price', { amount: egp(planChange.scheduled.amountMinor, i18n.language) })}</>
              )}
            </span>
            {cardText && <span className="text-muted" dir="ltr">{cardText}</span>}
          </div>
        )}
        {trial && (
          <div className="flex flex-col gap-2 w-full sm:w-auto sm:min-w-[260px] sm:max-w-[320px]" data-testid="billing-trial">
            <p className="text-small font-semibold text-primary">{t('billingTrial.panel.payNow', { count: trial.daysLeft })}</p>
            <div className="h-1.5 rounded-full bg-line overflow-hidden" role="progressbar"
              aria-label={t('settings.billing.trialDays')} aria-valuemin={0} aria-valuemax={trialTotal}
              aria-valuenow={trialTotal - trial.daysLeft}>
              <div className="h-full rounded-full bg-trace-blue"
                style={{ width: `${Math.round((trialTotal - trial.daysLeft) * 100 / trialTotal)}%` }} />
            </div>
            <p className="text-caption text-muted">
              {t('billingTrial.panel.runs', { date: formatPaidDate(trial.lastDay, lang) })}{' '}
              {t('billingTrial.panel.then', { date: formatPaidDate(trial.paidStartDate, lang) })}
            </p>
          </div>
        )}
      </div>

      {data.noTrial === 'shop_already_claimed' && (
        <p className="text-small text-muted" data-testid="billing-no-trial">{t('billingTrial.panel.noTrial')}</p>
      )}
      {data.beforePaidStart && (
        <p className="text-small text-muted" data-testid="billing-before-paid-start">
          {t('billingTrial.panel.beforePaidStart', { date: formatPaidDate(data.beforePaidStart.paidStartDate, lang) })}
        </p>
      )}

      {data.usage && <UsageGrid usage={data.usage} />}
    </BillingCard>
  )
}
