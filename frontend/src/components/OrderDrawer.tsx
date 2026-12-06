import type React from 'react'
import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import type { TFunction } from 'i18next'
import { X, ExternalLink, CheckCircle2, AlertTriangle, Truck, Package, Clock } from 'lucide-react'
import {
  getOrder, getOrderTimeline, holdOrder, releaseOrderHold, cancelOrder, markShippedOutsideTraced,
  getOrderNotes, addOrderNote, ServerMessageError, isBostaCourier,
  OrderDetail, TimelineItem, DerivedTone, OrderNote,
  getUntrackedArrivals, undoUntrackedArrival, type UntrackedArrival,
} from '../api'
import { ShipmentCard } from '../pages/OrderDetail'
import { Button, CARRIER_STATUS_KEYS, OrderPieceBadge, EmptyState, Modal, OrderStatus, ProductThumb, ShippingBadge, Skeleton, cn } from './ui'
import { ShopifyReturnCard } from './ShopifyReturnCard'
import { RepackChangeText } from '../pages/fulfill/RepackBanner'

// ── Relative time — same pattern as Overview.tsx/StockTake.tsx/Transfers.tsx (each
// page owns a small local formatter); reuses the existing generic overview.time.*
// wording rather than adding a 4th duplicate namespace for the same three words. ──
function relativeTime(iso: string, t: TFunction): string {
  const seconds = Math.max(0, (Date.now() - new Date(iso).getTime()) / 1000)
  if (seconds < 60) return t('overview.time.justNow')
  const minutes = Math.floor(seconds / 60)
  if (minutes < 60) return t('overview.time.minutesAgo', { count: minutes })
  const hours = Math.floor(minutes / 60)
  if (hours < 24) return t('overview.time.hoursAgo', { count: hours })
  const days = Math.floor(hours / 24)
  return t('overview.time.daysAgo', { count: days })
}

// ── Current-state card presentation ─────────────────────────────────────────────

/** Derived status keys with nothing left to hold or cancel (delivered — any carrier —, cancelled, returned, lost). */
const TERMINAL_DERIVED_KEYS = new Set([
  'status.delivered', 'status.delivered_with_carrier', 'status.cancelled', 'status.returned', 'status.lost',
])

const STATE_ICON: Record<DerivedTone, typeof CheckCircle2> = {
  SUCCESS: CheckCircle2,
  WARN: AlertTriangle,
  DANGER: AlertTriangle,
  INFO: Truck,
  NEUTRAL: Package,
}

const STATE_ICON_STYLE: Record<DerivedTone, string> = {
  SUCCESS: 'bg-success/[0.14] text-success-text',
  WARN: 'bg-warning/[0.14] text-warning-text',
  DANGER: 'bg-critical/[0.14] text-critical-text',
  INFO: 'bg-info/[0.14] text-info-text',
  NEUTRAL: 'bg-muted/[0.14] text-neutral-text',
}

type DrawerTab = 'overview' | 'items' | 'shipment' | 'notes'

export default function OrderDrawer({
  orderId,
  onClose,
  extra,
}: {
  orderId: string | null
  onClose: () => void
  /** S3d: optional block under the header (Lookup lists an original's Shopify-native exchanges here). */
  extra?: React.ReactNode
}) {
  const { t, i18n } = useTranslation()
  const [order, setOrder] = useState<OrderDetail | null>(null)
  const [loading, setLoading] = useState(false)
  const [tab, setTab] = useState<DrawerTab>('overview')
  const open = orderId != null

  // Hold/Unhold — folded in from OrderDetail.tsx (now-unrouted), same handler/endpoint
  // (holdOrder()/releaseOrderHold() -> POST /fulfill/{orderId}/hold|release-hold).
  const [holdOpen,   setHoldOpen]   = useState(false)
  const [holdReason, setHoldReason] = useState('')
  const [holdBusy,   setHoldBusy]   = useState(false)
  const [holdErr,    setHoldErr]    = useState('')

  // Cancel — same confirm-dialog shape as Hold, but no input: a plain destructive
  // confirmation (mirrors UsersTab's deactivate-user dialog). Calls the existing
  // api.ts cancelOrder() (FR-9.12/9.13, POST /fulfill/{orderId}/cancel).
  const [cancelOpen, setCancelOpen] = useState(false)
  const [cancelBusy, setCancelBusy] = useState(false)
  const [cancelErr,  setCancelErr]  = useState('')

  // 2026-11-07 — "Shipped outside Traced" (ShippedOutsideTraced): a plain confirmation, then reload.
  const [soOpen, setSoOpen] = useState(false)
  const [soBusy, setSoBusy] = useState(false)
  const [soErr,  setSoErr]  = useState('')

  const handleShippedOutside = async () => {
    if (!orderId) return
    setSoBusy(true); setSoErr('')
    try {
      await markShippedOutsideTraced(orderId)
      setSoOpen(false); reload()
    } catch (err: unknown) {
      const msg = err instanceof Error ? err.message : ''
      setSoErr(msg.startsWith('409') ? t('orders.shippedOutside.conflict') : t('orders.shippedOutside.error'))
    } finally { setSoBusy(false) }
  }

  // Bug 2 (2026-11-16): untracked units marked Arrived in Scan returns — "Undo arrival" for one marked by mistake
  // after its session closed. Owner / manager only (a worker's 403 hides the block).
  const [arrivals, setArrivals] = useState<UntrackedArrival[]>([])
  const [undoTarget, setUndoTarget] = useState<UntrackedArrival | null>(null)
  const [undoBusy, setUndoBusy] = useState(false)
  const [undoErr, setUndoErr] = useState('')
  const loadArrivals = (id: string) => {
    getUntrackedArrivals(id).then(a => setArrivals(Array.isArray(a) ? a : [])).catch(() => setArrivals([]))
  }
  useEffect(() => {
    setArrivals([])
    if (orderId) loadArrivals(orderId)
  }, [orderId])
  const handleUndoArrival = async () => {
    if (!orderId || !undoTarget) return
    setUndoBusy(true); setUndoErr('')
    try {
      await undoUntrackedArrival(orderId, undoTarget.intakeId)
      setUndoTarget(null); loadArrivals(orderId); reload()
    } catch (err: unknown) {
      const msg = err instanceof Error ? err.message : ''
      setUndoErr(msg.startsWith('409') ? t('orders.drawer.undoArrival.conflict') : t('common.error'))
    } finally { setUndoBusy(false) }
  }

  const reload = () => {
    if (!orderId) return
    getOrder(orderId).then(setOrder).catch(() => {})
  }

  const handleHold = async () => {
    if (!orderId || !holdReason.trim()) return
    setHoldBusy(true); setHoldErr('')
    try {
      await holdOrder(orderId, holdReason.trim())
      setHoldOpen(false); setHoldReason(''); reload()
    } catch { setHoldErr(t('common.error')) }
    finally { setHoldBusy(false) }
  }

  const handleUnhold = async () => {
    if (!orderId) return
    try { await releaseOrderHold(orderId); reload() }
    catch { /* noop — reload regardless */ }
  }

  // 2026-11-09: whose courier this order is with — Bosta wording only for a Bosta order (or an older payload
  // without the courier block); any other courier is named, or "the courier".
  const bosta = order ? isBostaCourier(order) : true
  const carrierName = order?.courier?.name || order?.shippingBadge?.carrier || null
  const courierGatedReason = bosta
    ? t('orderDetail.courierGatedReason')
    : t('orderDetail.courierGatedReasonOther', { carrier: carrierName || t('status.the_courier') })

  const handleCancel = async () => {
    if (!orderId) return
    setCancelBusy(true); setCancelErr('')
    try {
      await cancelOrder(orderId)
      setCancelOpen(false); reload()
    } catch (err: unknown) {
      // request() throws `${status}: ${statusText}` (no body — see ApiExceptionHandler's
      // bare-ResponseStatusException handler, which returns no body on purpose) — the
      // gate's 409 is detected by status code, same pattern as UsersTab's `msg.includes('403')`.
      // Its text is the same server copy shown for the gated disabled state (courierGatedReason),
      // not a re-derivation — the drawer already prevents this by disabling the button while
      // physicallyWithCourier is true; this only covers a race (another actor/webhook flips
      // it between render and click).
      // C2: a refusal with its own server copy (a Lookup exchange's order — use Cancel exchange) is shown as sent.
      if (err instanceof ServerMessageError && err.code) { setCancelErr(err.messageFor(i18n.language)); return }
      const msg = err instanceof Error ? err.message : ''
      setCancelErr(msg.startsWith('409') ? courierGatedReason : t('orderDetail.cancelError'))
    } finally {
      setCancelBusy(false)
    }
  }

  // Separate state from `order` — this fetch runs independently (own loading/error),
  // so a timeline failure never blanks or hangs the rest of the drawer, and the order
  // header/items render as soon as getOrder() resolves without waiting on this.
  const [timeline, setTimeline]               = useState<TimelineItem[] | null>(null)
  const [timelineLoading, setTimelineLoading] = useState(false)
  const [timelineError, setTimelineError]     = useState(false)

  // Notes tab — same independent-fetch shape as the timeline above (own loading/error,
  // never gates the rest of the drawer).
  const [notes, setNotes]               = useState<OrderNote[] | null>(null)
  const [notesLoading, setNotesLoading] = useState(false)
  const [notesError, setNotesError]     = useState(false)
  const [noteDraft, setNoteDraft]       = useState('')
  const [noteSubmitting, setNoteSubmitting] = useState(false)

  useEffect(() => {
    // Also resets the hold dialog on close (orderId -> null) and on switching orders —
    // otherwise Escape (which always closes the whole drawer, since Modal has no Escape
    // handling of its own) can leave holdOpen=true stranded behind a closed drawer,
    // reappearing as a floating dialog the next time it's reopened.
    setHoldOpen(false); setHoldReason(''); setHoldErr('')
    setCancelOpen(false); setCancelErr('')
    if (!orderId) return
    setLoading(true)
    setOrder(null)
    setTab('overview')
    getOrder(orderId)
      .then(setOrder)
      .catch(() => {})
      .finally(() => setLoading(false))
  }, [orderId])

  useEffect(() => {
    if (!orderId) return
    setTimelineLoading(true)
    setTimeline(null)
    setTimelineError(false)
    getOrderTimeline(orderId)
      .then(setTimeline)
      .catch(() => setTimelineError(true))
      .finally(() => setTimelineLoading(false))
  }, [orderId])

  useEffect(() => {
    setNoteDraft('')
    if (!orderId) return
    setNotesLoading(true)
    setNotes(null)
    setNotesError(false)
    getOrderNotes(orderId)
      .then(setNotes)
      .catch(() => setNotesError(true))
      .finally(() => setNotesLoading(false))
  }, [orderId])

  const handleAddNote = async () => {
    if (!orderId || !noteDraft.trim()) return
    setNoteSubmitting(true)
    try {
      const created = await addOrderNote(orderId, noteDraft.trim())
      setNotes(prev => [created, ...(prev ?? [])])
      setNoteDraft('')
    } catch { /* keep the draft so the user can retry */ }
    finally { setNoteSubmitting(false) }
  }

  useEffect(() => {
    if (!open) return
    function onKey(e: KeyboardEvent) {
      if (e.key === 'Escape') onClose()
    }
    document.addEventListener('keydown', onKey)
    return () => document.removeEventListener('keydown', onKey)
  }, [open, onClose])

  // The server lists shipments forward first, newest first within each leg — so this is the NEWEST forward leg.
  const forward = order?.shipments.find(s => s.shipmentLeg === 'forward') ?? null
  // Hold and Cancel both hide on the same terminal statuses — there is nothing left to
  // hold or cancel once an order is delivered/cancelled/returned/lost. Read from the DERIVED status
  // (OrderStatusDeriver), never the stored order.status: that one stays 'new' / 'awaiting_pickup' after the
  // courier delivered or returned it (2026-12-06, ClickUp 123ru7v3w2k).
  const isTerminal = order ? TERMINAL_DERIVED_KEYS.has(order.derivedStatus.primaryKey) : false
  const stateIcoTone = order?.derivedStatus.tone ?? 'NEUTRAL'
  const StateIcon = STATE_ICON[stateIcoTone]
  const stateSub = order
    ? (order.derivedStatus.primaryKey === 'status.delivery_failed' && forward?.lastFailureReason)
      || (order.derivedStatus.historicalNote && t(order.derivedStatus.historicalNote.key, { count: order.derivedStatus.historicalNote.count }))
      || null
    : null

  return (
    <>
      <div
        className={cn(
          'fixed inset-0 bg-black/45 z-overlay transition-opacity duration-200',
          open ? 'opacity-100 pointer-events-auto' : 'opacity-0 pointer-events-none'
        )}
        onClick={onClose}
      />
      <aside
        aria-hidden={!open}
        className={cn(
          'fixed top-0 end-0 h-screen w-[440px] max-w-[92vw] bg-surface border-s border-line z-modal',
          'flex flex-col shadow-e4 transition-transform duration-200',
          open ? 'translate-x-0' : 'ltr:translate-x-full rtl:-translate-x-full'
        )}
      >
        {!order || loading ? (
          <div className="p-5 space-y-4">
            <Skeleton className="h-8 w-40 rounded-lg" />
            <Skeleton className="h-24 rounded-2xl" />
            <Skeleton className="h-40 rounded-2xl" />
          </div>
        ) : (
          <>
            {/* Header */}
            <div className="p-5 pb-0 relative">
              <button
                onClick={onClose}
                aria-label={t('orders.drawer.close')}
                className="absolute top-4 end-4 w-8 h-8 rounded-lg flex items-center justify-center text-muted hover:text-primary hover:bg-elevated transition-colors"
              >
                <X size={18} strokeWidth={2} />
              </button>
              <div className="flex items-center gap-3 pe-10">
                <h2 className="text-h3 text-primary font-mono">{order.number}</h2>
                <OrderStatus derived={order.derivedStatus} carrier={carrierName} />
              </div>
              {extra}
              <div className="mt-3">
                <p className="text-body font-semibold text-primary">{order.customerName ?? t('common.na')}</p>
                {order.customerPhone && <p className="text-small text-muted">{order.customerPhone}</p>}
              </div>
              <div className="flex items-center justify-between mt-4">
                <span className="text-h3 text-primary">
                  {order.codAmount != null ? `${order.codAmount.toLocaleString()} EGP` : t('common.na')}
                </span>
                {order.shopifyOrderUrl && (
                  <a
                    href={order.shopifyOrderUrl}
                    target="_blank"
                    rel="noreferrer"
                    className="btn rounded-lg bg-elevated border border-line text-primary hover:bg-charcoal px-3 py-1.5 text-small gap-1.5 inline-flex items-center"
                  >
                    {t('orders.drawer.viewInShopify')}
                    <ExternalLink size={13} strokeWidth={2} />
                  </a>
                )}
              </div>
              <div className="mt-4">
                <div className="flex gap-6 border-b border-line">
                  {([
                    ['overview', t('orders.drawer.tabs.overview')],
                    ['items', t('orders.drawer.tabs.items', { count: order.items.length })],
                    ['shipment', t('orders.drawer.tabs.shipment')],
                    ['notes', t('orders.drawer.tabs.notes')],
                  ] as [DrawerTab, string][]).map(([key, label]) => (
                    <button
                      key={key}
                      type="button"
                      onClick={() => setTab(key)}
                      className={cn(
                        'pb-3 text-body transition-colors border-b-2 -mb-px',
                        tab === key ? 'text-primary border-trace-blue' : 'text-muted border-transparent hover:text-primary'
                      )}
                    >
                      {label}
                    </button>
                  ))}
                </div>
              </div>
            </div>

            {/* Body */}
            <div className="flex-1 overflow-y-auto p-5">
              {tab === 'overview' && (
                <div className="space-y-6">
                  <div>
                    <p className="text-caption font-bold text-muted uppercase tracking-wider mb-3">
                      {t('orders.drawer.currentState')}
                    </p>
                    <div className="flex items-center gap-3.5 bg-elevated border border-line rounded-2xl p-4">
                      <span className={cn('w-10 h-10 rounded-xl flex items-center justify-center flex-shrink-0', STATE_ICON_STYLE[stateIcoTone])}>
                        <StateIcon size={20} strokeWidth={1.9} />
                      </span>
                      <div>
                        <p className="text-body font-semibold text-primary">
                          {CARRIER_STATUS_KEYS.has(order.derivedStatus.primaryKey)
                            ? t(order.derivedStatus.primaryKey, { carrier: carrierName || t('status.the_courier') })
                            : t(order.derivedStatus.primaryKey, { defaultValue: order.derivedStatus.primaryKey.replace(/^status\./, '').replace(/_/g, ' ') })}
                        </p>
                        {stateSub && <p className="text-small text-muted">{stateSub}</p>}
                      </div>
                    </div>
                    <div className="flex items-start gap-2.5 mt-3.5">
                      <a
                        href={order.customerPhone ? `tel:${order.customerPhone}` : undefined}
                        className={cn(
                          'flex-1 btn justify-center rounded-xl border border-line bg-transparent text-primary hover:bg-elevated px-4 py-2 text-body',
                          !order.customerPhone && 'opacity-40 pointer-events-none'
                        )}
                      >
                        {t('orders.drawer.contactCustomer')}
                      </a>
                      <div className="flex-1 flex flex-col gap-1">
                        <Button
                          variant="primary"
                          className="w-full justify-center"
                          disabled={!forward}
                          onClick={() => setTab('shipment')}
                        >
                          {t('orders.drawer.viewShipment')}
                        </Button>
                        {/* Disabled only because no forward (Bosta) shipment exists yet —
                            say so rather than leave a dead button unexplained. */}
                        {!forward && (
                          <p className="text-caption text-muted text-center" data-testid="drawer-no-waybill">
                            {bosta ? t('orders.drawer.noWaybillYet') : t('orders.drawer.noWaybillYetOther')}
                          </p>
                        )}
                      </div>
                    </div>
                    {/* Hold/Unhold — folded into the action row from OrderDetail.tsx
                        (now-unrouted); same handler/endpoint, same terminal-status gate.
                        Cancel sits alongside it. Both disable together — reading
                        order.physicallyWithCourier as-is, never re-derived here — when the
                        order has physically been handed to the courier; the server still
                        enforces this with a 409 regardless. Unhold is never gated: releasing
                        a hold must stay allowed even when with-courier. */}
                    {order.onHold && (
                      <Button
                        size="sm" variant="secondary" className="w-full justify-center mt-2.5"
                        onClick={handleUnhold}
                      >
                        {t('orderDetail.unholdBtn')}
                      </Button>
                    )}
                    {!isTerminal && (
                      <div className="flex gap-2 mt-2.5">
                        {!order.onHold && (
                          <Button
                            size="sm" variant="secondary" className="flex-1 justify-center"
                            disabled={order.physicallyWithCourier}
                            onClick={() => { setHoldErr(''); setHoldReason(''); setHoldOpen(true) }}
                          >
                            {t('orderDetail.holdBtn')}
                          </Button>
                        )}
                        <Button
                          size="sm" variant="destructive" className="flex-1 justify-center"
                          disabled={order.physicallyWithCourier}
                          onClick={() => { setCancelErr(''); setCancelOpen(true) }}
                        >
                          {t('orderDetail.cancelBtn')}
                        </Button>
                      </div>
                    )}
                    {order.physicallyWithCourier && (
                      <p className="text-caption text-muted mt-2">{courierGatedReason}</p>
                    )}
                  </div>

                  {/* ClickUp 123ru7v2cc2 — packed, still here, and the box no longer matches the order. */}
                  {order.repackNeeded && (
                    <div role="alert" className="rounded-2xl border border-danger/30 bg-danger/[0.08] p-4 space-y-2.5"
                      data-testid="drawer-repack-needed">
                      <p className="text-body font-semibold text-danger flex items-start gap-1.5">
                        <AlertTriangle size={16} strokeWidth={2} className="mt-0.5 flex-shrink-0" />
                        <span>{t('fulfill.repack.drawerTitle')}</span>
                      </p>
                      <p className="text-small text-primary"><RepackChangeText change={order.repackNeeded} /></p>
                      <a href={`/fulfill?tab=packed&order=${order.id}&unpack=1`}
                        className="btn rounded-xl transition-colors px-3 py-1.5 text-small gap-1.5 bg-critical hover:bg-[#B91C1C] text-white inline-flex items-center">
                        {t('fulfill.unpack.button')}
                      </a>
                    </div>
                  )}

                  {/* 2026-11-07 — pieces still held in Traced on an order that shipped without Traced's pack flow. */}
                  {order.shippedOutsideTraced && (
                    <div className="rounded-2xl border border-warning/40 bg-warning/[0.08] p-4 space-y-2.5" data-testid="shipped-outside">
                      <p className="text-body font-semibold text-primary">{t('orders.shippedOutside.title')}</p>
                      <p className="text-small text-secondary">
                        {t('orders.shippedOutside.body', { count: order.shippedOutsideTraced.pieces })}
                      </p>
                      <Button size="sm" variant="secondary" onClick={() => { setSoErr(''); setSoOpen(true) }}>
                        {t('orders.shippedOutside.action')}
                      </Button>
                    </div>
                  )}

                  {/* S2 — returns / exchanges made in Shopify (read-only), one card each; absent when none. */}
                  {order.shopifyReturns && order.shopifyReturns.length > 0 && (
                    <div className="space-y-3" data-testid="shopify-returns">
                      {order.shopifyReturns.map(r => <ShopifyReturnCard key={r.id} ret={r} />)}
                    </div>
                  )}

                  <div>
                    <p className="text-caption font-bold text-muted uppercase tracking-wider mb-3">
                      {t('orderDetail.items')}
                    </p>
                    <ul>
                      {order.items.slice(0, 2).map(item => (
                        <li key={item.id} className="flex items-center gap-3 py-2.5 border-b border-line">
                          <ProductThumb src={item.imageUrl} alt={item.productTitle} size={40} />
                          <div className="min-w-0 flex-1">
                            <p className={`text-small font-semibold truncate ${removed(item) ? 'text-muted line-through' : 'text-primary'}`}>{item.productTitle}</p>
                            {item.sku && <p className="text-caption text-muted font-mono">{item.sku}</p>}
                          </div>
                          <ItemQuantity item={item} />
                        </li>
                      ))}
                    </ul>
                    {order.items.length > 2 && (
                      <button
                        onClick={() => setTab('items')}
                        className="text-small text-trace-blue hover:text-trace-blue-hover pt-3"
                      >
                        {t('orders.drawer.viewAllItems')}
                      </button>
                    )}
                  </div>

                  <div>
                    <p className="text-caption font-bold text-muted uppercase tracking-wider mb-3">
                      {t('orders.drawer.traceTimeline')}
                    </p>
                    {timelineLoading ? (
                      <div className="space-y-2">
                        <Skeleton className="h-12 rounded-xl" />
                        <Skeleton className="h-12 rounded-xl" />
                        <Skeleton className="h-12 rounded-xl" />
                      </div>
                    ) : timelineError ? (
                      <div className="flex items-center gap-3 bg-elevated border border-line rounded-2xl p-4 text-critical">
                        <AlertTriangle size={18} strokeWidth={1.9} className="flex-shrink-0" />
                        <p className="text-small">{t('orders.drawer.timelineError')}</p>
                      </div>
                    ) : !timeline || timeline.length === 0 ? (
                      <div className="flex items-center gap-3 bg-elevated border border-line rounded-2xl p-4 text-muted">
                        <Clock size={18} strokeWidth={1.9} className="flex-shrink-0" />
                        <p className="text-small">{t('orders.drawer.timelineEmpty')}</p>
                      </div>
                    ) : (
                      <DrawerTimeline items={timeline} />
                    )}
                  </div>
                </div>
              )}

              {tab === 'items' && (
                <ul>
                  {order.items.map(item => (
                    <li key={item.id} className="py-2.5 border-b border-line">
                      <div className="flex items-center gap-3">
                        <ProductThumb src={item.imageUrl} alt={item.productTitle} size={40} />
                        <div className="min-w-0 flex-1">
                          <p className={`text-small font-semibold truncate ${removed(item) ? 'text-muted line-through' : 'text-primary'}`}>{item.productTitle}</p>
                          <p className={`text-caption text-muted ${removed(item) ? 'line-through' : ''}`}>{item.variantTitle}</p>
                          {item.sku && <p className="text-caption text-muted font-mono">{item.sku}</p>}
                        </div>
                        <ItemQuantity item={item} />
                      </div>
                      {/* Allocated piece barcode(s) — real allocations already on the DTO;
                          this row was previously the only thing not rendering them.
                          Explicit empty state, not a hidden/blank gap — fulfilled-outside
                          orders correctly hit this, that's expected, not a bug. */}
                      <div className="mt-2 ps-[52px]">
                        {item.allocatedPieces.length === 0 ? (
                          <p className="text-caption text-muted/50">{t('orderDetail.noPieces')}</p>
                        ) : (
                          <div className="flex flex-wrap gap-1.5">
                            {item.allocatedPieces.map(p => (
                              <div
                                key={p.pieceId}
                                className="flex flex-wrap items-center gap-x-1.5 gap-y-0.5 border border-line rounded-md px-2 py-0.5 bg-elevated"
                              >
                                {/* The short code when the piece has one (the full code otherwise); it never wraps —
                                    the badge drops to the next line instead. */}
                                <span className="font-mono text-caption text-muted whitespace-nowrap" title={p.barcode}
                                      data-testid={`drawer-piece-code-${p.pieceId}`}>
                                  {p.shortCode ?? p.barcode}
                                </span>
                                <OrderPieceBadge status={p.status} returnState={p.returnState} />
                              </div>
                            ))}
                          </div>
                        )}
                        {arrivals.filter(a => a.orderItemId === item.id).map(a => (
                          <div key={a.intakeId} className="mt-1.5 flex flex-wrap items-center gap-2 text-caption"
                               data-testid={`drawer-arrival-${a.intakeId}`}>
                            <span className="text-muted">
                              {t(a.condition === 'damaged' ? 'orders.drawer.undoArrival.arrivedDamaged' : 'orders.drawer.undoArrival.arrivedSellable',
                                { unit: a.unitNo })}
                              {' · '}<bdi dir="ltr" className="font-mono">{a.awb}</bdi>
                            </span>
                            {a.undoBlocked === null ? (
                              <button type="button" className="text-trace-blue font-semibold hover:underline"
                                      onClick={() => { setUndoErr(''); setUndoTarget(a) }} data-testid="drawer-undo-arrival">
                                {t('orders.drawer.undoArrival.action')}
                              </button>
                            ) : (
                              <span className="text-muted" data-testid="drawer-undo-arrival-blocked">
                                {t(a.undoBlocked === 'received' ? 'orders.drawer.undoArrival.blockedReceived'
                                  : 'orders.drawer.undoArrival.blockedSessionOpen')}
                              </span>
                            )}
                          </div>
                        ))}
                      </div>
                    </li>
                  ))}
                </ul>
              )}

              {tab === 'shipment' && (
                order.shipments.length === 0
                  ? (order.shippingBadge && order.shippingBadge.state !== 'linked'
                      ? <ShippingBadge badge={order.shippingBadge} />
                      : <EmptyState message={t('common.na')} />)
                  : <div className="space-y-3">
                      <ShippingBadge badge={order.shippingBadge} />
                      {order.shipments.map(s => <ShipmentCard key={s.id} shipment={s} />)}
                    </div>
              )}

              {tab === 'notes' && (
                <div className="space-y-4">
                  <div>
                    <textarea
                      className="input w-full min-h-[84px] resize-none"
                      placeholder={t('orders.drawer.notes.placeholder')}
                      value={noteDraft}
                      onChange={e => setNoteDraft(e.target.value)}
                      maxLength={2000}
                    />
                    <div className="flex justify-end mt-2.5">
                      <Button
                        size="sm"
                        variant="primary"
                        disabled={!noteDraft.trim() || noteSubmitting}
                        onClick={handleAddNote}
                      >
                        {t('orders.drawer.notes.addButton')}
                      </Button>
                    </div>
                  </div>

                  {notesLoading ? (
                    <div className="space-y-2">
                      <Skeleton className="h-16 rounded-xl" />
                      <Skeleton className="h-16 rounded-xl" />
                    </div>
                  ) : notesError ? (
                    <div className="flex items-center gap-3 bg-elevated border border-line rounded-2xl p-4 text-critical">
                      <AlertTriangle size={18} strokeWidth={1.9} className="flex-shrink-0" />
                      <p className="text-small">{t('orders.drawer.notes.error')}</p>
                    </div>
                  ) : !notes || notes.length === 0 ? (
                    <EmptyState message={t('orders.drawer.notesEmpty')} />
                  ) : (
                    <ul className="space-y-3">
                      {notes.map(n => (
                        <li key={n.id} className="bg-elevated border border-line rounded-2xl p-3.5">
                          <div className="flex items-center justify-between gap-3 mb-1.5">
                            <span className="text-small font-semibold text-primary">
                              {n.authorName ?? t('common.na')}
                            </span>
                            <span className="text-caption text-muted flex-shrink-0">
                              {relativeTime(n.createdAt, t)}
                            </span>
                          </div>
                          <p className="text-small text-primary whitespace-pre-wrap">{n.body}</p>
                        </li>
                      ))}
                    </ul>
                  )}
                </div>
              )}
            </div>

            {/* Footer — omitted entirely when the timeline has no events (loading,
                errored, or genuinely empty): there's no real "last updated" fact to
                show yet, and a blank/broken timestamp is worse than no footer. */}
            {timeline && timeline.length > 0 && (
              <div className="px-5 py-3 border-t border-line flex-shrink-0">
                <p className="text-caption text-muted">
                  {t('orders.drawer.lastUpdated', { time: relativeTime(timeline[timeline.length - 1].occurredAt, t) })}
                </p>
              </div>
            )}
          </>
        )}
      </aside>
      {/* Hold dialog — folded in from OrderDetail.tsx (now-unrouted). */}
      {holdOpen && (
        <Modal title={t('orderDetail.holdDialog.title')} onClose={() => setHoldOpen(false)}>
          <div className="space-y-4">
            <div>
              <label className="text-small text-muted block mb-1">
                {t('orderDetail.holdDialog.reasonLabel')}
              </label>
              <input
                autoFocus
                type="text"
                className="input w-full"
                placeholder={t('orderDetail.holdDialog.reasonPlaceholder')}
                value={holdReason}
                onChange={e => setHoldReason(e.target.value)}
                onKeyDown={e => { if (e.key === 'Enter') handleHold() }}
                maxLength={200}
              />
            </div>
            {holdErr && <p className="text-critical text-small">{holdErr}</p>}
            <div className="flex justify-end gap-2">
              <Button variant="secondary" onClick={() => setHoldOpen(false)}>
                {t('orderDetail.holdDialog.cancel')}
              </Button>
              <Button
                variant="destructive"
                loading={holdBusy}
                disabled={!holdReason.trim()}
                onClick={handleHold}
              >
                {t('orderDetail.holdDialog.confirm')}
              </Button>
            </div>
          </div>
        </Modal>
      )}
      {soOpen && order?.shippedOutsideTraced && (
        <Modal title={t('orders.shippedOutside.dialogTitle')} onClose={() => setSoOpen(false)}>
          <div className="space-y-4">
            <p className="text-small text-muted">
              {t(order.shippedOutsideTraced.target === 'delivered' ? 'orders.shippedOutside.dialogBodyDelivered' : 'orders.shippedOutside.dialogBody',
                { count: order.shippedOutsideTraced.pieces })}
            </p>
            {soErr && <p className="text-critical text-small" role="alert">{soErr}</p>}
            <div className="flex justify-end gap-2">
              <Button variant="secondary" onClick={() => setSoOpen(false)}>{t('common.cancel')}</Button>
              <Button variant="primary" loading={soBusy} onClick={handleShippedOutside}>
                {t('orders.shippedOutside.confirm')}
              </Button>
            </div>
          </div>
        </Modal>
      )}
      {/* Cancel confirm dialog — plain destructive confirmation, no input (mirrors
          UsersTab's deactivate-user dialog: dismiss stays "Cancel", the destructive
          action gets its own distinct label so the two never read as the same button). */}
      {cancelOpen && (
        <Modal title={t('orderDetail.cancelDialog.title')} onClose={() => setCancelOpen(false)}>
          <div className="space-y-4">
            <p className="text-small text-muted">{t('orderDetail.cancelDialog.body')}</p>
            {cancelErr && <p className="text-critical text-small">{cancelErr}</p>}
            <div className="flex justify-end gap-2">
              <Button variant="secondary" onClick={() => setCancelOpen(false)}>
                {t('common.cancel')}
              </Button>
              <Button
                variant="destructive"
                loading={cancelBusy}
                onClick={handleCancel}
              >
                {t('orderDetail.cancelDialog.confirm')}
              </Button>
            </div>
          </div>
        </Modal>
      )}
      {undoTarget && (
        <Modal title={t('orders.drawer.undoArrival.title')} onClose={() => setUndoTarget(null)}>
          <div className="space-y-4" data-testid="drawer-undo-arrival-dialog">
            <p className="text-small text-muted">{t('orders.drawer.undoArrival.body', { awb: undoTarget.awb })}</p>
            {undoErr && <p className="text-critical text-small" role="alert">{undoErr}</p>}
            <div className="flex justify-end gap-2">
              <Button variant="secondary" onClick={() => setUndoTarget(null)}>{t('common.cancel')}</Button>
              <Button loading={undoBusy} onClick={handleUndoArrival}>{t('orders.drawer.undoArrival.confirm')}</Button>
            </div>
          </div>
        </Modal>
      )}
    </>
  )
}

// ── Timeline rail — same border-s/-start-1.5 logical-property pattern as
// OrderDetail.tsx's DeliveryTimeline, so it mirrors correctly in RTL. Pure
// consumption: eventKey/kind/actorName/detail render straight from the backend
// payload — nothing here recomputes which row is "current"; that's the backend's
// kind field, already final by the time it reaches this component. ────────────────
function DrawerTimeline({ items }: { items: TimelineItem[] }) {
  const { t } = useTranslation()
  return (
    <ol className="relative border-s border-line ms-2 space-y-4">
      {items.map((item, i) => {
        const label = item.eventKey === 'picked_up'
          ? t('orders.timeline.picked_up', { name: item.actorName ?? t('orders.timeline.system') })
          : t(`orders.timeline.${item.eventKey}`)
        return (
          <li key={i} className="ps-4">
            <span
              className={cn(
                'absolute -start-1.5 mt-0.5 h-3 w-3 rounded-full border-2 border-base',
                item.kind === 'fail' ? 'bg-critical' : item.kind === 'now' ? 'bg-trace-blue' : 'bg-line'
              )}
            />
            <p className="text-caption text-muted">{new Date(item.occurredAt).toLocaleString()}</p>
            <p className={cn('text-small font-medium', item.kind === 'fail' ? 'text-danger' : 'text-primary')}>
              {label}
            </p>
            {item.detail && (
              // a waybill change's detail is "old → new" (numbers) — keep its order in RTL too
              <p className="text-caption text-muted" dir={item.eventKey.startsWith('waybill_change') ? 'ltr' : undefined}>{item.detail}</p>
            )}
            {item.reasonKey && (
              <p className="text-caption text-muted" data-testid="timeline-reason">{t(`orders.timeline.reason.${item.reasonKey}`)}</p>
            )}
            {/* G3: where a generic (non-Bosta courier) leg's step came from — Bosta rows carry no source. */}
            {item.source && (
              <p className="text-caption text-muted" data-testid="timeline-source">{t(`orders.timeline.source.${item.source}`)}</p>
            )}
          </li>
        )
      })}
    </ol>
  )
}

/** Shopify order edits: a quantity-0 line was removed in Shopify — unless it was added after the order left Traced
 *  (or is a Shopify exchange line, S2). */
function removed(item: { quantity: number; addedAfterShipping?: boolean; exchangeFor?: string }) {
  return item.quantity === 0 && !item.addedAfterShipping && !item.exchangeFor
}

/** A line's quantity — or, for a quantity-0 line, why it is 0. S2: a Shopify exchange line says whose exchange it is. */
function ItemQuantity({ item }: { item: { quantity: number; addedAfterShipping?: boolean; exchangeFor?: string } }) {
  const { t } = useTranslation()
  if (item.exchangeFor) {
    return (
      <span className="text-caption font-semibold text-info-text flex-shrink-0 text-end" data-testid="item-exchange-for">
        {item.quantity > 0 && <span className="text-small text-muted font-normal me-1.5">×{item.quantity}</span>}
        {t('orders.drawer.exchangeItemFor', { name: item.exchangeFor })}
      </span>
    )
  }
  if (item.quantity === 0 && item.addedAfterShipping) {
    return (
      <span className="text-caption font-semibold text-warning-text flex-shrink-0" data-testid="item-added-after-shipping">
        {t('orders.drawer.addedAfterShipping')}
      </span>
    )
  }
  if (item.quantity === 0) {
    return (
      <span className="text-caption font-semibold text-warning-text flex-shrink-0" data-testid="item-removed-in-shopify">
        {t('orders.drawer.removedInShopify')}
      </span>
    )
  }
  return <span className="text-small text-muted flex-shrink-0">×{item.quantity}</span>
}
