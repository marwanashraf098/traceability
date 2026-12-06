import { useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { CheckoutStatus, getCurrentCheckout } from '../../api'
import { stripBillingReturnQuery } from '../../billingReturnStrip'

// Kashier billing S4 — where Kashier sends the owner back after the hosted payment page. The query Kashier adds was
// already removed by billingReturnStrip (imported first by main.tsx); this page strips again before its first render
// as a backstop and NEVER reads it. It only asks the server what happened (GET /billing/checkout/current) — the
// redirect never activates anything; the server waits for Kashier's own confirmation.

const POLL_MS = 3000
const GIVE_UP_MS = 3 * 60 * 1000

export default function BillingReturn() {
  stripBillingReturnQuery()   // before render; a no-op once main.tsx has done it
  const { t } = useTranslation()
  const [status, setStatus] = useState<CheckoutStatus | 'error' | null>(null)
  // Change card: the same poll, its own copy (the new card, never the old plan text).
  const [cardUpdate, setCardUpdate] = useState<{ brand?: string; last4?: string } | null>(null)
  const [slow, setSlow] = useState(false)
  const started = useRef(Date.now())

  useEffect(() => {
    let cancelled = false
    let timer: ReturnType<typeof setTimeout> | undefined
    const poll = () => {
      getCurrentCheckout()
        .then(c => {
          if (cancelled) return
          setStatus(c.status)
          setCardUpdate(c.kind === 'card_update' ? (c.card ?? {}) : null)
          if (c.status === 'confirming' || c.status === 'checking') {
            if (Date.now() - started.current > GIVE_UP_MS) { setSlow(true); return }
            timer = setTimeout(poll, POLL_MS)
          }
        })
        .catch(() => { if (!cancelled) setStatus('error') })
    }
    poll()
    return () => { cancelled = true; if (timer) clearTimeout(timer) }
  }, [])

  const key = status === null ? 'confirming'
    : status === 'confirming' && slow ? 'slow'
    : status === 'none' ? 'none'
    : status
  const done = key !== 'confirming' && key !== 'checking'
  const cardKey = cardUpdate && key !== 'none' && key !== 'error' ? `billing.return.cardUpdate.${key}` : null
  const cardLabel = cardUpdate?.last4 ? `${cardUpdate.brand ?? t('settings.billing.history.cardFallback')} •••• ${cardUpdate.last4}` : null
  const title = cardKey ? t(`${cardKey}.title`) : t(`billing.return.${key}.title`)
  const body = !cardKey ? t(`billing.return.${key}.body`)
    : key === 'active' ? (cardLabel ? t(`${cardKey}.body`, { card: cardLabel }) : t(`${cardKey}.bodyNoCard`))
    : t(`${cardKey}.body`)

  return (
    <div className="min-h-[60vh] flex items-center justify-center px-4">
      <div className="max-w-md w-full rounded-2xl border border-line bg-surface p-6 text-center space-y-3"
        data-testid="billing-return" data-status={key} data-kind={cardUpdate ? 'card_update' : undefined}>
        <h1 className="text-h3 text-primary" role="status" aria-live="polite">{title}</h1>
        <p className="text-small text-muted">{body}</p>
        {done && (
          <Link to={cardUpdate ? '/settings?tab=billing#payment-method' : '/settings?tab=billing'} className="inline-block text-small text-trace-blue hover:text-trace-blue-hover">
            {t('billing.return.back')}
          </Link>
        )}
      </div>
    </div>
  )
}
