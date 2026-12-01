import { useEffect, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import { AlertTriangle, PackageOpen, Truck } from 'lucide-react'
import { getPackedOrders, getRoleFromToken, PackedOrderRow } from '../../api'
import { RepackChangeText } from './RepackBanner'
import { Alert, Button, Skeleton, cn } from '../../components/ui'
import { UnpackOrderDialog } from './UnpackOrderDialog'
import type { SectionResult } from './FulfillSearchBox'

// Unpack-order S2 — "Packed, not picked up" on Pick & Pack, both packing modes (a section on the waybill page,
// the "Packed" tab on the queue page). Which orders are on it is the server's rule (PackedOrderService
// .IN_WAREHOUSE_SQL), never derived here; so is the COD flag.
// S4: owner / manager get "Unpack" on each row (workers see the list, no button — repacking is the normal flow);
// ?order=<id> marks a row (and scrolls to it), ?unpack=1 with it opens that row's dialog (the edit-conflict alert).
// ClickUp 123ru7v3m7g: a row the server marks with a reason (cancelled / waybill deleted) gets a red badge, its pickup
// link is hidden and Unpack is the primary action — the parcel must not go to the courier.
// ClickUp 123ru7v2cc2 (S3): reason 'repack' — a red "Repack needed" badge and the change line ("Box has: … · Order now:
// …") replace the old yellow "Edited" chip, which is gone everywhere (a box that still matches needs no action); Unpack is primary and workers get it too (the
// server lets a worker unpack only such an order). ?filter=repack (the Pick & Pack banner) shows those rows only.

const when = (iso: string, lang: string) =>
  new Date(iso).toLocaleString(lang, { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })

const STATUS_TONE: Record<PackedOrderRow['status'], string> = {
  packed:              'bg-trace-blue/[0.12] text-trace-blue',
  awaiting_pickup:     'bg-success/[0.12] text-success-text',
  self_pickup_pending: 'bg-warning/[0.14] text-warning-text',
  cancelled:           'bg-danger/[0.12] text-danger',
}

export function PackedOrdersList({ refreshKey, focusOrderId: focusFromUrl, onUnpacked, query = '', onResult, highlightOrderId }: {
  refreshKey: number
  focusOrderId?: string | null
  /** S5: the Fulfill search (server-side); '' = the whole list. */
  query?: string
  onResult?: (r: SectionResult) => void
  /** S5: the one order the search matched — marked like a deep-linked row. */
  highlightOrderId?: string | null
  /** Called after an unpack, so the page reloads its own lists (queue, batches, printed-not-packed). */
  onUnpacked?: () => void
}) {
  const { t, i18n } = useTranslation()
  const [rows, setRows] = useState<PackedOrderRow[] | null>(null)
  const [reload, setReload] = useState(0)
  const [unpacking, setUnpacking] = useState<PackedOrderRow | null>(null)
  const [done, setDone] = useState<string | null>(null)
  const canUnpack = ['owner', 'manager'].includes(getRoleFromToken() ?? '')
  const [searchParams, setSearchParams] = useSearchParams()
  const repackOnly = searchParams.get('filter') === 'repack'
  const sectionRef = useRef<HTMLElement | null>(null)
  const autoOpen = useRef(searchParams.get('unpack') === '1')
  const focusRef = useRef<HTMLLIElement | null>(null)
  const focusOrderId = focusFromUrl ?? highlightOrderId ?? null
  const onResultRef = useRef(onResult)
  onResultRef.current = onResult

  useEffect(() => {
    let cancelled = false
    getPackedOrders(query || undefined)
      .then(r => {
        if (cancelled) return
        const list = Array.isArray(r) ? r : []
        setRows(list)
        onResultRef.current?.({ q: query, count: list.length, orderIds: list.map(x => x.orderId) })
      })
      .catch(() => { if (!cancelled) { setRows([]); onResultRef.current?.({ q: query, count: 0, orderIds: [] }) } })
    return () => { cancelled = true }
  }, [refreshKey, reload, query])

  // The deep link: scroll to the marked row once it's there, and open its dialog when asked (once).
  // The banner's "Review & repack": bring the (filtered) list into view.
  useEffect(() => {
    if (repackOnly && rows) sectionRef.current?.scrollIntoView?.({ block: 'start' })
  }, [repackOnly, rows])

  useEffect(() => {
    if (!rows || !focusOrderId) return
    focusRef.current?.scrollIntoView?.({ block: 'center' })
    const row = rows.find(r => r.orderId === focusOrderId)
    if (autoOpen.current && (canUnpack || row?.reason === 'repack')) {
      autoOpen.current = false
      if (row) setUnpacking(row)
    }
  }, [rows, focusOrderId, canUnpack])

  function statusLabel(r: PackedOrderRow) {
    switch (r.status) {
      case 'awaiting_pickup':     return t('fulfill.packed.statusAwaiting')
      case 'self_pickup_pending': return t('fulfill.packed.statusSelfPickup')
      default:                    return t('fulfill.packed.statusPacked')
    }
  }

  const money = (n: number | null) => (n ?? 0).toLocaleString(i18n.language)

  // S5: while searching, nothing matching here → the section steps aside (the page says what didn't match).
  if (query && rows && rows.length === 0 && !done && !unpacking) return null

  const shown = rows && repackOnly ? rows.filter(r => r.reason === 'repack') : rows
  const reasonLabel = (r: PackedOrderRow) => r.reason === 'cancelled' ? t('fulfill.packed.reasonCancelled')
    : r.reason === 'repack' ? t('fulfill.packed.reasonRepack') : t('fulfill.packed.reasonWaybillDeleted')
  const reasonHint = (r: PackedOrderRow) => r.reason === 'cancelled' ? t('fulfill.packed.cancelledHint')
    : r.reason === 'repack' ? t('fulfill.packed.repackHint') : t('fulfill.packed.deletedHint')

  return (
    <section ref={sectionRef} className="card p-5 space-y-3" data-testid="packed-orders">
      <div className="flex items-center justify-between gap-3">
        <h2 className="text-h3 text-primary">{t('fulfill.packed.title')}</h2>
        {rows && rows.length > 0 && (
          <span className="text-small text-muted">{t('fulfill.packed.count', { count: rows.length })}</span>
        )}
      </div>
      {repackOnly && (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-danger/[0.06] px-3 py-2"
          data-testid="packed-filter-repack">
          <span className="text-small font-semibold text-danger">{t('fulfill.repack.filterOn')}</span>
          <button type="button" className="text-small font-semibold text-trace-blue hover:underline"
            onClick={() => setSearchParams(prev => { const next = new URLSearchParams(prev); next.delete('filter'); return next })}>
            {t('fulfill.repack.showAll')}
          </button>
        </div>
      )}
      {done && <Alert tone="success" title={done} dismissible onDismiss={() => setDone(null)} />}
      {shown === null ? (
        <Skeleton className="h-24 rounded-xl" />
      ) : shown.length === 0 ? (
        <p className="text-small text-muted py-6 text-center" data-testid="packed-empty">
          {repackOnly ? t('fulfill.repack.filterEmpty') : t('fulfill.packed.empty')}
        </p>
      ) : (
        <ul className="divide-y divide-line">
          {shown.map(r => (
            <li key={r.orderId} data-testid="packed-row" data-order-id={r.orderId}
              ref={focusOrderId === r.orderId ? focusRef : undefined}
              className={cn('py-3 flex flex-col gap-2 sm:flex-row sm:items-start sm:gap-3',
                focusOrderId === r.orderId && 'bg-trace-blue/[0.06] rounded-lg px-2 -mx-2')}>
              <div className="min-w-0 flex-1 space-y-1">
                <p className="text-body text-primary">
                  <bdi className="font-mono font-semibold">{r.orderNumber ?? '—'}</bdi>
                  {r.customerName && <span> · {r.customerName}</span>}
                </p>
                <p className="text-small text-muted flex flex-wrap items-center gap-x-2 gap-y-0.5">
                  {r.trackingNumber && (
                    <span className="inline-flex items-center gap-1">
                      <Truck size={13} strokeWidth={2} />
                      <bdi className="font-mono">{r.trackingNumber}</bdi>
                      {r.courier === 'generic' && r.carrierName && <span>· {r.carrierName}</span>}
                    </span>
                  )}
                  <span>{t('fulfill.packed.pieces', { count: r.pieces })}</span>
                  {r.packedAt && (
                    <span>
                      {r.packedByName
                        ? t('fulfill.packed.packedBy', { name: r.packedByName, time: when(r.packedAt, i18n.language) })
                        : t('fulfill.packed.packedAt', { time: when(r.packedAt, i18n.language) })}
                    </span>
                  )}
                </p>
                <div className="flex flex-wrap items-center gap-1.5">
                  {r.reason && (
                    <span className="text-caption font-semibold rounded-full px-2.5 py-0.5 bg-danger/[0.12] text-danger"
                      data-testid={`packed-reason-${r.reason}`}>
                      {reasonLabel(r)}
                    </span>
                  )}
                  {r.status !== 'cancelled' && (
                    <span className={cn('text-caption font-semibold rounded-full px-2.5 py-0.5', STATUS_TONE[r.status])}
                      data-testid={`packed-status-${r.status}`}>
                      {statusLabel(r)}
                    </span>
                  )}
                  {r.selfPickup && r.status !== 'self_pickup_pending' && (
                    <span className="text-caption font-semibold rounded-full px-2.5 py-0.5 bg-elevated text-muted">
                      {t('fulfill.packed.selfPickup')}
                    </span>
                  )}
                  {r.pickupSessionId && !r.reason && (
                    <Link to={`/pickups?session=${r.pickupSessionId}`} data-testid="packed-in-pickup"
                      className="text-caption font-semibold rounded-full px-2.5 py-0.5 bg-trace-blue/[0.10] text-trace-blue hover:underline">
                      {r.pickupTimeSlot
                        ? t('fulfill.packed.inPickupSlot', { date: r.pickupDate ?? '', slot: r.pickupTimeSlot })
                        : t('fulfill.packed.inPickup', { date: r.pickupDate ?? '' })}
                    </Link>
                  )}
                </div>
                {r.reason && (
                  <p className="text-small text-danger flex items-start gap-1.5" data-testid="packed-reason-hint">
                    <AlertTriangle size={14} strokeWidth={2} className="mt-0.5 flex-shrink-0" />
                    <span>{reasonHint(r)}</span>
                  </p>
                )}
                {r.reason === 'repack' && r.repackChange && (
                  <p className="text-small font-semibold text-danger" data-testid="packed-repack-change">
                    <RepackChangeText change={r.repackChange} />
                  </p>
                )}
                {r.codMismatch && !r.reason && (
                  <p className="text-small text-warning-text flex items-start gap-1.5" data-testid="packed-cod">
                    <AlertTriangle size={14} strokeWidth={2} className="mt-0.5 flex-shrink-0" />
                    <span>{t('fulfill.packed.cod', { bosta: money(r.bostaCod), order: money(r.orderCod) })}</span>
                  </p>
                )}
              </div>
              {(canUnpack || r.reason === 'repack') && (
                <div className="flex-shrink-0">
                  <Button size="sm" variant={r.reason ? 'primary' : 'secondary'} iconStart={PackageOpen}
                    onClick={() => setUnpacking(r)}>
                    {t('fulfill.unpack.button')}
                  </Button>
                </div>
              )}
            </li>
          ))}
        </ul>
      )}
      {unpacking && (
        <UnpackOrderDialog
          row={unpacking}
          onClose={() => setUnpacking(null)}
          onUnpacked={res => {
            setUnpacking(null)
            const n = res.orderNumber ?? unpacking.orderNumber ?? ''
            setDone(res.status === 'cancelled' ? t('fulfill.unpack.cancelledDone', { number: n }) : t('fulfill.unpack.done', { number: n }))
            setReload(k => k + 1)
            onUnpacked?.()
          }}
        />
      )}
    </section>
  )
}
