import { useState, useRef, useEffect, useCallback } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import {
  ScanLine, SearchX, ChevronDown, Lock, RotateCcw, Search, Printer, MapPin,
} from 'lucide-react'
import {
  lookup, LookupResult, PieceLookupResult, TrackingLookupResult, OrderLookupResult, LabelCodeLookupResult, TimelineEvent,
  adjustPiece, releasePieceForAdjust, ADJUST_REASONS, AdjustReason, PieceCommittedError,
  voidPiece, holdPiece, unholdPiece, VOID_REASONS, HOLD_REASONS, VoidReason, HoldReason,
  restorePiece, RESTORE_REASONS, RestoreReason, markPieceSold, markPieceNotSold,
  getRoleFromToken, reprintPieceLabel, ReprintLabelError,
  movePiecePlace, getPutAwayPlaces, PlaceRef, PlaceStickerLookupResult, ServerMessageError,
} from '../api'
import { Alert, Badge, Button, Modal, Spinner, cn, useToast } from '../components/ui'
import { placePath } from './putaway/placePath'
import WhereIsItDrawer from './places/WhereIsItDrawer'
import { UntaggedSplit } from '../components/UntaggedSplit'
import OrderDrawer from '../components/OrderDrawer'
import LookupExchangeDialog from '../components/LookupExchangeDialog'
import { useCapabilities } from '../capabilities'
import ScanHelperChips from '../components/scanHelpers/ScanHelperChips'

// ── Helpers ───────────────────────────────────────────────────────────────────

function formatDate(iso: string) {
  return new Date(iso).toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' })
}

function formatDateTime(iso: string) {
  const d = new Date(iso)
  return d.toLocaleDateString(undefined, { day: 'numeric', month: 'short' })
    + ' · '
    + d.toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' })
}

// ── Timeline phrase ───────────────────────────────────────────────────────────

/** Warehouse places: a place change is not a status change — no status pill. */
const PLACE_PHRASES = new Set(['put_away', 'place_moved', 'place_cleared', 'box_moved'])

function TimelinePhrase({ event }: { event: TimelineEvent }) {
  const { t } = useTranslation()
  // Unpack-order: an order unpack names its reason ("Other" shows the manager's own note).
  const unpack = event.phraseKey !== 'unpacked_order' ? {} : {
    reason: event.unpackReason === 'other' && event.unpackNote ? event.unpackNote
      : t(`fulfill.unpack.reasons.${event.unpackReason ?? 'customer_edited_order'}`),
  }
  return (
    <span>
      {t(`lookup.phrase.${event.phraseKey}`, {
        ...unpack,
        orderNumber:  event.orderNumber  ?? '',
        location:     event.locationName ?? '',
        toStatus:     event.toStatus     ?? '',
        code:         event.labelCode    ?? '',
        run:          event.factoryRun   ?? '',
        fromPlace:    event.fromPlace    ?? '',
        toPlace:      event.toPlace      ?? '',
        box:          event.box          ?? '',
        defaultValue: event.phraseKey.replace(/_/g, ' '),
      })}
    </span>
  )
}

// ── Status→from→to mini-pills ─────────────────────────────────────────────────

function TransitionPill({ from, to }: { from: string | null; to: string | null }) {
  if (!from && !to) return null
  return (
    <span className="inline-flex items-center gap-1 text-caption text-muted font-mono bg-elevated border border-line rounded-full px-2 py-0.5">
      {from && <span>{from.replace(/_/g, ' ')}</span>}
      {from && to && <span className="text-line">→</span>}
      {!from && <span>—</span>}
      {to && <span className="text-muted">{to.replace(/_/g, ' ')}</span>}
    </span>
  )
}

// ── Meta field (bordered cell, per mockup) ──────────────────────────────────────

function MetaField({ label, children, className = '' }: { label: string; children: React.ReactNode; className?: string }) {
  return (
    <div className={`bg-surface border border-line rounded-lg p-3 ${className}`}>
      <p className="text-caption text-muted mb-1">{label}</p>
      <p className="text-small text-primary font-semibold">{children}</p>
    </div>
  )
}

// ── Unused label code (flexible labeling) ────────────────────────────────────

/** A label printed for a product that no piece carries yet — what it's for, and to tag it first. */
function LabelCodeView({ result }: { result: LabelCodeLookupResult }) {
  const { t } = useTranslation()
  const factory = result.kind === 'factory'
  return (
    <div className="card p-6 space-y-4 animate-fadeIn" data-testid="label-code-view">
      <div className="flex items-start justify-between gap-4">
        <div className="min-w-0">
          <p className="text-caption text-muted font-mono uppercase tracking-widest mb-1" dir="ltr">{result.code}</p>
          <h2 className="text-h2 text-primary leading-tight">
            <bdi>{result.variant.productTitle}</bdi>
            {result.variant.title && result.variant.title !== 'Default Title' && (
              <span className="text-muted font-normal"> / <bdi>{result.variant.title}</bdi></span>
            )}
          </h2>
          {result.variant.sku && <p className="text-small text-muted font-mono mt-1" dir="ltr">{result.variant.sku}</p>}
        </div>
        <Badge tone="warning" label={t(factory ? 'lookup.labelCode.factoryIssued' : 'lookup.labelCode.issued')} className="flex-shrink-0 mt-1" />
      </div>
      <Alert tone="info" title={t(factory ? 'lookup.labelCode.factoryTitle' : 'lookup.labelCode.title')}>
        {t(factory ? 'lookup.labelCode.factoryBody' : 'lookup.labelCode.body')}
      </Alert>
    </div>
  )
}

// ── Place sticker (warehouse places) ──────────────────────────────────────────

/** A scanned place sticker: which place it is, where, and how many pieces are on it. */
function PlaceStickerView({ result }: { result: PlaceStickerLookupResult }) {
  const { t } = useTranslation()
  return (
    <div className="card p-6 space-y-4 animate-fadeIn" data-testid="place-sticker-view">
      <div className="flex items-start justify-between gap-4">
        <div className="min-w-0">
          <p className="text-caption text-muted uppercase tracking-widest mb-1">{t('lookup.placeSticker.title')}</p>
          <h2 className="text-h2 text-primary leading-tight font-mono" dir="ltr">{result.code}</h2>
          <p className="text-small text-muted mt-1">{placePath(result, t)} · {result.locationName}</p>
        </div>
        <Badge tone={result.archived ? 'neutral' : 'info'} className="flex-shrink-0 mt-1"
          label={result.archived ? t('lookup.placeSticker.archived') : t(`lookup.placeSticker.kind.${result.kind}`)} />
      </div>
      <p className="text-body text-primary" data-testid="place-sticker-pieces">
        {t('lookup.placeSticker.pieces', { count: result.pieces })}
      </p>
    </div>
  )
}

// ── Move a piece to another place (warehouse places) ──────────────────────────
// Every role. The dialog has its OWN scan input (a place sticker) and the location's shelves and boxes to pick
// from, plus "No place". The server is the one writer (recordPlaceChange) and decides what's allowed.

function MovePlaceButton({ piece, onDone }: { piece: PieceLookupResult; onDone: () => void }) {
  const { t } = useTranslation()
  const [open, setOpen] = useState(false)
  return (
    <>
      <button data-testid="move-place-btn" onClick={() => setOpen(true)}
        className="btn-outline text-small inline-flex items-center gap-1.5">
        <MapPin size={12} />{t('lookup.move.button')}
      </button>
      {open && <MovePlaceDialog piece={piece} onClose={() => setOpen(false)} onMoved={() => { setOpen(false); onDone() }} />}
    </>
  )
}

function MovePlaceDialog({ piece, onClose, onMoved }: { piece: PieceLookupResult; onClose: () => void; onMoved: () => void }) {
  const { t, i18n } = useTranslation()
  const { toast } = useToast()
  const [places, setPlaces] = useState<PlaceRef[] | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const inputRef = useRef<HTMLInputElement>(null)
  const current = piece.place ?? null

  useEffect(() => {
    getPutAwayPlaces(piece.currentLocation?.id).then(setPlaces).catch(() => setPlaces([]))
  }, [piece.currentLocation?.id])

  async function apply(body: { placeId?: string; scan?: string }) {
    setBusy(true)
    setError(null)
    try {
      const r = await movePiecePlace(piece.id, body)
      toast({ tone: 'success', message: r.to ? t('lookup.move.done', { code: r.to.code }) : t('lookup.move.cleared') })
      onMoved()
    } catch (e: unknown) {
      setError(e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('lookup.move.error'))
      setBusy(false)
      if (inputRef.current) { inputRef.current.value = ''; inputRef.current.focus() }
    }
  }

  return (
    <Modal title={t('lookup.move.title')} onClose={() => { if (!busy) onClose() }}>
      <div className="space-y-4" data-testid="move-place-dialog">
        <p className="text-small text-muted">
          {current ? t('lookup.move.nowIn', { code: current.code }) : t('lookup.move.nowNone')}
        </p>
        <input
          ref={inputRef}
          type="text"
          className="input-scan w-full"
          placeholder={t('lookup.move.scanPlaceholder')}
          aria-label={t('lookup.move.scanPlaceholder')}
          disabled={busy}
          data-testid="move-place-scan"
          onKeyDown={e => {
            if (e.key !== 'Enter') return
            // Every scan input strips ALL whitespace before it's sent.
            const code = (e.target as HTMLInputElement).value.replace(/\s+/g, '')
            if (code) apply({ scan: code })
          }}
          autoFocus
        />
        {error && <p className="text-small text-danger" role="alert" data-testid="move-place-error">{error}</p>}
        <div>
          <p className="text-caption text-muted uppercase tracking-wider mb-2">{t('lookup.move.orPick')}</p>
          {places === null ? <Spinner size={18} /> : places.length === 0 ? (
            <p className="text-small text-muted">{t('lookup.move.noPlaces')}</p>
          ) : (
            <ul className="max-h-64 overflow-y-auto border border-line rounded-lg divide-y divide-line">
              {places.map(p => (
                <li key={p.id}>
                  <button type="button" disabled={busy || p.id === current?.id} onClick={() => apply({ placeId: p.id })}
                    data-testid={`move-place-option-${p.code}`}
                    className={cn('w-full flex items-center justify-between gap-3 px-3 py-2.5 text-start hover:bg-elevated disabled:opacity-50',
                      p.id === current?.id && 'bg-trace-blue/[0.06]')}>
                    <span className="font-mono text-small font-semibold text-primary" dir="ltr">{p.code}</span>
                    <span className="text-small text-muted truncate">{placePath(p, t)}</span>
                  </button>
                </li>
              ))}
            </ul>
          )}
        </div>
        <div className="flex gap-2 justify-end">
          <Button variant="secondary" disabled={busy} onClick={onClose}>{t('common.cancel')}</Button>
          {current && (
            <Button variant="secondary" disabled={busy} onClick={() => apply({})}>{t('lookup.move.noPlace')}</Button>
          )}
        </div>
      </div>
    </Modal>
  )
}

// ── Piece lookup view ─────────────────────────────────────────────────────────

function PieceView({ result, onRefresh }: { result: PieceLookupResult; onRefresh: () => void }) {
  const { t } = useTranslation()
  // Flexible labeling: no printed code yet — nothing to reprint, and v1 allows no action until tagged.
  const untagged = result.shortCode === null
  // Warehouse places S5 — "Where is it" for this piece's variant (places tenants only: result.place is present).
  const [whereOpen, setWhereOpen] = useState(false)

  return (
    <div className="space-y-4 animate-fadeIn">
      {/* ── Header card ── */}
      <div className="card p-6">
        <div className="flex items-start justify-between gap-4 mb-5">
          <div className="min-w-0">
            {/* Short code — what the printed sticker carries; mono as spec requires for IDs.
                The internal PC- barcode is in the meta grid ("Internal code"). */}
            {untagged ? (
              <div className="mb-1.5" data-testid="piece-untagged-badge">
                <Badge tone="warning" label={t('untagged.badge')} />
              </div>
            ) : (
              <p data-testid="piece-short-code" className="text-caption text-muted font-mono uppercase tracking-widest mb-1">
                {result.shortCode}
              </p>
            )}
            <h2 className="text-h2 text-primary leading-tight">
              {result.variant.productTitle}
              {result.variant.title && result.variant.title !== 'Default Title' && (
                <span className="text-muted font-normal"> / {result.variant.title}</span>
              )}
            </h2>
            {/* SKU — mono */}
            {result.variant.sku && (
              <p className="text-small text-muted font-mono mt-1">{result.variant.sku}</p>
            )}
            {result.place !== undefined && (
              <button type="button" data-testid="lookup-where-is-it" onClick={() => setWhereOpen(true)}
                className="mt-1.5 text-small font-semibold text-trace-blue hover:underline">
                {t('whereIsIt.button')}
              </button>
            )}
          </div>
          {result.sentDamaged ? (
            // B1: out on a transfer it left damaged — "Out on transfer · sent damaged".
            <span className="flex-shrink-0 mt-1 flex items-center gap-1.5" data-testid="piece-sent-damaged">
              <Badge status={result.status} />
              <span className="text-small font-semibold text-danger">· {t('lookup.sentDamaged')}</span>
            </span>
          ) : result.damagedAway ? (
            // B3: damaged at another location (moved there one-way) — "Damaged · <location>".
            <span className="flex-shrink-0 mt-1 flex items-center gap-1.5" data-testid="piece-damaged-away">
              <Badge status={result.status} />
              <span className="text-small font-semibold text-danger">· {result.currentLocation?.name}</span>
            </span>
          ) : result.status === 'plan_held' ? (
            // Kashier S7b: held by the store's plan — only an upgrade releases it (no Lookup action can).
            <span className="flex-shrink-0 mt-1 flex items-center gap-1.5" data-testid="piece-plan-held">
              <Badge status={result.status} />
              <span className="text-small text-muted">· {t('lookup.planHeldHint')}</span>
            </span>
          ) : (
            <Badge status={result.status} className="flex-shrink-0 mt-1" />
          )}
        </div>

        {/* Meta grid — bordered cells per mockup */}
        <div className="grid grid-cols-2 sm:grid-cols-5 gap-3 pt-5 border-t border-line">
          <MetaField label={t('lookup.location')}>
            {result.currentLocation?.name ?? <span className="text-muted font-normal">{t('common.na')}</span>}
          </MetaField>
          {/* Warehouse places tenants only: the piece's shelf / box and its path. */}
          {result.place !== undefined && (
            <MetaField label={t('lookup.place')} className="col-span-2">
              {result.place ? (
                <span data-testid="piece-place">
                  <span className="font-mono" dir="ltr">{result.place.code}</span>
                  <span className="block text-caption text-muted font-normal mt-0.5">{placePath(result.place, t)}</span>
                </span>
              ) : (
                <span className="text-warning-text font-normal" data-testid="piece-no-place">{t('lookup.noPlace')}</span>
              )}
            </MetaField>
          )}
          <MetaField label={t('lookup.order')}>
            {result.currentOrder ? (
              <span className="font-mono text-trace-blue">
                {result.currentOrder.number ?? result.currentOrder.id.slice(-8)}
              </span>
            ) : (
              <span className="text-muted font-normal">{t('common.na')}</span>
            )}
          </MetaField>
          <MetaField label={t('lookup.shipment')}>
            {result.currentShipment ? (
              <span className="font-mono text-cyan">
                {result.currentShipment.trackingNumber}
              </span>
            ) : (
              <span className="text-muted font-normal">{t('common.na')}</span>
            )}
          </MetaField>
          <MetaField label={t('lookup.receivedAt')}>
            {formatDate(result.receivedAt)}
          </MetaField>
          <MetaField label={t('lookup.condition')}>
            <span className={result.condition === 'damaged' ? 'text-danger' : 'text-success-text'}>
              {t(`lookup.conditionValue.${result.condition}`)}
            </span>
          </MetaField>
          <MetaField label={t('lookup.internalCode')} className="col-span-2">
            <span data-testid="piece-internal-code" className="font-mono break-all">{result.barcode}</span>
          </MetaField>
        </div>

        {result.receivingSession && (
          <div className="mt-4 pt-4 border-t border-line">
            <p className="text-caption text-muted uppercase tracking-wider mb-1">
              {t('lookup.receivingSession')}
            </p>
            <Link to="/receiving" className="text-small text-trace-blue hover:text-trace-blue-hover transition-colors">
              {result.receivingSession.locationName ?? result.receivingSession.id.slice(-8)}
            </Link>
          </div>
        )}

        {result.variantStock && (
          <div className="mt-4 pt-4 border-t border-line">
            <UntaggedSplit split={result.variantStock} />
          </div>
        )}

        {untagged ? (
          <div className="mt-4" data-testid="piece-untagged-note">
            <Alert tone="info" title={t('untagged.pieceTitle')}>{t('untagged.pieceNote')}</Alert>
          </div>
        ) : (
          <>
            <ReprintLabelButton pieceId={result.id} canReprint={result.canReprint} onDone={onRefresh}>
              {result.canPlace && <MovePlaceButton piece={result} onDone={onRefresh} />}
            </ReprintLabelButton>

            <AdjustPanel pieceId={result.id} pieceStatus={result.status} canUndoSold={result.canUndoSold === true}
              canExchange={result.canExchange === true} lookupExchange={result.lookupExchange ?? null}
              piece={{ id: result.id, shortCode: result.shortCode, productTitle: result.variant.productTitle,
                variantTitle: result.variant.title }}
              onDone={onRefresh} />
          </>
        )}
      </div>

      {whereOpen && (
        <WhereIsItDrawer variantId={result.variant.id}
          title={[result.variant.productTitle, result.variant.title !== 'Default Title' ? result.variant.title : null].filter(Boolean).join(' / ')}
          onClose={() => setWhereOpen(false)} />
      )}

      {/* ── Chain-of-custody timeline ── */}
      <div className="card p-6">
        <h3 className="text-h3 text-primary mb-5">{t('lookup.timeline')}</h3>

        {result.timeline.length === 0 ? (
          <p className="text-body text-muted">{t('lookup.noTimeline')}</p>
        ) : (
          <div className="flex flex-col">
            {result.timeline.map((event, idx) => {
              const isLast = idx === result.timeline.length - 1
              return (
                <div key={event.id} className="flex gap-3.5">
                  {/* Node column — pulsing success dot for the latest event, small muted dot for the rest */}
                  <div className="w-3.5 flex flex-col items-center flex-shrink-0">
                    {idx === 0 ? (
                      <span className="relative flex h-2.5 w-2.5 mt-0.5">
                        <span className="animate-dotPing absolute inline-flex h-full w-full rounded-full bg-success opacity-75" />
                        <span className="relative inline-flex rounded-full h-2.5 w-2.5 bg-success" />
                      </span>
                    ) : (
                      <span className="inline-block h-2 w-2 rounded-full bg-muted mt-1" />
                    )}
                    {!isLast && <span className="w-px flex-1 bg-line mt-1" />}
                  </div>

                  <div className={cnPad(isLast)}>
                    <p className="text-body text-primary leading-relaxed">
                      <TimelinePhrase event={event} />
                    </p>
                    <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 mt-1.5">
                      <span className={`text-small ${event.isSystem ? 'italic text-muted' : 'text-muted'}`}>
                        {event.isSystem ? t('lookup.system') : event.actor}
                      </span>
                      {(event.fromStatus || event.toStatus) && !PLACE_PHRASES.has(event.phraseKey) && (
                        <TransitionPill from={event.fromStatus} to={event.toStatus} />
                      )}
                      {event.locationName && (
                        <span className="text-small text-muted">{event.locationName}</span>
                      )}
                    </div>
                    <time className="block text-caption text-muted font-mono mt-1">
                      {formatDateTime(event.occurredAt)}
                    </time>
                  </div>
                </div>
              )
            })}
          </div>
        )}
      </div>
    </div>
  )
}

function cnPad(isLast: boolean) {
  return isLast ? 'flex-1' : 'flex-1 pb-5'
}

// ── Reprint label ─────────────────────────────────────────────────────────────
// A fresh copy of the piece's EXISTING label (same short code). Owner / manager only —
// hidden for workers like AdjustPanel; the server enforces the role too. Which statuses
// qualify is decided server-side (canReprint) — this component never lists them.

function ReprintLabelButton({ pieceId, canReprint, onDone, children }: {
  pieceId: string
  canReprint: boolean
  onDone: () => void
  /** Actions shown beside Reprint (warehouse places: Move) — also for a worker, who has no Reprint. */
  children?: React.ReactNode
}) {
  const { t } = useTranslation()
  const [confirming, setConfirming] = useState(false)
  const [printing,   setPrinting]   = useState(false)
  const [error,      setError]      = useState<string | null>(null)

  const role = getRoleFromToken()
  if (role !== 'owner' && role !== 'manager') {
    return children ? <div className="mt-4 pt-4 border-t border-line flex flex-wrap items-center gap-2">{children}</div> : null
  }

  async function handlePrint() {
    setPrinting(true)
    setError(null)
    try {
      await reprintPieceLabel(pieceId)
      setConfirming(false)
      onDone()
    } catch (e) {
      setConfirming(false)
      if (e instanceof ReprintLabelError && e.code === 'REPRINT_NOT_ALLOWED') setError(t('lookup.reprint.errorNotAllowed'))
      else if (e instanceof ReprintLabelError && e.status === 403)         setError(t('lookup.reprint.errorForbidden'))
      else                                                                  setError(t('lookup.reprint.errorGeneric'))
    } finally {
      setPrinting(false)
    }
  }

  return (
    <div className="mt-4 pt-4 border-t border-line space-y-2">
      <div className="flex flex-wrap items-center gap-2">
        <span title={canReprint ? undefined : t('lookup.reprint.disabledTooltip')} className="inline-flex">
          <button
            data-testid="reprint-label-btn"
            onClick={() => { setError(null); setConfirming(true) }}
            disabled={!canReprint}
            className="btn-outline text-small inline-flex items-center gap-1.5"
          >
            <Printer size={12} />{t('lookup.reprint.button')}
          </button>
        </span>
        {children}
      </div>

      {error && <p data-testid="reprint-label-error" className="text-small text-danger">{error}</p>}

      {confirming && (
        <Modal title={t('lookup.reprint.confirmTitle')} onClose={() => setConfirming(false)}>
          <div className="space-y-4">
            <p className="text-body text-primary">{t('lookup.reprint.confirmBody')}</p>
            <div className="flex gap-3 justify-end">
              <Button variant="secondary" onClick={() => setConfirming(false)}>{t('common.cancel')}</Button>
              <Button loading={printing} onClick={handlePrint}>
                {t('lookup.reprint.print')}
              </Button>
            </div>
          </div>
        </Modal>
      )}
    </div>
  )
}

// ── Adjust panel (FR-13 + FR-13.x Void/On Hold) ────────────────────────────────

type AdjustTarget = 'lost' | 'damaged' | 'destroyed' | 'void' | 'on_hold'

const TARGET_REASONS: Record<AdjustTarget, readonly string[]> = {
  lost: ADJUST_REASONS,
  damaged: ADJUST_REASONS,
  destroyed: ADJUST_REASONS,
  void: VOID_REASONS,
  on_hold: HOLD_REASONS,
}

// Which pills are reachable depends on the piece's CURRENT status — mirrors
// InventoryLedger.ALLOWED exactly: from available, all five edges exist
// (available:lost/damaged/destroyed/voided/on_hold); from on_hold, only the three
// escalation edges exist (on_hold:lost/damaged/destroyed) — on_hold has no self-edge
// and no on_hold:voided edge.
const AVAILABLE_TARGETS: AdjustTarget[] = ['lost', 'damaged', 'destroyed', 'void', 'on_hold']
const ON_HOLD_TARGETS: AdjustTarget[]   = ['lost', 'damaged', 'destroyed']

interface AdjustPanelProps {
  pieceId: string
  pieceStatus: string
  /** Sold pieces: the sale was a Lookup "Sold" (server-computed) — only then is "Not sold" offered. */
  canUndoSold?: boolean
  /** C2: available piece on a store that ships with its own courier — Lookup's Exchange is offered (server-computed). */
  canExchange?: boolean
  /** C2: the piece is reserved to this Lookup exchange. */
  lookupExchange?: { requestId: string; reference: string } | null
  piece?: { id: string; shortCode: string | null; productTitle: string; variantTitle: string }
  onDone: () => void
}

function AdjustPanel({ pieceId, pieceStatus, canUndoSold = false, canExchange = false, lookupExchange = null, piece,
                       onDone }: AdjustPanelProps) {
  const { t } = useTranslation()
  const [open,        setOpen]        = useState(false)
  const [target,      setTarget]      = useState<AdjustTarget>('lost')
  const [reason,      setReason]      = useState<string>(TARGET_REASONS.lost[0])
  const [note,        setNote]        = useState('')
  const [submitting,  setSubmitting]  = useState(false)
  const [error,       setError]       = useState<string | null>(null)
  const [committed,   setCommitted]   = useState<PieceCommittedError | null>(null)
  const [releasing,   setReleasing]   = useState(false)
  const [restoreOpen, setRestoreOpen] = useState(false)
  const [soldOpen,    setSoldOpen]    = useState(false)
  const [notSoldOpen, setNotSoldOpen] = useState(false)
  const [exchangeOpen, setExchangeOpen] = useState(false)

  const isLost      = pieceStatus === 'lost'
  const isOnHold    = pieceStatus === 'on_hold'
  const isDamaged   = pieceStatus === 'damaged'
  const isSold      = pieceStatus === 'sold'
  const targets     = isOnHold ? ON_HOLD_TARGETS : AVAILABLE_TARGETS
  const role = getRoleFromToken()
  const canAdjust = role === 'owner' || role === 'manager'

  if (!canAdjust) return null

  function selectTarget(t: AdjustTarget) {
    setTarget(t)
    setReason(TARGET_REASONS[t][0])
  }

  function handleOpen() {
    selectTarget(targets[0])
    setOpen(true)
  }

  async function handleFoundIt() {
    setSubmitting(true)
    setError(null)
    try {
      await adjustPiece(pieceId, 'available', reason as AdjustReason, undefined)
      onDone()
    } catch (e: unknown) {
      setError(e instanceof Error ? e.message : 'Error')
    } finally {
      setSubmitting(false)
    }
  }

  async function handleReleaseFromHold() {
    setSubmitting(true)
    setError(null)
    try {
      await unholdPiece(pieceId)
      onDone()
    } catch (e: unknown) {
      setError(e instanceof Error ? e.message : 'Error')
    } finally {
      setSubmitting(false)
    }
  }

  async function handleSubmit(e: React.FormEvent) {
    e.preventDefault()
    if (reason === 'other' && !note.trim()) return
    setSubmitting(true)
    setError(null)
    setCommitted(null)
    try {
      if (target === 'void') {
        await voidPiece(pieceId, reason as VoidReason, note.trim() || undefined)
      } else if (target === 'on_hold') {
        await holdPiece(pieceId, reason as HoldReason, note.trim() || undefined)
      } else {
        await adjustPiece(pieceId, target, reason as AdjustReason, note.trim() || undefined)
      }
      setOpen(false)
      onDone()
    } catch (err: unknown) {
      if (err instanceof Response || (err instanceof Error && err.message.includes('409'))) {
        try {
          const body: PieceCommittedError = err instanceof Response
            ? await err.json()
            : JSON.parse(err.message.replace(/^409: /, ''))
          if (body.error === 'PIECE_COMMITTED') { setCommitted(body); return }
        } catch { /* fall through */ }
      }
      setError(err instanceof Error ? err.message : 'Error')
    } finally {
      setSubmitting(false)
    }
  }

  function handleRestoreOpen() {
    setReason(RESTORE_REASONS[0])
    setNote('')
    setError(null)
    setCommitted(null)
    setRestoreOpen(true)
  }

  async function handleRestore(e: React.FormEvent) {
    e.preventDefault()
    if (reason === 'other' && !note.trim()) return
    setSubmitting(true)
    setError(null)
    setCommitted(null)
    try {
      await restorePiece(pieceId, reason as RestoreReason, note.trim() || undefined)
      setRestoreOpen(false)
      onDone()
    } catch (err: unknown) {
      if (err instanceof Response || (err instanceof Error && err.message.includes('409'))) {
        try {
          const body: PieceCommittedError = err instanceof Response
            ? await err.json()
            : JSON.parse(err.message.replace(/^409: /, ''))
          if (body.error === 'PIECE_COMMITTED') { setCommitted(body); return }
        } catch { /* fall through */ }
      }
      setError(err instanceof Error ? err.message : 'Error')
    } finally {
      setSubmitting(false)
    }
  }

  function handleSoldOpen() {
    setNote('')
    setError(null)
    setCommitted(null)
    setSoldOpen(true)
  }

  async function handleSold(e: React.FormEvent) {
    e.preventDefault()
    setSubmitting(true)
    setError(null)
    setCommitted(null)
    try {
      await markPieceSold(pieceId, note.trim() || undefined)
      setSoldOpen(false)
      onDone()
    } catch (err: unknown) {
      if (err instanceof Response || (err instanceof Error && err.message.includes('409'))) {
        try {
          const body: PieceCommittedError = err instanceof Response
            ? await err.json()
            : JSON.parse(err.message.replace(/^409: /, ''))
          if (body.error === 'PIECE_COMMITTED') { setCommitted(body); return }
        } catch { /* fall through */ }
      }
      setError(err instanceof Error ? err.message : 'Error')
    } finally {
      setSubmitting(false)
    }
  }

  async function handleNotSold() {
    setSubmitting(true)
    setError(null)
    try {
      await markPieceNotSold(pieceId)
      setNotSoldOpen(false)
      onDone()
    } catch (e: unknown) {
      setError(e instanceof Error ? e.message : 'Error')
    } finally {
      setSubmitting(false)
    }
  }

  async function handleRelease() {
    if (!committed) return
    setReleasing(true)
    setError(null)
    try {
      await releasePieceForAdjust(pieceId)
      setCommitted(null)
    } catch (e: unknown) {
      setError(e instanceof Error ? e.message : 'Error')
    } finally {
      setReleasing(false)
    }
  }

  return (
    <div className="mt-4 pt-4 border-t border-line space-y-2">
      {/* ── Found It button (lost pieces only) — no Adjust button here (approved by
          Marawan): lost's only legal edge is lost:available, i.e. Found It itself, so
          opening Adjust from a lost piece has no reachable pill — it was a dead
          affordance, now removed rather than preserved. ── */}
      {isLost && !open && (
        <div className="flex flex-wrap gap-2">
          <button
            data-testid="found-it-btn"
            onClick={handleFoundIt}
            disabled={submitting}
            className="btn-brand text-small"
          >
            {submitting ? <Spinner size={14} /> : t('adjust.foundIt')}
          </button>
        </div>
      )}

      {/* ── Release from Hold + Adjust (on_hold pieces) — Adjust here is NOT dead: it's
          the only path to the on_hold->damaged/lost/destroyed escalation edges. ── */}
      {isOnHold && !open && (
        <div className="flex flex-wrap gap-2">
          <button
            data-testid="release-hold-btn"
            onClick={handleReleaseFromHold}
            disabled={submitting}
            className="btn-brand text-small inline-flex items-center gap-1.5"
          >
            {submitting ? <Spinner size={14} /> : <><RotateCcw size={12} />{t('adjust.releaseFromHold')}</>}
          </button>
          <button
            data-testid="adjust-open-btn"
            onClick={handleOpen}
            className="btn-outline text-small"
          >
            {t('adjust.title')}
          </button>
        </div>
      )}

      {/* ── Back to good (damaged pieces) — damaged → available, manager+ ── */}
      {isDamaged && !restoreOpen && (
        <div className="flex flex-wrap gap-2">
          <button
            data-testid="back-to-good-btn"
            onClick={handleRestoreOpen}
            className="btn-brand text-small inline-flex items-center gap-1.5"
          >
            <RotateCcw size={12} />{t('adjust.backToGood')}
          </button>
        </div>
      )}

      {/* ── Not sold (a Lookup sale only — never a transfer's off-book sale) — sold → available,
          after a short confirm (no note) ── */}
      {isSold && canUndoSold && !notSoldOpen && (
        <div className="flex flex-wrap gap-2">
          <button
            data-testid="not-sold-btn"
            onClick={() => { setNotSoldOpen(true); setError(null) }}
            className="btn-brand text-small inline-flex items-center gap-1.5"
          >
            <RotateCcw size={12} />{t('adjust.notSold')}
          </button>
        </div>
      )}
      {isSold && canUndoSold && notSoldOpen && (
        <div data-testid="not-sold-confirm" className="space-y-3 rounded-lg border border-line p-4 bg-surface">
          <p className="text-small text-primary">{t('adjust.notSoldConfirm')}</p>
          {error && <p className="text-small text-danger">{error}</p>}
          <div className="flex gap-2 justify-end">
            <button
              type="button"
              onClick={() => { setNotSoldOpen(false); setError(null) }}
              className="btn-outline text-small"
            >
              {t('common.cancel')}
            </button>
            <button
              type="button"
              data-testid="not-sold-confirm-btn"
              onClick={handleNotSold}
              disabled={submitting}
              className="btn-brand text-small"
            >
              {submitting ? <Spinner size={14} /> : t('adjust.notSoldSubmit')}
            </button>
          </div>
        </div>
      )}

      {/* ── Sold + Adjust buttons (available) ── */}
      {pieceStatus === 'available' && !open && !soldOpen && (
        <div className="flex flex-wrap gap-2">
          <button
            data-testid="sold-open-btn"
            onClick={handleSoldOpen}
            className="btn-outline text-small"
          >
            {t('adjust.sold')}
          </button>
          {canExchange && piece && (
            <button
              data-testid="exchange-open-btn"
              onClick={() => { setExchangeOpen(true); setError(null) }}
              className="btn-outline text-small"
            >
              {t('lookupExchange.button')}
            </button>
          )}
          <button
            data-testid="adjust-open-btn"
            onClick={handleOpen}
            className="btn-outline text-small"
          >
            {t('adjust.title')}
          </button>
        </div>
      )}
      {exchangeOpen && piece && (
        <LookupExchangeDialog piece={piece} onClose={() => setExchangeOpen(false)}
          onCreated={() => { setExchangeOpen(false); onDone() }} />
      )}

      {/* ── C2: reserved to a Lookup exchange — freed only by that exchange's Cancel exchange ── */}
      {lookupExchange && (
        <div data-testid="lookup-exchange-note">
          <Alert tone="info" title={t('lookupExchange.reservedTitle', { reference: lookupExchange.reference })}>
            {t('lookupExchange.reservedBody')}{' '}
            <Link to={`/exchanges?tab=requests&request=${lookupExchange.requestId}`}
              className="text-trace-blue hover:text-trace-blue-hover font-medium">
              {t('lookupExchange.openRequest', { reference: lookupExchange.reference })}
            </Link>
          </Alert>
        </div>
      )}

      {/* ── Committed guard — critical-tinted per mockup ── */}
      {committed && (
        <div className="rounded-lg border border-danger/30 bg-danger/10 p-3 flex items-center gap-2">
          <Lock size={13} className="text-danger flex-shrink-0" />
          <span className="text-small text-danger flex-1">
            {t('adjust.committedBody', {
              status: pieceStatus,
              orderNumber: committed.orderNumber,
            })}
          </span>
          <button
            data-testid="release-btn"
            onClick={handleRelease}
            disabled={releasing}
            className="bg-transparent border border-danger/30 text-danger rounded-md px-2.5 py-1 text-caption font-semibold hover:bg-danger/10 transition-colors flex-shrink-0"
          >
            {releasing ? <Spinner size={12} /> : t('adjust.releaseBtn')}
          </button>
        </div>
      )}

      {/* ── Adjust form ── */}
      {open && !committed && (
        <form onSubmit={handleSubmit} className="space-y-4 rounded-lg border border-warning/30 p-4 bg-surface">
          <p className="text-caption font-bold text-warning-text uppercase tracking-wider">{t('adjust.managerOnly')}</p>

          {/* Target status — segmented pills, per mockup */}
          <div className="space-y-1">
            <label className="text-caption text-muted uppercase tracking-wider">{t('adjust.toStatus')}</label>
            <div className="inline-flex flex-wrap bg-elevated border border-line rounded-lg p-0.5 gap-0.5">
              {targets.map(s => (
                <button
                  key={s}
                  type="button"
                  onClick={() => selectTarget(s)}
                  className={`px-3 py-1.5 rounded-md text-small font-semibold transition-colors ${
                    target === s
                      ? 'bg-danger text-white'
                      : 'text-muted hover:text-primary'
                  }`}
                >
                  {t(`adjust.statusLabel.${s}`)}
                </button>
              ))}
            </div>
          </div>

          {/* Reason — swaps options per target */}
          <div className="space-y-1">
            <label className="text-caption text-muted uppercase tracking-wider">{t('adjust.reason')}</label>
            <div className="relative">
              <select
                value={reason}
                onChange={e => setReason(e.target.value)}
                className="input w-full bg-elevated appearance-none pe-9"
              >
                {TARGET_REASONS[target].map(r => (
                  <option key={r} value={r}>{t(`adjust.reasonLabel.${r}`)}</option>
                ))}
              </select>
              <ChevronDown size={13} className="pointer-events-none absolute end-3 top-1/2 -translate-y-1/2 text-muted" />
            </div>
          </div>

          {/* Note (required for other) */}
          <div className="space-y-1">
            <label className="text-caption text-muted uppercase tracking-wider">
              {t('adjust.note')}
              {reason === 'other' && <span className="text-danger ms-1">*</span>}
            </label>
            <textarea
              data-testid="adjust-note"
              value={note}
              onChange={e => setNote(e.target.value)}
              rows={2}
              placeholder={t('adjust.notePlaceholder')}
              required={reason === 'other'}
              className="input w-full resize-none bg-elevated"
            />
          </div>

          {error && <p className="text-small text-danger">{error}</p>}

          <div className="flex gap-2">
            <button
              type="submit"
              disabled={submitting || (reason === 'other' && !note.trim())}
              data-testid="adjust-submit-btn"
              className="btn-danger text-small"
            >
              {submitting ? <Spinner size={14} /> : t('adjust.submit')}
            </button>
            <button
              type="button"
              onClick={() => { setOpen(false); setError(null); setCommitted(null) }}
              className="btn-outline text-small"
            >
              {t('common.cancel')}
            </button>
          </div>
        </form>
      )}

      {/* ── Back to good form ── */}
      {restoreOpen && !committed && (
        <form onSubmit={handleRestore} className="space-y-4 rounded-lg border border-warning/30 p-4 bg-surface">
          <p className="text-caption font-bold text-warning-text uppercase tracking-wider">{t('adjust.managerOnly')}</p>
          <p className="text-small text-muted">{t('adjust.backToGoodDesc')}</p>

          <div className="space-y-1">
            <label className="text-caption text-muted uppercase tracking-wider">{t('adjust.reason')}</label>
            <div className="relative">
              <select
                data-testid="restore-reason"
                value={reason}
                onChange={e => setReason(e.target.value)}
                className="input w-full bg-elevated appearance-none pe-9"
              >
                {RESTORE_REASONS.map(r => (
                  <option key={r} value={r}>{t(`adjust.reasonLabel.${r}`)}</option>
                ))}
              </select>
              <ChevronDown size={13} className="pointer-events-none absolute end-3 top-1/2 -translate-y-1/2 text-muted" />
            </div>
          </div>

          <div className="space-y-1">
            <label className="text-caption text-muted uppercase tracking-wider">
              {t('adjust.note')}
              {reason === 'other' && <span className="text-danger ms-1">*</span>}
            </label>
            <textarea
              data-testid="restore-note"
              value={note}
              onChange={e => setNote(e.target.value)}
              rows={2}
              placeholder={t('adjust.notePlaceholder')}
              required={reason === 'other'}
              className="input w-full resize-none bg-elevated"
            />
          </div>

          {error && <p className="text-small text-danger">{error}</p>}

          <div className="flex gap-2">
            <button
              type="submit"
              disabled={submitting || (reason === 'other' && !note.trim())}
              data-testid="restore-submit-btn"
              className="btn-brand text-small"
            >
              {submitting ? <Spinner size={14} /> : t('adjust.backToGoodSubmit')}
            </button>
            <button
              type="button"
              onClick={() => { setRestoreOpen(false); setError(null) }}
              className="btn-outline text-small"
            >
              {t('common.cancel')}
            </button>
          </div>
        </form>
      )}

      {/* ── Mark as sold (confirm panel, mockup screen 3) ── */}
      {soldOpen && !committed && (
        <form
          onSubmit={handleSold}
          aria-label={t('adjust.soldTitle')}
          data-testid="sold-panel"
          className="space-y-4 rounded-lg border border-line p-4 bg-surface"
        >
          <div className="space-y-1">
            <h4 className="text-h3 text-primary">{t('adjust.soldTitle')}</h4>
            <p className="text-small text-muted">{t('adjust.soldDesc')}</p>
          </div>

          <div className="space-y-1">
            <label htmlFor="sold-note" className="text-caption text-muted uppercase tracking-wider">
              {t('adjust.note')} <span className="normal-case tracking-normal">{t('adjust.optional')}</span>
            </label>
            <input
              id="sold-note"
              data-testid="sold-note"
              type="text"
              value={note}
              onChange={e => setNote(e.target.value)}
              placeholder={t('adjust.soldNotePlaceholder')}
              className="input w-full bg-elevated"
            />
          </div>

          <Alert tone="info" title={t('adjust.soldShopifyNote')} />

          {error && <p className="text-small text-danger">{error}</p>}

          <div className="flex gap-2 justify-end">
            <button
              type="button"
              onClick={() => { setSoldOpen(false); setError(null) }}
              className="btn-outline text-small"
            >
              {t('common.cancel')}
            </button>
            <button
              type="submit"
              disabled={submitting}
              data-testid="sold-submit-btn"
              className="btn-brand text-small"
            >
              {submitting ? <Spinner size={14} /> : t('adjust.soldSubmit')}
            </button>
          </div>
        </form>
      )}

      {error && !open && !restoreOpen && !soldOpen && !notSoldOpen && !committed && (
        <p className="text-small text-danger">{error}</p>
      )}
    </div>
  )
}

// ── Tracking lookup view ──────────────────────────────────────────────────────

function PieceChip({ barcode }: { barcode: string }) {
  return (
    <Link
      to={`/lookup?q=${encodeURIComponent(barcode)}`}
      className="inline-flex items-center gap-1.5 bg-elevated border border-info/30 rounded-full px-2.5 py-1 text-small font-mono hover:border-info transition-colors"
    >
      <span className="w-1.5 h-1.5 rounded-full bg-info flex-shrink-0" />
      {barcode}
    </Link>
  )
}

function TrackingView({ result }: { result: TrackingLookupResult }) {
  const { t } = useTranslation()

  return (
    <div className="space-y-4 animate-fadeIn">
      <div className="card p-6">
        <div className="flex items-start justify-between gap-4">
          <div>
            <p className="text-caption text-muted uppercase tracking-wider mb-1">{t('lookup.trackingResult')}</p>
            {/* Tracking number — mono */}
            <h2 className="text-h2 text-primary font-mono">{result.trackingNumber}</h2>
          </div>
          <Badge status={result.internalState} className="flex-shrink-0 mt-1" />
        </div>
        <div className="mt-3 pt-3 border-t border-line">
          <MetaField label={t('lookup.order')}>
            <Link
              to={`/orders/${result.orderId}`}
              className="text-trace-blue hover:text-trace-blue-hover transition-colors"
            >
              {result.orderNumber ?? result.orderId.slice(-8)}
            </Link>
          </MetaField>
        </div>
      </div>

      <div className="card p-6">
        <h3 className="text-h3 text-primary mb-4">{t('lookup.trackingPieces')}</h3>
        {result.pieces.length === 0 ? (
          <p className="text-body text-muted">{t('lookup.noPieces')}</p>
        ) : (
          <div className="flex flex-wrap gap-2">
            {result.pieces.map(p => (
              <PieceChip key={p.pieceId} barcode={p.barcode} />
            ))}
          </div>
        )}
      </div>
    </div>
  )
}

/** S3d: an original order's Shopify-native exchanges (#…-X1), nested in its drawer from Lookup. */
export function ShopifyExchangesNested({ result, onOpen }: { result: OrderLookupResult; onOpen: (id: string) => void }) {
  const { t } = useTranslation()
  if (!result.shopifyExchanges?.length) return null
  return (
    <div data-testid="shopify-exchanges" className="mt-3 rounded-xl border border-line bg-elevated px-3 py-2">
      <p className="text-caption text-muted uppercase tracking-wider mb-1">{t('lookup.shopifyExchanges.title')}</p>
      <ul className="space-y-1">
        {result.shopifyExchanges.map(x => (
          <li key={x.orderId} className="flex items-center justify-between gap-2">
            <button type="button" onClick={() => onOpen(x.orderId)}
              className="font-mono text-small text-trace-blue hover:text-trace-blue-hover">
              {x.orderNumber}
            </button>
            <span className="text-small text-muted">
              {x.state === 'ended' ? t('lookup.shopifyExchanges.ended') : t('lookup.shopifyExchanges.live')}
            </span>
          </li>
        ))}
      </ul>
    </div>
  )
}

// ── Order lookup: no dedicated view component — resolving to an order opens the
// SAME OrderDrawer used from the Orders list (getOrder()/getOrderTimeline(), the one
// tenant-scoped order-detail data path), not a parallel Lookup-specific render. See
// LookupPage below for the orderId hand-off.

// ── Search card (prompt / not-found states, per mockup) ────────────────────────

interface SearchCardProps {
  query: string
  setQuery: (q: string) => void
  onSubmit: () => void
  loading: boolean
  notFound: boolean
  lastQuery: string
  hasResult: boolean
  inputRef: React.RefObject<HTMLInputElement>
}

function SearchCard({ query, setQuery, onSubmit, loading, notFound, lastQuery, hasResult, inputRef }: SearchCardProps) {
  const { t } = useTranslation()
  const idle = !hasResult && !notFound && !loading

  return (
    <div className="card p-5">
      <form
        onSubmit={e => { e.preventDefault(); onSubmit() }}
        className="relative"
      >
        <ScanLine
          size={18}
          className={`absolute start-4 top-1/2 -translate-y-1/2 pointer-events-none ${notFound ? 'text-muted' : 'text-trace-blue'}`}
        />
        <input
          ref={inputRef}
          type="text"
          value={query}
          onChange={e => setQuery(e.target.value)}
          placeholder={t('lookup.scanPrompt')}
          className={`input-scan ps-11 pe-14 w-full ${notFound ? 'border-line focus:border-brand' : ''}`}
          autoFocus
        />
        {/* Trailing slot: ⌘K hint when empty (matches the topbar's shortcut), a clickable
            submit icon once there's something to search — click-to-search must survive the
            restyle, not just Enter-to-submit. */}
        {query ? (
          <button
            type="submit"
            aria-label={t('lookup.search')}
            disabled={loading}
            className="absolute end-3 top-1/2 -translate-y-1/2 text-muted hover:text-trace-blue transition-colors disabled:opacity-50"
          >
            {loading ? <Spinner size={16} /> : <Search size={16} />}
          </button>
        ) : (
          <span className="absolute end-4 top-1/2 -translate-y-1/2 text-caption font-mono text-muted bg-charcoal border border-line rounded-[5px] px-[5px] py-[1px] pointer-events-none">
            ⌘K
          </span>
        )}
      </form>

      {idle && (
        <p className="text-center text-caption text-muted mt-3">
          {t('lookup.tryExamplesPrefix')}{' '}
          <span className="font-mono text-primary">PC-0048291</span>
          {t('lookup.tryExamplesSep')}
          <span className="font-mono text-primary">889213</span>
          {t('lookup.tryExamplesOr')}
          <span className="font-mono text-primary">#1042</span>
        </p>
      )}

      {notFound && (
        <div className="flex flex-col items-center gap-2 pt-6 pb-2 text-center">
          <SearchX size={30} className="text-muted" />
          <p className="text-body font-semibold text-primary">{t('lookup.notFoundTitle', { query: lastQuery })}</p>
          <p className="text-small text-muted">{t('lookup.notFoundHint')}</p>
        </div>
      )}
    </div>
  )
}

// ── Root page ─────────────────────────────────────────────────────────────────

export default function LookupPage() {
  const { t } = useTranslation()
  const [searchParams, setSearchParams] = useSearchParams()
  const [query, setQuery]   = useState(searchParams.get('q') ?? '')
  const [lastQuery, setLastQuery] = useState('')
  const [result, setResult] = useState<LookupResult | null>(null)
  // S3d: a Shopify-native exchange (#…-X1) opened from its original's drawer; cleared with every new result.
  const [exchangeOpen, setExchangeOpen] = useState<string | null>(null)
  useEffect(() => { setExchangeOpen(null) }, [result])
  const [loading, setLoading] = useState(false)
  const [notFound, setNotFound] = useState(false)
  // Raw ref kept here (same pattern as Layout search) — Input wraps in div, no forwardRef
  const inputRef = useRef<HTMLInputElement>(null)
  const { scanHelpers } = useCapabilities()

  const doLookup = useCallback(async (q: string) => {
    const trimmed = q.trim()
    if (!trimmed) return
    setLoading(true)
    setNotFound(false)
    setResult(null)
    setLastQuery(trimmed)
    setSearchParams({ q: trimmed }, { replace: true })
    try {
      const res = await lookup(trimmed)
      setResult(res)
    } catch (err: unknown) {
      if (err instanceof Error && err.message.startsWith('404')) setNotFound(true)
    } finally {
      setLoading(false)
      inputRef.current?.select()
    }
  }, [setSearchParams])

  useEffect(() => {
    const q = searchParams.get('q')
    if (q) doLookup(q)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  return (
    <div className="max-w-2xl mx-auto space-y-4">
      <h1 className="text-h1 text-primary">{t('lookup.title')}</h1>

      <SearchCard
        query={query}
        setQuery={setQuery}
        onSubmit={() => doLookup(query)}
        loading={loading}
        notFound={notFound}
        lastQuery={lastQuery}
        hasResult={!!result}
        inputRef={inputRef}
      />

      {/* Review mode S7: a few pieces worth tracing (demo / review tenant only). */}
      {scanHelpers && !result && !loading && (
        <ScanHelperChips context="lookup" onScan={code => { setQuery(code); doLookup(code) }} />
      )}

      {loading && !result && (
        <div className="flex justify-center py-16">
          <Spinner size={32} />
        </div>
      )}

      {result && !loading && result.type === 'piece' && (
        <PieceView result={result as PieceLookupResult} onRefresh={() => doLookup(query)} />
      )}
      {result && !loading && result.type === 'label_code' && (
        <LabelCodeView result={result as LabelCodeLookupResult} />
      )}
      {result && !loading && result.type === 'place' && (
        <PlaceStickerView result={result as PlaceStickerLookupResult} />
      )}
      {result && !loading && result.type === 'tracking' && (
        <TrackingView result={result as TrackingLookupResult} />
      )}

      {/* Order lookup opens the SAME OrderDrawer the Orders list uses — not a
          Lookup-specific render — see the OrderLookupResult comment in api.ts. */}
      <OrderDrawer
        orderId={result?.type === 'order' ? (exchangeOpen ?? (result as OrderLookupResult).orderId) : null}
        onClose={() => { if (exchangeOpen) setExchangeOpen(null); else setResult(null) }}
        extra={result?.type === 'order' && !exchangeOpen
          ? <ShopifyExchangesNested result={result as OrderLookupResult} onOpen={setExchangeOpen} />
          : exchangeOpen
            ? <button type="button" data-testid="exchange-back" onClick={() => setExchangeOpen(null)}
                className="mt-2 text-small text-trace-blue hover:text-trace-blue-hover">
                {t('lookup.shopifyExchanges.back', { number: (result as OrderLookupResult | null)?.orderNumber ?? '' })}
              </button>
            : undefined}
      />
    </div>
  )
}
