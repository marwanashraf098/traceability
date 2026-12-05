/**
 * Returns portal — the only network code the customer portal ships. Four public endpoints,
 * no cookies (credentials: 'omit'), no token refresh. The lookup token is sent as a Bearer
 * header on submit and on the districts list (V117). Every response is classified into a small outcome set; a body that
 * isn't JSON (e.g. nginx's own error page) never throws.
 */

export interface PortalConfig {
  storeName: string
  returnWindowDays: number
  reasonCodes: string[]
  logoUrl: string | null
  brandColor: string | null
  policyText: string | null
  autoApprove: boolean
  pickupBooking: boolean
  /** Step 5b — present (true) only when the store offers size/colour exchanges. */
  exchangesEnabled?: boolean
  /** V248 — the reasons that allow "Replace with the same item" (present only with exchanges). */
  replacementReasons?: string[]
  /** P1 — the store's portal font (both languages); absent from older backends → the default. */
  font?: string
  /** P2 — the refund methods the store offers; present only when it asks (never empty). */
  refundMethods?: string[]
  /** P3 — each line needs 1–3 photos (else photos are optional, up to 3). */
  requirePhotos?: boolean
  /** G4a — present (true) only when the store also accepts returns for orders shipped with other couriers. */
  otherCouriers?: boolean
  /** V281 — the store's heading per language; each present only when set (absent = the default heading). */
  titleEn?: string
  titleAr?: string
  /** V281 — present (false) only when the store doesn't take returns for a refund: the portal is exchange-only. */
  refundsEnabled?: boolean
}

/** Step 5b — one axis of a product's options (colour, size, …). */
export interface OptionAxis {
  name: string | null
  kind: 'colour' | 'size' | 'option'
}

/** Step 5b — another variant of the same product a line could be exchanged for. */
export interface ExchangeOption {
  variantId: string
  title: string
  options: string[]
  inStock: boolean
  /** F3 — present only with lookup.exchangePricing: the current price. */
  price?: string | null
}

export interface LookupLine {
  variantId: string
  /** Step 6a — present only on a line Traced didn't track: submit it by orderItemId. */
  orderItemId?: string
  tracked?: false
  productTitle: string
  variantTitle: string | null
  imageUrl: string | null
  deliveredQuantity: number
  returnableQuantity: number
  nonReturnable: boolean
  /** Step 5b — only when the store offers exchanges. */
  optionAxes?: OptionAxis[]
  currentOptions?: string[]
  exchangeOptions?: ExchangeOption[]
  /** V248 — the same variant again (a defect replacement): present for an active product when exchanges are on. */
  sameItem?: { inStock: boolean }
}

export interface PickupDistrict {
  id: string
  name: string
  nameAr: string | null
  zoneName: string | null
  zoneNameAr: string | null
}

/** V117 — a Bosta city (governorate) with at least one pickup-available area. */
export interface PickupCity {
  id: string
  name: string
  nameAr: string | null
}

/** Offered only when the store books Bosta pickups and the delivery city is known. */
export interface PickupOffer {
  cityId: string
  cityName: string
  cityNameAr: string | null
  districts: PickupDistrict[]
  preselectedDistrictId: string | null
  /** Step 5c — present when the store allows exchanges: the districts Bosta both delivers to and collects from. */
  exchangeDistrictIds?: string[]
  /**
   * 2026-11-08: the original delivery had no district — our guess of its area from the original address (present
   * only when exactly one district matched). Pre-selected in the area picker; the customer confirms or changes it.
   */
  suggestedDistrictId?: string
  /**
   * 2026-11-08 ZONE_ONLY: the original address names a Bosta zone with too many areas to pick one — the area picker
   * opens filtered to these districts (the customer can show all). Present only then.
   */
  suggestedZoneDistrictIds?: string[]
  /** V117 — the cities a customer can choose for a different pickup address. */
  cities?: PickupCity[]
}

/** V117 — a different pickup address typed by the customer (never shown back by the portal). */
export interface CustomAddressRequest {
  addressSource: 'custom'
  cityId: string
  districtId: string
  firstLine: string
  secondLine?: string
  buildingNumber?: string
  floor?: string
  apartment?: string
}

export interface LookupResult {
  token: string
  orderNumber: string
  deliveredAt: string
  lines: LookupLine[]
  pickup: PickupOffer | null
  /** G4a — present only for an order shipped with another courier: the store books its pickup with them. */
  otherCourier?: { carrierName: string | null }
  /** G4b fix: false only when the store offers exchanges but not for this order; absent otherwise. */
  exchangesOffered?: false
  /** Returns portal fees F2 — present only when a fee applies to this order; the amount comes from quote(). */
  fees?: { refund: boolean; exchange: boolean }
  /**
   * F3 — present only when this order can be exchanged and a price difference can apply: anyProduct = the catalogue of
   * other products is offered; freeVariantSwaps false = a same-product swap also pays / gets back the difference.
   */
  /** V281: blockCheaper present (true) only when the store blocks cheaper exchanges. */
  exchangePricing?: { anyProduct: boolean; freeVariantSwaps: boolean; blockCheaper?: boolean }
  /**
   * Merge exchange requests (2026-12-01) — present only when this order may have a multi-item exchange: the most items
   * one exchange may hold. Each exchange line then carries its own replacementVariantId.
   */
  exchangeMaxItems?: number
  /** The order's exchange the customer can still add to (requested, not booked). Absent otherwise. */
  openExchange?: OpenExchange
  /** Requests of this order the store combined into another one. Absent when none. */
  combinedRequests?: Array<{ reference: string; combinedWith: string }>
}

export interface OpenExchange {
  reference: string
  items: Array<{ productTitle: string; variantTitle: string | null; replacementProductTitle: string | null; replacementVariantTitle: string | null }>
  exchangeKind?: 'replacement'
}

/** F3 — one product the customer can exchange for, with its in-stock variants (GET /catalogue). */
export interface CatalogueProduct {
  productId: string
  title: string
  imageUrl: string | null
  variants: Array<{ variantId: string; title: string; options: string[]; price: string; priceDifference: string }>
}

export type CatalogueAnswer = { products: CatalogueProduct[]; paidPrice: string } | { blocked: 'approximate_price' } | null

/** F3 — the other products a line can be exchanged for; null when unavailable (the section then says so). */
export async function getCatalogue(slug: string, token: string, line: { variantId?: string; orderItemId?: string },
                                   q?: string): Promise<CatalogueAnswer> {
  const params = new URLSearchParams()
  if (line.orderItemId) params.set('orderItemId', line.orderItemId)
  else if (line.variantId) params.set('variantId', line.variantId)
  if (q) params.set('q', q)
  try {
    const { status, body } = await call(`/${encodeURIComponent(slug)}/catalogue?${params}`, {
      method: 'GET', headers: { Accept: 'application/json', Authorization: `Bearer ${token}` },
    })
    if (status === 200 && isObject(body) && (Array.isArray(body.products) || body.blocked === 'approximate_price')) {
      return body as unknown as CatalogueAnswer
    }
    return null
  } catch {
    return null
  }
}

/** Returns portal fees F2 — the fee and what is due for the customer's current choices (POST /quote). */
export interface FeeQuote {
  applies: true
  kind: 'refund' | 'exchange'
  currency: string
  itemValue: string
  approximate: boolean
  fee: string
  feeWaived: boolean
  waiveReason: 'merchant_fault' | null
  mode: 'fixed' | 'percent'
  percent: string | null
  /** Refunds only: what the customer receives (item value − fee, never below 0). */
  refundDue: string | null
  /** Exchanges only: what the customer pays (the price difference + the exchange fee, when positive). */
  collect: string | null
  nothingOwed: boolean
  /** F3 — exchanges priced by their difference only. */
  paidPrice?: string | null
  replacementPrice?: string | null
  priceDifference?: string | null
  /** Q5 — present (true) only when the price paid isn't known: no difference is charged or paid back. */
  priceDifferenceUnknown?: boolean
  /** What the store owes the customer (the replacement costs less than they paid, after the fee). */
  customerOwed?: string | null
  /** Why this exchange can't be sent as chosen. */
  blocked?: 'approximate_price' | 'same_or_lower_only' | 'max_difference' | 'cod_limit'
  /** F4: present ('bosta') when the Bosta courier collects what the customer pays on delivery of the replacement. */
  codBy?: 'bosta'
}

/** A tracked line by variantId, or (Step 6a) an untracked line by orderItemId. */
export interface SubmitLine {
  /** P3 — this line's uploaded photos. */
  photoIds?: string[]
  variantId?: string
  orderItemId?: string
  quantity: number
  reasonCode: string
  /** Merge exchange requests — a multi-item exchange: this line's own replacement. */
  replacementVariantId?: string
}

export interface SubmitResult {
  reference: string
  status: 'requested' | 'approved'
}

/**
 * P4d — the lookup's on-demand answers (an order from before the store joined Traced): tooOld (404,
 * with the date before which orders can't be looked up online), unavailable (404), busy (503, with the
 * Retry-After seconds). Every other miss stays notFound.
 */
export type Failure = 'notFound' | 'throttled' | 'unauthorized' | 'invalid' | 'conflict' | 'error'
  | 'tooOld' | 'unavailable' | 'busy'
  /** Merge exchange requests — the store already decided / booked the request being added to (409 REQUEST_ALREADY_DECIDED). */
  | 'decided'

export type Outcome<T> = { ok: true; data: T }
  | { ok: false; failure: Failure; status: number; date?: string; retryAfter?: number
      /** A 400's reason (2026-12-01): ITEMS_INVALID, ITEM_NOT_AVAILABLE, REPLACEMENT_MISSING, … — shown per language. */
      code?: string }

/** P4d — seconds to wait after a BUSY answer when Retry-After is missing or unreadable. */
export const BUSY_DEFAULT_SECONDS = 60

const BASE = '/api/v1/portal'

async function call(path: string, init: RequestInit): Promise<{ status: number; body: unknown; retryAfter: string | null }> {
  const res = await fetch(BASE + path, { ...init, credentials: 'omit', cache: 'no-store' })
  const type = res.headers.get('content-type') ?? ''
  let body: unknown = null
  if (type.includes('application/json')) {
    try { body = await res.json() } catch { body = null }
  }
  return { status: res.status, body, retryAfter: res.headers.get('retry-after') }
}

/** Retry-After in seconds (the delta form); anything else → the default. */
export function retryAfterSeconds(header: string | null): number {
  if (header && /^\s*\d{1,4}\s*$/.test(header)) {
    const n = Number(header.trim())
    if (n > 0) return n
  }
  return BUSY_DEFAULT_SECONDS
}

function fail<T>(failure: Failure, status: number, code?: string): Outcome<T> {
  return code ? { ok: false, failure, status, code } : { ok: false, failure, status }
}

/** The reason code of a 400 body, when the server sent one. */
function invalidCode(body: unknown): string | undefined {
  return isObject(body) && typeof body.code === 'string' ? body.code : undefined
}

function isObject(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null
}

export async function getConfig(slug: string): Promise<Outcome<PortalConfig>> {
  try {
    const { status, body } = await call(`/${encodeURIComponent(slug)}/config`, {
      headers: { Accept: 'application/json' },
    })
    if (status === 200 && isObject(body) && typeof body.storeName === 'string') return { ok: true, data: body as unknown as PortalConfig }
    if (status === 404) return fail('notFound', status)
    if (status === 429) return fail('throttled', status)
    return fail('error', status)
  } catch {
    return fail('error', 0)
  }
}

export async function lookup(slug: string, orderNumber: string, phone: string): Promise<Outcome<LookupResult>> {
  try {
    const { status, body, retryAfter } = await call(`/${encodeURIComponent(slug)}/lookup`, {
      method: 'POST',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json' },
      body: JSON.stringify({ orderNumber, phone }),
    })
    if (status === 200 && isObject(body) && typeof body.token === 'string' && Array.isArray(body.lines)) {
      return { ok: true, data: body as unknown as LookupResult }
    }
    const code = isObject(body) ? body.code : undefined
    if (status === 404 && code === 'TOO_OLD' && isObject(body) && typeof body.date === 'string'
        && /^\d{4}-\d{2}-\d{2}$/.test(body.date)) {
      return { ok: false, failure: 'tooOld', status, date: body.date }
    }
    if (status === 404 && code === 'UNAVAILABLE') return fail('unavailable', status)
    if (status === 404) return fail('notFound', status)
    // 429 from the app (JSON) or from nginx's rate limit (JSON or HTML) — same screen.
    if (status === 429) return fail('throttled', status)
    if (status === 503 && code === 'BUSY') {
      return { ok: false, failure: 'busy', status, retryAfter: retryAfterSeconds(retryAfter) }
    }
    return fail('error', status)
  } catch {
    return fail('error', 0)
  }
}

/**
 * V117 — a city's areas for a different pickup address (the lookup token as a Bearer header).
 * mode 'exchange' keeps only areas Bosta can both deliver to and collect from.
 */
export async function getDistricts(
  slug: string, token: string, cityId: string, exchange: boolean,
): Promise<Outcome<{ districts: PickupDistrict[] }>> {
  try {
    const q = `cityId=${encodeURIComponent(cityId)}${exchange ? '&mode=exchange' : ''}`
    const { status, body } = await call(`/${encodeURIComponent(slug)}/districts?${q}`, {
      headers: { Accept: 'application/json', Authorization: `Bearer ${token}` },
    })
    if (status === 200 && isObject(body) && Array.isArray(body.districts)) {
      return { ok: true, data: { districts: body.districts as PickupDistrict[] } }
    }
    if (status === 401) return fail('unauthorized', status)
    if (status === 404) return fail('notFound', status)
    if (status === 429) return fail('throttled', status)
    return fail('error', status)
  } catch {
    return fail('error', 0)
  }
}

export type SubmitBody = {
  lines: SubmitLine[]; email?: string; note?: string; districtId?: string
  mode?: 'refund' | 'exchange'; replacementVariantId?: string; refundFallbackOk?: boolean
  /** P2 — how the customer wants their refund, when the store asks. */
  refundMethod?: string; refundDetails?: Record<string, string>
} & (Partial<CustomAddressRequest>)

/**
 * Returns portal fees F2 — the quote for the current choices (same body as submit; writes nothing). null when no fee
 * applies or the quote can't be had — the portal then shows no fee line (submit still freezes the real amounts).
 */
export async function quote(slug: string, token: string, request: SubmitBody): Promise<FeeQuote | null> {
  try {
    const { status, body } = await call(`/${encodeURIComponent(slug)}/quote`, {
      method: 'POST',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify(request),
    })
    if (status === 200 && isObject(body) && body.applies === true) return body as unknown as FeeQuote
    return null
  } catch {
    return null
  }
}

export async function submit(
  slug: string,
  token: string,
  request: {
    lines: SubmitLine[]; email?: string; note?: string; districtId?: string
    mode?: 'refund' | 'exchange'; replacementVariantId?: string; refundFallbackOk?: boolean
    /** P2 — how the customer wants their refund, when the store asks. */
    refundMethod?: string; refundDetails?: Record<string, string>
  } & (Partial<CustomAddressRequest>),
): Promise<Outcome<SubmitResult>> {
  try {
    const { status, body } = await call(`/${encodeURIComponent(slug)}/requests`, {
      method: 'POST',
      headers: {
        Accept: 'application/json',
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify(request),
    })
    if (status === 201 && isObject(body) && typeof body.reference === 'string') {
      return { ok: true, data: body as unknown as SubmitResult }
    }
    if (status === 401) return fail('unauthorized', status)
    if (status === 409) return fail('conflict', status)
    if (status === 400) return fail('invalid', status, invalidCode(body))
    if (status === 429) return fail('throttled', status)
    return fail('error', status)
  } catch {
    return fail('error', 0)
  }
}

export interface AddItemsResult {
  reference: string
  status: string
  itemsCount: number
}

/**
 * Merge exchange requests (2026-12-01) — another item (or several) for the customer's open exchange instead of a new
 * request: POST /{slug}/requests/{reference}/items, the same lines body as submit, the lookup token as a Bearer header.
 * 409 REQUEST_ALREADY_DECIDED → 'decided' (the portal then sends a new request).
 */
export async function addItems(slug: string, token: string, reference: string, request: SubmitBody): Promise<Outcome<AddItemsResult>> {
  try {
    const { status, body } = await call(`/${encodeURIComponent(slug)}/requests/${encodeURIComponent(reference)}/items`, {
      method: 'POST',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify(request),
    })
    if (status === 200 && isObject(body) && typeof body.reference === 'string') {
      return { ok: true, data: body as unknown as AddItemsResult }
    }
    if (status === 409 && isObject(body) && body.code === 'REQUEST_ALREADY_DECIDED') return fail('decided', status)
    if (status === 401) return fail('unauthorized', status)
    if (status === 409) return fail('conflict', status)
    if (status === 400) return fail('invalid', status, invalidCode(body))
    if (status === 429) return fail('throttled', status)
    return fail('error', status)
  } catch {
    return fail('error', 0)
  }
}
