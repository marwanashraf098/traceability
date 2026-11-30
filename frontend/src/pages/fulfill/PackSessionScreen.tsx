import { useCallback, useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { CheckCircle2, OctagonAlert, PackageCheck, Undo2 } from 'lucide-react'
import { ScanShell } from '../../components/ScanShell'
import { useScanner, ScanMeta, ScanOutcome } from '../../hooks/useScanner'
import { useCapabilities } from '../../capabilities'
import ScanHelperChips from '../../components/scanHelpers/ScanHelperChips'
import { useStation } from '../../components/StationProvider'
import { Alert, Button, Modal, ProductThumb, Radio, cn } from '../../components/ui'
import {
  endPackSession, getMe, getPackSession,
  retryPackComplete, scanPackPiece, scanPackWaybill, setAsidePackOrder, undoPackPiece,
  TransferCommandError,
  PackOrderCard, PackScanResponse, PackSessionView, SetAsideReason,
  WaybillOutcome,
} from '../../api'
import { usePhoneScanTarget } from '../../phone/usePhoneScanTarget'
import {
  LineLabelStatus, PackLabelsBar, hasLabelFields, lineDisplayName, lineHighlightClass, scanRejectionText,
  usePackLineHighlight,
} from './packLabels'
import { PhoneScanButton } from '../../phone/PhoneScanButton'
import { LinePlaceChips, useOrderPickPlaces } from './PickPlaces'
import { ExchangeForText, HeldForReleaseNotice, ShortByChip } from './ShadowExchange'

// Pick & Pack S3 — the waybill pack session (design/pick-pack-waybill-mockup/SessionWaiting,
// SessionScanning, Rejected, SetAside). Full-screen immersive — no <Layout>. Built on the shared
// useScanner + ScanShell (PickScreen and its safety-critical handlers are not touched): one scan
// input; the state machine lives in onScan — waiting for a waybill → scanning the open order's
// pieces → back to waiting when the order auto-completes or is set aside. useScanner queues scans
// that arrive while one is in flight and runs them in order; this screen drops the waiting ones
// (scanner.clearQueue) whenever they must not be applied — a waybill rejection, complete_failed,
// the set-aside dialog, ending the session.
//
// Phone as scanner (S6; per tablet since Q1): the tablet's paired phone (the floating control —
// PhoneScanProvider) sends its reads to this screen while it's open: usePhoneScanTarget puts them
// through the very same queue and onScan as the station's own scanner (handleScan with
// {relayEventId}), so they are applied one at a time, in order, with the screen state the
// previous scan produced. Each phone scan gets one outcome — the line onScan returns in
// `data.phone`; scans dropped from the queue (clearQueue) are answered "not applied"; while the
// set-aside dialog is open the provider answers "Tablet busy".

type PackedFlash = { number: string | null; customer: string | null; pieces: number; carrier: string | null }
type Failed = { code: string; message: string | null }
type LastScan = { pieceId: string; name: string; barcode: string } | null

/** A raw scan for the side list: at most 22 characters, with an ellipsis. */
function truncateScan(raw: string): string {
  return raw.length > 22 ? `${raw.slice(0, 21)}…` : raw
}

/** G2: another courier's name when the order card ships with one; null for a Bosta order (wording unchanged). */
function cardCarrier(order: PackOrderCard | null, unnamed: string): string | null {
  if (order?.shipment_provider !== 'generic') return null
  return order.shipment_carrier || unnamed
}

const SET_ASIDE_REASONS: SetAsideReason[] = ['piece_missing', 'damaged_piece', 'waybill_damaged', 'other']

export default function PackSessionScreen({ initial, onEnded }: {
  initial: PackSessionView
  onEnded: () => void
}) {
  const { t, i18n } = useTranslation()
  const ar = i18n.language === 'ar'
  const { currentWorker } = useStation()
  const [meName, setMeName] = useState<string | null>(null)
  const [view, setView] = useState<PackSessionView>(initial)
  const [order, setOrder] = useState<PackOrderCard | null>(initial.openOrder)
  const [rejection, setRejection] = useState<WaybillOutcome | null>(null)
  const [pieceError, setPieceError] = useState<string | null>(null)
  const [packed, setPacked] = useState<PackedFlash | null>(null)
  const [failed, setFailed] = useState<Failed | null>(null)
  const [lastScan, setLastScan] = useState<LastScan>(null)
  const [setAsideOpen, setSetAsideOpen] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  // useScanner's clearQueue, reachable from onScan (which useScanner itself needs first).
  const clearQueueRef = useRef<() => void>(() => {})

  // Worker shown in the header: the PIN-switched station worker, else /me.
  useEffect(() => {
    if (currentWorker) return
    getMe().then(m => setMeName(m?.name ?? null)).catch(() => {})
  }, [currentWorker])
  const worker = currentWorker?.name ?? meName ?? view.workerName ?? ''

  const refresh = useCallback(async () => {
    try { setView(await getPackSession(view.id)) } catch { /* counters refresh is best-effort */ }
  }, [view.id])

  const apiError = (e: unknown) => e instanceof TransferCommandError
    ? (ar ? e.messageAr : e.messageEn)
    : t('fulfill.waybill.session.error')

  function lineName(card: PackOrderCard | null, pieceId: string | null): string {
    const line = card?.items.find(i => i.allocatedPieces.some(p => p.piece_id === pieceId))
    if (!line) return ''
    return [line.product_title, line.variant_title !== 'Default Title' ? line.variant_title : null].filter(Boolean).join(' · ')
  }

  function applyScanResponse(r: PackScanResponse): ScanOutcome {
    if (r.status === 'completed') {
      setOrder(null)
      setLastScan(null)
      setFailed(null)
      setPacked({ number: r.packed?.orderNumber ?? null, customer: r.packed?.customerName ?? null, pieces: r.packed?.pieces ?? 0,
                  carrier: cardCarrier(order, t('delivery.shippingBadge.generic_carrier_unnamed')) })
      refresh()
      return { success: true }
    }
    if (r.order) setOrder(r.order)
    if (r.status === 'complete_failed') {
      clearQueueRef.current()                  // nothing queued may land on a half-closed order
      setFailed({ code: r.failCode ?? 'COMPLETE_ERROR', message: r.failMessage })
      return { success: false }
    }
    if (r.status === 'rejected'
        && (r.scan?.code === 'WAYBILL_DELETED_IN_BOSTA' || r.scan?.code === 'WAYBILL_SUSPECTED_IN_BOSTA')) {
      // Deleted-in-Bosta slice 4 (+ S1: suspected): the server already set the order aside — back to "scan a waybill", with why.
      clearQueueRef.current()
      const number = order?.number ?? null
      setOrder(null)
      setLastScan(null)
      setRejection({ result: 'rejected', order: null, code: r.scan.code, subReason: null,
        orderNumber: number, who: null, at: null, state: null,
        messageEn: null, messageAr: null })
      refresh()
      return { success: false }
    }
    if (r.status === 'rejected') {
      setPieceError(scanRejectionText(t, i18n.language, r.scan ?? { code: null, message: null }, 'fulfill.waybill.pieceReject'))
      return { success: false }
    }
    if (r.scan?.pieceId) {
      setLastScan({ pieceId: r.scan.pieceId, barcode: r.scan.barcode ?? '', name: lineName(r.order, r.scan.pieceId) })
    }
    return { success: true }
  }

  /** A scan's outcome, carrying the one line the phone shows (ignored for the station's own scanner). */
  const out = (success: boolean, phone: string, base?: ScanOutcome): ScanOutcome =>
    ({ ...(base ?? {}), success, data: { phone } })

  /** The one line the phone shows for a piece-scan response. */
  function phoneMessage(r: PackScanResponse): string {
    if (r.status === 'completed') return t('fulfill.waybill.phone.packed', { number: r.packed?.orderNumber ?? '' })
    if (r.status === 'complete_failed') return t('fulfill.waybill.phone.completeFailed', { number: order?.number ?? '' })
    if (r.status === 'rejected') {
      return scanRejectionText(t, i18n.language, r.scan ?? { code: null, message: null }, 'fulfill.waybill.pieceReject')
    }
    const line = r.order?.items.find(i => i.allocatedPieces.some(p => p.piece_id === r.scan?.pieceId))
    return line
      ? `${line.product_title} ${line.allocated}/${line.quantity}`
      : `${r.scan?.allocatedCount ?? 0}/${r.scan?.requiredQuantity ?? 0}`
  }

  const onScan = useCallback(async (code: string, _meta?: ScanMeta): Promise<ScanOutcome> => {
    if (setAsideOpen) return out(false, t('fulfill.waybill.phone.notApplied'))
    setError(null)
    setPieceError(null)

    if (!order) {
      setRejection(null)
      try {
        const r = await scanPackWaybill(view.id, code)
        if (r.result === 'opened' && r.order) {
          setPacked(null)
          setFailed(null)
          setLastScan(null)
          setOrder(r.order)
          return out(true, t('fulfill.waybill.phone.opened', { number: r.order.number ?? r.orderNumber ?? '' }))
        }
        clearQueueRef.current()                // queued scans were meant for the rejected waybill
        setRejection(r)
        refresh()
        return out(false, t(`fulfill.waybill.rejected.${r.code}`, { defaultValue: r.code ?? '' }))
      } catch (e) {
        setError(apiError(e))
        return out(false, apiError(e))
      }
    }

    try {
      const r = await scanPackPiece(view.id, order.id, code)
      const outcome = applyScanResponse(r)
      return out(outcome.success, phoneMessage(r), outcome)
    } catch (e) {
      setError(apiError(e))
      return out(false, apiError(e))
    }
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [order, view.id, setAsideOpen, refresh, t, ar])

  // Phone scans: this screen is the tablet's scan target while it's open (Q1). The set-aside
  // dialog pauses it — phone scans meanwhile are answered "Tablet busy".
  const phone = usePhoneScanTarget({
    label: order ? t('phone.target.pack', { number: order.number ?? '' }) : t('phone.target.packWaiting'),
    describe: (_code, o) => (o.data as { phone?: string } | undefined)?.phone,
    paused: setAsideOpen,
  })
  // useScanner keeps the input focused between scans itself; focusPaused while the set-aside
  // dialog is open so its radios keep the click.
  const scanner = phone.attach(useScanner({ onScan: phone.wrap(onScan), focusPaused: setAsideOpen }))
  // Review mode S7: click-to-scan chips (demo / review tenant only) — through scanner.handleScan,
  // the same queue a real scan takes.
  const { scanHelpers, genericCourier } = useCapabilities()
  const helperScan = scanHelpers ? (code: string) => { scanner.handleScan(code) } : null
  // Every drop of waiting scans answers the phone scans among them (the attached clearQueue) —
  // the phone never waits on one.
  clearQueueRef.current = () => { scanner.clearQueue() }

  function openSetAside() {
    clearQueueRef.current()                    // scans waiting must not land on an order being set aside
    setSetAsideOpen(true)
  }

  async function retry() {
    if (!order || busy) return
    setBusy(true)
    try { applyScanResponse(await retryPackComplete(view.id, order.id)) }
    catch (e) { setError(apiError(e)) }
    finally { setBusy(false) }
  }

  async function undo() {
    if (!order || !lastScan || busy) return
    setBusy(true)
    try {
      await undoPackPiece(view.id, order.id, lastScan.pieceId)
      setLastScan(null)
      const v = await getPackSession(view.id)
      setView(v)
      setOrder(v.openOrder)
    } catch (e) { setError(apiError(e)) }
    finally { setBusy(false) }
  }

  /** After a replacement label is printed: the open order's card again (its label counter). */
  async function reloadOrder() {
    try {
      const v = await getPackSession(view.id)
      setView(v)
      setOrder(v.openOrder)
    } catch { /* the counter refreshes on the next scan */ }
  }

  async function confirmSetAside(reason: SetAsideReason) {
    if (!order || busy) return
    setBusy(true)
    try {
      await setAsidePackOrder(view.id, order.id, reason)
      setSetAsideOpen(false)
      setOrder(null)
      setLastScan(null)
      setFailed(null)
      await refresh()
    } catch (e) { setError(apiError(e)) }
    finally { setBusy(false) }
  }

  async function end() {
    if (order || busy) return
    setBusy(true)
    clearQueueRef.current()
    try { await endPackSession(view.id); onEnded() }
    catch (e) { setError(apiError(e)); setBusy(false) }
  }

  const fmtTime = (iso: string | null) => iso
    ? new Date(iso).toLocaleTimeString(i18n.language, { hour: '2-digit', minute: '2-digit' })
    : ''

  return (
    <div className="flex flex-col h-screen bg-base" data-testid="pack-session">
      {/* Header */}
      <div className="bg-panel border-b border-line px-4 md:px-6 h-16 flex items-center gap-4 flex-shrink-0">
        <div className="min-w-0">
          <p className="text-body font-semibold text-primary leading-tight">{t('fulfill.waybill.session.title')}</p>
          <p className="text-caption text-muted">{t('fulfill.waybill.session.mode')}</p>
        </div>
        <div className="flex-1 flex flex-wrap items-center justify-center gap-2" data-testid="session-counters">
          <span className="text-small font-semibold text-success-text bg-success/[0.12] rounded-full px-3 py-1">
            {t('fulfill.waybill.session.packed', { count: view.counters.packed })}
          </span>
          <span className="text-small font-semibold text-warning-text bg-warning/[0.14] rounded-full px-3 py-1">
            {t('fulfill.waybill.session.setAside', { count: view.counters.setAside })}
          </span>
          <span className="text-small font-semibold text-muted bg-elevated rounded-full px-3 py-1">
            {t('fulfill.waybill.session.left', { count: view.counters.left })}
          </span>
        </div>
        <div className="flex items-center gap-3">
          {/* Phone as scanner — in the header flow, next to the header actions. */}
          <PhoneScanButton />
          <span className="hidden sm:inline-flex items-center gap-2 text-small text-primary">
            <span className="w-7 h-7 rounded-full bg-trace-blue/15 text-trace-blue font-semibold flex items-center justify-center">
              {worker.slice(0, 1).toUpperCase()}
            </span>
            {worker}
          </span>
          <span title={order ? t('fulfill.waybill.session.endDisabled') : undefined}>
            <Button variant="secondary" size="sm" onClick={end} disabled={!!order || busy}>
              {t('fulfill.waybill.session.end')}
            </Button>
          </span>
        </div>
      </div>

      <div className="flex-1 flex flex-col lg:flex-row min-h-0">
        {/* Main column */}
        <div className="flex-1 flex flex-col min-h-0 p-4 md:p-6 gap-4 overflow-y-auto">
          {error && <Alert tone="critical" title={error} />}

          {rejection ? (
            <RejectionCard r={rejection} fmtTime={fmtTime} onOk={() => setRejection(null)} />
          ) : order ? (
            <OrderPanel
              order={order}
              lastScan={lastScan}
              pieceError={pieceError}
              failed={failed}
              busy={busy}
              fmtTime={fmtTime}
              onUndo={undo}
              onRetry={retry}
              onSetAside={openSetAside}
              onHelperScan={helperScan}
              onLabelsChanged={reloadOrder}
            />
          ) : (
            <div className="flex-1 flex flex-col items-center justify-center gap-5 text-center" data-testid="session-waiting">
              {packed && (
                <div className="w-full max-w-xl flex items-center gap-3 rounded-2xl border border-success/40 bg-success/[0.10] px-5 py-4 text-start"
                  data-testid="packed-flash">
                  <CheckCircle2 size={28} className="text-success flex-shrink-0" />
                  <div className="min-w-0">
                    <p className="text-body font-semibold text-primary">
                      {t('fulfill.waybill.session.packedFlash', { number: packed.number ?? '' })}
                    </p>
                    <p className="text-small text-muted">
                      {packed.carrier
                        ? t('fulfill.waybill.session.packedFlashDetailGeneric', { customer: packed.customer ?? '', count: packed.pieces, carrier: packed.carrier })
                        : t('fulfill.waybill.session.packedFlashDetail', { customer: packed.customer ?? '', count: packed.pieces })}
                    </p>
                  </div>
                </div>
              )}
              <PackageCheck size={56} strokeWidth={1.5} className="text-trace-blue" />
              <div>
                <p className="text-h2 text-primary">{t('fulfill.waybill.session.scanWaybill')}</p>
                <p className="text-body text-muted mt-1">
                  {genericCourier ? t('fulfill.waybill.session.scanWaybillHintNeutral') : t('fulfill.waybill.session.scanWaybillHint')}
                </p>
              </div>
              {helperScan && (
                <div className="w-full max-w-xl text-start">
                  <ScanHelperChips context="waybills" disabled={busy || setAsideOpen} onScan={helperScan}
                    refreshKey={`${view.counters.packed}-${view.counters.setAside}-${view.counters.rejected}`} />
                </div>
              )}
            </div>
          )}

          <div className="flex-shrink-0">
            <ScanShell
              scanner={scanner}
              placeholder={order ? t('fulfill.waybill.session.piecePlaceholder') : t('fulfill.waybill.session.waybillPlaceholder')}
            />
          </div>
        </div>

        {/* Side list */}
        <aside className="lg:w-80 flex-shrink-0 border-t lg:border-t-0 lg:border-s border-line bg-panel p-4 overflow-y-auto"
          data-testid="session-recent">
          <p className="text-caption font-semibold text-muted uppercase tracking-wide mb-3">
            {t('fulfill.waybill.session.thisSession')}
          </p>
          {view.recent.length === 0 ? (
            <p className="text-small text-muted">{t('fulfill.waybill.session.nothingYet')}</p>
          ) : (
            <ul className="space-y-2">
              {view.recent.map((r, i) => (
                <li key={`${r.at}-${i}`} className="flex items-center justify-between gap-2 text-small">
                  <span className="min-w-0">
                    {r.orderNumber ? (
                      <span className="font-mono font-semibold text-primary">{r.orderNumber}</span>
                    ) : r.outcome === 'rejected' && r.rawScan ? (
                      // No order: show what was scanned, so a manager can see it (truncated).
                      <span className="font-mono text-primary" title={r.rawScan} data-testid="recent-raw-scan">
                        {truncateScan(r.rawScan)}
                      </span>
                    ) : (
                      <span className="font-mono font-semibold text-primary">—</span>
                    )}
                    {r.customerName && <span className="text-muted"> {r.customerName}</span>}
                  </span>
                  <span className="flex items-center gap-2 flex-shrink-0">
                    <span className={cn('text-caption font-semibold rounded-full px-2 py-0.5',
                      r.outcome === 'packed' ? 'bg-success/[0.12] text-success-text'
                        : r.outcome === 'set_aside' ? 'bg-warning/[0.14] text-warning-text'
                        : 'bg-critical/[0.12] text-critical-text')}>
                      {t(`fulfill.waybill.session.outcome.${r.outcome}`)}
                    </span>
                    <span className="text-caption text-muted font-mono">{fmtTime(r.at)}</span>
                  </span>
                </li>
              ))}
            </ul>
          )}
        </aside>
      </div>

      {setAsideOpen && order && (
        <SetAsideDialog
          order={order}
          busy={busy}
          onKeep={() => setSetAsideOpen(false)}
          onConfirm={confirmSetAside}
        />
      )}
    </div>
  )
}

function OrderPanel({ order, lastScan, pieceError, failed, busy, fmtTime, onUndo, onRetry, onSetAside, onHelperScan,
  onLabelsChanged }: {
  order: PackOrderCard
  lastScan: LastScan
  pieceError: string | null
  failed: Failed | null
  busy: boolean
  fmtTime: (iso: string | null) => string
  onUndo: () => void
  onRetry: () => void
  onSetAside: () => void
  /** Review mode S7: set only for a scanHelpers tenant — piece chips per unfinished line. */
  onHelperScan: ((code: string) => void) | null
  /** Flexible labeling slice 4: a replacement label was printed — reload the card (its label counter). */
  onLabelsChanged: () => void
}) {
  const { t } = useTranslation()
  // A line removed by a Shopify order edit is kept at quantity 0 — nothing to pack, so it's hidden.
  const packItems = order.items.filter(i => i.quantity > 0)
  // Flexible labeling slice 4: the highlighted line (first unfilled, auto-advancing) — display only.
  const lineHighlight = usePackLineHighlight(packItems)
  const labelled = hasLabelFields(order.labels)
  const highlightedLine = packItems.find(i => i.id === lineHighlight.highlighted) ?? null
  const allRemoved = order.items.length > 0 && packItems.length === 0
  const total = packItems.reduce((n, i) => n + i.quantity, 0)
  const done = packItems.reduce((n, i) => n + Math.min(i.allocated, i.quantity), 0)
  const cod = order.payment_method === 'cod' && order.cod_amount != null
  // Warehouse places S3: place chips per line — fetched after the card, in the background, never awaited here.
  const placesByLine = useOrderPickPlaces(order.id, done)

  return (
    <div className="flex flex-col lg:flex-row gap-4" data-testid="session-scanning">
      {/* Order card */}
      <div className="card p-4 lg:w-72 flex-shrink-0 space-y-2" data-testid="order-card">
        <p className="text-caption text-muted uppercase tracking-wide">{t('fulfill.waybill.session.order')}</p>
        <p className="text-h2 font-mono text-primary">{order.number}</p>
        {(order.exchangeFor || order.replacementFor || (order.shortBy ?? 0) > 0) && (
          <div className="flex flex-wrap items-center gap-2">
            <ExchangeForText exchangeFor={order.exchangeFor ?? order.replacementFor} />
            <ShortByChip shortBy={order.shortBy} />
          </div>
        )}
        <p className="text-body text-primary">{order.customer_name}</p>
        {order.area && <p className="text-small text-muted">{order.area}</p>}
        <HeldForReleaseNotice held={order.heldForRelease} />
        <div className="pt-2 space-y-1 text-small text-muted border-t border-line">
          {order.tracking_number && (
            <p className="font-mono">{t('fulfill.waybill.session.waybill', { tracking: order.tracking_number })}</p>
          )}
          <p>{order.shipment_provider === 'generic'
            ? t('fulfill.waybill.session.courier.generic', { carrier: cardCarrier(order, t('delivery.shippingBadge.generic_carrier_unnamed')) })
            : t(`fulfill.waybill.session.courier.${order.courierType ?? 'delivery'}`)}</p>
          <p className={cod ? 'text-primary font-semibold' : undefined}>
            {cod ? t('fulfill.waybill.session.cod', { amount: Number(order.cod_amount).toLocaleString() })
                 : t('fulfill.waybill.session.prepaid')}
          </p>
          <p>{order.batchNo != null
            ? t('fulfill.waybill.session.batch', { no: order.batchNo, time: fmtTime(order.batchPrintedAt) })
            : t('fulfill.waybill.session.notInBatch')}</p>
        </div>
        <div className="pt-2">
          <Button variant="secondary" size="sm" className="w-full" onClick={onSetAside} disabled={busy}>
            {t('fulfill.waybill.session.setAsideButton')}
          </Button>
        </div>
      </div>

      {/* Lines */}
      <div className="flex-1 min-w-0 space-y-3">
        <div className="flex items-end justify-between gap-3">
          <div>
            <p className="text-h3 text-primary">{t('fulfill.waybill.session.scanPieces')}</p>
            <p className="text-small text-muted">{t('fulfill.waybill.session.scanPiecesHint')}</p>
          </div>
          <p className="text-h4 font-mono text-primary">{t('fulfill.waybill.session.progress', { done, total })}</p>
        </div>
        <div className="h-2 rounded-full bg-elevated overflow-hidden">
          <div className="h-full bg-trace-blue transition-all" style={{ width: `${total ? (done / total) * 100 : 0}%` }} />
        </div>

        {failed && (
          <div className="rounded-xl border border-critical/30 bg-critical/[0.10] p-4 space-y-3" data-testid="complete-failed">
            <p className="flex items-center gap-2 text-body font-semibold text-critical-text">
              <OctagonAlert size={18} /> {t('fulfill.waybill.completeFailed.title')}
            </p>
            <p className="text-small text-primary">
              {t(`fulfill.waybill.completeFailed.${failed.code}`, {
                message: failed.message ?? '', defaultValue: failed.message ?? failed.code,
              })}
            </p>
            <Button size="sm" onClick={onRetry} loading={busy}>{t('fulfill.waybill.completeFailed.retry')}</Button>
          </div>
        )}

        {allRemoved && (
          <div className="card p-4 border-warning/40 text-body text-warning-text" data-testid="all-items-removed">
            {t('fulfill.allItemsRemoved')}
          </div>
        )}

        {hasLabelFields(order.labels) && (
          <PackLabelsBar orderId={order.id} labels={order.labels} line={highlightedLine}
            lineName={highlightedLine ? lineDisplayName(highlightedLine) : ''} onPrinted={onLabelsChanged} />
        )}

        <div className="space-y-2.5">
          {packItems.map(item => {
            const complete = item.allocated >= item.quantity
            const left = Math.max(item.quantity - item.allocated, 0)
            return (
              <div key={item.id}>
              <div
                data-testid={`pack-line-${item.id}`}
                data-highlighted={labelled && item.id === lineHighlight.highlighted ? 'true' : undefined}
                onClick={labelled ? () => lineHighlight.select(item.id) : undefined}
                className={cn('card p-3.5 flex items-center gap-4', complete ? 'border-success/40 bg-success/[0.06]' : '',
                  labelled && lineHighlightClass(item.id === lineHighlight.highlighted))}>
                <ProductThumb src={item.imageUrl} alt={item.product_title} size={88} cdnWidth={176} />
                <div className="flex-1 min-w-0">
                  <p className="text-body font-semibold text-primary break-words">{item.product_title}</p>
                  {item.variant_title && item.variant_title !== 'Default Title' && (
                    <p className="text-small text-muted break-words">{item.variant_title}</p>
                  )}
                  {item.sku && <p className="text-caption text-muted font-mono break-words">{item.sku}</p>}
                  <LineLabelStatus line={item} />
                  <LinePlaceChips places={placesByLine?.get(item.id)} needed={left} />
                </div>
                <div className="flex items-center gap-2 flex-shrink-0">
                  <span className={cn('text-h4 font-mono', complete ? 'text-success-text' : 'text-primary')}>
                    {item.allocated} / {item.quantity}
                  </span>
                  {complete
                    ? <CheckCircle2 size={22} className="text-success" />
                    : <span className="text-caption font-semibold text-trace-blue bg-trace-blue/[0.10] rounded-full px-2 py-0.5">
                        {t('fulfill.waybill.session.more', { count: left })}
                      </span>}
                </div>
              </div>
              {onHelperScan && !complete && (
                <ScanHelperChips context="pieces" variantId={item.variant_id} refreshKey={item.allocated}
                  disabled={busy} onScan={onHelperScan} showNoStock />
              )}
              </div>
            )
          })}
        </div>

        {pieceError && <Alert tone="critical" title={pieceError} />}

        {lastScan && (
          <div className="flex items-center gap-3 rounded-xl bg-trace-blue/[0.06] border border-trace-blue/20 px-4 py-2.5 text-small"
            data-testid="last-scan">
            <span className="font-semibold text-trace-blue">{t('fulfill.waybill.session.lastScan')}</span>
            <span className="text-primary min-w-0 truncate">{lastScan.name}</span>
            <span className="font-mono text-muted">{lastScan.barcode}</span>
            <Button variant="secondary" size="sm" iconStart={Undo2} className="ms-auto" onClick={onUndo} disabled={busy}>
              {t('fulfill.waybill.session.undo')}
            </Button>
          </div>
        )}
      </div>
    </div>
  )
}

function RejectionCard({ r, fmtTime, onOk }: {
  r: WaybillOutcome
  fmtTime: (iso: string | null) => string
  onOk: () => void
}) {
  const { t, i18n } = useTranslation()
  const message = i18n.language === 'ar' ? r.messageAr : r.messageEn
  return (
    <div className="flex-1 flex items-center justify-center" data-testid="session-rejected">
      <div className="w-full max-w-xl rounded-2xl border-2 border-critical/40 bg-critical/[0.06] p-6 space-y-4 text-center">
        <OctagonAlert size={44} className="text-critical mx-auto" />
        <p className="text-h2 text-critical-text" data-testid="rejected-title">
          {r.code === 'ALREADY_PACKED' && r.subReason === 'ALREADY_SHIPPED'
            ? t('fulfill.waybill.rejected.ALREADY_SHIPPED')
            : t(`fulfill.waybill.rejected.${r.code}`, { defaultValue: r.code ?? '' })}
        </p>
        {message && <p className="text-body text-primary">{message}</p>}
        {r.code === 'WAYBILL_DELETED_IN_BOSTA' && (
          <p className="text-body text-primary" data-testid="rejected-deleted-in-bosta">
            {t('fulfill.waybill.rejected.deletedInBostaBody', { number: r.orderNumber ?? '' })}
          </p>
        )}
        {r.code === 'WAYBILL_SUSPECTED_IN_BOSTA' && (
          <p className="text-body text-primary" data-testid="rejected-suspected-in-bosta">
            {t('fulfill.waybill.rejected.suspectedInBostaBody', { number: r.orderNumber ?? '' })}
          </p>
        )}
        {r.code === 'CANCELLED' && r.at && (
          <p className="text-small text-muted">{t('fulfill.waybill.rejected.cancelledAt', { time: fmtTime(r.at) })}</p>
        )}
        {r.code === 'ALREADY_PACKED' && r.subReason !== 'ALREADY_SHIPPED' && r.at && (
          <p className="text-small text-muted">{t('fulfill.waybill.rejected.packedAt', { time: fmtTime(r.at) })}</p>
        )}
        <Button onClick={onOk} className="w-full">{t('fulfill.waybill.rejected.ok')}</Button>
      </div>
    </div>
  )
}

function SetAsideDialog({ order, busy, onKeep, onConfirm }: {
  order: PackOrderCard
  busy: boolean
  onKeep: () => void
  onConfirm: (reason: SetAsideReason) => void
}) {
  const { t } = useTranslation()
  const [reason, setReason] = useState<SetAsideReason | null>(null)
  const scanned = order.items.reduce((n, i) => n + i.allocated, 0)
  return (
    <Modal title={t('fulfill.waybill.setAside.title', { number: order.number ?? '' })} onClose={onKeep}>
      <div className="space-y-4" data-testid="set-aside-dialog">
        <p className="text-small text-muted">
          {scanned > 0 ? t('fulfill.waybill.setAside.body', { count: scanned }) : t('fulfill.waybill.setAside.bodyNone')}
        </p>
        <div className="space-y-2">
          <p className="text-small font-semibold text-primary">{t('fulfill.waybill.setAside.reason')}</p>
          {SET_ASIDE_REASONS.map(r => (
            <label key={r}
              className={cn('flex items-center gap-3 rounded-xl border p-3 cursor-pointer',
                reason === r ? 'border-trace-blue bg-trace-blue/[0.06]' : 'border-line hover:bg-elevated')}>
              <Radio value={r} checked={reason === r} onChange={v => setReason(v as SetAsideReason)} />
              <span className="text-body text-primary">{t(`fulfill.waybill.setAside.reasons.${r}`)}</span>
            </label>
          ))}
        </div>
        <div className="flex gap-2">
          <Button variant="secondary" className="flex-1" onClick={onKeep} disabled={busy}>
            {t('fulfill.waybill.setAside.keep')}
          </Button>
          <Button variant="danger" className="flex-1" disabled={!reason} loading={busy}
            onClick={() => reason && onConfirm(reason)}>
            {t('fulfill.waybill.setAside.confirm')}
          </Button>
        </div>
      </div>
    </Modal>
  )
}
