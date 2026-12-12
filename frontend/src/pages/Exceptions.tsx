import { withReturnSource } from '../receivingReturn'
import { useEffect, useRef, useState, useCallback } from 'react'
import { useTranslation } from 'react-i18next'
import { Link, useNavigate, useSearchParams } from 'react-router-dom'
import { articleForAlert } from '../help/helpRegistry'
import { goTargetFor } from '../alertTargets'
import { request, releaseOrderHold, cancelOrder as apiCancelOrder } from '../api'
import {
  Badge, Button, Card, cn, EmptyState, Modal, Select, type SelectOption,
  severityToneClasses, SeverityBadge, Skeleton, useToast,
} from '../components/ui'

interface ExceptionItem {
  type: string
  severity: 'CRITICAL' | 'HIGH' | 'MEDIUM' | 'LOW'
  subject_key: string
  subject_type: string
  piece_id?: string
  barcode?: string
  order_id?: string
  order_number?: string
  shipment_id?: string
  tracking_number?: string
  unlinked_id?: number
  ndr_code?: number
  ndr_description?: string
  // return_to_receive (Step 5): Bosta's parcel description + who marked it received, in which session
  bosta_description?: string | null
  marked_by_name?: string | null
  intake_session_id?: string | null
  number_of_attempts?: number
  hold_reason?: string
  shipment_state?: string
  ageSeconds: number
  descriptionEn: string
  descriptionAr: string
  suggestedAction: string
  actionUrl: string
  /** S1b: a Return To Receive alert — Receiving links its line to this return. */
  returnSource?: string
  /** A unit's Return To Receive: a label scanned in a closed session may be this unit — opens that session's row. */
  labelUrl?: string
  releaseUrl?: string
  cancelUrl?: string
  /** shopify_edit_conflict on an order packed and still in the warehouse: Pick & Pack's unpack (unpack-order S4). */
  unpackUrl?: string
  diffJson?: string
  /** Condition-only alerts: what clears it (exc.clearsWhen.<code>) — no Resolve for these. */
  clearsWhen?: string
}

interface SeverityCounts { critical: number; high: number; medium: number; low: number }
interface ExceptionPage { total: number; page: number; size: number; items: ExceptionItem[]; counts: SeverityCounts }

const SEVERITY_TILES: { key: keyof SeverityCounts; severity: string; en: string; ar: string }[] = [
  { key: 'critical', severity: 'CRITICAL', en: 'Critical', ar: 'حرج' },
  { key: 'high',     severity: 'HIGH',     en: 'High',     ar: 'مرتفع' },
  { key: 'medium',   severity: 'MEDIUM',   en: 'Medium',   ar: 'متوسط' },
  { key: 'low',      severity: 'LOW',      en: 'Low',      ar: 'منخفض' },
]

const TYPE_LABELS: Record<string, { en: string; ar: string }> = {
  lost:               { en: 'Lost',             ar: 'مفقود' },
  never_received:     { en: 'Never Received',   ar: 'لم يُستلم' },
  unmatched_delivery: { en: 'Unmatched',        ar: 'غير مرتبط' },
  bosta_discovery_failed: { en: 'Bosta Fetch Failed', ar: 'تعذّر الجلب من بوسطة' },
  bosta_key_rejected: { en: 'Bosta Key Refused', ar: 'بوسطة ترفض المفتاح' },
  fulfillment_link_problem: { en: 'Bosta Link Needed', ar: 'ربط بوسطة مطلوب' },
  blocked_customer:   { en: 'On Hold',          ar: 'معلَّق' },
  stuck_shipment:     { en: 'Stuck',            ar: 'متوقف' },
  unexpected_return:  { en: 'Unexp. Return',    ar: 'إرجاع غير متوقع' },
  delivery_limbo:     { en: 'Limbo',            ar: 'في الانتظار' },
  ndr_failed:         { en: 'NDR Failed',       ar: 'فشل التوصيل' },
  guided_unpack:      { en: 'Unpack Required',  ar: 'فك التعبئة' },
  // B1 — grouped with shopify_cancel_vs_inflight conceptually (all three are "cancel vs.
  // still-in-flight" signals) even though that type isn't itself in this map yet.
  cancelled_live_shipment: { en: 'Cancelled · Live Shipment', ar: 'ملغي · شحنة نشطة' },
  cancelled_but_delivered: { en: 'Cancelled · Delivered',     ar: 'ملغي · تم التوصيل' },
  waybill_deleted_in_bosta: { en: 'Waybill Deleted in Bosta',  ar: 'بوليصة محذوفة في بوسطة' },
  return_leg_unscanned:    { en: 'Return Not Scanned',        ar: 'مرتجع لم يُمسح' },
  return_to_receive:       { en: 'Return To Receive',         ar: 'مرتجع بانتظار الاستلام' },
  request_item_to_receive: { en: 'Returned Item To Receive',  ar: 'منتج مرتجع بانتظار الاستلام' },
  pickup_booking_problem:  { en: 'Bosta Pickup Booking',      ar: 'حجز استلام بوسطة' },
  return_link_ambiguous:   { en: 'Return · Which Request?',   ar: 'مرتجع · أي طلب؟' },
  refund_pending_overdue:  { en: 'Refund Overdue',            ar: 'استرداد متأخر' },
  return_items_overdue:    { en: 'Return Items Late',         ar: 'منتجات مرتجعة متأخرة' },
  inventory_increment_sync_failed: { en: 'Stock Not In Shopify', ar: 'مخزون لم يصل إلى Shopify' },
  restocked_twice:         { en: 'Restocked Twice',           ar: 'أُعيد للمخزون مرتين' },
  // Pick & Pack S4 — waybill mode
  pack_set_aside:             { en: 'Set Aside While Packing',  ar: 'وُضع جانباً أثناء التغليف' },
  pack_cancelled_after_print: { en: 'Cancelled After Print',    ar: 'أُلغي بعد الطباعة' },
  // Onboarding gate (V186)
  warehouse_address_push_failed: { en: 'Warehouse Address Not In Shopify', ar: 'عنوان المخزن لم يصل إلى Shopify' },
  // Shopify rejected the token refresh (stores.status needs_reauth)
  shopify_connection_lost: { en: 'Shopify Connection Lost', ar: 'انقطع الاتصال بشوبيفاي' },
  // The Traced location is deactivated / deleted in Shopify (V196)
  shopify_location_inactive: { en: 'Traced Location Inactive In Shopify', ar: 'موقع Traced غير مُفعَّل في شوبيفاي' },
  // A transfer's pieces still counted at the main warehouse in Shopify
  transfer_stock_not_removed: { en: 'Transfer Stock Still In Shopify', ar: 'مخزون النقل لا يزال في شوبيفاي' },
  // Deleted variants Part B (V293): a variant deleted in Shopify still holding pieces
  shopify_variant_deleted: { en: 'Variant Deleted In Shopify', ar: 'نوع محذوف في شوبيفاي' },
  shopify_exchange_short: { en: 'Short For A Shopify Exchange', ar: 'نقص لاستبدال في شوبيفاي' },
  shopify_exchange_still_waiting: { en: 'Shopify Exchange Still Waiting', ar: 'استبدال في شوبيفاي ما زال في الانتظار' },
  // Shopify-native returns S4 (V222)
  shopify_return_open_after_intake: { en: 'Received, Return Still Open In Shopify', ar: 'استُلم والمرتجع ما زال مفتوحاً في شوبيفاي' },
  shopify_return_ended_after_intake: { en: 'Shopify Return Ended After Arrival', ar: 'انتهى مرتجع شوبيفاي بعد الوصول' },
  // Shopify-native returns S5a (V225)
  shopify_return_sync_check: { en: 'Check The Shopify Return', ar: 'راجِع مرتجع شوبيفاي' },
  shopify_exchange_shipped_in_shopify: { en: 'Exchange Shipped In Shopify', ar: 'شُحن الاستبدال في شوبيفاي' },
  // Shopify tracking-number edits (V200)
  tracking_changed_after_custody: { en: 'Waybill Changed After Pickup',      ar: 'تغيّرت البوليصة بعد خروج الطرد' },
  tracking_change_needs_review:   { en: 'Shopify Shows A Different Waybill', ar: 'شوبيفاي يعرض بوليصة مختلفة' },
  tracking_changed_relabel:       { en: 'Put The New Waybill On The Parcel', ar: 'ضع البوليصة الجديدة على الطرد' },
  superseded_waybill_moving:      { en: 'Old Waybill Still Moving At Bosta', ar: 'البوليصة القديمة ما زالت تتحرك في Bosta' },
  shipped_without_scan:           { en: 'Shipped Without A Traced Scan', ar: 'خرج دون مسح في Traced' },
  shipped_outside_traced:         { en: 'Shipped Outside Traced', ar: 'تم الشحن خارج Traced' },
  // Merge exchange requests (2026-12-01)
  closed_exchange_replacement_live: { en: 'Closed Exchange — Replacement Still Live', ar: 'استبدال مغلق والطلب البديل ما زال نشطًا' },
  // Main reconcile R2 (V203)
  delivered_not_fulfilled_in_shopify: { en: 'Delivered But Not Fulfilled In Shopify', ar: 'تم التوصيل لكنه غير منفّذ في شوبيفاي' },
  // O6-fixes — every type the backend raises has a label (guard: alertLabels.test.tsx reads ExceptionService.java)
  high_attempts:            { en: 'Many Delivery Attempts',          ar: 'محاولات توصيل كثيرة' },
  missing_awb:              { en: 'Waybill Not Printed',             ar: 'لم تُطبع البوليصة' },
  missing_provider_id:      { en: 'Bosta ID Missing',                ar: 'رقم بوسطة الداخلي مفقود' },
  shopify_cancel_vs_inflight: { en: 'Cancelled In Shopify · In Transit', ar: 'أُلغي في شوبيفاي · في الطريق' },
  shopify_edit_conflict:    { en: 'Edited In Shopify After Packing', ar: 'عُدّل في شوبيفاي بعد التغليف' },
  repack_needed:            { en: 'Repack Needed · Changed In Shopify', ar: 'يلزم إعادة التغليف · تغيّر في شوبيفاي' },
  return_in_transit_stuck:  { en: 'Returned Piece Not Scanned',      ar: 'قطعة مرتجعة لم تُمسح' },
  return_mismatch:          { en: 'Return Mismatch',                 ar: 'مرتجع غير مطابق' },
  return_needs_review:      { en: 'Return Needs Review',             ar: 'مرتجع بحاجة إلى مراجعة' },
  exchange_replacement_returned: { en: 'Customer Didn’t Get The Replacement', ar: 'لم يستلم العميل البديل' },
  exchange_needs_mapping:   { en: 'Exchange Needs Its Items',        ar: 'الاستبدال يحتاج تحديد منتجاته' },
  exchange_unmapped_state:  { en: 'Unknown Exchange Status',         ar: 'حالة استبدال غير معروفة' },
  exchange_return_refused:  { en: 'Exchange Return Held By Bosta',   ar: 'بوسطة تحتجز مرتجع الاستبدال' },
  void_hold_sync_failed:    { en: 'Shopify Stock Update Failed',     ar: 'فشل تحديث مخزون شوبيفاي' },
  generic_bosta_conflict:   { en: 'Bosta Waybill On Another Courier’s Order', ar: 'بوليصة بوسطة على طلب شركة شحن أخرى' },
  generic_multiple_parcels: { en: 'More Than One Parcel',            ar: 'أكثر من طرد' },
  generic_delivered_without_pickup: { en: 'Delivered Without A Pickup Scan', ar: 'سُلِّم دون مسح في جلسة الاستلام' },
  generic_cancelled_live_shipment:  { en: 'Cancelled · Courier Still Has It', ar: 'ملغي · الطرد لدى شركة الشحن' },
  generic_fulfillment_cancelled:    { en: 'Courier Fulfillment Cancelled In Shopify', ar: 'أُلغي تنفيذ الشحن في شوبيفاي' },
}

const ALL_TYPES      = Object.keys(TYPE_LABELS)
/** Every alert type this page knows (the Help guard test maps each one to an article). */
export const ALERT_TYPES = ALL_TYPES
/** O6-fixes: the labels themselves (the label guard checks EN + AR for every type the backend raises). */
export const ALERT_LABELS = TYPE_LABELS
const ALL_SEVERITIES = ['CRITICAL', 'HIGH', 'MEDIUM', 'LOW']

function formatAge(secs: number) {
  if (secs < 60)    return `${secs}s`
  if (secs < 3600)  return `${Math.floor(secs / 60)}m`
  if (secs < 86400) return `${Math.floor(secs / 3600)}h`
  return `${Math.floor(secs / 86400)}d`
}

// ── Resolve dialog ────────────────────────────────────────────────────────────

function ResolveDialog({ item, onClose, onResolved }: { item: ExceptionItem; onClose: () => void; onResolved: () => void }) {
  const { i18n } = useTranslation()
  const { toast } = useToast()
  const isAr = i18n.language === 'ar'
  const [note, setNote]       = useState('')
  const [loading, setLoading] = useState(false)

  // Resolve API call — logic untouched, toast added on success
  async function submit() {
    setLoading(true)
    try {
      // Intentional asymmetry: outgoing request key is camelCase (matches backend
      // ResolveRequest), sourced from item.subject_key because the /exceptions list
      // response is a raw JDBC map and stays snake_case. Do not "fix" either side to match.
      await request<void>('/exceptions/resolve', {
        method: 'POST',
        body: JSON.stringify({ exceptionType: item.type, subjectKey: item.subject_key, note }),
      })
      toast({ tone: 'success', message: isAr ? 'تم معالجة التنبيه' : 'Alert resolved' })
      onResolved()
    } finally {
      setLoading(false)
    }
  }

  return (
    <Modal title={isAr ? 'تأكيد المعالجة' : 'Resolve alert'} onClose={onClose}>
      <p className="text-body text-muted mb-4">
        {isAr ? item.descriptionAr : item.descriptionEn}
      </p>
      <textarea
        className="input resize-none w-full mb-4"
        rows={3}
        placeholder={isAr ? 'ملاحظة (اختياري)' : 'Resolution note (optional)'}
        value={note}
        onChange={e => setNote(e.target.value)}
      />
      <div className="flex gap-3 justify-end">
        <Button variant="secondary" size="sm" onClick={onClose}>
          {isAr ? 'إلغاء' : 'Cancel'}
        </Button>
        <Button loading={loading} size="sm" onClick={submit}>
          {isAr ? 'تأكيد المعالجة' : 'Resolve'}
        </Button>
      </div>
    </Modal>
  )
}

// ── Exception row ─────────────────────────────────────────────────────────────

function ExceptionRow({ item, onAck, onAction, highlighted = false }: {
  item: ExceptionItem
  onAck: (item: ExceptionItem) => void
  onAction?: () => void
  /** Opened via /exceptions?type=…&key=<subject_key> (e.g. from the Pick & Pack lists). */
  highlighted?: boolean
}) {
  const { t, i18n } = useTranslation()
  const isAr = i18n.language === 'ar'
  const navigate = useNavigate()
  const typeLabel = TYPE_LABELS[item.type]
  const goTarget = goTargetFor(item)
  const rowRef = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (highlighted) rowRef.current?.scrollIntoView?.({ block: 'center' })
  }, [highlighted])

  return (
    <div
      ref={rowRef}
      className={`card p-4 flex items-start gap-4 ${highlighted ? 'border-trace-blue shadow-ring-accent' : ''}`}
      data-testid={highlighted ? 'exception-highlighted' : undefined}
    >
      {/*
        Severity dot — colours aligned with SEV_TONE in ui.tsx:
        CRITICAL→bg-danger, HIGH→bg-warning, MEDIUM→bg-info, LOW→bg-muted
        (was bg-brand for MEDIUM, bg-accent for LOW — neither is a DS token)
      */}
      <div className="mt-1.5 flex-shrink-0">
        <span className={`w-2.5 h-2.5 rounded-full block ${
          item.severity === 'CRITICAL' ? 'bg-danger' :
          item.severity === 'HIGH'     ? 'bg-warning' :
          item.severity === 'MEDIUM'   ? 'bg-info' : 'bg-muted'
        }`} />
      </div>

      {/* Content */}
      <div className="flex-1 min-w-0">
        <div className="flex flex-wrap items-center gap-2 mb-1.5">
          <SeverityBadge severity={item.severity} />
          <Badge
            tone="neutral"
            label={isAr ? (typeLabel?.ar ?? item.type) : (typeLabel?.en ?? item.type)}
          />
          <span className="text-caption text-muted font-mono">{formatAge(item.ageSeconds)}</span>
        </div>
        <p className="text-body text-primary leading-snug">
          {isAr ? item.descriptionAr : item.descriptionEn}
        </p>
        {item.labelUrl && (
          <p className="text-small text-primary mt-1" data-testid={`exc-label-note-${item.subject_key}`}>
            {t('exc.returnToReceive.labelFound')}
          </p>
        )}
        {/* Onboarding O6 — the Help article that explains this alert type. */}
        <Link to={`/help/${articleForAlert(item.type)}`} data-testid={`alert-help-${item.type}`}
          className="inline-block mt-1 text-small text-trace-blue hover:text-trace-blue-hover">
          {t('helpCenter.alertLink')}
        </Link>
        <div className="flex flex-wrap gap-x-4 gap-y-0.5 mt-1.5">
          {item.order_number && (
            <span className="text-small text-muted">
              {isAr ? 'طلب' : 'Order'}: <span className="font-mono text-muted">{item.order_number}</span>
            </span>
          )}
          {/* Tracking and barcode — font-mono per spec */}
          {item.tracking_number && (
            <span className="text-small text-muted font-mono">{item.tracking_number}</span>
          )}
          {item.barcode && (
            <span className="text-small text-muted font-mono">{item.barcode}</span>
          )}
          {item.ndr_description && (
            <span className="text-small text-muted">NDR: {item.ndr_description}</span>
          )}
          {item.bosta_description && (
            <span className="text-small text-muted font-mono">
              {isAr ? 'بوسطة' : 'Bosta'}: <bdi>{item.bosta_description}</bdi>
            </span>
          )}
        </div>
        {item.clearsWhen && (
          <p className="text-caption text-muted mt-1" data-testid="exception-clears-when">
            {t(`exc.clearsWhen.${item.clearsWhen}`, { defaultValue: t('exc.clearsWhen.fallback') })}
          </p>
        )}
        {item.type === 'return_to_receive' && (
          <p className="text-caption text-muted mt-1" data-testid="return-to-receive-note">
            {item.marked_by_name && item.intake_session_id
              ? t('exc.returnToReceive.markedBy', {
                  name: item.marked_by_name,
                  session: 'RT-' + item.intake_session_id.replace(/-/g, '').slice(0, 4).toUpperCase(),
                }) + ' · '
              : ''}
            {t('exc.returnToReceive.noShopifyRestock')}
          </p>
        )}
      </div>

      {/* Actions */}
      <div className="flex flex-col gap-2 flex-shrink-0">
        {item.type === 'blocked_customer' && item.order_id && (
          <>
            {/*
              Release/Cancel kept as raw <button> — both carry data-testid and
              Button does not spread arbitrary props.
            */}
            <button
              data-testid={`exc-release-${item.order_id}`}
              className="btn-primary btn text-small px-3 py-1.5"
              onClick={async () => {
                try { await releaseOrderHold(item.order_id!); onAction?.() } catch { /* noop */ }
              }}
            >
              {t('blocklist.exception.releaseButton', 'Release')}
            </button>
            <button
              data-testid={`exc-cancel-${item.order_id}`}
              className="btn-outline btn text-small px-3 py-1.5 text-danger border-danger/30"
              onClick={async () => {
                try { await apiCancelOrder(item.order_id!); onAction?.() } catch { /* noop */ }
              }}
            >
              {t('blocklist.exception.cancelButton', 'Cancel')}
            </button>
          </>
        )}
        {/* O6-fixes: the Go target is mapped to a real page (alertTargets.ts); no target → no button. */}
        {/* A scanned label that may be this unit → check it first: it is the primary action, Go → steps back. */}
        {item.labelUrl && (
          // raw <button> — Button doesn't spread data-testid; classes = Button primary / sm (ui.tsx BTN_VARIANT, BTN_SIZE)
          <button className="btn rounded-xl transition-colors bg-trace-blue hover:bg-trace-blue-hover hover:shadow-glow active:bg-trace-blue-active active:shadow-none text-white px-3 py-1.5 text-small gap-1.5"
            data-testid={`exc-label-${item.subject_key}`}
            onClick={() => navigate(item.labelUrl!)}>
            {isAr ? 'موجود بالفعل في المخزون كملصق ممسوح ←' : 'Already in stock as a scanned label →'}
          </button>
        )}
        {goTarget && item.type !== 'blocked_customer' && (
          <Button size="sm" variant={item.labelUrl ? 'secondary' : 'primary'}
            onClick={() => navigate(withReturnSource(goTarget, item.returnSource))}>
            {isAr ? 'الإجراء' : 'Go →'}
          </Button>
        )}
        {item.unpackUrl && (
          <Button size="sm" variant="secondary" onClick={() => navigate(item.unpackUrl!)}>
            {t('fulfill.packed.alertUnpack')}
          </Button>
        )}
        {/* Condition-only alerts clear themselves — the server refuses Resolve (409 CONDITION_ONLY). */}
        {!item.clearsWhen && (
          <Button variant="secondary" size="sm" onClick={() => onAck(item)}>
            {isAr ? 'معالجة' : 'Resolve'}
          </Button>
        )}
      </div>
    </div>
  )
}

// ── Main page ─────────────────────────────────────────────────────────────────

export default function ExceptionsPage() {
  const { t, i18n } = useTranslation()
  const isAr = i18n.language === 'ar'

  // B2: the A3 conflict chip links here as /exceptions?type=<code> — pre-filter to the
  // matching exception on load. Read once at mount; the Select below still drives further
  // changes through local state as before.
  const [searchParams] = useSearchParams()
  const [data,          setData]          = useState<ExceptionPage | null>(null)
  const [typeFilter,    setTypeFilter]    = useState(() => searchParams.get('type') ?? '')
  // ?key=<subject_key> highlights that one exception (e.g. a row clicked on the Pick & Pack page).
  const highlightKey = searchParams.get('key')
  const [sevFilter,     setSevFilter]     = useState('')
  const [page,          setPage]          = useState(0)
  const [loading,       setLoading]       = useState(false)
  const [resolvingItem, setResolvingItem] = useState<ExceptionItem | null>(null)

  // Filter state and query params — unchanged
  const load = useCallback(async () => {
    setLoading(true)
    try {
      const params = new URLSearchParams({ page: String(page), size: '50' })
      if (typeFilter) params.set('type', typeFilter)
      if (sevFilter)  params.set('severity', sevFilter)
      const result = await request<ExceptionPage>(`/exceptions?${params}`)
      setData(result)
    } finally {
      setLoading(false)
    }
  }, [page, typeFilter, sevFilter])

  useEffect(() => { load() }, [load])

  const handleResolved = () => { setResolvingItem(null); load() }

  // Tile click drives the same sevFilter state as the "All severities" Select —
  // clicking the already-active tile resets to All.
  const toggleSeverityTile = (severity: string) => {
    setSevFilter(prev => (prev === severity ? '' : severity))
    setPage(0)
  }

  // DS Select options — empty-string value = "All" (no filter applied)
  const severityOptions: SelectOption[] = [
    { value: '', label: isAr ? 'كل الأولويات' : 'All severities' },
    ...ALL_SEVERITIES.map(s => ({ value: s, label: s })),
  ]
  const typeOptions: SelectOption[] = [
    { value: '', label: isAr ? 'كل الأنواع' : 'All types' },
    ...ALL_TYPES.map(type => ({
      value: type,
      label: isAr ? (TYPE_LABELS[type]?.ar ?? type) : (TYPE_LABELS[type]?.en ?? type),
    })),
  ]

  return (
    <div className="space-y-4">
      <div className="flex items-center justify-between">
        <h1 className="text-h1 text-primary">{t('exceptions.title')}</h1>
        <Button variant="secondary" size="sm" onClick={load}>
          ↻ {isAr ? 'تحديث' : 'Refresh'}
        </Button>
      </div>

      {/* Severity summary tiles — always the full unfiltered open-set breakdown from
          data.counts, independent of the active severity/type filter. */}
      <div className="grid grid-cols-2 sm:grid-cols-4 gap-2">
        {SEVERITY_TILES.map(tile => {
          const count = data?.counts?.[tile.key] ?? 0
          const active = sevFilter === tile.severity
          return (
            <button
              key={tile.key}
              type="button"
              data-testid={`exc-tile-${tile.key}`}
              onClick={() => toggleSeverityTile(tile.severity)}
              className="text-start"
              aria-pressed={active}
            >
              <Card
                interactive
                className={cn(
                  severityToneClasses(tile.severity),
                  active && 'ring-2 ring-current'
                )}
              >
                <p className="text-small uppercase tracking-wider">
                  {isAr ? tile.ar : tile.en}
                </p>
                <p className="text-h2 font-mono">{count}</p>
              </Card>
            </button>
          )
        })}
      </div>

      {/* Filters — Select components; filter state and query params unchanged */}
      <div className="flex flex-wrap gap-2">
        <Select
          value={sevFilter}
          onChange={value => { setSevFilter(value); setPage(0) }}
          options={severityOptions}
        />
        <Select
          value={typeFilter}
          onChange={value => { setTypeFilter(value); setPage(0) }}
          options={typeOptions}
        />
      </div>

      {loading ? (
        <div className="space-y-3">
          {Array.from({ length: 5 }).map((_, i) => (
            <Skeleton key={i} className="h-24 rounded-2xl" />
          ))}
        </div>
      ) : data?.items.length === 0 ? (
        <EmptyState message={isAr ? 'لا توجد تنبيهات' : 'No alerts — all clear'} icon="✓" />
      ) : (
        <div className="space-y-3">
          {data?.items.map((item, i) => (
            <ExceptionRow key={i} item={item} onAck={setResolvingItem} onAction={load}
              highlighted={!!highlightKey && item.subject_key === highlightKey} />
          ))}
        </div>
      )}

      {/* Pagination — unchanged logic */}
      {data && data.total > data.size && (
        <div className="flex gap-2 justify-end">
          <Button
            variant="secondary"
            size="sm"
            disabled={page === 0}
            onClick={() => setPage(p => p - 1)}
          >
            {isAr ? 'السابق' : 'Prev'}
          </Button>
          <Button
            variant="secondary"
            size="sm"
            disabled={(page + 1) * data.size >= data.total}
            onClick={() => setPage(p => p + 1)}
          >
            {isAr ? 'التالي' : 'Next'}
          </Button>
        </div>
      )}

      {resolvingItem && (
        <ResolveDialog
          item={resolvingItem}
          onClose={() => setResolvingItem(null)}
          onResolved={handleResolved}
        />
      )}
    </div>
  )
}
