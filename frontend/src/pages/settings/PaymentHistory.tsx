import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { BillingPayment, BillingPaymentsPage, getBillingPayments } from '../../api'
import { Button, Skeleton, cn } from '../../components/ui'

// Kashier billing S5b — Settings › Billing › Payment history (owner only, like the tab). Newest first, 20 a page.
// The server says what each row is (status, period dates already in Cairo); this only formats it. Test-mode
// charges carry a "Test" chip. Payments made before receipts existed have no receipt number.

const SIZE = 20

function locale(lang: string) {
  return lang.startsWith('ar') ? 'ar-EG' : 'en-GB'
}

function money(amountMinor: number, lang: string) {
  return new Intl.NumberFormat(lang.startsWith('ar') ? 'ar-EG' : 'en-EG',
    { minimumFractionDigits: 2, maximumFractionDigits: 2 }).format(amountMinor / 100)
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
  paid: 'bg-success/10 text-success',
  declined: 'bg-danger/10 text-danger',
  not_charged: 'bg-elevated text-muted',
  processing: 'bg-warning/10 text-warning',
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

  return (
    <section className="space-y-3" data-testid="billing-history" aria-labelledby="billing-history-title">
      <div>
        <h3 id="billing-history-title" className="text-body font-semibold text-primary">{t('settings.billing.history.title')}</h3>
        <p className="text-caption text-muted mt-0.5">{t('settings.billing.history.receiptNote')}</p>
      </div>

      {error && (
        <p className="text-small text-danger bg-danger/10 border border-danger/25 rounded px-3 py-2" data-testid="billing-history-error">
          {t('settings.billing.history.loadError')}
        </p>
      )}
      {!data && !error && <Skeleton className="h-24 rounded-2xl" />}

      {data && rows.length === 0 && page === 0 && (
        <p className="text-small text-muted">{t('settings.billing.history.empty')}</p>
      )}

      {data && rows.length > 0 && (
        <div className="overflow-x-auto rounded-2xl border border-line bg-surface">
          <table className="w-full text-small">
            <thead>
              <tr className="text-caption uppercase tracking-wider text-muted text-start">
                <th scope="col" className="px-3 py-2 text-start font-medium">{t('settings.billing.history.date')}</th>
                <th scope="col" className="px-3 py-2 text-start font-medium">{t('settings.billing.history.description')}</th>
                <th scope="col" className="px-3 py-2 text-start font-medium">{t('settings.billing.history.period')}</th>
                <th scope="col" className="px-3 py-2 text-end font-medium">{t('settings.billing.history.amount')}</th>
                <th scope="col" className="px-3 py-2 text-start font-medium">{t('settings.billing.history.card')}</th>
                <th scope="col" className="px-3 py-2 text-start font-medium">{t('settings.billing.history.statusLabel')}</th>
                <th scope="col" className="px-3 py-2 text-start font-medium">{t('settings.billing.history.receipt')}</th>
              </tr>
            </thead>
            <tbody>
              {rows.map(p => (
                <tr key={p.id} className="border-t border-line" data-testid={`billing-payment-${p.id}`}>
                  <td className="px-3 py-2 whitespace-nowrap">{instantDate(p.date, lang)}</td>
                  <td className="px-3 py-2">
                    {description(p)}
                    {p.test && (
                      <span className="ms-2 inline-block rounded px-1.5 py-0.5 text-caption bg-warning/10 text-warning"
                        data-testid="billing-payment-test">{t('settings.billing.history.test')}</span>
                    )}
                  </td>
                  <td className="px-3 py-2 whitespace-nowrap">
                    {p.periodFrom && p.periodTo ? `${calendarDate(p.periodFrom, lang)} – ${calendarDate(p.periodTo, lang)}` : '—'}
                  </td>
                  <td className={cn('px-3 py-2 text-end whitespace-nowrap',
                    p.status === 'not_charged' && 'text-muted line-through')} data-testid="billing-payment-amount">
                    {t('settings.billing.price', { amount: money(p.amountMinor, lang) })}
                  </td>
                  <td className="px-3 py-2 whitespace-nowrap" dir="ltr">{card(p)}</td>
                  <td className="px-3 py-2 whitespace-nowrap">
                    <span className={cn('inline-block rounded px-1.5 py-0.5 text-caption', STATUS_STYLE[p.status])}>
                      {t(`settings.billing.history.status.${p.status}`)}
                    </span>
                  </td>
                  <td className="px-3 py-2 whitespace-nowrap" dir="ltr">{p.receiptNumber ?? '—'}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      {data && (page > 0 || data.hasMore) && (
        <div className="flex gap-2">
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
