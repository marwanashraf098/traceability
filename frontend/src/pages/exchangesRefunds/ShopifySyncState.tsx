import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { ExternalLink } from 'lucide-react'
import {
  ReturnRequestDetail, ShopifyExchangeHoldState, TransferCommandError, checkShopifySync, markShopifyRefundRecorded, markShopifySyncChecked, retryShopifySync,
} from '../../api'
import { Button, useToast } from '../../components/ui'

/** R2 — end blockers the drawer has copy for (ShopifyReturnSyncRules.endBlockers). */
const END_BLOCKERS = new Set(['item_pending', 'refund_not_recorded', 'exchange_fo_open'])

/** R3 — the refund record's states and their copy keys. */
const REFUND_COPY: Record<string, { key: string, tone: string }> = {
  recorded: { key: 'refundRecorded', tone: '' },
  waiting: { key: 'refundWaiting', tone: 'text-muted' },
  record_yourself_payment: { key: 'refundYourselfPayment', tone: 'text-warning-text' },
  record_yourself_permission: { key: 'refundYourselfPermission', tone: 'text-warning-text' },
  unconfirmed: { key: 'refundUnconfirmed', tone: 'text-warning-text' },
}

const REASONS = new Set([
  'pre_connect_order', 'not_a_shopify_order', 'store_not_connected', 'no_permission', 'nothing_to_return',
  'line_not_in_shopify', 'too_many_lines', 'not_fulfilled_in_shopify', 'not_returnable_in_shopify', 'request_ended',
  'exchange_not_yet', 'readback_mismatch', 'not_found_in_shopify', 'ended_in_shopify', 'several_returns_found',
])

/**
 * Shopify-native returns S5a — the request drawer's "Shopify" row: is this request's return in Shopify, and what a
 * person can do when it isn't sure (Try again / Check again / I checked it in Shopify). Rendered only when the backend
 * sends `shopifySync` (listed tenants with the feature on). Owner / manager only, like the drawer.
 */
export default function ShopifySyncState({ detail, onChanged }: {
  detail: ReturnRequestDetail
  onChanged: () => Promise<void>
}) {
  const { t, i18n } = useTranslation()
  const { toast } = useToast()
  const [busy, setBusy] = useState<'retry' | 'retryEnd' | 'check' | 'checked' | 'refundRecorded' | null>(null)
  // A refused action's reason, shown in the row itself (not only in a toast) — never a silent no-op.
  const [refused, setRefused] = useState<string | null>(null)
  const s = detail.shopifySync
  if (!s) return null
  const k = 'exchangesRefunds.requests.drawer.shopify'
  const reason = s.reason && REASONS.has(s.reason) ? t(`${k}.reasons.${s.reason}`) : null

  async function run(kind: 'retry' | 'retryEnd' | 'check' | 'checked' | 'refundRecorded') {
    setBusy(kind)
    setRefused(null)
    try {
      let message = t(kind === 'checked' ? `${k}.checkedDone` : kind === 'refundRecorded' ? `${k}.refundMarkedRecorded` : `${k}.started`)
      // R2: the same Try again endpoint ends a stuck close / cancel; Shopify may already show it ended.
      if (kind === 'retry' || kind === 'retryEnd') {
        const res = await retryShopifySync(detail.id)
        if (res && res.status === 'already_ended') message = t(`${k}.endAlreadyDone`)
      } else if (kind === 'refundRecorded') await markShopifyRefundRecorded(detail.id)
      else if (kind === 'check') await checkShopifySync(detail.id)
      else await markShopifySyncChecked(detail.id)
      toast({ tone: 'success', message })
      await onChanged()
    } catch (e) {
      const message = e instanceof TransferCommandError
        ? (i18n.language === 'ar' ? e.messageAr : e.messageEn)
        // A 404 without a code (request not found for this tenant) gets its own message, never the generic one.
        : e instanceof Error && e.message.startsWith('404')
          ? t(`${k}.notFound`)
          : t(`${k}.actionFailed`)
      setRefused(message)
      toast({ tone: 'error', message })
    } finally {
      setBusy(null)
    }
  }

  const link = s.adminUrl ? (
    <a href={s.adminUrl} target="_blank" rel="noreferrer"
      className="inline-flex items-center gap-1 text-small font-medium text-trace-blue hover:underline">
      {t(`${k}.openInShopify`)}<ExternalLink className="w-3 h-3" aria-hidden="true" />
    </a>
  ) : null

  let line: JSX.Element
  if (s.status === 'created' || s.status === 'resolved') {
    line = (
      <p data-testid="shopify-sync-created">
        {s.returnName
          ? <>{t(`${k}.created`)} · <bdi dir="ltr" className="font-medium">{s.returnName}</bdi></>
          : t(`${k}.createdNoName`)}
      </p>
    )
  } else if (s.status === 'waiting' || s.status === 'pending') {
    line = <p className="text-muted" data-testid="shopify-sync-waiting">
      {t(s.reason === 'awaiting_approval' ? `${k}.waitingApproval` : s.status === 'pending' ? `${k}.pending` : `${k}.waiting`)}
    </p>
  } else if (s.status === 'skipped') {
    line = <p className="text-muted" data-testid="shopify-sync-skipped">
      {t(`${k}.skipped`)}{reason ? ` — ${reason}` : ''}
    </p>
  } else if (s.status === 'failed') {
    line = <p className={s.attemptsExhausted ? 'text-critical' : 'text-muted'} data-testid="shopify-sync-failed">
      {t(s.attemptsExhausted ? `${k}.failedExhausted` : `${k}.failed`)}
    </p>
  } else if (s.status === 'failed_ambiguous') {
    line = <p className="text-warning-text" data-testid="shopify-sync-ambiguous">{t(`${k}.ambiguous`)}</p>
  } else {
    line = <p className="text-warning-text" data-testid="shopify-sync-review">
      {t(`${k}.review`)}{reason ? ` — ${reason}` : ''}
    </p>
  }

  return (
    <div className="space-y-1.5" data-testid="shopify-sync">
      {line}
      {s.outOfStep && <p className="text-small text-warning-text" data-testid="shopify-sync-out-of-step">{t(`${k}.outOfStep`)}</p>}
      {s.actionsNeedCheck && <p className="text-small text-warning-text" data-testid="shopify-sync-step-check">{t(`${k}.stepNeedsCheck`)}</p>}
      {s.canRetryEnd && <p className="text-small text-warning-text" data-testid="shopify-sync-end-stuck">{t(`${k}.endStuck`)}</p>}
      {(s.endBlockers ?? []).filter(b => END_BLOCKERS.has(b)).map(b => (
        <p key={b} className="text-small text-muted" data-testid={`shopify-sync-end-blocker-${b}`}>{t(`${k}.endBlockers.${b}`)}</p>
      ))}
      {(s.refunds ?? []).filter(r => REFUND_COPY[r.state]).map(r => (
        <p key={r.id} className={`text-small ${REFUND_COPY[r.state].tone}`} data-testid={`shopify-sync-refund-${r.state}`}>
          {t(`${k}.${REFUND_COPY[r.state].key}`, { amount: formatAmount(r.amount) })}
        </p>
      ))}
      {s.refundVoidedAfterRecorded && (
        <p className="text-small text-warning-text" data-testid="shopify-sync-refund-voided">{t(`${k}.refundVoidedAfterRecorded`)}</p>
      )}
      {s.exchangeHold && <ExchangeHoldSteps hold={s.exchangeHold} />}
      {link}
      {refused && <p role="alert" className="text-small text-critical" data-testid="shopify-sync-refused">{refused}</p>}
      {(s.canRetry || s.canRetryEnd || s.status === 'failed_ambiguous' || s.canMarkChecked || s.canMarkRefundRecorded) && (
        <div className="flex flex-wrap gap-2">
          {s.status === 'failed_ambiguous' && (
            <Button size="sm" variant="outline" loading={busy === 'check'} disabled={busy != null} onClick={() => run('check')}>
              {t(`${k}.checkAgain`)}
            </Button>
          )}
          {s.canRetry && (
            <Button size="sm" variant="outline" loading={busy === 'retry'} disabled={busy != null} onClick={() => run('retry')}>
              {t(s.status === 'failed_ambiguous' ? `${k}.notInShopifyRetry` : `${k}.retry`)}
            </Button>
          )}
          {s.canRetryEnd && (
            <Button size="sm" variant="outline" loading={busy === 'retryEnd'} disabled={busy != null} onClick={() => run('retryEnd')}>
              {t(`${k}.retryEnd`)}
            </Button>
          )}
          {s.canMarkRefundRecorded && (
            <Button size="sm" variant="outline" loading={busy === 'refundRecorded'} disabled={busy != null}
              onClick={() => run('refundRecorded')} data-testid="shopify-sync-mark-refund-recorded">
              {t(`${k}.markRefundRecorded`)}
            </Button>
          )}
          {s.canMarkChecked && (
            <Button size="sm" variant="outline" loading={busy === 'checked'} disabled={busy != null} onClick={() => run('checked')}>
              {t(`${k}.markChecked`)}
            </Button>
          )}
        </div>
      )}
    </div>
  )
}

const HOLD_STEPS = new Set(['put_aside', 'released', 'shipped', 'fulfilled_in_shopify', 'undone'])
const HOLD_ACTIONS = new Set(['fulfil_in_shopify', 'undo_in_shopify', 'hold_in_shopify'])
const HOLD_WARNINGS = new Set(['stale_balance', 'price_unmatched', 'processed_no_refund'])

/** R4 — the exchange item Traced put aside in Shopify: the steps so far, what a person must do, what Shopify shows. */
function ExchangeHoldSteps({ hold }: { hold: ShopifyExchangeHoldState }) {
  const { t } = useTranslation()
  const k = 'exchangesRefunds.requests.drawer.shopify.exchangeHold'
  return (
    <div className="space-y-1 text-small" data-testid="shopify-exchange-hold">
      <p className="font-medium">{t(`${k}.title`)}</p>
      <ol className="space-y-0.5">
        {hold.steps.filter(st => HOLD_STEPS.has(st)).map(st => (
          <li key={st} data-testid={`shopify-exchange-hold-step-${st}`}>
            {st === 'shipped'
              ? (hold.trackingNumber
                ? <>{t(`${k}.steps.shipped`)} <bdi dir="ltr" className="font-medium">{hold.trackingNumber}</bdi></>
                : t(`${k}.steps.shippedNoTracking`))
              : t(`${k}.steps.${st}`)}
          </li>
        ))}
      </ol>
      {hold.action && HOLD_ACTIONS.has(hold.action) && (
        <p role="alert" className="text-warning-text" data-testid={`shopify-exchange-hold-action-${hold.action}`}>
          {t(`${k}.actions.${hold.action}`)}
        </p>
      )}
      {hold.note === 'released_not_approved' && (
        <p className="text-muted" data-testid="shopify-exchange-hold-note-released_not_approved">
          {hold.releaseDays ? t(`${k}.notes.released_not_approved`, { days: hold.releaseDays })
            : t(`${k}.notes.released_not_approved_keep`)}
        </p>
      )}
      {hold.note === 'new_return_coming' && (
        <p className="text-muted" data-testid="shopify-exchange-hold-note-new_return_coming">{t(`${k}.notes.new_return_coming`)}</p>
      )}
      {(hold.warnings ?? []).filter(w => HOLD_WARNINGS.has(w.code)).map(w => (
        <p key={w.code} className="text-warning-text" data-testid={`shopify-exchange-hold-warning-${w.code}`}>
          {t(`${k}.warnings.${w.code}`, { amount: w.amount ? formatAmount(w.amount) : '' })}
        </p>
      ))}
    </div>
  )
}

/** "900.00" → "900" / "149.50" → "149.50" — Latin digits in both languages, like the drawer's formatMoney. */
function formatAmount(amount: string) {
  const n = Number(amount)
  if (!Number.isFinite(n)) return amount
  const whole = Math.abs(n % 1) < 0.005
  return n.toLocaleString('en-US', { minimumFractionDigits: whole ? 0 : 2, maximumFractionDigits: whole ? 0 : 2 })
}
