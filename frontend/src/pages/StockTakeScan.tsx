import { useEffect, useRef, useState } from 'react'
import { useParams, useNavigate, Link } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import type { LucideIcon } from 'lucide-react'
import { CheckCircle2, AlertTriangle, RotateCcw, CircleSlash, XCircle, Undo2, MapPin } from 'lucide-react'
import { useScanner, ScanMeta } from '../hooks/useScanner'
import { usePhoneScanTarget } from '../phone/usePhoneScanTarget'
import { PhoneScanButton } from '../phone/PhoneScanButton'
import { ViaPhoneTag } from '../phone/ViaPhoneTag'
import { ScanShell } from '../components/ScanShell'
import { Button, Spinner, Modal } from '../components/ui'
import {
  getStockTakeSession, scanStockTakePiece, unscanStockTakePiece, cancelStockTake, ServerMessageError,
  getStockTakeUntaggedCounts,
  StockTakeCondition, StockTakeClassification, StockTakeSessionDetail, ScanDevice, PlaceRef,
} from '../api'
import { placePath } from './putaway/placePath'
import { UntaggedCountsPanel } from './stocktake/UntaggedCounts'
import { OpenTransfersNotice } from './stocktake/OpenTransfersNotice'
import { outOfScopeText } from './stocktake/outOfScopeReason'
import { PageTour, TourHelpButton } from '../tours/TourCard'

// FR-21 Step 6.3, screen 3 — blind full-screen scan. NOT Layout-wrapped, matching
// the /fulfill precedent. Uses the Step 6.2 shared scanner — no scan mechanics
// live here, only the stock-take-specific onScan callback + blind counters.
//
// Returns-pattern restyle: 5 distinct per-scan feedback states (never merged), an
// outcomes-only tally (never compared to an expected number), and an Abandon-count
// affordance mirroring Returns' own abandon link. No expected quantity, coverage %,
// progress bar, or "X of Y" anywhere on this screen — that stays exclusive to Review.
// Flexible labeling slice 7: untagged pieces can't be scanned, so each product with untagged pieces gets a
// blind "Untagged count [__]" field — a typed count, never a scan, and no expected number (UntaggedCountsPanel).

interface ScanData {
  pieceId: string | null
  classification: StockTakeClassification
  /** Q1b: as recorded server-side ('phone' only for a verified phone scan). */
  scanDevice?: ScanDevice
  /** 123ru7v3w65: an out_of_scope piece on a transfer — the scan line links to it. */
  transferId?: string
}

function isCounted(cls: StockTakeClassification): boolean {
  return cls === 'match' || cls === 'condition_mismatch'
}

interface Tally { matched: number; mismatch: number; resurfaced: number; outOfScope: number; unknown: number }

const EMPTY_TALLY: Tally = { matched: 0, mismatch: 0, resurfaced: 0, outOfScope: 0, unknown: 0 }

function bucketOf(cls: StockTakeClassification): keyof Tally {
  if (cls === 'match') return 'matched'
  if (cls === 'condition_mismatch') return 'mismatch'
  if (cls === 'unexpected_resurfaced') return 'resurfaced'
  if (cls === 'out_of_scope') return 'outOfScope'
  return 'unknown'
}

type FeedbackStyle = { icon: LucideIcon; text: string; bg: string; border: string }

const FEEDBACK_STYLE: Record<keyof Tally, FeedbackStyle> = {
  matched:    { icon: CheckCircle2, text: 'text-success',  bg: 'bg-success/10',  border: 'border-success/30' },
  mismatch:   { icon: AlertTriangle, text: 'text-warning', bg: 'bg-warning/10',  border: 'border-warning/30' },
  resurfaced: { icon: RotateCcw,    text: 'text-info',     bg: 'bg-info/10',     border: 'border-info/30' },
  outOfScope: { icon: CircleSlash,  text: 'text-muted',    bg: 'bg-elevated',    border: 'border-line' },
  unknown:    { icon: XCircle,      text: 'text-critical', bg: 'bg-critical/10', border: 'border-critical/30' },
}

// Warehouse places S5 — a place sticker's line (only ever seen with places): not a counted scan, no tally.
const PLACE_SET_STYLE: FeedbackStyle = { icon: MapPin, text: 'text-trace-blue', bg: 'bg-trace-blue/10', border: 'border-trace-blue/30' }
const PLACE_REFUSED_STYLE: FeedbackStyle = { icon: AlertTriangle, text: 'text-warning', bg: 'bg-warning/10', border: 'border-warning/30' }

function styleOf(cls: StockTakeClassification | undefined): FeedbackStyle {
  if (cls === 'place_set') return PLACE_SET_STYLE
  if (cls === 'place_refused') return PLACE_REFUSED_STYLE
  return FEEDBACK_STYLE[cls ? bucketOf(cls) : 'unknown']
}

export default function StockTakeScan() {
  const { id } = useParams<{ id: string }>()
  const { t, i18n } = useTranslation()
  const navigate = useNavigate()
  const [session, setSession] = useState<StockTakeSessionDetail | null>(null)
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [condition, setCondition] = useState<StockTakeCondition>('good')
  const [counted, setCounted] = useState(0)
  const [tally, setTally] = useState<Tally>(EMPTY_TALLY)
  const [showAbandon, setShowAbandon] = useState(false)
  const [abandoning, setAbandoning] = useState(false)
  const [abandonError, setAbandonError] = useState<string | null>(null)
  // S5 — the place being counted (a place sticker set it; pieces scanned now are put there). Places only.
  const [countingPlace, setCountingPlace] = useState<PlaceRef | null>(null)
  // 123ru7v3w65: each piece's classification as tallied on this screen — a re-scan whose classification changed (e.g. an
  // out_of_scope piece received since) moves the piece to its new bucket; never counted twice.
  const tallied = useRef(new Map<string, StockTakeClassification>())

  useEffect(() => {
    if (!id) return
    getStockTakeSession(id)
      .then(s => { setSession(s); setCountingPlace(s.countingPlace ?? null) })
      .catch(e => setLoadError(e instanceof Error ? e.message : String(e)))
      .finally(() => setLoading(false))
  }, [id])

  // Q1b — phone scans: this screen is the tablet's scan target while open (paused by the
  // abandon dialog: phone scans then are answered "Tablet busy"). The phone's line is the
  // screen's own feedback ("Counted · Match", "Unknown barcode").
  const phone = usePhoneScanTarget({
    label: t('phone.target.stockTake', { name: session?.note || (id ? id.slice(0, 8) : '') }),
    describe: (_code, o) => (o.success ? t('phone.counted', { label: o.label }) : o.label),
    paused: showAbandon,
  })

  // Queued scans are dropped by useScanner when this screen unmounts (leaving it).
  const scanner = phone.attach(useScanner({
    focusPaused: showAbandon,
    onScan: phone.wrap(async (barcode: string, meta?: ScanMeta) => {
      if (!id) return { success: false }
      // A phone scan names its relay event; the server decides whether it counts as one.
      const relayEventId = typeof meta?.relayEventId === 'string' ? meta.relayEventId : undefined
      let result
      try {
        result = relayEventId
          ? await scanStockTakePiece(id, barcode, condition, relayEventId)
          : await scanStockTakePiece(id, barcode, condition)
      } catch (e: unknown) {
        // A refusal with a readable reason (untagged piece, a label not used yet) — shown on the scan line.
        if (e instanceof ServerMessageError) return { success: false, label: e.messageFor(i18n.language) }
        throw e
      }
      const cls = result.classification
      // S5 — a place sticker: sets the place being counted (or is refused); never counted, never tallied.
      if (cls === 'place_set' || cls === 'place_refused') {
        if (cls === 'place_set' && result.place) setCountingPlace(result.place)
        const placeData: ScanData = { pieceId: null, classification: cls }
        return cls === 'place_set'
          ? { success: true, label: t('stocktake.scan.place.set', { code: result.place?.code ?? '' }), data: placeData }
          : { success: false, label: t(`stocktake.scan.place.refused.${result.placeRefusal ?? 'UNKNOWN_STICKER'}`,
              { code: result.place?.code ?? '' }), data: placeData }
      }
      const success = isCounted(cls)
      const bucket = bucketOf(cls)

      const before = result.pieceId ? tallied.current.get(result.pieceId) : undefined
      if (before !== undefined && result.pieceId) {
        // Already tallied here: move it when its classification changed, else nothing.
        if (before !== cls) {
          const from = bucketOf(before)
          setTally(prev => ({ ...prev, [from]: Math.max(0, prev[from] - 1), [bucket]: prev[bucket] + 1 }))
          if (isCounted(before) !== success) setCounted(c => Math.max(0, c + (success ? 1 : -1)))
          tallied.current.set(result.pieceId, cls)
        }
      } else if (!result.alreadyScanned) {
        setTally(prev => ({ ...prev, [bucket]: prev[bucket] + 1 }))
        if (success) setCounted(c => c + 1)
        if (result.pieceId) tallied.current.set(result.pieceId, cls)
      }

      const data: ScanData = {
        pieceId: result.pieceId, classification: cls, scanDevice: result.scanDevice, transferId: result.transfer?.id,
      }
      const placed = result.placed
        ? ' · ' + t(`stocktake.scan.place.${result.placed.outcome}`, { code: result.placed.place.code })
        : ''
      const words = (cls === 'out_of_scope' ? outOfScopeText(result, t) : null) ?? t(`stocktake.scan.feedback.${bucket}`)
      return {
        success,
        label: words + placed,
        data,
      }
    }),
  }))

  async function handleUnscan(key: string, data: ScanData | undefined) {
    if (!id || !data?.pieceId) { scanner.removeRecentScan(key); return }
    await unscanStockTakePiece(id, data.pieceId)
    // The piece's line is shown once (see recentByPiece) — drop every older line of it too.
    for (const entry of scanner.recentScans) {
      if (entry.key === key || (entry.data as ScanData | undefined)?.pieceId === data.pieceId) scanner.removeRecentScan(entry.key)
    }
    const cls = tallied.current.get(data.pieceId) ?? data.classification
    tallied.current.delete(data.pieceId)
    const bucket = bucketOf(cls)
    setTally(prev => ({ ...prev, [bucket]: Math.max(0, prev[bucket] - 1) }))
    if (isCounted(cls)) setCounted(c => Math.max(0, c - 1))
  }

  // 123ru7v3w65: one line per piece — the newest scan of it (a re-scan replaces its earlier line).
  const seenPieces = new Set<string>()
  const recentByPiece = scanner.recentScans.filter(entry => {
    const pieceId = (entry.data as ScanData | undefined)?.pieceId
    if (!pieceId) return true
    if (seenPieces.has(pieceId)) return false
    seenPieces.add(pieceId)
    return true
  })

  async function reloadUntagged() {
    if (!id) return
    const rows = await getStockTakeUntaggedCounts(id)
    setSession(prev => (prev ? { ...prev, untagged: rows } : prev))
  }

  async function handleAbandon() {
    if (!id) return
    setAbandoning(true)
    setAbandonError(null)
    try {
      await cancelStockTake(id)
      navigate('/stock-take')
    } catch (e: unknown) {
      setAbandonError(e instanceof Error ? e.message : String(e))
    } finally {
      setAbandoning(false)
    }
  }

  if (loading) {
    return (
      <div className="flex items-center justify-center h-screen bg-base">
        <Spinner size={32} />
      </div>
    )
  }
  if (loadError || !session || !id) {
    return (
      <div className="flex flex-col items-center justify-center h-screen bg-base gap-4 px-6 text-center">
        <p className="text-danger text-body">{loadError ?? t('stocktake.scan.notFound')}</p>
        <Button variant="secondary" onClick={() => navigate('/stock-take')}>
          {t('stocktake.scan.backToList')}
        </Button>
      </div>
    )
  }

  return (
    <div className="flex flex-col h-screen bg-base" data-testid="stocktake-scan">
      <PageTour tourId="stock_take" />
      {/* Header — back + condition mode toggle + abandon */}
      <div className="bg-panel border-b border-line px-6 py-3 flex flex-wrap items-center justify-between gap-3">
        <Button variant="tertiary" size="sm" onClick={() => navigate('/stock-take')}>
          ← {t('stocktake.scan.back')}
        </Button>
        <div className="flex items-center gap-2">
          <span className="text-small text-muted">{t('stocktake.scan.countingLabel')}</span>
          <button
            type="button"
            data-testid="condition-good-btn"
            onClick={() => setCondition('good')}
            className={`px-4 py-2 rounded-lg text-small font-semibold border transition-colors ${
              condition === 'good'
                ? 'bg-success text-white border-success'
                : 'border-line text-muted hover:border-success'
            }`}
          >
            {t('stocktake.scan.good')}
          </button>
          <button
            type="button"
            data-testid="condition-damaged-btn"
            onClick={() => setCondition('damaged')}
            className={`px-4 py-2 rounded-lg text-small font-semibold border transition-colors ${
              condition === 'damaged'
                ? 'bg-danger text-white border-danger'
                : 'border-line text-muted hover:border-danger'
            }`}
          >
            {t('stocktake.scan.damaged')}
          </button>
        </div>
        <div className="flex items-center gap-3">
        <TourHelpButton tourId="stock_take" />
        {/* Phone as scanner — in the header flow, next to the header actions. */}
        <PhoneScanButton />
        <button
          type="button"
          data-testid="abandon-link"
          onClick={() => setShowAbandon(true)}
          className="text-small font-semibold text-critical hover:text-critical/80"
        >
          {t('stocktake.scan.abandon')}
        </button>
        </div>
      </div>

      {/* 123ru7v3w65: pieces of this count on open transfers — information only, links to each transfer. */}
      {session.openTransfers && session.openTransfers.length > 0 && (
        <div className="px-6 pt-4">
          <OpenTransfersNotice transfers={session.openTransfers} />
        </div>
      )}

      {/* Scan input + flash overlay — all mechanics live in useScanner/ScanShell */}
      <div className="bg-panel border-b border-line px-6 py-4" data-tour-anchor="stocktake-scan">
        <ScanShell scanner={scanner} placeholder={t('stocktake.scan.placeholder')} />
        {scanner.recentScans[0] && (() => {
          const data = scanner.recentScans[0].data as ScanData | undefined
          const style = styleOf(data?.classification)
          const Icon = style.icon
          return (
            <div
              data-testid="last-scan-feedback"
              className={`mt-2 flex items-center gap-2 rounded-lg border px-3 py-2 text-small font-medium ${style.bg} ${style.border} ${style.text}`}
            >
              <Icon size={16} strokeWidth={2} className="flex-shrink-0" />
              <span className="font-mono">{scanner.recentScans[0].barcode}</span>
              <span>—</span>
              <span>{scanner.recentScans[0].label}</span>
              {data?.transferId && (
                <Link to={`/transfers/${data.transferId}`} data-testid="last-scan-open-transfer"
                  className="ms-auto font-semibold text-trace-blue hover:underline whitespace-nowrap">
                  {t('stocktake.outOfScope.openTransfer')}
                </Link>
              )}
            </div>
          )
        })()}
        {countingPlace && (
          <div data-testid="stocktake-counting-place"
            className="mt-2 flex items-center gap-2 rounded-lg border border-trace-blue/30 bg-trace-blue/10 px-3 py-2 text-small text-primary">
            <MapPin size={16} strokeWidth={2} className="flex-shrink-0 text-trace-blue" />
            <span>{t('stocktake.scan.place.counting')}</span>
            <span className="font-mono font-semibold" dir="ltr">{countingPlace.code}</span>
            <span className="text-muted"><bdi>{placePath(countingPlace, t)}</bdi></span>
          </div>
        )}
      </div>

      {/* Blind counted + outcomes-only tally — never expected/remaining */}
      <div className="flex-1 overflow-y-auto p-6 space-y-6">
        <div className="text-center">
          <p className="text-caption text-muted uppercase tracking-widest">{t('stocktake.scan.countedLabel')}</p>
          <p className="text-6xl font-bold text-primary" data-testid="counted-display">{counted}</p>
        </div>

        <div className="flex flex-wrap justify-center gap-2">
          {(Object.keys(tally) as (keyof Tally)[]).map(bucket => {
            const style = FEEDBACK_STYLE[bucket]
            return (
              <span
                key={bucket}
                data-testid={`tally-${bucket}`}
                className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-caption font-semibold ${style.bg} ${style.border} ${style.text}`}
              >
                {t(`stocktake.scan.feedback.${bucket}`)}
                <span className="font-mono font-bold">{tally[bucket]}</span>
              </span>
            )
          })}
        </div>

        {session.untagged && (
          <UntaggedCountsPanel
            sessionId={id}
            rows={session.untagged}
            editable={session.status === 'open'}
            onSaved={reloadUntagged}
            scanInputRef={scanner.inputRef}
          />
        )}

        <div className="space-y-2">
          <h2 className="text-caption text-muted uppercase tracking-widest">{t('stocktake.scan.recent')}</h2>
          {recentByPiece.length === 0 ? (
            <p className="text-small text-muted">{t('stocktake.scan.noScansYet')}</p>
          ) : (
            <div className="space-y-2">
              {recentByPiece.map(entry => {
                const data = entry.data as ScanData | undefined
                const style = styleOf(data?.classification)
                const Icon = style.icon
                return (
                  <div
                    key={entry.key}
                    className={`flex items-center gap-3 rounded-lg border px-3 py-2 ${style.bg} ${style.border}`}
                  >
                    <Icon size={16} strokeWidth={2} className={`flex-shrink-0 ${style.text}`} />
                    <span className="font-mono text-small text-primary flex-1">{entry.barcode.slice(-10)}</span>
                    {data?.scanDevice === 'phone' && <ViaPhoneTag />}
                    <span className={`text-caption font-semibold ${style.text}`}>
                      {entry.label}
                    </span>
                    <button
                      data-testid={`unscan-${entry.key}`}
                      onClick={() => handleUnscan(entry.key, data)}
                      className="text-muted hover:text-primary ms-1"
                      title={t('stocktake.scan.unscan')}
                    >
                      <Undo2 size={14} strokeWidth={2} />
                    </button>
                  </div>
                )
              })}
            </div>
          )}
        </div>
      </div>

      {/* Review — hands off to the manager screen */}
      <div className="bg-panel border-t border-line px-6 py-4">
        <Button variant="secondary" className="w-full" onClick={() => navigate(`/stock-take/${id}/review`)}>
          {t('stocktake.scan.review')}
        </Button>
      </div>

      {showAbandon && (
        <Modal onClose={() => setShowAbandon(false)} title={t('stocktake.scan.abandonConfirmTitle')}>
          <div className="space-y-4">
            <p className="text-body text-primary">{t('stocktake.scan.abandonConfirmBody')}</p>
            {abandonError && <p className="text-small text-danger">{abandonError}</p>}
            <div className="flex gap-3 justify-end">
              <Button variant="secondary" onClick={() => setShowAbandon(false)}>{t('common.cancel')}</Button>
              <button className="btn-danger" disabled={abandoning} onClick={handleAbandon} data-testid="confirm-abandon">
                {abandoning && <Spinner size={16} />}
                {t('stocktake.scan.abandonConfirmButton')}
              </button>
            </div>
          </div>
        </Modal>
      )}
    </div>
  )
}
