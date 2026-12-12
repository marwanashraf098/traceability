import { clearAccessToken, getAccessToken, setAccessToken } from './auth'
import type { SignupAttribution } from './metaPixel'
import { sessionSwitch, userOfToken } from './session'

const BASE = '/api/v1'

// De-duplication guard: all concurrent 401s wait on the same refresh call so
// we never fire more than one refresh at a time.
let refreshPromise: Promise<string> | null = null

/** B10: the refresh cookie now belongs to another user than this tab's token (another tab changed the session). */
export class SessionChangedError extends Error {
  constructor() { super('session_changed') }
}

async function doRefresh(): Promise<string> {
  const before = userOfToken(getAccessToken())
  const res = await fetch(BASE + '/auth/refresh', { method: 'POST', credentials: 'include' })
  if (!res.ok) {
    clearAccessToken()
    throw new Error('refresh_failed')
  }
  const data: { accessToken: string } = await res.json()
  setAccessToken(data.accessToken)
  // B10: never carry on as someone else — no retry of the call that hit the 401; the app starts over as the
  // cookie's user (header, sidebar, role guards and every cache rebuilt).
  const after = userOfToken(data.accessToken)
  if (before && after && before !== after) {
    sessionSwitch.reload()
    throw new SessionChangedError()
  }
  return data.accessToken
}

/** One shared token refresh (same de-dup as request()'s 401 path) for a caller that can't go
 *  through request() — S6's relay stream, which reads a streaming response. */
export function refreshAccessToken(): Promise<string> {
  if (!refreshPromise) refreshPromise = doRefresh().finally(() => { refreshPromise = null })
  return refreshPromise
}

// Symbol flag on retried requests so the interceptor never loops.
const RETRY_FLAG = Symbol('retry')
type RetryOpts = RequestInit & { [RETRY_FLAG]?: true }

/**
 * The shared 401 handling: on a first 401, join (or start) the one in-flight refresh; if this was
 * already the retry, or the refresh fails → clear the token and go to /login (no loop).
 */
async function refreshOrLogout(isRetry: boolean): Promise<void> {
  if (isRetry) {
    clearAccessToken()
    window.location.href = '/login'
    throw new Error('Unauthenticated')
  }
  try {
    if (!refreshPromise) {
      refreshPromise = doRefresh().finally(() => { refreshPromise = null })
    }
    await refreshPromise
  } catch (e) {
    // B10: the session changed hands — the app is reloading as the new user; the call is not retried.
    if (e instanceof SessionChangedError) throw new Error('Unauthenticated')
    clearAccessToken()
    window.location.href = '/login'
    throw new Error('Unauthenticated')
  }
}

/**
 * A raw fetch with request()'s 401 handling — one shared refresh, the original call retried once with the
 * new token, /login only when the refresh fails — for a page helper that reads the Response itself
 * (its own error-body / status contract, a blob). The caller's headers are kept; Authorization is always
 * the CURRENT token (so the retry carries the refreshed one). Worker screens sit open for hours: a helper
 * that cleared the token on the first 401 logged the worker out at every 15-minute expiry (Nuvira's
 * pickup close, 2026-10).
 */
export async function authFetch(path: string, opts: RetryOpts = {}): Promise<Response> {
  const token = getAccessToken()
  const res = await fetch(BASE + path, {
    ...opts,
    headers: {
      ...(opts.headers as Record<string, string> | undefined),
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
  })
  if (res.status === 401) {
    await refreshOrLogout(!!opts[RETRY_FLAG])
    return authFetch(path, { ...opts, [RETRY_FLAG]: true })
  }
  if (res.status === 423 && typeof res.clone === "function") noticeFreeGate(res.clone())
  if (res.status === 403 && typeof res.clone === "function") noticePlanFeatureLocked(res.clone())
  return res
}

/** Free plan gate: the event FreeGateHost listens for — the server answered 423 FREE_PLAN_SETUP_REQUIRED. */
export const FREE_GATE_EVENT = 'traced:free-gate'

function noticeFreeGate(res: Response) {
  if (typeof res.json !== 'function') return
  res.json().then((b: { code?: string } | null) => {
    if (b?.code === 'FREE_PLAN_SETUP_REQUIRED') window.dispatchEvent(new Event(FREE_GATE_EVENT))
  }).catch(() => { /* not ours */ })
}

/**
 * Plan features (2026-12-10): the event the Finances route listens for — the server answered 403 PLAN_FEATURE_LOCKED
 * (the plan lost Analytics while a page was open, or /me couldn't be read). detail = the feature ("analytics" |
 * "bazar_pos").
 */
export const PLAN_FEATURE_LOCKED_EVENT = 'traced:plan-feature-locked'

function noticePlanFeatureLocked(res: Response) {
  if (typeof res.json !== 'function') return
  res.json().then((b: { code?: string; details?: { feature?: string } } | null) => {
    if (b?.code === 'PLAN_FEATURE_LOCKED') {
      window.dispatchEvent(new CustomEvent(PLAN_FEATURE_LOCKED_EVENT, { detail: b.details?.feature ?? null }))
    }
  }).catch(() => { /* not ours */ })
}

export async function request<T>(path: string, opts: RetryOpts = {}): Promise<T> {
  const token = getAccessToken()
  const res = await fetch(BASE + path, {
    ...opts,
    credentials: 'include',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...opts.headers,
    },
  })

  if (res.status === 401) {
    await refreshOrLogout(!!opts[RETRY_FLAG])
    // Retry the original request exactly once with the new access token.
    return request<T>(path, { ...opts, [RETRY_FLAG]: true })
  }

  if (res.status === 423 && typeof res.clone === 'function') noticeFreeGate(res.clone())
  if (res.status === 403 && typeof res.clone === 'function') noticePlanFeatureLocked(res.clone())
  if (!res.ok) throw new Error(`${res.status}: ${res.statusText}`)
  if (res.status === 204 || res.headers.get('content-length') === '0') return null as T
  const ct = res.headers.get('content-type') ?? ''
  if (!ct.includes('application/json')) return null as T
  return res.json()
}

export interface LoginResponse {
  accessToken: string
}

export function login(email: string, password: string) {
  return request<LoginResponse>('/auth/login', {
    method: 'POST',
    body: JSON.stringify({ email, password }),
  })
}

export interface ForgotPasswordResponse {
  message: string
}

// Always resolves (200) whether or not the email matched an account — enumeration-safe by
// design on the backend; the response body carries the same generic message either way.
export function forgotPassword(email: string) {
  return request<ForgotPasswordResponse>('/auth/forgot-password', {
    method: 'POST',
    body: JSON.stringify({ email }),
  })
}

export function resetPassword(email: string, code: string, newPassword: string) {
  return request<void>('/auth/reset-password', {
    method: 'POST',
    body: JSON.stringify({ email, code, newPassword }),
  })
}

// FR-7/FR-11 — single derived headline (see OrderStatusDeriver on the backend).
// tone mirrors the backend's Tone enum verbatim; keep in sync.
export type DerivedTone = 'NEUTRAL' | 'INFO' | 'SUCCESS' | 'WARN' | 'DANGER'

export interface DerivedStatusChip {
  key: string
  tone: DerivedTone
  count: number | null
}

export interface DerivedHistoricalNote {
  key: string
  count: number
}

export interface DerivedOrderStatus {
  primaryKey: string
  tone: DerivedTone
  healthChips: DerivedStatusChip[]
  historicalNote: DerivedHistoricalNote | null
  conflictKey: string | null
  notTraced: boolean
  // Status-split fix — a shipment existing is not proof packing happened (see
  // OrderStatusDeriver.packedConfirmed doc comment on the backend). Not consumed by the
  // stepper (OrderDetail.tsx computes its own equivalent client-side from already-fetched
  // fields) — included here for wire-contract completeness.
  packedConfirmed: boolean
  // Orders-rebuild pass (a) — fulfillment facet, orthogonal to primaryKey/tone (the
  // delivery/composite facet). Render straight through i18n, same as primaryKey/tone —
  // no client-side re-derivation.
  fulfillmentKey: string
  fulfillmentTone: DerivedTone
}

export interface OrderSummary {
  id: string
  number: string
  customerName: string | null
  customerPhone: string | null
  status: string
  onHold: boolean
  codAmount: number | null
  placedAt: string | null
  trackingNumber: string | null
  deliveryState: string | null
  exceptionReason: string | null
  bostaLinkStatus: string | null
  failedDeliveryAttempts: number
  isDelayed: boolean | null
  slaBreached: boolean | null
  notTracedAt: string | null
  isExchange: boolean
  /** V248 — true only on a defect replacement's replacement order. */
  isReplacement?: boolean
  /** 2026-11-28 — Shopify's cancel time, only on a row in Cancelled because Shopify cancelled it after the parcel came back. */
  shopifyCancelledAt?: string
  derivedStatus: DerivedOrderStatus
  shippingBadge: OrderShippingBadge | null
  /** The order's open alert types (distinct, sorted) — ExceptionService.openAttentionOrderIds. Empty = none. */
  attentionReasons: string[]
  /** Orders tabs & filters (2026-10-30): what came back to the warehouse and its grades — absent when nothing did. */
  returnState?: OrderReturnState
  /** The highest-priority Needs attention reason — absent with no open alert. */
  attentionGroup?: OrderAttentionGroup
}

// The order's shipping badge (V139, OrderShippingBadge) — derived server-side when the order is
// read; null = no badge. 'linked' keeps the existing delivery badge.
export type ShippingBadgeState =
  | 'linked' | 'shipped_elsewhere' | 'awaiting_booking' | 'not_booked_overdue'
  | 'bosta_tracking_not_linked' | 'cancelled'
  // V169 (non-Bosta couriers): a live generic forward shipment — carrier = its carrier name
  | 'generic_carrier'

export interface OrderShippingBadge {
  state: ShippingBadgeState
  carrier: string | null
  days: number | null
}

export interface OrderPage {
  items: OrderSummary[]
  page: number
  size: number
  total: number
  /** Present only with withCounts=true. */
  counts?: OrderTabCounts
}

/** pending = a returned piece awaits inspection; inspected = everything that came back has a grade. */
export interface OrderReturnState {
  state: 'pending' | 'inspected'
  /** Non-zero counts only. sellable = untracked units graded sellable at arrival. */
  grades: Partial<Record<'restocked' | 'damaged' | 'backToGood' | 'sellable', number>>
}

export type OrderReasonGroup =
  'cant_ship' | 'no_courier_update' | 'delivery_failed' | 'cancelled_shipped' | 'return_to_handle' | 'other'

export interface OrderAttentionGroup {
  group: OrderReasonGroup
  /** The alert type shown on the row. */
  reason: string
  /** How many more open alert types the order has. */
  extra: number
}

export type OrderTab = 'all' | 'attention' | 'toShip' | 'inTransit' | 'delivered' | 'returned' | 'cancelled'

/** Tab counts under the active filters (search ignored). attention / reasonCounts null when the alert check was skipped. */
export interface OrderTabCounts {
  all: number
  attention: number | null
  toShip: number
  inTransit: number
  delivered: number
  returned: number
  cancelled: number
  reasonCounts: Record<OrderReasonGroup, number> | null
}

export interface OrderListFilters {
  traced?: 'traced' | 'not_traced'
  returns?: 'pending' | 'inspected'
  courier?: 'bosta' | 'other'
  payment?: 'cod' | 'prepaid'
  /** Default 30 once a tab is given; ignored while searching and on the attention tab. */
  days?: '7' | '30' | '90' | 'all'
}

export interface AllocatedPiece {
  pieceId: string
  barcode: string
  status: string
  /** Present only on a piece of this order that came back (returned pieces, 2026-10-30). */
  returnState?: 'pending_inspection' | 'restocked' | 'damaged' | 'back_to_good'
  /** The piece's printed short code, when it has one. */
  shortCode?: string
}

export interface OrderItem {
  id: string
  productTitle: string
  variantTitle: string
  sku: string | null
  quantity: number
  imageUrl: string | null
  allocatedPieces: AllocatedPiece[]
  /** Quantity 0 because the line was added in Shopify after the order left Traced — not in the parcel. */
  addedAfterShipping?: boolean
  /** Untracked units of this line that came back, graded at arrival. Absent when none. */
  returnedUnits?: { unitNo: number; grade: 'sellable' | 'damaged' }[]
  /** S2: the line is a Shopify exchange line — the return's name ("#1006-R1"). Absent otherwise. */
  exchangeFor?: string
}

// ── Shopify-native returns S2 (read-only) ──

export type ShopifyReturnStateCode =
  | 'requested' | 'open' | 'on_hold' | 'released' | 'shipped' | 'closed' | 'declined' | 'cancelled'

export interface ShopifyReturnLine {
  variantId: string | null
  productTitle: string | null
  variantTitle: string | null
  sku: string | null
  imageUrl: string | null
  quantity: number
  /** Coming-back lines only: Shopify's return reason handle and the customer's notes. */
  reason?: string | null
  reasonNote?: string | null
  customerNote?: string | null
}

export interface ShopifyInTraced {
  state: 'expected' | 'partial' | 'awaiting_inspection' | 'sellable' | 'damaged' | 'mixed' | 'none'
  units: number
  received: number
  pending: number
  sellable: number
  damaged: number
}

/** One Shopify return as Traced shows it — the order card and the Returns list row (ShopifyReturnsView). */
export interface ShopifyReturnView {
  id: string
  orderId: string
  orderNumber: string | null
  name: string | null
  status: string
  requestedAt: string | null
  closedAt: string | null
  linesTruncated: boolean
  duplicate: boolean
  /** The Traced requests on the same order (references) when duplicate. */
  duplicateOf: string[]
  comingBack: ShopifyReturnLine[]
  goingOut: ShopifyReturnLine[]
  restockedInShopify: number
  state: ShopifyReturnStateCode
  holdReasons: string[]
  kind: 'return' | 'exchange'
  inTraced: ShopifyInTraced
  /** S3b: the exchange shadow order Traced keeps aside for this return — absent when there is none. */
  keptAside?: ShopifyKeptAside
}

export interface ShopifyKeptAside {
  orderId: string
  number: string
  state: 'kept_aside' | 'short' | 'ended'
  units: number
  shortBy: number
  endReason: string | null
}

export interface DeliveryHistoryEntry {
  state: string
  providerState: number | null
  exceptionCode: number | null
  exceptionReason: string | null
  occurredAt: string
}

export interface AttemptEntry {
  attemptDate: string | null
  type: string | null
  succeeded: boolean
  courierName: string | null
  courierPhone: string | null
  failureReason: string | null
}

export interface ShipmentDetail {
  id: string
  trackingNumber: string | null
  provider: string
  internalState: string
  shipmentLeg: string
  numberOfAttempts: number
  failedDeliveryAttempts: number
  awbUrl: string | null
  exceptionCode: number | null
  exceptionReason: string | null
  isDelayed: boolean | null
  slaBreached: boolean | null
  scheduledAt: string | null
  courierName: string | null
  courierPhone: string | null
  lastFailureReason: string | null
  attempts: AttemptEntry[]
  deliveryHistory: DeliveryHistoryEntry[]
  // A3.1 — leg-scoped badge from this shipment's OWN internal_state only (no order-level
  // precedence). Render for the return leg ONLY; the forward leg's status lives solely in
  // the order header (OrderStatus / derivedStatus).
  legStatus: { primaryKey: string; tone: DerivedTone }
  // G3 — generic (non-Bosta courier) legs only, absent for Bosta: the carrier and Shopify's latest
  // fulfillment shipment_status (in_transit, out_for_delivery, attempted_delivery, failure, delivered…).
  carrierName?: string
  shopifyShipmentStatus?: string | null
}

export interface OrderDetail {
  id: string
  number: string
  customerName: string | null
  customerPhone: string | null
  address: Record<string, unknown> | null
  paymentMethod: string | null
  codAmount: number | null
  status: string
  onHold: boolean
  holdReason: string | null
  placedAt: string | null
  createdAt: string
  items: OrderItem[]
  shipments: ShipmentDetail[]
  bostaLinkStatus: string | null
  notTracedAt: string | null
  isExchange: boolean
  /** V248 — true only on a defect replacement's replacement order. */
  isReplacement?: boolean
  derivedStatus: DerivedOrderStatus
  // Orders-rebuild pass (a), drawer "View in Shopify" — null whenever the backend
  // couldn't resolve a shop domain + numeric order id; omit the button in that case.
  shopifyOrderUrl: string | null
  // "Physically with Bosta" gate (FulfillService.isPhysicallyWithCourier(), history-based)
  // — server still enforces this with a 409 on Hold/Cancel; this field only lets the
  // drawer disable those actions proactively. Read as-is, never re-derived client-side.
  physicallyWithCourier: boolean
  shippingBadge: OrderShippingBadge | null
  /** S2: the order's Shopify returns, oldest first. Absent when there is none. */
  shopifyReturns?: ShopifyReturnView[]
  /**
   * 2026-11-07: present only when "Shipped outside Traced" applies now — pieces still held in Traced on an order the
   * courier has (Shopify fulfilled it). target = what the pieces become.
   */
  shippedOutsideTraced?: { pieces: number; target: 'with_courier' | 'delivered' }
  /** ClickUp 123ru7v2cc2: present only while the box no longer matches the order — unpack and repack. */
  repackNeeded?: RepackChange
  /**
   * 2026-11-09: the courier this order is with (OrderController.OrderCourier) — present only for a non-Bosta
   * order: kind = the newest forward shipment's provider ('generic'); with no shipment on a store without Bosta,
   * null (no courier yet). name = the carrier's name. Absent = a Bosta order (or an older payload) — see isBostaCourier.
   */
  courier?: { kind: 'bosta' | 'generic' | null; name: string | null }
}

/** 2026-11-09: Bosta wording for this order? Absent courier block = Bosta (today's wording). */
export function isBostaCourier(order: Pick<OrderDetail, 'courier'>): boolean {
  return order.courier == null || order.courier.kind === 'bosta'
}

export interface OrderListParams {
  // No `status` (2026-12-06): the raw orders.status filter was removed — orders.status is the warehouse
  // pipeline field and never follows the courier. Use deliveryState / tab.
  // Filters on the shipment's own internal_state (LATERAL-joined), not orders.status —
  // orders.status is never written to 'with_courier'/'returned' by the app, only the
  // shipment row reflects courier-pipeline state. Use this for delivery-facet filters.
  deliveryState?: string
  q?: string
  tracking?: string
  page?: number
  size?: number
  /** G3: "With <carrier>" — generic orders of one carrier ('' = a generic leg naming none). */
  carrier?: string
  /** Needs attention: only orders with ≥ 1 open alert (the summary's needsAttention set). */
  attention?: boolean
  /** Orders tabs & filters (2026-10-30). */
  tab?: OrderTab
  filters?: OrderListFilters
  /** A reason group — tab 'attention' only. */
  reason?: OrderReasonGroup
  /** Adds counts (same filters, search ignored) from the same alert check. */
  withCounts?: boolean
}

function setOrderFilters(q: URLSearchParams, f: OrderListFilters | undefined) {
  if (!f) return
  if (f.traced)  q.set('traced', f.traced)
  if (f.returns) q.set('returns', f.returns)
  if (f.courier) q.set('courier', f.courier)
  if (f.payment) q.set('payment', f.payment)
  if (f.days)    q.set('days', f.days)
}

/** opts.signal: abort an in-flight list when a newer one starts (Orders search) — the caller ignores the AbortError. */
export function listOrders(params: OrderListParams = {}, opts: { signal?: AbortSignal } = {}) {
  const q = new URLSearchParams()
  if (params.deliveryState) q.set('deliveryState', params.deliveryState)
  if (params.q)        q.set('q', params.q)
  if (params.tracking) q.set('tracking', params.tracking)
  if (params.page != null) q.set('page', String(params.page))
  if (params.size != null) q.set('size', String(params.size))
  if (params.carrier != null) q.set('carrier', params.carrier)
  if (params.attention) q.set('attention', 'true')
  if (params.tab) q.set('tab', params.tab)
  setOrderFilters(q, params.filters)
  if (params.reason) q.set('reason', params.reason)
  if (params.withCounts) q.set('withCounts', 'true')
  return request<OrderPage>(`/orders?${q}`, { signal: opts.signal })
}

/** GET /orders/counts — tab counts under the filters; attention=false skips the alert check. */
export function getOrderCounts(filters: OrderListFilters = {}, opts: { attention?: boolean; signal?: AbortSignal } = {}) {
  const q = new URLSearchParams()
  setOrderFilters(q, filters)
  if (opts.attention === false) q.set('attention', 'false')
  return request<OrderTabCounts>(`/orders/counts?${q}`, { signal: opts.signal })
}

export function getOrder(id: string) {
  return request<OrderDetail>(`/orders/${id}`)
}

// ── Trace timeline (Orders rebuild pass (b)) ────────────────────────────────────
// Separate endpoint, separate fetch from getOrder() — the drawer must not gate the
// order header/items on this, and a timeline-fetch failure must not blank/hang the
// rest of the drawer. eventKey/kind are the wire contract with GET
// /orders/{id}/timeline; kind is backend-computed and rendered as-is, never
// recomputed client-side.
/** G3: where a generic leg's state came from (V173). Absent for every Bosta row. */
export type GenericLegSource = 'pickup_scan' | 'inferred_handover' | 'shopify' | 'manual' | 'return_scan'

export interface TimelineItem {
  occurredAt: string
  eventKey: string
  actorName: string | null
  locationName: string | null
  detail: string | null
  kind: 'done' | 'now' | 'fail'
  source?: GenericLegSource
  /** waybill_change_not_followed only: why Traced kept the old waybill (orders.timeline.reason.*). */
  reasonKey?: 'frozen' | 'pickup_session' | 'ambiguous' | 'key_taken' | 'old_delivery_live'
}

export function getOrderTimeline(id: string) {
  return request<TimelineItem[]>(`/orders/${id}/timeline`)
}

// ── Notes (drawer Notes tab) — append-only, add + list. ─────────────────────────

export interface OrderNote {
  id: string
  body: string
  authorName: string | null
  createdAt: string
}

export function getOrderNotes(id: string) {
  return request<OrderNote[]>(`/orders/${id}/notes`)
}

export function addOrderNote(id: string, body: string) {
  return request<OrderNote>(`/orders/${id}/notes`, {
    method: 'POST',
    body: JSON.stringify({ body }),
  })
}

export interface DayCount { date: string; count: number }
export function getOrderDailyCounts(days = 30) {
  return request<DayCount[]>(`/orders/daily-counts?days=${days}`)
}

// ── Gather list (FR-8.7) ────────────────────────────────────────────────────

export interface GatherRow {
  variantId: string
  name: string
  sku: string | null
  displayName: string
  needed: number
  availableCount: number
  shortage: boolean
  orderNumbers: string[]
}

export interface GatherListResponse {
  generatedAt: string
  orderCount: number
  rows: GatherRow[]
}

export function getGatherList(limit?: number, batchId?: string) {
  const params = new URLSearchParams()
  if (limit) params.set('limit', String(limit))
  if (batchId) params.set('batchId', batchId)
  const qs = params.toString()
  return request<GatherListResponse>(`/fulfill/gather${qs ? `?${qs}` : ''}`)
}

/** Pickup handover manifest — the closed session's shipments. codAmount is money: owner /
 *  manager only on screen and on paper (PickupSessions hides it from a worker). */
export interface PickupManifestShipment {
  shipmentId: string
  trackingNumber: string
  orderNumber: string | null
  codAmount: number | null
  scannedAt: string | null
  scannedByName: string | null
  /** G3: a generic shipment's carrier ('' when it names none) — absent for Bosta parcels. */
  carrierName?: string
  /** P1 (V250): 'phone' when the scan was verified as a phone scan server-side; absent = hardware. */
  scanDevice?: 'phone'
}

export interface PickupManifest {
  pickupId: string
  scheduledDate: string
  timeSlot: string | null
  closedByName: string | null
  closedAt: string | null
  packageCount: number
  shipments: PickupManifestShipment[]
  /** G3: the courier of a session of other couriers' parcels — absent for Bosta sessions. */
  carrier?: string
}

export function getPickupManifest(sessionId: string) {
  return request<PickupManifest>(`/pickup-sessions/${sessionId}/manifest`)
}

export interface PieceCounts {
  available: number
  reserved: number
  packed: number
  awaiting_pickup: number
  with_courier: number
  delivered: number
  return_in_transit: number
  return_pending_inspection: number
  damaged: number
  lost: number
  destroyed: number
  out_on_transfer: number
  sold: number
  total: number
}

export interface CatalogVariant {
  id: string
  title: string
  sku: string | null
  price: number | null
  pieceCounts: PieceCounts
  committed: number
  available: number
}

export interface CatalogProduct {
  id: string
  title: string
  status: string
  imageUrl: string | null
  variants: CatalogVariant[]
}

export interface CatalogResponse {
  products: CatalogProduct[]
  nextCursor?: string | null
}

/**
 * GET /catalog — server-side filters: q (title or SKU), status (omit = every status),
 * variantIds (the products holding those variants). With limit, one keyset page
 * (title, id) and nextCursor continues it; without, the whole match set.
 */
export function getCatalog(params: {
  q?: string
  status?: string[]
  variantIds?: string[]
  cursor?: string | null
  limit?: number
} = {}) {
  const q = new URLSearchParams()
  if (params.q)                  q.set('q', params.q)
  if (params.status?.length)     q.set('status', params.status.join(','))
  if (params.variantIds?.length) q.set('variantIds', params.variantIds.join(','))
  if (params.cursor)             q.set('cursor', params.cursor)
  if (params.limit != null)      q.set('limit', String(params.limit))
  const qs = q.toString()
  return request<CatalogResponse>(qs ? `/catalog?${qs}` : '/catalog')
}

export interface ShopifyStore {
  id: string
  shop_domain: string
  status: string
  import_status: string
  last_sync_at: string | null
}

export function listShopifyStores() {
  return request<ShopifyStore[]>('/shopify/stores')
}

export function syncShopifyStore(storeId: string) {
  return request<void>(`/shopify/stores/${storeId}/sync`, { method: 'POST' })
}

// ── Lookup (FR-14) ────────────────────────────────────────────────────────────

export interface TimelineEvent {
  id: number
  eventType: string
  phraseKey: string
  actor: string
  isSystem: boolean
  fromStatus: string | null
  toStatus: string | null
  orderNumber: string | null
  orderId: string | null
  trackingNumber: string | null
  locationName: string | null
  metadata: unknown
  occurredAt: string
  /** label_bound only: the code that went on the piece (phraseKey label_bound_packing / label_bound_tag). */
  labelCode?: string | null
  /** received_factory_run only: "factory · reference" of the run the piece was received from. */
  factoryRun?: string | null
  /** Warehouse places: put_away / place_moved / place_cleared / box_moved — the places' codes. */
  fromPlace?: string | null
  toPlace?: string | null
  /** box_moved only: the box the piece is in. */
  box?: string | null
  /** unpacked_order only (unpack-order S3): the reason code and, for 'other', the manager's note. */
  unpackReason?: string | null
  unpackNote?: string | null
}

export interface LookupVariant {
  id: string
  title: string
  sku: string | null
  productTitle: string
}

export interface LookupOrder {
  id: string
  number: string | null
  status: string
  customerName?: string | null
  customerPhone?: string | null
}

export interface LookupShipment {
  id: string
  trackingNumber: string
  internalState: string
}

export interface LookupSession {
  id: string
  locationName: string | null
}

export interface PieceLookupResult {
  type: 'piece'
  id: string
  barcode: string
  /** What the printed sticker carries (P000123) — `barcode` is the internal PC-<ULID>.
   *  null for an untagged piece (flexible labeling): no label bound yet. */
  shortCode: string | null
  status: string
  /** Server-computed from PieceLabelReprintService.REPRINTABLE — never re-derive the status list here.
   *  Always false for an untagged piece (shortCode null). */
  canReprint: boolean
  /** Flexible labeling tenants only: the variant's available pieces, labeled vs untagged. */
  variantStock?: { available: number; labeled: number; untagged: number }
  /** Sold pieces only: true when the sale was a Lookup "Sold" (reversible with Not sold) — never for a
   *  transfer's off-book sale. Server-computed; absent on every other status. */
  canUndoSold?: boolean
  /** B1: out on a transfer it left damaged (present only then). */
  sentDamaged?: boolean
  /** B3: damaged at another location, taken there by a one-way move (present only then). */
  damagedAway?: boolean
  /** C2 — Lookup's Exchange is offered (available piece, store ships with its own courier, no Bosta account). */
  canExchange?: boolean
  /** C2 — the piece is reserved to this Lookup exchange (its return request). */
  lookupExchange?: { requestId: string; reference: string }
  condition: 'good' | 'damaged'
  receivedAt: string
  variant: LookupVariant
  currentLocation: { id: string; name: string } | null
  currentOrder: LookupOrder | null
  currentShipment: LookupShipment | null
  receivingSession: LookupSession | null
  timeline: TimelineEvent[]
  /** Warehouse places tenants only: the piece's place (null = no place yet) and whether Move applies. */
  place?: PlaceRef | null
  canPlace?: boolean
}

export interface TrackingLookupResult {
  type: 'tracking'
  trackingNumber: string
  shipmentId: string
  orderId: string
  orderNumber: string | null
  internalState: string
  pieces: Array<{ pieceId: string; barcode: string; status: string }>
}

// Identity only — deliberately not a second order-detail data path. The frontend
// resolves the order number here, then opens the SAME OrderDrawer (getOrder()/
// getOrderTimeline() -> GET /api/v1/orders/{id}) used everywhere else in the app.
export interface OrderLookupResult {
  type: 'order'
  orderId: string
  orderNumber: string | null
  /** S3d: the order's Shopify-native exchange shadows (#…-X1) — present only when it has any. */
  shopifyExchanges?: Array<{ orderId: string; orderNumber: string; status: string; state: 'live' | 'ended' }>
  /** S3d: the shadow number that was typed (the result is its original order). */
  matchedExchange?: string
}

/** Flexible labeling: a printed label code no piece carries yet (issued, not tagged in Tag stock / packing). */
export interface LabelCodeLookupResult {
  type: 'label_code'
  code: string
  status: 'issued'
  /** 'factory' (slice 6): received only through its factory run — Lookup says so instead of "tag it". */
  kind?: 'pack' | 'tag' | 'factory' | 'replacement'
  variant: LookupVariant
  messageEn: string
  messageAr: string
}

/** Warehouse places: a scanned place sticker (a tenant with places only). */
export interface PlaceStickerLookupResult extends PlaceRef {
  type: 'place'; scanCode: string; archived: boolean; locationName: string; pieces: number
}

export type LookupResult = PieceLookupResult | TrackingLookupResult | OrderLookupResult | LabelCodeLookupResult
  | PlaceStickerLookupResult

export function lookup(q: string) {
  return request<LookupResult>(`/lookup?q=${encodeURIComponent(q)}`)
}

/** Lookup "Reprint label" failure — status 403 / 422 (code REPRINT_NOT_ALLOWED) / other. */
export class ReprintLabelError extends Error {
  constructor(public status: number, public code: string | null) {
    super(code ?? `HTTP ${status}`)
  }
}

/**
 * Reprints a piece's existing label (owner / manager) — same window.open(URL.createObjectURL(...))
 * PDF delivery as Receiving / Returns / Transfers.
 */
export async function reprintPieceLabel(pieceId: string): Promise<void> {
  const token = getAccessToken()
  const res = await fetch(`${BASE}/pieces/${encodeURIComponent(pieceId)}/label/reprint`, {
    method: 'POST',
    credentials: 'include',
    headers: token ? { Authorization: `Bearer ${token}` } : {},
  })
  if (!res.ok) {
    const body = await res.json().catch(() => null) as { code?: string } | null
    throw new ReprintLabelError(res.status, body?.code ?? null)
  }
  const blob = await res.blob()
  window.open(URL.createObjectURL(blob), '_blank')
}

// ── JWT role helper ───────────────────────────────────────────────────────────

function parseJwtPayload(jwtToken: string): Record<string, unknown> {
  try {
    const payload = jwtToken.split('.')[1]
    return JSON.parse(atob(payload.replace(/-/g, '+').replace(/_/g, '/')))
  } catch {
    return {}
  }
}

export function getRoleFromToken(): 'owner' | 'manager' | 'worker' | null {
  const t = getAccessToken()
  if (!t) return null
  const claims = parseJwtPayload(t)
  const role = claims['role']
  if (role === 'owner' || role === 'manager' || role === 'worker') return role
  return null
}

/** tenant claim of the CURRENT in-memory access token — used by StationGate's
 *  demo-only exit bypass (FR-DEMO) to tell the demo tenant apart from a real one.
 *  ISSUE 2 fix: JwtService.issueAccessToken() writes this claim as "tenant"
 *  (see identity/JwtService.java), not "tenantId" — the original wrong key meant
 *  this always returned null, so the demo-exit button never rendered for anyone. */
export function getTenantIdFromToken(): string | null {
  const t = getAccessToken()
  if (!t) return null
  const claims = parseJwtPayload(t)
  const tenantId = claims['tenant']
  return typeof tenantId === 'string' ? tenantId : null
}

/** `exp` claim (seconds since epoch) of an ARBITRARY token — unlike the two helpers
 *  above, takes the token explicitly rather than reading getAccessToken(), since it's
 *  used to validate a token that is NOT yet the in-memory one (a candidate rehydrated
 *  from sessionStorage — see App.tsx's useAuthRefresh). */
export function getJwtExpiry(token: string): number | null {
  const exp = parseJwtPayload(token)['exp']
  return typeof exp === 'number' ? exp : null
}

// ── Auth: signup ──────────────────────────────────────────────────────────────

export function signup(
  tenantName: string, name: string, email: string, phone: string, password: string, consent: boolean,
  attribution?: SignupAttribution,
  /** Bazar B9a — 'bazar' for /signup?for=bazar; omitted otherwise (the body is then exactly as before). */
  intent?: 'bazar'
) {
  return request<{ accessToken: string }>('/auth/signup', {
    method: 'POST',
    body: JSON.stringify({ tenantName, name, email, phone, password, consent, attribution, intent }),
  })
}

/**
 * Wizard entry — GET /api/v1/public/signup-config (no token): {bazarSignup} = BAZAR_SIGNUP_ENABLED. The signup page
 * shows "I'm here for the bazar" only when it is true; any failure reads as false.
 */
export async function getSignupConfig(): Promise<{ bazarSignup: boolean }> {
  try {
    const res = await fetch(`${BASE}/public/signup-config`)
    if (!res.ok) return { bazarSignup: false }
    const b = await res.json() as { bazarSignup?: unknown } | null
    return { bazarSignup: b?.bazarSignup === true }
  } catch {
    return { bazarSignup: false }
  }
}

// ── FR-DEMO Day 3: public live-demo start ───────────────────────────────────────
//
// POST /api/v1/public/demo/start is unauthenticated (no token, no cookie) and throws
// DemoException server-side on 400/429, mapped to a real HTTP status + {code,
// message_en, message_ar} body — same contract as TransferCommandError above. The
// shared request() helper drops the body on non-2xx, so this needs its own fetch,
// exactly like transferCommandRequest.
//
// The frontend must render message_en/message_ar AS-IS, never re-derive text from
// `code` (same rule as Transfers).

export interface DemoStartResponse {
  accessToken: string
  redirect: string
}

export class DemoStartError extends Error {
  code: string
  messageEn: string
  messageAr: string
  constructor(body: { code: string; message_en: string; message_ar: string }) {
    super(body.code)
    this.code = body.code
    this.messageEn = body.message_en
    this.messageAr = body.message_ar
  }
}

export async function demoStart(
  name: string, email: string, phone: string, consent: boolean
): Promise<DemoStartResponse> {
  const res = await fetch(`${BASE}/public/demo/start`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ name, email, phone, consent }),
  })
  if (!res.ok) {
    const body = await res.json().catch(() => null) as
      { code?: string; message_en?: string; message_ar?: string } | null
    if (body?.code && body.message_en != null && body.message_ar != null) {
      throw new DemoStartError(body as { code: string; message_en: string; message_ar: string })
    }
    throw new Error(`${res.status}: ${res.statusText}`)
  }
  return res.json()
}

// ── Worker Station Gate ─────────────────────────────────────────────────────────

export interface StationRosterEntry {
  id: string
  name: string
  locked: boolean
  lockedUntil: string | null
}

/** Any authenticated tenant user — including a worker-scoped token held after a reload. */
export function getStationRoster() {
  return request<StationRosterEntry[]>('/station/roster')
}

export type PinSwitchResult =
  | { ok: true; accessToken: string }
  | { ok: false; status: 401 | 423 }

/**
 * Deliberately a raw fetch, NOT request(): request()'s 401-retry interceptor treats any
 * 401 as "access token expired," silently refreshes, and retries once — a wrong PIN would
 * hit the retry's own 401 and get treated as "the refresh itself failed," hard-redirecting
 * to /login. A wrong PIN must surface as a wrong-PIN state in the gate, never a logout.
 */
export async function switchPin(userId: string, pin: string): Promise<PinSwitchResult> {
  const token = getAccessToken()
  const res = await fetch(BASE + '/auth/pin', {
    method: 'POST',
    credentials: 'include',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify({ userId, pin }),
  })
  if (res.status === 200) {
    const data: { accessToken: string } = await res.json()
    return { ok: true, accessToken: data.accessToken }
  }
  return { ok: false, status: res.status === 423 ? 423 : 401 }
}

// ── Connections status ────────────────────────────────────────────────────────

export type ShopifyConnectionType = 'oauth' | 'custom_app' | 'custom_app_cc' | null
export type ShopifyStoreStatus = 'connected' | 'needs_reauth' | 'error' | 'disconnected'

export interface ConnectionsStatus {
  shopify: {
    connected: boolean
    storeId: string | null
    shopDomain: string | null
    connectionType: ShopifyConnectionType
    status: ShopifyStoreStatus
    importStatus: string | null
    lastSyncAt: string | null
    /** The Traced location in Shopify (V196): null without a linked main warehouse. While it is not 'active',
     *  every stock update waits. */
    locationState?: 'active' | 'inactive' | 'deleted' | null
    /** L1b-1 — can Traced Main ship online orders (TracedShippingReadiness, server-side). null = no linked main warehouse. */
    tracedMainShipping?: TracedShippingReadiness | null
    /** L1b-1 — Traced Main's numeric Shopify location id (the owner's "Open the location" link). */
    tracedLocationNumber?: string | null
    /** Updates that used up their attempts while the location wasn't active — the owner's "Re-send failed updates". */
    resendableFailed?: number
    /** L1b-2 — the store's shipping model, for the wording: legacy "shipping profile", otherwise "shipping rates". */
    tracedShippingModel?: 'unknown' | 'legacy' | 'market_driven' | null
    /** L1b-2 — market-driven: the primary market's rate that lists Traced Main ("United States — Standard"). */
    tracedCoveredBy?: string | null
    /** L1b-2 — other active markets whose rates don't list Traced Main. Information, never a blocker. */
    tracedNotAddedFor?: string[]
    /** L1b-2 fix — what the market read said (TracedMarketCheck); null without a linked Traced Main. */
    tracedMarketCheck?: TracedMarketCheck | null
    /** L1b-2 — legacy: the General shipping profile's numeric id (the owner's deep link to it). */
    deliveryProfileNumber?: string | null
    /**
     * Owner only. openAppUrl: the store hasn't approved Traced's new REQUIRED permissions (Shopify-native returns S1) —
     * opening the app shows Shopify's prompt. marketsRequestUrl (L1b-2): a market-driven store hasn't granted the
     * OPTIONAL read_markets — Shopify's request URL asks for it. Each key is present only when it applies.
     * Shopify 2.2.2 (legacy install flow): reconnect / marketsReconnect replace the two URLs — the owner's Reconnect
     * (shopifyInitiate, with withMarkets for read_markets) asks Shopify for the permissions.
     */
    newPermissions?: { openAppUrl?: string; marketsRequestUrl?: string; reconnect?: boolean; marketsReconnect?: boolean }
  }
  bosta: {
    connected: boolean
    businessName: string | null
    pickupMode: string | null
    awbFormat: 'A4' | 'A6' | null
    awbLang: string | null
    /** Review mode (V130): the courier is simulated — connected is true with no Bosta account. */
    simulated?: boolean
  }
  oauthAvailable: boolean
  /** App Store requirement 2.3.1: the only way to add a store is installing Traced from its Shopify App Store listing
   *  (SHOPIFY_APP_STORE_LISTING_URL). null = not configured — the screens say where to install from, with no button. */
  appStoreListingUrl: string | null
}

export function getConnections() {
  return request<ConnectionsStatus>('/connections')
}

export function bostaUpdateSettings(settings: { awbFormat?: 'A4' | 'A6'; awbLang?: string }) {
  return request<void>('/bosta/settings', {
    method: 'PUT',
    body: JSON.stringify(settings),
  })
}

// ── Shopify initial-seed reconcile report (read only) ────────────────────────
//
// L1b-2 (2026-11-16): Traced no longer joins its location to a delivery profile — there is no activation call here or
// anywhere (DeliveryProfileMutationGuardTest). The owner adds it in Shopify; see ShippingRatesInstruction.

export interface ShopifyReconcileRow {
  variantId: string
  sku: string
  title: string
  tracedOnHand: number
  shopifyAvailable: number
  action: 'seed' | 'skip_nonzero' | 'noop'
}

export interface ShopifyReconcileReport {
  tracedLocationGid: string
  rows: ShopifyReconcileRow[]
}

/** Read-only — the initial-seed report. */
export function getShopifyInventoryReconcileReport() {
  return request<ShopifyReconcileReport>('/shopify/inventory/reconcile')
}

// ── Shopify OAuth: reconnect the tenant's own store ───────────────────────────
//
// App Store requirement 2.3.1 (2026-12-03): Traced never asks for a shop domain. /oauth/initiate reconnects the shop the
// account is already bound to — read on the server; nothing is sent. A store is ADDED only by installing Traced from the
// Shopify App Store. Errors are TransferCommandError (409 NO_LINKED_STORE, STORE_NOT_FOUND …).

// Build D — "I already have a Traced account": the pending link the embedded app parked in Shopify.
// The nonce goes in the request body, never a URL of these calls. Errors: 410 PENDING_LINK_INVALID,
// 409 SHOPIFY_SHOP_MISMATCH / SHOP_LINKED_ELSEWHERE (TransferCommandError), 403 for a non-owner.
export function shopifyPendingLinkPreview(link: string) {
  return transferCommandRequest<{ shopDomain: string; businessName: string }>('/shopify/pending-link/preview', {
    method: 'POST',
    body: JSON.stringify({ link }),
  })
}

export function shopifyPendingLinkConfirm(link: string) {
  return transferCommandRequest<{ shopDomain: string; redirectUrl: string }>('/shopify/pending-link/confirm', {
    method: 'POST',
    body: JSON.stringify({ link }),
  })
}

// Shopify 2.2.2 — the signed-out half of /connect/shopify#link=…: a merchant who installed from the App Store with no
// Traced account signs up right there. Plain fetch, never authFetch — these calls are public, so a 401 must never send
// the visitor to /login, and a token of another account must never ride along. The nonce goes in the body only.
async function publicPendingLinkCall<T>(path: string, body: unknown): Promise<T> {
  const res = await fetch(`${BASE}${path}`, {
    method: 'POST',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  })
  if (!res.ok) {
    const b = await res.json().catch(() => null) as
      { code?: string; message_en?: string; message_ar?: string } | null
    if (b?.code && b.message_en != null && b.message_ar != null) {
      throw new TransferCommandError(b as { code: string; message_en: string; message_ar: string })
    }
    throw new Error(`${res.status}: ${res.statusText}`)
  }
  return res.json()
}

export function shopifyPendingLinkPublicPreview(link: string) {
  return publicPendingLinkCall<{ shopDomain: string }>('/shopify/pending-link/public/preview', { link })
}

export function shopifyPendingLinkSignup(link: string, form: {
  tenantName: string; name: string; email: string; phone: string; password: string; consent: boolean
}) {
  return publicPendingLinkCall<{ accessToken: string; shopDomain: string }>(
    '/shopify/pending-link/public/signup', { link, ...form })
}

export function shopifyInitiate(opts?: { withMarkets?: boolean }) {
  return transferCommandRequest<{ consentUrl: string }>('/shopify/oauth/initiate', {
    method: 'POST',
    body: JSON.stringify(opts?.withMarkets ? { withMarkets: true } : {}),
  })
}

// ── Shopify: soft disconnect ────────────────────────────────────────────────

export function shopifyDisconnect(storeId: string) {
  return request<void>(`/shopify/stores/${storeId}/disconnect`, { method: 'POST' })
}

// ── The Traced location in Shopify (2026-10-30) ───────────────────────────────

/** Owner / manager: check the Traced location in Shopify now; a reactivation sends the held updates. */
export function checkShopifyLocation() {
  return request<{ locationState: 'active' | 'inactive' | 'deleted' }>('/shopify/location/check', { method: 'POST' })
}

/** Owner only: re-send the updates that used up their attempts while the Traced location wasn't active. */
export function resendShopifyLocationFailures() {
  return request<{ increments: number; pieceUpdates: number; applied: number }>(
    '/shopify/location/resend-failed', { method: 'POST' })
}

// ── Bosta connect ─────────────────────────────────────────────────────────────

export function bostaConnect(apiKey: string) {
  return request<{ accountId: string; webhookSecret: string }>('/bosta/connect', {
    method: 'POST',
    body: JSON.stringify({ apiKey }),
  })
}

export function bostaRegenerateSecret() {
  return request<{ accountId: string | null; webhookSecret: string }>('/bosta/regenerate-secret', {
    method: 'POST',
  })
}

// ── Bosta backfill sync ───────────────────────────────────────────────────────

export interface BostaBackfillStatus {
  lastBackfillAt: string | null
  lastBackfillTotal: number
  lastBackfillEnqueued: number
}

export function bostaSync(maxPages?: number) {
  return request<{ jobId: string; message: string }>('/bosta/sync', {
    method: 'POST',
    body: JSON.stringify({ maxPages: maxPages ?? null }),
  })
}

export function bostaGetSyncStatus() {
  return request<BostaBackfillStatus>('/bosta/sync/status')
}

// ── Onboarding checklist (FR-1.2) ────────────────────────────────────────────

export interface OnboardingStep {
  key: 'connect_shopify' | 'connect_bosta' | 'test_label' | 'first_receiving'
  done: boolean
  auto: boolean
  manual: boolean
}

export interface OnboardingStatus {
  steps: OnboardingStep[]
  allDone: boolean
  dismissed: boolean
}

export function getOnboardingStatus() {
  return request<OnboardingStatus>('/onboarding/status')
}

export function dismissOnboarding() {
  return request<void>('/onboarding/dismiss', { method: 'POST' })
}

export function setOnboardingStep(step: OnboardingStep['key'], checked: boolean) {
  return request<void>('/onboarding/steps', {
    method: 'POST',
    body: JSON.stringify({ step, checked }),
  })
}

// ── Tenant settings (FR-1.4) ──────────────────────────────────────────────────

/** Settings → Business label size; '60x12' = the jewelry rat-tail label (needs a 300 dpi printer). */
export type LabelSize = '40x25' | '50x25' | '60x12'

export interface TenantSettings {
  name: string
  pickupAddress: string | null
  labelSize: LabelSize
  defaultLanguage: 'ar' | 'en'
  timezone: string
  /** Pick & Pack S3 — how the store packs; owner-only to change. */
  pickPackMode: PickPackMode
  consentPrivacyVersion: string | null
  consentTermsVersion: string | null
  consentAcceptedAt: string | null
}

export type PickPackMode = 'order_queue' | 'waybill_scan'

/** Readable by every role (workers can't read /tenant/settings). */
export function getPickPackMode() {
  return request<{ mode: PickPackMode }>('/fulfill/mode')
}

export function getTenantSettings() {
  return request<TenantSettings>('/tenant/settings')
}

export function updateTenantSettings(settings: Partial<TenantSettings>) {
  return request<void>('/tenant/settings', {
    method: 'PUT',
    body: JSON.stringify(settings),
  })
}

// ── User management (FR-2.2) ──────────────────────────────────────────────────

export interface User {
  id: string
  name: string
  email: string | null
  role: 'owner' | 'manager' | 'worker'
  active: boolean
  created_at: string
}

export function listUsers() {
  return request<User[]>('/users')
}

export async function createUser(payload: {
  name: string
  email?: string
  role: string
  password?: string
  pin?: string
}) {
  const res = await authFetch('/users', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  })
  if (!res.ok) throw await refusal(res)
  return await res.json() as { id: string; name: string; role: string }
}

/** Kashier S6b — the codes whose message the screens show as sent (EN / AR). */
export const PLAN_LIMIT_CODES = ['PIECE_LIMIT_REACHED', 'USER_LIMIT_REACHED', 'LOCATION_LIMIT_REACHED',
  'PLAN_FEATURE_LOCKED'] as const

/** S6b: a line's warning — this receipt would pass the plan's piece limit (finalize decides). */
export interface PieceLimitWarning {
  code: 'PIECE_LIMIT_REACHED'
  limit: number
  counted: number
  adding: number
  remaining: number
  /** true = finalize will refuse; false = dry run (nothing refused yet). */
  refusing: boolean
}

/**
 * S6b: a refused response → a ServerMessageError for a plan-limit code (its EN / AR message is shown as sent), else the
 * plain `${status}: ${statusText}` Error request() throws (so every other refusal reads exactly as before).
 */
async function refusal(res: Response): Promise<Error> {
  const b = typeof res.json === 'function'
    ? await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    : null
  if (b?.code && (PLAN_LIMIT_CODES as readonly string[]).includes(b.code) && b.message_en) {
    return new ServerMessageError(res.status, b.code, b.message_en, b.message_ar)
  }
  return new Error(`${res.status}: ${res.statusText}`)
}

export function updateUser(id: string, payload: { name?: string; role?: string }) {
  return request<void>(`/users/${id}`, {
    method: 'PATCH',
    body: JSON.stringify(payload),
  })
}

export function deactivateUser(id: string) {
  return request<void>(`/users/${id}/deactivate`, { method: 'POST' })
}

// ── Self (shell identity) ─────────────────────────────────────────────────────

export interface Me {
  name: string
  email: string | null
  role: 'owner' | 'manager' | 'worker'
  /** App-wide Shopify upgrade notice (owner / manager only; always null for a worker). */
  shopifyUpgradeStage?: ShopifyUpgradeStage
  /** Onboarding gate (V186): what the tenant must still set up before using Traced (owner / manager; null for a worker). */
  setupStep?: SetupStep
  /** Grandfathered tenants: setup done but the main warehouse has no address yet — the soft banner. */
  warehouseAddressNeeded?: boolean
  /** O1: this user's tours done and sidebar pages opened (the blue "not opened yet" dots). */
  uiState?: { toursDone: string[]; pagesSeen: string[] }
  /** O5: the store has closed a pickup / received a return — the first-time tours' signal for every role. */
  hasEverClosedPickup?: boolean
  hasEverScannedReturn?: boolean
  /** Paid plans announcement — absent when off, for demo / review tenants, or once the date has passed. */
  paidPlansAnnouncement?: PaidPlansAnnouncement
  /** Paid-start day — owner / manager of a store with no plan, from its paid start date 00:00 until 03:00 Cairo the
   *  next day (TRACED_BILLING_PAID_START_DAY_ENABLED); absent otherwise. */
  paidStartDay?: PaidStartDay
  /** Kashier S6a — the owner's "renewal failed" bar; absent unless the subscription is past_due (and Pay now is on). */
  billingNotice?: BillingNotice
  /** Kashier S6b — present only while plan limits are enforced and the plan lacks a feature (hidden nav). */
  planFeatures?: PlanFeatures
  /** Kashier S6b — the owner's plan-limit bar (restricted, or 80 % / 100 %); absent otherwise. */
  planLimitNotice?: PlanLimitNotice
  /** Kashier S8 — the free trial bar (owner / manager while the trial runs); absent otherwise. While present, the
   *  paid plans announcement is absent for everyone in the store (one bar). */
  billingTrial?: BillingTrial
  /** The sidebar pieces card (owner / manager, billing on for the store); absent otherwise. */
  planUsage?: PlanUsage
  /** Free plan gate — setup (owner) / waiting (manager, worker) while gated; scheduled (owner / manager) from the
   *  confirm until the Shopify date. Absent otherwise. */
  freeGate?: FreeGateMe
}

/** /me freeGate. */
export type FreeGateMe =
  | { state: 'setup'; step: number; hideAt: string; defaultAt: string
      recommendedPlan?: { code: string; amountMinor: number; interval: string }
      counts: { users: number; locations: number; pieces: number } }
  | { state: 'waiting'; hideAt: string; defaultAt: string; ownerName: string | null; remindedAt?: string }
  | { state: 'scheduled'; hideAt: string; heldPieces: number; canPay: boolean }

/** /me planUsage — the effective plan and its pieces (limit null = unlimited). state = the effective plan's source. */
export interface PlanUsage {
  /** null while unlimited by rule (before paid plans start). */
  planCode: string | null
  state: 'subscription' | 'trial' | 'free' | 'before_paid_start'
  pieces: { used: number; limit: number | null }
  /** Days left while the free trial runs; null otherwise. */
  trialDaysLeft: number | null
}

/** Kashier S8: the running free Max trial. Dates are YYYY-MM-DD (Cairo). */
export interface BillingTrial {
  trialEndsAt: string
  /** The first day on Free (= BillingLaunch.paidStartDate). */
  paidStartDate: string
  /** The last trial day (paidStartDate − 1). */
  lastDay: string
  daysLeft: number
  showBar: boolean
  /** Owner only: "Choose a plan" on the bar. */
  canChoosePlan: boolean
}

/** Kashier S8: the signed-in user's dismiss of the trial bar. Returns the fresh /me value. */
export function recordBillingTrialBarDismissed() {
  return request<BillingTrial>('/me/billing-trial', { method: 'POST', body: JSON.stringify({ action: 'bar_dismissed' }) })
}

/** S6b: the plan's features — a `false` hides the feature (Analytics nav, "New bazar"). */
export interface PlanFeatures {
  analytics: boolean
  bazarPos: boolean
}

/** S6b: restricted = on Free and over one of its limits (only adds are refused); limit_80 / limit_100 = how close. */
export interface PlanLimitNotice {
  kind: 'restricted' | 'limit_80' | 'limit_100'
  dimension: PlanDimension
  used: number
  limit: number
  /** restricted only: the plan whose limits apply, and EVERY dimension over (in pieces, users, locations order). */
  planCode?: string
  over?: { dimension: PlanDimension; used: number; limit: number }[]
}

export type PlanDimension = 'pieces' | 'users' | 'locations'

/** S6a: the subscription is past_due — the account moves to Free at `downgradeAt` (an instant; 03:00 Cairo). */
export interface BillingNotice {
  kind: 'past_due'
  /** declined = a renewal the bank declined (Pay now works); other = e.g. a chargeback (contact support). */
  reason: 'declined' | 'other'
  downgradeAt: string
}

/** The tenant's paid start date (YYYY-MM-DD, BillingLaunch.paidStartDate) and what this user should see. */
export interface PaidPlansAnnouncement {
  paidStartDate: string
  /** The configured launch date (TRACED_BILLING_PAID_START_DATE) — same date = "start on", else "for your account on". */
  launchDate?: string
  showBar: boolean
  /** Owner / manager only, until they press "Got it" (once per user, any device). */
  showPopup: boolean
  /** TRACED_SUPPORT_CONTACT — only while the popup shows, only when set. */
  supportContact?: string
}

/** Paid-start day (2026-12-09): the store moves to Free at `deadline` (03:00 Cairo the day after the paid start date). */
export interface PaidStartDay {
  paidStartDate: string
  /** ISO instant. */
  deadline: string
  /** "3:00 AM (Cairo time) on Friday 11 December" / "tonight at 3:00 AM (Cairo time)" — fits after "before". */
  deadlineText: { en: string; ar: string }
  /** The owner (Subscribe now / Choose a plan); a manager is told to ask the owner. */
  canChoosePlan: boolean
  /** Always true on the day (2026-12-10: the popup shows on every page load; closing it is remembered in memory only). */
  showPopup: boolean
}

/** Paid plans announcement: the signed-in user's own popup seen / bar dismissed. Returns the fresh value. */
export function recordPaidPlansAnnouncement(action: 'popup_seen' | 'bar_dismissed') {
  return request<PaidPlansAnnouncement>('/me/paid-plans-announcement', { method: 'POST', body: JSON.stringify({ action }) })
}

/** O1: record a tour done or a page opened for the signed-in user (idempotent; whitelisted ids). */
export function recordUiState(body: { tourDone?: string; pageSeen?: string }) {
  return request<{ toursDone: string[]; pagesSeen: string[] }>('/me/ui-state', { method: 'POST', body: JSON.stringify(body) })
}

export type ShopifyUpgradeStage = 'upgrade' | 'delete_old_app' | null

export type SetupStep = 'shopify' | 'address' | null

// ── Onboarding progress (O1, V220) ────────────────────────────────────────────

export interface OnboardingProgressStep {
  key: 'shopify' | 'address' | 'first_receiving' | 'courier' | 'test_label'
  done: boolean
  skippable: boolean
  skipped: boolean
}

export interface OnboardingProgress {
  steps: OnboardingProgressStep[]
  tasks: { key: string; tried: boolean }[]
  card: 'full' | 'slim' | 'hidden'
  pickPackChosen: boolean
  labelingPace: number | null
  setupIntroSeen?: boolean
  /** O3: true once the card state was written through PATCH (the auto-slim never overrides a choice). */
  cardChosen?: boolean
  /** O3: when the onboarding gate was finished (UTC ISO), null before. */
  setupCompletedAt?: string | null
  /** O3: an active Bosta account. */
  bostaConnected?: boolean
}

export type OnboardingPrefsPatch = Partial<{
  card: 'full' | 'slim' | 'hidden'
  skipped: ('courier' | 'test_label')[]
  pickPackChosen: boolean
  testLabelPrinted: boolean
  labelingPace: number
  setupIntroSeen: boolean
}>

/** Owner / manager. */
export function getOnboardingProgress() {
  return request<OnboardingProgress>('/onboarding/progress')
}

/** O4: the guided first receiving's "Start with one product" — the variant with the most Shopify stock that Traced
 *  knows (read-only on the server; null when there's nothing to suggest or the read failed). */
export interface ReceivingSuggestion {
  variantId: string
  shopifyQuantity: number
  /** On hand at the Traced Main location in Shopify; null when unknown. */
  mainOnHand: number | null
}

/** Owner / manager. */
export function getReceivingSuggestion() {
  return request<{ suggestion: ReceivingSuggestion | null }>('/onboarding/receiving-suggestion')
}

/** Owner / manager — whitelisted keys only (anything else → 400). `skipped` replaces the stored list. */
export function patchOnboardingPrefs(patch: OnboardingPrefsPatch) {
  return request<OnboardingProgress>('/onboarding/prefs', { method: 'PATCH', body: JSON.stringify(patch) })
}

/** "Log out" — THIS device only: ends this device's session (and its phone pairing when
 *  {@code deviceId} — the browser's station device id — is given). Other devices, a station
 *  tablet above all, keep working. */
export function logoutThisDevice(deviceId?: string) {
  const q = deviceId ? `?deviceId=${encodeURIComponent(deviceId)}` : ''
  return request<void>(`/auth/logout${q}`, { method: 'POST' })
}

/** "Log out of all devices" — ends every session of this account, station tablets included. */
export function logoutAllDevices() {
  return request<void>('/auth/logout-all', { method: 'POST' })
}

export function getMe() {
  return request<Me>('/me')
}

/** The owner's "I've deleted the old custom app" (204; 409 NOT_AWAITING_DELETION when not in that stage). */
export function confirmCustomAppDeleted() {
  return request<void>('/shopify/custom-app-deletion/confirm', { method: 'POST' })
}

// ── Open-exceptions count (shell notification bell) ───────────────────────────
// count is unchanged — the shell nav badge keeps reading it as before. critical/
// warning are a backward-compatible addition for the Overview dashboard's
// severity-split widget (4-tier severity collapsed to 2 buckets server-side).

export function getExceptionsCount() {
  return request<{ count: number; critical: number; warning: number }>('/exceptions/count')
}

// ── Inventory summary (FR-15.1) ───────────────────────────────────────────────

export interface InventoryStatusCount {
  status: string
  count: number
}

export interface InventorySummary {
  groupA: InventoryStatusCount[]
  groupB: InventoryStatusCount[]
}

export function getInventorySummary() {
  return request<InventorySummary>('/inventory/summary')
}

// ── Overview dashboard (FR-Overview) ────────────────────────────────────────
// Live per-status totals — a pure per-status GROUP BY, distinct from the
// summary() groupA/groupB above (groupB is a 30-day window, not live).
// All 13 piece_status values are present as keys, zero-filled.

export interface StatusTotals {
  statusCounts: Record<string, number>
}

export function getStatusTotals() {
  return request<StatusTotals>('/inventory/status-totals')
}

// Low-stock count + inventory value — deliberately separate from status-totals
// (different join, different cost). variantsCosted/variantsTotal let the
// caller show a "based on N of M variants costed" caveat instead of a
// misleading "EGP 0" when nothing is costed yet.
export interface Valuation {
  lowStockCount: number
  inventoryValue: number
  variantsCosted: number
  variantsTotal: number
}

export function getValuation() {
  return request<Valuation>('/inventory/valuation')
}

// Fulfillment funnel — today, bucketed via the SAME OrderStatusDeriver every
// other order-status surface uses server-side. Never re-derive this client-side.
export interface FunnelCounts {
  newCount: number
  picking: number
  packed: number
  courier: number
  delivered: number
  // Shipped with another carrier and still pre-pack in Traced (V139) — not counted in newCount.
  shippedElsewhere: number
}

export function getOrdersFunnel() {
  return request<FunnelCounts>('/orders/funnel')
}

// All-time orders summary (Orders list tile row) — bucketed server-side via the SAME
// OrderStatusDeriver every other order-status surface uses. Never re-derive this client-side.
export interface OrderSummaryCounts {
  total: number
  processing: number
  withCourier: number
  delivered: number
  returned: number
  /** Distinct orders with ≥ 1 open alert — the same set /orders?attention=true lists. Not the bell's alert count. */
  needsAttention: number | null
}

export function getOrdersSummary() {
  return request<OrderSummaryCounts>('/orders/summary')
}

// Throughput — fixed 30d window (received vs handed-to-courier), from piece_events.
export interface ThroughputDay {
  date: string
  received: number
  shipped: number
}

export function getThroughput() {
  return request<ThroughputDay[]>('/inventory/throughput')
}

// Recent activity — receiving + stock-take only (pickups excluded, no actor
// column). Rendered through i18n templates client-side, never stored English.
export interface ActivityItem {
  type: 'receiving' | 'stock_take'
  refId: string
  refCode: string | null
  actorName: string | null
  locationName: string | null
  occurredAt: string
  pieceCount: number | null
}

export function getRecentActivity(limit?: number) {
  return request<ActivityItem[]>(`/activity/recent${limit ? `?limit=${limit}` : ''}`)
}

// Returns-pending total — the awaiting-inspection tile reads .total, never a
// page's .items.length (page length undercounts past the first page).
export interface ReturnsPendingPage {
  items: unknown[]
  total: number
}

export function getReturnsPendingTotal() {
  return request<ReturnsPendingPage>('/returns/pending?size=1')
}

// ── Overview trends + top-selling SKUs (FR-Overview §2) ────────────────────
// trends(): 5 metrics × 14 zero-filled Cairo-days, live-aggregated server-side —
// never re-derive today/yesterday/deltaPct client-side. deltaPct is null (not 0,
// not a fabricated %) whenever yesterday=0. "exceptions" here is a FLOW count
// (opened today, 12 event-based detectors only) — distinct from the shell's
// notification badge (getExceptionsCount(), a STOCK count of currently-open
// exceptions). The two numbers are expected to diverge; never reconcile them.

export interface TrendPoint {
  date: string
  count: number
}

export interface MetricTrend {
  metric: 'orders' | 'delivered' | 'returns' | 'exchanges' | 'exceptions'
  total: number
  series: TrendPoint[]
}

// from/to are ISO local dates (YYYY-MM-DD), inclusive. Omit both for the
// backend's own default (Last 7 days). The 14-day `series` on every metric is
// unaffected by from/to — only `total` is scoped to the requested range.
export function getOverviewTrends(from?: string, to?: string) {
  const params = new URLSearchParams()
  if (from) params.set('from', from)
  if (to) params.set('to', to)
  const qs = params.toString()
  return request<MetricTrend[]>(`/overview/trends${qs ? `?${qs}` : ''}`)
}

export interface LateToPack {
  overdue: number
  over48: number
}

// Live state — NOT scoped by the date-range picker.
export function getLateToPack() {
  return request<LateToPack>('/overview/late-to-pack')
}

export interface TopSku {
  sku: string | null
  title: string
  imageUrl: string | null
  units: number
}

export function getOverviewTopSkus() {
  return request<TopSku[]>('/overview/top-skus')
}

// ── Inventory screen (Phase A backend) ────────────────────────────────────────
// Every field named committed/available/onHand below is exactly what
// VariantStockService computed — no client-side re-derivation. committed is
// nullable by design (Phase A location-scoping rule): it's order demand, which
// has no location until a piece is scanned, so it's null whenever a query is
// location-scoped rather than tenant-wide.

export type ShopifySyncStatus = 'synced' | 'pending' | 'failed' | 'none'

export interface InventoryStockVariant {
  id: string
  title: string
  sku: string | null
  price: number | null
  onHand: number
  committed: number | null
  /** null at a location other than the main warehouse — nothing there can be picked. */
  available: number | null
  shopifySync: ShopifySyncStatus
  /** Deleted variants Part B: present (true) only when the variant was deleted in Shopify and still holds pieces. */
  shopifyDeleted?: true
}

// ── Deleted variants Part B — move a deleted Shopify variant's pieces to its live twin ──

export interface RemapCandidate {
  variantId: string
  title: string
  sku: string | null
  /** would_apply | refused */
  status: string
  reason: string | null
  moving: Record<string, number> | null
}

export interface RemapCandidates {
  variantId: string
  productTitle: string
  title: string
  shopifyDeleted: boolean
  candidates: RemapCandidate[]
}

export function getRemapCandidates(variantId: string) {
  return request<RemapCandidates>(`/variants/${variantId}/remap-candidates`)
}

export function remapVariant(variantId: string, toVariantId: string) {
  return request<unknown>(`/variants/${variantId}/remap`, {
    method: 'POST',
    body: JSON.stringify({ toVariantId }),
  })
}

export interface InventoryStockProduct {
  id: string
  title: string
  imageUrl: string | null
  status?: string | null
  onHand: number
  committed: number | null
  available: number | null
  variants: InventoryStockVariant[]
}

export interface InventoryStockPage {
  items: InventoryStockProduct[]
  nextCursor: string | null
}

export function getInventoryStock(params: {
  q?: string
  locationId?: string
  lowStockOnly?: boolean
  status?: string[]
  cursor?: string
  size?: number
  /** Warehouse places S5 — with a location only: pieces in that place (a zone / rack: everything under it). */
  placeId?: string
  /** S5 — with a location only: pieces with no place yet. */
  noPlace?: boolean
}) {
  const q = new URLSearchParams()
  if (params.q)            q.set('q', params.q)
  if (params.placeId)      q.set('placeId', params.placeId)
  if (params.noPlace)      q.set('noPlace', 'true')
  if (params.locationId)   q.set('locationId', params.locationId)
  if (params.lowStockOnly) q.set('lowStockOnly', 'true')
  if (params.status?.length) q.set('status', params.status.join(','))
  if (params.cursor)       q.set('cursor', params.cursor)
  if (params.size != null) q.set('size', String(params.size))
  return request<InventoryStockPage>(`/inventory/stock?${q}`)
}

export interface InventoryLocationStock {
  locationId: string
  locationName: string
  /** null for a location other than the main warehouse (onHand = pieces physically there). */
  available: number | null
  onHand: number
  /** B3: damaged pieces there (a non-main location; absent when none) — never in onHand. */
  damaged?: number
}

export interface InventoryVariantMovement {
  id: string
  triggerType: string
  delta: number | null
  status: string
  locationName: string
  createdAt: string
  appliedAt: string | null
}

export interface InventoryVariantBreakdown {
  variantId: string
  onHand: number
  committed: number
  available: number
  locations: InventoryLocationStock[]
  recentMovements: InventoryVariantMovement[]
  /** Flexible labeling tenants only: available pieces, labeled vs untagged. */
  pieceSplit?: { available: number; labeled: number; untagged: number }
}

export function getInventoryVariantBreakdown(variantId: string) {
  return request<InventoryVariantBreakdown>(`/inventory/variants/${variantId}/breakdown`)
}

export interface InventoryPhaseCounts {
  /** Kashier S7b — pieces held by the plan; absent when 0. */
  heldByPlan?: number
  inWarehouse: number
  onTheWayOut: number
  delivered: number
  comingBack: number
  problem: number
}

export function getInventoryBreakdown() {
  return request<InventoryPhaseCounts>('/inventory/breakdown')
}

export interface InventoryPieceRow {
  id: string
  barcode: string
  variantTitle: string
  sku: string | null
  productTitle: string
  orderNumber: string | null
  trackingNumber: string | null
  locationName: string | null
  lastEventAt: string | null
}

export interface InventoryPiecePage {
  items: InventoryPieceRow[]
  nextCursor: string | null
  /** Untagged pieces matching the filters, left out of items (first page, only when > 0). */
  untaggedCount?: number
}

export function getInventoryPieces(params: {
  status: string
  variantId?: string
  locationId?: string
  cursor?: string
  size?: number
  placeId?: string
  noPlace?: boolean
}) {
  const q = new URLSearchParams()
  q.set('status', params.status)
  if (params.placeId)      q.set('placeId', params.placeId)
  if (params.noPlace)      q.set('noPlace', 'true')
  if (params.variantId)    q.set('variantId', params.variantId)
  if (params.locationId)   q.set('locationId', params.locationId)
  if (params.cursor)       q.set('cursor', params.cursor)
  if (params.size != null) q.set('size', String(params.size))
  return request<InventoryPiecePage>(`/inventory/pieces?${q}`)
}

/** 'stock_take' rows are session-grain — variant/sku/variantTitle/productTitle are
 *  null by design (per-variant payload decomposition is a documented backend
 *  fast-follow). Render at session grain, not a fake per-variant row. */
export interface InventoryMovementRow {
  id: string
  source: 'adjustment' | 'stock_take'
  triggerType: string | null
  variantId: string | null
  sku: string | null
  variantTitle: string | null
  productTitle: string | null
  locationName: string | null
  delta: number | null
  syncStatus: 'synced' | 'pending' | 'failed'
  createdAt: string
  appliedAt: string | null
}

export interface InventoryMovementPage {
  items: InventoryMovementRow[]
  nextCursor: string | null
}

export function getInventoryMovements(params: { cursor?: string; size?: number } = {}) {
  const q = new URLSearchParams()
  if (params.cursor)        q.set('cursor', params.cursor)
  if (params.size != null)  q.set('size', String(params.size))
  return request<InventoryMovementPage>(`/inventory/movements?${q}`)
}

// ── Manual adjustments (FR-13) ────────────────────────────────────────────────

export type AdjustReason =
  | 'cycle_count_missing'
  | 'damaged_in_storage'
  | 'sample_giveaway'
  | 'theft_suspected'
  | 'receiving_correction'
  | 'other'

export const ADJUST_REASONS: AdjustReason[] = [
  'cycle_count_missing',
  'damaged_in_storage',
  'sample_giveaway',
  'theft_suspected',
  'receiving_correction',
  'other',
]

export interface PieceCommittedError {
  error: 'PIECE_COMMITTED'
  orderId: string
  orderNumber: string
}

export function adjustPiece(
  pieceId: string,
  toStatus: 'lost' | 'damaged' | 'destroyed' | 'available',
  reason: AdjustReason,
  note?: string,
) {
  return request<void>(`/pieces/${pieceId}/adjust`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ toStatus, reason, note }),
  })
}

export function releasePieceForAdjust(pieceId: string) {
  return request<void>(`/pieces/${pieceId}/release-for-adjust`, { method: 'POST' })
}

// ── Void / On Hold (FR-13.x) ───────────────────────────────────────────────────

export type VoidReason = 'receiving_overcount' | 'duplicate_entry' | 'other'

export const VOID_REASONS: VoidReason[] = ['receiving_overcount', 'duplicate_entry', 'other']

export type HoldReason = 'quality_check' | 'quarantine' | 'repair' | 'other'

export const HOLD_REASONS: HoldReason[] = ['quality_check', 'quarantine', 'repair', 'other']

export function voidPiece(pieceId: string, reason: VoidReason, note?: string) {
  return request<void>(`/pieces/${pieceId}/void`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ reason, note }),
  })
}

export function holdPiece(pieceId: string, reason: HoldReason, note?: string) {
  return request<{ holdEventId: string }>(`/pieces/${pieceId}/hold`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ reason, note }),
  })
}

export function unholdPiece(pieceId: string) {
  return request<void>(`/pieces/${pieceId}/unhold`, { method: 'POST' })
}

// ── Back to good (damaged → available, manager+) ──────────────────────────────

export type RestoreReason = 'repaired' | 'mis_graded' | 'other'

export const RESTORE_REASONS: RestoreReason[] = ['repaired', 'mis_graded', 'other']

export function restorePiece(pieceId: string, reason: RestoreReason, note?: string) {
  return request<void>(`/pieces/${pieceId}/restore`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ reason, note }),
  })
}

// ── Sold / Not sold (C1 — a sale outside Shopify, manager+) ───────────────────

export function markPieceSold(pieceId: string, note?: string) {
  return request<void>(`/pieces/${pieceId}/sold`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ note }),
  })
}

export function markPieceNotSold(pieceId: string) {
  return request<void>(`/pieces/${pieceId}/not-sold`, { method: 'POST' })
}

// ── Lookup Exchange (C2 — a merchant exchange from Lookup, stores with their own courier) ──

export interface LookupExchangeOrder {
  id: string
  number: string
  customerName: string | null
  deliveredAt: string | null
  carrierName: string | null
  itemCount: number
}

export type LookupReturnable =
  | { kind: 'piece'; pieceId: string; shortCode: string | null; variantId: string; productTitle: string; variantTitle: string }
  | { kind: 'unit'; orderItemId: string; unitNo: number; variantId: string; productTitle: string; variantTitle: string }

export interface LookupExchangeCreate {
  orderId: string
  returningPieceId?: string
  returningOrderItemId?: string
  returningUnitNo?: number
  reasonCode?: string
  carrier?: string
  outboundTrackingNumber?: string
  returnTrackingNumber?: string
}

export interface LookupExchangeCreated {
  requestId: string
  reference: string
  replacementOrderNumber: string
  dispatched: boolean
}

export function searchLookupExchangeOrders(q: string) {
  return transferCommandRequest<LookupExchangeOrder[]>(`/lookup-exchange/orders?q=${encodeURIComponent(q)}`)
}

export function getLookupReturnables(orderId: string) {
  return transferCommandRequest<LookupReturnable[]>(`/lookup-exchange/orders/${orderId}/returnables`)
}

export function createLookupExchange(pieceId: string, body: LookupExchangeCreate) {
  return transferCommandRequest<LookupExchangeCreated>(`/pieces/${pieceId}/exchange`, {
    method: 'POST', body: JSON.stringify(body),
  })
}

/** Cancel exchange — only before the replacement left (409 REPLACEMENT_LEFT after). */
export function cancelLookupExchange(requestId: string) {
  return transferCommandRequest<void>(`/return-requests/${requestId}/cancel-exchange`, { method: 'POST' })
}

// ── Blocklist (FR-7.9) ────────────────────────────────────────────────────────

export interface BlocklistEntry {
  id: string
  phoneCanonical: string
  reason: string
  source: 'manual' | 'bosta_rejected'
  createdBy: string | null
  createdAt: string
}

export function listBlocklist() {
  return request<BlocklistEntry[]>('/blocklist')
}

export function addToBlocklist(phone: string, reason: string) {
  return request<BlocklistEntry>('/blocklist', {
    method: 'POST',
    body: JSON.stringify({ phone, reason }),
  })
}

export function removeFromBlocklist(id: string) {
  return request<void>(`/blocklist/${id}`, { method: 'DELETE' })
}

// ── FR-7.4 / FR-7.8a: hold management ────────────────────────────────────────

/** FR-7.4 — Manually hold an order with a required reason (OWNER/MANAGER). */
export function holdOrder(orderId: string, reason: string) {
  return request<void>(`/fulfill/${orderId}/hold`, {
    method: 'POST',
    body: JSON.stringify({ reason }),
  })
}

/** FR-7.4 / FR-7.8a — Release any hold (manual or blocked-customer) (OWNER/MANAGER). */
export function releaseOrderHold(orderId: string) {
  return request<void>(`/fulfill/${orderId}/release-hold`, { method: 'POST' })
}

// ── FR-7.5: COD editing ───────────────────────────────────────────────────────

/** FR-7.5 — Update COD amount while order is new/ready_to_pick (OWNER/MANAGER). */
export function updateOrderCod(orderId: string, amount: number) {
  return request<void>(`/fulfill/${orderId}/cod`, {
    method: 'PATCH',
    body: JSON.stringify({ amount }),
  })
}

// FR-9.12/9.13 — POST /api/v1/fulfill/{orderId}/cancel (FulfillController.cancelOrder(),
// backed by FulfillService.CancelResult). Was previously pointed at the non-existent
// /orders/{id}/cancel — never called from any UI until now, so the wrong path went
// unnoticed; fixed here as part of wiring up the drawer's Cancel button.
// C2: a refusal that carries {code, message_en, message_ar} (e.g. LOOKUP_EXCHANGE_ORDER — the replacement order of a
// Lookup exchange) throws ServerMessageError so the drawer shows it; a bare 409 / other error keeps the old
// `${status}: ${statusText}` Error.
/** 2026-11-07 — "Shipped outside Traced": moves the order's held pieces out of custody (owner / manager). */
export async function markShippedOutsideTraced(orderId: string): Promise<{ pieces: number; target: string }> {
  const res = await authFetch(`/orders/${orderId}/shipped-outside-traced`, {
    method: 'POST', credentials: 'include', headers: { 'Content-Type': 'application/json' },
  })
  if (!res.ok) throw new Error(`${res.status}`)
  return res.json()
}

/** Bug 2 (2026-11-16): an untracked unit marked Arrived in Scan returns, for the order drawer (owner / manager). */
export interface UntrackedArrival {
  intakeId: string
  orderItemId: string
  unitNo: number
  condition: 'sellable' | 'damaged'
  awb: string
  markedBy: string | null
  markedAt: string
  /** Why it can't be undone from the drawer: received into stock, or its Scan returns session is still open. */
  undoBlocked: 'received' | 'session_open' | null
}

/** null when the caller may not see them (a worker: 403). */
export async function getUntrackedArrivals(orderId: string): Promise<UntrackedArrival[] | null> {
  const res = await authFetch(`/orders/${orderId}/untracked-arrivals`, { credentials: 'include' })
  if (res.status === 403) return null
  if (!res.ok) throw new Error(`${res.status}`)
  return res.json()
}

export async function undoUntrackedArrival(orderId: string, intakeId: string): Promise<void> {
  const res = await authFetch(`/orders/${orderId}/untracked-arrivals/${intakeId}/undo`, {
    method: 'POST', credentials: 'include', headers: { 'Content-Type': 'application/json' }, body: '{}',
  })
  if (!res.ok) throw new Error(`${res.status}`)
}

export async function cancelOrder(orderId: string) {
  const res = await authFetch(`/fulfill/${orderId}/cancel`, {
    method: 'POST', credentials: 'include', headers: { 'Content-Type': 'application/json' },
  })
  if (!res.ok) {
    const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    if (b?.code && b.message_en) throw new ServerMessageError(res.status, b.code, b.message_en, b.message_ar)
    throw new Error(`${res.status}: ${res.statusText}`)
  }
  return res.json() as Promise<{ status: string; message: string; remainingPacked: number }>
}

// ── Variant search (Receiving's autocomplete, reused by stock-take) ────────
// GET /receiving/variants/search — despite the /receiving namespace this is a
// generic active-variant search (SKU/title/product), not receiving-scoped.
// Receiving.tsx itself still uses its own inline fetch helper (not this
// function) — this wrapper exists for stock-take's variant-subset picker,
// per the decision to route all stock-take calls through api.ts.

export interface VariantMatch {
  id: string
  title: string
  sku: string | null
  product_title: string
}

export function searchVariants(query: string) {
  return request<VariantMatch[]>(`/receiving/variants/search?q=${encodeURIComponent(query)}`)
}

// ── FR-21: Stock Taking ────────────────────────────────────────────────────

export type StockTakeStatus = 'open' | 'finalized' | 'cancelled'
export type StockTakeScopeType = 'all' | 'variant_subset'
export type StockTakeCondition = 'good' | 'damaged'
export type StockTakeClassification =
  | 'match' | 'condition_mismatch' | 'unexpected_resurfaced' | 'out_of_scope' | 'unknown'
  /** Warehouse places S5 (places only): a place sticker — not a counted scan. */
  | 'place_set' | 'place_refused'
/** found / lost were removed 2026-10-27 (a missed piece is scanned; finalize writes off the rest). */
export type StockTakeResolveAction = 'mark_damaged'
export type StockTakeSyncStatus =
  'pending' | 'pushed' | 'failed' | 'failed_ambiguous' | 'nothing_to_push' | 'superseded_by_seed'

export interface StockTakeSessionSummary {
  sessionId: string
  status: StockTakeStatus
  scopeType: StockTakeScopeType
  openedBy: string
  openedByName: string | null
  openedAt: string
  coveragePercent: number
  counted: number
  expected: number
}

export function listStockTakeSessions() {
  return request<StockTakeSessionSummary[]>('/stock-takes/sessions')
}

export interface StockTakeSummaryCounts {
  countsThisMonth: number
  piecesWrittenOff: number
  avgVariancePercent: number | null
  openSessions: number
}

export function getStockTakeSummary() {
  return request<StockTakeSummaryCounts>('/stock-takes/summary')
}

export interface StockTakeSyncDelta {
  variantId: string
  variantTitle: string
  sku: string
  delta: number
}

export interface StockTakeShopifySync {
  status: StockTakeSyncStatus
  deltas: StockTakeSyncDelta[]
  referenceDocumentUri: string
  pushedAt: string | null
  error: string | null
}

export interface StockTakeSessionDetail {
  sessionId: string
  status: StockTakeStatus
  scopeType: StockTakeScopeType
  locationId: string
  completeCount: boolean
  openedBy: string
  openedByName: string | null
  openedAt: string
  finalizedBy: string | null
  finalizedByName: string | null
  finalizedAt: string | null
  note: string | null
  shopifySync: StockTakeShopifySync | null
  /** Every piece this session wrote off in Traced (any origin). */
  writtenOff?: number
  /** Units actually decremented in Shopify by this session's push (0 until it is pushed). */
  pushedToShopify?: number
  /** Flexible labeling slice 7: what the counting screen counts — BLIND (no expected number); switch on only. */
  untagged?: StockTakeUntaggedCount[]
  /** Warehouse places S5: the place being counted (present once a place sticker was scanned). */
  countingPlace?: PlaceRef
  /** 123ru7v3w65: open transfers into / out of the location with in-scope pieces (open sessions, non-empty only). */
  openTransfers?: StockTakeOpenTransfer[]
}

/** 123ru7v3w65 — a transfer with in-scope pieces coming INTO the count's location (not received yet) or going OUT of
 *  it (scanned out, not sent yet). Information only: it never blocks opening a count. */
export interface StockTakeOpenTransfer {
  id: string
  mode: 'round_trip' | 'relocate_out' | 'relocate_return'
  status: 'preparing' | 'sent' | 'reconciling'
  direction: 'inbound' | 'outbound'
  from: string | null
  to: string | null
  pieceCount: number
}

/** 123ru7v3w65 — before opening: the same warning for a chosen scope (no variantIds = every variant). */
export function previewStockTakeOpenTransfers(variantIds?: string[]) {
  const q = variantIds && variantIds.length > 0 ? `?variantIds=${variantIds.map(encodeURIComponent).join(',')}` : ''
  return request<{ locationId: string; openTransfers: StockTakeOpenTransfer[] }>(`/stock-takes/open-transfers${q}`)
}

/** 123ru7v3w65 — why an out_of_scope piece isn't in this count (absent when nothing fits). */
export type StockTakeOutOfScopeReason =
  | 'ON_TRANSFER_INBOUND' | 'ON_TRANSFER_OUTBOUND' | 'LEFT_CUSTODY' | 'WRITTEN_OFF'
  | 'MOVED_AWAY' | 'OTHER_LOCATION' | 'OTHER_VARIANT'

/** Flexible labeling slice 7 — the counting screen's row: which product to count and what was typed. Blind. */
export interface StockTakeUntaggedCount {
  variantId: string
  variantTitle: string
  sku: string | null
  productTitle: string
  counted: number | null
}

/**
 * Flexible labeling slice 7 — one variant's untagged count. Open session: expected is live and writeOff is what
 * finalize would write off now (counted short, oldest first). Finalized: what finalize compared with and did.
 * counted null = not typed yet (blocks finalize while expected > 0).
 */
export interface StockTakeUntaggedRow extends StockTakeUntaggedCount {
  expected: number
  writeOff: number
  extra: number
}

/** The counting screen's rows — blind. */
export function getStockTakeUntaggedCounts(sessionId: string) {
  return requestReadable<StockTakeUntaggedCount[]>(`/stock-takes/sessions/${sessionId}/untagged-counts`)
}

/** counted null clears the count. A refusal carries its own words (ServerMessageError). */
export function setStockTakeUntaggedCount(sessionId: string, variantId: string, counted: number | null) {
  return requestReadable<{ sessionId: string; variantId: string; counted: number | null }>(
    `/stock-takes/sessions/${sessionId}/untagged-counts/${variantId}`,
    { method: 'PUT', body: JSON.stringify({ counted }) })
}

export function getStockTakeSession(sessionId: string) {
  return request<StockTakeSessionDetail>(`/stock-takes/sessions/${sessionId}`)
}

export interface OpenStockTakeSessionResult {
  sessionId: string
  locationId: string
  scopeType: StockTakeScopeType
  piecesSnapshotted: number
  /** 123ru7v3w65: present only when non-empty. */
  openTransfers?: StockTakeOpenTransfer[]
}

export function openStockTakeSession(params: {
  scopeType: StockTakeScopeType
  variantIds?: string[]
  locationId?: string
  note?: string
}) {
  return request<OpenStockTakeSessionResult>('/stock-takes/sessions', {
    method: 'POST',
    body: JSON.stringify(params),
  })
}

export interface StockTakeScanResult {
  sessionId: string
  barcode: string
  pieceId: string | null
  classification: StockTakeClassification
  alreadyScanned?: boolean
  /** Q1b: decided server-side — 'phone' only for a verified relay event (the recorded one on a re-scan). */
  scanDevice?: ScanDevice
  /** Warehouse places S5 — place_set: the place now counted; place_refused: the sticker named (placeRefusal why). */
  place?: PlaceRef | null
  placeRefusal?: 'UNKNOWN_STICKER' | 'PLACE_OTHER_LOCATION' | 'PLACE_ARCHIVED' | 'SCAN_SHELF_OR_BOX'
  /** S5 — a piece scanned while a place is counted: where it went (NOT_PLACED: the ledger's refusal). */
  placed?: { place: PlaceRef; outcome: 'PLACED' | 'MOVED' | 'ALREADY_HERE' | 'NOT_PLACED'; reason?: string }
  /** 123ru7v3w65 — out_of_scope only: why, plus its context (raw status / names — the screen labels them). */
  reason?: StockTakeOutOfScopeReason
  pieceStatus?: string
  locationName?: string
  transfer?: {
    id: string
    mode: StockTakeOpenTransfer['mode']
    status: StockTakeOpenTransfer['status']
    from: string | null
    to: string | null
    /** S2 will offer "receive this piece" while true (the transfer is being received). Not used in S1. */
    canReceivePiece: boolean
  }
}

/** Q1b: which device a scan came from — decided server-side, never by the client. */
export type ScanDevice = 'hardware' | 'phone'

/** Q1b: a scan's body carries the phone relay event it arrived as (a phone scan only). */
const withRelay = <T extends object>(body: T, relayEventId?: string) =>
  JSON.stringify(relayEventId ? { ...body, relayEventId } : body)

/** A refused request whose body carried {code, message_en, message_ar} — shown as-is, never the raw status. */
export class ServerMessageError extends Error {
  constructor(public status: number, public code: string | undefined, public messageEn: string, public messageAr?: string) {
    super(messageEn)
  }
  messageFor(lang: string) { return (lang.startsWith('ar') ? this.messageAr : undefined) || this.messageEn }
}

/** A refused stock-take scan (e.g. an untagged piece, a label not used yet) throws ServerMessageError. */
export async function scanStockTakePiece(sessionId: string, barcode: string, condition: StockTakeCondition, relayEventId?: string) {
  const res = await authFetch(`/stock-takes/sessions/${sessionId}/scan`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: withRelay({ barcode, condition }, relayEventId),
  })
  if (!res.ok) {
    const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    // Only a refusal that carries a readable message becomes ServerMessageError; a body-less one
    // (session not open, bad request…) stays the plain error it always was — flash only, no text.
    if (b?.message_en) throw new ServerMessageError(res.status, b.code, b.message_en, b.message_ar)
    throw new Error(`${res.status}: ${res.statusText}`)
  }
  return await res.json() as StockTakeScanResult
}

/** Idempotent: unscanning a piece that was never scanned is a 204 no-op, not an error. */
export function unscanStockTakePiece(sessionId: string, pieceId: string) {
  return request<void>(`/stock-takes/sessions/${sessionId}/scan/${pieceId}`, { method: 'DELETE' })
}

export interface StockTakePieceRow {
  pieceId: string
  variantId: string
  variantTitle: string
  sku: string | null
  productTitle: string
  liveStatus: string
  orderId?: string
  orderNumber?: string
  shipmentId?: string
  trackingNumber?: string
  flag?: string
  reason?: string
  /** Q1b: the scan's device; null when the piece wasn't scanned. */
  scanDevice?: ScanDevice | null
  shortCode?: string | null
  /** This session's finalize wrote the piece off / brought it back (the finalized review's lists). */
  writtenOffHere?: boolean
  foundHere?: boolean
  /** 123ru7v2cc0: scanned piece that arrived while the count was open (counted against its live status). */
  receivedDuringCount?: boolean
  /** Rows of movedOrReceivedDuringCount only: moved since open (D2) or received during the count (D1). */
  why?: 'moved' | 'received'
}

export interface StockTakeVariantRollup {
  variantId: string
  variantTitle: string
  sku: string | null
  totalKnown: number
  expectedOnShelf: number
  counted: number
  variance: number
  committed: number
  gone: number
  damagedCount: number
}

/** One variant of the finalize plan: what finalize will write off for it. shopifyDecrement counts
 *  available write-offs only (damaged / on-hold ones change Traced only). */
export interface StockTakeFinalizeVariant {
  variantId: string
  variantTitle: string
  sku: string | null
  available: number
  damaged: number
  onHold: number
  alreadyWrittenOff: number
  driftSkipped: number
  shopifyDecrement: number
}

/** One labeled piece finalize will write off. shopifyEffect: −1 for available → lost, 0 otherwise. */
export interface StockTakeWriteOffPiece {
  pieceId: string
  shortCode: string | null
  productTitle: string
  variantTitle: string
  variantId: string
  origin: 'available' | 'damaged' | 'on_hold'
  shopifyEffect: number
}

/** What finalize will do right now — computed by the same backend method finalize runs. */
export interface StockTakeFinalizePlan {
  scans: number
  expectedFree: number
  scannedFree: number
  coveragePercent: number
  writeOffs: number
  /** Every labeled piece in writeOffs (untagged write-offs are the per-variant untagged lines). */
  writeOffPieces?: StockTakeWriteOffPiece[]
  damageCorrections: number
  founds: number
  foundIncrements: number
  driftSkipped: number
  /** 123ru7v2cc0: unscanned pieces that moved or arrived during the count — never written off. */
  movedOrReceivedDuringCount?: number
  alreadyWrittenOff: number
  shopifyDecrement: number
  byVariant: StockTakeFinalizeVariant[]
  requiresTypedConfirmation: boolean
  minCoveragePercent: number
  maxWriteOffPercent: number
  blockedReason: 'ZERO_SCANS' | 'UNTAGGED_COUNT_MISSING' | 'ATTESTATION_REQUIRED' | null
  /** Flexible labeling slice 7 (switch on only): untagged pieces counted per variant. shopifyDecrement
   *  above already includes untaggedWriteOffs (each one is an available → lost write-off). */
  untagged?: StockTakeUntaggedRow[]
  untaggedWriteOffs?: number
  untaggedExtra?: number
  untaggedMissingCounts?: number
}

export interface StockTakeReconciliation {
  sessionId: string
  status: StockTakeStatus
  completeCount: boolean
  coveragePercent: number
  buckets: Record<string, StockTakePieceRow[]>
  /** 123ru7v2cc0 (D3): "Moved or received during the count" — never written off, no Shopify call. */
  movedOrReceivedDuringCount?: StockTakePieceRow[]
  /** variance = expectedOnShelf − counted: positive means pieces are short. */
  variantRollup: StockTakeVariantRollup[]
  /** Present while the session is open. */
  finalizePlan?: StockTakeFinalizePlan
  /** Q1b: count scans in the session, and how many of them came from a paired phone. */
  scanCount?: number
  phoneScanCount?: number
  /** Flexible labeling slice 7: per-variant untagged counts — present only while the switch is on. */
  untagged?: StockTakeUntaggedRow[]
}

export function getStockTakeReconciliation(sessionId: string) {
  return request<StockTakeReconciliation>(`/stock-takes/sessions/${sessionId}/reconciliation`)
}

export interface StockTakeResolveItem {
  pieceId: string
  action: StockTakeResolveAction
}

export interface StockTakeResolveResult {
  pieceId: string
  action: string
  result: string
}

/**
 * A stock-take command that failed. The server's own message when it sent one (an ApiException body —
 * code, message_en, message_ar), else just the status, which the screen turns into readable text
 * (stockTakeErrorText) — never a bare "404: ".
 */
export class StockTakeRequestError extends Error {
  constructor(public status: number, public code?: string, public messageEn?: string, public messageAr?: string) {
    super(messageEn || `HTTP ${status}`)
  }
  serverMessage(lang: string): string | undefined {
    return (lang.startsWith('ar') ? this.messageAr : undefined) || this.messageEn || undefined
  }
}

async function stockTakeCommand<T>(path: string, init: RequestInit = {}): Promise<T> {
  const res = await authFetch(path, {
    ...init,
    credentials: 'include',
    headers: { 'Content-Type': 'application/json', ...(init.headers as Record<string, string> | undefined) },
  })
  if (!res.ok) {
    const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    throw new StockTakeRequestError(res.status, b?.code, b?.message_en, b?.message_ar)
  }
  if (res.status === 204 || res.headers.get('content-length') === '0') return null as T
  const ct = res.headers.get('content-type') ?? ''
  return (ct.includes('application/json') ? await res.json() : null) as T
}

/** POST /resolve — batch; mark_damaged only (Apply damaged on a condition_mismatch row). */
export async function resolveStockTake(
  sessionId: string,
  items: StockTakeResolveItem[],
): Promise<StockTakeResolveResult[]> {
  return (await stockTakeCommand<StockTakeResolveResult[]>(`/stock-takes/sessions/${sessionId}/resolve`, {
    method: 'POST',
    body: JSON.stringify(items),
  })) ?? []
}

export function attestStockTakeComplete(sessionId: string) {
  return stockTakeCommand<{ sessionId: string; completeCount: boolean }>(
    `/stock-takes/sessions/${sessionId}/attest-complete`, { method: 'POST' })
}

export interface FinalizeStockTakeResult {
  sessionId: string
  status: string
  variantDeltas: Array<{ variant_id: string; qty: number }>
}

/** confirmWriteOffs: the write-off count the user typed, when the finalize plan requires it. */
export function finalizeStockTake(sessionId: string, confirmWriteOffs?: number) {
  if (confirmWriteOffs === undefined) {
    return stockTakeCommand<FinalizeStockTakeResult>(
      `/stock-takes/sessions/${sessionId}/finalize`, { method: 'POST' })
  }
  return stockTakeCommand<FinalizeStockTakeResult>(
    `/stock-takes/sessions/${sessionId}/finalize`,
    { method: 'POST', body: JSON.stringify({ confirmWriteOffs }) })
}

export function cancelStockTake(sessionId: string) {
  return request<void>(`/stock-takes/sessions/${sessionId}/cancel`, { method: 'POST' })
}

export function markStockTakeSyncResolved(sessionId: string) {
  return stockTakeCommand<{ sessionId: string; status: string }>(
    `/stock-takes/sessions/${sessionId}/sync/mark-resolved`, { method: 'POST' })
}

export function repushStockTakeSync(sessionId: string) {
  return stockTakeCommand<{ sessionId: string; status: string }>(
    `/stock-takes/sessions/${sessionId}/sync/repush`, { method: 'POST' })
}

// ── FR-22: Transfers & External Custody ──────────────────────────────────────
//
// Two response families, per TransferController's own javadoc:
//  - "scan" family (scan-out/scan-back): always 200, {success, code, message_en,
//    message_ar, ...} — routed through the shared request() helper like any other
//    2xx JSON endpoint; success:false is a normal, non-throwing outcome.
//  - "command" family (create/begin-reconcile/classify/close): thrown server-side as
//    TransferException, mapped to a real HTTP status + {code, message_en, message_ar}
//    body. request() only preserves "<status>: <statusText>" on non-2xx (the same
//    limitation stockTakeCommand works around), so these go through their own fetch
//    that parses the body and throws TransferCommandError — one shared helper here.
//
// The frontend must render message_en/message_ar AS-IS, never re-derive text from
// `code` — one source of truth, no double-localization (explicit build requirement).

export class TransferCommandError extends Error {
  code: string
  messageEn: string
  messageAr: string
  /** Optional structured extras some endpoints send (e.g. unpack-order's open pickup session). */
  details?: Record<string, unknown>
  constructor(body: { code: string; message_en: string; message_ar: string; details?: unknown }) {
    super(body.code)
    this.code = body.code
    this.messageEn = body.message_en
    this.messageAr = body.message_ar
    if (body.details && typeof body.details === 'object' && !Array.isArray(body.details)) {
      this.details = body.details as Record<string, unknown>
    }
  }
}

// Goes through authFetch (2026-11-30, "Use phone" missing): an expired access token is refreshed once and the call
// retried once with the new token, /login when the refresh fails, the B10 SessionChangedError guard (never retried as
// another user). Before, a 401 here was thrown as-is — a station tablet's pairing-status load or a pack scan after
// 30 min failed instead of refreshing. A 401 on these endpoints comes only from the JWT filter (the server didn't run
// the call), so the one retry is safe for POST / PUT / DELETE too.
async function transferCommandRequest<T>(path: string, opts: RequestInit = {}): Promise<T> {
  const res = await authFetch(path, {
    ...opts,
    credentials: 'include',
    headers: { 'Content-Type': 'application/json', ...(opts.headers as Record<string, string> | undefined) },
  })
  if (!res.ok) {
    const body = await res.json().catch(() => null) as
      { code?: string; message_en?: string; message_ar?: string } | null
    if (body?.code && body.message_en != null && body.message_ar != null) {
      throw new TransferCommandError(body as { code: string; message_en: string; message_ar: string })
    }
    throw new Error(`${res.status}: ${res.statusText}`)
  }
  if (res.status === 204 || res.headers.get('content-length') === '0') return null as T
  return res.json()
}

// ── Pick & Pack S2: batch waybill printing ────────────────────────────────────

export type PrintScope = 'new' | 'all'
export type PrintPaper = 'A6' | 'A4'
export type PrintSort = 'oldest' | 'newest'

export function getPrintBatchOptions() {
  return request<{ defaultPaper: PrintPaper }>('/fulfill/print-batches/options')
}

// ── Merged-PDF slices B + C: background print jobs ───────────────────────────
// The old synchronous POST /fulfill/print-batches and /reprint are deprecated server-side; nothing
// here calls them any more.

/** Waybills per print job — the server's PrintJobRunner.MAX_WAYBILLS_PER_JOB (10 Bosta requests of 49). */
export const MAX_WAYBILLS_PER_PRINT = 490

export type PrintJobStatus = 'queued' | 'running' | 'done' | 'partial' | 'failed'

export interface PrintJobExcluded {
  orderNumber: string | null
  trackingNumber: string
  reason: string
}

export interface PrintJob {
  jobId: string
  kind: 'print' | 'reprint'
  status: PrintJobStatus
  total: number
  done: number
  candidateCount: number
  /** Ready waybills left out by the 490 cap — the next print picks them up. */
  remainingCount: number
  printedCount: number
  excluded: PrintJobExcluded[]
  batchId: string | null
  batchNo: number | null
  reprintBatchId: string | null
  reprintBatchNo: number | null
  orderGuaranteed: boolean | null
  pdfAvailable: boolean
  pdfBytes: number | null
  message: { code: string; messageEn: string; messageAr: string } | null
  createdAt: string
  finishedAt: string | null
  expiresAt: string | null
}

export function isPrintJobActive(job: Pick<PrintJob, 'status'>) {
  return job.status === 'queued' || job.status === 'running'
}

/** A second start while the tenant already has a print running: that job's id. */
export class PrintJobRunningError extends Error {
  constructor(readonly jobId: string) { super('PRINT_JOB_RUNNING') }
}

export type StartPrintJob =
  | { kind: 'print'; scope: PrintScope; paper: PrintPaper; sort: PrintSort }
  | { kind: 'reprint'; batchId: string }

/** 202 → the new job's id; 409 → PrintJobRunningError(running job id); typed {code, message_*} → TransferCommandError. */
export async function startPrintJob(body: StartPrintJob): Promise<string> {
  const token = getAccessToken()
  const res = await fetch(`${BASE}/fulfill/print-jobs`, {
    method: 'POST',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    body: JSON.stringify(body),
  })
  const data = await res.json().catch(() => null) as
    { jobId?: string; code?: string; message_en?: string; message_ar?: string } | null
  if (res.status === 409 && data?.code === 'PRINT_JOB_RUNNING' && data.jobId) throw new PrintJobRunningError(data.jobId)
  if (!res.ok) {
    if (data?.code && data.message_en != null && data.message_ar != null) {
      throw new TransferCommandError(data as { code: string; message_en: string; message_ar: string })
    }
    throw new Error(`${res.status}: ${res.statusText}`)
  }
  return data!.jobId!
}

export function getPrintJob(jobId: string) {
  return request<PrintJob>(`/fulfill/print-jobs/${jobId}`)
}

/** The tenant's most recent print job of the last 24 h (running or finished), or null. */
export function getLatestPrintJob() {
  return request<PrintJob | null>('/fulfill/print-jobs/latest')
}

/** The job's merged PDF (binary) and the file name the server suggests. */
export async function fetchPrintJobPdf(jobId: string, download = false): Promise<{ blob: Blob; filename: string }> {
  const token = getAccessToken()
  const res = await fetch(`${BASE}/fulfill/print-jobs/${jobId}/pdf${download ? '?download=true' : ''}`, {
    credentials: 'include',
    headers: token ? { Authorization: `Bearer ${token}` } : {},
  })
  if (!res.ok) throw new Error(`${res.status}`)
  const cd = res.headers.get('content-disposition') ?? ''
  const m = /filename="?([^";]+)"?/.exec(cd)
  return { blob: await res.blob(), filename: m?.[1] ?? 'waybills.pdf' }
}

// ── Pick & Pack S3: waybill pack sessions ─────────────────────────────────────

export interface PackOrderLine {
  id: string
  variant_id: string
  sku: string | null
  variant_title: string
  product_title: string
  imageUrl: string | null
  quantity: number
  allocated: number
  allocatedPieces: Array<{ piece_id: string; barcode: string; allocation_status: string; piece_status: string }>
  /** Flexible labeling slice 4 — present only for a switched-on tenant (PackLabelLine). */
  labelsUnused?: number
  untaggedStock?: number
}

/** GET /fulfill/{id}'s shape plus area / courierType / batch. */
export interface PackOrderCard {
  id: string
  number: string | null
  customer_name: string | null
  payment_method: string | null
  cod_amount: string | number | null
  tracking_number: string | null
  area: string | null
  courierType: 'delivery' | 'exchange' | 'return_to_origin'
  /** G2 — present only when the order ships with another courier (a generic shipment). */
  shipment_provider?: 'generic'
  shipment_carrier?: string | null
  batchNo: number | null
  batchPrintedAt: string | null
  items: PackOrderLine[]
  /** Flexible labeling slice 4 — present only for a switched-on tenant. */
  labels?: PackOrderLabels
  /** S3c — present only on a Shopify-native exchange shadow order: the original order it replaces. */
  exchangeFor?: ShadowExchangeFor
  /** 2026-11-16 — a Bosta exchange's replacement (EXC-<AWB>) names the order it replaces (number only). Never on a shadow. */
  replacementFor?: ReplacementForLabel
  /** S3c — shadows only: units the warehouse is short for this exchange (0 = fine). */
  shortBy?: number
  /** S3c — shadows only: Shopify hasn't released the exchange for fulfilment yet (it can't be packed). */
  heldForRelease?: boolean
}

/** S3c — the original order a Shopify-native exchange shadow order (e.g. #1010-X1) replaces. */
export interface ShadowExchangeFor {
  orderId: string
  number: string | null
}

/** S3d — owner / manager: end a Shopify exchange's reservation by hand (audited; reason manual_release). */
export async function releaseShopifyExchange(orderId: string): Promise<{ orderId: string; number: string; state: string }> {
  return request(`/shopify-exchanges/${orderId}/release-reservation`, { method: 'POST' })
}

/** S3c — GET /fulfill/waiting-for-release: exchanges Shopify hasn't released yet (beside the queue, never in it). */
export interface WaitingForReleaseOrder {
  id: string
  number: string | null
  placed_at: string | null
  status: string
  /** S3d: held for a reason Traced can't explain (e.g. its fulfillment order is at a location Traced can't read). */
  unexplained?: boolean
  exchangeFor: ShadowExchangeFor
  shortBy: number
  items: Array<{
    variant_id: string
    product_title: string
    variant_title: string | null
    sku: string | null
    quantity: number
  }>
}

export interface PackSessionRecent {
  orderId: string | null
  orderNumber: string | null
  customerName: string | null
  outcome: 'packed' | 'set_aside' | 'rejected'
  reason: string | null
  /** What was scanned — shown for rejected rows (which usually have no order). */
  rawScan: string | null
  at: string
}

export interface PackSessionView {
  id: string
  mode: PickPackMode
  status: 'open' | 'ended'
  startedAt: string
  workerName: string | null
  counters: { packed: number; setAside: number; rejected: number; left: number }
  recent: PackSessionRecent[]
  openOrder: PackOrderCard | null
}

export interface WaybillOutcome {
  result: 'opened' | 'rejected'
  order: PackOrderCard | null
  code: string | null
  subReason: string | null
  orderNumber: string | null
  who: string | null
  at: string | null
  state: string | null
  messageEn: string | null
  messageAr: string | null
}

export interface PackScanResult {
  success: boolean
  code: string
  message: string | null
  pieceId: string | null
  barcode: string | null
  allocatedCount: number
  requiredQuantity: number
  allComplete: boolean
  /** Flexible labeling slice 4 — set only on refusals the server words in both languages. */
  messageAr?: string
}

export interface PackScanResponse {
  status: 'scanned' | 'rejected' | 'completed' | 'complete_failed'
  scan: PackScanResult | null
  order: PackOrderCard | null
  packed: { orderId: string; orderNumber: string | null; customerName: string | null; pieces: number } | null
  failCode: string | null
  failMessage: string | null
}

export type SetAsideReason = 'piece_missing' | 'damaged_piece' | 'waybill_damaged' | 'other'

/** Queue rows the waybill page needs for its tiles (same GET /fulfill/queue the queue page reads). */
export interface FulfillQueueRow {
  id: string
  status: string
  is_self_pickup: boolean
  awb_printed?: boolean
}

export function getFulfillQueue() {
  return request<FulfillQueueRow[]>('/fulfill/queue')
}

// ── Pick & Pack S4: waybill-mode lists + session summary ─────────────────────

export interface PrintBatchToday {
  batchId: string
  batchNo: number
  printedAt: string
  printedByName: string | null
  waybillCount: number
  packed: number
  setAside: number
  cancelled: number
  waiting: number
}

export type NotPackedStatus = 'cancelled' | 'reprint_needed' | 'packing' | 'set_aside' | 'waiting'

export interface NotPackedRow {
  orderId: string
  orderNumber: string | null
  customerName: string | null
  shipmentId: string
  trackingNumber: string
  batchId: string
  batchNo: number
  batchPrintedAt: string
  status: NotPackedStatus
  packerName: string | null
  setAsideReason: string | null
  /** pack_cancelled_after_print / pack_set_aside — opens the exception (owner/manager). */
  exceptionType: string | null
  subjectKey: string | null
  /** reprint_needed only: the order's live waybill, which was never printed (S4). */
  reprintTrackingNumber?: string | null
}

export interface SessionSummary {
  sessionId: string
  workerName: string | null
  startedAt: string
  endedAt: string | null
  durationSeconds: number
  packed: number
  setAside: number
  rejected: number
  needsManager: Array<{ orderId: string | null; orderNumber: string | null; customerName: string | null;
    kind: 'set_aside' | 'cancelled'; reason: string | null; rawScan: string | null; at: string }>
  unscannedFromTodaysBatches: number
}

/** q (S5, ClickUp 123ru7v3m7g): the Fulfill search — order number or waybill, matched on the server. */
export function getPrintBatchesToday(q?: string) {
  return request<PrintBatchToday[]>('/fulfill/print-batches/today' + (q ? `?q=${encodeURIComponent(q)}` : ''))
}

/** q (S5, ClickUp 123ru7v3m7g): the Fulfill search — order number or waybill, matched on the server. */
export function getPrintedNotPacked(q?: string) {
  return request<NotPackedRow[]>('/fulfill/printed-not-packed' + (q ? `?q=${encodeURIComponent(q)}` : ''))
}

/** Unpack-order S2 — a packed order still in the warehouse (PackedOrderService.IN_WAREHOUSE_SQL). */
export interface PackedOrderRow {
  orderId: string
  orderNumber: string | null
  customerName: string | null
  /** 'cancelled': cancelled before 2026-11-30's fix, its pieces still packed (ClickUp 123ru7v3m7g). */
  status: 'packed' | 'awaiting_pickup' | 'self_pickup_pending' | 'cancelled'
  selfPickup: boolean
  trackingNumber: string | null
  /** 'bosta' | 'generic' | null (no forward leg — self-pickup). */
  courier: string | null
  carrierName: string | null
  packedAt: string | null
  packedByName: string | null
  pieces: number
  /** The OPEN pickup session holding this order's waybill, if any. */
  pickupSessionId: string | null
  pickupDate: string | null
  pickupTimeSlot: string | null
  /** Shopify edited the order after it was packed (shopify_edit_conflict). */
  editConflict: boolean
  /** Bosta leg + COD order whose COD differs from Bosta's; bostaCod / orderCod set only then. */
  codMismatch: boolean
  bostaCod: number | null
  orderCod: number | null
  /** Why it can't go to the courier — the server's rule (PackedOrderService): the order is cancelled, or its
   *  waybill was deleted in Bosta. Absent / null otherwise. */
  reason?: 'cancelled' | 'waybill_deleted' | 'repack' | null
  /** reason 'repack' only (ClickUp 123ru7v2cc2): what's in the box vs what the order needs now. */
  repackChange?: RepackChange
}

/** ClickUp 123ru7v2cc2 — a packed order's box vs its current lines (server text, EN + AR, shown as-is). */
export interface RepackChange {
  boxHas: { variantId: string; name: string; quantity: number }[]
  orderNow: { variantId: string; name: string; quantity: number }[]
  textEn: string
  textAr: string
}

export interface RepackNeededSummary {
  count: number
  orders: { orderId: string; orderNumber: string | null; status: string; since: string; change: RepackChange | null }[]
}

/** GET /fulfill/repack-needed — the Pick & Pack banner (every role that can open Pick & Pack). */
export function getRepackNeeded() {
  return request<RepackNeededSummary>('/fulfill/repack-needed')
}

/** q (S5, ClickUp 123ru7v3m7g): the Fulfill search — order number or waybill, matched on the server. */
export function getPackedOrders(q?: string) {
  return request<PackedOrderRow[]>('/fulfill/packed' + (q ? `?q=${encodeURIComponent(q)}` : ''))
}

export type UnpackReason = 'customer_edited_order' | 'packed_wrong_item' | 'other' | 'order_cancelled'

export interface UnpackOrderResult {
  orderId: string
  orderNumber: string | null
  pieces: number
  previousStatus: string
  status: string
  selfPickup: boolean
}

/** Unpack-order S3/S4 — owner / manager. A refusal is a TransferCommandError (code, EN / AR text, details). */
export function unpackOrder(orderId: string, reason: UnpackReason, note?: string) {
  return transferCommandRequest<UnpackOrderResult>(`/fulfill/${orderId}/unpack-order`, {
    method: 'POST',
    body: JSON.stringify(reason === 'other' ? { reason, note } : { reason }),
  })
}

/** Regenerates a batch's PDF in its stored order — no new batch. Same result shape as printing. */

export function getPackSessionSummary(sessionId: string) {
  return transferCommandRequest<SessionSummary>(`/pack-sessions/${sessionId}/summary`)
}

export function getPackSummary() {
  return request<{ packedToday: number; openSessionId: string | null }>('/pack-sessions/summary')
}

export function startPackSession() {
  return transferCommandRequest<PackSessionView>('/pack-sessions', { method: 'POST' })
}

/** S3c — exchanges Shopify hasn't released for fulfilment yet. Anything unexpected reads as none (section hidden). */
/**
 * 2026-11-16 — a Bosta exchange of a pre-connect order whose replacement hasn't been mapped to an item yet
 * (GET /fulfill/exchanges-to-map). Shown beside the Pick & Pack queue, never in it: there is nothing to pick until
 * a manager maps it (the existing mapping screen), which creates EXC-<AWB> and puts it in the queue.
 */
export interface ExchangeToMap {
  exchangeId: string
  trackingNumber: string
  createdAt: string
  outboundDescription: string | null
  inboundDescription: string | null
  replacementFor: ReplacementForLabel
}

/**
 * 2026-11-16 — "Exchange for #2739" on a Bosta exchange's replacement: the original's order NUMBER only. The original
 * may be a pre-connect order — its id, customer and lines never reach Pick & Pack. Plain text, never a link.
 */
export interface ReplacementForLabel {
  number: string | null
}

/** GET /fulfill/exchanges-to-map — failure = none (the section is simply hidden). */
export async function getExchangesToMap(): Promise<ExchangeToMap[]> {
  try {
    const rows = await request<ExchangeToMap[] | null>('/fulfill/exchanges-to-map')
    return Array.isArray(rows) ? rows.filter(r => r && typeof r.exchangeId === 'string') : []
  } catch {
    return []
  }
}

export async function getWaitingForRelease(): Promise<WaitingForReleaseOrder[]> {
  try {
    const rows = await request<WaitingForReleaseOrder[] | null>('/fulfill/waiting-for-release')
    return Array.isArray(rows) ? rows.filter(r => r && typeof r.id === 'string' && r.exchangeFor) : []
  } catch {
    return []
  }
}

export function getPackSession(id: string) {
  return transferCommandRequest<PackSessionView>(`/pack-sessions/${id}`)
}

export function scanPackWaybill(id: string, code: string) {
  return transferCommandRequest<WaybillOutcome>(`/pack-sessions/${id}/waybill`, {
    method: 'POST', body: JSON.stringify({ code }),
  })
}

export function scanPackPiece(id: string, orderId: string, code: string) {
  return transferCommandRequest<PackScanResponse>(`/pack-sessions/${id}/orders/${orderId}/scan`, {
    method: 'POST', body: JSON.stringify({ code }),
  })
}

export function retryPackComplete(id: string, orderId: string) {
  return transferCommandRequest<PackScanResponse>(`/pack-sessions/${id}/orders/${orderId}/complete`, { method: 'POST' })
}

export function undoPackPiece(id: string, orderId: string, pieceId: string) {
  return transferCommandRequest<void>(`/pack-sessions/${id}/orders/${orderId}/scan/${pieceId}`, { method: 'DELETE' })
}

export function setAsidePackOrder(id: string, orderId: string, reason: SetAsideReason) {
  return transferCommandRequest<{ piecesReturned: number }>(`/pack-sessions/${id}/orders/${orderId}/set-aside`, {
    method: 'POST', body: JSON.stringify({ reason }),
  })
}

export function endPackSession(id: string) {
  return transferCommandRequest<void>(`/pack-sessions/${id}/end`, { method: 'POST' })
}

// ── Phone as scanner (S6; per station since Q1) ──────────────────────────────
// A pairing belongs to THIS tablet (deviceId — a random id kept in localStorage, a routing key,
// not a secret) and the logged-in worker; it lasts the shift, across screens and pack sessions.

export type ScanPairingState = 'none' | 'waiting' | 'connected' | 'expired'

export interface ScanPairingStatus {
  status: ScanPairingState
  pairingId: string | null
  deviceLabel: string | null
  pairCodeExpiresAt: string | null
  claimedAt: string | null
  expiresAt: string | null
  /** Why it ended (unpaired / replaced / worker_switched / station_locked / signed_out), on a 'none' pushed by the stream. */
  reason: string | null
}

export interface ScanPairingCreated {
  pairingId: string
  /** What the QR encodes: https://app.tracedtech.com/scan/<pairCode>. */
  pairUrl: string
  pairCodeExpiresAt: string
  expiresAt: string
}

/** One phone scan pushed on the relay stream. */
export interface RelayScanEvent {
  id: string
  seq: number
  code: string
  createdAt: string
}

const deviceQuery = (deviceId: string) => `deviceId=${encodeURIComponent(deviceId)}`

export function createStationPairing(deviceId: string) {
  return transferCommandRequest<ScanPairingCreated>('/station/pairings', {
    method: 'POST', body: JSON.stringify({ deviceId }),
  })
}

export function getStationPairing(deviceId: string) {
  return transferCommandRequest<ScanPairingStatus>(`/station/pairings/current?${deviceQuery(deviceId)}`)
}

export function unpairStationPairing(deviceId: string) {
  return transferCommandRequest<void>(`/station/pairings/current?${deviceQuery(deviceId)}`, { method: 'DELETE' })
}

/** The scanning screen open on the tablet, shown in the phone header; null clears it. */
export function putStationTarget(deviceId: string, label: string | null) {
  return transferCommandRequest<void>(`/station/pairings/current/target?${deviceQuery(deviceId)}`, {
    method: 'PUT', body: JSON.stringify({ label }),
  })
}

/**
 * End every phone pairing this worker holds: the station is handed to another worker (default,
 * StationProvider.signOutWorker) or locked back to the PIN gate ('station_locked', StationGate).
 * Best-effort.
 */
export function unpairMyPhones(reason?: 'station_locked') {
  return request<void>('/pack-sessions/pairings/mine' + (reason ? `?reason=${reason}` : ''), { method: 'DELETE' })
}

/** The tablet's verdict on a phone scan; `message` is one line shown on the phone. */
export function postRelayOutcome(eventId: string, result: 'accepted' | 'rejected', message: string) {
  return transferCommandRequest<void>(`/station/relay-events/${eventId}/outcome`, {
    method: 'POST', body: JSON.stringify({ result, message }),
  })
}

// Phone side — public, no login: never sends the access token, never refreshes on a 401
// (a 401 here means the pairing ended).

/** The phone header: whose tablet, and the scanning screen open there ("Pick & Pack · #1047"), if any. */
export interface PhoneContext { state: 'connected'; workerName: string | null; target: string | null; expiresAt: string }
export type PhoneEventStatus = 'pending' | 'delivered' | 'accepted' | 'rejected' | 'expired'

/** A phone request that didn't go through: 'ended' (401 — pairing ended), 'network', 'other'. */
export class PhonePairError extends Error {
  constructor(public readonly kind: 'ended' | 'network' | 'too_fast' | 'other', message: string) { super(message) }
}

async function phoneRequest<T>(path: string, secret: string | null, init: RequestInit = {}): Promise<T> {
  let res: Response
  try {
    res = await fetch(BASE + '/scan-pair' + path, {
      ...init,
      credentials: 'omit',
      headers: {
        'Content-Type': 'application/json',
        ...(secret ? { 'X-Device-Secret': secret } : {}),
        ...init.headers,
      },
    })
  } catch {
    throw new PhonePairError('network', 'network')
  }
  if (res.status === 401) throw new PhonePairError('ended', 'ended')
  if (res.status === 429) throw new PhonePairError('too_fast', 'too_fast')
  if (!res.ok) throw new PhonePairError('other', String(res.status))
  return res.json() as Promise<T>
}

export function claimScanPair(pairCode: string) {
  return phoneRequest<{ deviceSecret: string; context: PhoneContext }>('/claim', null, {
    method: 'POST', body: JSON.stringify({ pairCode }),
  })
}

export function sendPhoneScan(secret: string, seq: number, code: string) {
  return phoneRequest<{ eventId: string }>('/scan', secret, { method: 'POST', body: JSON.stringify({ seq, code }) })
}

export function getPhoneScan(secret: string, eventId: string) {
  return phoneRequest<{ eventId: string; status: PhoneEventStatus; message: string | null }>(`/scan/${eventId}`, secret)
}

export function getPhoneStatus(secret: string) {
  return phoneRequest<PhoneContext>('/status', secret)
}

export type TransferStatus = 'preparing' | 'sent' | 'reconciling' | 'closed' | 'cancelled'
/** 'bazar' (V231) is the linked transfer of a bazar event: created by the bazar, never from the Transfers create form,
 *  and read-only on the Transfers screens (every generic action answers BAZAR_TRANSFER_LOCKED). */
export type TransferType = 'showroom' | 'dryclean' | 'repair' | 'other' | 'bazar'
/** The types the Transfers create form offers — never 'bazar'. */
export type CreatableTransferType = Exclude<TransferType, 'bazar'>
export const TRANSFER_TYPES: CreatableTransferType[] = ['showroom', 'dryclean', 'repair', 'other']
export type TransferCondition = 'good' | 'condemned'
export type TransferMode = 'round_trip' | 'relocate_out' | 'relocate_return'

export interface LocationOption {
  id: string
  name: string
  is_fulfillment: boolean
}

/** Non-fulfillment locations only — the valid destination set for createTransfer(). */
export async function listTransferDestinations(): Promise<LocationOption[]> {
  const all = await request<LocationOption[]>('/locations')
  return all.filter(l => !l.is_fulfillment)
}

export interface LocationRow {
  id: string
  name: string
  type: string
  is_default: boolean
  is_fulfillment: boolean
  shopify_location_id: string | null
  shopify_sync_status: 'unsynced' | 'pending' | 'linked' | 'error'
  shopify_sync_error: string | null
  shopify_synced_at: string | null
  shopify_delivery_profile_status: 'not_activated' | 'activated' | 'error'
  shopify_delivery_profile_error: string | null
  shopify_delivery_profile_activated_at: string | null
  /** L1 (V228) — when Traced last read the delivery profile membership (reconnect read). */
  shopify_delivery_profile_checked_at?: string | null
  /** L1 (V228) — does Shopify say the Traced location fulfils online orders? 'unknown' = never checked. */
  shopify_online_fulfillment_status?: 'unknown' | 'on' | 'off' | 'error'
  shopify_online_fulfillment_error?: string | null
  shopify_online_fulfillment_checked_at?: string | null
  /** L1b-1 (V230) — the store's shipping model as Traced last read it. */
  shopify_shipping_model?: 'unknown' | 'legacy' | 'market_driven'
  /** L1b-1 — THE readiness rule (TracedShippingReadiness.SQL), on the is_fulfillment row only. */
  shopify_shipping_readiness?: TracedShippingReadiness | null
  /** L1b-2 (V233) — market-driven: what Traced READ from the primary market's rates. null = no verdict / never read. */
  shopify_market_shipping_status?: 'covered' | 'not_covered' | 'no_access' | null
  shopify_market_shipping_checked_at?: string | null
  /** L1b-2 fix — what the market read said, for the words under the instruction (server: TracedMarketCheck). */
  shopify_market_check?: TracedMarketCheck | null
  shopify_market_shipping_covered_by?: string | null
  /** L1b-2 — other active markets whose rates don't list Traced Main (information only). */
  shopify_market_shipping_missing?: string[] | null
  /** L1b-2 — legacy: the General shipping profile's numeric id (deep link). */
  shopify_delivery_profile_number?: string | null
}

/**
 * L1b-1 (2026-11-15) — computed by the server (TracedShippingReadiness.SQL), never here. Only 'ready' is "Ready" /
 * "live on your storefront"; 'unknown' is never Ready; 'add_to_shipping_rates' = market-driven shipping, the owner adds
 * the location to its shipping rates in Shopify.
 */
/**
 * L1b-2 fix (2026-11-17) — what Traced's read of the store's markets said (server: TracedMarketCheck). 'no_access' only
 * while read_markets isn't granted; with it, 'no_verdict' (read, couldn't decide) or 'not_checked' (no read yet).
 */
export type TracedMarketCheck = 'covered' | 'not_covered' | 'no_verdict' | 'not_checked' | 'no_access'

export type TracedShippingReadiness =
  | 'not_linked' | 'location_inactive' | 'online_off' | 'add_to_shipping_rates' | 'unknown'
  | 'profile_removed' | 'ready' | 'activate_needed'
  /** L1b-1 review — market-driven, the OWNER said "I've added it": "Confirmed by you", never Ready. */
  | 'owner_confirmed'

/**
 * L1b-1 — the Shopify admin links for the owner: the location's page (market-driven: its Shipping row opens "Select
 * rates"), shipping settings, and (L1b-2, legacy) the General shipping profile itself — falls back to shipping settings
 * when Traced has no profile id yet. Only numeric ids and a plain myshopify handle are ever put in a URL.
 */
export function tracedLocationAdminUrls(shopDomain: string | null | undefined, locationNumber: string | null | undefined,
                                        profileNumber?: string | null) {
  if (!shopDomain || !locationNumber || !/^\d+$/.test(locationNumber)) return null
  const handle = shopDomain.replace(/\.myshopify\.com$/i, '')
  if (!/^[a-z0-9][a-z0-9-]*$/i.test(handle)) return null
  const base = `https://admin.shopify.com/store/${handle}/settings`
  const shipping = `${base}/shipping`
  const profile = profileNumber && /^\d+$/.test(profileNumber) ? `${shipping}/profiles/${profileNumber}` : shipping
  return { location: `${base}/locations/${locationNumber}`, shipping, profile }
}

export function listLocations() {
  return request<LocationRow[]>('/locations')
}

/**
 * Single shared predicate for "the fulfillment location is linked to Shopify but not yet
 * joined to a delivery profile" — the one server-state condition that gates BOTH the
 * Connections-tab checklist item (ShopifyConnectionCard.tsx) and the Overview prompt card
 * (Overview.tsx). Kept here, not duplicated in either component, so the two surfaces can
 * never drift into disagreeing about when activation is "needed".
 */
/**
 * L1 (2026-11-12) — the ONE rule for "Traced found its location switched off in Shopify": a read on reconnect saw
 * "fulfils online orders" off, or the location out of the default delivery profile after it had been in it
 * (activated_at kept). Then the connection card warns and the owner may "Turn back on" — Traced never flips it back on
 * by itself on a reconnect.
 */
export function tracedLocationNeedsTurnBackOn(location: LocationRow | null | undefined): boolean {
  // L1b-2 (2026-11-16): only "Fulfill online orders" being OFF — the one setting Traced turns back on. A location taken
  // out of the shipping profile gets the instruction + deep link instead (Traced never writes a delivery profile).
  return !!location
    && location.is_fulfillment
    && location.shopify_sync_status === 'linked'
    && location.shopify_online_fulfillment_status === 'off'
}

/** shipping: what the read after the edit found (member / not_member / covered / not_covered / no_access / …). */
export interface TurnBackOnResult { onlineStatus: 'on' | 'off' | 'error'; profile: string }

/** L1 — owner only: turn "Fulfill online orders" back on for the Traced location (L1b-2: that edit only). */
export function turnTracedLocationBackOn() {
  return transferCommandRequest<TurnBackOnResult>('/locations/shopify/turn-back-on', { method: 'POST' })
}

/** L1b-1 review — owner only, market-driven stores: "I've added it" (records it; NOT Ready). */
export function confirmTracedShippingRates() {
  return transferCommandRequest<{ readiness: TracedShippingReadiness }>('/locations/shopify/shipping-rates-confirmed', { method: 'POST' })
}

/** L1b-2 — "Check again" (owner / manager): one per 2 minutes per tenant; read only. */
export type ShippingCheckResult =
  | { rateLimited: false; readiness: TracedShippingReadiness | null; shippingModel: string | null;
      coveredBy: string | null; notAddedFor: string[] }
  | { rateLimited: true; nextAllowedAt: string | null }

export async function checkTracedShipping(): Promise<ShippingCheckResult> {
  const token = getAccessToken()
  const res = await fetch(`${BASE}/locations/shopify/shipping-check`, {
    method: 'POST',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
  })
  if (res.status === 429) {
    const body = await res.json().catch(() => null) as { nextAllowedAt?: string | null } | null
    return { rateLimited: true, nextAllowedAt: body?.nextAllowedAt ?? null }
  }
  if (!res.ok) throw new Error(`${res.status}: ${res.statusText}`)
  const body = await res.json() as { readiness: TracedShippingReadiness | null; shippingModel: string | null;
    coveredBy: string | null; notAddedFor?: string[] }
  return { rateLimited: false, readiness: body.readiness, shippingModel: body.shippingModel,
    coveredBy: body.coveredBy, notAddedFor: body.notAddedFor ?? [] }
}

/**
 * The owner still has to add Traced Main to the store's shipping in Shopify: a legacy store whose location a LIVE read
 * found out of the General profile (never in it) — the Overview prompt and the connection card share it. L1b-2:
 * Traced shows the instruction + a deep link; it never adds the location itself.
 */
export function needsFulfillmentActivation(
  shopifyConnected: boolean,
  location: LocationRow | null | undefined,
): boolean {
  return shopifyConnected
    && !!location
    && location.is_fulfillment
    && location.shopify_sync_status === 'linked'
    // L1b-1: never on a market-driven store — a delivery profile means nothing there (the card shows the rates instruction).
    && location.shopify_shipping_model !== 'market_driven'
    // L1b-1 review: with the server's readiness, only 'activate_needed' (a LIVE read: not in the profile, never was) —
    // a legacy store not re-read since before L1 shows "Checking…", not this prompt.
    && (location.shopify_shipping_readiness !== undefined
        ? location.shopify_shipping_readiness === 'activate_needed'
        : location.shopify_delivery_profile_status !== 'activated')
}

export function createTransfer(params: {
  transferType: TransferType
  destinationLocationId: string
  expectedReturnAt?: string | null
  note?: string | null
  transferMode?: TransferMode
  /** Required only when transferMode is 'relocate_return' — the B->A return's origin B. */
  sourceLocationId?: string | null
}) {
  return transferCommandRequest<{ id: string }>('/transfers', {
    method: 'POST',
    body: JSON.stringify(params),
  })
}

export interface TransferScanResult {
  success: boolean
  code: string
  message_en: string | null
  message_ar: string | null
  pieceId: string | null
  barcode: string | null
  variantId: string | null
  lineId: string | null
  qtyOut: number
  /** B1: the piece left damaged (present only then). */
  sentDamaged?: boolean
}

export function scanOutTransferPiece(transferId: string, barcode: string, relayEventId?: string) {
  return request<TransferScanResult>(`/transfers/${transferId}/scan-out`, {
    method: 'POST',
    body: withRelay({ barcode }, relayEventId),
  })
}

/** relocate_return only — the return leg's send-out scan at the origin (B). */
export function returnScanOutTransferPiece(transferId: string, barcode: string, relayEventId?: string) {
  return request<TransferScanResult>(`/transfers/${transferId}/return-scan-out`, {
    method: 'POST',
    body: withRelay({ barcode }, relayEventId),
  })
}

export interface ReturnablePiece {
  id: string
  barcode: string
  short_code: string
  variant_id: string
  sku: string | null
  variant_title: string
  product_title: string
  /** B3: a damaged piece a one-way move took there (present only then). */
  damaged?: boolean
}

/** transferred_out pieces sitting at the given (non-fulfillment) location — the Return
 *  create screen's picker list. */
export function listReturnablePieces(locationId: string) {
  return request<ReturnablePiece[]>(`/transfers/returnable-pieces?locationId=${locationId}`)
}

export interface TransferScanBackResult {
  success: boolean
  code: string
  message_en: string | null
  message_ar: string | null
  pieceId: string | null
  barcode: string | null
  variantId: string | null
  outcome: string | null
  /** B2: the piece had left damaged — returned_good reads "Back good", returned_damaged "Still damaged". */
  sentDamaged?: boolean
}

export function scanBackTransferPiece(transferId: string, barcode: string, condition: TransferCondition, relayEventId?: string) {
  return request<TransferScanBackResult>(`/transfers/${transferId}/scan-back`, {
    method: 'POST',
    body: withRelay({ barcode, condition }, relayEventId),
  })
}

export interface TransferSummary {
  id: string
  transfer_type: TransferType
  transfer_mode: TransferMode
  status: TransferStatus
  note: string | null
  expected_return_at: string | null
  created_by: string
  created_at: string
  destination_location_id: string
  destination_location_name: string
  outstanding_count: number
  /** Set only on a bazar transfer — the event it belongs to. */
  bazar_event_id?: string | null
  bazar_event_name?: string | null
}

export type TransferListView = 'open' | 'closed' | 'all'

/** view: 'open' (preparing + sent + reconciling, the default) | 'closed' (closed + cancelled) | 'all'. */
export function listOpenTransfers(view: TransferListView = 'open') {
  return request<TransferSummary[]>(`/transfers?status=${view}`)
}

export interface TransferLine {
  id: string
  variant_id: string
  sku: string | null
  variant_title: string
  product_title: string
  qty_out: number
  qty_returned_good: number
  qty_condemned: number
  qty_sold: number
  qty_lost: number
  /** B1/B2: pieces of this line that left damaged; of them, still outstanding; back still damaged (inside qty_condemned). */
  qty_sent_damaged?: number
  outstanding_sent_damaged?: number
  qty_still_damaged?: number
  /** Q1b: this line's scans (out and back) that came from a paired phone. */
  phone_scans?: number
}

export interface TransferDetail {
  id: string
  transfer_type: TransferType
  transfer_mode: TransferMode
  status: TransferStatus
  note: string | null
  expected_return_at: string | null
  created_by: string
  created_at: string
  closed_by: string | null
  closed_at: string | null
  sent_at: string | null
  sent_by: string | null
  cancelled_at: string | null
  cancelled_by: string | null
  reconcile_started_at: string | null
  reconcile_started_by: string | null
  destination_location_id: string
  destination_location_name: string
  /** Set only for transfer_mode='relocate_return' — the return's origin B. */
  source_location_id: string | null
  source_location_name: string | null
  /** Set only on a bazar transfer — the event it belongs to (the transfer is read-only here). */
  bazar_event_id?: string | null
  bazar_event_name?: string | null
  lines: TransferLine[]
  outstandingCount: number
  /** Every piece ever scanned onto the transfer, whatever its outcome — Mark as sent needs
   *  at least 1, Cancel needs 0. */
  piecesEverCount: number
  /** Q1b: scans on this transfer that came from a paired phone (sum of the lines' phone_scans). */
  phoneScanCount?: number
}

export function getTransfer(transferId: string) {
  return request<TransferDetail>(`/transfers/${transferId}`)
}

/** preparing → sent (round_trip / relocate_return, at least one piece scanned). */
export function markTransferSent(transferId: string) {
  return transferCommandRequest<void>(`/transfers/${transferId}/mark-sent`, { method: 'POST' })
}

/** preparing → cancelled, only while nothing was ever scanned onto the transfer. */
export function cancelTransfer(transferId: string) {
  return transferCommandRequest<void>(`/transfers/${transferId}/cancel`, { method: 'POST' })
}

export function beginReconcileTransfer(transferId: string) {
  return transferCommandRequest<void>(`/transfers/${transferId}/begin-reconcile`, { method: 'POST' })
}

export function classifyTransferShortfall(
  transferId: string,
  lineId: string,
  counts: { sold: number; lost: number; condemnedNotReturned: number },
) {
  return transferCommandRequest<void>(`/transfers/${transferId}/classify`, {
    method: 'POST',
    body: JSON.stringify({ lineId, ...counts }),
  })
}

export function closeTransferSession(transferId: string) {
  return transferCommandRequest<void>(`/transfers/${transferId}/close`, { method: 'POST' })
}

/** relocate_out only — preparing → closed directly, no reconcile stage. */
export function closeOneWayTransfer(transferId: string) {
  return transferCommandRequest<void>(`/transfers/${transferId}/close-one-way`, { method: 'POST' })
}

/** PDF blob download — same window.open(URL.createObjectURL(...)) pattern as Receiving/Returns. */
export async function reprintTransferOutstanding(transferId: string): Promise<void> {
  const token = getAccessToken()
  const res = await fetch(`${BASE}/transfers/${transferId}/reprint-outstanding`, {
    method: 'POST',
    credentials: 'include',
    headers: token ? { Authorization: `Bearer ${token}` } : {},
  })
  if (!res.ok) {
    const body = await res.json().catch(() => null) as
      { code?: string; message_en?: string; message_ar?: string } | null
    if (body?.code && body.message_en != null && body.message_ar != null) {
      throw new TransferCommandError(body as { code: string; message_en: string; message_ar: string })
    }
    throw new Error(`${res.status}: ${res.statusText}`)
  }
  const blob = await res.blob()
  window.open(URL.createObjectURL(blob), '_blank')
}

// ── FR-EXCHANGE Phase 2 — mapping step ───────────────────────────────────────
// Raw column-labelled response (snake_case), same convention as the exception
// detector payloads (see Exceptions.tsx) — not a hand-built camelCase DTO.
//
// FR-EXCHANGE Step 4a: status/matched_order_id/match_method/matched_at (V95) are now
// exposed here too — LABELLING GUARD (see ExchangeService's backend javadoc): this shape
// deliberately has NO outbound_order_id field. outbound_order_id is the synthetic
// replacement order map() creates — a different order than matched_order_id (the
// customer's original order the old item is returning from) — and must never be read as
// "the mapped order." Leaving the field out entirely is the guard: nothing in this file
// can accidentally reach for it.

export interface ExchangeSummary {
  id: string
  tracking_number: string
  status: string
  matched_order_id: string | null
  match_method: 'reference' | 'phone' | 'manual' | 'bare' | null
  matched_at: string | null
  outbound_description: string | null
  inbound_description: string | null
  inbound_description_ar: string | null
  cod: number | null
  goods_value: number | null
  /** V97 — true only when the outbound leg was auto-committed by the resolver
   *  classifying EXACT (never for a human map() call); flips back to false the moment
   *  a merchant overrides the auto-pick via overrideOutboundVariant(). */
  auto_matched: boolean
  outbound_items_count: number | null
  inbound_items_count: number | null
  customer_name: string | null
  customer_phone: string | null
  /** S3b — only on a multi-item exchange still to be mapped: rows prefilled from Bosta's label / counts. */
  prefill?: ExchangePrefill
}

export interface ExchangePrefillRow {
  variantId: string | null
  productTitle: string | null
  variantTitle: string | null
  sku: string | null
  quantity: number
  descriptionHint: string | null
}

export interface ExchangePrefill {
  labelParsed: boolean
  outbound: ExchangePrefillRow[]
  inbound: ExchangePrefillRow[]
}

/** Omit status to fetch every exchange for the tenant (e.g. re-visiting a since-mapped one). */
export function getExchanges(status?: string, page = 0, size = 100) {
  const params = new URLSearchParams({ page: String(page), size: String(size) })
  if (status) params.set('status', status)
  return request<ExchangeSummary[]>(`/exchanges?${params.toString()}`)
}

/** Step 4a-1 — single-exchange detail, same row shape as getExchanges(). */
export function getExchangeDetail(id: string) {
  return request<ExchangeSummary>(`/exchanges/${id}`)
}

/** One delivered piece from a candidate order — the eventual link target for a
 *  needs_confirmation exchange. Array order is the backend's raw SQL result order —
 *  NOT a ranked/scored list (no confidence field exists), so the UI must not imply
 *  a "best match" beyond that. */
export interface ExchangeCandidate {
  pieceId: string
  orderId: string
  variantTitle: string | null
  productTitle: string | null
}

export function getExchangeCandidates(id: string) {
  return request<ExchangeCandidate[]>(`/exchanges/${id}/candidates`)
}

// ── Outbound auto-commit (build task: "outbound exchange variant: exact-match
// auto-commit + ranked recs") — Part A/C. ranked candidates ARE scored here
// (axesMatched), unlike ExchangeCandidate above — that's the INBOUND leg's
// unscored SQL-order list; this is the OUTBOUND resolver's ranked output. ────────

export type OutboundMatchClassification = 'EXACT' | 'RECS' | 'NONE'

export interface OutboundVariantCandidate {
  variantId: string
  variantTitle: string | null
  productTitle: string | null
  axesMatched: number
}

export interface OutboundResolution {
  classification: OutboundMatchClassification
  committedVariantId: string | null
  candidates: OutboundVariantCandidate[]
}

/** What the resolver currently says for this exchange's outbound leg — never commits
 *  anything. Used to pre-select (never auto-confirm) the mapping screen's outbound
 *  picker on RECS. */
export function getExchangeOutboundCandidates(id: string) {
  return request<OutboundResolution>(`/exchanges/${id}/outbound-candidates`)
}

export interface OverrideOutboundVariantResult {
  exchangeId: string
  orderId: string
  variantId: string
}

/** Corrects an auto-committed (or any still-unpicked) exchange's outbound variant
 *  before pack. 409s once a piece has already been scanned for the order. */
export function overrideOutboundVariant(id: string, variantId: string) {
  return request<OverrideOutboundVariantResult>(`/exchanges/${id}/outbound-variant`, {
    method: 'POST',
    body: JSON.stringify({ variantId }),
  })
}

export interface AttachExchangeResult {
  exchangeId: string
  matchedOrderId: string
  status: string
}

/** Part D — merchant supplies (or confirms) the order the old item is returning from. */
export function attachExchange(id: string, orderId: string) {
  return request<AttachExchangeResult>(`/exchanges/${id}/attach`, {
    method: 'POST',
    body: JSON.stringify({ orderId }),
  })
}

// ── Exchange reference S2 (2026-11-18) — the drawer's "Link to order" ──────────────

export interface ExchangeOrderItem {
  productTitle: string | null
  variantTitle: string | null
  sku: string | null
  quantity: number
}

/** One of the tenant's orders (never an internal one) — what the order drawer already shows, no phone. */
export interface ExchangeOrderHit {
  id: string
  number: string
  placedAt: string | null
  customerName: string | null
  items: ExchangeOrderItem[]
}

export interface ExchangeOrderSearchResult {
  query: string
  /** true for an empty query: orders of the courier's receiver phone. */
  suggested: boolean
  orders: ExchangeOrderHit[]
  /** A clean number no order has, below the lowest Traced holds, with Shopify connected. */
  importOption: { number: string } | null
}

/** Owner / manager. Max 20, newest first. Empty q → suggestions. */
export function searchExchangeOrders(id: string, q: string) {
  return request<ExchangeOrderSearchResult>(`/exchanges/${id}/order-search?q=${encodeURIComponent(q)}`)
}

export type ExchangeImportStatus = 'FOUND' | 'LINKED' | 'NOT_FOUND' | 'UNAVAILABLE' | 'NOT_PRE_CONNECT'

export interface ExchangeImportResult {
  status: ExchangeImportStatus
  /** The importer's reason (IMPORTED / REUSED / NOT_FOUND / AMBIGUOUS / NO_CATALOG_LINES / CACHED_MISS / …). */
  reason: string | null
  number: string | null
  items: ExchangeOrderItem[]
  /** The exchange's status after a link. */
  exchangeStatus: string | null
}

/** "Import from Shopify" (a pre-connect order, by number). link=false → FOUND + items; link=true → LINKED. */
export function importExchangeParent(id: string, number: string, link: boolean) {
  return request<ExchangeImportResult>(`/exchanges/${id}/import-parent`, {
    method: 'POST',
    body: JSON.stringify({ number, link }),
  })
}

/** Part D — accept the physical item back with no order link. */
export function acceptExchangeBareReturn(id: string) {
  return request<void>(`/exchanges/${id}/bare-return`, { method: 'POST' })
}

/** Part D — dismiss an unmatched/needs_confirmation exchange. */
export function dismissExchange(id: string) {
  return request<void>(`/exchanges/${id}/dismiss`, { method: 'POST' })
}

export interface MapExchangeResult {
  exchangeId: string
  orderId: string
  status: string
}

/** B0: a refusal (e.g. 409 EXCHANGE_SHADOW_CONFLICT) throws ServerMessageError with the server's EN / AR words. */
export function mapExchange(id: string, outboundVariantId: string, inboundVariantId: string) {
  return requestReadable<MapExchangeResult>(`/exchanges/${id}/map`, {
    method: 'POST',
    body: JSON.stringify({ outboundVariantId, inboundVariantId }),
  })
}

// ── Exchange reference S3a (2026-11-18) — multi-item mapping ─────────────────────

/** One row of the N-row mapping. variantId null only on an inbound row ("don't know yet"). */
export interface ExchangeItemRowInput {
  variantId: string | null
  quantity: number
  descriptionHint: string | null
}

/** N outbound rows (each mapped) + inbound rows → one replacement order with one line per outbound row. */
export function mapExchangeItems(id: string, outbound: ExchangeItemRowInput[], inbound: ExchangeItemRowInput[]) {
  return requestReadable<MapExchangeResult>(`/exchanges/${id}/map-items`, {
    method: 'POST',
    body: JSON.stringify({ outbound, inbound }),
  })
}

/** A line of the exchange's linked original order (what the old items can be). */
export interface ExchangeOriginalLine {
  orderItemId: string
  variantId: string
  quantity: number
  productTitle: string | null
  variantTitle: string | null
  sku: string | null
  imageUrl: string | null
}

export function getExchangeOriginalLines(id: string) {
  return request<ExchangeOriginalLine[]>(`/exchanges/${id}/original-lines`)
}

// ── FR-EXCHANGE Step 4a-2 — CRP refund feed ──────────────────────────────────
// Raw column-labelled response, same convention as ExchangeSummary above. order_id is
// always present (a CRP leg is created already tied to its order) — unlike an exchange's
// matched_order_id, which is nullable pre-match.

export interface RefundLeg {
  id: string
  tracking_number: string
  internal_state: string
  order_id: string
  order_number: string
  customer_name: string | null
  customer_phone: string | null
  /** OrderStatusDeriver.deriveLegStatus(internal_state) — the same primitive the order
   *  detail drawer's return-leg badge already uses. Render with <LegStatusBadge>. */
  leg_status: { primaryKey: string; tone: DerivedTone }
  /** Step 4-close Part 2 — ADDITIVE piece-disposition facet, layered on internal_state,
   *  never replacing leg_status. Only meaningful once internal_state='returned'
   *  (pre-that, always 'in_transit'): 'needs_inspection' while any piece for this order
   *  is still at return_pending_inspection, 'resolved' once none are. */
  inspection_state: 'in_transit' | 'needs_inspection' | 'resolved' | 'received_untracked'
  /** Step 5: the return_to_receive exception for this leg is still open (untracked parcel
   *  marked received, not yet added in Receiving). Absent on older responses. */
  awaiting_receiving?: boolean
  /** G4b — present only for a generic (non-Bosta courier) return leg: its carrier. */
  carrier?: string | null
}

export function getRefunds(page = 0, size = 100) {
  return request<RefundLeg[]>(`/refunds?page=${page}&size=${size}`)
}

// ── Returns & exchanges — one row per real-world return (Step 1 API, Step 2 UI) ──

export type CaseStage = 'to_do' | 'in_progress' | 'done'
export type CaseTone = 'action' | 'problem' | 'moving' | 'done_good' | 'done_closed'
export type CaseTile = 'toApprove' | 'replacementToChoose' | 'toLinkOrder' | 'refundToRecord' | 'bookingProblem'

export interface ReturnCase {
  /** A portal request · B dashboard exchange · C courier return no request holds · S a Shopify return (S2). */
  caseType: 'A' | 'B' | 'C' | 'S'
  id: string
  kind: 'refund' | 'exchange'
  /** V248 — present only on a defect replacement (the same item again), case A. */
  exchangeKind?: 'replacement'
  /** RR reference (A) or Bosta tracking number (B, C). */
  reference: string
  source: 'returns_page' | 'bosta' | 'shopify'
  /** Null when redacted (shown as "—"). */
  customerName: string | null
  /** Null = not found. */
  orderNumber: string | null
  stage: CaseStage
  nextStep: string
  tone: CaseTone
  overdueDays: number | null
  /** A: request status · B: exchange status · C: courier internal state. */
  status: string | null
  reason: {
    bookingStatus: string | null
    bookingError: string | null
    itemsCount: number | null
    arrivedCount: number | null
    awaitingCount: number | null
    candidateCount: number | null
    candidateReferences: string | null
    trackingNumber: string | null
    refundTotal: string | null
    currency: string | null
    closeReason: string | null
    inspectionState: 'in_transit' | 'needs_inspection' | 'resolved' | 'received_untracked' | null
    /** G4a — only on a request booked with the merchant's own courier (bookingStatus 'manual'). */
    carrierName?: string | null
  }
  alerts: string[]
  itemsSummary: string
  itemsSummaryAr: string
  notScanned: boolean
  updatedAt: string
  /** C only. */
  legStatus: { primaryKey: string; tone: DerivedTone } | null
  target: { requestId: string | null; exchangeId: string | null; shipmentId: string | null; orderId?: string }
  /** S2: a Traced request / Shopify return on an order that has both. Absent otherwise. */
  duplicate?: boolean
  /** S2: S rows only — the read-only Shopify block. */
  shopify?: ShopifyReturnView
  /** Merge exchange requests (2026-12-01) — a requested request whose order has 2+ requested requests. Absent otherwise. */
  sameOrderRequests?: SameOrderRequests
  /** Merge exchange requests — another exchange of the same order is already approved / booked (its reference). */
  sameOrderBooked?: string
}

/** Merge exchange requests — the requested requests of one order and whether they can be approved as one. */
export interface SameOrderRequests {
  count: number
  requestIds: string[]
  references: string[]
  canApproveTogether: boolean
  /** A MERGE_* code — present only when canApproveTogether is false. */
  blockedReason?: string
}

export interface ReturnCasePage { items: ReturnCase[]; nextCursor: string | null }

export interface ReturnCaseCounts {
  stages: { all: number; to_do: number; in_progress: number; done: number }
  tiles: Record<CaseTile, number>
  /** S2: present only when the tenant has Shopify returns — the source chips' counts. */
  sources?: { traced: number; shopify: number }
}

export type CaseSource = 'traced' | 'shopify'

export interface ReturnCaseFilter {
  stage?: CaseStage | 'all'
  type?: 'refund' | 'exchange'
  tile?: CaseTile
  q?: string
  source?: CaseSource
}

export function getReturnCases(filter: ReturnCaseFilter, cursor?: string | null, limit = 25) {
  const params = new URLSearchParams({ limit: String(limit) })
  if (filter.stage) params.set('stage', filter.stage)
  if (filter.type) params.set('type', filter.type)
  if (filter.tile) params.set('tile', filter.tile)
  if (filter.q) params.set('q', filter.q)
  if (filter.source) params.set('source', filter.source)
  if (cursor) params.set('cursor', cursor)
  return request<ReturnCasePage>(`/returns-exchanges?${params.toString()}`)
}

export function getReturnCaseCounts(type?: 'refund' | 'exchange', q?: string, source?: CaseSource) {
  const params = new URLSearchParams()
  if (type) params.set('type', type)
  if (q) params.set('q', q)
  if (source) params.set('source', source)
  const qs = params.toString()
  return request<ReturnCaseCounts>(`/returns-exchanges/counts${qs ? `?${qs}` : ''}`)
}

// ── Returns portal — merchant side (Step 4b API, Step 4e-A UI) ─────────────────

export type ReturnRequestStatus =
  | 'requested' | 'approved' | 'rejected' | 'pickup_booked' | 'received'
  | 'refund_pending' | 'refunded' | 'cancelled' | 'closed' | 'exchanged'

/** Step 4d-1 — why a request was closed without a refund. */
export type ReturnRequestCloseReason = 'no_refund' | 'rest_not_coming' | 'other' | 'exchange_failed' | 'nothing_owed'
  /** Merge exchange requests — combined into another request (never a rejection). */
  | 'merged'

/** Step 4c-3 — the Bosta return pickup booking (null = never attempted). */
export type BookingStatus = 'pending' | 'booked' | 'failed' | 'failed_ambiguous' | 'needs_review'
  /** G4a — the order went out with another courier: the merchant books the return with them. */
  | 'manual'

export interface ReturnRequestRow {
  id: string
  /** V248 — present only on a defect replacement (the same item again). */
  exchangeKind?: 'replacement'
  reference: string
  orderNumber: string
  customerName: string | null
  itemCount: number
  reasonCodes: string[]
  status: ReturnRequestStatus
  bookingStatus?: BookingStatus | null
  createdAt: string
  /** Step 4d-2 (R6). Absent on older responses. */
  arrivedCount?: number
  awaitingCount?: number
  closeReason?: ReturnRequestCloseReason | null
  currency?: string
  /** Sum of refunds that aren't voided, e.g. "640.00". */
  refundTotal?: string
  /** Days waiting for the refund while the refund_pending_overdue alert is open; null otherwise. */
  refundOverdueDays?: number | null
  /** A product that isn't part of the request came back (unexpected_item_received). */
  unexpectedItem?: boolean
  /** G4a — present only when bookingStatus is 'manual': the courier the merchant books the return with. */
  manualCarrierName?: string | null
  /** Step 5b — 'exchange' for a same-product size/colour exchange. Absent on older responses. */
  type?: 'refund' | 'exchange'
}

export interface ReturnRequestPage {
  items: ReturnRequestRow[]
  total: number
}

export interface ReturnRequestItem {
  id: string
  pieceId: string | null
  shortCode: string | null
  variantId: string
  productTitle: string
  variantTitle: string | null
  imageUrl: string | null
  reasonCode: string
  active: boolean
  /** Step 4d-1/4d-2 — item lifecycle and its inspection outcome. Absent on older responses. */
  itemStatus?: 'awaiting' | 'arrived' | 'done' | 'not_coming'
  arrivedAt?: string | null
  /** Q2: this item's piece was received through a scan on a paired phone. */
  viaPhone?: boolean
  /** Step 6a — false for an item of an UNTRACKED order line (no piece: pieceId / shortCode null). */
  tracked?: boolean
  orderItemId?: string | null
  unitNo?: number | null
  /** Step 6a — set when an untracked item was marked Arrived. */
  arrivedCondition?: 'sellable' | 'damaged' | null
  /** Step 5b — the variant an exchange sends out, with its live stock at render time. */
  replacementVariantId?: string | null
  replacementVariantTitle?: string | null
  /** 2026-11-13 — present only when the replacement is ANOTHER product (F3 / Lookup): its product, image, SKU. */
  replacementProductTitle?: string
  replacementImageUrl?: string
  replacementSku?: string
  replacementAvailable?: number
  replacementInStock?: boolean
  disposition?: 'pending' | 'restocked' | 'damaged' | 'mismatch' | null
  damageReason?: string | null
  /** P3 — the customer's photos of this item (bytes: fetchRequestPhoto). */
  photos?: Array<{ id: string; width: number; height: number }>
  /** P3 — set when every photo of this item was removed (90-day retention / privacy request). */
  photosRemoved?: { at: string; reason: 'retention' | 'privacy' } | null
}

/** Step 4d-2 — one entry of the request history (return_request_events). */
export interface ReturnRequestEvent {
  type: string
  actorId: string | null
  actorName: string | null
  occurredAt: string
  metadata: Record<string, unknown> | null
}

export type RefundMethod = 'cash' | 'instapay' | 'wallet' | 'bank_transfer' | 'other'

export interface ReturnRefund {
  id: string
  method: RefundMethod
  amount: string
  currency: string
  refundedOn: string
  reference: string | null
  note: string | null
  recordedByName: string | null
  createdAt: string
  voided: boolean
  voidedAt: string | null
  voidedByName: string | null
  voidNote: string | null
}

export interface LinkCandidate {
  id: string
  reference: string
  decidedAt: string | null
  itemCount: number
  itemSummary: string | null
}

/** A courier return on the request's order that no request holds yet (R5). */
export interface LinkableParcel {
  shipmentId: string
  trackingNumber: string
  itemsCount: number | null
  description: string | null
  descriptionAr: string | null
  candidates: LinkCandidate[]
}

export interface RefundSuggestion {
  amount: string | null
  currency: string
  /** F2: 'frozen' = the price paid frozen at submit, less the request's fee. */
  source: 'shopify' | 'stored_order' | 'catalog' | 'frozen' | null
  approximate: boolean
  /** F2, source 'frozen' only. */
  itemValue?: string
  fee?: string
  feeWaived?: boolean
  lines: Array<{ variantId: string; productTitle: string; variantTitle: string | null; quantity: number;
    unitPrice: string | null; lineTotal: string | null }>
}

/** V117 — a pickup address typed in the portal. Fields are null once removed for a privacy request. */
export interface CustomPickupAddress {
  firstLine: string | null
  secondLine: string | null
  buildingNumber: string | null
  floor: string | null
  apartment: string | null
  redacted: boolean
}

/** Returns portal fees F2 — a request's frozen fee breakdown (present only when a fee rule was on at submit). */
export interface RequestAmounts {
  kind: 'refund' | 'exchange'
  currency: string
  itemValue: string
  approximate: boolean
  fee: string
  feeWaived: boolean
  waiveReason: 'merchant_fault' | 'merchant_override' | null
  calculatedFee: string | null
  mode: 'fixed' | 'percent' | null
  percent: string | null
  areaSource: 'rule' | 'city' | 'district' | null
  refundDue: string | null
  /** Exchange: what the customer pays (price difference + fee). */
  collect: string | null
  /** F4 — who collects it (present only when there is something to collect): Bosta as COD on the booked exchange,
   *  Bosta once booked, the merchant's own courier (display only), or the merchant (booked without a COD). */
  collector?: 'bosta' | 'bosta_pending' | 'courier' | 'merchant'
  /** F4 — the COD booked with Bosta ('bosta' only). */
  bookedCod?: string | null
  /** F3 — an exchange's price difference (null when it didn't apply) and what the customer is owed. */
  paidPrice?: string | null
  replacementPrice?: string | null
  priceDifference?: string | null
  /** Q5 — present (true) only when the difference applied but the price paid wasn't known: none charged or refunded. */
  priceDifferenceUnknown?: boolean
  customerOwed?: string | null
  nothingOwed: boolean
  overriddenAt: string | null
  overriddenByName: string | null
  canOverride: boolean
}

export interface ReturnRequestDetail {
  /** F2 — absent when the request has no fee. */
  amounts?: RequestAmounts
  /** V248 — present only on a defect replacement (the same item again). */
  exchangeKind?: 'replacement'
  id: string
  reference: string
  orderId: string
  orderNumber: string
  customerName: string | null
  customerPhone: string | null
  type: string
  status: ReturnRequestStatus
  email: string | null
  note: string | null
  createdAt: string
  deliveredAt: string | null
  /** P4b: fetched by the returns portal for a purchase made before the store connected — not in the Orders list. */
  orderedBeforeTraced?: boolean
  /** Order address city / zone — the fallback when no pickup area was chosen. */
  pickupCity: string | null
  pickupZone: string | null
  /** Step 4c-2 — the chosen pickup area snapshot (null when none). */
  pickupCityId: string | null
  pickupCityName: string | null
  pickupDistrictId: string | null
  pickupDistrictName: string | null
  pickupDistrictNameAr: string | null
  /** V117 — 'order' (the delivery address) or 'custom' (the customer typed a different address). */
  pickupAddressSource?: 'order' | 'custom'
  /** V117 — present only when pickupAddressSource is 'custom'. */
  customAddress?: CustomPickupAddress
  /** GDPR — the customer's email, note and typed pickup address were removed after a privacy request. */
  piiRedacted?: boolean
  /** Step 4c-3 — the Bosta return pickup booking. */
  bookingStatus?: BookingStatus | null
  /** G4a — present only for an order shipped with another courier (never on a Bosta order's request). */
  otherCourier?: OtherCourierReturn
  bookingError?: string | null
  /** 2026-11-07 — present only when Bosta refused a booking sent without a district: choose the area, book again. */
  bookingFailureReason?: 'district_required'
  bostaTrackingNumber?: string | null
  bookingAttemptedAt?: string | null
  bookingVerifiedAt?: string | null
  decidedAt: string | null
  decidedBy: string | null
  decidedByName: string | null
  rejectionReason: string | null
  returnShipmentId: string | null
  /** Step 4d-1 — set when status is 'closed'. Absent on older responses. */
  closeReason?: ReturnRequestCloseReason | null
  closeNote?: string | null
  closedAt?: string | null
  closedByName?: string | null
  items: ReturnRequestItem[]
  /** Step 4d-2. Absent on older responses. */
  receivedAt?: string | null
  history?: ReturnRequestEvent[]
  refunds?: ReturnRefund[]
  refundTotal?: string
  currency?: string
  refundedAt?: string | null
  refundedByName?: string | null
  returnTrackingNumber?: string | null
  unexpectedItems?: Array<{ pieceId: string; shortCode: string | null; productTitle: string; variantTitle: string | null }>
  /** Defect replacement S5 (D2) — present only when the replacement's new piece came back after it was delivered. */
  replacementCameBack?: Array<{ pieceId: string; shortCode: string | null; productTitle: string; variantTitle: string | null; at: string }>
  linkableParcels?: LinkableParcel[]
  /** Step 5b — the customer agreed to a refund if the replacement sells out first. */
  refundFallbackOk?: boolean
  /** P2 — the customer's refund choice: method + "••••1234" hint only (details: getRefundDetails). */
  refundMethod?: string | null
  refundHint?: string | null
  refundDetailsAvailable?: boolean
  refundDetailsPurgedAt?: string | null
  /** Step 5c (X5) — the exchange Traced booked for this request; null until it exists. Exchange requests only. */
  exchange?: ExchangeProgress | null
  /** Step 5c — approved before "Allow exchanges" was switched on and never booked: "Book now". */
  bookNowAvailable?: boolean
  /** Shopify-native returns S5a — the request's Shopify return. Absent when the feature doesn't apply. */
  shopifySync?: ShopifySyncState
  /** Merge exchange requests (2026-12-01) — every key below is absent when it doesn't apply. */
  sameOrderRequests?: SameOrderRequests
  sameOrderBooked?: string
  /** This request was combined into another one (closeReason 'merged'). */
  mergedInto?: { id: string; reference: string }
  /** References of the requests combined into this one. */
  mergedFrom?: string[]
  /** The ended exchange's replacement order that couldn't be cancelled (already packed / with the courier). */
  replacementToCancel?: { orderId: string; number: string }
  /** A Bosta waybill the merchant must cancel in Bosta (Traced can't). */
  bostaWaybillToCancel?: string
}

/** Merge exchange requests — GET /return-requests/{id}/approve-together (the confirm dialog). */
export interface ApproveTogetherPreview extends SameOrderRequests {
  requests: Array<{ id: string; reference: string; type: string; items: number; createdAt: string }>
  survivorReference: string
  amounts?: { currency: string; fee: string; priceDifference: string; collect: string; customerOwed: string }
}

export function getApproveTogether(id: string) {
  return transferCommandRequest<ApproveTogetherPreview>(`/return-requests/${id}/approve-together`, { method: 'GET' })
}

/** Approve the order's requested exchanges as ONE (the oldest survives with every item). */
export function approveTogether(id: string, requestIds: string[]) {
  return transferCommandRequest<{ requestId: string; reference: string; mergedReferences: string[] }>(
    `/return-requests/${id}/approve-together`, { method: 'POST', body: JSON.stringify({ requestIds }) })
}

/** An ended exchange's replacement order, once unpacked → cancel it (409 REPLACEMENT_LEFT while it isn't). */
export function cancelReplacementOrder(id: string) {
  return transferCommandRequest<void>(`/return-requests/${id}/cancel-replacement`, { method: 'POST' })
}

/** S5a — ShopifyReturnSyncService.detailBlock. */
export interface ShopifySyncState {
  status: 'waiting' | 'skipped' | 'pending' | 'created' | 'failed' | 'failed_ambiguous' | 'needs_review' | 'resolved'
  reason?: string | null
  attemptsExhausted?: boolean
  returnName?: string | null
  adminUrl?: string | null
  actionsNeedCheck?: boolean
  outOfStep?: boolean
  canRetry?: boolean
  canMarkChecked?: boolean
  /** R2 — why the Shopify return isn't closed / cancelled yet (present only while something blocks it). */
  endBlockers?: string[]
  /** R2 — the close / cancel waits for a person: "Try again" re-reads Shopify first (present only when true). */
  canRetryEnd?: boolean
  /** R3 — each refund row's record in Shopify (present only while there is one to show). */
  refunds?: ShopifyRefundRecordState[]
  /** R3 — "I recorded it in Shopify" (present only when true). */
  canMarkRefundRecorded?: boolean
  /** R3 — a refund recorded in Shopify was voided in Traced afterwards (present only when true). */
  refundVoidedAfterRecorded?: boolean
  /** R4 — the exchange item Traced put aside in Shopify (present only when the request has one). */
  exchangeHold?: ShopifyExchangeHoldState
}

/** R4 — ShopifyExchangeHoldRules.drawer. */
export interface ShopifyExchangeHoldState {
  /** In order, each present once it happened. */
  steps: Array<'put_aside' | 'released' | 'shipped' | 'fulfilled_in_shopify' | 'undone'>
  /** What a person must do in Shopify (absent when nothing). */
  action?: 'fulfil_in_shopify' | 'undo_in_shopify' | 'hold_in_shopify'
  trackingNumber?: string
  /** R4d — why the hold ended while the request goes on (absent otherwise). */
  note?: 'released_not_approved' | 'new_return_coming'
  /** With note released_not_approved: the store's release window (absent = keep held). */
  releaseDays?: number
  /** R4e — what Shopify shows that Traced doesn't (absent when nothing). */
  warnings?: Array<{ code: 'stale_balance' | 'price_unmatched' | 'processed_no_refund', amount?: string }>
}

/** R3 — ShopifyReturnSyncService.refundStates. */
export interface ShopifyRefundRecordState {
  id: string
  amount: string
  currency: string
  state: 'recorded' | 'waiting' | 'record_yourself_payment' | 'record_yourself_permission' | 'unconfirmed'
}

/** Step 5c — what the X5 progress is derived from (ReturnRequestService.exchangeProgress). */
export interface ExchangeProgress {
  trackingNumber: string
  exchangeStatus: string
  orderId: string | null
  orderNumber: string | null
  /** The internal replacement order's status (new → … → awaiting_pickup). */
  orderStatus: string | null
  /** Its forward leg's internal_state (created / with_courier / delivered / …). */
  shipmentState: string | null
  deliveredAt: string | null
  withCourierAt: string | null
}

export function getReturnRequests(page = 0, size = 25, status?: ReturnRequestStatus) {
  const params = new URLSearchParams({ page: String(page), size: String(size) })
  if (status) params.set('status', status)
  return request<ReturnRequestPage>(`/return-requests?${params.toString()}`)
}

export function getReturnRequest(id: string) {
  return request<ReturnRequestDetail>(`/return-requests/${id}`)
}

export function approveReturnRequest(id: string) {
  return request<void>(`/return-requests/${id}/approve`, { method: 'POST' })
}

export function rejectReturnRequest(id: string, reason: string) {
  return request<void>(`/return-requests/${id}/reject`, { method: 'POST', body: JSON.stringify({ reason }) })
}

// Booking actions use transferCommandRequest so a typed refusal (e.g. REVIEW_MODE_UNAVAILABLE in review
// mode) reaches the caller as a TransferCommandError with its EN/AR message; any other failure is the
// same "<status>: <text>" Error as request().

/** Step 5c — an approved exchange that was never booked → book it now. */
export function bookExchangeNow(id: string) {
  return transferCommandRequest<void>(`/return-requests/${id}/booking/book-now`, { method: 'POST' })
}

/** S5a — "Try again" on the request's Shopify return (failed / unconfirmed / not synced). */
export function retryShopifySync(id: string) {
  return transferCommandRequest<{ status?: string } | void>(`/return-requests/${id}/shopify-sync/retry`, { method: 'POST' })
}

/** S5a — "Check again": run the request's next Shopify step now. */
export function checkShopifySync(id: string) {
  return transferCommandRequest<void>(`/return-requests/${id}/shopify-sync/check`, { method: 'POST' })
}

/** S5a — "I checked it in Shopify". */
export function markShopifySyncChecked(id: string) {
  return transferCommandRequest<void>(`/return-requests/${id}/shopify-sync/checked`, { method: 'POST' })
}

/** R3 — "I recorded it in Shopify": the refunds left to a person are settled by hand. */
export function markShopifyRefundRecorded(id: string) {
  return transferCommandRequest<void>(`/return-requests/${id}/shopify-sync/refund-recorded`, { method: 'POST' })
}

/** S5a — the owner's "Create returns in Shopify" switch (visible only for listed tenants). */
export interface ShopifyReturnsSyncSettings {
  visible: boolean
  enabled?: boolean
  since?: string | null
  permissionGranted?: boolean
  /** R4 — "Put exchange items aside in Shopify" + auto-release (releaseDays null = keep held until I act). */
  exchangeHold?: { enabled: boolean; since?: string | null; releaseDays: number | null; permissionGranted: boolean }
}

export function getShopifyReturnsSync() {
  return request<ShopifyReturnsSyncSettings>('/tenant/shopify-returns-sync')
}

export function setShopifyReturnsSync(enabled: boolean) {
  return transferCommandRequest<ShopifyReturnsSyncSettings>('/tenant/shopify-returns-sync',
    { method: 'PUT', body: JSON.stringify({ enabled }) })
}

/** R4 — the owner's exchange hold switch and release setting. */
export function setShopifyExchangeHold(enabled: boolean, releaseDays: number | null) {
  return transferCommandRequest<ShopifyReturnsSyncSettings>('/tenant/shopify-returns-sync/exchange-hold',
    { method: 'PUT', body: JSON.stringify({ enabled, releaseDays }) })
}

/** 'failed' → book again. */
export function retryBooking(id: string) {
  return transferCommandRequest<void>(`/return-requests/${id}/booking/retry`, { method: 'POST' })
}

/** "It wasn't booked — retry": 'failed_ambiguous' → 'failed' → book again. */
export function markBookingNotBooked(id: string) {
  return transferCommandRequest<void>(`/return-requests/${id}/booking/not-booked`, { method: 'POST' })
}

/** "It was booked — enter tracking number" (checked against Bosta by the backend). */
/** G4a — the drawer's block for a request whose order went out with another courier. */
export interface OtherCourierReturn {
  /** The courier the order was delivered with. */
  forwardCarrierName: string | null
  /** The courier the merchant books the return with (defaults to the order's). */
  carrierName: string | null
  /** Where the courier collects: the customer and the delivery address. Null fields after a privacy request. */
  pickup: { name: string | null; phone: string | null; addressLines: string[] }
  /** G4b — a generic exchange: the replacement the merchant ships (its outbound waybill once entered). */
  replacement?: {
    orderId: string; orderNumber: string; outboundTrackingNumber: string | null; outboundState: string | null
    /** C2 — present only for an exchange made in Lookup. */
    lookupExchange?: LookupExchangeDrawer
  }
}

/** C2 — the drawer's Lookup exchange block: the reserved piece, whether it left, whether it can be cancelled. */
export interface LookupExchangeDrawer {
  pieceId: string | null
  pieceShortCode: string | null
  pieceStatus: string | null
  left: boolean
  cancelled: boolean
  canCancel: boolean
}

export interface ManualCourierResult {
  outcome: 'CARRIER_SET' | 'LEG_CREATED' | 'OUTBOUND_CREATED' | 'LEGS_CREATED'
  carrierName: string
  trackingNumber: string | null
  returnShipmentId: string | null
  /** G4b — the replacement's outbound waybill, when this call set it. */
  outboundTrackingNumber?: string | null
}

/**
 * G4a — record the courier and, optionally, the return's tracking number (creates its return parcel).
 * G4b — for an exchange, also the replacement's outbound waybill (makes the replacement pickable).
 */
export function setManualCourier(id: string, carrier: string, trackingNumber?: string, outboundTrackingNumber?: string) {
  return transferCommandRequest<ManualCourierResult>(`/return-requests/${id}/manual-courier`, {
    method: 'POST', body: JSON.stringify(outboundTrackingNumber
      ? { carrier, trackingNumber: trackingNumber || null, outboundTrackingNumber }
      : { carrier, trackingNumber: trackingNumber || null }),
  })
}

export interface OtherCouriersReturnsSetting {
  /** The store ships with other couriers (Settings → Couriers). */
  available: boolean
  enabled: boolean
  since: string | null
}

/** G4a — "Accept returns for orders shipped with other couriers". */
export function getOtherCouriersReturns() {
  return request<OtherCouriersReturnsSetting>('/tenant/portal-settings/other-couriers')
}

export function setOtherCouriersReturns(enabled: boolean) {
  return transferCommandRequest<OtherCouriersReturnsSetting>('/tenant/portal-settings/other-couriers', {
    method: 'PUT', body: JSON.stringify({ enabled }),
  })
}

// ── Returns portal fees F1: Customer fees + Exchange pricing (data only until F2 / F3) ──────────

export type FeeKind = 'exchange' | 'refund'
export type FeeMode = 'fixed' | 'percent'

export interface FeeRule {
  kind: FeeKind
  enabled: boolean
  mode: FeeMode
  amount: number | null
  percent: number | null
  minAmount: number | null
  maxAmount: number | null
  waiveMerchantFault: boolean
  updatedAt: string
}

export interface FeeRuleInput {
  enabled: boolean
  mode: FeeMode
  amount: number | null
  percent: number | null
  minAmount: number | null
  maxAmount: number | null
  waiveMerchantFault: boolean
}

export interface FeeAreaOverride {
  id: string
  kind: FeeKind
  cityId: string
  cityName: string | null
  cityNameAr: string | null
  districtId: string | null
  districtName: string | null
  districtNameAr: string | null
  mode: FeeMode
  amount: number | null
  percent: number | null
  minAmount: number | null
  maxAmount: number | null
}

export interface FeeAreaOverrideInput {
  kind: FeeKind
  cityId: string
  districtId: string | null
  mode: FeeMode
  amount: number | null
  percent: number | null
  minAmount: number | null
  maxAmount: number | null
}

export interface ExchangePricing {
  anyProduct: boolean
  sameOrLowerOnly: boolean
  maxDifference: number | null
  /** Same-product exchanges ignore the price difference. Defaults to true for stores that existed before it. */
  freeVariantSwaps: boolean
  /**
   * V223 — with free swaps off, a same-product swap to a LOWER price pays the customer back the difference (default
   * false: floored at 0). Absent in a PUT body = keep the stored value.
   */
  sameProductSwapRefunds?: boolean
  /** V281 — "Block cheaper exchanges" (fees only). Absent in a PUT body = keep the stored value. */
  blockCheaper?: boolean
}

export interface CustomerFeeSettings {
  /** False until fees are charged (F2): the section is hidden and every write answers 404. */
  visible: boolean
  rules: Record<FeeKind, FeeRule | null>
  merchantFaultReasons: string[]
  overrides: FeeAreaOverride[]
  exchangePricing: ExchangePricing
  /** V248 — "Charge fees on defect replacements": a replacement (the same item again) pays the exchange fee. */
  replacementFees?: boolean
}

export interface FeeArea { id: string; name: string; nameAr: string | null }

const CUSTOMER_FEES = '/tenant/portal-settings/customer-fees'

export function getCustomerFees() {
  return request<CustomerFeeSettings>(CUSTOMER_FEES)
}

/** Bosta cities, or the districts of one city. */
export function getFeeAreas(cityId?: string) {
  return request<FeeArea[]>(`${CUSTOMER_FEES}/areas${cityId ? `?cityId=${encodeURIComponent(cityId)}` : ''}`)
}

export function saveFeeRule(kind: FeeKind, rule: FeeRuleInput) {
  return transferCommandRequest<CustomerFeeSettings>(`${CUSTOMER_FEES}/rules/${kind}`, { method: 'PUT', body: JSON.stringify(rule) })
}

export function saveMerchantFaultReasons(reasons: string[]) {
  return transferCommandRequest<CustomerFeeSettings>(`${CUSTOMER_FEES}/merchant-fault-reasons`, {
    method: 'PUT', body: JSON.stringify({ reasons }),
  })
}

/** V248 — owner only; one audit row per real change. */
export function saveReplacementFees(charge: boolean) {
  return transferCommandRequest<CustomerFeeSettings>(`${CUSTOMER_FEES}/replacement-fees`, {
    method: 'PUT', body: JSON.stringify({ charge }),
  })
}

export function saveExchangePricing(p: ExchangePricing) {
  return transferCommandRequest<CustomerFeeSettings>(`${CUSTOMER_FEES}/exchange-pricing`, { method: 'PUT', body: JSON.stringify(p) })
}

export function addFeeAreaOverride(o: FeeAreaOverrideInput) {
  return transferCommandRequest<CustomerFeeSettings>(`${CUSTOMER_FEES}/area-overrides`, { method: 'POST', body: JSON.stringify(o) })
}

export function deleteFeeAreaOverride(id: string) {
  return transferCommandRequest<CustomerFeeSettings>(`${CUSTOMER_FEES}/area-overrides/${id}`, { method: 'DELETE' })
}

export function confirmBooking(id: string, trackingNumber: string) {
  return transferCommandRequest<void>(`/return-requests/${id}/booking/confirm`, { method: 'POST', body: JSON.stringify({ trackingNumber }) })
}

// ── Step 4d-2: lifecycle actions and refunds (owner / manager) ───────────────

export function getRefundSuggestion(id: string) {
  return request<RefundSuggestion>(`/return-requests/${id}/refund-suggestion`)
}

export interface RecordRefundBody {
  method: RefundMethod
  amount: string
  refundedOn: string
  reference?: string
  note?: string
}

export function recordRefund(id: string, body: RecordRefundBody) {
  return request<{ id: string }>(`/return-requests/${id}/refunds`, { method: 'POST', body: JSON.stringify(body) })
}

export function voidRefund(id: string, refundId: string, note?: string) {
  return request<void>(`/return-requests/${id}/refunds/${refundId}/void`, { method: 'POST', body: JSON.stringify({ note }) })
}

/** Step 5b (X6) — exchange → refund (the customer agreed), then approve. */
export function switchExchangeToRefund(id: string) {
  return request<void>(`/return-requests/${id}/switch-to-refund`, { method: 'POST' })
}

export function markReturnRequestRefunded(id: string) {
  return request<void>(`/return-requests/${id}/mark-refunded`, { method: 'POST' })
}

/** Step 6a — an untracked request item arrived (sellable / damaged); owner / manager. */
export function markRequestItemArrived(id: string, itemId: string, condition: 'sellable' | 'damaged') {
  return request<void>(`/return-requests/${id}/items/${itemId}/arrived`, { method: 'POST', body: JSON.stringify({ condition }) })
}

export function undoRequestItemArrived(id: string, itemId: string) {
  return request<void>(`/return-requests/${id}/items/${itemId}/arrived/undo`, { method: 'POST' })
}

export function closeReturnRequest(id: string, reason: 'no_refund' | 'other' | 'exchange_failed' | 'nothing_owed', note?: string) {
  return request<void>(`/return-requests/${id}/close`, { method: 'POST', body: JSON.stringify({ reason, note }) })
}

/** Returns portal fees F2 — waive the fee, or set it (whole EGP); before approval only. */
export function overrideRequestAmounts(id: string, body: { waived: true } | { fee: number }) {
  return request<void>(`/return-requests/${id}/amounts`, { method: 'PUT', body: JSON.stringify(body) })
}

export function markRestNotComing(id: string) {
  return request<void>(`/return-requests/${id}/rest-not-coming`, { method: 'POST' })
}

export function linkReturnLeg(id: string, shipmentId: string) {
  return request<void>(`/return-requests/${id}/link-leg`, { method: 'POST', body: JSON.stringify({ shipmentId }) })
}

export interface PickupDistrict {
  id: string
  name: string
  nameAr: string | null
  zoneName: string | null
  zoneNameAr: string | null
}

/** GET /return-requests/{id}/pickup-areas — the request city's pickup-available districts. */
export interface ReturnRequestPickupAreas {
  cityId: string | null
  cityName: string | null
  cityNameAr: string | null
  districts: PickupDistrict[]
  selectedDistrictId: string | null
  editable: boolean
}

export function getReturnRequestPickupAreas(id: string) {
  return request<ReturnRequestPickupAreas>(`/return-requests/${id}/pickup-areas`)
}

export function setReturnRequestPickupArea(id: string, districtId: string) {
  return request<void>(`/return-requests/${id}/pickup-area`, { method: 'PUT', body: JSON.stringify({ districtId }) })
}

export interface PortalSettings {
  slug: string | null
  enabled: boolean
  autoApprove: boolean
  returnWindowDays: number
  logoUrl: string | null
  brandColor: string | null
  policyText: string | null
  /** Read-only — tenants.portal_pickup_booking (same value as portalPickupBooking). */
  pickupBooking: boolean
  /** Read-only for now (no switch in Settings yet). */
  portalPickupBooking: boolean
  /** The Bosta pickup location returns go back to (null until chosen). */
  returnLocationId: string | null
  returnLocationName: string | null
  /** Step 4c-3 — an active Bosta account exists (the booking switch needs it). */
  bostaConnected?: boolean
  /** Step 5c — "Allow exchanges" (needs pickup booking, Bosta and a return location). */
  exchangesEnabled?: boolean
  exchangesSince?: string | null
  /** P1 — the portal font (both languages); absent from older backends. */
  font?: string
  /** P1 — tenants.name, for the preview's wordmark. Read-only. */
  storeName?: string | null
  /** P1 — the uploaded logo (its bytes: GET /tenant/portal-settings/logo); null when none. */
  logo?: PortalLogoInfo | null
  /** P2 — refund methods the portal offers (bank_transfer | instapay | wallet | cash); [] = not asked. */
  refundMethods?: string[]
  /** P3 — customers must add 1–3 photos per item. */
  requirePhotos?: boolean
  /** V281 — the portal's heading per language (null = the portal's default). */
  titleEn?: string | null
  titleAr?: string | null
  /** V281 — "Allow returns (refunds)"; false = the portal is exchange-only. */
  refundsEnabled?: boolean
}

export interface PortalLogoInfo {
  contentType: string
  sizeBytes: number
  width: number
  height: number
  /** Changes whenever the logo does. */
  version: string
  /** The public versioned URL the portal uses (null while there's no slug). */
  url?: string | null
}

/**
 * returnLocationId: sent to change it; null/absent leaves the saved one as it is.
 * pickupBooking (Step 4c-3): sent only when the switch changed; absent leaves it as it is.
 */
export type PortalSettingsInput =
  Omit<PortalSettings, 'pickupBooking' | 'portalPickupBooking' | 'returnLocationName' | 'bostaConnected'
    | 'exchangesEnabled' | 'exchangesSince' | 'font' | 'storeName' | 'logo' | 'refundMethods' | 'requirePhotos'
    | 'titleEn' | 'titleAr' | 'refundsEnabled'>
  & { pickupBooking?: boolean; exchangesEnabled?: boolean; font?: string; refundMethods?: string[]; requirePhotos?: boolean
    /** V281 — sent only when changed; '' clears it. */
    titleEn?: string; titleAr?: string
    /** V281 — sent only when changed; at least one of refundsEnabled / exchangesEnabled stays on (409 otherwise). */
    refundsEnabled?: boolean }

export interface BostaReturnLocation {
  id: string
  name: string
  isDefault: boolean
  cityName: string | null
}

/** GET /tenant/bosta/return-locations failed; code = NO_BOSTA_ACCOUNT | BOSTA_KEY_REFUSED | BOSTA_UNAVAILABLE. */
export class ReturnLocationsError extends Error {
  constructor(public readonly status: number, public readonly code: string | null) {
    super(`${status}: ${code ?? 'error'}`)
  }
}

/** Reads the error body (its code) — the shared request() drops it. */
export async function getReturnLocations(): Promise<BostaReturnLocation[]> {
  const token = getAccessToken()
  const res = await fetch(`${BASE}/tenant/bosta/return-locations`, {
    credentials: 'include',
    headers: token ? { Authorization: `Bearer ${token}` } : {},
  })
  if (!res.ok) {
    const body = await res.json().catch(() => null) as { error?: string } | null
    throw new ReturnLocationsError(res.status, body?.error ?? null)
  }
  const data: unknown = await res.json().catch(() => null)
  return Array.isArray(data) ? (data as BostaReturnLocation[]) : []
}

export function getPortalSettings() {
  return request<PortalSettings>('/tenant/portal-settings')
}

/** A 400/409 from PUT /tenant/portal-settings, tied to one field when {@code field} is set. */
export class PortalSettingsError extends Error {
  constructor(
    public readonly status: number,
    public readonly field: string | null,
    public readonly code: string | null,
  ) {
    super(`${status}: ${code ?? 'error'}`)
  }
}

/** Reads the error body (field + code) — the shared request() drops it. */
export async function savePortalSettings(input: PortalSettingsInput): Promise<PortalSettings> {
  const token = getAccessToken()
  const res = await fetch(`${BASE}/tenant/portal-settings`, {
    method: 'PUT',
    credentials: 'include',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify(input),
  })
  if (!res.ok) {
    const body = await res.json().catch(() => null) as { field?: string | null; error?: string } | null
    throw new PortalSettingsError(res.status, body?.field ?? null, body?.error ?? null)
  }
  return res.json()
}

/** P2 — the customer's decrypted refund details (owner / manager; never cached). */
export interface RefundDetailsView {
  method: string
  holderName?: string
  bankName?: string
  account?: string
  instapay?: string
  provider?: string
  walletNumber?: string
}

export function getRefundDetails(requestId: string) {
  return request<RefundDetailsView>(`/return-requests/${requestId}/refund-details`, { cache: 'no-store' })
}

/** P1 — the logo cap, same as the backend's (PortalLogoService.MAX_BYTES). */
export const PORTAL_LOGO_MAX_BYTES = 2 * 1024 * 1024

/**
 * P1 — PUT /tenant/portal-settings/logo (multipart "file"). XHR, not fetch, for upload progress.
 * Resolves with the settings (as GET); rejects with PortalSettingsError (field "logo" + code, or
 * FILE_TOO_LARGE on a 413), or an AbortError when cancelled.
 */
export function uploadPortalLogo(file: File, onProgress?: (loaded: number, total: number) => void) {
  const xhr = new XMLHttpRequest()
  const promise = new Promise<PortalSettings>((resolve, reject) => {
    xhr.open('PUT', `${BASE}/tenant/portal-settings/logo`)
    xhr.withCredentials = true
    const token = getAccessToken()
    if (token) xhr.setRequestHeader('Authorization', `Bearer ${token}`)
    xhr.upload.onprogress = e => { if (e.lengthComputable) onProgress?.(e.loaded, e.total) }
    xhr.onload = () => {
      let body: { field?: string | null; error?: string } | null = null
      try { body = JSON.parse(xhr.responseText) } catch { body = null }
      if (xhr.status >= 200 && xhr.status < 300 && body) resolve(body as unknown as PortalSettings)
      else reject(new PortalSettingsError(xhr.status, body?.field ?? (xhr.status === 413 ? 'logo' : null), body?.error ?? null))
    }
    xhr.onerror = () => reject(new PortalSettingsError(0, 'logo', 'NETWORK'))
    xhr.onabort = () => reject(new DOMException('Upload cancelled', 'AbortError'))
    const form = new FormData()
    form.append('file', file, file.name)
    xhr.send(form)
  })
  return { promise, abort: () => xhr.abort() }
}

/** P1 — DELETE /tenant/portal-settings/logo; the settings back (logo: null). */
export function removePortalLogo() {
  return request<PortalSettings>('/tenant/portal-settings/logo', { method: 'DELETE' })
}

/**
 * P1 — the uploaded logo for the settings thumbnail and preview, as a data: URL; null when there
 * is none. Authenticated (Bearer, the shared refresh on a 401), and a data: URL because the app's
 * CSP allows img-src data: but not blob: (an object URL was refused on app.tracedtech.com).
 */
export async function fetchPortalLogo(retry = false): Promise<string | null> {
  const token = getAccessToken()
  const res = await fetch(`${BASE}/tenant/portal-settings/logo`, {
    credentials: 'include',
    headers: token ? { Authorization: `Bearer ${token}` } : {},
  })
  if (res.status === 401) {
    await refreshOrLogout(retry)
    return fetchPortalLogo(true)
  }
  if (!res.ok) return null
  return blobToDataUrl(await res.blob())
}

/**
 * P3 — one customer photo of a request, as a data: URL (owner / manager). Authenticated with the
 * shared refresh on a 401; data: because the app's CSP allows img-src data: but not blob:.
 * Null when it's gone (410) or not found.
 */
export async function fetchRequestPhoto(requestId: string, photoId: string, retry = false): Promise<string | null> {
  const token = getAccessToken()
  const res = await fetch(`${BASE}/return-requests/${requestId}/photos/${photoId}`, {
    credentials: 'include',
    cache: 'no-store',
    headers: token ? { Authorization: `Bearer ${token}` } : {},
  })
  if (res.status === 401) {
    await refreshOrLogout(retry)
    return fetchRequestPhoto(requestId, photoId, true)
  }
  if (!res.ok) return null
  return blobToDataUrl(await res.blob())
}

function blobToDataUrl(blob: Blob): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(String(reader.result))
    reader.onerror = () => reject(reader.error ?? new Error('Could not read the logo'))
    reader.readAsDataURL(blob)
  })
}

export interface PortalVariantRow {
  id: string
  productTitle: string
  variantTitle: string | null
  sku: string | null
  nonReturnable: boolean
}

/** nonReturnableOnly (redesign Pass B): only the products marked "can't be returned" — Settings' excluded list. */
export function getPortalVariants(search: string, page = 0, size = 25, nonReturnableOnly = false) {
  const params = new URLSearchParams({ page: String(page), size: String(size) })
  if (search.trim()) params.set('search', search.trim())
  if (nonReturnableOnly) params.set('nonReturnable', 'true')
  return request<{ items: PortalVariantRow[]; total: number }>(`/variants?${params.toString()}`)
}

export function setVariantNonReturnable(id: string, value: boolean) {
  return request<void>(`/variants/${id}/non-returnable`, { method: 'PUT', body: JSON.stringify({ value }) })
}

// ── Settings → Privacy: Shopify customer data requests (GDPR build A) ────────
// Owner only (server @PreAuthorize). The list carries no customer data beyond Shopify's
// customer id and the order count; the export is a JSON file built at download time.

export interface CustomerDataRequest {
  id: string
  shopifyCustomerId: string | null
  ordersRequested: number
  status: 'ready' | 'downloaded'
  createdAt: string
  expiresAt: string
  available: boolean
  downloadedAt: string | null
  notifiedAt: string | null
  redacted: boolean
}

export function listCustomerDataRequests() {
  return request<CustomerDataRequest[]>('/privacy/data-requests')
}

/** Downloads the export as a file. Throws Error('410') once the request has expired. */
export async function downloadCustomerDataRequest(id: string): Promise<void> {
  const path = `${BASE}/privacy/data-requests/${id}/export`
  const go = (token: string | null) => fetch(path, {
    credentials: 'include',
    headers: token ? { Authorization: `Bearer ${token}` } : {},
  })
  let res = await go(getAccessToken())
  if (res.status === 401) res = await go(await refreshAccessToken())
  if (!res.ok) throw new Error(String(res.status))
  const disposition = res.headers.get('content-disposition') ?? ''
  const name = /filename="?([^";]+)"?/.exec(disposition)?.[1] ?? `customer-data-request-${id}.json`
  const url = URL.createObjectURL(await res.blob())
  const a = document.createElement('a')
  a.href = url
  a.download = name
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
}

// ── Non-Bosta couriers G2 — Settings → Couriers ──────────────────────────────────────────────

export interface CourierSettings {
  enabled: boolean
  defaultCarrier: string | null
  suggestions: string[]
  bostaConnected: boolean
}

export interface CatchUpPreview { days: number; wouldCreate: number; keyInUse: number; byCarrier: Record<string, number> }

export type TestWaybillVerdict =
  'OPENS_ORDER' | 'AMBIGUOUS' | 'FULFILLMENT_ONLY' | 'NO_FULFILLMENT' | 'WRONG_BARCODE' | 'KEYBOARD_LAYOUT'

export interface TestWaybillResult {
  raw: string
  bostaKey: string | null
  genericKey: string | null
  format: string
  fulfillments: { orderNumber: string; carrier: string | null; trackingNumber: string; status: string | null }[]
  shipments: { orderNumber: string; provider: string; carrier: string | null; trackingNumber: string; state: string }[]
  verdict: TestWaybillVerdict
  verdictEn: string
  verdictAr: string
  waybillModeCode: string
  waybillModeEn: string | null
  waybillModeAr: string | null
  cameraHintEn: string
  cameraHintAr: string
}

export function getCourierSettings() {
  return request<CourierSettings>('/settings/couriers')
}

/** catchUpDays: only with a switch-on — omitted / null = start from now; 1–7 = also the last N days. */
export function updateCourierSettings(body: { enabled: boolean; defaultCarrier: string | null; catchUpDays?: number | null }) {
  return request<CourierSettings>('/settings/couriers', { method: 'PUT', body: JSON.stringify(body) })
}

export function getCatchUpPreview(days: number) {
  return request<CatchUpPreview>(`/settings/couriers/catch-up/preview?days=${days}`)
}

export function testWaybill(code: string) {
  return request<TestWaybillResult>('/settings/couriers/test-waybill', { method: 'POST', body: JSON.stringify({ code }) })
}

// ── Non-Bosta couriers G3 — "With <carrier>" filter + Mark delivered (owner / manager) ────────────

export interface GenericCarrierCount { carrier: string; withCourier: number }

export function listGenericCarriers() {
  return request<GenericCarrierCount[]>('/generic-shipments/carriers')
}

export type MarkDeliveredOutcome = 'DELIVERED' | 'ALREADY_DELIVERED' | 'NOT_WITH_COURIER' | 'NO_GENERIC_SHIPMENT'
export interface MarkDeliveredResult { orderId: string; orderNumber: string | null; outcome: MarkDeliveredOutcome }

export function markGenericDelivered(orderIds: string[]) {
  return request<MarkDeliveredResult[]>('/generic-shipments/mark-delivered', {
    method: 'POST', body: JSON.stringify({ orderIds }),
  })
}

// ── Flexible labeling: Tag stock (slice 3) ───────────────────────────────────

export interface TagVariantStock {
  variantId: string; productTitle: string; variantTitle: string; sku: string | null; imageUrl: string | null
  untagged: number; labeled: number; unusedLabels: number
  /** Tag labels printed in the caller's open session and not used yet — reprinted before new ones. */
  unusedThisSession?: number
  /** Unused tag / replacement labels of the product (no order refs) — a print reprints these before issuing new ones. */
  reusableLabels?: number
}
/** One product of a multi-product Tag stock print: reprinted codes first, then new ones. */
export interface TagPrintGroup {
  variantId: string; productTitle: string; variantTitle: string; sku: string | null; codeIds: string[]; reprints: number
}
export interface TagPrintMany { labels: number; reprints: number; issued: number; groups: TagPrintGroup[] }
export function printTagMany(sessionId: string, lines: { variantId: string; count: number }[], idempotencyKey: string) {
  return requestReadable<TagPrintMany>(`/tag-stock/sessions/${sessionId}/print-many`, {
    method: 'POST', body: JSON.stringify({ lines, idempotencyKey }),
  })
}
/** ONE PDF for a multi-product print, a product header before each product's labels. */
export async function openTagGroupsPdf(sessionId: string, groups: TagPrintGroup[]) {
  await openPdfResponse(await authFetch(`/tag-stock/sessions/${sessionId}/pdf`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ groups }),
  }))
}
/** Labels left unused by ENDED Tag stock sessions, per product: reprint or void them. */
export interface TagLeftover {
  variantId: string; productTitle: string; variantTitle: string; sku: string | null; imageUrl: string | null
  count: number; codeIds: string[]
}
export interface TagStockOverview { labeled: number; untagged: number; variants: TagVariantStock[]; leftovers?: TagLeftover[] }
export interface TagSessionVariant {
  variantId: string; productTitle: string; variantTitle: string; sku: string | null; imageUrl: string | null
  printed: number; tagged: number; unused: number; untaggedLeft: number; labeled: number
}
export interface TagSession { id: string; startedAt: string; endedAt: string | null; tagged: number; variants: TagSessionVariant[] }
export interface LabelCodeBatch { id: string; kind: string; count: number; created: boolean; codes: { id: string; code: string; variantId: string }[] }
/** outcome: TAGGED | ALREADY_TAGGED | REJECTED:<code> */
export interface TagScanOutcome {
  outcome: string; code: string; messageEn: string | null; messageAr: string | null
  variant: TagVariantStock | null; taggedThisSession: number; viaPhone: boolean
}

/** Like request(), but a refusal throws ServerMessageError with the server's {message_en, message_ar}. */
async function requestReadable<T>(path: string, opts: RequestInit = {}): Promise<T> {
  const res = await authFetch(path, { ...opts, headers: { 'Content-Type': 'application/json', ...(opts.headers as Record<string, string>) } })
  if (!res.ok) {
    const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    throw new ServerMessageError(res.status, b?.code, b?.message_en ?? `${res.status}: ${res.statusText}`, b?.message_ar)
  }
  return await res.json() as T
}

export function getTagStock(q?: string) {
  return requestReadable<TagStockOverview>(`/tag-stock${q ? `?q=${encodeURIComponent(q)}` : ''}`)
}
export function startTagSession() {
  return requestReadable<TagSession>('/tag-stock/sessions', { method: 'POST' })
}
export function getTagSession(id: string) {
  return requestReadable<TagSession>(`/tag-stock/sessions/${id}`)
}
export function printTagLabels(sessionId: string, variantId: string, count: number, idempotencyKey: string) {
  return requestReadable<LabelCodeBatch>(`/tag-stock/sessions/${sessionId}/print`, {
    method: 'POST', body: JSON.stringify({ variantId, count, idempotencyKey }),
  })
}
export function printTagReplacement(sessionId: string, variantId: string, idempotencyKey: string) {
  return requestReadable<LabelCodeBatch>(`/tag-stock/sessions/${sessionId}/replacement`, {
    method: 'POST', body: JSON.stringify({ variantId, idempotencyKey }),
  })
}
export function scanTagLabel(sessionId: string, code: string, relayEventId?: string) {
  return requestReadable<TagScanOutcome>(`/tag-stock/sessions/${sessionId}/scan`, {
    method: 'POST', body: withRelay({ code }, relayEventId),
  })
}
export function endTagSession(id: string) {
  return requestReadable<TagSession>(`/tag-stock/sessions/${id}/end`, { method: 'POST' })
}
export function voidUnusedTagLabels(id: string, variantId?: string) {
  return requestReadable<{ voided: number }>(`/tag-stock/sessions/${id}/void-unused`, {
    method: 'POST', body: JSON.stringify(variantId ? { variantId } : {}),
  })
}
async function openPdfResponse(res: Response) {
  if (!res.ok) {
    const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    throw new ServerMessageError(res.status, b?.code, b?.message_en ?? `${res.status}: ${res.statusText}`, b?.message_ar)
  }
  window.open(URL.createObjectURL(await res.blob()), '_blank')
}
/** This session's unused tag labels for a product, reprinted (the same codes — nothing new issued). */
export async function openTagReprintPdf(sessionId: string, variantId: string) {
  await openPdfResponse(await authFetch(`/tag-stock/sessions/${sessionId}/reprint`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ variantId }),
  }))
}
/** A product's labels left over from ended sessions, reprinted. */
export async function openTagLeftoverPdf(variantId: string) {
  await openPdfResponse(await authFetch(`/tag-stock/leftovers/${variantId}/pdf`, { method: 'POST' }))
}
/** The existing all-or-nothing void of issued codes. */
export function voidLabelCodes(codeIds: string[], reason: string) {
  return requestReadable<{ voided: number }>('/label-codes/void', {
    method: 'POST', body: JSON.stringify({ codeIds, reason }),
  })
}
/** The batch's still-issued codes as named piece labels — opened in a new tab to print. */
export async function openLabelBatchPdf(batchId: string) {
  const res = await authFetch(`/label-codes/batches/${batchId}/pdf`)
  if (!res.ok) {
    const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    throw new ServerMessageError(res.status, b?.code, b?.message_en ?? `${res.status}: ${res.statusText}`, b?.message_ar)
  }
  window.open(URL.createObjectURL(await res.blob()), '_blank')
}

// ── Flexible labeling: packing labels (slice 4) ──────────────────────────────

/** A pack-screen line's label status (FulfillService.getOrder via PackLabels — switched-on tenants only). */
export interface PackLabelLine {
  id: string
  quantity: number
  allocated: number
  /** Issued, unused pack / replacement labels printed for this line. */
  labelsUnused?: number
  /** Untagged pieces of the line's product left at the main warehouse. */
  untaggedStock?: number
}
/** "Labels for this order: used of printed used". */
export interface PackOrderLabels { printed: number; used: number }

export type PackLabelScope = 'new' | 'all' | 'last'
export type PackLabelRequest = { scope: PackLabelScope; sort: PrintSort } | { orderId: string }
export interface PackLabelPart { part: number; of: number; labels: number; orderIds: string[] }
export interface PackLabelSummary {
  labels: number; orders: number; reused: number; unitsWithoutLabel: number; ordersConsidered: number
  parts: PackLabelPart[]
  /** A waybill scope (new / last) found no order needing a label while the Pick & Pack queue has some. */
  queueNeedsLabels?: boolean
}

export function previewPackLabels(req: PackLabelRequest) {
  return requestReadable<PackLabelSummary>('/pack-labels/preview', { method: 'POST', body: JSON.stringify(req) })
}

/** Flexible labeling slice 8 — Settings › Labels (owner + manager; 404 with the switch off). */
export type ReceivingDefaultMode = 'print_stick' | 'count_only'
export function getLabelSettings() {
  return requestReadable<{ receivingDefaultMode: ReceivingDefaultMode }>('/label-settings')
}
export function updateLabelSettings(body: { receivingDefaultMode: ReceivingDefaultMode }) {
  return requestReadable<{ receivingDefaultMode: ReceivingDefaultMode }>('/label-settings', { method: 'PUT', body: JSON.stringify(body) })
}

/** "Print for packing": waybill + label counts for one scope + sort (switch on). lastBatchId: the newest waybill print. */
export interface PackPrintPlan { waybills: number; lastBatchId: string | null; labels: PackLabelSummary }
export function getPackPrintPlan(req: { scope: PackLabelScope; sort: PrintSort }) {
  return requestReadable<PackPrintPlan>('/pack-labels/plan', { method: 'POST', body: JSON.stringify(req) })
}

/** Issues what's missing (a line's unused labels are reprinted, never issued twice); answers the parts to open. */
export function printPackLabels(req: PackLabelRequest) {
  return requestReadable<PackLabelSummary>('/pack-labels/print', { method: 'POST', body: JSON.stringify(req) })
}

async function openPdfFrom(path: string, body: unknown) {
  const res = await authFetch(path, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
  })
  if (!res.ok) {
    const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    throw new ServerMessageError(res.status, b?.code, b?.message_en ?? `${res.status}: ${res.statusText}`, b?.message_ar)
  }
  window.open(URL.createObjectURL(await res.blob()), '_blank')
}

/** One part's label PDF, in sequence (each order's labels, then a separator). */
export function openPackLabelsPdf(orderIds: string[]) {
  return openPdfFrom('/pack-labels/pdf', { orderIds })
}

/** "Print 1 replacement label" for one order line — opens the 1-label PDF. */
export function printPackReplacement(orderId: string, orderItemId: string, idempotencyKey: string) {
  return openPdfFrom('/pack-labels/replacement', { orderId, orderItemId, idempotencyKey })
}

// ── Onboarding gate — main warehouse address (V186, owner only) ──────────────────────

export interface SetupArea { nameEn: string; nameAr: string | null }
export interface SetupGovernorate { code: string; nameEn: string; nameAr: string; areas: SetupArea[] }
export interface WarehouseAddressInput {
  provinceCode: string
  city: string
  street: string
  building?: string | null
  floor?: string | null
}
export interface SetupAddressView {
  address: (WarehouseAddressInput & { building: string | null; floor: string | null }) | null
  provinces: SetupGovernorate[]
}

export function getSetupAddress() {
  return requestReadable<SetupAddressView>('/setup/address')
}

/** O2b: one of the store's own Shopify locations (address fields only), to pre-fill the warehouse address. */
export interface ShopifyLocationOption {
  id: string
  name: string | null
  fulfillsOnlineOrders: boolean
  address1: string | null
  address2: string | null
  city: string | null
  province: string | null
  provinceCode: string | null
  countryCode: string | null
  zip: string | null
  phone: string | null
}

/** O2b (owner): read only — empty when the address is already complete, there's no store, or the read failed. */
export function getSetupShopifyLocations() {
  return requestReadable<{ locations: ShopifyLocationOption[] }>('/setup/address/shopify-locations')
}

/** Saves the main warehouse address; answers the tenant's setupStep after the save (null = gate done). */
/** Wizard entry — "What will you use Traced for?", once (409 SETUP_PURPOSE_ALREADY_SET / SETUP_FINISHED after). */
export function saveSetupPurpose(purpose: 'orders' | 'bazar' | 'both') {
  return requestReadable<{ purpose: string; setupStep: SetupStep }>('/setup/purpose', {
    method: 'PUT', body: JSON.stringify({ purpose }),
  })
}

export function saveSetupAddress(address: WarehouseAddressInput) {
  return requestReadable<{ setupStep: SetupStep }>('/setup/address', {
    method: 'PUT', body: JSON.stringify(address),
  })
}

// ── Flexible labeling: factory runs (slice 6a) ───────────────────────────────

/** stillComing (slice 6c): an open run with a line closed as Still coming. */
export interface LabelRunSummary {
  id: string; factoryName: string; reference: string | null; status: 'open' | 'closed'; createdAt: string
  lines: number; expected: number; printed: number; received: number; stillComing?: boolean
}
export type LabelRunCloseReason = 'short_shipped' | 'lost' | 'still_coming'
/** gap = max(0, expected − received); closeReason set by closing the run (slice 6c). */
export interface LabelRunLine {
  id: string; lineNo: number; variantId: string; productTitle: string; variantTitle: string; sku: string | null
  imageUrl: string | null; expected: number; printed: number; received: number; unused: number; voided: number; overage: number
  gap?: number; closeReason?: LabelRunCloseReason | null
}
export interface LabelRunPart {
  part: number; labels: number
  groups: { productTitle: string; variantTitle: string; sku: string | null; labels: number }[]
}
export interface LabelRunDetail {
  id: string; factoryName: string; reference: string | null; status: 'open' | 'closed'; createdAt: string
  createdBy: string | null; expected: number; printed: number; received: number; toPrint: number
  lines: LabelRunLine[]; parts: LabelRunPart[]
  stillComing?: boolean; closedAt?: string | null; closedBy?: string | null
}
export function getLabelRuns() {
  return requestReadable<LabelRunSummary[]>('/label-runs')
}
export function getLabelRun(id: string) {
  return requestReadable<LabelRunDetail>(`/label-runs/${id}`)
}
export function createLabelRun(body: { factoryName: string; reference?: string; lines: { variantId: string; expectedQty: number }[] }) {
  return requestReadable<LabelRunDetail>('/label-runs', { method: 'POST', body: JSON.stringify(body) })
}
/** Issues the codes each line still lacks — a second call issues none. */
export function printLabelRun(id: string) {
  return requestReadable<{ issued: number; run: LabelRunDetail }>(`/label-runs/${id}/print`, { method: 'POST' })
}
/** One part (≤ 2,000) of the run's unused labels, opened in a new tab — also the reprint (the same codes). */
export async function openLabelRunPdf(id: string, part: number) {
  await openPdfResponse(await authFetch(`/label-runs/${id}/pdf?part=${part}`))
}
/**
 * Slice 6c: every line with a gap needs a reason. Short-shipped / Lost void that line's unused labels; Still coming
 * keeps them and the run open. → { voided, closed, run }
 */
export function closeLabelRun(id: string, lines: { lineId: string; reason: LabelRunCloseReason }[]) {
  return requestReadable<{ voided: number; closed: boolean; run: LabelRunDetail }>(`/label-runs/${id}/close`, {
    method: 'POST', body: JSON.stringify({ lines }),
  })
}
/** The shortfall report: the PDF opens in a new tab; the CSV downloads. */
export async function openLabelRunReport(id: string, format: 'csv' | 'pdf', lang: string) {
  const res = await authFetch(`/label-runs/${id}/report/${format}?lang=${lang.startsWith('ar') ? 'ar' : 'en'}`)
  if (format === 'pdf') { await openPdfResponse(res); return }
  if (!res.ok) {
    const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    throw new ServerMessageError(res.status, b?.code, b?.message_en ?? `${res.status}: ${res.statusText}`, b?.message_ar)
  }
  const a = document.createElement('a')
  a.href = URL.createObjectURL(await res.blob())
  a.download = `factory-run-report-${id}.csv`
  a.click()
}

// ── Flexible labeling: factory receiving (slice 6b) ──────────────────────────

export interface FactoryLineProgress {
  lineId: string; lineNo: number; variantId: string; productTitle: string; variantTitle: string; sku: string | null
  imageUrl: string | null; expected: number; received: number; staged: number
}
export interface FactoryProgress {
  runId: string; factoryName: string; reference: string | null; runStatus: 'open' | 'closed'; staged: number
  lines: FactoryLineProgress[]
}
/** outcome: STAGED | REJECTED:<code> (UNKNOWN_CODE, PIECE_ALREADY_IN_STOCK, NOT_FACTORY_LABEL, CODE_VOIDED, …). */
export interface FactoryScanOutcome {
  outcome: string; code: string; messageEn: string | null; messageAr: string | null
  line: FactoryLineProgress | null; overage: boolean; progress: FactoryProgress; viaPhone: boolean
}
/** A receiving session as GET /receiving/sessions/{id} answers it (the fields the factory scan loop reads). */
export interface ReceivingSessionView {
  id: string; status: string; mode?: 'print_stick' | 'count_only' | 'factory'; reference: string | null
  factory?: FactoryProgress
}
export function getReceivingSession(id: string) {
  return requestReadable<ReceivingSessionView>(`/receiving/sessions/${id}`)
}
export function scanFactoryPiece(sessionId: string, code: string, relayEventId?: string) {
  return requestReadable<FactoryScanOutcome>(`/receiving/sessions/${sessionId}/factory/scan`, {
    method: 'POST', body: withRelay({ code }, relayEventId),
  })
}
export function undoFactoryScan(sessionId: string) {
  return requestReadable<{ code: string; progress: FactoryProgress }>(`/receiving/sessions/${sessionId}/factory/undo`, { method: 'POST' })
}
/** "Piece without a label": one factory code for the product's line of this run (overage when the line is full). */
export function printFactoryExtraLabel(sessionId: string, variantId: string, idempotencyKey: string) {
  return requestReadable<{ codeId: string; code: string; overage: boolean; productTitle: string; variantTitle: string }>(
    `/receiving/sessions/${sessionId}/factory/labels`, { method: 'POST', body: JSON.stringify({ variantId, idempotencyKey }) })
}
export async function openFactoryExtraLabelPdf(sessionId: string, codeId: string) {
  await openPdfResponse(await authFetch(`/receiving/sessions/${sessionId}/factory/labels/${codeId}/pdf`))
}

// ── Warehouse places S1 — Settings › Places (owner + manager; 404 unless the tenant has places) ─────────────────

export type PlaceKind = 'zone' | 'rack' | 'shelf' | 'box'
/** One place, in tree order. label = its name inside its parent (R01, S2, BOX-07); path = its parents' labels. */
export interface PlaceNode {
  id: string; kind: PlaceKind; code: string; label: string; name: string | null; purpose: 'damaged' | null
  parentId: string | null; scanCode: string; path: string[]; depth: number
  pieces: number; totalPieces: number; archived: boolean; createdAt: string
}
export interface PlaceTree { locationId: string; locationName: string; nextZoneCode: string; nodes: PlaceNode[]; noPlaceYet: number }
export interface PlaceContent { variantId: string; productTitle: string; variantTitle: string | null; sku: string | null; count: number }
export interface PlaceHistoryEntry {
  eventType: 'created' | 'renamed' | 'moved' | 'archived' | 'purpose_changed'; actorName: string | null; occurredAt: string
  fromCode: string | null; toCode: string | null; fromParent: string | null; toParent: string | null; purpose: string | null
}
export interface PlaceDetail { node: PlaceNode; locationName: string; contents: PlaceContent[]; boxes: PlaceNode[]; history: PlaceHistoryEntry[] }
/** zoneId unset → a new zone Zn; set → racks added to that zone (numbered from its next free R). */
export interface PlaceBulkRequest { locationId?: string; zoneId?: string; racks: number; shelvesPerRack: number; floorBoxes: number; zoneName?: string }
export interface PlaceBulkPlan {
  locationId: string; zoneCode: string; newZone: boolean; racks: number; shelves: number; boxes: number; total: number
  firstRack: string | null; lastRack: string | null; firstShelf: string | null; lastShelf: string | null
  firstBox: string | null; lastBox: string | null; conflicts: string[]
}

/** Places rollout — Settings › Places "Use places in this store" (owner / manager; audit-logged server-side). */
export interface PlacesSettings { enabled: boolean; setUp: boolean }
export function setPlacesEnabled(enabled: boolean) {
  return requestReadable<PlacesSettings>('/places/settings', { method: 'PUT', body: JSON.stringify({ enabled }) })
}

export function getPlaces(locationId?: string) {
  return requestReadable<PlaceTree>(`/places${locationId ? `?locationId=${encodeURIComponent(locationId)}` : ''}`)
}
export function getPlace(id: string) {
  return requestReadable<PlaceDetail>(`/places/${id}`)
}
export function createPlace(body: { locationId?: string; kind: PlaceKind; parentId?: string; code?: string; name?: string }) {
  return requestReadable<PlaceNode>('/places', { method: 'POST', body: JSON.stringify(body) })
}
export function previewPlacesBulk(body: PlaceBulkRequest) {
  return requestReadable<PlaceBulkPlan>('/places/bulk/preview', { method: 'POST', body: JSON.stringify(body) })
}
export function createPlacesBulk(body: PlaceBulkRequest) {
  return requestReadable<{ zoneId: string; plan: PlaceBulkPlan; createdIds: string[] }>('/places/bulk', {
    method: 'POST', body: JSON.stringify(body),
  })
}
/** name '' clears it; leave a field out to keep it. */
export function renamePlace(id: string, body: { code?: string; name?: string }) {
  return requestReadable<PlaceNode>(`/places/${id}`, { method: 'PUT', body: JSON.stringify(body) })
}
export function movePlace(id: string, parentId: string) {
  return requestReadable<PlaceNode>(`/places/${id}/parent`, { method: 'PUT', body: JSON.stringify({ parentId }) })
}
export function setPlacePurpose(id: string, purpose: 'damaged' | null) {
  return requestReadable<PlaceNode>(`/places/${id}/purpose`, { method: 'PUT', body: JSON.stringify({ purpose }) })
}
export function archivePlace(id: string) {
  return requestReadable<PlaceNode>(`/places/${id}/archive`, { method: 'POST' })
}
/** Place sticker sizes: SMALL = 50×25 mm (label printer); A6 one per page ('single') or four per A4 ('sheet'); A4. */
export type PlaceStickerSize = 'SMALL' | 'A6' | 'A4'
export interface PlaceStickerChoice { size: PlaceStickerSize; a6Mode: 'single' | 'sheet' | null }
/** What a print of these places would hold (live places of each kind in / under them) and each kind's size to offer. */
export interface PlaceStickerPlan {
  counts: Record<PlaceKind, number>
  choices: Record<PlaceKind, PlaceStickerChoice>
  /** The ticks remembered for bulk prints — only the kinds someone changed. */
  bulkTicks?: Partial<Record<PlaceKind, boolean>>
}
export function getPlaceStickerPlan(placeIds: string[]) {
  return requestReadable<PlaceStickerPlan>('/places/stickers/plan', { method: 'POST', body: JSON.stringify({ placeIds }) })
}
/**
 * Stickers for these places — opens the PDF. Without `kinds`: the 50×25 mm shelves and boxes in / under them. With
 * `kinds`: each listed kind in its size (a kind left out isn't printed), remembered for next time; `lang` 'ar' → the
 * kind / path / Damaged text in Arabic; `bulkTicks` (a bulk print) — the kinds whose tick was changed, remembered.
 */
export async function openPlaceStickers(placeIds: string[], kinds?: Partial<Record<PlaceKind, PlaceStickerChoice>>, lang?: string,
  bulkTicks?: Partial<Record<PlaceKind, boolean>>) {
  const ticks = bulkTicks && Object.keys(bulkTicks).length > 0 ? { bulkTicks } : {}
  await openPdfResponse(await authFetch('/places/stickers', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(kinds ? { placeIds, kinds, lang, ...ticks } : { placeIds }),
  }))
}

// ── Warehouse places S2 — Put away (every role; 404 unless the tenant has places) ──────────────────────────────────

/** A shelf / box (or the zone / rack a refused sticker named): trail = labels from the zone down to it (Z1, R01, S2);
 *  a box's parentCode is its shelf's or zone's full code (BOX-12 on Z1-R01-S2). */
export interface PlaceRef {
  id: string; kind: PlaceKind; code: string; trail: string[]; parentCode: string | null; parentKind: PlaceKind | null
}
export type PutAwaySource = 'receiving' | 'returns' | 'transfers' | 'stock_take' | 'other'
export interface PutAwaySummary { waiting: number; locations: { id: string; name: string; main: boolean; waiting: number }[] }
export interface PutAwayRow {
  pieceId: string; code: string; variantId: string; productTitle: string; variantTitle: string | null; sku: string | null
  status: string; source: PutAwaySource; sourceRef: string | null; waitingSince: string
  suggestion: { place: PlaceRef; reason: 'last_place' | 'most_of_variant' } | null
}
export interface PutAwayWaiting {
  locationId: string; locationName: string; hasPlaces: boolean; total: number; counts: Record<PutAwaySource, number>
  source: PutAwaySource | 'all'; rows: PutAwayRow[]; truncated: boolean
  /** The caller's own open session at this location — Start resumes it. */
  mine: { id: string; placed: number; createdAt: string; lastActivityAt: string } | null
}
/** An open session (owner / manager list). */
export interface PutAwayOpenSession {
  id: string; locationId: string; locationName: string; openedBy: string; openedByName: string | null
  createdAt: string; lastActivityAt: string; placed: number
}
export interface PutAwaySession {
  id: string; locationId: string; locationName: string; status: 'open' | 'closed'
  current: { place: PlaceRef; putHereNow: number; onThisPlace: number } | null
  placed: number; placesUsed: number; stillWaiting: number; createdAt: string; closedAt: string | null
  closeReason: 'finished' | 'closed_by_manager' | 'idle' | null
}
export type PutAwayOutcome =
  | 'PLACE_SET' | 'PLACED' | 'MOVED' | 'ALREADY_HERE'
  | 'SCAN_PLACE_FIRST' | 'SCAN_SHELF_OR_BOX' | 'UNKNOWN_STICKER' | 'PLACE_OTHER_LOCATION' | 'PLACE_ARCHIVED'
  | 'NOT_AT_THIS_LOCATION' | 'CANNOT_PLACE' | 'UNTAGGED'
export interface PutAwayScanResult {
  outcome: PutAwayOutcome; code: string
  piece: { id: string; code: string | null; productTitle: string; variantTitle: string | null } | null
  place: PlaceRef | null; fromPlace: PlaceRef | null; locationName: string | null; status: string | null
  session: PutAwaySession; viaPhone: boolean
}
export interface PutAwayCloseSummary { session: PutAwaySession; places: { place: PlaceRef; pieces: number }[] }
export interface PieceMoveResult { kind: 'PUT_AWAY' | 'MOVED' | 'CLEARED' | 'ALREADY_HERE'; from: PlaceRef | null; to: PlaceRef | null }

export function getPutAwaySummary() {
  return requestReadable<PutAwaySummary>('/put-away/summary')
}
export function getPutAwayWaiting(locationId?: string, source?: PutAwaySource | 'all') {
  const q = new URLSearchParams()
  if (locationId) q.set('locationId', locationId)
  if (source && source !== 'all') q.set('source', source)
  const s = q.toString()
  return requestReadable<PutAwayWaiting>(`/put-away/waiting${s ? `?${s}` : ''}`)
}
export function getPutAwayPlaces(locationId?: string) {
  return requestReadable<PlaceRef[]>(`/put-away/places${locationId ? `?locationId=${encodeURIComponent(locationId)}` : ''}`)
}
export function startPutAway(locationId?: string) {
  return requestReadable<PutAwaySession>('/put-away/sessions', { method: 'POST', body: JSON.stringify({ locationId }) })
}
/** Every open session (owner / manager). */
export function getOpenPutAwaySessions() {
  return requestReadable<PutAwayOpenSession[]>('/put-away/sessions')
}
export function getPutAwaySession(id: string) {
  return requestReadable<PutAwaySession>(`/put-away/sessions/${id}`)
}
export function scanPutAway(sessionId: string, code: string, relayEventId?: string) {
  return requestReadable<PutAwayScanResult>(`/put-away/sessions/${sessionId}/scan`, {
    method: 'POST', body: withRelay({ code }, relayEventId),
  })
}
export function closePutAway(sessionId: string) {
  return requestReadable<PutAwayCloseSummary>(`/put-away/sessions/${sessionId}/close`, { method: 'POST' })
}
/** Lookup's Move: a scanned sticker or a picked place; neither → No place. */
export function movePiecePlace(pieceId: string, body: { placeId?: string; scan?: string }) {
  return requestReadable<PieceMoveResult>(`/put-away/pieces/${encodeURIComponent(pieceId)}/place`, {
    method: 'PUT', body: JSON.stringify(body),
  })
}

// ── Warehouse places S4 — put-away lists (404 without places; a transfer's list is owner / manager) ───────────────

/** The flow a put-away list is for: a receipt, a Tag stock session, a return session (restocked), a transfer. */
export type PutAwayListSource = 'receiving' | 'tag_session' | 'return_session' | 'transfer'
/** A place on a put-away list: PlaceRef + its zone and walking-order key (plain string compare, like S3). */
export interface PutAwayListPlace extends PlaceRef { zoneCode: string; sortKey: string }
/** done: on a place now (place = where it is, reason 'placed'); else place = the suggestion (or null). */
export interface PutAwayListPiece {
  pieceId: string; code: string; variantId: string; productTitle: string; variantTitle: string | null; sku: string | null
  status: string; done: boolean; place: PutAwayListPlace | null
  placeReason: 'placed' | 'last_place' | 'most_of_variant' | null
}
export interface PutAwayList {
  source: PutAwayListSource; sourceId: string; sourceRef: string | null
  locationId: string; locationName: string; hasPlaces: boolean
  total: number; placed: number; pieces: PutAwayListPiece[]
  /** The caller's open session on this list (Start resumes it); through a session: that session. */
  session: { id: string; status: 'open' | 'closed'; placedInSession: number; extra: number; lastActivityAt: string } | null
}

export function getPutAwayList(source: PutAwayListSource, sourceId: string) {
  return requestReadable<PutAwayList>(`/put-away/lists/${source}/${encodeURIComponent(sourceId)}`)
}
/** Start a put-away session on the list, or resume the caller's open one. */
export function startPutAwayList(source: PutAwayListSource, sourceId: string) {
  return requestReadable<PutAwaySession>(`/put-away/lists/${source}/${encodeURIComponent(sourceId)}/sessions`, { method: 'POST' })
}
/** The list behind a put-away session (scoped false for a manual session). */
export function getPutAwaySessionList(sessionId: string) {
  return requestReadable<{ scoped: boolean; list: PutAwayList | null }>(`/put-away/sessions/${sessionId}/list`)
}

// ── Warehouse places S3 — Pick & Pack places (display only; 404 without places) ──────────────────

/** One place holding available pieces of a variant at the main warehouse. sortKey = walking order (plain string compare). */
export interface PickPlace {
  binId: string; code: string; kind: PlaceKind; path: string[]; zoneCode: string | null
  parentCode: string | null; parentKind: PlaceKind | null; sortKey: string; count: number
}
/** places: largest first; noPlaceCount: available at the main warehouse with no place. */
export interface VariantPickPlaces { variantId: string; places: PickPlace[]; noPlaceCount: number }
export interface LinePickPlaces extends VariantPickPlaces { orderItemId: string; quantity: number }
export interface OrderPickPlaces { orderId: string; lines: LinePickPlaces[] }

export function getOrderPickPlaces(orderId: string) {
  return request<OrderPickPlaces>(`/fulfill/${orderId}/places`)
}
/** The gather list's batch — every variant in one request (one query server-side). */
export function getVariantPickPlaces(variantIds: string[]) {
  return request<{ variants: VariantPickPlaces[] }>('/fulfill/places/variants',
    { method: 'POST', body: JSON.stringify({ variantIds }) })
}
/** Several orders' lines (waybill mode's printed-but-not-packed list). Orders the server can't see are left out. */
export function getOrdersPickPlaces(orderIds: string[]) {
  return request<{ orders: OrderPickPlaces[] }>('/fulfill/places/orders',
    { method: 'POST', body: JSON.stringify({ orderIds }) })
}

// ── Warehouse places S5 — one-place counts, Where is it, Move a box (every role; 404 unless the tenant has places) ──

export type PlaceCountResult =
  | 'found_here' | 'move_here' | 'place_here' | 'other_location' | 'not_placeable' | 'untagged' | 'unknown'
export interface PlaceCountPiece {
  pieceId: string; code: string | null; variantId: string; productTitle: string; variantTitle: string | null; sku: string | null
}
export interface PlaceCountLine {
  piece: PlaceCountPiece | null; raw: string; result: PlaceCountResult; fromPlace: PlaceRef | null
  locationName: string | null; status: string | null; viaPhone: boolean; scannedAt: string
  /** Who scanned it (a place's count is shared). */
  scannedByName: string | null
}
export interface PlaceCountApplied {
  placed: number; moved: number; cleared: number; alreadyHere: number
  skipped: { pieceId: string; code: string | null; reason: 'departed' | 'moved_since' | 'placed_since' | 'cleared_since' | 'refused' }[]
  reason: 'cancelled' | 'idle' | null
}
export interface PlaceCount {
  id: string; status: 'open' | 'finished' | 'cancelled'; place: PlaceRef; locationId: string; locationName: string
  openedByName: string | null
  /** Everyone who scanned into the count, first scan first. */
  scannedBy: string[]
  /** Who finished / cancelled it (null while open, or cancelled by the idle job). */
  finishedByName: string | null
  createdAt: string; finishedAt: string | null
  expected: number; found: number; movedHere: number; notFound: number
  foundLines: PlaceCountLine[]; movedLines: PlaceCountLine[]; notFoundPieces: PlaceCountPiece[]; otherLines: PlaceCountLine[]
  applied: PlaceCountApplied | null
}
export type PlaceCountOutcome =
  | 'FOUND_HERE' | 'MOVE_HERE' | 'PLACE_HERE' | 'OTHER_LOCATION' | 'NOT_PLACEABLE' | 'UNTAGGED' | 'UNKNOWN'
  | 'DUPLICATE' | 'THIS_PLACE' | 'COUNT_SEPARATELY'
export interface PlaceCountScanResult {
  outcome: PlaceCountOutcome; code: string; piece: PlaceCountPiece | null; place: PlaceRef | null; fromPlace: PlaceRef | null
  locationName: string | null; status: string | null; viaPhone: boolean; count: PlaceCount
}

/** Start counting a place (by id, or by its sticker) — or join its open count. */
export function startPlaceCount(body: { binId?: string; scan?: string }) {
  return requestReadable<PlaceCount>('/place-counts', { method: 'POST', body: JSON.stringify(body) })
}
export function getPlaceCount(id: string) {
  return requestReadable<PlaceCount>(`/place-counts/${id}`)
}
export function scanPlaceCount(id: string, code: string, relayEventId?: string) {
  return requestReadable<PlaceCountScanResult>(`/place-counts/${id}/scan`, {
    method: 'POST', body: withRelay({ code }, relayEventId),
  })
}
export function finishPlaceCount(id: string) {
  return requestReadable<PlaceCount>(`/place-counts/${id}/finish`, { method: 'POST' })
}
export function cancelPlaceCount(id: string) {
  return requestReadable<PlaceCount>(`/place-counts/${id}/cancel`, { method: 'POST' })
}

export interface WhereStatusCounts { available: number; onHold: number; damaged: number; total: number }
export interface WherePlace {
  binId: string; code: string; kind: PlaceKind; path: string[]; zoneCode: string | null
  parentCode: string | null; parentKind: PlaceKind | null; sortKey: string; counts: WhereStatusCounts
}
export interface WhereLocation {
  locationId: string; locationName: string; main: boolean; total: number; places: WherePlace[]; noPlace: WhereStatusCounts
}
export interface WhereIsIt { variantId: string; productTitle: string; variantTitle: string | null; sku: string | null; locations: WhereLocation[] }

export function getWhereIsIt(variantId: string) {
  return requestReadable<WhereIsIt>(`/places/where/${encodeURIComponent(variantId)}`)
}

export interface BoxCheck { box: PlaceRef; locationId: string; locationName: string; pieces: number }
export interface BoxMoveResult { outcome: 'MOVED' | 'ALREADY_THERE'; box: PlaceRef; from: PlaceRef | null; to: PlaceRef }

export function checkMoveBox(box: string) {
  return requestReadable<BoxCheck>('/put-away/box-moves/box', { method: 'POST', body: JSON.stringify({ box }) })
}
export function moveBox(box: string, target: string) {
  return requestReadable<BoxMoveResult>('/put-away/box-moves', { method: 'POST', body: JSON.stringify({ box, target }) })
}

// ── Kashier billing S4 — owner only; every endpoint answers 404 unless billing is on for the tenant ──────────────

export interface BillingPlan {
  code: 'free' | 'plus' | 'pro' | 'max'
  interval: 'month' | 'year'
  amountMinor: number
  limits: { pieces: number | null; users: number | null; locations: number | null }
  features: { analytics: boolean; bazar_pos: boolean; returns_portal: boolean }
}

export type CheckoutStatus = 'none' | 'confirming' | 'active' | 'declined' | 'expired' | 'failed' | 'checking'

export interface BillingOverview {
  subscription: { state: 'free' | 'trialing' | 'active' | 'past_due'; planCode: string; interval?: string;
                  currentPeriodEnd?: string; trialEndsAt?: string
                  /** The subscription's own price (its plan version), active / past_due only. */
                  amountMinor?: number }
  plans: BillingPlan[]
  checkout?: { attemptId: string; status: CheckoutStatus; planCode: string; interval: string }
  /** S6a — present only while the subscription is past_due. */
  pastDue?: BillingPastDue
  /** S6b — usage against the effective plan (limit null = unlimited). */
  usage?: BillingUsage
  /** S8 — present only while the free trial runs. */
  trial?: { trialEndsAt: string; paidStartDate: string; lastDay: string; daysLeft: number }
  /** S8 — the store's Shopify shop already had a trial: no trial for this account. */
  noTrial?: 'shop_already_claimed'
  /** S8 — the trial's end passed (the store is on Free; the row moves within the hour). */
  trialEnded?: boolean
  /** S8 — a store from before the trial (no subscription yet): unlimited until this date, then Free. */
  beforePaidStart?: { paidStartDate: string }
  /** The saved card: always for active / past_due; with card update on, any state (absent when none). */
  card?: { brand?: string; last4?: string; expMonth?: number; expYear?: number; expiringSoon: boolean }
  /** Change card — present only while TRACED_BILLING_CARD_UPDATE_ENABLED is on. */
  cardUpdate?: { available: boolean; processing: boolean; amountMinor: number }
  /** No-save-card fallback (2026-12-10): present while no saved card can be charged — 'save_card_off'
   *  (KASHIER_SAVE_CARD_ENABLED=false) or 'no_card' (a paid subscription with no card). Hides Change card, the
   *  saved-card Pay now and immediate upgrades. */
  noSavedCard?: 'save_card_off' | 'no_card'
}

export interface BillingUsage {
  /** null when unlimited by rule (not billed yet / before paid plans start). */
  planCode: string | null
  source: string
  pieces: { used: number; limit: number | null }
  users: { used: number; limit: number | null }
  locations: { used: number; limit: number | null }
}

export interface BillingPastDue {
  since: string
  /** The exact move-to-Free instant (03:00 Cairo). */
  downgradeAt: string
  reason: 'declined' | 'other'
  amountMinor?: number
  card?: { brand?: string; last4?: string }
  /** Pay now / Use another card are offered. */
  canPay: boolean
  /** A payment is being confirmed — wait. Present with a declined renewal. */
  processing?: boolean
  /** Saved-card tries left today (Cairo). Present with a declined renewal. */
  savedCardTriesLeft?: number
}

export interface CheckoutCurrent {
  status: CheckoutStatus
  attemptId?: string
  planCode?: string
  interval?: string
  amountMinor?: number
  /** S6a: 'recovery' for a "Use another card" payment; 'card_update' for Change card; 'upgrade' for an upgrade paid on
   *  the hosted page (2026-12-11); absent for a first payment. */
  kind?: 'recovery' | 'card_update' | 'upgrade'
  /** Change card: the new card, once saved. */
  card?: { brand?: string; last4?: string }
}

export function getBillingOverview() {
  return request<BillingOverview>('/billing')
}

/** S5b — one row of Settings › Billing › Payment history. Keys `card`, `periodFrom/To`, `receiptNumber` only when known. */
export interface BillingPayment {
  id: string
  date: string
  kind: 'first' | 'renewal' | 'recovery' | 'proration' | 'card_verify'
  planCode?: string
  interval?: string
  periodFrom?: string
  periodTo?: string
  amountMinor: number
  currency: string
  card?: { brand?: string; last4?: string }
  status: 'paid' | 'declined' | 'not_charged' | 'processing' | 'charged_back'
  receiptNumber?: string
  test: boolean
}

export interface BillingPaymentsPage {
  payments: BillingPayment[]
  page: number
  size: number
  hasMore: boolean
}

export function getBillingPayments(page = 0, size = 20) {
  return request<BillingPaymentsPage>(`/billing/payments?page=${page}&size=${size}`)
}

export function getCurrentCheckout() {
  return request<CheckoutCurrent>('/billing/checkout/current')
}

/** Starts (or reuses) a checkout. The price is the server's — the body names a plan only. Refusals → ServerMessageError. */
export async function startCheckout(planCode: string, interval: string): Promise<{ attemptId: string; redirectUrl: string }> {
  const res = await authFetch('/billing/checkout', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ planCode, interval }),
  })
  if (!res.ok) {
    const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    throw new ServerMessageError(res.status, b?.code, b?.message_en ?? `${res.status}`, b?.message_ar)
  }
  return res.json()
}

async function billingPost<T>(path: string): Promise<T> {
  const res = await authFetch(path, { method: 'POST' })
  if (!res.ok) {
    const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    throw new ServerMessageError(res.status, b?.code, b?.message_en ?? `${res.status}`, b?.message_ar)
  }
  return res.json()
}

/** S6a — "Pay now" on the saved card (one charge of the declined renewal). Refusals → ServerMessageError. */
export function payNowSavedCard() {
  return billingPost<{ status: 'paid' | 'declined' | 'failed' | 'checking' }>('/billing/pay-now')
}

/** S6a — "Use another card": a Kashier hosted page for the declined renewal. Refusals → ServerMessageError. */
export function payNowAnotherCard() {
  return billingPost<{ attemptId: string; redirectUrl: string }>('/billing/pay-now/session')
}

/** Change card — Kashier's hosted page for a 1.00 EGP card check (active subscribers). Refusals → ServerMessageError. */
export function startCardUpdate() {
  return billingPost<{ attemptId: string; redirectUrl: string }>('/billing/card')
}

// ── Kashier S7a — plan changes (owner only; 404 unless billing AND plan changes are on) ─────────────────────────

export interface PlanChangeStatus {
  dryRun: boolean
  /** Present while the subscription is set to end at its period end. */
  cancel?: { effectiveAt: string; source: 'owner' | 'shopify_uninstall' }
  /** Present while a downgrade / interval change waits for the renewal. */
  scheduled?: { planCode: string; interval: 'month' | 'year'; effectiveAt: string; amountMinor?: number }
  /** The latest upgrade charge (never a reference or code). */
  upgrade?: { attemptId: string; status: 'upgraded' | 'declined' | 'not_charged' | 'checking'; planCode: string;
              interval: string; amountMinor: number }
}

export interface PlanChangeQuote {
  kind: 'upgrade' | 'scheduled' | 'cancel' | 'none'
  fromPlanCode: string
  fromInterval: string
  planCode?: string
  interval?: 'month' | 'year'
  newPriceMinor?: number
  /** What an upgrade charges now (0 when free). */
  chargeMinor: number
  /** Monthly → yearly: the unused monthly days credited (never cash). */
  creditMinor?: number
  free: boolean
  daysLeft?: number
  daysTotal?: number
  effectiveAt: string
  periodEnd: string
  /** Monthly → yearly: a new yearly cycle starts today. */
  newCycle?: boolean
  /** 2026-12-11: no usable saved card — the difference is paid on Kashier's hosted page. Absent otherwise. */
  hosted?: boolean
  /** Upgrades: when the plan renews after the switch (same date, or a year from now for monthly → yearly). */
  renewsAt?: string
  dryRun: boolean
}

/** null when plan changes are off (404). */
export async function getPlanChangeStatus(): Promise<PlanChangeStatus | null> {
  const res = await authFetch('/billing/plan-change')
  if (res.status === 404) return null
  if (!res.ok) throw new Error(`${res.status}`)
  return res.json()
}

async function billingJson<T>(path: string, method: string, body?: unknown): Promise<T> {
  const res = await authFetch(path, {
    method,
    headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (!res.ok) {
    const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
    throw new ServerMessageError(res.status, b?.code, b?.message_en ?? `${res.status}`, b?.message_ar)
  }
  return res.json()
}

/** Kashier S7b — "choose what to keep" before a plan boundary. */
export interface KeepView {
  boundary: null | { trigger: 'scheduled_change' | 'cancel' | 'past_due_free' | 'trial_end'; key: string; at: string; planCode: string }
  applies?: boolean
  limits?: { pieces: number | null; users: number | null; locations: number | null }
  chosen?: boolean
  chosenAt?: string
  users?: { id: string; name: string; role: string; keep: boolean; locked?: boolean }[]
  locations?: { id: string; name: string; pieces: number; keep: boolean; main?: boolean; locked?: boolean
                blockers?: PlanBlocker[] }[]
  pieces?: {
    counted: number
    notHoldable: number
    lostDestroyed: number
    variants: { variantId: string; productTitle: string; variantTitle: string | null; sku: string | null;
                inStock: number; minKeep: number; keep: number }[]
  }
}

/** null when billing is off for the tenant (404). */
export async function getKeepView(): Promise<KeepView | null> {
  const res = await authFetch('/billing/keep')
  if (res.status === 404) return null
  if (!res.ok) throw new Error(`${res.status}`)
  return res.json()
}

export function saveKeepChoice(body: { boundaryKey: string; userIds: string[]; locationIds: string[];
                                       pieces: Record<string, number> }) {
  return billingJson<KeepView>('/billing/keep', 'PUT', body)
}

export function getPlanChangeQuote(planCode: string, interval: string) {
  return billingJson<PlanChangeQuote>(`/billing/plan-change/quote?plan=${encodeURIComponent(planCode)}`
    + `&interval=${encodeURIComponent(interval)}`, 'GET')
}

/** The amount the owner was shown is sent back; a different price now → QUOTE_CHANGED (ServerMessageError). */
export function upgradePlan(planCode: string, interval: string, expectedAmountMinor: number) {
  // 'redirect' (2026-12-11): no usable saved card — pay the difference on Kashier's hosted page at redirectUrl.
  return billingJson<{ status: 'upgraded' | 'declined' | 'not_charged' | 'checking' | 'dry_run' | 'redirect';
    redirectUrl?: string }>(
    '/billing/upgrade', 'POST', { planCode, interval, expectedAmountMinor })
}

export function schedulePlanChange(planCode: string, interval: string) {
  return billingJson<{ status: 'scheduled' | 'dry_run'; effectiveAt?: string }>(
    '/billing/scheduled-change', 'POST', { planCode, interval })
}

export function undoScheduledChange() {
  return billingJson<{ status: 'scheduled' | 'dry_run'; effectiveAt?: string }>('/billing/scheduled-change', 'DELETE')
}

export function cancelSubscription() {
  return billingJson<{ status: 'scheduled' | 'dry_run'; effectiveAt?: string }>('/billing/cancel', 'POST')
}

/** Only ever leave for Kashier's own hosted page. */
export function isKashierPaymentUrl(url: string): boolean {
  try {
    const u = new URL(url)
    const host = u.hostname.toLowerCase()
    return u.protocol === 'https:' && (host === 'kashier.io' || host.endsWith('.kashier.io'))
  } catch {
    return false
  }
}


// ── Free plan gate ────────────────────────────────────────────────────────────

export interface FreeGatePlan {
  code: string
  interval: string
  amountMinor: number
  /** 2026-12-11: the same plan's yearly price (the plans dialog's Monthly / Yearly toggle). */
  amountYearMinor?: number
  limits: { pieces: number | null; users: number | null; locations: number | null }
  removes: { users: number; locations: number; pieces: number }
  fits: boolean
}

/** 2026-12-10 — what keeps a location busy and what Traced does about it when the plan archives it (server copy). */
export interface PlanBlocker {
  kind: 'preparing_transfer' | 'bazar_live' | 'bazar_draft' | 'in_transit_to' | 'in_transit_from'
  transferId?: string
  bazarId?: string
  name?: string
  pieces: number
  textEn: string
  textAr: string
}

/** GET /free-gate for the owner while gated (state setup). */
export interface FreeGateOwnerView {
  state: 'setup'
  step: number
  hideAt: string
  defaultAt: string
  counts: { users: number; locations: number; pieces: number }
  freeLimits: { users: number | null; locations: number | null; pieces: number | null }
  /** Paid plan gate (2026-12-10): the plan the gate keeps the store within — 'free', or the paid plan it activated. */
  planCode?: string
  planInterval?: 'month' | 'year'
  /** The gate's limits (= freeLimits; named for both gates). */
  limits?: { users: number | null; locations: number | null; pieces: number | null }
  /** Paid gate only: an immediate upgrade can be bought now (else the skip panel shows WhatsApp). */
  upgradesAvailable?: boolean
  canPickUsers?: boolean
  canPickLocations?: boolean
  plans: FreeGatePlan[]
  recommendedPlan: string | null
  users: { id: string; name: string; role: 'owner' | 'manager' | 'worker'; keeps: boolean; you?: boolean }[]
  locations: { id: string; name: string; pieces: number; main: boolean; kept: boolean; blockers?: PlanBlocker[] }[]
  confirm: { keptLocation: string | null; keptLocations?: string[]; keptUsers?: string[]; sellableKept: number; alwaysKept: number; total: number
             limit: number | null; signedOut: number; archived: number; held: number; fits: boolean
             /** What Traced does by itself at confirm (cancel transfers, end bazars, …). */
             actions?: { kind: PlanBlocker['kind']; textEn: string; textAr: string }[] }
}

export type FreeGateView = FreeGateOwnerView | (FreeGateMe & { state: 'waiting' | 'scheduled' }) | { state: 'none' }

/** A refused free-gate / picker call → ServerMessageError (EN + AR as sent). */
async function gateRefusal(res: Response): Promise<Error> {
  const b = await res.json().catch(() => null) as { code?: string; message_en?: string; message_ar?: string } | null
  return new ServerMessageError(res.status, b?.code, b?.message_en ?? `${res.status}`, b?.message_ar)
}

async function gateCall<T>(path: string, method = 'GET', body?: unknown): Promise<T> {
  const res = await authFetch(path, {
    method,
    headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (!res.ok) throw await gateRefusal(res)
  return res.json()
}

export function getFreeGate() { return gateCall<FreeGateView>('/free-gate') }
export function saveFreeGateStep(step: number) { return gateCall<{ step: number }>('/free-gate/step', 'PUT', { step }) }
/** Paid plan gate step 1: users to keep (the owner always is). */
export function saveFreeGateUsers(userIds: string[]) {
  return gateCall<{ userIds: string[] }>('/free-gate/users', 'PUT', { userIds })
}
/** Paid plan gate step 2: locations to keep (the main warehouse always is). */
export function saveFreeGateLocations(locationIds: string[]) {
  return gateCall<{ locationIds: string[] }>('/free-gate/locations', 'PUT', { locationIds })
}
export function confirmFreeGate(acknowledged: boolean) {
  return gateCall<{ held: number; hideAt: string; shopifyNow: boolean }>('/free-gate/confirm', 'POST', { acknowledged })
}
export function reapplyFreeGate() {
  return gateCall<{ held: number; released: number; heldPieces: number }>('/free-gate/reapply', 'POST', {})
}
export function remindOwner() { return gateCall<{ remindedAt: string }>('/free-gate/remind', 'POST', {}) }

export interface FreeGateHeld {
  hideAt: string | null
  /** Held in Traced (every plan_held piece). */
  heldPieces: number
  /** What Shopify actually loses at hide time (the held pieces Shopify counts today) — the bar's N. */
  shopifyDown: number
  variants: { variantId: string; productTitle: string; variantTitle: string | null; sku: string | null
              held: number; shopifyDown: number; shopifyToday: number; shopifyAfter: number }[]
}
export function getFreeGateHeld() { return gateCall<FreeGateHeld>('/free-gate/held') }

// ── The keep picker (Free plan gate step 3 + Settings › Billing) ─────────────

export type KeepMethod = 'variants' | 'keep' | 'aside'

export interface KeepPiecesVariant {
  variantId: string
  productTitle: string | null
  variantTitle: string | null
  sku: string | null
  inStock: number
  kept: number
  aside: number
  keepScanned: number
  asideScanned: number
  ticked: boolean
  tooBig: boolean
}

export interface KeepPiecesSummary {
  room: number
  kept: number
  aside: number
  keepScans: number
  asideScans: number
  stillToPutAside: number
  roomLeft: number
  fits: boolean
}

export interface KeepPiecesView extends KeepPiecesSummary {
  target: { planCode: string; pieceLimit: number; at: string | null; onFree: boolean }
  location: { id?: string; name?: string }
  method: KeepMethod
  limit: number
  alwaysKept: number
  alwaysKeptBreakdown: { reserved: number; packed: number; damaged: number; lost: number; other: number }
  sellable: number
  asideElsewhere: number
  variants: KeepPiecesVariant[]
}

export type KeepScanResult =
  | { result: 'ok'; mode: 'keep' | 'aside'; pieceId: string; pieceCode: string; variantId?: string
      productTitle?: string; variantTitle?: string; summary: KeepPiecesSummary }
  | { result: 'rejected'; code: 'UNKNOWN_PIECE' | 'ALWAYS_KEPT' | 'CANT_PUT_ASIDE' | 'NOT_IN_STOCK'
        | 'NOT_IN_KEPT_LOCATION' | 'ALREADY_SCANNED' | 'NO_ROOM'
      pieceId?: string; pieceCode?: string; productTitle?: string; variantTitle?: string
      status?: string; orderNumber?: string }

/** null when there is nothing to choose (no plan boundary and not on Free). */
export async function getKeepPieces(): Promise<KeepPiecesView | null> {
  const res = await authFetch('/billing/keep/pieces')
  if (res.status === 404 || res.status === 409) return null
  if (!res.ok) throw await gateRefusal(res)
  return res.json()
}
export function setKeepMethod(method: KeepMethod) {
  return gateCall<KeepPiecesView>('/billing/keep/pieces/method', 'PUT', { method })
}
export function tickKeepVariant(variantId: string, keep: boolean) {
  return gateCall<KeepPiecesView>(`/billing/keep/pieces/variants/${variantId}`, 'PUT', { keep })
}
export function scanKeepPiece(code: string, mode: 'keep' | 'aside', relayEventId?: string) {
  return gateCall<KeepScanResult>('/billing/keep/pieces/scan', 'POST', { code, mode, relayEventId })
}
export function undoKeepScan(pieceId: string) {
  return gateCall<KeepPiecesSummary>(`/billing/keep/pieces/scans/${encodeURIComponent(pieceId)}`, 'DELETE')
}
export function clearKeepScans(mode?: 'keep' | 'aside') {
  return gateCall<KeepPiecesView>(`/billing/keep/pieces/scans${mode ? `?mode=${mode}` : ''}`, 'DELETE')
}
