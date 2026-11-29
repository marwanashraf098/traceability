import { useEffect, useRef, useState, useCallback } from 'react'
import { useTranslation, Trans } from 'react-i18next'
import {
  X, ScanLine, Printer, RotateCcw, AlertTriangle, ClipboardCheck, WifiOff,
  Inbox, ArrowRightCircle, XCircle, ChevronLeft, ChevronRight, CheckCircle2, Package, Smartphone, Link2,
} from 'lucide-react'
import {
  Badge, Button, EmptyState, Skeleton, StatCard, Modal, Alert, Spinner, cn,
} from '../components/ui'
import Layout from '../components/Layout'
import { getAccessToken } from '../auth'
import { authFetch, getRoleFromToken } from '../api'
import { formatSessionStart } from './returns/sessionStart'
import PutAwayListButton from './putaway/PutAwayListButton'
import { useCapabilities } from '../capabilities'
import ScanHelperChips from '../components/scanHelpers/ScanHelperChips'
import { useScanner, ScanMeta, ScanOutcome } from '../hooks/useScanner'
import { usePhoneScanTarget } from '../phone/usePhoneScanTarget'
import { PhoneScanButton } from '../phone/PhoneScanButton'
import { ViaPhoneTag } from '../phone/ViaPhoneTag'
import { PageTour, TourHelpButton } from '../tours/TourCard'


function authHeaders(): Record<string, string> {
  const t = getAccessToken()
  return t ? { Authorization: `Bearer ${t}` } : {}
}

interface ApiErrorBody {
  code?: string
  message_en?: string
  message_ar?: string
  details?: Record<string, unknown>
}

class ApiError extends Error {
  status: number
  body: ApiErrorBody
  constructor(status: number, body: ApiErrorBody, message: string) {
    super(message)
    this.status = status
    this.body = body
  }
}

// authFetch: an expired access token is refreshed and the call retried once (a return session sits
// open for hours); the old helper logged the worker out on the first 401.
async function api<T = void>(path: string, opts: RequestInit = {}): Promise<T> {
  const res = await authFetch(path, {
    ...opts,
    headers: {
      'Content-Type': 'application/json',
      ...authHeaders(),
      ...(opts.headers as Record<string, string> ?? {}),
    },
  })
  if (!res.ok) {
    const body = await res.json().catch(() => ({})) as ApiErrorBody
    throw new ApiError(res.status, body, body?.message_en ?? `HTTP ${res.status}`)
  }
  if (res.status === 204 || res.headers.get('content-length') === '0') return undefined as T
  return res.json()
}

/**
 * The text shown for a failed Returns call. A 403 (ACCESS_DENIED, or NEEDS_MANAGER — a worker asking
 * for a manager-only decision) reads "This needs a manager or owner", never "HTTP 403". Scoped to
 * this page: the shared request() keeps its "403: …" messages, which other screens match on.
 */
function errorText(e: unknown, t: (k: string) => string): string {
  if (e instanceof ApiError && (e.status === 403 || e.body?.code === 'NEEDS_MANAGER')) return t('returns.needsManager')
  return (e as Error)?.message || t('common.error')
}

// ── Piece label reprint (blob PDF, not base64) — reused for both open-session
// items and AWB-expected (not-yet-scanned) rows. ─────────────────────────────

async function printSessionPieceLabel(sessionId: string, pieceId: string): Promise<void> {
  const token = getAccessToken()
  const headers: Record<string, string> = {}
  if (token) headers.Authorization = `Bearer ${token}`
  const res = await authFetch(`/returns/sessions/${sessionId}/pieces/${pieceId}/reprint-label`, {
    method: 'POST', headers,
  })
  if (!res.ok) {
    const b = await res.json().catch(() => ({}))
    throw Object.assign(new Error(b?.message_en ?? `HTTP ${res.status}`), { status: res.status })
  }
  const blob = await res.blob()
  window.open(URL.createObjectURL(blob), '_blank')
}

// SAFETY-CRITICAL — do not modify
function playBeep(ok: boolean) {
  try {
    const ctx = new AudioContext(), osc = ctx.createOscillator(), g = ctx.createGain()
    osc.connect(g); g.connect(ctx.destination)
    osc.frequency.value = ok ? 880 : 300; osc.type = 'sine'
    g.gain.setValueAtTime(0.3, ctx.currentTime)
    g.gain.exponentialRampToValueAtTime(0.001, ctx.currentTime + (ok ? 0.15 : 0.4))
    osc.start(); osc.stop(ctx.currentTime + (ok ? 0.15 : 0.4))
  } catch { /* silent */ }
}

// ── Types ──────────────────────────────────────────────────────────────────────

interface LandingSession {
  id: string
  status: 'open' | 'closed' | 'abandoned'
  opened_by: string | null
  opened_at: string
  closed_at: string | null
  piece_count: number
  restocked_count: number
  damaged_count: number
  mismatch_count: number
  /** V247 */
  linked_count?: number
  needs_review_count?: number
}

interface UnassignedPiece {
  pieceId: string
  barcode: string
  productTitle: string
  sku: string | null
  lastEventAt: string
}

interface Analytics {
  totalReturns: number
  restockedCount: number
  damagedCount: number
  mismatchCount: number
  expectedNotScannedCount: number
  unassignedPendingCount: number
  unassignedPending: UnassignedPiece[]
}

interface SessionItem {
  id: string
  piece_id: string
  barcode: string
  /** Q2: scanned on a paired phone (decided server-side from its return_received event). */
  via_phone?: boolean
  /** Q2: the order the piece came back from. */
  order_number?: string | null
  scanned_at?: string
  status: string
  variant_title: string
  product_title: string
  sku: string | null
  /** V247: 'linked' — the label is an untracked unit of a parcel; 'needs_review' — left for a manager at close. */
  disposition: 'pending' | 'restocked' | 'damaged' | 'mismatch' | 'linked' | 'needs_review'
  unexpected: boolean
  /** V247 — present only when this label could be an untracked unit on a parcel scanned in this session. */
  linkCandidates?: LinkCandidate[]
  /** V247 — present only on a needs_review item: its alert was resolved ("nothing to do"). */
  reviewResolved?: boolean
  /** The piece is on an AWB scanned in this session (picks the UNEXPECTED reason text only). */
  on_scanned_awb?: boolean
  damage_reason: string | null
  /** Defect replacement S5 (D1) — present only on a pending scan of a replacement request whose reason is damaged. */
  replacementDefect?: { reason: 'damaged'; requestReference: string | null }
  /** Defect replacement S5 (D2) — present only when this is the NEW piece of a live exchange (it went OUT). */
  outgoingExchange?: {
    orderNumber: string | null
    originalOrderNumber: string | null
    requestReference: string | null
    /** The replacement was delivered: Restock asks first (the backend refuses it without confirm). */
    confirmRequired: boolean
    /** Who marked it delivered — 'bosta' names Bosta in the warning, 'other' says "the courier". */
    courier?: 'bosta' | 'other'
  }
}

/** S5 — which restock confirm a row shows (from its hint, or from a 409 RESTOCK_CONFIRM_REQUIRED). */
type RestockConfirm = { pieceId: string; reason: 'replacement_damaged' | 'outgoing_exchange_piece' }

interface ExpectedPiece {
  id: string
  barcode: string
  status: string
  variant_title: string
  product_title: string
  sku: string | null
}

/** Bosta's own description of a scanned courier-return (CRP) parcel — returnSpecs.packageDetails. */
interface CourierReturnInfo {
  awb: string
  itemsCount: number | null
  description: string | null
  descriptionAr: string | null
}

/** Step 5 — one card per AWB scanned in this session (GET /returns/sessions/{id} parcels[]). */
interface Parcel {
  shipmentId: string
  awb: string
  leg: 'return' | 'forward'
  orderNumber: string | null
  /** Step 4d-2: the return request this courier return is linked to (its items are the expected ones). */
  requestReference?: string | null
  customerShortName: string | null
  returnedAt: string | null
  /** state / rtoSince: only on a returned-to-sender forward leg (Issue 1) — Bosta's own status. */
  bosta: { itemsCount: number | null; description: string | null; descriptionAr: string | null;
           state?: string | null; rtoSince?: string | null } | null
  tracked: boolean
  intakeOutcome: 'scanned' | 'received_untracked' | 'request_items_arrived' | 'untracked_units_arrived' | null
  markedBy: string | null
  markedAt: string | null
  markedInThisSession: boolean
  expectedPieces: ExpectedPiece[]
  scannedItems: SessionItem[]
  counts: { expected: number; scanned: number }
  complete: boolean
  /** Step 6a — the return request whose items this parcel carries (its courier-return leg, or a
   *  Traced-booked exchange AWB) and all of them, untracked ones included. Absent on older responses. */
  itemsRequestId?: string | null
  itemsRequestReference?: string | null
  requestItems?: ParcelRequestItem[]
  /** Issue 1 (V154): a forward leg Bosta returned to the merchant (Return to Origin) — or, G3, another
   *  courier's parcel scanned back here. */
  returnedToSender?: boolean
  /** G3: another courier's parcel — its carrier ('' when it names none); absent for Bosta parcels. */
  carrier?: string
  /** Issue 1: the order's untracked lines, one row per unit (parcels no request holds). */
  untrackedUnits?: ParcelUnit[]
  unitsIn?: number
  /** Issue 1: the whole-parcel mark is offered (untracked order, no request, nothing marked yet). */
  canMarkReceived?: boolean
  /** Bug 2 / 3 (2026-11-16): the item lines Bosta printed on this parcel's label — present only when they read
   *  (BostaLabelLines). total = the label's items; never Bosta's itemsCount. */
  bostaLabel?: { total: number; lines: { sku: string; quantity: number; name: string }[] }
  /** 2026-11-12: a Bosta exchange trip (type 30) — what comes back is the original order's inbound item, never the
   *  replacement. Absent on every other parcel. orderNumber is then the ORIGINAL order. */
  exchange?: {
    originalOrderNumber: string | null
    tracedRequest: boolean
    inboundKnown: boolean
    inboundProductTitle: string | null
    inboundVariantTitle: string | null
    inboundSku: string | null
  }
}

/** V247 — an untracked unit a scanned label could be (same variant, on a parcel scanned in this session). */
interface LinkCandidate {
  shipmentId: string
  awb: string
  orderItemId: string
  unitNo: number
  units: number
  orderNumber: string | null
  productTitle: string | null
  variantTitle: string | null
  sku: string | null
  intakeId: string | null
  condition: 'sellable' | 'damaged' | null
}

/** V247 — a live link of this session: the label {pieceCode} IS that unit. */
interface UnitLink {
  linkId: string
  pieceId: string
  pieceCode: string
  intakeId: string
  shipmentId: string
  orderItemId: string
  unitNo: number
  condition: 'sellable' | 'damaged'
  shopifyMayBeLow: boolean
  canUndo: boolean
}

/** Issue 1 — one unit of an untracked order line on a parcel card. */
interface ParcelUnit {
  orderItemId: string
  unitNo: number
  units: number
  productTitle: string | null
  variantTitle: string | null
  sku: string | null
  intakeId: string | null
  condition: 'sellable' | 'damaged' | null
  viaPhone: boolean
  markedInSession: string | null
  /** Present only when the parcel's Bosta label reads: this unit's SKU is on it. */
  onLabel?: boolean
  labelQuantity?: number
}

/** Step 6a — one request item on a parcel card. Untracked items (tracked:false) have no piece. */
interface ParcelRequestItem {
  id: string
  tracked: boolean
  pieceId: string | null
  shortCode: string | null
  productTitle: string
  variantTitle: string | null
  itemStatus: 'awaiting' | 'arrived' | 'done' | 'not_coming'
  arrivedCondition: 'sellable' | 'damaged' | null
}

interface LastScan {
  kind: 'piece' | 'awb' | 'marked_received' | 'unpacked'
  code: string | null
  label: string | null
  at: string
}

interface SessionDetail {
  id: string
  status: 'open' | 'closed' | 'abandoned'
  opened_by: string | null
  opened_at: string
  closed_by: string | null
  closed_at: string | null
  note: string | null
  items: SessionItem[]
  expectedPieces: ExpectedPiece[]
  courierReturns?: CourierReturnInfo[]
  // Step 5 parcel view — optional so older fixtures/responses still render (items then
  // count as "other" items and unclaimed expected pieces render on their own).
  parcels?: Parcel[]
  otherItems?: SessionItem[]
  lastScan?: LastScan | null
  /** Q2: pieces in this session scanned on a paired phone. */
  phoneScanCount?: number
  /** V247 — present only when the session has a live unit link. */
  unitLinks?: UnitLink[]
}

interface CloseSummary {
  sessionId: string
  pieceCount: number
  restockedCount: number
  damagedCount: number
  mismatchCount: number
  /** V247 */
  linkedCount?: number
  needsReviewCount?: number
  shipmentCount: number
  closedAt: string
}

// ── Root ──────────────────────────────────────────────────────────────────────

type View =
  | { type: 'landing' }
  | { type: 'session'; sessionId: string }
  | { type: 'summary'; sessionId: string }

export default function Returns() {
  // V247: the return_needs_review alert opens /returns?session=<id>&piece=<id> — that session's summary, the piece
  // highlighted. Read once from the URL (no router hook: the page also renders outside a router in tests).
  const [deepLink] = useState(() => {
    const q = new URLSearchParams(typeof window !== 'undefined' ? window.location.search : '')
    return { session: q.get('session'), piece: q.get('piece') }
  })
  const [view, setView] = useState<View>(() =>
    deepLink.session ? { type: 'summary', sessionId: deepLink.session } : { type: 'landing' })

  if (view.type === 'session') {
    // NOT Layout-wrapped — full-screen immersive scan loop, per the /fulfill precedent.
    // key={sessionId} forces a full remount on "Start new session" (same convention
    // as Fulfill's key={view.orderId} on PickScreen) so no per-session transient
    // state (scan flash, damage-reason draft, close summary, ...) leaks across.
    return (
      <OpenSessionScreen
        key={view.sessionId}
        sessionId={view.sessionId}
        onExit={() => setView({ type: 'landing' })}
        onStartNew={id => setView({ type: 'session', sessionId: id })}
      />
    )
  }

  if (view.type === 'summary') {
    // Read-only inspection of a closed session — a "look at a record" view, not an
    // active scan loop, so it's Layout-wrapped like the landing table (never
    // OpenSessionScreen, which is reserved for status === 'open').
    return (
      <Layout>
        <SessionSummaryScreen
          key={view.sessionId}
          sessionId={view.sessionId}
          highlightPieceId={view.sessionId === deepLink.session ? deepLink.piece : null}
          onBack={() => setView({ type: 'landing' })}
        />
      </Layout>
    )
  }

  return (
    <Layout>
      <LandingScreen
        onOpenSession={id => setView({ type: 'session', sessionId: id })}
        onOpenSummary={id => setView({ type: 'summary', sessionId: id })}
      />
    </Layout>
  )
}

// ── Landing (in-shell list) ──────────────────────────────────────────────────

const PAGE_SIZE = 10

/**
 * Landing callout — one component for both the unassigned-pending and the courier
 * returns awaiting-scan banners (same styling, same "Review →" action).
 */
function LandingCallout({ testId, title, subtitle, reviewLabel, onReview }: {
  testId: string
  title: string
  subtitle: string
  reviewLabel: string
  onReview: () => void
}) {
  return (
    <div className="card border-warning/30 bg-warning/5 p-4 flex items-center gap-4" data-testid={testId}>
      <Inbox size={20} strokeWidth={1.75} className="text-warning shrink-0" />
      <div className="flex-1 min-w-0">
        <p className="text-small font-semibold text-warning">{title}</p>
        <p className="text-caption text-muted">{subtitle}</p>
      </div>
      <Button variant="secondary" size="sm" onClick={onReview}>{reviewLabel}</Button>
    </div>
  )
}

/** GET /returns/awaiting-scan — every role (incl. workers); no customer PII. */
interface AwaitingScan {
  count: number
  items: Array<{
    shipmentId: string
    trackingNumber: string
    orderNumber: string | null
    returnedAt: string | null
    itemsCount: number | null
    description: string | null
    descriptionAr: string | null
  }>
}

function LandingScreen({ onOpenSession, onOpenSummary }: {
  onOpenSession: (sessionId: string) => void
  onOpenSummary: (sessionId: string) => void
}) {
  const { t } = useTranslation()
  const isWorker = getRoleFromToken() === 'worker'
  const [page, setPage] = useState(0)
  const [sessions, setSessions] = useState<LandingSession[]>([])
  const [total, setTotal] = useState(0)
  const [analytics, setAnalytics] = useState<Analytics | null>(null)
  const [loading, setLoading] = useState(!isWorker)
  const [error, setError] = useState<string | null>(null)
  const [opening, setOpening] = useState(false)
  const [awaitingScanCount, setAwaitingScanCount] = useState(0)

  // Courier returns waiting to be scanned — fetched for every role, independent of the
  // owner-only sessions/analytics load, and never allowed to break the landing.
  useEffect(() => {
    let cancelled = false
    api<AwaitingScan>('/returns/awaiting-scan')
      .then(r => { if (!cancelled) setAwaitingScanCount(r?.count ?? 0) })
      .catch(() => { if (!cancelled) setAwaitingScanCount(0) })
    return () => { cancelled = true }
  }, [])

  const load = useCallback(async () => {
    // Workers only get the "Open return session" intake action below — the
    // sessions list + analytics band are owner/manager-only endpoints
    // (blueprint.md §11), so a worker never calls them.
    if (isWorker) return
    setLoading(true); setError(null)
    try {
      const [sessResp, analyticsResp] = await Promise.all([
        api<{ items: LandingSession[]; total: number }>(`/returns/sessions?page=${page}&size=${PAGE_SIZE}`),
        api<Analytics>('/returns/analytics'),
      ])
      setSessions(sessResp.items)
      setTotal(sessResp.total)
      setAnalytics(analyticsResp)
    } catch (e: unknown) {
      setError(errorText(e, t))
    } finally {
      setLoading(false)
    }
  }, [page, t, isWorker])

  useEffect(() => { load() }, [load])

  const openSession = async () => {
    if (opening) return
    setOpening(true)
    try {
      const result = await api<{ sessionId: string }>('/returns/sessions', {
        method: 'POST', body: JSON.stringify({ note: null }),
      })
      onOpenSession(result.sessionId)
    } catch (e: unknown) {
      if (e instanceof ApiError && e.body.code === 'SESSION_ALREADY_OPEN' && e.body.details?.sessionId) {
        onOpenSession(e.body.details.sessionId as string)
      } else {
        setError(errorText(e, t))
      }
    } finally {
      setOpening(false)
    }
  }

  if (isWorker) {
    // Reduced worker landing — just the intake action. No sessions list, no
    // analytics band (owner/manager-only endpoints, never called for a worker).
    // "Open return session" resumes an already-open session server-side via
    // the SESSION_ALREADY_OPEN catch above, so a worker never needs the list.
    return (
      <div className="space-y-4" data-testid="returns-landing">
        <PageTour tourId="scan_returns" />
        <div className="flex items-center justify-between gap-3">
          <h1 className="text-h1 text-primary me-auto">{t('returns.title')}</h1>
          <TourHelpButton tourId="scan_returns" />
          <button
            className="btn-brand"
            disabled={opening}
            onClick={openSession}
            data-testid="open-session-button"
          >
            {opening ? <Spinner size={16} /> : <ScanLine size={16} strokeWidth={2} />}
            {t('returns.landing.openSession')}
          </button>
        </div>
        {error && <Alert tone="critical" title={error} />}
        {awaitingScanCount > 0 && (
          <LandingCallout
            testId="awaiting-scan-callout"
            title={t('returns.landing.awaitingScanTitle', { count: awaitingScanCount })}
            subtitle={t('returns.landing.awaitingScanSubtitle')}
            reviewLabel={t('returns.landing.unassignedReview')}
            onReview={openSession}
          />
        )}
      </div>
    )
  }

  const openSessionRow = sessions.find(s => s.status === 'open') ?? (page === 0 ? sessions[0] : undefined)
  const hasOpenSession = openSessionRow?.status === 'open'
  // Both callouts' "Review →": resume the open session, else open one.
  const reviewAction = () => hasOpenSession ? onOpenSession(openSessionRow!.id) : openSession()
  const awaitingScanCallout = awaitingScanCount > 0 ? (
    <LandingCallout
      testId="awaiting-scan-callout"
      title={t('returns.landing.awaitingScanTitle', { count: awaitingScanCount })}
      subtitle={t('returns.landing.awaitingScanSubtitle')}
      reviewLabel={t('returns.landing.unassignedReview')}
      onReview={reviewAction}
    />
  ) : null

  const fmtDate = (iso: string | null) => iso
    ? new Date(iso).toLocaleString(undefined, { month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit' })
    : '—'

  return (
    <div className="space-y-4" data-testid="returns-landing">
      <PageTour tourId="scan_returns" />
      <div className="flex items-center justify-between gap-3">
        <h1 className="text-h1 text-primary me-auto">{t('returns.title')}</h1>
        <TourHelpButton tourId="scan_returns" />
        {/* raw <button> — Button doesn't spread data-testid */}
        <button
          className="btn-brand"
          disabled={opening}
          onClick={() => hasOpenSession ? onOpenSession(openSessionRow!.id) : openSession()}
          data-testid="open-session-button"
        >
          {opening
            ? <Spinner size={16} />
            : hasOpenSession ? <ArrowRightCircle size={16} strokeWidth={2} /> : <ScanLine size={16} strokeWidth={2} />}
          {hasOpenSession
            ? t('returns.landing.resumeSession', { id: shortId(openSessionRow!.id) })
            : t('returns.landing.openSession')}
        </button>
      </div>

      {hasOpenSession && (
        <div className="card border-line bg-elevated p-3 text-small text-muted" data-testid="already-open-note">
          {t('returns.landing.alreadyOpenNote', { count: openSessionRow!.piece_count })}
        </div>
      )}

      {loading ? (
        <div className="space-y-4">
          <Skeleton className="h-14 rounded-xl" />
          <Skeleton className="h-14 rounded-xl w-3/5" />
          <Skeleton className="h-14 rounded-xl w-2/5" />
        </div>
      ) : error ? (
        <div className="card p-10 flex flex-col items-center gap-3 text-center" data-testid="landing-error">
          <WifiOff size={32} strokeWidth={1.75} className="text-muted" />
          <p className="text-body font-semibold text-primary">{t('returns.landing.errorTitle')}</p>
          <p className="text-small text-muted">{t('returns.landing.errorSubtitle')}</p>
          <Button variant="secondary" size="sm" onClick={load}>{t('returns.landing.retry')}</Button>
        </div>
      ) : total === 0 ? (
        <>
          {awaitingScanCallout}
          <EmptyState message={t('returns.landing.emptyTitle')} icon="↩️" />
        </>
      ) : (
        <>
          {analytics && (
            <div className="grid grid-cols-2 sm:grid-cols-5 gap-3" data-testid="analytics-band">
              <StatCard label={t('returns.landing.stats.total')} value={analytics.totalReturns} tone="neutral" />
              <StatCard label={t('returns.landing.stats.restocked')} value={analytics.restockedCount} tone="success" />
              <StatCard label={t('returns.landing.stats.damaged')} value={analytics.damagedCount} tone="critical" />
              <StatCard label={t('returns.landing.stats.mismatch')} value={analytics.mismatchCount} tone="warning" />
              <StatCard label={t('returns.landing.stats.expectedNotScanned')} value={analytics.expectedNotScannedCount} tone="warning" />
            </div>
          )}

          {analytics && analytics.unassignedPendingCount > 0 && (
            <LandingCallout
              testId="unassigned-callout"
              title={t('returns.landing.unassignedTitle', { count: analytics.unassignedPendingCount })}
              subtitle={t('returns.landing.unassignedSubtitle')}
              reviewLabel={t('returns.landing.unassignedReview')}
              onReview={reviewAction}
            />
          )}

          {awaitingScanCallout}

          <div className="card overflow-hidden" data-testid="sessions-table">
            <div className="px-4 py-3 border-b border-line text-small font-medium text-muted">
              {t('returns.landing.tableTitle', { count: total })}
            </div>
            <table className="w-full text-small">
              <thead>
                <tr className="text-caption text-muted text-start border-b border-line">
                  <th className="px-4 py-2 text-start font-medium">{t('returns.landing.col.session')}</th>
                  <th className="px-4 py-2 text-start font-medium">{t('returns.landing.col.openedBy')}</th>
                  <th className="px-4 py-2 text-start font-medium">{t('returns.landing.col.opened')}</th>
                  <th className="px-4 py-2 text-start font-medium">{t('returns.landing.col.status')}</th>
                  <th className="px-4 py-2 text-start font-medium">{t('returns.landing.col.pieces')}</th>
                  <th className="px-4 py-2 text-start font-medium">{t('returns.landing.col.dispositions')}</th>
                </tr>
              </thead>
              <tbody>
                {sessions.map(s => {
                  // 'open' resumes the live scan loop; 'closed' opens a read-only
                  // summary; 'abandoned' is inert — the Abandoned badge is the
                  // explanation, and its pieces already resurface via the
                  // unassigned-pending pool, so there's nothing to view here.
                  const clickable = s.status !== 'abandoned'
                  const onRowClick = s.status === 'open' ? () => onOpenSession(s.id)
                    : s.status === 'closed' ? () => onOpenSummary(s.id)
                    : undefined
                  return (
                  <tr
                    key={s.id}
                    className={cn('border-b border-line last:border-0', clickable && 'hover:bg-elevated cursor-pointer')}
                    onClick={onRowClick}
                  >
                    <td className="px-4 py-3 font-mono font-medium text-primary">{shortId(s.id)}</td>
                    <td className="px-4 py-3 text-muted">{s.opened_by ? t('returns.landing.operator') : '—'}</td>
                    <td className="px-4 py-3 text-muted">{fmtDate(s.opened_at)}</td>
                    <td className="px-4 py-3">
                      <Badge
                        tone={s.status === 'open' ? 'info' : s.status === 'abandoned' ? 'neutral' : 'success'}
                        label={t(`returns.landing.status.${s.status}`)}
                      />
                    </td>
                    <td className="px-4 py-3 font-mono text-primary">{s.piece_count}</td>
                    <td className="px-4 py-3 text-muted">
                      {s.status === 'open'
                        ? t('returns.landing.inProgress')
                        : dispositionSummary(s, t)}
                    </td>
                  </tr>
                  )
                })}
              </tbody>
            </table>
            <div className="flex items-center justify-between px-4 py-3">
              <span className="text-caption text-muted">
                {t('returns.landing.showing', {
                  from: page * PAGE_SIZE + 1,
                  to: Math.min((page + 1) * PAGE_SIZE, total),
                  total,
                })}
              </span>
              <div className="flex gap-1.5">
                <Button variant="tertiary" size="sm" disabled={page === 0} onClick={() => setPage(p => p - 1)} iconStart={ChevronLeft}>
                  {t('returns.landing.prev')}
                </Button>
                <Button
                  variant="tertiary" size="sm"
                  disabled={(page + 1) * PAGE_SIZE >= total}
                  onClick={() => setPage(p => p + 1)}
                  iconEnd={ChevronRight}
                >
                  {t('returns.landing.next')}
                </Button>
              </div>
            </div>
          </div>
        </>
      )}
    </div>
  )
}

function shortId(id: string): string {
  return 'RT-' + id.replace(/-/g, '').slice(0, 4).toUpperCase()
}

function dispositionSummary(s: LandingSession, t: (k: string, o?: Record<string, unknown>) => string): string {
  const parts: string[] = []
  if (s.restocked_count > 0) parts.push(t('returns.landing.dispositionRestocked', { count: s.restocked_count }))
  if (s.damaged_count > 0)   parts.push(t('returns.landing.dispositionDamaged',   { count: s.damaged_count }))
  if (s.mismatch_count > 0)  parts.push(t('returns.landing.dispositionMismatch',  { count: s.mismatch_count }))
  if ((s.linked_count ?? 0) > 0)       parts.push(t('returns.link.dispositionLinked', { count: s.linked_count }))
  if ((s.needs_review_count ?? 0) > 0) parts.push(t('returns.link.dispositionNeedsReview', { count: s.needs_review_count }))
  return parts.length > 0 ? parts.join(' · ') : t('returns.landing.status.abandoned') === s.status ? '' : '—'
}

// ── Open session — full-screen immersive ─────────────────────────────────────

type FlashState = 'idle' | 'success' | 'error'

function OpenSessionScreen({ sessionId, onExit, onStartNew }: {
  sessionId: string
  onExit: () => void
  onStartNew: (sessionId: string) => void
}) {
  const { t, i18n } = useTranslation()
  const role = getRoleFromToken()
  const canManage = role === 'owner' || role === 'manager'
  const { scanHelpers } = useCapabilities()

  const [detail, setDetail] = useState<SessionDetail | null>(null)
  const [loading, setLoading] = useState(true)
  const [flash, setFlash] = useState<FlashState>('idle')
  const [rejectedScan, setRejectedScan] = useState<string | null>(null)
  const [damageTarget, setDamageTarget] = useState<string | null>(null)
  // S5: an inline "Restock it anyway?" (buttons only — no field, so it never takes focus from the scan input).
  const [restockConfirm, setRestockConfirm] = useState<RestockConfirm | null>(null)
  const [damageReason, setDamageReason] = useState('')
  const [damageReasonError, setDamageReasonError] = useState(false)
  const [dispositioning, setDispositioning] = useState<string | null>(null)
  const [reprinting, setReprinting] = useState<string | null>(null)
  const [reprintErrors, setReprintErrors] = useState<Record<string, string>>({})
  const [showAbandonModal, setShowAbandonModal] = useState(false)
  // Bug 2: the Bosta-label confirm (see requestUnitAction).
  const [labelConfirm, setLabelConfirm] = useState<{ shipmentId: string; unit: ParcelUnit;
    action: 'sellable' | 'damaged'; total: number } | null>(null)
  const [abandoning, setAbandoning] = useState(false)
  const [closing, setClosing] = useState(false)
  const [closeSummary, setCloseSummary] = useState<CloseSummary | null>(null)
  const [error, setError] = useState<string | null>(null)

  const load = useCallback(async () => {
    try {
      const data = await api<SessionDetail>(`/returns/sessions/${sessionId}`)
      setDetail(data)
    } catch (e: unknown) {
      setError(errorText(e, t))
    } finally {
      setLoading(false)
    }
  }, [sessionId, t])

  useEffect(() => { load() }, [load])

  // SAFETY-CRITICAL scan input refocus (R1, approved by Marawan 2026-10-04): this screen's own
  // unconditional click-refocus is gone — useScanner's marked refocus replaces it (refocus on any
  // click for the screen's lifetime; focus back on the input after every scan / when its queue
  // drains, never while focusPaused and never out of another text field). The old one also pulled
  // focus out of the damage-reason field on every click; focusPaused below keeps it there.

  // SAFETY-CRITICAL — do not modify
  const triggerFlash = (s: 'success' | 'error') => {
    setFlash(s); setTimeout(() => setFlash('idle'), 600)
  }

  // SAFETY-CRITICAL scan handler (R1, approved by Marawan 2026-10-04): useScanner's onScan.
  // Whitespace stripped (all of it), the scan POSTed, the session reloaded after every scan, 422 →
  // the rejected-scan banner for 4 s, any other error → its message. useScanner queues scans that
  // arrive while one is in flight and runs them one at a time, in order (the input is never
  // disabled — no dropped keystrokes), clears the input on Enter and plays the beep (same tones);
  // the flash stays this screen's own (its marked trigger + overlay, unchanged).
  // Q2 (approved by Marawan 2026-10-05): exactly two lines changed — `meta` is read, and a phone
  // scan's body carries its relayEventId (only when present: a keyboard scan's body is unchanged).
  const onScan = useCallback(async (raw: string, meta?: ScanMeta): Promise<ScanOutcome> => {
    const cleaned = raw.replace(/\s+/g, '')
    if (!cleaned) return { success: false }
    setRejectedScan(null)
    try {
      await api(`/returns/sessions/${sessionId}/scan`, {
        method: 'POST', body: JSON.stringify(typeof meta?.relayEventId === 'string' ? { scan: cleaned, locationId: null, relayEventId: meta.relayEventId } : { scan: cleaned, locationId: null }),
      })
      triggerFlash('success')
      await load()
      return { success: true }
    } catch (e: unknown) {
      triggerFlash('error')
      const status = (e as { status?: number }).status
      if (status === 422) {
        setRejectedScan(cleaned)
        setTimeout(() => setRejectedScan(null), 4000)
      } else {
        setError(errorText(e, t))
      }
      return { success: false }
    }
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sessionId, load, t])

  // Q2 — phone scans: Scan returns is the tablet's scan target while a session is open; paused
  // (phone scans answered "Tablet busy") by the same flags that pause keyboard focus — the
  // damage-reason field, the abandon dialog. The phone's line is read after the reload this scan
  // triggered: "Received · #1047" / "Not expected" / the parcel's AWB / the rejection.
  const phone = usePhoneScanTarget({
    label: t('phone.target.returns', { ref: shortId(sessionId) }),
    describe: (code, o) => {
      if (!o.success) {
        return rejectedScan !== null ? t('returns.openSession.rejectedTitle') : (error ?? null)
      }
      if (detail?.lastScan?.kind === 'awb') {
        return `${t('returns.openSession.feedback.awbRecognised')} · ${detail.lastScan.code ?? code}`
      }
      if (detail?.lastScan?.kind === 'unpacked') {
        return t('returns.openSession.feedback.unpacked', { order: detail.lastScan.label ?? '' })
      }
      const newest = [...(detail?.items ?? [])].sort((a, b) =>
        String(b.scanned_at ?? '').localeCompare(String(a.scanned_at ?? '')))[0]
      if (newest?.unexpected) return t('phone.notExpected')
      return newest?.order_number ? t('phone.received', { order: newest.order_number }) : t('phone.receivedNoOrder')
    },
    paused: damageTarget !== null || showAbandonModal || labelConfirm !== null,
  })

  // A field or dialog owns focus while it's open: the damage-reason input, the abandon confirm, the Bosta-label confirm.
  const scanner = phone.attach(useScanner({ onScan: phone.wrap(onScan),
    focusPaused: damageTarget !== null || showAbandonModal || labelConfirm !== null }))
  const handleScan = scanner.handleScan

  // The damage-reason field holds focus while it's open: useScanner's click-refocus (marked)
  // pulls focus back to the scan input on ANY click, so the later-mounted reason field gets the
  // same click-refocus pattern — its listener attaches after the scanner's and so runs second and
  // wins (the AwbLinkDialog template, CLAUDE.md). Closing it hands focus back to the scan input
  // (focusPaused clears → useScanner refocuses).
  const damageRef = useRef<HTMLInputElement>(null)
  useEffect(() => {
    if (damageTarget === null) return
    const refocus = () => {
      if (document.activeElement !== damageRef.current) damageRef.current?.focus()
    }
    document.addEventListener('click', refocus)
    return () => document.removeEventListener('click', refocus)
  }, [damageTarget])

  const disposition = async (pieceId: string, verdict: 'restock' | 'damaged' | 'mismatch', reason?: string,
                             confirm = false) => {
    if (verdict === 'damaged' && !reason?.trim()) { setDamageReasonError(true); return }
    setDamageReasonError(false)
    setDispositioning(pieceId)
    try {
      await api(`/returns/sessions/${sessionId}/items/${pieceId}/disposition`, {
        method: 'POST',
        // No location: the backend restocks into the main warehouse (never a null location).
        // S5: `confirm` only on a confirmed restock — every other body is unchanged.
        body: JSON.stringify(confirm
          ? { disposition: verdict, reason: reason ?? null, confirm: true }
          : { disposition: verdict, reason: reason ?? null }),
      })
      playBeep(true)
      setDamageTarget(null); setDamageReason(''); setDamageReasonError(false)
      setRestockConfirm(null)
      await load()
    } catch (e: unknown) {
      playBeep(false)
      // S5: the backend asks for the confirm (e.g. the row's hint wasn't loaded yet) — show it instead of an error.
      if (e instanceof ApiError && e.body?.code === 'RESTOCK_CONFIRM_REQUIRED') {
        const r = e.body.details?.reason
        setRestockConfirm({ pieceId, reason: r === 'replacement_damaged' ? 'replacement_damaged' : 'outgoing_exchange_piece' })
        return
      }
      setError(errorText(e, t))
    } finally {
      setDispositioning(null)
    }
  }

  const reprint = async (pieceId: string) => {
    if (reprinting) return
    setReprinting(pieceId)
    setReprintErrors(prev => { const n = { ...prev }; delete n[pieceId]; return n })
    try { await printSessionPieceLabel(sessionId, pieceId) }
    catch (e: unknown) { setReprintErrors(prev => ({ ...prev, [pieceId]: errorText(e, t) })) }
    finally { setReprinting(null) }
  }

  // ── Step 5: courier-return parcels whose order Traced never tracked ──────────
  // Collapse override per parcel: true = collapsed by the user ("Leave it for now"),
  // false = expanded by the user. Default: newest incomplete parcel expanded.
  const [collapseOverride, setCollapseOverride] = useState<Record<string, boolean>>({})
  const [parcelBusy, setParcelBusy] = useState<string | null>(null)

  const parcelAction = async (shipmentId: string, action: 'mark-received' | 'undo-mark-received') => {
    if (parcelBusy) return
    setParcelBusy(shipmentId)
    try {
      await api(`/returns/sessions/${sessionId}/parcels/${shipmentId}/${action}`, { method: 'POST' })
      if (action === 'mark-received') playBeep(true)
      setCollapseOverride(prev => { const n = { ...prev }; delete n[shipmentId]; return n })
      await load()
    } catch (e: unknown) {
      playBeep(false)
      setError(errorText(e, t))
    } finally {
      setParcelBusy(null)
    }
  }

  // Bug 2 (2026-11-16): marking more units than Bosta's label lists, or a unit not on it, asks first — a confirmation,
  // never a block (labels can be wrong).
  const requestUnitAction = (parcel: Parcel, unit: ParcelUnit, action: 'sellable' | 'damaged' | 'undo') => {
    const label = parcel.bostaLabel
    if (action !== 'undo' && label) {
      const marked = (parcel.untrackedUnits ?? []).filter(u => u.intakeId != null).length
      if (unit.onLabel === false || marked >= label.total) {
        setLabelConfirm({ shipmentId: parcel.shipmentId, unit, action, total: label.total })
        return
      }
    }
    void unitAction(parcel.shipmentId, unit, action)
  }

  // Issue 1 — "Arrived" for one unit of an untracked order line on a parcel, and its undo.
  const unitAction = async (shipmentId: string, unit: ParcelUnit, action: 'sellable' | 'damaged' | 'undo') => {
    const key = `${unit.orderItemId}:${unit.unitNo}`
    if (itemBusy) return
    setItemBusy(key)
    try {
      await api(`/returns/sessions/${sessionId}/parcels/${shipmentId}/units/arrived${action === 'undo' ? '/undo' : ''}`, {
        method: 'POST',
        body: JSON.stringify(action === 'undo'
          ? { orderItemId: unit.orderItemId, unitNo: unit.unitNo }
          : { orderItemId: unit.orderItemId, unitNo: unit.unitNo, condition: action }),
      })
      if (action !== 'undo') playBeep(true)
      await load()
    } catch (e: unknown) {
      playBeep(false)
      setError(errorText(e, t))
    } finally {
      setItemBusy(null)
    }
  }

  // V247 — "this label is that unit": link an unexpected piece to an untracked unit of a parcel, and its undo.
  // Inline buttons only (no dialog, no text field) — nothing competes with the scan input for focus.
  const [linkBusy, setLinkBusy] = useState<string | null>(null)
  const [mismatchConfirm, setMismatchConfirm] = useState<string | null>(null)
  const linkUnit = async (pieceId: string, c: LinkCandidate, condition: 'sellable' | 'damaged' | null) => {
    if (linkBusy) return
    setLinkBusy(pieceId)
    try {
      await api(`/returns/sessions/${sessionId}/items/${pieceId}/link-unit`, {
        method: 'POST',
        body: JSON.stringify({ shipmentId: c.shipmentId, orderItemId: c.orderItemId, unitNo: c.unitNo,
          condition: c.intakeId ? null : condition }),
      })
      playBeep(true)
      setMismatchConfirm(null)
      await load()
    } catch (e: unknown) {
      playBeep(false)
      setError(errorText(e, t))
    } finally {
      setLinkBusy(null)
    }
  }
  const undoLink = async (pieceId: string) => {
    if (linkBusy) return
    setLinkBusy(pieceId)
    try {
      await api(`/returns/sessions/${sessionId}/items/${pieceId}/link-unit/undo`, { method: 'POST' })
      await load()
    } catch (e: unknown) {
      setError(errorText(e, t))
    } finally {
      setLinkBusy(null)
    }
  }

  // Step 6b — "Arrived" for an untracked request item (6a session endpoint), and its undo.
  const [itemBusy, setItemBusy] = useState<string | null>(null)
  const requestItemAction = async (itemId: string, action: 'sellable' | 'damaged' | 'undo') => {
    if (itemBusy) return
    setItemBusy(itemId)
    try {
      await api(`/returns/sessions/${sessionId}/request-items/${itemId}/arrived${action === 'undo' ? '/undo' : ''}`,
        { method: 'POST', ...(action === 'undo' ? {} : { body: JSON.stringify({ condition: action }) }) })
      await load()
    } catch (e: unknown) {
      setError(errorText(e, t))
    } finally {
      setItemBusy(null)
    }
  }

  const abandon = async () => {
    scanner.clearQueue()                       // nothing waiting may land on an abandoned session
    setAbandoning(true)
    try {
      await api(`/returns/sessions/${sessionId}`, { method: 'DELETE' })
      onExit()
    } catch (e: unknown) {
      setError(errorText(e, t))
    } finally {
      setAbandoning(false); setShowAbandonModal(false)
    }
  }

  const close = async () => {
    scanner.clearQueue()                       // nothing waiting may land on a closing session
    setClosing(true)
    try {
      const summary = await api<CloseSummary>(`/returns/sessions/${sessionId}/close`, { method: 'POST' })
      setCloseSummary(summary)
    } catch (e: unknown) {
      if (e instanceof ApiError && e.body.code === 'SESSION_CLOSE_BLOCKED') {
        await load() // refresh so the blocked callout reflects authoritative state
      } else {
        setError(errorText(e, t))
      }
    } finally {
      setClosing(false)
    }
  }

  const [startingNew, setStartingNew] = useState(false)
  const startNewSession = async () => {
    if (startingNew) return
    setStartingNew(true)
    try {
      const result = await api<{ sessionId: string }>('/returns/sessions', {
        method: 'POST', body: JSON.stringify({ note: null }),
      })
      // key={sessionId} at the root (Returns()) forces a full remount of this
      // component for the new session — no manual state reset needed here.
      onStartNew(result.sessionId)
    } catch (e: unknown) {
      setError(errorText(e, t))
      setStartingNew(false)
    }
  }

  // SAFETY-CRITICAL — flash overlay computation: do not modify
  const flashOverlay =
    flash === 'success' ? 'fixed inset-0 bg-success/20 pointer-events-none z-50 animate-flash' :
    flash === 'error'   ? 'fixed inset-0 bg-danger/20 pointer-events-none z-50 animate-flash' :
    'hidden'

  // V247 (Q2): only a LEGAL pending item (at return_pending_inspection) blocks closing — the backend's
  // BLOCKS_CLOSE_SQL. A pending unexpected item in any other state goes to a manager ('needs_review') at close.
  const pendingItems = detail?.items.filter(i => i.disposition === 'pending' && i.status === 'return_pending_inspection') ?? []
  const reviewOnClose = detail?.items.filter(i => i.disposition === 'pending' && i.status !== 'return_pending_inspection') ?? []
  const canClose = pendingItems.length === 0
  const unitLinks = detail?.unitLinks ?? []

  // Step 5 parcel view. Expected pieces / items already grouped under a parcel render
  // inside its card; anything left (older responses, plain piece scans) renders below.
  const parcels = detail?.parcels ?? []
  // V247: a linked label is shown merged into its unit's row on the parcel card, not as a row of its own.
  const mergedPieceIds = new Set(unitLinks.filter(l => parcels.some(pc => pc.shipmentId === l.shipmentId)).map(l => l.pieceId))
  const otherItems = (detail?.otherItems ?? detail?.items ?? []).filter(i => !(i.disposition === 'linked' && mergedPieceIds.has(i.piece_id)))
  const parcelExpectedIds = new Set(parcels.flatMap(pc => pc.expectedPieces.map(e => e.id)))
  const orphanExpected = (detail?.expectedPieces ?? []).filter(e => !parcelExpectedIds.has(e.id))
  const newestIncompleteId = parcels.find(pc => !pc.complete)?.shipmentId
  const scannedCount = detail?.items.length ?? 0

  // Existing rows, unchanged — rendered inside parcel cards and in the "other" list.
  const renderExpected = (p: ExpectedPiece) => (
          <div key={p.id} className="border border-line bg-elevated rounded-xl px-3.5 py-3 flex items-center gap-3.5" data-testid={`expected-${p.id}`}>
            <span className="w-2 h-2 rounded-full bg-info shrink-0" />
            <div className="flex-1 min-w-0">
              <p className="text-small font-semibold text-primary truncate">{p.product_title}</p>
              <p className="text-caption font-mono text-muted">{p.barcode}</p>
            </div>
            <Badge tone="info" label={t('returns.openSession.awaitingScan')} />
            <button
              title={t('returns.openSession.reprint')}
              onClick={() => reprint(p.id)}
              disabled={reprinting === p.id}
              className="border border-line rounded-lg p-1.5 text-muted hover:text-primary"
            >
              <Printer size={12} strokeWidth={2} />
            </button>
          </div>
        )

  const renderItem = (item: SessionItem) => {
          const isPending = item.disposition === 'pending'
          const isIllegal = isPending && item.status !== 'return_pending_inspection'
          if (item.disposition === 'linked' && mergedPieceIds.has(item.piece_id)) return null
          if (!isPending) {
            return <DispositionedItemRow key={item.id} item={item} link={unitLinks.find(l => l.pieceId === item.piece_id)} />
          }
          // V247: the untracked units this label could be — the link action comes first.
          const candidates = item.linkCandidates ?? []
          // S5 — D1: a damaged replacement → Damaged first, Restock asks; D2: the exchange's outgoing piece → a warning,
          // and Restock asks once the replacement was delivered.
          const defect = item.replacementDefect
          const outgoing = item.outgoingExchange
          const confirmReason: RestockConfirm['reason'] | null = defect ? 'replacement_damaged'
            : outgoing?.confirmRequired ? 'outgoing_exchange_piece' : null
          const restockButton = (
            <span key="restock" className="contents" data-testid={`restock-${item.piece_id}`}>
            <Button
              variant="secondary" size="sm"
              loading={dispositioning === item.piece_id}
              onClick={() => confirmReason
                ? setRestockConfirm({ pieceId: item.piece_id, reason: confirmReason })
                : disposition(item.piece_id, 'restock')}
            >
              {t('returns.openSession.restock')}
            </Button>
            </span>
          )
          const damageButton = (
            <span key="damage" className="contents" data-testid={`damage-${item.piece_id}`}>
            <Button
              variant="destructive" size="sm"
              onClick={() => {
                setRestockConfirm(null)
                setDamageTarget(item.piece_id)
                if (defect && !damageReason.trim()) setDamageReason(t('returns.grading.customerReportedDamaged'))
              }}
            >
              {t('returns.openSession.damage')}
            </Button>
            </span>
          )
          const confirming = restockConfirm?.pieceId === item.piece_id ? restockConfirm : null
          return (
            <div
              key={item.id}
              className={cn('border border-warning/30 bg-warning/5 rounded-xl px-3.5 py-3 flex items-center gap-3.5',
                (defect || outgoing || confirming) && 'flex-wrap')}
              data-testid={`item-${item.piece_id}`}
            >
              <span className="w-2 h-2 rounded-full bg-warning shrink-0 animate-pulse" />
              <div className="flex-1 min-w-0">
                <div className="flex items-center gap-2">
                  <p className="text-small font-semibold text-primary truncate">{item.product_title}</p>
                  {item.unexpected && <Badge tone="warning" label={t('returns.openSession.unexpected')} />}
                </div>
                <p className="text-caption font-mono text-muted">
                  {item.barcode}
                  {item.unexpected && !isIllegal && ` — ${t(item.on_scanned_awb
                    ? 'returns.openSession.notReportedReturning'
                    : 'returns.openSession.notOnManifest')}`}
                </p>
                {item.via_phone && <div className="mt-1"><ViaPhoneTag /></div>}
                {candidates.length > 0 && (
                  <LinkCandidates candidates={candidates} busy={linkBusy === item.piece_id}
                    onLink={(c, condition) => linkUnit(item.piece_id, c, condition)} testId={`link-${item.piece_id}`} />
                )}
                {mismatchConfirm === item.piece_id && candidates.length > 0 && (
                  <MismatchConfirm candidate={candidates[0]} busy={dispositioning === item.piece_id}
                    onConfirm={() => { setMismatchConfirm(null); void disposition(item.piece_id, 'mismatch') }}
                    onCancel={() => setMismatchConfirm(null)} />
                )}
              </div>
              <Badge tone="warning" label={t('returns.openSession.needsDecision')} />
              <div className="flex gap-1.5 shrink-0">
                {!isIllegal && (defect ? [damageButton, restockButton] : [restockButton, damageButton])}
                {/* Mismatch stays owner / manager (backend: 403 NEEDS_MANAGER); a worker grades
                    restock / damaged only — an item only a mismatch can settle waits for a manager. */}
                {canManage ? (
                  <Button
                    variant="tertiary" size="sm"
                    loading={dispositioning === item.piece_id}
                    // V247: when the label could be an untracked unit, "Not the real piece" asks first.
                    onClick={() => candidates.length > 0
                      ? setMismatchConfirm(item.piece_id)
                      : disposition(item.piece_id, 'mismatch')}
                  >
                    {t('returns.openSession.mismatch')}
                  </Button>
                ) : isIllegal && candidates.length === 0 && (
                  <span className="text-caption text-muted self-center" data-testid={`needs-manager-${item.piece_id}`}>
                    {t('returns.needsManager')}
                  </span>
                )}
                <button
                  title={t('returns.openSession.reprint')}
                  onClick={() => reprint(item.piece_id)}
                  disabled={reprinting === item.piece_id}
                  className="border border-line rounded-lg p-1.5 text-muted hover:text-primary"
                  data-testid={`reprint-${item.piece_id}`}
                >
                  <Printer size={12} strokeWidth={2} />
                </button>
              </div>

              {/* S5: full-width lines under the row (the row wraps only when it has one). */}
              {defect && (
                <p className="basis-full text-caption font-semibold text-critical-text" data-testid={`defect-note-${item.piece_id}`}>
                  {t('returns.grading.defectNote', { ref: defect.requestReference ?? '' })}
                </p>
              )}
              {outgoing && (
                <div className="basis-full flex gap-2 rounded-lg border border-critical/40 bg-critical/[0.06] px-3 py-2"
                     data-testid={`outgoing-${item.piece_id}`}>
                  <AlertTriangle size={14} strokeWidth={2} className="mt-0.5 shrink-0 text-critical-text" />
                  <div className="min-w-0">
                    <p className="text-small font-semibold text-critical-text">{t('returns.grading.outgoingTitle')}</p>
                    <p className="text-caption text-muted">
                      {t(!outgoing.confirmRequired ? 'returns.grading.outgoingNotDelivered'
                        : outgoing.courier === 'bosta' ? 'returns.grading.outgoingDelivered' : 'returns.grading.outgoingDeliveredCourier', {
                        order: outgoing.originalOrderNumber ?? '',
                        ref: outgoing.requestReference ? ` · ${outgoing.requestReference}` : '',
                      })}
                    </p>
                  </div>
                </div>
              )}
              {confirming && (
                <div className="basis-full rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 flex flex-wrap items-center gap-2"
                     data-testid={`restock-confirm-${item.piece_id}`}>
                  <span className="text-small text-primary">
                    {t(confirming.reason === 'replacement_damaged' ? 'returns.grading.confirmDamaged' : 'returns.grading.confirmOutgoing')}
                  </span>
                  <button className="btn-outline btn" disabled={dispositioning === item.piece_id}
                    onClick={() => { void disposition(item.piece_id, 'restock', undefined, true) }}
                    data-testid={`restock-confirm-yes-${item.piece_id}`}>
                    {t('returns.grading.restockAnyway')}
                  </button>
                  <button className="text-small text-muted hover:text-primary underline px-1"
                    onClick={() => setRestockConfirm(null)} data-testid={`restock-confirm-cancel-${item.piece_id}`}>
                    {t('common.cancel')}
                  </button>
                </div>
              )}
              {damageTarget === item.piece_id && (
                <div className="basis-full mt-2 pt-2.5 border-t border-warning/30 flex gap-2">
                  <input
                    ref={damageRef}
                    type="text"
                    value={damageReason}
                    onChange={e => { setDamageReason(e.target.value); setDamageReasonError(false) }}
                    placeholder={t('returns.openSession.damageReasonPlaceholder')}
                    className="input flex-1"
                    autoFocus
                    onKeyDown={e => { if (e.key === 'Enter') disposition(item.piece_id, 'damaged', damageReason) }}
                  />
                  <Button
                    variant="destructive" size="sm"
                    loading={dispositioning === item.piece_id}
                    onClick={() => disposition(item.piece_id, 'damaged', damageReason)}
                  >
                    {t('returns.pending.confirm')}
                  </Button>
                  <Button variant="tertiary" size="sm" onClick={() => { setDamageTarget(null); setDamageReason(''); setDamageReasonError(false) }}>
                    {t('common.cancel')}
                  </Button>
                </div>
              )}
              {damageReasonError && damageTarget === item.piece_id && (
                <p className="basis-full text-caption text-critical" data-testid="damage-reason-error">
                  {t('returns.openSession.damageReasonRequired')}
                </p>
              )}
              {reprintErrors[item.piece_id] && (
                <p className="basis-full text-caption text-critical">{reprintErrors[item.piece_id]}</p>
              )}
            </div>
          )
        }

  if (loading) {
    return (
      <div className="min-h-screen bg-base flex items-center justify-center">
        <Skeleton className="h-96 w-full max-w-2xl rounded-2xl" />
      </div>
    )
  }

  if (closeSummary) {
    return (
      <div className="min-h-screen bg-base flex items-center justify-center p-6" data-testid="close-summary">
        <SessionSummary
          variant="post-close"
          data={{
            sessionId: closeSummary.sessionId,
            pieceCount: closeSummary.pieceCount,
            restockedCount: closeSummary.restockedCount,
            damagedCount: closeSummary.damagedCount,
            mismatchCount: closeSummary.mismatchCount,
            linkedCount: closeSummary.linkedCount,
            needsReviewCount: closeSummary.needsReviewCount,
          }}
          onPrimaryAction={startNewSession}
          primaryActionLoading={startingNew}
          onBack={onExit}
        />
      </div>
    )
  }

  return (
    <div className="min-h-screen bg-base flex flex-col" data-testid="open-session-screen">
      {/* SAFETY-CRITICAL flash overlay — do not modify */}
      <div className={flashOverlay} />

      <PageTour tourId="scan_returns" />
      <div className="h-14 border-b border-line bg-surface flex items-center gap-3 px-5 shrink-0">
        <button onClick={onExit} aria-label={t('common.cancel')} className="text-muted hover:text-primary">
          <X size={18} strokeWidth={2} />
        </button>
        <div className="text-body font-semibold text-primary">
          {t('returns.openSession.title')} <span className="font-mono">{shortId(sessionId)}</span>
        </div>
        {detail && (
          <span className="text-small text-muted">
            {(() => {
              const started = formatSessionStart(detail.opened_at, i18n.language)
              return t(started.sameDay ? 'returns.openSession.startedAt' : 'returns.openSession.startedOn',
                { time: started.text })
            })()}
          </span>
        )}
        <div className="flex-1" />
        <TourHelpButton tourId="scan_returns" />
        {/* Phone as scanner — in the header flow, next to the header actions. */}
        <PhoneScanButton />
        {canManage && (
          <button
            onClick={() => setShowAbandonModal(true)}
            className="text-small font-semibold text-critical hover:text-critical/80"
            data-testid="abandon-link"
          >
            {t('returns.openSession.abandon')}
          </button>
        )}
      </div>

      <div className="px-5 py-3.5 border-b border-line bg-base flex items-center gap-2.5 shrink-0" data-tour-anchor="returns-scan">
        <ScanLine size={18} strokeWidth={2} className="text-trace-blue" />
        {/* SAFETY-CRITICAL scan input — ref, autoFocus, onKeyDown: do not modify. R1 (approved by
            Marawan 2026-10-04): useScanner's ref, never disabled while a scan is in flight. */}
        <input
          ref={scanner.inputRef}
          type="text"
          placeholder={t('returns.openSession.scanPlaceholder')}
          className="input-scan flex-1"
          aria-busy={scanner.scanning}
          onKeyDown={e => { if (e.key === 'Enter') handleScan((e.target as HTMLInputElement).value) }}
          autoFocus
          data-testid="scan-input"
        />
        <span className="text-caption text-muted hidden sm:inline">{t('returns.openSession.autoFocused')}</span>
      </div>

      {/* Review mode S7: click-to-scan chips (demo / review tenant only) — through handleScan. */}
      {scanHelpers && (
        <div className="px-5" data-testid="returns-scan-helpers">
          <ScanHelperChips context="returns" disabled={scanner.scanning} onScan={handleScan}
            refreshKey={detail?.lastScan ? `${detail.lastScan.kind}:${detail.lastScan.code}` : ''} />
        </div>
      )}

      {detail?.lastScan?.kind === 'unpacked' && (
        <div className="px-5 pt-3 flex" data-testid="scan-feedback">
          {/* D3: a piece of a parcel taken apart before the courier had it — back on the shelf, not a return. */}
          <div className="inline-flex items-center gap-2 px-3.5 py-2 rounded-full bg-warning/10 text-warning text-small font-medium"
            data-testid="scan-feedback-unpacked">
            <CheckCircle2 size={16} strokeWidth={2.2} className="shrink-0" />
            <span>
              {t('returns.openSession.feedback.unpacked', { order: detail.lastScan.label ?? '' })}
              {' · '}
              <bdi className="font-mono">{detail.lastScan.code}</bdi>
            </span>
          </div>
        </div>
      )}

      {detail?.lastScan && detail.lastScan.kind !== 'unpacked' && (
        <div className="px-5 pt-3 flex" data-testid="scan-feedback">
          <div className="inline-flex items-center gap-2 px-3.5 py-2 rounded-full bg-success/10 text-success text-small font-medium">
            <CheckCircle2 size={16} strokeWidth={2.2} className="shrink-0" />
            <span>
              {t(detail.lastScan.kind === 'piece' ? 'returns.openSession.feedback.itemScanned'
                : detail.lastScan.kind === 'awb' ? 'returns.openSession.feedback.awbRecognised'
                : 'returns.openSession.feedback.markedReceived')}
              {' · '}
              <bdi className="font-mono">
                {detail.lastScan.kind === 'piece' ? detail.lastScan.code : `AWB ${detail.lastScan.code}`}
              </bdi>
              {detail.lastScan.kind === 'piece' && detail.lastScan.label && ` ${detail.lastScan.label}`}
            </span>
          </div>
        </div>
      )}

      {error && (
        <div className="px-5 pt-3">
          <Alert tone="critical" title={error} />
        </div>
      )}

      <div className="flex-1 overflow-auto px-5 py-4 space-y-3 relative" data-testid="items-list">
        {detail && detail.items.length === 0 && parcels.length === 0 && orphanExpected.length === 0 && (
          <div className="h-full flex flex-col items-center justify-center gap-2 text-center">
            <ScanLine size={36} strokeWidth={1.75} className="text-muted" />
            <p className="text-body font-semibold text-primary">{t('returns.openSession.emptyTitle')}</p>
            <p className="text-small text-muted">{t('returns.openSession.emptySubtitle')}</p>
          </div>
        )}

        {parcels.map(parcel => (
          <ParcelCard
            key={parcel.shipmentId}
            parcel={parcel}
            expanded={collapseOverride[parcel.shipmentId] !== undefined
              ? !collapseOverride[parcel.shipmentId]
              : parcel.shipmentId === newestIncompleteId || (parcel.intakeOutcome === 'received_untracked' && parcel.markedInThisSession)
                // Issue 1: a parcel handled unit by unit stays open while this session marks its units
                || (parcel.untrackedUnits ?? []).some(u => u.markedInSession === sessionId)}
            onToggle={expand => setCollapseOverride(prev => ({ ...prev, [parcel.shipmentId]: !expand }))}
            busy={parcelBusy === parcel.shipmentId}
            onMarkReceived={() => parcelAction(parcel.shipmentId, 'mark-received')}
            onUndo={() => parcelAction(parcel.shipmentId, 'undo-mark-received')}
            itemBusy={itemBusy}
            onItemAction={requestItemAction}
            sessionId={sessionId}
            onUnitAction={(unit, action) => requestUnitAction(parcel, unit, action)}
            unitLinks={unitLinks}
            linkBusy={linkBusy}
            onUndoLink={undoLink}
            renderExpected={renderExpected}
            renderItem={renderItem}
          />
        ))}

        {orphanExpected.map(renderExpected)}
        {otherItems.map(renderItem)}

        {rejectedScan && (
          <div
            className="sticky bottom-2 mx-auto max-w-sm bg-critical/10 border border-critical/30 rounded-xl px-3.5 py-3 flex items-center gap-2.5 shadow-e3"
            data-testid="rejected-scan-toast"
          >
            <XCircle size={18} strokeWidth={2} className="text-critical shrink-0" />
            <div>
              <p className="text-small font-semibold text-critical">{t('returns.openSession.rejectedTitle')}</p>
              <p className="text-caption font-mono text-muted">
                {t('returns.openSession.rejectedBody', { scan: rejectedScan })}
              </p>
            </div>
          </div>
        )}
      </div>

      <div className="px-5 py-3.5 border-t border-line bg-surface shrink-0 flex flex-col gap-2">
        {/* Q2 — informational: how many of this session's scans came from a paired phone. */}
        {!!detail?.phoneScanCount && (
          <p className="flex items-center justify-center gap-1.5 text-caption text-info" data-testid="returns-phone-scan-count">
            <Smartphone size={13} />
            {t('phone.returnsPhoneScans', { count: detail.phoneScanCount })}
          </p>
        )}
        {detail && (parcels.length > 0 || scannedCount > 0) && (
          <p className="text-caption text-muted text-center" data-testid="session-footer-summary">
            {canClose
              ? [
                  parcels.length > 0 ? t('returns.openSession.footer.parcels', { count: parcels.length }) : null,
                  scannedCount > 0 ? t('returns.openSession.footer.itemsScanned', { count: scannedCount }) : null,
                  // V247: an unexpected row still waiting for a decision doesn't block Close, but it isn't "nothing left".
                  reviewOnClose.length > 0
                    ? t('returns.link.needsDecisionCount', { count: reviewOnClose.length })
                    : t('returns.openSession.footer.nothingLeft'),
                ].filter(Boolean).join(' · ')
              : t('returns.openSession.footer.blocked')}
          </p>
        )}
        {canClose && reviewOnClose.length > 0 && (
          <p className="text-caption text-muted text-center" data-testid="close-review-note">
            {t('returns.link.reviewOnClose', { count: reviewOnClose.length })}
          </p>
        )}
        {!canClose && (
          <div className="bg-warning/10 border border-warning/30 rounded-lg px-3 py-2.5 text-small text-warning" data-testid="close-blocked-callout">
            <b>{t('returns.openSession.closeBlockedTitle')}</b> —{' '}
            {t('returns.openSession.closeBlockedBody', {
              count: pendingItems.length,
              list: pendingItems.map(i => `${i.barcode} (${i.product_title})`).join(', '),
            })}
          </div>
        )}
        {/* raw <button> — Button doesn't spread data-testid */}
        <button
          className="btn-brand w-full justify-center"
          disabled={!canClose || closing}
          onClick={close}
          data-testid="close-session-button"
          data-tour-anchor="returns-close"
        >
          {closing && <Spinner size={16} />}
          {t('returns.openSession.close')}
        </button>
      </div>

      {labelConfirm && (
        <Modal onClose={() => setLabelConfirm(null)} title={t('returns.openSession.parcel.label.confirmTitle')}>
          <div className="space-y-4" data-testid="label-confirm">
            <p className="text-small text-primary">
              {t('returns.openSession.parcel.label.confirmBody', { count: labelConfirm.total })}
            </p>
            <div className="flex gap-2 justify-end">
              <Button variant="tertiary" onClick={() => setLabelConfirm(null)}>{t('common.cancel')}</Button>
              <button className="btn-brand" data-testid="label-confirm-yes" onClick={() => {
                const c = labelConfirm
                setLabelConfirm(null)
                void unitAction(c.shipmentId, c.unit, c.action)
              }}>{t('returns.openSession.parcel.label.confirmYes')}</button>
            </div>
          </div>
        </Modal>
      )}

      {showAbandonModal && (
        <Modal onClose={() => setShowAbandonModal(false)} title={t('returns.openSession.abandonConfirmTitle')}>
          <div className="space-y-4">
            <p className="text-small text-muted">
              {detail && detail.items.length > 0
                ? t('returns.openSession.abandonConfirmBodyWithItems', { count: detail.items.length })
                : t('returns.openSession.abandonConfirmBodyEmpty')}
            </p>
            <div className="flex gap-2 justify-end">
              <Button variant="tertiary" onClick={() => setShowAbandonModal(false)}>{t('common.cancel')}</Button>
              {/* raw <button> — Button doesn't spread data-testid */}
              <button className="btn-danger" disabled={abandoning} onClick={abandon} data-testid="confirm-abandon">
                {abandoning && <Spinner size={16} />}
                {t('returns.openSession.abandonConfirmButton')}
              </button>
            </div>
          </div>
        </Modal>
      )}
    </div>
  )
}

// ── Parcel card (Step 5) — one per AWB scanned into the open session. Items inside
// render through the SAME row renderers as before (renderItem / renderExpected), so the
// restock / damaged / mismatch and reprint controls are the existing ones, unchanged. ──

function ParcelCard({ parcel, expanded, onToggle, busy, onMarkReceived, onUndo, renderExpected, renderItem,
  itemBusy = null, onItemAction, sessionId, onUnitAction, unitLinks = [], linkBusy = null, onUndoLink }: {
  parcel: Parcel
  expanded: boolean
  onToggle: (expand: boolean) => void
  busy: boolean
  onMarkReceived: () => void
  onUndo: () => void
  renderExpected: (p: ExpectedPiece) => React.ReactNode
  renderItem: (item: SessionItem) => React.ReactNode
  itemBusy?: string | null
  onItemAction?: (itemId: string, action: 'sellable' | 'damaged' | 'undo') => void
  sessionId?: string
  onUnitAction?: (unit: ParcelUnit, action: 'sellable' | 'damaged' | 'undo') => void
  /** V247: this session's unit links — a linked unit's row shows its label (the merged row). */
  unitLinks?: UnitLink[]
  linkBusy?: string | null
  onUndoLink?: (pieceId: string) => void
}) {
  const { t, i18n } = useTranslation()
  const linkOf = (u: ParcelUnit) => u.intakeId ? unitLinks.find(l => l.intakeId === u.intakeId) : undefined
  const lang = i18n.language
  const isAr = lang === 'ar'
  const received = parcel.intakeOutcome === 'received_untracked'
  // Step 6b: the untracked items of the request this parcel carries — each gets its own Arrived
  // action, so a request-linked parcel is never marked received as a whole.
  const untrackedItems = (parcel.requestItems ?? []).filter(ri => !ri.tracked)
  const untrackedArrived = untrackedItems.filter(ri => ri.arrivedCondition != null).length
  // Issue 1: the order's untracked lines, one row per unit — partial returns are normal (handled
  // once one unit is marked; unmarked units didn't come back).
  const units = parcel.untrackedUnits ?? []
  const unitsIn = units.filter(u => u.intakeId != null).length
  const rts = !!parcel.returnedToSender
  const untrackedOpen = (parcel.leg === 'return' || rts) && !parcel.tracked && !parcel.intakeOutcome
    && untrackedItems.length === 0 && units.length === 0
  const awaiting = parcel.expectedPieces.length
  // A dashboard exchange whose returning item we can't name: never guessed — the worker scans what is in the parcel.
  const exchangeUnknown = !!parcel.exchange && !parcel.exchange.tracedRequest && !parcel.exchange.inboundKnown
  const nothingToScan = parcel.tracked && awaiting === 0 && parcel.scannedItems.length === 0 && !parcel.intakeOutcome
    && untrackedItems.length === 0 && units.length === 0
  const label = parcel.bostaLabel ?? null
  const shownCounts = {
    // Bug 2: an untracked units parcel expects what Bosta's label lists when it reads (never itemsCount).
    expected: parcel.counts.expected + untrackedItems.length + (units.length > 0 && label ? label.total : units.length),
    scanned: parcel.counts.scanned + untrackedArrived + unitsIn,
  }
  // Bug 3: a tracked parcel no request holds — the order's pieces are only the most that could come back.
  const upTo = parcel.tracked && !parcel.requestReference && !parcel.itemsRequestId && units.length === 0
    && untrackedItems.length === 0
  const requestReference = parcel.requestReference ?? parcel.itemsRequestReference ?? null

  const pill: { tone: 'success' | 'warning' | 'neutral'; label: string } | null =
    received ? { tone: 'neutral', label: t('returns.openSession.parcel.receivedNotTracked') }
    : untrackedOpen ? { tone: 'neutral', label: t('returns.openSession.parcel.notTracked') }
    : units.length > 0 ? (shownCounts.scanned === shownCounts.expected
        ? { tone: 'success', label: t('returns.openSession.parcel.units.allIn', { count: shownCounts.expected }) }
        : { tone: parcel.complete ? 'neutral' : 'warning', label: t('returns.openSession.parcel.units.progress',
            { scanned: shownCounts.scanned, count: shownCounts.expected }) })
    : parcel.complete ? { tone: 'success', label: expanded
        ? t('returns.openSession.parcel.allIn', { count: shownCounts.scanned })
        : t('returns.openSession.parcel.allInShort') }
    : shownCounts.expected > 0 ? { tone: 'warning', label: t(upTo ? 'returns.openSession.parcel.upTo'
        : 'returns.openSession.parcel.progress', { scanned: shownCounts.scanned, count: shownCounts.expected }) }
    : null

  const order = parcel.orderNumber ?? '—'
  // Order numbers / Latin names inside translated sentences: Unicode first-strong isolate so
  // "#1052" doesn't flip to "1052#" in RTL (<bdi> can't be used inside an i18n string).
  const isolatedOrder = `\u2068${order}\u2069`
  const bostaDescription = parcel.bosta
    ? (isAr && parcel.bosta.descriptionAr ? parcel.bosta.descriptionAr : parcel.bosta.description)
    : null
  const bostaIsEnglishInAr = isAr && !!parcel.bosta && !parcel.bosta.descriptionAr
  const returnedAt = parcel.returnedAt
    ? new Date(parcel.returnedAt).toLocaleDateString(lang, { day: 'numeric', month: 'short' })
    : '—'

  if (!expanded) {
    const dispositions = Array.from(new Set(parcel.scannedItems.map(i => i.disposition)))
      .filter(d => d !== 'pending')
      .map(d => t(d === 'restocked' ? 'returns.openSession.parcel.dispRestocked'
        : d === 'damaged' ? 'returns.openSession.parcel.dispDamaged' : 'returns.openSession.parcel.dispMismatch'))
    const summary = units.length > 0
      ? t('returns.openSession.parcel.units.collapsed', { order: isolatedOrder, scanned: shownCounts.scanned, count: shownCounts.expected })
      : !parcel.tracked
      ? t('returns.openSession.parcel.collapsedNotTracked', { order: isolatedOrder })
      : [t('returns.openSession.parcel.collapsedItems', { order: isolatedOrder, count: shownCounts.expected }), ...dispositions].join(' · ')
    return (
      <button
        type="button"
        onClick={() => onToggle(true)}
        aria-expanded={false}
        aria-label={t('returns.openSession.parcel.expand')}
        className="card w-full text-start px-5 py-3.5 flex items-center gap-4 hover:border-trace-blue/40"
        data-testid={`parcel-collapsed-${parcel.awb}`}
      >
        <span className={cn('w-9 h-9 rounded-lg flex items-center justify-center shrink-0',
          parcel.complete && !received ? 'bg-success/10 text-success' : 'bg-elevated text-muted')}>
          {parcel.complete && !received ? <CheckCircle2 size={18} strokeWidth={2.2} /> : <Package size={18} strokeWidth={1.8} />}
        </span>
        <bdi className="font-mono text-body font-semibold text-primary w-52 shrink-0">AWB {parcel.awb}</bdi>
        <span className="text-small text-muted flex-1 min-w-0 truncate">{summary}</span>
        {pill && <Badge tone={pill.tone} label={pill.label} />}
      </button>
    )
  }

  return (
    <section className="card overflow-hidden" data-testid={`parcel-card-${parcel.awb}`}>
      <div className="px-5 py-4 flex flex-wrap items-center gap-x-6 gap-y-3">
        <span className={cn('w-11 h-11 rounded-lg flex items-center justify-center shrink-0',
          received || untrackedOpen ? 'bg-elevated text-muted'
            : parcel.complete ? 'bg-success/10 text-success' : 'bg-trace-blue/10 text-trace-blue')}>
          {parcel.complete && !received ? <CheckCircle2 size={22} strokeWidth={2.2} /> : <Package size={22} strokeWidth={1.8} />}
        </span>
        <div className="flex flex-col gap-0.5 w-56 shrink-0">
          <span className="text-caption font-semibold uppercase tracking-wider text-muted">
            {parcel.exchange ? t('returns.openSession.parcel.exchange')
              : parcel.leg === 'return' ? t('returns.openSession.parcel.courierReturn') : t('returns.openSession.parcel.returnToSender')}
          </span>
          <bdi className="font-mono text-body-lg font-semibold text-primary">AWB {parcel.awb}</bdi>
        </div>
        <div className="flex gap-8 flex-1 min-w-0">
          <ParcelFact label={t('returns.openSession.parcel.order')} value={<bdi>{order}</bdi>} />
          {parcel.exchange?.inboundKnown && (
            <ParcelFact label={t('returns.openSession.parcel.exchangeBack')}
              value={<bdi data-testid="parcel-exchange-inbound">
                {[parcel.exchange.inboundProductTitle, parcel.exchange.inboundVariantTitle].filter(Boolean).join(' · ')}
              </bdi>} />
          )}
          {parcel.carrier != null && (
            <ParcelFact label={t('returns.openSession.parcel.carrier')}
              value={<bdi data-testid="parcel-carrier">{parcel.carrier || t('pickups.anotherCourier')}</bdi>} />
          )}
          {requestReference && (
            <ParcelFact label={t('returns.openSession.parcel.request')}
              value={<bdi className="font-mono" data-testid="parcel-request">{requestReference}</bdi>} />
          )}
          {parcel.customerShortName && (
            <ParcelFact label={t('returns.openSession.parcel.customer')} value={<bdi>{parcel.customerShortName}</bdi>} />
          )}
          <ParcelFact label={t('returns.openSession.parcel.backAtWarehouse')} value={returnedAt} />
        </div>
        {pill && <span data-testid="parcel-pill"><Badge tone={pill.tone} label={pill.label} /></span>}
      </div>

      {rts && parcel.bosta?.state && !received && (
        <div className="px-5 py-3 bg-elevated border-t border-line flex gap-4 items-baseline" data-testid="parcel-bosta-status">
          <span className="text-caption font-semibold uppercase tracking-wider text-muted whitespace-nowrap">
            {t('returns.openSession.parcel.units.bostaStatus')}
          </span>
          <span className="text-small text-primary">
            <bdi dir="ltr">{parcel.bosta.state}</bdi>
            {parcel.bosta.rtoSince && <> · {t('returns.openSession.parcel.units.rtoSince', {
              date: new Date(parcel.bosta.rtoSince).toLocaleDateString(lang, { day: 'numeric', month: 'short' }) })}</>}
          </span>
        </div>
      )}

      {bostaDescription && !received && (
        <div className="px-5 py-3 bg-elevated border-t border-line flex gap-4 items-baseline">
          <span className="text-caption font-semibold uppercase tracking-wider text-muted whitespace-nowrap">
            {t('returns.openSession.parcel.bostaNote')}
          </span>
          <span className="text-small text-primary" data-testid="parcel-bosta-note">
            {label
              ? <>
                  <span className="font-semibold" data-testid="parcel-bosta-label">
                    {t('returns.openSession.parcel.label.items', { count: label.total })}
                  </span>
                  {' — '}
                  <bdi dir={bostaIsEnglishInAr ? 'ltr' : undefined}>{bostaDescription}</bdi>
                </>
              : parcel.bosta?.itemsCount != null
              ? <>
                  {/* description interpolated as '' then rendered in <bdi> — the key ends with it */}
                  {t('returns.openSession.bostaSays', { count: parcel.bosta.itemsCount, description: '' })}
                  <bdi dir={bostaIsEnglishInAr ? 'ltr' : undefined}>{bostaDescription}</bdi>
                </>
              : <bdi dir={bostaIsEnglishInAr ? 'ltr' : undefined}>{bostaDescription}</bdi>}
          </span>
        </div>
      )}

      {exchangeUnknown && !parcel.complete && !received && (
        <div className="px-5 py-3 border-t border-line flex gap-3 items-start" data-testid="parcel-exchange-unknown">
          <AlertTriangle size={18} strokeWidth={2} className="text-warning shrink-0 mt-0.5" />
          <p className="text-small text-primary leading-relaxed">
            {parcel.exchange?.originalOrderNumber
              ? t('returns.openSession.parcel.exchangeUnknown', { order: `\u2068${parcel.exchange.originalOrderNumber}\u2069` })
              : t('returns.openSession.parcel.exchangeUnknownNoOrder')}
          </p>
        </div>
      )}

      {received ? (
        <div className="px-5 py-4 border-t border-line flex items-center gap-4" data-testid="parcel-received-untracked">
          <div className="flex flex-col gap-1 flex-1">
            <p className="text-small text-primary">
              {parcel.markedBy
                ? <Trans i18nKey="returns.openSession.parcel.markedBy"
                    values={{ name: parcel.markedBy, time: parcel.markedAt ? new Date(parcel.markedAt).toLocaleTimeString(lang, { hour: 'numeric', minute: '2-digit' }) : '' }}
                    components={{ b: <b /> }} />
                : t('returns.openSession.parcel.markedBySystem', { time: parcel.markedAt ? new Date(parcel.markedAt).toLocaleTimeString(lang, { hour: 'numeric', minute: '2-digit' }) : '' })}
            </p>
            <p className="text-small text-muted leading-relaxed">{t('returns.openSession.parcel.markedBody')}</p>
          </div>
          {parcel.markedInThisSession && (
            <button className="btn-outline btn" disabled={busy} onClick={onUndo} data-testid="parcel-undo">
              {busy && <Spinner size={16} />}
              {t('returns.openSession.parcel.undo')}
            </button>
          )}
        </div>
      ) : untrackedOpen ? (
        <div className="px-5 py-5 border-t border-line flex flex-col gap-4" data-testid="parcel-untracked">
          <div className="flex gap-3.5 p-4 rounded-xl bg-warning/5 border border-warning/30">
            <AlertTriangle size={20} strokeWidth={2} className="text-warning shrink-0 mt-0.5" />
            <div className="flex flex-col gap-2">
              <p className="text-body font-semibold text-warning">{t('returns.openSession.parcel.notTrackedTitle')}</p>
              <p className="text-small text-primary leading-relaxed">{t('returns.openSession.parcel.notTrackedBody')}</p>
              <p className="text-small text-primary leading-relaxed font-semibold">{t('returns.openSession.parcel.notTrackedWarning')}</p>
            </div>
          </div>
          <div className="flex flex-wrap items-center gap-3">
            {/* raw <button>s — Button doesn't spread data-testid */}
            <button className="btn-brand" disabled={busy} onClick={onMarkReceived} data-testid="parcel-mark-received">
              {busy && <Spinner size={16} />}
              {t('returns.openSession.parcel.markReceived')}
            </button>
            <button className="btn-outline btn" onClick={() => onToggle(false)} data-testid="parcel-leave">
              {t('returns.openSession.parcel.leaveForNow')}
            </button>
            <span className="text-caption text-muted">{t('returns.openSession.parcel.leaveHint')}</span>
          </div>
        </div>
      ) : nothingToScan ? (
        exchangeUnknown ? null : (
          <div className="px-5 py-4 border-t border-line text-small text-muted" data-testid="parcel-nothing-to-scan">
            {t('returns.openSession.parcel.forwardNothing')}
          </div>
        )
      ) : (
        <div className="border-t border-line">
          <div className="px-5 py-3 flex items-center gap-4">
            <span className="text-small font-semibold text-primary">{t('returns.openSession.parcel.itemsOnOrder')}</span>
            <span className="flex-1" />
            <span className="text-caption text-muted">
              {awaiting > 0 ? t('returns.openSession.parcel.scanHint')
                : units.length > 0 && unitsIn < units.length ? t('returns.openSession.parcel.units.hint')
                : parcel.complete ? t('returns.openSession.parcel.allDecided') : null}
            </span>
          </div>
          <div className="px-5 pb-4 space-y-2.5">
            {parcel.scannedItems.map(i => label
              ? <LabelMark key={`s-${i.id}`} on={!!(i as SessionItem & { onLabel?: boolean }).onLabel}>{renderItem(i)}</LabelMark>
              : renderItem(i))}
            {parcel.expectedPieces.map(p => label
              ? <LabelMark key={`e-${p.id}`} on={!!(p as ExpectedPiece & { onLabel?: boolean }).onLabel}>{renderExpected(p)}</LabelMark>
              : renderExpected(p))}
            {untrackedItems.map(ri => (
              <UntrackedItemRow key={ri.id} item={ri} busy={itemBusy === ri.id}
                onAction={action => onItemAction?.(ri.id, action)} />
            ))}
            {(label ? units.filter(u => u.onLabel) : units).map(u => (
              <UntrackedUnitRow key={`${u.orderItemId}:${u.unitNo}`} unit={u}
                busy={itemBusy === `${u.orderItemId}:${u.unitNo}`}
                canUndo={!!sessionId && u.markedInSession === sessionId}
                onAction={action => onUnitAction?.(u, action)}
                link={linkOf(u)} linkBusy={!!linkBusy && linkBusy === linkOf(u)?.pieceId} onUndoLink={onUndoLink} />
            ))}
            {label && units.some(u => !u.onLabel) && (
              <details className="group" data-testid="parcel-units-off-label"
                open={units.some(u => !u.onLabel && u.intakeId != null)}>
                <summary className="cursor-pointer text-small font-semibold text-muted py-1.5">
                  {t('returns.openSession.parcel.label.notOnLabel', { count: units.filter(u => !u.onLabel).length })}
                </summary>
                <div className="space-y-2.5 pt-2">
                  {units.filter(u => !u.onLabel).map(u => (
                    <UntrackedUnitRow key={`${u.orderItemId}:${u.unitNo}`} unit={u}
                      busy={itemBusy === `${u.orderItemId}:${u.unitNo}`}
                      canUndo={!!sessionId && u.markedInSession === sessionId}
                      onAction={action => onUnitAction?.(u, action)}
                      link={linkOf(u)} linkBusy={!!linkBusy && linkBusy === linkOf(u)?.pieceId} onUndoLink={onUndoLink} />
                  ))}
                </div>
              </details>
            )}
          </div>
          {units.length > 0 && unitsIn < units.length && (
            <div className="px-5 pb-4 flex flex-col gap-3" data-testid="parcel-units-info">
              <div className="flex gap-3.5 p-4 rounded-xl bg-warning/5 border border-warning/30">
                <AlertTriangle size={20} strokeWidth={2} className="text-warning shrink-0 mt-0.5" />
                <div className="flex flex-col gap-2">
                  <p className="text-body font-semibold text-warning">
                    {t(rts ? 'returns.openSession.parcel.units.rtsTitle' : 'returns.openSession.parcel.notTrackedTitle')}
                  </p>
                  <p className="text-small text-primary leading-relaxed">
                    {t(rts ? 'returns.openSession.parcel.units.rtsBody'
                      : parcel.tracked ? 'returns.openSession.parcel.units.bodyMixed' : 'returns.openSession.parcel.units.body')}
                  </p>
                  <p className="text-small text-primary leading-relaxed font-semibold">{t('returns.openSession.parcel.units.warning')}</p>
                </div>
              </div>
              {parcel.canMarkReceived && (
                <div className="flex flex-wrap items-center gap-3" data-testid="parcel-units-fallback">
                  <span className="text-small font-semibold text-primary">{t('returns.openSession.parcel.units.mismatch')}</span>
                  <button className="btn-outline btn" disabled={busy} onClick={onMarkReceived} data-testid="parcel-mark-received">
                    {busy && <Spinner size={16} />}
                    {t('returns.openSession.parcel.markReceived')}
                  </button>
                  <span className="text-caption text-muted">{t('returns.openSession.parcel.units.mismatchHint')}</span>
                </div>
              )}
            </div>
          )}
        </div>
      )}
    </section>
  )
}

/**
 * Step 6b — an untracked request item on a parcel card: no label to scan, so the worker marks
 * it Arrived as sellable or damaged (the 6a session endpoint). Afterwards: the outcome + Undo.
 */
function UntrackedItemRow({ item, busy, onAction }: {
  item: ParcelRequestItem
  busy: boolean
  onAction: (action: 'sellable' | 'damaged' | 'undo') => void
}) {
  const { t } = useTranslation()
  const arrived = item.arrivedCondition != null
  return (
    <div className="border border-line rounded-xl px-3.5 py-3 flex flex-wrap items-center gap-3" data-testid={`untracked-item-${item.id}`}>
      <span className={cn('w-2 h-2 rounded-full shrink-0', arrived ? 'bg-success' : 'bg-info')} />
      <div className="flex-1 min-w-0">
        <p className="text-small font-semibold text-primary truncate"><bdi>{item.productTitle}</bdi></p>
        <p className="text-caption text-muted truncate">
          {item.variantTitle && <><bdi>{item.variantTitle}</bdi> · </>}
          {t('returns.openSession.parcel.untracked.notTracked')}
        </p>
      </div>
      {arrived ? (
        <>
          <span data-testid="untracked-outcome">
            <Badge tone={item.arrivedCondition === 'damaged' ? 'critical' : 'info'}
              label={t(item.arrivedCondition === 'damaged'
                ? 'returns.openSession.parcel.untracked.arrivedDamaged'
                : 'returns.openSession.parcel.untracked.arrivedToReceive')} />
          </span>
          <button className="btn-outline btn" disabled={busy} onClick={() => onAction('undo')} data-testid="untracked-undo">
            {busy && <Spinner size={16} />}
            {t('returns.openSession.parcel.untracked.undo')}
          </button>
        </>
      ) : item.itemStatus === 'awaiting' ? (
        <div className="flex gap-2">
          {/* raw <button>s — Button doesn't spread data-testid */}
          <button className="btn-brand" disabled={busy} onClick={() => onAction('sellable')} data-testid="untracked-arrived-sellable">
            {busy && <Spinner size={16} />}
            {t('returns.openSession.parcel.untracked.arrivedSellable')}
          </button>
          <button className="btn-outline btn" disabled={busy} onClick={() => onAction('damaged')} data-testid="untracked-arrived-damaged">
            {t('returns.openSession.parcel.untracked.arrivedDamagedAction')}
          </button>
        </div>
      ) : null}
    </div>
  )
}

/**
 * Issue 1 — one unit of an untracked order line on a parcel card (no request): no label to scan,
 * so the worker marks it "Arrived · sellable / damaged". Afterwards: the outcome + Undo (a mark made
 * in this session only). Unmarked units simply didn't come back.
 */
function UntrackedUnitRow({ unit, busy, canUndo, onAction, link, linkBusy = false, onUndoLink }: {
  unit: ParcelUnit
  busy: boolean
  canUndo: boolean
  onAction: (action: 'sellable' | 'damaged' | 'undo') => void
  /** V247: the scanned label this unit is (the merged row) — its own Undo replaces the unit's. */
  link?: UnitLink
  linkBusy?: boolean
  onUndoLink?: (pieceId: string) => void
}) {
  const { t } = useTranslation()
  const arrived = unit.intakeId != null
  const id = `${unit.orderItemId}-${unit.unitNo}`
  return (
    <div className="border border-line rounded-xl px-3.5 py-3 flex flex-wrap items-center gap-3" data-testid={`untracked-unit-${id}`}>
      <span className={cn('w-2 h-2 rounded-full shrink-0', arrived ? 'bg-success' : 'bg-info')} />
      <div className="flex-1 min-w-0">
        <p className="text-small font-semibold text-primary truncate"><bdi>{unit.productTitle ?? '—'}</bdi></p>
        <p className="text-caption text-muted truncate flex items-center gap-2">
          <span>
            {unit.variantTitle && <><bdi>{unit.variantTitle}</bdi> · </>}
            {t('returns.openSession.parcel.units.unitOf', { unit: unit.unitNo, count: unit.units })}
            {' · '}{t('returns.openSession.parcel.untracked.notTracked')}
          </span>
          {arrived && unit.viaPhone && <ViaPhoneTag />}
        </p>
        {link && (
          <p className="text-caption text-primary flex items-center gap-1.5" data-testid="untracked-unit-linked">
            <Link2 size={13} strokeWidth={2} className="text-trace-blue shrink-0" />
            {t('returns.link.linkedTo', { code: link.pieceCode })}
          </p>
        )}
        {link?.shopifyMayBeLow && <ShopifyMayBeLowNote />}
        {unit.onLabel && (
          <p className="text-caption font-semibold text-trace-blue" data-testid="untracked-unit-on-label">
            {t('returns.openSession.parcel.label.onLabel', { count: unit.labelQuantity ?? 1 })}
          </p>
        )}
      </div>
      {arrived ? (
        <>
          <span data-testid="untracked-unit-outcome">
            <Badge tone={unit.condition === 'damaged' ? 'critical' : link ? 'success' : 'info'}
              label={t(unit.condition === 'damaged'
                ? 'returns.openSession.parcel.untracked.arrivedDamaged'
                : link ? 'returns.link.inStock' : 'returns.openSession.parcel.untracked.arrivedToReceive')} />
          </span>
          {link ? link.canUndo && (
            <button className="btn-outline btn" disabled={linkBusy} onClick={() => onUndoLink?.(link.pieceId)} data-testid="untracked-unit-undo-link">
              {linkBusy && <Spinner size={16} />}
              {t('returns.link.undo')}
            </button>
          ) : canUndo && (
            <button className="btn-outline btn" disabled={busy} onClick={() => onAction('undo')} data-testid="untracked-unit-undo">
              {busy && <Spinner size={16} />}
              {t('returns.openSession.parcel.untracked.undo')}
            </button>
          )}
        </>
      ) : (
        <div className="flex gap-2">
          {/* raw <button>s — Button doesn't spread data-testid */}
          <button className="btn-brand" disabled={busy} onClick={() => onAction('sellable')} data-testid="untracked-unit-sellable">
            {busy && <Spinner size={16} />}
            {t('returns.openSession.parcel.untracked.arrivedSellable')}
          </button>
          <button className="btn-outline btn" disabled={busy} onClick={() => onAction('damaged')} data-testid="untracked-unit-damaged">
            {t('returns.openSession.parcel.untracked.arrivedDamagedAction')}
          </button>
        </div>
      )}
    </div>
  )
}

/** V247 (Q3 case B) — the order's Shopify fulfilment left from Traced Main: a note only, never blocking. */
function ShopifyMayBeLowNote() {
  const { t } = useTranslation()
  return (
    <p className="text-caption text-warning flex items-start gap-1.5" data-testid="shopify-may-be-low">
      <AlertTriangle size={13} strokeWidth={2} className="shrink-0 mt-0.5" />
      <span><b>{t('returns.link.shopifyLow')}</b> — {t('returns.link.shopifyLowHint')}</span>
    </p>
  )
}

/** V247 — the units a scanned label could be, each with its link action(s). */
function LinkCandidates({ candidates, busy, onLink, testId }: {
  candidates: LinkCandidate[]
  busy: boolean
  onLink: (c: LinkCandidate, condition: 'sellable' | 'damaged' | null) => void
  testId: string
}) {
  const { t } = useTranslation()
  return (
    <div className="mt-2 space-y-2" data-testid={testId}>
      {candidates.map(c => (
        <div key={`${c.shipmentId}:${c.orderItemId}:${c.unitNo}`}
          className="rounded-lg border border-trace-blue/30 bg-trace-blue/5 px-3 py-2 flex flex-wrap items-center gap-2">
          <Link2 size={14} strokeWidth={2} className="text-trace-blue shrink-0" />
          <p className="text-caption text-primary flex-1 min-w-[12rem]">
            {t('returns.link.sameItem', { line: candidateLine(c, t) })}
            {c.intakeId && c.condition && <> · {t(c.condition === 'damaged' ? 'returns.link.markedDamaged' : 'returns.link.markedSellable')}</>}
          </p>
          {/* raw <button>s — Button doesn't spread data-testid */}
          {c.intakeId ? (
            <button className="btn-brand" disabled={busy} onClick={() => onLink(c, null)} data-testid="link-unit">
              {busy && <Spinner size={16} />}
              {t('returns.link.linkIt')}
            </button>
          ) : (
            <>
              <button className="btn-brand" disabled={busy} onClick={() => onLink(c, 'sellable')} data-testid="link-unit-sellable">
                {busy && <Spinner size={16} />}
                {t('returns.link.linkSellable')}
              </button>
              <button className="btn-outline btn" disabled={busy} onClick={() => onLink(c, 'damaged')} data-testid="link-unit-damaged">
                {t('returns.link.linkDamaged')}
              </button>
            </>
          )}
        </div>
      ))}
    </div>
  )
}

/** "{product / variant} · order {n} · unit i of n" — the untracked line a label could be. */
function candidateLine(c: LinkCandidate, t: (k: string, o?: Record<string, unknown>) => string) {
  const product = [c.productTitle, c.variantTitle].filter(Boolean).join(' / ')
  return [product, c.orderNumber ? t('returns.link.order', { order: c.orderNumber }) : null,
    t('returns.link.unitOf', { unit: c.unitNo, count: c.units })].filter(Boolean).join(' · ')
}

/** V247 — "Not the real piece" while the label could be an untracked unit: asks first (inline, no dialog). */
function MismatchConfirm({ candidate, busy, onConfirm, onCancel }: {
  candidate: LinkCandidate
  busy: boolean
  onConfirm: () => void
  onCancel: () => void
}) {
  const { t } = useTranslation()
  return (
    <div className="mt-2 rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 flex flex-wrap items-center gap-2" data-testid="mismatch-confirm">
      <p className="text-caption text-primary flex-1 min-w-[12rem]">
        {t('returns.link.confirmMismatch', { line: candidateLine(candidate, t) })}
      </p>
      <button className="btn-outline btn" disabled={busy} onClick={onConfirm} data-testid="mismatch-confirm-yes">
        {busy && <Spinner size={16} />}
        {t('returns.link.confirmMismatchYes')}
      </button>
      <button className="text-small text-muted hover:text-primary underline px-1" onClick={onCancel} data-testid="mismatch-confirm-cancel">{t('common.cancel')}</button>
    </div>
  )
}

/** Bug 3 — a tracked piece whose SKU is on the parcel's Bosta label: highlighted, the rest as they were. */
function LabelMark({ on, children }: { on: boolean; children: React.ReactNode }) {
  const { t } = useTranslation()
  return on ? (
    <div className="rounded-xl ring-2 ring-trace-blue/40" data-testid="piece-on-label" title={t('returns.openSession.parcel.label.onLabelShort')}>
      {children}
    </div>
  ) : <>{children}</>
}

function ParcelFact({ label, value }: { label: string; value: React.ReactNode }) {
  return (
    <div className="flex flex-col gap-0.5 min-w-0">
      <span className="text-caption text-muted">{label}</span>
      <span className="text-small font-semibold text-primary truncate">{value}</span>
    </div>
  )
}

function SummaryStat({ value, label, tone }: { value: number; label: string; tone: 'success' | 'critical' | 'warning' }) {
  const toneClass = tone === 'success' ? 'text-success' : tone === 'critical' ? 'text-critical' : 'text-warning'
  return (
    <div className="text-center">
      <div className={`text-h3 font-mono font-bold ${toneClass}`}>{value}</div>
      <div className="text-caption text-muted">{label}</div>
    </div>
  )
}

// ── Dispositioned item row — read-only, shared by the live scan loop's resolved
// items AND the historical session summary below. ────────────────────────────

function DispositionedItemRow({ item, link, highlight = false, children }: {
  item: SessionItem
  /** V247: a linked item's unit link (its case-B note). */
  link?: UnitLink
  /** The alert deep link's piece (?piece=). */
  highlight?: boolean
  /** V247: a manager's actions on a needs-review item (summary screen). */
  children?: React.ReactNode
}) {
  const { t } = useTranslation()
  const d = item.disposition
  const review = d === 'needs_review'
  return (
    <div
      // An ordinary row keeps its exact classes (pages snapshot this row); only a needs-review / highlighted row differs.
      className={review || highlight || children
        ? cn('border rounded-xl px-3.5 py-3 flex flex-wrap items-center gap-3.5',
            review ? 'border-warning/40 bg-warning/5' : 'border-line bg-surface opacity-85',
            highlight && 'ring-2 ring-trace-blue/50')
        : 'border border-line bg-surface rounded-xl px-3.5 py-3 flex items-center gap-3.5 opacity-85'}
      data-testid={`item-${item.piece_id}`}
    >
      {d === 'restocked'
        ? <RotateCcw size={16} strokeWidth={2} className="text-success shrink-0" />
        : d === 'damaged'
        ? <AlertTriangle size={16} strokeWidth={2} className="text-critical shrink-0" />
        : d === 'linked'
        ? <Link2 size={16} strokeWidth={2} className="text-trace-blue shrink-0" />
        : review
        ? <AlertTriangle size={16} strokeWidth={2} className="text-warning shrink-0" />
        : <XCircle size={16} strokeWidth={2} className="text-warning shrink-0" />}
      <div className="flex-1 min-w-0">
        <p className="text-small font-semibold text-primary truncate">{item.product_title}</p>
        <p className="text-caption font-mono text-muted">
          {item.barcode}
          {item.damage_reason && ` · ${t('returns.openSession.reasonPrefix', { reason: item.damage_reason })}`}
        </p>
        {d === 'linked' && <p className="text-caption text-muted">{t('returns.link.linkedRow')}</p>}
        {review && (
          <p className="text-caption text-muted">
            {item.reviewResolved ? t('returns.link.reviewResolved') : t('returns.link.reviewWhy')}
          </p>
        )}
        {link?.shopifyMayBeLow && <ShopifyMayBeLowNote />}
        {item.via_phone && <div className="mt-1"><ViaPhoneTag /></div>}
      </div>
      <Badge
        tone={d === 'restocked' ? 'success' : d === 'damaged' ? 'critical' : d === 'linked' ? 'info' : 'warning'}
        label={d === 'restocked'
          ? t('returns.openSession.restocked')
          : d === 'damaged'
          ? t('returns.openSession.damaged')
          : d === 'linked'
          ? t('returns.link.linkedBadge')
          : review
          ? t('returns.link.needsReview')
          : t('returns.openSession.mismatchLabel')}
      />
      {/* A manager's actions (summary screen) on their own line under the row. */}
      {children && <div className="basis-full">{children}</div>}
    </div>
  )
}

// ── Session summary — shared read-only receipt. 'post-close' fires right after
// Close (fed by the close() response, no items — a fresh, celebratory moment with
// a Start-new-session action). 'historical' fires from a closed row on the landing
// table (fed by GET /returns/sessions/{id}, full item list, zero write affordances
// — just a Back action). Same visual core, two data shapes, two action rails. ────

interface SessionSummaryData {
  sessionId: string
  pieceCount: number
  restockedCount: number
  damagedCount: number
  mismatchCount: number
  /** V247 */
  linkedCount?: number
  needsReviewCount?: number
  openedBy?: string | null
  openedAt?: string | null
  closedAt?: string | null
  note?: string | null
  /** Present only for the historical variant — CloseSummary (post-close) has no items. */
  items?: SessionItem[]
}

function SessionSummary({ data, variant, onPrimaryAction, primaryActionLoading, onBack, renderItem }: {
  data: SessionSummaryData
  variant: 'post-close' | 'historical'
  onPrimaryAction?: () => void
  primaryActionLoading?: boolean
  onBack: () => void
  /** V247: the summary screen's own row (needs-review actions); default the read-only row. */
  renderItem?: (item: SessionItem) => React.ReactNode
}) {
  const { t } = useTranslation()
  const fmtTime = (iso: string | null | undefined) => iso
    ? new Date(iso).toLocaleString(undefined, { month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit' })
    : null

  return (
    <div className="flex flex-col items-center gap-4 text-center max-w-sm mx-auto w-full">
      <ClipboardCheck size={44} strokeWidth={1.75} className="text-success" />
      <h2 className="text-h2 text-primary">
        {variant === 'post-close' ? t('returns.openSession.closedTitle') : t('returns.summary.title')}
      </h2>
      <p className="text-small text-muted">
        {shortId(data.sessionId)} · {data.pieceCount} {t('returns.openSession.piecesStat')}
      </p>

      {variant === 'historical' && (data.openedAt || data.closedAt) && (
        <p className="text-caption text-muted -mt-2">
          {data.openedAt && t('returns.summary.opened', {
            time: fmtTime(data.openedAt),
            operator: data.openedBy ? t('returns.landing.operator') : '—',
          })}
          {data.closedAt && ` · ${t('returns.summary.closed', { time: fmtTime(data.closedAt) })}`}
        </p>
      )}
      {variant === 'historical' && data.note && (
        <p className="text-caption text-muted">{t('returns.summary.note', { note: data.note })}</p>
      )}

      <div className="flex gap-4">
        <SummaryStat value={data.restockedCount} label={t('returns.openSession.restocked')} tone="success" />
        <SummaryStat value={data.damagedCount} label={t('returns.openSession.damaged')} tone="critical" />
        <SummaryStat value={data.mismatchCount} label={t('returns.openSession.mismatchLabel')} tone="warning" />
        {/* V247: shown only when there are any (the three stats above are unchanged). */}
        {!!data.linkedCount && (
          <span data-testid="summary-linked"><SummaryStat value={data.linkedCount} label={t('returns.link.linkedStat')} tone="success" /></span>
        )}
        {!!data.needsReviewCount && (
          <span data-testid="summary-needs-review"><SummaryStat value={data.needsReviewCount} label={t('returns.link.needsReview')} tone="warning" /></span>
        )}
      </div>
      {variant === 'post-close' && !!data.needsReviewCount && (
        <p className="text-caption text-muted -mt-1" data-testid="summary-needs-review-note">
          {t('returns.link.sentToManager', { count: data.needsReviewCount })}
        </p>
      )}

      {/* Warehouse places S4 — the ONE put-away step for returns: the session's restocked pieces (never damaged).
          Renders nothing without places, or when no restocked piece is waiting for a place. */}
      {data.restockedCount > 0 && (
        <PutAwayListButton source="return_session" sourceId={data.sessionId}
          label={t('putAway.list.putAwayRestocked')} size="md" />
      )}

      {variant === 'historical' && data.items && (
        <div className="w-full text-start space-y-2 mt-2" data-testid="summary-items">
          {data.items.length === 0
            ? <p className="text-small text-muted text-center">{t('returns.summary.noItems')}</p>
            : data.items.map(item => renderItem ? renderItem(item) : <DispositionedItemRow key={item.id} item={item} />)}
        </div>
      )}

      {variant === 'post-close' ? (
        <>
          <Button variant="primary" loading={primaryActionLoading} onClick={onPrimaryAction} className="mt-2">
            {t('returns.openSession.startNew')}
          </Button>
          <button onClick={onBack} className="text-small text-muted hover:text-primary underline mt-1">
            {t('returns.openSession.backToLanding')}
          </button>
        </>
      ) : (
        <Button variant="secondary" onClick={onBack} className="mt-2">
          {t('returns.openSession.backToLanding')}
        </Button>
      )}
    </div>
  )
}

// ── Session summary screen — in-shell (Layout-wrapped by the Returns() root),
// per the list-view/scan-loop split: this is a read-only "look at a record" view,
// not an active scan loop, so it never mounts OpenSessionScreen or its inputs. ──

function SessionSummaryScreen({ sessionId, onBack, highlightPieceId = null }: {
  sessionId: string
  onBack: () => void
  highlightPieceId?: string | null
}) {
  const { t } = useTranslation()
  const role = getRoleFromToken()
  const canManage = role === 'owner' || role === 'manager'
  const [detail, setDetail] = useState<SessionDetail | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)
  const [reloadKey, setReloadKey] = useState(0)
  // V247: a manager settles a needs-review item here — link it / not the real piece / nothing to do.
  const [busy, setBusy] = useState<string | null>(null)
  const [actionError, setActionError] = useState<string | null>(null)
  const [mismatchConfirm, setMismatchConfirm] = useState<string | null>(null)

  useEffect(() => {
    let cancelled = false
    api<SessionDetail>(`/returns/sessions/${sessionId}`)
      .then(data => { if (!cancelled) setDetail(data) })
      .catch((e: unknown) => { if (!cancelled) setError(errorText(e, t)) })
      .finally(() => { if (!cancelled) setLoading(false) })
    return () => { cancelled = true }
  }, [sessionId, t, reloadKey])

  const act = async (pieceId: string, call: () => Promise<unknown>) => {
    if (busy) return
    setBusy(pieceId); setActionError(null)
    try { await call(); setMismatchConfirm(null); setReloadKey(k => k + 1) }
    catch (e: unknown) { setActionError(errorText(e, t)) }
    finally { setBusy(null) }
  }
  const linkReview = (item: SessionItem, c: LinkCandidate, condition: 'sellable' | 'damaged' | null) =>
    act(item.piece_id, () => api(`/returns/sessions/${sessionId}/items/${item.piece_id}/link-unit`, {
      method: 'POST',
      body: JSON.stringify({ shipmentId: c.shipmentId, orderItemId: c.orderItemId, unitNo: c.unitNo,
        condition: c.intakeId ? null : condition }),
    }))
  const notRealPiece = (item: SessionItem) =>
    act(item.piece_id, () => api(`/returns/sessions/${sessionId}/items/${item.piece_id}/disposition`, {
      method: 'POST', body: JSON.stringify({ disposition: 'mismatch', reason: null }),
    }))
  const nothingToDo = (item: SessionItem) =>
    act(item.piece_id, () => api('/exceptions/resolve', {
      method: 'POST',
      body: JSON.stringify({ exceptionType: 'return_needs_review', subjectKey: `return_needs_review:item:${item.id}`,
        note: t('returns.link.nothingToDoNote') }),
    }))

  const renderSummaryItem = (item: SessionItem) => {
    const link = detail?.unitLinks?.find(l => l.pieceId === item.piece_id)
    const highlight = item.piece_id === highlightPieceId
    // Link from a closed session (2026-11-28): a manager can still link a label marked "Not the real piece" when it
    // could be an untracked unit of a parcel in this session (the server sends linkCandidates only on a closed session).
    if (item.disposition === 'mismatch' && canManage && (item.linkCandidates ?? []).length > 0) {
      return (
        <DispositionedItemRow key={item.id} item={item} highlight={highlight}>
          <p className="mt-2 text-caption text-muted" data-testid={`mismatch-relink-hint-${item.piece_id}`}>
            {t('returns.link.mismatchRelinkHint')}
          </p>
          <LinkCandidates candidates={item.linkCandidates!} busy={busy === item.piece_id}
            onLink={(c, condition) => linkReview(item, c, condition)} testId={`link-${item.piece_id}`} />
        </DispositionedItemRow>
      )
    }
    if (item.disposition !== 'needs_review' || !canManage || item.reviewResolved) {
      return <DispositionedItemRow key={item.id} item={item} link={link} highlight={highlight} />
    }
    const candidates = item.linkCandidates ?? []
    return (
      <DispositionedItemRow key={item.id} item={item} highlight={highlight}>
        {candidates.length > 0 && (
          <LinkCandidates candidates={candidates} busy={busy === item.piece_id}
            onLink={(c, condition) => linkReview(item, c, condition)} testId={`link-${item.piece_id}`} />
        )}
        {mismatchConfirm === item.piece_id && candidates.length > 0 ? (
          <MismatchConfirm candidate={candidates[0]} busy={busy === item.piece_id}
            onConfirm={() => notRealPiece(item)} onCancel={() => setMismatchConfirm(null)} />
        ) : (
          <div className="mt-2 flex flex-wrap gap-2" data-testid={`review-actions-${item.piece_id}`}>
            <button className="btn-outline btn" disabled={busy === item.piece_id} data-testid="review-not-real"
              onClick={() => candidates.length > 0 ? setMismatchConfirm(item.piece_id) : notRealPiece(item)}>
              {t('returns.openSession.mismatch')}
            </button>
            <button className="btn-outline btn" disabled={busy === item.piece_id} data-testid="review-nothing-to-do"
              onClick={() => nothingToDo(item)}>
              {t('returns.link.nothingToDo')}
            </button>
          </div>
        )}
      </DispositionedItemRow>
    )
  }

  if (loading) {
    return (
      <div data-testid="session-summary-screen">
        <Skeleton className="h-96 w-full max-w-2xl mx-auto rounded-2xl" />
      </div>
    )
  }

  if (error || !detail) {
    return (
      <div className="space-y-4" data-testid="session-summary-screen">
        <Alert tone="critical" title={error ?? t('common.error')} />
        <Button variant="secondary" onClick={onBack}>{t('returns.openSession.backToLanding')}</Button>
      </div>
    )
  }

  const restockedCount = detail.items.filter(i => i.disposition === 'restocked').length
  const damagedCount   = detail.items.filter(i => i.disposition === 'damaged').length
  const mismatchCount  = detail.items.filter(i => i.disposition === 'mismatch').length
  const linkedCount    = detail.items.filter(i => i.disposition === 'linked').length
  const needsReviewCount = detail.items.filter(i => i.disposition === 'needs_review').length

  return (
    <div data-testid="session-summary-screen">
      {actionError && <div className="max-w-sm mx-auto mb-3"><Alert tone="critical" title={actionError} /></div>}
      <SessionSummary
        renderItem={renderSummaryItem}
        variant="historical"
        data={{
          sessionId:      detail.id,
          pieceCount:     detail.items.length,
          restockedCount, damagedCount, mismatchCount, linkedCount, needsReviewCount,
          openedBy:       detail.opened_by,
          openedAt:       detail.opened_at,
          closedAt:       detail.closed_at,
          note:           detail.note,
          items:          detail.items,
        }}
        onBack={onBack}
      />
    </div>
  )
}
