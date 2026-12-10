import { useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { BillingOverview, ServerMessageError, isKashierPaymentUrl, startCardUpdate } from '../../api'
import { CreditCard } from 'lucide-react'
import { Button, Modal, cn } from '../../components/ui'
import { BillingError, cairoDate } from './billingUi'

// Change card — Settings › Billing › Payment method (design: "Traced — Settings › Billing restyle", board
// PaymentMethod). Shown for the saved card of an active / past_due subscription, and (with `cardUpdate` sent —
// TRACED_BILLING_CARD_UPDATE_ENABLED) the "no card" note; the Change card button needs `cardUpdate`. An ACTIVE
// subscriber confirms, then leaves for Kashier's hosted page (a 1.00 EGP card check, kept); the server saves the card
// after Kashier confirms. A past_due store sees its card read-only — paying with another card is the past-due panel's.

export default function PaymentMethodCard({ data }: { data: BillingOverview }) {
  const { t, i18n } = useTranslation()
  const [confirm, setConfirm] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const ref = useRef<HTMLElement>(null)
  const lang = i18n.language === 'ar' ? 'ar' : 'en'

  // The card-expiring email links to /settings?tab=billing#payment-method.
  useEffect(() => {
    if (window.location.hash === '#payment-method') ref.current?.scrollIntoView?.({ block: 'start' })
  }, [])

  const sub = data.subscription
  const card = data.card
  // No-save-card fallback: no Change card while no card can be saved / charged (the server also sends no cardUpdate
  // while KASHIER_SAVE_CARD_ENABLED is false).
  const update = data.noSavedCard ? undefined : data.cardUpdate
  const active = sub.state === 'active'
  const pastDue = sub.state === 'past_due'
  const label = card ? `${card.brand ?? t('settings.billing.history.cardFallback')} •••• ${card.last4 ?? '????'}` : ''
  const expiry = card?.expMonth && card?.expYear ? `${String(card.expMonth).padStart(2, '0')}/${card.expYear}` : null
  const expiring = active && !!card?.expiringSoon
  const renewal = sub.currentPeriodEnd ? cairoDate(sub.currentPeriodEnd, lang, false) : ''
  const canChange = active && !!update?.available && !update?.processing

  async function go() {
    setBusy(true)
    setError(null)
    try {
      const r = await startCardUpdate()
      if (!isKashierPaymentUrl(r.redirectUrl)) throw new Error('bad_redirect')
      window.location.assign(r.redirectUrl)
    } catch (e) {
      setConfirm(false)
      setError(e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('settings.billing.paymentMethod.startError'))
      setBusy(false)
    }
  }

  return (
    <section ref={ref} id="payment-method" aria-labelledby="payment-method-title"
      className="rounded-2xl border border-line bg-surface px-6 max-sm:px-4 py-5 flex flex-col gap-3.5 scroll-mt-4"
      data-testid="billing-payment-method">
      <div className="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-1">
        <h3 id="payment-method-title" className="text-[18px] font-bold text-primary">
          {t('settings.billing.paymentMethod.title')}
        </h3>
        {card && active && <p className="text-small text-muted">{t('settings.billing.paymentMethod.subtitle')}</p>}
      </div>

      {!card && (
        <div className="flex items-center gap-3 rounded-xl border border-dashed border-line px-4 py-3.5">
          <CreditCard size={24} strokeWidth={1.75} aria-hidden="true" className="text-muted flex-shrink-0" />
          <p className="text-small text-muted">{t('settings.billing.paymentMethod.none')}</p>
        </div>
      )}

      {card && (
        <div className={cn('flex flex-wrap items-center justify-between gap-4 rounded-xl border px-4 py-3.5',
          expiring ? 'border-warning/40 bg-warning/[0.08]' : 'border-line')}
          data-testid={expiring ? 'billing-card-expiring' : undefined}>
          <div className="flex items-center gap-3.5 min-w-0">
          <span aria-hidden="true"
            className="w-12 h-8 rounded-md bg-elevated border border-line flex items-center justify-center text-muted flex-shrink-0">
            <CreditCard size={18} strokeWidth={1.75} />
          </span>
          <div className="flex flex-col gap-0.5 min-w-0">
            <span className="text-body font-semibold text-primary" dir="ltr">{label}</span>
            {expiry && (
              <span className={cn('text-small', expiring ? 'text-warning-text font-medium' : 'text-muted')}>
                {expiring && renewal
                  ? t('settings.billing.paymentMethod.expiresBeforeRenewal', { expiry, date: renewal })
                  : t('settings.billing.paymentMethod.expires', { expiry })}
              </span>
            )}
          </div>
          </div>
          {active && update?.available && (
            <span data-testid="billing-change-card">
              <Button variant={expiring ? 'primary' : 'secondary'} onClick={() => { setError(null); setConfirm(true) }}
                disabled={!canChange || busy}>
                {t('settings.billing.paymentMethod.change')}
              </Button>
            </span>
          )}
        </div>
      )}

      {expiring && <p className="text-small text-muted">{t('settings.billing.paymentMethod.expiringNote')}</p>}
      {active && update?.processing && (
        <p role="status" className="text-small text-muted">{t('settings.billing.paymentMethod.processing')}</p>
      )}
      {pastDue && card && <p className="text-small text-muted">{t('settings.billing.paymentMethod.pastDue')}</p>}
      {error && <BillingError testId="billing-payment-method-error">{error}</BillingError>}

      {confirm && (
        <Modal title={t('settings.billing.paymentMethod.dialog.title')} onClose={() => !busy && setConfirm(false)}>
          <div className="space-y-3 text-small text-primary" role="dialog" aria-label={t('settings.billing.paymentMethod.dialog.title')}
            data-testid="billing-change-card-dialog">
            <p>{t('settings.billing.paymentMethod.dialog.intro')}</p>
            <ul className="list-disc ps-5 space-y-1">
              <li>{t('settings.billing.paymentMethod.dialog.same')}</li>
              <li>{t('settings.billing.paymentMethod.dialog.renewals')}</li>
              {card && <li>{t('settings.billing.paymentMethod.dialog.removed', { card: label })}</li>}
            </ul>
            <p className="rounded-lg bg-elevated px-3 py-2 text-muted" data-testid="billing-change-card-charge">
              {t('settings.billing.paymentMethod.dialog.charge')}
            </p>
            <div className="flex justify-end gap-2 pt-1">
              <Button variant="secondary" onClick={() => setConfirm(false)} disabled={busy}>
                {t('settings.billing.paymentMethod.dialog.back')}
              </Button>
              <span data-testid="billing-change-card-continue">
                <Button onClick={go} loading={busy}>
                  {t('settings.billing.paymentMethod.dialog.continue')}
                </Button>
              </span>
            </div>
          </div>
        </Modal>
      )}
    </section>
  )
}
