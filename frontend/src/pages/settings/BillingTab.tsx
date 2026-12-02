import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { BillingOverview, BillingPlan, ServerMessageError, getBillingOverview, isKashierPaymentUrl, startCheckout } from '../../api'
import { Button, Skeleton, cn } from '../../components/ui'
import PaymentHistory from './PaymentHistory'

// Kashier billing S4 — Settings › Billing (owner only; the tab exists only while billing is on for the store).
// Current plan + the paid plans + Subscribe. Subscribe asks the server for a Kashier hosted page and leaves for it
// (full-page redirect); the price is always the server's. Upgrades / plan changes are a later slice.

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

  useEffect(() => {
    getBillingOverview().then(d => setData(d)).catch(() => setLoadError(true))
  }, [])

  async function subscribe(code: string) {
    setBusy(code)
    setError(null)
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

          {data.checkout && data.checkout.status === 'checking' && (
            <p role="status" className="text-small text-muted">{t('settings.billing.checking')}</p>
          )}

          {!paid && (
            <>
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

          {error && (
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
