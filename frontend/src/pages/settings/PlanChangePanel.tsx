import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { CalendarClock } from 'lucide-react'
import { BillingPlan, PlanChangeQuote, PlanChangeStatus, ServerMessageError, cancelSubscription, getPlanChangeQuote,
  isKashierPaymentUrl, schedulePlanChange, undoScheduledChange, upgradePlan } from '../../api'
import { Button, Modal } from '../../components/ui'
import { BillingError, FitConfirmDialog, IntervalToggle, hostedUpgradeText, requestedInterval, PAID, PlanCard, SUPPORT_PHONE, StoreCounts, cairoDate, egp,
  planMisses, smallestFitting } from './billingUi'

// Kashier S7a — plan changes for an ACTIVE paid subscription (owner only; shown only while the server's plan-change
// endpoints are on). Every amount and date the owner sees comes from the server's quote: an upgrade sends back the
// amount it showed, and the server refuses (QUOTE_CHANGED) if the price is different now. Downgrades / yearly → monthly
// happen at the renewal; cancel = Free at the end of the paid period. Undo while it hasn't happened yet.
//
// Restyle (2026-12-07): one state (usePlanChange) drawn in three places of the tab — the scheduled / cancel banner in
// the attention area (PlanChangeBanner), the plan cards (PlanChangePanel) and the "Cancel subscription" row at the
// bottom (CancelRow); the confirm dialog is shared. Each result / error shows where its action was.

type Dialog = { quote: PlanChangeQuote; planCode: string; interval: 'month' | 'year' }
type Where = 'banner' | 'plans' | 'cancel'

export type PlanChange = ReturnType<typeof usePlanChange>

export function usePlanChange({ status, currentPlan, currentInterval, onChanged }: {
  status: PlanChangeStatus
  currentPlan: string
  currentInterval: string
  onChanged: () => void
}) {
  const { t, i18n } = useTranslation()
  const [dialog, setDialog] = useState<Dialog | null>(null)
  const [busy, setBusy] = useState<string | null>(null)
  const [error, setError] = useState<{ at: Where; text: string } | null>(null)
  const [message, setMessage] = useState<{ at: Where; text: string } | null>(null)
  const [origin, setOrigin] = useState<Where>('plans')

  const date = (iso: string) => cairoDate(iso, i18n.language)
  const planName = (code: string) => t(`settings.billing.plans.${code}`, { defaultValue: code })
  const serverError = (e: unknown, fallback: string) =>
    e instanceof ServerMessageError ? e.messageFor(i18n.language) : t(fallback)

  async function open(planCode: string, iv: 'month' | 'year') {
    const at: Where = planCode === 'free' ? 'cancel' : 'plans'
    setOrigin(at)
    setBusy(`quote-${planCode}-${iv}`)
    setError(null)
    setMessage(null)
    try {
      const quote = await getPlanChangeQuote(planCode, iv)
      setDialog({ quote, planCode, interval: iv })
    } catch (e) {
      setError({ at, text: serverError(e, 'settings.billing.change.quoteError') })
    } finally {
      setBusy(null)
    }
  }

  async function confirm() {
    if (!dialog) return
    const { quote, planCode, interval: iv } = dialog
    setBusy('confirm')
    setError(null)
    try {
      if (quote.kind === 'upgrade') {
        const r = await upgradePlan(planCode, iv, quote.chargeMinor)
        if (r.status === 'redirect') {
          // No usable saved card (2026-12-11): the difference is paid on Kashier's hosted page. The plan switches only
          // once Kashier confirms — /billing/return polls for it.
          if (!r.redirectUrl || !isKashierPaymentUrl(r.redirectUrl)) throw new Error('bad_redirect')
          window.location.assign(r.redirectUrl)
          return
        }
        setMessage({ at: origin, text: t(`settings.billing.change.result.${r.status}`) })
      } else if (quote.kind === 'cancel') {
        const r = await cancelSubscription()
        setMessage({ at: origin, text: r.status === 'dry_run' ? t('settings.billing.change.dryRun')
          : t('settings.billing.change.cancelled', { date: date(r.effectiveAt ?? quote.periodEnd) }) })
      } else {
        const r = await schedulePlanChange(planCode, iv)
        setMessage({ at: origin, text: r.status === 'dry_run' ? t('settings.billing.change.dryRun')
          : t('settings.billing.change.scheduled', { date: date(r.effectiveAt ?? quote.effectiveAt) }) })
      }
      setDialog(null)
      onChanged()
    } catch (e) {
      setError({ at: origin, text: serverError(e, 'settings.billing.change.error') })
      setDialog(null)
      onChanged()
    } finally {
      setBusy(null)
    }
  }

  async function undo() {
    setBusy('undo')
    setError(null)
    setMessage(null)
    try {
      const r = await undoScheduledChange()
      setMessage({ at: 'banner', text: r.status === 'dry_run' ? t('settings.billing.change.dryRun') : t('settings.billing.change.undone') })
      onChanged()
    } catch (e) {
      setError({ at: 'banner', text: serverError(e, 'settings.billing.change.error') })
    } finally {
      setBusy(null)
    }
  }

  return { status, currentPlan, currentInterval, dialog, setDialog, busy, error, message, open, confirm, undo, date, planName }
}

/** The result line + error box of one place (only the place the action came from shows them). */
function Outcome({ pc, at }: { pc: PlanChange; at: Where }) {
  return (
    <>
      {pc.message?.at === at && (
        <p role="status" className="text-small text-primary" data-testid="billing-change-result">{pc.message.text}</p>
      )}
      {pc.error?.at === at && <BillingError>{pc.error.text}</BillingError>}
    </>
  )
}

/** Attention area: the scheduled change / cancel at the period end, with Undo; `children` = its KeepPanel. */
export function PlanChangeBanner({ pc, children }: { pc: PlanChange; children?: React.ReactNode }) {
  const { t, i18n } = useTranslation()
  const { status } = pc
  if (!status.scheduled && !status.cancel) {
    return (
      <>
        {children}
        <Outcome pc={pc} at="banner" />
      </>
    )
  }
  const scheduled = status.scheduled
  const text = scheduled
    ? t('settings.billing.change.scheduledBanner', {
        plan: pc.planName(scheduled.planCode),
        interval: t(`settings.billing.interval.${scheduled.interval}`),
        date: pc.date(scheduled.effectiveAt),
        price: scheduled.amountMinor != null ? egp(scheduled.amountMinor, i18n.language) : '—',
      })
    : t(status.cancel!.source === 'shopify_uninstall' ? 'settings.billing.change.cancelBannerShopify'
        : 'settings.billing.change.cancelBanner', { date: pc.date(status.cancel!.effectiveAt) })
  return (
    <div className="rounded-2xl border border-warning/40 bg-surface overflow-hidden">
      <div role="status" data-testid={scheduled ? 'billing-scheduled-banner' : 'billing-cancel-banner'}
        className="bg-warning/[0.08] px-6 max-sm:px-4 py-4 flex flex-wrap items-center gap-3.5">
        <CalendarClock size={22} strokeWidth={2} aria-hidden="true" className="text-warning-text flex-shrink-0" />
        <p className="text-body text-warning-text font-medium flex-1 min-w-[14rem]">{text}</p>
        <Button variant="secondary" size="sm" onClick={pc.undo} loading={pc.busy === 'undo'} disabled={pc.busy !== null}>
          {t('settings.billing.change.undo')}
        </Button>
      </div>
      {(children || pc.message?.at === 'banner' || pc.error?.at === 'banner') && (
        <div className="px-6 max-sm:px-4 py-4 flex flex-col gap-3 empty:hidden">
          <Outcome pc={pc} at="banner" />
          {children}
        </div>
      )}
    </div>
  )
}

/** The plan cards for an active subscription (Upgrade now / Switch at renewal / Current) + the rules note. */
/**
 * `upgradesOff` — upgrades can't be bought at all right now (kept for callers; since 2026-12-11 a store without a usable
 * saved card pays the difference on Kashier's hosted page, so Settings › Billing no longer sets it): the Upgrade button
 * is disabled and a "contact us on WhatsApp" note shows. Switching at renewal and cancel still work.
 */
export default function PlanChangePanel({ pc, plans, upgradesOff = false, counts = null }: {
  pc: PlanChange
  plans: BillingPlan[]
  upgradesOff?: boolean
  /** Paid plan gate: the store's counts → fit badges + the "doesn't fit" confirm before a change. */
  counts?: StoreCounts | null
}) {
  const { t } = useTranslation()
  const [fitAsk, setFitAsk] = useState<BillingPlan | null>(null)
  const { currentPlan, currentInterval } = pc
  const [interval, setBillingInterval] = useState<'month' | 'year'>(
    currentInterval === 'year' ? 'year' : requestedInterval() ?? 'month')
  useEffect(() => { setBillingInterval(currentInterval === 'year' ? 'year' : 'month') }, [currentInterval])

  const shown = plans.filter(p => p.interval === interval && PAID.includes(p.code))
    .sort((a, b) => PAID.indexOf(a.code) - PAID.indexOf(b.code))
  const rank = (code: string) => ['free', 'plus', 'pro', 'max'].indexOf(code)
  const smallest = counts ? smallestFitting(shown, counts) : null
  function choose(p: BillingPlan) {
    if (counts && planMisses(p.limits, counts).length > 0) { setFitAsk(p); return }
    pc.open(p.code, p.interval)
  }
  const immediate = (code: string, iv: string) =>
    (iv === currentInterval && rank(code) > rank(currentPlan))
    || (currentInterval === 'month' && iv === 'year' && rank(code) >= rank(currentPlan))

  return (
    <section id="plans" aria-labelledby="billing-plans-title" className="flex flex-col gap-3.5 scroll-mt-4"
      data-testid="billing-plan-change">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h3 id="billing-plans-title" className="text-[18px] font-bold text-primary">{t('settings.billing.change.title')}</h3>
        <IntervalToggle value={interval} onChange={setBillingInterval} />
      </div>
      <div className="grid gap-3.5 sm:grid-cols-3">
        {shown.map(p => {
          const current = p.code === currentPlan && p.interval === currentInterval
          const up = immediate(p.code, p.interval)
          return (
            <PlanCard key={p.code} plan={p} testId={`billing-change-${p.code}`}
              fit={counts ? { counts, smallest: smallest?.code ?? null } : undefined}
              marker={p.code === currentPlan ? t('settings.billing.yourPlan') : undefined}
              action={current ? 'current' : {
                label: t(up ? 'settings.billing.change.upgrade' : 'settings.billing.change.downgrade'),
                variant: up ? 'primary' : 'secondary',
                onClick: () => choose(p),
                loading: pc.busy === `quote-${p.code}-${p.interval}`,
                disabled: pc.busy !== null || (up && upgradesOff),
              }} />
          )
        })}
      </div>
      {upgradesOff && (
        <p className="text-small text-primary/80 rounded-xl border border-line bg-surface-muted px-4 py-3"
          data-testid="billing-upgrades-soon">
          {t('settings.billing.change.upgradesSoon')}{' '}
          <span dir="ltr" className="font-semibold whitespace-nowrap">{SUPPORT_PHONE}</span>
        </p>
      )}
      <p className="text-small text-muted" data-testid="billing-rules-note">{t('settings.billing.rulesNote')}</p>
      <Outcome pc={pc} at="plans" />
      {fitAsk && (
        <FitConfirmDialog plan={fitAsk} fitting={smallest} onClose={() => setFitAsk(null)}
          onFitting={p => { setFitAsk(null); pc.open(p.code, p.interval) }}
          onContinue={p => { setFitAsk(null); pc.open(p.code, p.interval) }} />
      )}
    </section>
  )
}

/** Bottom of the tab: "Cancel subscription" (dashed box, explanation + button); gone once a cancel is scheduled. */
export function CancelRow({ pc, periodEnd }: { pc: PlanChange; periodEnd?: string }) {
  const { t } = useTranslation()
  if (pc.status.cancel) return null
  return (
    <section aria-label={t('settings.billing.change.cancel')}
      className="rounded-2xl border border-dashed border-line px-5 py-4 flex flex-col gap-3">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <p className="text-small text-primary/80 flex-1 min-w-[14rem]">
          {periodEnd
            ? t('settings.billing.change.cancelRow', { plan: pc.planName(pc.currentPlan), date: pc.date(periodEnd) })
            : t('settings.billing.change.cancelRowNoDate')}
        </p>
        <button type="button" onClick={() => pc.open('free', 'month')} disabled={pc.busy !== null}
          data-testid="billing-cancel"
          className="btn h-10 px-4 rounded-xl border border-danger/30 bg-surface text-danger text-small font-semibold hover:bg-danger/[0.06] disabled:opacity-50">
          {t('settings.billing.change.cancel')}
        </button>
      </div>
      <Outcome pc={pc} at="cancel" />
    </section>
  )
}

/** The confirm dialog (upgrade / switch at renewal / cancel). */
export function PlanChangeDialog({ pc }: { pc: PlanChange }) {
  const { t, i18n } = useTranslation()
  const d = pc.dialog
  if (!d) return null

  function title(d: Dialog) {
    if (d.quote.kind === 'cancel') return t('settings.billing.change.cancelTitle')
    if (d.quote.kind === 'upgrade') return t('settings.billing.change.upgradeTitle', { plan: pc.planName(d.planCode) })
    return t('settings.billing.change.scheduleTitle', { plan: pc.planName(d.planCode) })
  }

  function body(d: Dialog) {
    const q = d.quote
    const per = t(`settings.billing.per.${d.interval}`)
    const price = q.newPriceMinor != null ? egp(q.newPriceMinor, i18n.language) : '—'
    if (q.kind === 'cancel') return t('settings.billing.change.cancelBody', { date: pc.date(q.periodEnd) })
    if (q.kind === 'scheduled') {
      return t('settings.billing.change.scheduleBody', { date: pc.date(q.effectiveAt), plan: pc.planName(d.planCode), price, per })
    }
    if (q.hosted && !q.free) return hostedUpgradeText(q, t, i18n.language)   // paid on Kashier's page (2026-12-11)
    const now = q.free ? t('settings.billing.change.upgradeFree')
      : q.newCycle ? t('settings.billing.change.upgradeCredit', { amount: egp(q.chargeMinor, i18n.language),
          credit: egp(q.creditMinor ?? 0, i18n.language) })
      : t('settings.billing.change.upgradeCharge', { amount: egp(q.chargeMinor, i18n.language), days: q.daysLeft })
    const then = q.newCycle ? t('settings.billing.change.upgradeThenYearly', { price })
      : t('settings.billing.change.upgradeThen', { date: pc.date(q.periodEnd), price, per })
    return `${now} ${then}`
  }

  function confirmLabel(d: Dialog) {
    if (d.quote.kind === 'cancel') return t('settings.billing.change.confirmCancel')
    if (d.quote.kind === 'upgrade') {
      return d.quote.free ? t('settings.billing.change.confirmUpgradeFree')
        : d.quote.hosted ? t('settings.billing.change.confirmUpgradeHosted', { amount: egp(d.quote.chargeMinor, i18n.language) })
        : t('settings.billing.change.confirmUpgrade', { amount: egp(d.quote.chargeMinor, i18n.language) })
    }
    return t('settings.billing.change.confirmSchedule', { date: pc.date(d.quote.effectiveAt) })
  }

  return (
    <Modal onClose={() => pc.busy === null && pc.setDialog(null)} title={title(d)}>
      <div className="space-y-3" data-testid="billing-change-dialog">
        <p className="text-small text-primary" data-testid="billing-change-dialog-body">{body(d)}</p>
        {d.quote.dryRun && <p className="text-caption text-muted">{t('settings.billing.change.dryRun')}</p>}
        <div className="flex flex-wrap justify-end gap-2 pt-1">
          <Button variant="secondary" onClick={() => pc.setDialog(null)} disabled={pc.busy !== null}>
            {d.quote.kind === 'cancel' ? t('settings.billing.change.keep') : t('settings.billing.change.back')}
          </Button>
          <span data-testid="billing-change-confirm">
            <Button variant={d.quote.kind === 'cancel' ? 'danger' : 'primary'} onClick={pc.confirm}
              loading={pc.busy === 'confirm'} disabled={pc.busy !== null}>
              {confirmLabel(d)}
            </Button>
          </span>
        </div>
      </div>
    </Modal>
  )
}
