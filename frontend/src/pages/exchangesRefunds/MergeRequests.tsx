import { MouseEvent, useEffect, useId, useState } from 'react'
import type { TFunction } from 'i18next'
import { Trans, useTranslation } from 'react-i18next'
import { AlertCircle, Info, Layers } from 'lucide-react'
import {
  approveTogether, cancelReplacementOrder, getApproveTogether,
  ApproveTogetherPreview, ReturnRequestDetail, SameOrderRequests, TransferCommandError,
} from '../../api'
import { Button, Skeleton, useToast } from '../../components/ui'
import { formatMoney, shortDate } from './requestFormat'
import { BostaWaybillNotice, Dialog } from './RequestLifecycle'

/**
 * Merge exchange requests (2026-12-01) — the merchant side. A customer who sent two portal exchange requests for one
 * order would get two courier trips; "Approve together" approves them as ONE (the oldest keeps every item, the others
 * close as 'merged' — never "rejected"). The API decides everything (RequestMerge on the backend): which requests,
 * whether they can be combined (blockedReason), the survivor and the summed amounts. Every key is absent when it
 * doesn't apply, so a request without a same-order sibling renders exactly as before.
 */

const P = 'exchangesRefunds.requests.merge'

/** A typed 409's message in the user's language; else the generic "couldn't do that". */
function errorText(t: TFunction, lang: string, e: unknown): string {
  if (e instanceof TransferCommandError) return lang === 'ar' ? e.messageAr : e.messageEn
  return t('exchangesRefunds.requests.drawer.actionFailed')
}

/** Why these requests can't be approved together (a MERGE_* code → words). */
export function blockedReasonText(t: TFunction, code: string | undefined | null): string {
  return t(`${P}.blocked.${code ?? 'generic'}`, { defaultValue: t(`${P}.blocked.generic`) })
}

/** "2 requests on #3613" — the same look as the S2 Duplicate chip. */
export function SameOrderChip({ count, orderNumber }: { count: number; orderNumber: string | null }) {
  const { t } = useTranslation()
  return (
    <span data-testid="same-order-chip"
      className="inline-flex items-center gap-1 px-2 py-0.5 rounded-md bg-[#FBE7E5] text-[#9B241D] text-[12px] font-semibold">
      <Layers size={12} strokeWidth={2.4} aria-hidden />
      <span>
        <Trans t={t} i18nKey={`${P}.chip`} values={{ count, order: orderNumber ?? '—' }} components={{ x: <bdi /> }} />
      </span>
    </span>
  )
}

/** "Same order — already booked (RR-XXXX)". */
export function SameOrderBookedChip({ reference }: { reference: string }) {
  const { t } = useTranslation()
  return (
    <span data-testid="same-order-booked-chip"
      className="inline-flex px-2 py-0.5 rounded-md bg-[#FDEBD8] text-[#8A4207] text-[12px] font-semibold">
      <span>
        <Trans t={t} i18nKey={`${P}.bookedChip`} values={{ reference }} components={{ x: <bdi className="font-mono" /> }} />
      </span>
    </span>
  )
}

/**
 * The "Approve together" button (list row and drawer footer). Disabled with the reason shown when the API says the
 * requests can't be combined. Opens the confirm dialog; onDone gets the surviving request's id.
 */
export function ApproveTogetherAction({
  requestId, same, onDone, compact = false, disabled = false,
}: {
  requestId: string
  same: SameOrderRequests
  onDone: (survivorId: string) => void | Promise<void>
  /** The list row: a small button that never opens the row's drawer. */
  compact?: boolean
  disabled?: boolean
}) {
  const { t } = useTranslation()
  const [open, setOpen] = useState(false)
  const reasonId = useId()
  const blocked = !same.canApproveTogether
  const stop = (e: MouseEvent) => e.stopPropagation()
  return (
    <span className={compact ? 'flex flex-col items-start gap-0.5' : 'flex flex-col items-end gap-1'} onClick={stop}
      onKeyDown={e => e.stopPropagation()}
      data-testid="approve-together-action">
      {compact ? (
        <button type="button" disabled={blocked || disabled}
          aria-describedby={blocked ? reasonId : undefined}
          title={blocked ? blockedReasonText(t, same.blockedReason) : undefined}
          onClick={e => { e.stopPropagation(); setOpen(true) }}
          className="h-8 px-2.5 rounded-md border border-[#3656E0] text-[#2440B8] text-[13px] font-semibold bg-white
            hover:bg-[#F4F7FF] disabled:border-[#CDD3DC] disabled:text-[#8A919E] disabled:bg-[#F6F7F9] disabled:cursor-not-allowed"
          data-testid="approve-together">
          {t(`${P}.approveTogether`)}
        </button>
      ) : (
        <span data-testid="approve-together" title={blocked ? blockedReasonText(t, same.blockedReason) : undefined}>
          <Button variant="outline" disabled={blocked || disabled} onClick={() => setOpen(true)}>
            {t(`${P}.approveTogether`)}
          </Button>
        </span>
      )}
      {blocked && (
        <span id={reasonId} className="text-[12px] text-[#5B6270]" data-testid="approve-together-blocked">
          {blockedReasonText(t, same.blockedReason)}
        </span>
      )}
      {open && (
        <ApproveTogetherDialog requestId={requestId} onClose={() => setOpen(false)}
          onDone={async id => { setOpen(false); await onDone(id) }} />
      )}
    </span>
  )
}

/**
 * The confirm dialog: GET /approve-together → the references being combined, which one survives, the summed COD;
 * Confirm → POST {requestIds}. A 409 (code + message_en / message_ar) is shown in the user's language.
 */
export function ApproveTogetherDialog({ requestId, onClose, onDone }: {
  requestId: string
  onClose: () => void
  onDone: (survivorId: string) => void | Promise<void>
}) {
  const { t, i18n } = useTranslation()
  const { toast } = useToast()
  const id = useId()
  const lang = i18n.language
  const [preview, setPreview] = useState<ApproveTogetherPreview | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    let live = true
    getApproveTogether(requestId)
      .then(p => { if (live) setPreview(p) })
      .catch(e => { if (live) setLoadError(e instanceof TransferCommandError ? errorText(t, lang, e) : t(`${P}.loadError`)) })
    return () => { live = false }
  }, [requestId, t, lang])

  async function confirm() {
    if (!preview) return
    setBusy(true)
    setError(null)
    try {
      const r = await approveTogether(requestId, preview.requestIds)
      toast({ tone: 'success', message: t(`${P}.done`, { reference: r?.reference ?? preview.survivorReference }) })
      await onDone(r?.requestId ?? requestId)
    } catch (e) {
      setError(errorText(t, lang, e))
    } finally {
      setBusy(false)
    }
  }

  const amounts = preview?.amounts
  const collect = amounts ? Number(amounts.collect) : 0
  const owed = amounts ? Number(amounts.customerOwed) : 0
  return (
    <Dialog labelledBy={`${id}-title`} onClose={onClose} width="max-w-[520px]">
      <div data-testid="approve-together-dialog" className="space-y-4" onClick={e => e.stopPropagation()}>
        <div className="space-y-1">
          <h2 id={`${id}-title`} className="text-h3 text-primary">
            {t(`${P}.dialogTitle`, { count: preview?.count ?? 2 })}
          </h2>
          <p className="text-body text-secondary">{t(`${P}.dialogBody`)}</p>
        </div>

        {!preview && !loadError && (
          <div className="space-y-2" aria-busy="true">
            <span className="sr-only">{t(`${P}.loading`)}</span>
            <Skeleton className="h-10 w-full" />
            <Skeleton className="h-10 w-full" />
          </div>
        )}
        {loadError && (
          <p className="text-body text-critical-text" role="alert" data-testid="approve-together-load-error">{loadError}</p>
        )}

        {preview && (
          <>
            <ul className="rounded-xl border border-line divide-y divide-line" data-testid="approve-together-requests">
              {preview.requests.map(r => (
                <li key={r.id} className="px-4 py-2.5 flex items-center gap-3" data-testid="approve-together-request">
                  <bdi className="font-mono font-semibold text-primary">{r.reference}</bdi>
                  <span className="text-small text-muted">{t(`${P}.itemsCount`, { count: r.items })}</span>
                  <span className="flex-1" />
                  <span className="text-small text-muted">{shortDate(lang, r.createdAt)}</span>
                </li>
              ))}
            </ul>
            <p className="text-body text-primary" data-testid="approve-together-survivor">
              <Trans t={t} i18nKey={`${P}.survivor`} values={{ reference: preview.survivorReference }}
                components={{ x: <bdi className="font-mono font-semibold" /> }} />
            </p>
            {collect > 0 && (
              <p className="text-body font-semibold text-primary" data-testid="approve-together-collect">
                {t(`${P}.collect`, { amount: formatMoney(amounts!.collect, amounts!.currency || 'EGP') })}
              </p>
            )}
            {collect <= 0 && owed > 0 && (
              <p className="text-body font-semibold text-primary" data-testid="approve-together-owed">
                {t(`${P}.owed`, { amount: formatMoney(amounts!.customerOwed, amounts!.currency || 'EGP') })}
              </p>
            )}
            {!preview.canApproveTogether && (
              <p className="text-body text-critical-text" role="alert" data-testid="approve-together-dialog-blocked">
                {blockedReasonText(t, preview.blockedReason)}
              </p>
            )}
          </>
        )}

        {error && (
          <p className="text-body text-critical-text" role="alert" data-testid="approve-together-error">{error}</p>
        )}

        <div className="flex justify-end gap-2">
          <Button variant="outline" disabled={busy} onClick={onClose}>{t('exchangesRefunds.requests.drawer.cancel')}</Button>
          <Button loading={busy} disabled={busy || !preview || !preview.canApproveTogether} onClick={confirm}>
            {t(`${P}.confirm`)}
          </Button>
        </div>
      </div>
    </Dialog>
  )
}

/**
 * Plain "Approve" on an exchange whose order has other requests waiting: a soft warning first (one trip each),
 * with "Approve together" one click away.
 */
export function ApproveAloneDialog({ count, busy, onApprove, onTogether, onClose, canTogether }: {
  count: number
  busy: boolean
  onApprove: () => void
  onTogether: () => void
  onClose: () => void
  canTogether: boolean
}) {
  const { t } = useTranslation()
  const id = useId()
  return (
    <Dialog labelledBy={`${id}-title`} onClose={onClose} width="max-w-[500px]">
      <div data-testid="approve-alone-dialog" className="space-y-4">
        <h2 id={`${id}-title`} className="text-h3 text-primary">{t(`${P}.soloTitle`)}</h2>
        <div className="flex gap-2.5 rounded-lg px-3.5 py-3 border border-warning/30 bg-warning/[0.08]">
          <AlertCircle size={18} strokeWidth={2} className="flex-shrink-0 mt-0.5 text-warning-text" aria-hidden />
          <p className="text-body text-primary" data-testid="approve-alone-warning">{t(`${P}.soloWarning`, { count })}</p>
        </div>
        <div className="flex flex-wrap justify-end gap-2">
          <Button variant="outline" disabled={busy} onClick={onClose}>{t('exchangesRefunds.requests.drawer.cancel')}</Button>
          {canTogether && (
            <Button variant="outline" disabled={busy} onClick={onTogether}>{t(`${P}.approveTogether`)}</Button>
          )}
          <Button loading={busy} disabled={busy} onClick={onApprove}>
            {t(`${P}.soloConfirm`)}
          </Button>
        </div>
      </div>
    </Dialog>
  )
}

/**
 * The drawer's merge notices (all absent → nothing rendered): combined into another request (a link that opens it),
 * which requests were combined into this one, a replacement order that couldn't be cancelled (+ Cancel replacement
 * order), and a Bosta waybill the merchant must cancel in Bosta.
 */
export function MergeNotices({ detail, onChanged, onOpenRequest }: {
  detail: ReturnRequestDetail
  onChanged: () => Promise<void> | void
  onOpenRequest?: (id: string) => void
}) {
  const { t, i18n } = useTranslation()
  const { toast } = useToast()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const into = detail.mergedInto
  const from = detail.mergedFrom && detail.mergedFrom.length > 0 ? detail.mergedFrom : null
  const replacement = detail.replacementToCancel
  const awb = detail.bostaWaybillToCancel
  if (!into && !from && !replacement && !awb) return null

  async function cancelReplacement() {
    setBusy(true)
    setError(null)
    try {
      await cancelReplacementOrder(detail.id)
      toast({ tone: 'success', message: t(`${P}.cancelReplacementDone`) })
      await onChanged()
    } catch (e) {
      setError(errorText(t, i18n.language, e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="px-6 pt-4 space-y-2.5" data-testid="merge-notices">
      {into && (
        <div className="flex gap-2.5 rounded-lg px-3.5 py-3 border border-info/30 bg-info/[0.08]" data-testid="merged-into">
          <Info size={18} strokeWidth={2} className="flex-shrink-0 mt-0.5 text-info" aria-hidden />
          <div className="min-w-0">
            <p className="text-body font-semibold text-primary">
              {t(`${P}.mergedInto`)}{' '}
              <a href={`/exchanges?tab=requests&request=${encodeURIComponent(into.id)}`}
                className="font-mono text-trace-blue hover:underline" data-testid="merged-into-link"
                onClick={e => { if (onOpenRequest) { e.preventDefault(); onOpenRequest(into.id) } }}>
                <bdi>{into.reference}</bdi>
              </a>
            </p>
            <p className="text-small text-secondary">{t(`${P}.mergedIntoHint`)}</p>
          </div>
        </div>
      )}
      {from && (
        <p className="flex gap-2 items-start text-body text-primary rounded-lg px-3.5 py-2.5 bg-elevated" data-testid="merged-from">
          <Layers size={16} strokeWidth={2} className="flex-shrink-0 mt-0.5 text-muted" aria-hidden />
          <span>
            <Trans t={t} i18nKey={`${P}.mergedFrom`} values={{ references: from.join(', ') }}
              components={{ x: <bdi className="font-mono font-semibold" /> }} />
          </span>
        </p>
      )}
      {replacement && (
        <div className="rounded-lg px-3.5 py-3 border border-warning/30 bg-warning/[0.08] space-y-2.5" data-testid="replacement-to-cancel">
          <div className="flex gap-2.5">
            <AlertCircle size={18} strokeWidth={2} className="flex-shrink-0 mt-0.5 text-warning-text" aria-hidden />
            <p className="text-body text-primary">
              <Trans t={t} i18nKey={`${P}.replacementToCancel`} values={{ number: replacement.number }}
                components={{ x: <bdi className="font-mono font-semibold" /> }} />
            </p>
          </div>
          <div className="flex justify-end">
            <Button size="sm" variant="outline" loading={busy} disabled={busy} onClick={cancelReplacement}>
              {t(`${P}.cancelReplacement`)}
            </Button>
          </div>
          {error && <p className="text-small text-critical-text" role="alert" data-testid="cancel-replacement-error">{error}</p>}
        </div>
      )}
      {awb && <BostaWaybillNotice awb={awb} />}
    </div>
  )
}
