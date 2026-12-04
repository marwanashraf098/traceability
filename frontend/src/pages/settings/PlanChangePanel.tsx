import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { BillingPlan, PlanChangeQuote, PlanChangeStatus, ServerMessageError, cancelSubscription, getPlanChangeQuote,
  schedulePlanChange, undoScheduledChange, upgradePlan } from '../../api'
import { Button, Modal, cn } from '../../components/ui'
import { egp } from './BillingTab'

// Kashier S7a — plan changes for an ACTIVE paid subscription (owner only; shown only while the server's plan-change
// endpoints are on). Every amount and date the owner sees comes from the server's quote: an upgrade sends back the
// amount it showed, and the server refuses (QUOTE_CHANGED) if the price is different now. Downgrades / yearly → monthly
// happen at the renewal; cancel = Free at the end of the paid period. Undo while it hasn't happened yet.

const PAID: BillingPlan['code'][] = ['plus', 'pro', 'max']

type Dialog = { quote: PlanChangeQuote; planCode: string; interval: 'month' | 'year' }

export default function PlanChangePanel({ plans, status, currentPlan, currentInterval, onChanged }: {
  plans: BillingPlan[]
  status: PlanChangeStatus
  currentPlan: string
  currentInterval: string
  onChanged: () => void
}) {
  const { t, i18n } = useTranslation()
  const [interval, setBillingInterval] = useState<'month' | 'year'>(currentInterval === 'year' ? 'year' : 'month')
  const [dialog, setDialog] = useState<Dialog | null>(null)
  const [busy, setBusy] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [message, setMessage] = useState<string | null>(null)

  useEffect(() => { setBillingInterval(currentInterval === 'year' ? 'year' : 'month') }, [currentInterval])

  const date = (iso: string) => new Date(iso).toLocaleDateString(i18n.language === 'ar' ? 'ar-EG' : 'en-GB',
    { day: 'numeric', month: 'long', year: 'numeric' })
  const planName = (code: string) => t(`settings.billing.plans.${code}`, { defaultValue: code })
  const serverError = (e: unknown, fallback: string) =>
    e instanceof ServerMessageError ? e.messageFor(i18n.language) : t(fallback)

  async function open(planCode: string, iv: 'month' | 'year') {
    setBusy(`quote-${planCode}-${iv}`)
    setError(null)
    setMessage(null)
    try {
      const quote = await getPlanChangeQuote(planCode, iv)
      setDialog({ quote, planCode, interval: iv })
    } catch (e) {
      setError(serverError(e, 'settings.billing.change.quoteError'))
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
        setMessage(t(`settings.billing.change.result.${r.status}`))
      } else if (quote.kind === 'cancel') {
        const r = await cancelSubscription()
        setMessage(r.status === 'dry_run' ? t('settings.billing.change.dryRun')
          : t('settings.billing.change.cancelled', { date: date(r.effectiveAt ?? quote.periodEnd) }))
      } else {
        const r = await schedulePlanChange(planCode, iv)
        setMessage(r.status === 'dry_run' ? t('settings.billing.change.dryRun')
          : t('settings.billing.change.scheduled', { date: date(r.effectiveAt ?? quote.effectiveAt) }))
      }
      setDialog(null)
      onChanged()
    } catch (e) {
      setError(serverError(e, 'settings.billing.change.error'))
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
      setMessage(r.status === 'dry_run' ? t('settings.billing.change.dryRun') : t('settings.billing.change.undone'))
      onChanged()
    } catch (e) {
      setError(serverError(e, 'settings.billing.change.error'))
    } finally {
      setBusy(null)
    }
  }

  const shown = plans.filter(p => p.interval === interval && PAID.includes(p.code))
    .sort((a, b) => PAID.indexOf(a.code) - PAID.indexOf(b.code))
  const rank = (code: string) => ['free', 'plus', 'pro', 'max'].indexOf(code)
  const immediate = (code: string, iv: string) =>
    (iv === currentInterval && rank(code) > rank(currentPlan))
    || (currentInterval === 'month' && iv === 'year' && rank(code) >= rank(currentPlan))

  return (
    <div className="space-y-3" data-testid="billing-plan-change">
      {status.scheduled && (
        <div role="status" className="rounded-2xl border border-warning/30 bg-warning/[0.06] px-4 py-3 flex flex-wrap items-center gap-3"
          data-testid="billing-scheduled-banner">
          <p className="text-small text-primary flex-1 min-w-[12rem]">
            {t('settings.billing.change.scheduledBanner', {
              plan: planName(status.scheduled.planCode),
              interval: t(`settings.billing.interval.${status.scheduled.interval}`),
              date: date(status.scheduled.effectiveAt),
              price: status.scheduled.amountMinor != null ? egp(status.scheduled.amountMinor, i18n.language) : '—',
            })}
          </p>
          <Button variant="secondary" size="sm" onClick={undo} loading={busy === 'undo'} disabled={busy !== null}>
            {t('settings.billing.change.undo')}
          </Button>
        </div>
      )}
      {status.cancel && (
        <div role="status" className="rounded-2xl border border-warning/30 bg-warning/[0.06] px-4 py-3 flex flex-wrap items-center gap-3"
          data-testid="billing-cancel-banner">
          <p className="text-small text-primary flex-1 min-w-[12rem]">
            {t(status.cancel.source === 'shopify_uninstall' ? 'settings.billing.change.cancelBannerShopify'
              : 'settings.billing.change.cancelBanner', { date: date(status.cancel.effectiveAt) })}
          </p>
          <Button variant="secondary" size="sm" onClick={undo} loading={busy === 'undo'} disabled={busy !== null}>
            {t('settings.billing.change.undo')}
          </Button>
        </div>
      )}
      {status.upgrade?.status === 'checking' && (
        <p role="status" className="text-small text-muted">{t('settings.billing.change.result.checking')}</p>
      )}

      <div className="flex items-center justify-between gap-3 flex-wrap">
        <p className="text-body font-semibold text-primary">{t('settings.billing.change.title')}</p>
        <div role="radiogroup" aria-label={t('settings.billing.intervalLabel')} className="inline-flex rounded-lg border border-line p-0.5">
          {(['month', 'year'] as const).map(iv => (
            <button key={iv} type="button" role="radio" aria-checked={interval === iv} onClick={() => setBillingInterval(iv)}
              className={cn('px-3 h-8 rounded-md text-small',
                interval === iv ? 'bg-trace-blue/10 text-trace-blue-hover font-semibold' : 'text-primary/80 hover:bg-elevated')}>
              {t(`settings.billing.interval.${iv}`)}
            </button>
          ))}
        </div>
      </div>

      <div className="grid gap-3 sm:grid-cols-3">
        {shown.map(p => {
          const current = p.code === currentPlan && p.interval === currentInterval
          const up = immediate(p.code, p.interval)
          return (
            <div key={p.code} className={cn('rounded-2xl border bg-surface p-4 flex flex-col gap-2',
              current ? 'border-trace-blue/40' : 'border-line')} data-testid={`billing-change-${p.code}`}>
              <p className="text-body font-semibold text-primary">{planName(p.code)}</p>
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
              {current ? (
                <p className="text-small font-semibold text-trace-blue-hover text-center py-2">{t('settings.billing.change.current')}</p>
              ) : (
                <Button variant={up ? 'primary' : 'secondary'} onClick={() => open(p.code, p.interval)}
                  loading={busy === `quote-${p.code}-${p.interval}`} disabled={busy !== null}>
                  {t(up ? 'settings.billing.change.upgrade' : 'settings.billing.change.downgrade')}
                </Button>
              )}
            </div>
          )
        })}
      </div>

      {!status.cancel && (
        <button type="button" className="text-small text-muted underline hover:text-primary"
          onClick={() => open('free', 'month')} disabled={busy !== null} data-testid="billing-cancel">
          {t('settings.billing.change.cancel')}
        </button>
      )}

      {message && <p role="status" className="text-small text-primary" data-testid="billing-change-result">{message}</p>}
      {error && (
        <div role="alert" className="text-small text-danger bg-danger/10 border border-danger/25 rounded px-3 py-2">
          {error}
        </div>
      )}

      {dialog && (
        <Modal onClose={() => busy === null && setDialog(null)} title={dialogTitle(dialog)}>
          <div className="space-y-3" data-testid="billing-change-dialog">
            <p className="text-small text-primary" data-testid="billing-change-dialog-body">{dialogBody(dialog)}</p>
            {dialog.quote.dryRun && <p className="text-caption text-muted">{t('settings.billing.change.dryRun')}</p>}
            <div className="flex flex-wrap justify-end gap-2 pt-1">
              <Button variant="secondary" onClick={() => setDialog(null)} disabled={busy !== null}>
                {dialog.quote.kind === 'cancel' ? t('settings.billing.change.keep') : t('settings.billing.change.back')}
              </Button>
              <span data-testid="billing-change-confirm">
                <Button variant={dialog.quote.kind === 'cancel' ? 'danger' : 'primary'} onClick={confirm}
                  loading={busy === 'confirm'} disabled={busy !== null}>
                  {confirmLabel(dialog)}
                </Button>
              </span>
            </div>
          </div>
        </Modal>
      )}
    </div>
  )

  function dialogTitle(d: Dialog) {
    if (d.quote.kind === 'cancel') return t('settings.billing.change.cancelTitle')
    if (d.quote.kind === 'upgrade') return t('settings.billing.change.upgradeTitle', { plan: planName(d.planCode) })
    return t('settings.billing.change.scheduleTitle', { plan: planName(d.planCode) })
  }

  function dialogBody(d: Dialog) {
    const q = d.quote
    const per = t(`settings.billing.per.${d.interval}`)
    const price = q.newPriceMinor != null ? egp(q.newPriceMinor, i18n.language) : '—'
    if (q.kind === 'cancel') return t('settings.billing.change.cancelBody', { date: date(q.periodEnd) })
    if (q.kind === 'scheduled') {
      return t('settings.billing.change.scheduleBody', { date: date(q.effectiveAt), plan: planName(d.planCode), price, per })
    }
    const now = q.free ? t('settings.billing.change.upgradeFree')
      : q.newCycle ? t('settings.billing.change.upgradeCredit', { amount: egp(q.chargeMinor, i18n.language),
          credit: egp(q.creditMinor ?? 0, i18n.language) })
      : t('settings.billing.change.upgradeCharge', { amount: egp(q.chargeMinor, i18n.language), days: q.daysLeft })
    const then = q.newCycle ? t('settings.billing.change.upgradeThenYearly', { price })
      : t('settings.billing.change.upgradeThen', { date: date(q.periodEnd), price, per })
    return `${now} ${then}`
  }

  function confirmLabel(d: Dialog) {
    if (d.quote.kind === 'cancel') return t('settings.billing.change.confirmCancel')
    if (d.quote.kind === 'upgrade') {
      return d.quote.free ? t('settings.billing.change.confirmUpgradeFree')
        : t('settings.billing.change.confirmUpgrade', { amount: egp(d.quote.chargeMinor, i18n.language) })
    }
    return t('settings.billing.change.confirmSchedule', { date: date(d.quote.effectiveAt) })
  }
}
