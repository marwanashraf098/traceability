import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { BillingPayment, BillingPaymentsPage, getBillingPayments } from '../../api'
import { Button, Skeleton, cn } from '../../components/ui'
import { BillingError, egp } from './billingUi'

// Kashier billing S5b — Settings › Billing › Payment history (owner only, like the tab). Newest first, 20 a page.
// The server says what each row is (status, period dates already in Cairo); this only formats it. Test-mode
// charges carry a "Test" chip. Payments made before receipts existed have no receipt number.

const SIZE = 20

function locale(lang: string) {
  return lang.startsWith('ar') ? 'ar-EG' : 'en-GB'
}

function instantDate(iso: string, lang: string) {
  return new Date(iso).toLocaleDateString(locale(lang),
    { day: 'numeric', month: 'short', year: 'numeric', timeZone: 'Africa/Cairo' })
}

/** A Cairo calendar date from the server ("2026-12-02"). */
function calendarDate(day: string, lang: string) {
  return new Date(`${day}T00:00:00Z`).toLocaleDateString(locale(lang),
    { day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC' })
}

const STATUS_STYLE: Record<BillingPayment['status'], string> = {
  paid: 'bg-success/10 text-success-text',
  declined: 'bg-danger/10 text-danger',
  not_charged: 'bg-elevated text-muted',
  processing: 'bg-warning/10 text-warning-text',
  charged_back: 'bg-danger/10 text-danger',
}

export default function PaymentHistory() {
  const { t, i18n } = useTranslation()
  const lang = i18n.language
  const [page, setPage] = useState(0)
  const [data, setData] = useState<BillingPaymentsPage | null>(null)
  const [error, setError] = useState(false)

  useEffect(() => {
    let live = true
    setError(false)
    getBillingPayments(page, SIZE)
      .then(d => { if (live) setData(d) })
      .catch(() => { if (live) setError(true) })
    return () => { live = false }
  }, [page])

  const rows = data?.payments ?? []

  function description(p: BillingPayment) {
    const plan = p.planCode ? t(`settings.billing.plans.${p.planCode}`, { defaultValue: p.planCode }) : ''
    const iv = p.interval ? t(`settings.billing.interval.${p.interval}`, { defaultValue: p.interval }) : ''
    return [plan, iv, t(`settings.billing.history.${p.kind}`)].filter(Boolean).join(' · ')
  }

  function card(p: BillingPayment) {
    if (!p.card) return '—'
    const brand = p.card.brand ?? t('settings.billing.history.cardFallback')
    return p.card.last4 ? `${brand} •••• ${p.card.last4}` : brand
  }

  const pill = (p: BillingPayment) => (
    <span className={cn('inline-block rounded-full px-2.5 py-0.5 text-caption font-semibold', STATUS_STYLE[p.status])}>
      {t(`settings.billing.history.status.${p.status}`)}
    </span>
  )
  const amount = (p: BillingPayment) => t('settings.billing.price', { amount: egp(p.amountMinor, lang) })

  return (
    <section data-testid="billing-history" aria-labelledby="billing-history-title"
      className="rounded-2xl border border-line bg-surface overflow-hidden">
      <div className="px-5 max-sm:px-4 pt-5 pb-3 flex flex-wrap items-baseline justify-between gap-2">
        <h3 id="billing-history-title" className="text-[18px] font-bold text-primary">{t('settings.billing.history.title')}</h3>
        <p className="text-small text-muted">{t('settings.billing.history.receiptNote')}</p>
      </div>

      {error && (
        <div className="px-5 max-sm:px-4 pb-4">
          <BillingError testId="billing-history-error">{t('settings.billing.history.loadError')}</BillingError>
        </div>
      )}
      {!data && !error && <div className="px-5 pb-5"><Skeleton className="h-24 rounded-xl" /></div>}

      {data && rows.length === 0 && page === 0 && (
        <p className="px-5 max-sm:px-4 pb-5 text-small text-muted">{t('settings.billing.history.empty')}</p>
      )}

      {data && rows.length > 0 && (
        <>
          <div className="overflow-x-auto max-sm:hidden">
            <table className="w-full text-small">
              <thead>
                <tr className="text-caption uppercase tracking-wider text-muted text-start border-b border-line">
                  <th scope="col" className="px-4 py-2.5 text-start font-semibold">{t('settings.billing.history.date')}</th>
                  <th scope="col" className="px-4 py-2.5 text-start font-semibold">{t('settings.billing.history.description')}</th>
                  <th scope="col" className="px-4 py-2.5 text-start font-semibold">{t('settings.billing.history.period')}</th>
                  <th scope="col" className="px-4 py-2.5 text-end font-semibold">{t('settings.billing.history.amount')}</th>
                  <th scope="col" className="px-4 py-2.5 text-start font-semibold">{t('settings.billing.history.card')}</th>
                  <th scope="col" className="px-4 py-2.5 text-start font-semibold">{t('settings.billing.history.statusLabel')}</th>
                  <th scope="col" className="px-4 py-2.5 text-start font-semibold">{t('settings.billing.history.receipt')}</th>
                </tr>
              </thead>
              <tbody>
                {rows.map(p => (
                  <tr key={p.id} className="border-b border-line last:border-b-0" data-testid={`billing-payment-${p.id}`}>
                    <td className="px-4 py-3.5 whitespace-nowrap">{instantDate(p.date, lang)}</td>
                    <td className="px-4 py-3.5">
                      {description(p)}
                      {p.test && (
                        <span className="ms-2 inline-block rounded-full px-2 py-0.5 text-caption font-semibold bg-warning/10 text-warning-text"
                          data-testid="billing-payment-test">{t('settings.billing.history.test')}</span>
                      )}
                    </td>
                    <td className="px-4 py-3.5 whitespace-nowrap text-muted">
                      {p.periodFrom && p.periodTo ? `${calendarDate(p.periodFrom, lang)} – ${calendarDate(p.periodTo, lang)}` : '—'}
                    </td>
                    <td className={cn('px-4 py-3.5 text-end whitespace-nowrap font-semibold tabular-nums',
                      p.status === 'not_charged' && 'text-muted font-normal line-through')} data-testid="billing-payment-amount">
                      {amount(p)}
                    </td>
                    <td className="px-4 py-3.5 whitespace-nowrap" dir="ltr">{card(p)}</td>
                    <td className="px-4 py-3.5 whitespace-nowrap">{pill(p)}</td>
                    <td className="px-4 py-3.5 whitespace-nowrap text-primary/80" dir="ltr">{p.receiptNumber ?? '—'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>

          {/* Below 640 px: one row per payment (board Mobile) — description, date · receipt, amount, status. */}
          <ul className="sm:hidden px-4" data-testid="billing-history-list">
            {rows.map(p => (
              <li key={p.id} className="flex justify-between gap-3 py-2.5 border-b border-line last:border-b-0 text-small">
                <div className="min-w-0">
                  <p className="font-semibold text-primary">
                    {description(p)}
                    {p.test && <span className="ms-2 inline-block rounded-full px-2 py-0.5 text-caption font-semibold bg-warning/10 text-warning-text">{t('settings.billing.history.test')}</span>}
                  </p>
                  <p className="text-caption text-muted">
                    {instantDate(p.date, lang)}
                    {p.receiptNumber && <> · <span dir="ltr">{p.receiptNumber}</span></>}
                  </p>
                </div>
                <div className="text-end flex-shrink-0 flex flex-col items-end gap-1">
                  <span className={cn('font-semibold tabular-nums', p.status === 'not_charged' && 'text-muted font-normal line-through')}>
                    {amount(p)}
                  </span>
                  {pill(p)}
                </div>
              </li>
            ))}
          </ul>
        </>
      )}

      {data && (page > 0 || data.hasMore) && (
        <div className="flex justify-end gap-2 px-4 py-3 border-t border-line">
          <Button variant="secondary" size="sm" disabled={page === 0} onClick={() => setPage(p => Math.max(0, p - 1))}>
            {t('settings.billing.history.newer')}
          </Button>
          <Button variant="secondary" size="sm" disabled={!data.hasMore} onClick={() => setPage(p => p + 1)}>
            {t('settings.billing.history.older')}
          </Button>
        </div>
      )}
    </section>
  )
}
