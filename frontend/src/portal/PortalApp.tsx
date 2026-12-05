import { CSSProperties, FormEvent, ReactNode, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Trans, useTranslation } from 'react-i18next'
import {
  BUSY_DEFAULT_SECONDS, addItems, getCatalogue, getConfig, getDistricts, lookup, quote, submit, AddItemsResult, CatalogueAnswer, ExchangeOption,
  FeeQuote, LookupLine, LookupResult, OpenExchange, PickupDistrict, PortalConfig, SubmitBody, SubmitResult,
} from './api'
import { palette } from './brand'
import { fontVars, loadPortalFont, portalFontOrDefault } from './fonts'
import {
  EMPTY_REFUND_FIELDS, RefundFields, RefundMethod, WALLET_PROVIDERS, isRefundMethod, refundDetailsBody, refundErrors,
  refundHint,
} from './refund'
import { applyDocumentLanguage, PortalLang, saveLanguage } from './i18n'
import { cleanPortalTitle, portalTitle } from './title'
import LinePhotos, { LinePhotoError, PhotoTile } from './LinePhotos'
import { MAX_PHOTOS_PER_LINE, PhotoPrepError, preparePhoto, uploadPhoto } from './photos'

/**
 * Returns portal Step 4e-B — the customer-facing flow on returns.tracedtech.com/{slug}:
 * P1 find order → P2 choose items → P3 details & send → P4 sent, plus the not-found (P5),
 * too-many-attempts (P6) and unavailable states. Mockups: design/returns-portal/P1–P7.
 *
 * Self-contained: talks only to the three public portal endpoints (./api), uses its own
 * i18n instance and plain CSS — nothing from the merchant app.
 *
 * Step 4c-2: when lookup offers a pickup area (the store books Bosta pickups and the delivery
 * city is known), P3's Pickup card shows the City (read-only) and a required Area select,
 * grouped by zone, names in the current language — as in the P3 mockup. Send stays disabled
 * until an area is chosen. Without an offer, P3 keeps its previous copy.
 *
 * Step 5b (X1–X3): when config.exchangesEnabled, step 1 starts with Return / Exchange. Exchange
 * mode picks ONE item (radio) and its reason, then X2 chooses the new size / colour from the
 * line's exchangeOptions (out of stock disabled, the customer's own variant marked "yours") with a
 * pre-ticked refund-fallback checkbox, then the same P3 as step 3 of 3, then X3. Hidden entirely
 * when the flag is absent. Refund mode is the unchanged P2 → P3 → P4.
 *
 * V117: when the offer lists cities, P3's Pickup card starts with a "Pickup address" choice —
 * the delivery address (default; today's City + Area) or a different address: governorate
 * (pickup.cities), area (GET /districts for that city, mode=exchange in exchange mode, grouped by
 * zone), street (required, more than 5 characters), building, floor, apartment, landmark. Send
 * stays disabled until the chosen address is complete. The 'order' submission is unchanged.
 */

export const NOTE_MAX = 300
/** V117 — same caps and street minimum as PortalService on the backend. */
export const STREET_MIN = 6
export const LINE_MAX = 250
export const SHORT_MAX = 20
// Same rule as PortalService.EMAIL on the backend.
export const EMAIL_RE = /^[^@\s]+@[^@\s]+\.[^@\s]+$/

/** portal.html's <title> — the browser tab's text when the store set no title. */
const PAGE_TITLE = 'Returns'

type Step = 'start' | 'items' | 'variant' | 'refund' | 'details' | 'sent'
type Mode = 'refund' | 'exchange'
type StartBanner = 'notFound' | 'throttled' | 'generic' | 'expired' | 'conflict' | 'tooOld' | 'unavailable' | 'busy'

/** P4d — how long a lookup runs before the "can take a few seconds" line shows (fast lookups never flash it). */
const SLOW_LINE_MS = 800
type SendBanner = 'invalid' | 'generic' | 'submitThrottled'
type AddressSource = 'order' | 'custom'
interface CustomDistricts { key: string; state: 'loading' | 'ok' | 'error'; districts: PickupDistrict[] }
interface Selection { qty: number; reason: string }
/**
 * Merge exchange requests (2026-12-01) — one item of a multi-item exchange: its reason and its OWN replacement (another
 * size / colour by option values, the same item again, or another product).
 */
interface MultiChoice { reason: string; values: string[]; targetId: string | null; sameItem: boolean; other: OtherTarget | null }

/** Slug = first path segment. */
export function slugFromPath(pathname: string): string | null {
  const first = pathname.split('/').filter(Boolean)[0]
  return first ? decodeURIComponent(first) : null
}

/** Consecutive districts sharing a zone (the backend sorts by zone), labelled in the current language. */
export function groupByZone(districts: PickupDistrict[], lang: string) {
  const groups: { zone: string | null; districts: PickupDistrict[] }[] = []
  for (const d of districts) {
    const zone = (lang === 'ar' ? d.zoneNameAr || d.zoneName : d.zoneName) || null
    const last = groups[groups.length - 1]
    if (last && last.zone === zone) last.districts.push(d)
    else groups.push({ zone, districts: [d] })
  }
  return groups
}

/** "White / M" style option values → "White · M" (the title when no values are known). */
export function optionLabel(options: string[] | undefined, title: string | null): string {
  return options && options.length > 0 ? options.join(' · ') : (title ?? '')
}

/** The exchange option whose option values equal {@code values}, if any. */
export function findOption(line: LookupLine, values: string[]): ExchangeOption | undefined {
  return (line.exchangeOptions ?? []).find(o => o.options.length === values.length && o.options.every((v, i) => v === values[i]))
}

/**
 * X2 starting selection: the customer's own values, with the size axis (else the last axis)
 * left open — the mockup keeps "White" chosen and marks "M · yours" on the size row.
 */
export function initialValues(line: LookupLine): string[] {
  const current = line.currentOptions ?? []
  const axes = line.optionAxes ?? []
  if (current.length === 0) return []
  const sizeAxis = axes.findIndex(a => a.kind === 'size')
  const open = sizeAxis >= 0 ? sizeAxis : current.length - 1
  return current.map((v, i) => (i === open ? '' : v))
}

const SIZE_ORDER = ['xxs', 'xs', 's', 'small', 'm', 'medium', 'l', 'large', 'xl', 'xxl', '2xl', 'xxxl', '3xl', '4xl', '5xl']

/** Sizes in wearing order (XS < S < M < L < XL…), numbers by value, anything else last. */
export function sizeRank(value: string): number {
  const v = value.trim().toLowerCase()
  const n = Number(v)
  if (v !== '' && !Number.isNaN(n)) return 1000 + n
  const i = SIZE_ORDER.indexOf(v)
  return i >= 0 ? i : 100000
}

/** Options matching every chosen ('' = open) value. */
export function matchingOptions(line: LookupLine, values: string[]): ExchangeOption[] {
  return (line.exchangeOptions ?? []).filter(o => values.every((v, i) => v === '' || o.options[i] === v))
}

/**
 * Step 6b — a line's key: an untracked line (Step 6a) is its order line (the same variant can
 * also be a tracked line on a mixed order); a tracked line is its variant, as before.
 */
export function lineKey(line: Pick<LookupLine, 'variantId' | 'orderItemId'>): string {
  return line.orderItemId ?? line.variantId
}

/** What a submit line references: the order line for an untracked line, else the variant. */
function lineRef(line: LookupLine): { variantId: string } | { orderItemId: string } {
  return line.orderItemId ? { orderItemId: line.orderItemId } : { variantId: line.variantId }
}

/** Lines the customer could exchange: returnable, with at least one sibling variant. */
export function exchangeable(line: LookupLine): boolean {
  return !line.nonReturnable && line.returnableQuantity > 0 && (line.exchangeOptions?.length ?? 0) > 0
}

/**
 * V248 — a line that can only be replaced with the same item (no other size or colour, e.g. a one-size product): it
 * can be chosen in exchange mode, but only for a defect reason.
 */
export function replaceOnly(line: LookupLine, replacementReasons: string[]): boolean {
  return !exchangeable(line) && replacementReasons.length > 0 && !line.nonReturnable && line.returnableQuantity > 0
    && line.sameItem != null
}

/** "mona@example.com" → "m•••@example.com". */
export function maskEmail(email: string): string {
  const at = email.lastIndexOf('@')
  if (at < 1) return email
  return `${Array.from(email.slice(0, at))[0]}•••${email.slice(at)}`
}

function shortDate(iso: string, lang: string): string {
  const locale = lang === 'ar' ? 'ar-EG-u-nu-latn' : 'en-GB'
  return new Date(iso).toLocaleDateString(locale, { day: 'numeric', month: 'short' })
}

export default function PortalApp({ slug }: { slug: string | null }) {
  const { t, i18n } = useTranslation()
  const lang = (i18n.language === 'ar' ? 'ar' : 'en') as PortalLang

  const [config, setConfig] = useState<PortalConfig | null>(null)
  const [configState, setConfigState] = useState<'loading' | 'ok' | 'unavailable' | 'error'>(slug ? 'loading' : 'unavailable')

  const [step, setStep] = useState<Step>('start')
  const [orderNumber, setOrderNumber] = useState('')
  const [phone, setPhone] = useState('')
  const [finding, setFinding] = useState(false)
  const [startBanner, setStartBanner] = useState<StartBanner | null>(null)
  const [throttledOrder, setThrottledOrder] = useState<string | null>(null)
  // P4d — the on-demand lookup's answers: the date before which orders can't be looked up online,
  // the BUSY countdown (until when, ticking once a second), and the "can take a few seconds" line.
  const [tooOldDate, setTooOldDate] = useState<string | null>(null)
  const [busyUntil, setBusyUntil] = useState<number | null>(null)
  const [now, setNow] = useState(() => Date.now())
  const [slowLine, setSlowLine] = useState(false)
  const [missing, setMissing] = useState<{ order: boolean; phone: boolean }>({ order: false, phone: false })
  const orderInputRef = useRef<HTMLInputElement>(null)
  const phoneInputRef = useRef<HTMLInputElement>(null)

  // P4d: the reassurance line appears only once a lookup has run SLOW_LINE_MS.
  useEffect(() => {
    if (!finding) { setSlowLine(false); return }
    const timer = window.setTimeout(() => setSlowLine(true), SLOW_LINE_MS)
    return () => window.clearTimeout(timer)
  }, [finding])

  // P4d: the BUSY countdown ticks once a second until it reaches zero.
  useEffect(() => {
    if (busyUntil === null) return
    if (busyUntil <= Date.now()) { setNow(Date.now()); return }
    const timer = window.setInterval(() => {
      const at = Date.now()
      setNow(at)
      if (at >= busyUntil) window.clearInterval(timer)
    }, 1000)
    return () => window.clearInterval(timer)
  }, [busyUntil])

  const [order, setOrder] = useState<LookupResult | null>(null)
  const [selections, setSelections] = useState<Record<string, Selection>>({})

  // Step 5b — exchange mode.
  const [mode, setMode] = useState<Mode>('refund')
  const [exchangeLineId, setExchangeLineId] = useState<string | null>(null)
  const [exchangeReason, setExchangeReason] = useState('')
  const [exchangeValues, setExchangeValues] = useState<string[]>([])
  const [exchangeTargetId, setExchangeTargetId] = useState<string | null>(null)
  // V248 — "Replace with the same item" chosen (only counts for a defect reason with the item in stock).
  const [sameItemChosen, setSameItemChosen] = useState(false)
  // F3 — a replacement from ANOTHER product (the catalogue), when the store allows it; null = none chosen.
  const [otherTarget, setOtherTarget] = useState<OtherTarget | null>(null)
  const [fallbackOk, setFallbackOk] = useState(true)
  // Merge exchange requests — a multi-item exchange (lookup.exchangeMaxItems): the chosen lines in order, each with its
  // own reason and replacement; and the customer's answer to "add to your open exchange RR-…?".
  const [multiPicks, setMultiPicks] = useState<string[]>([])
  const [multiChoices, setMultiChoices] = useState<Record<string, MultiChoice>>({})
  const [openChoice, setOpenChoice] = useState<'add' | 'new' | null>(null)
  const [decidedRef, setDecidedRef] = useState<string | null>(null)
  const [added, setAdded] = useState<AddItemsResult | null>(null)
  const [addBanner, setAddBanner] = useState<SendBanner | null>(null)

  // P3 — photos per line (keyed by lineKey), uploaded as soon as they're picked.
  const [linePhotos, setLinePhotos] = useState<Record<string, PhotoTile[]>>({})
  const [photoErrors, setPhotoErrors] = useState<Record<string, LinePhotoError | null>>({})
  const photoSeq = useRef(0)

  // P2 — how the customer wants their refund (only when the store asks).
  const [refundMethod, setRefundMethod] = useState<RefundMethod | null>(null)
  const [refundFields, setRefundFields] = useState<RefundFields>(EMPTY_REFUND_FIELDS)
  const [refundShowErrors, setRefundShowErrors] = useState(false)
  const [refundMissing, setRefundMissing] = useState(false)

  const [areaId, setAreaId] = useState('')
  // ZONE_ONLY (2026-11-08): the picker starts filtered to the zone the address names; the customer can clear it.
  const [zoneFilter, setZoneFilter] = useState(true)
  // V117 — a different pickup address.
  const [addressSource, setAddressSource] = useState<AddressSource>('order')
  const [customCityId, setCustomCityId] = useState('')
  const [customAreaId, setCustomAreaId] = useState('')
  const [street, setStreet] = useState('')
  const [streetTouched, setStreetTouched] = useState(false)
  const [building, setBuilding] = useState('')
  const [floor, setFloor] = useState('')
  const [apartment, setApartment] = useState('')
  const [landmark, setLandmark] = useState('')
  const [customDistricts, setCustomDistricts] = useState<CustomDistricts | null>(null)
  const [districtsAttempt, setDistrictsAttempt] = useState(0)
  const [note, setNote] = useState('')
  const [email, setEmail] = useState('')
  const [emailError, setEmailError] = useState(false)
  const [sending, setSending] = useState(false)
  const sendingRef = useRef(false)
  const [sendBanner, setSendBanner] = useState<SendBanner | null>(null)
  /** 2026-12-01 — why the last submit / add was refused (the server's 400 code), shown instead of the generic text. */
  const [refusedCode, setRefusedCode] = useState<string | null>(null)
  /** A banner's text: a refused submission says its reason when this language has copy for it, else the generic line. */
  const bannerText = (b: SendBanner) =>
    b === 'invalid' && refusedCode && i18n.exists(`errors.invalidCode.${refusedCodeKey(refusedCode)}`)
      ? t(`errors.invalidCode.${refusedCodeKey(refusedCode)}`) : t(`errors.${b}`)
  // V281: with returns off, "ask for a return instead" would point nowhere — the exchange refusal says contact the store.
  const refusedCodeKey = (code: string) =>
    refundsOff && code === 'EXCHANGE_NOT_OFFERED' ? 'EXCHANGE_NOT_OFFERED_NO_RETURNS' : code

  const [result, setResult] = useState<SubmitResult | null>(null)
  const [sentEmail, setSentEmail] = useState<string | null>(null)

  const headingRef = useRef<HTMLHeadingElement>(null)
  const firstRender = useRef(true)

  useEffect(() => { applyDocumentLanguage(lang) }, [lang])
  // V281: the browser tab shows the store's title in the active language, else the page's own "Returns".
  const ownTitle = cleanPortalTitle(lang === 'ar' ? config?.titleAr : config?.titleEn)
  useEffect(() => { document.title = ownTitle || PAGE_TITLE }, [ownTitle])

  const loadConfig = useCallback(async () => {
    if (!slug) return
    setConfigState('loading')
    const res = await getConfig(slug)
    if (res.ok) {
      setConfig(res.data)
      setConfigState('ok')
    } else {
      setConfigState(res.failure === 'notFound' ? 'unavailable' : 'error')
    }
  }, [slug])

  useEffect(() => { loadConfig() }, [loadConfig])

  // Focus moves to the step heading on every step change (not on first load).
  useEffect(() => {
    if (firstRender.current) { firstRender.current = false; return }
    headingRef.current?.focus()
  }, [step])

  const colors = useMemo(() => palette(config?.brandColor), [config?.brandColor])
  // P1: the store's font, in both languages — only that family is ever loaded.
  const font = config ? portalFontOrDefault(config.font) : null
  useEffect(() => { if (font) loadPortalFont(font) }, [font])
  const rootStyle = {
    ...(font ? fontVars(font) : {}),
    '--brand': colors.brand,
    '--on-brand': colors.onBrand,
    '--accent-text': colors.accentText,
    '--accent-soft': colors.accentSoft,
  } as CSSProperties

  function toggleLanguage() {
    const next: PortalLang = lang === 'ar' ? 'en' : 'ar'
    saveLanguage(next)
    i18n.changeLanguage(next)
  }

  const store = config?.storeName ?? ''

  // ── P1 ────────────────────────────────────────────────────────────────────
  async function find(e: FormEvent) {
    e.preventDefault()
    if (!slug || finding) return
    // Both fields are required; an empty one is flagged locally and never sent (a blank
    // lookup would only count as a failed attempt against the per-order throttle).
    const noOrder = !orderNumber.trim(), noPhone = !phone.trim()
    if (noOrder || noPhone) {
      setMissing({ order: noOrder, phone: noPhone })
      ;(noOrder ? orderInputRef : phoneInputRef).current?.focus()
      return
    }
    if (busyUntil !== null && busyUntil > Date.now()) return
    setFinding(true)
    const res = await lookup(slug, orderNumber, phone)
    setFinding(false)
    if (res.ok) {
      setBusyUntil(null)
      setTooOldDate(null)
      setOrder(res.data)
      setSelections({})
      // V281: a store that doesn't take returns starts (and stays) in exchange mode.
      setMode(config?.refundsEnabled === false ? 'exchange' : 'refund')
      setExchangeLineId(null)
      setExchangeReason('')
      setExchangeTargetId(null)
      setSameItemChosen(false)
      setOtherTarget(null)
      setFallbackOk(true)
      setMultiPicks([])
      setMultiChoices({})
      setOpenChoice(null)
      setDecidedRef(null)
      setAdded(null)
      setAddBanner(null)
      // 2026-11-08: a guessed area (original delivery without a district) is pre-selected; the customer confirms it.
      setAreaId(res.data.pickup?.preselectedDistrictId ?? res.data.pickup?.suggestedDistrictId ?? '')
      setZoneFilter(true)
      setAddressSource('order')
      setCustomCityId('')
      setCustomAreaId('')
      setStreet('')
      setStreetTouched(false)
      setBuilding('')
      setFloor('')
      setApartment('')
      setLandmark('')
      setCustomDistricts(null)
      setStartBanner(null)
      setThrottledOrder(null)
      setSendBanner(null)
      setStep('items')
      return
    }
    if (res.failure === 'notFound') setStartBanner('notFound')
    else if (res.failure === 'throttled') { setStartBanner('throttled'); setThrottledOrder(orderNumber) }
    else if (res.failure === 'tooOld' && res.date) { setTooOldDate(res.date); setStartBanner('tooOld') }
    else if (res.failure === 'unavailable') setStartBanner('unavailable')
    else if (res.failure === 'busy') {
      const at = Date.now()
      setNow(at)
      setBusyUntil(at + (res.retryAfter ?? BUSY_DEFAULT_SECONDS) * 1000)
      setStartBanner('busy')
    }
    else setStartBanner('generic')
  }

  // ── P2 ────────────────────────────────────────────────────────────────────
  const selectedLines = order ? order.lines.filter(l => (selections[lineKey(l)]?.qty ?? 0) > 0) : []
  const selectedCount = selectedLines.reduce((n, l) => n + selections[lineKey(l)].qty, 0)
  const missingReason = selectedLines.some(l => !selections[lineKey(l)].reason)
  const canContinue = selectedLines.length > 0 && !missingReason

  function setQty(key: string, qty: number) {
    setSelections(s => ({ ...s, [key]: { qty, reason: s[key]?.reason ?? '' } }))
  }

  function setReason(key: string, reason: string) {
    setSelections(s => ({ ...s, [key]: { qty: s[key]?.qty ?? 0, reason } }))
  }

  // ── X1 / X2 (Step 5b) ─────────────────────────────────────────────────────
  // G4a / G4b: an order shipped with another courier — the store books the pickup (and, for an exchange, the
  // replacement's delivery) with that courier: no Bosta wording, no pickup-area choice (lookup sends no pickup).
  const otherCourier = order?.otherCourier ?? null
  // G4b fix: the lookup says exchangesOffered:false when the store offers exchanges, but not for this order.
  const exchangesOn = config?.exchangesEnabled === true && order?.exchangesOffered !== false
  // V281 — "Allow returns" off: no refund anywhere (no mode choice, no refund fallback); an order that can't be
  // exchanged online gets the contact-the-store screen, never a refund.
  const refundsOff = config?.refundsEnabled === false
  const exchangeMode = exchangesOn && mode === 'exchange'
  const exchangeLine = order?.lines.find(l => lineKey(l) === exchangeLineId) ?? null
  const exchangeTarget = exchangeLine?.exchangeOptions?.find(o => o.variantId === exchangeTargetId) ?? null
  // V248 — the same item again: offered only after a defect reason (the backend's ReplacementRule decides too).
  const replacementReasons = config?.replacementReasons ?? []
  const sameItemOffer = exchangeMode && replacementReasons.includes(exchangeReason) ? exchangeLine?.sameItem ?? null : null
  const replacementChosen = sameItemChosen && !!sameItemOffer?.inStock && !!exchangeLine

  // ── Merge exchange requests (multi-item exchange) ────────────────────────
  // Only when the lookup carries exchangeMaxItems; otherwise exchange mode is the single-item flow above, unchanged.
  const maxItems = order?.exchangeMaxItems ?? null
  const multi = exchangeMode && maxItems != null
  const openExchange: OpenExchange | null = multi ? order?.openExchange ?? null : null
  const addingTo = openExchange && openChoice === 'add' ? openExchange.reference : null
  const multiLimit = maxItems == null ? 0 : addingTo ? Math.max(1, maxItems - openExchange!.items.length) : maxItems
  const multiLines = order ? multiPicks.map(k => order.lines.find(l => lineKey(l) === k)).filter((l): l is LookupLine => l != null) : []
  const choiceOf = (l: LookupLine): MultiChoice =>
    multiChoices[lineKey(l)] ?? { reason: '', values: [], targetId: null, sameItem: false, other: null }
  const multiSameOffer = (l: LookupLine) => (replacementReasons.includes(choiceOf(l).reason) ? l.sameItem ?? null : null)
  /** The line's replacement variant, or null while none is chosen. */
  function multiReplacement(l: LookupLine): string | null {
    const c = choiceOf(l)
    if (c.sameItem && multiSameOffer(l)?.inStock) return l.variantId
    const target = c.targetId ? l.exchangeOptions?.find(o => o.variantId === c.targetId) : undefined
    return target?.variantId ?? c.other?.variantId ?? null
  }
  const multiSameCount = multiLines.filter(l => choiceOf(l).sameItem && multiSameOffer(l)?.inStock).length
  // The same item again and a swap never share one request (the backend refuses it) — nor a request being added to.
  const multiMixed = multiLines.length > 0 && (
    (multiSameCount > 0 && multiSameCount < multiLines.length)
    || (addingTo != null && (openExchange!.exchangeKind === 'replacement') !== (multiSameCount === multiLines.length)))
  const multiAllSame = multiLines.length > 0 && multiSameCount === multiLines.length
  const multiReady = multiLines.length > 0 && multiLines.every(l => multiReplacement(l) != null) && !multiMixed

  function setChoice(l: LookupLine, patch: Partial<MultiChoice>) {
    setMultiChoices(m => ({ ...m, [lineKey(l)]: { ...choiceOf(l), ...patch } }))
  }

  function toggleMulti(l: LookupLine) {
    const k = lineKey(l)
    if (multiPicks.includes(k)) {
      setMultiPicks(p => p.filter(x => x !== k))
      return
    }
    if (multiPicks.length >= multiLimit) return
    setMultiPicks(p => [...p, k])
    if (!multiChoices[k]) setChoice(l, { values: initialValues(l) })
  }

  function pickMultiValue(l: LookupLine, axis: number, value: string) {
    const next = [...(choiceOf(l).values.length ? choiceOf(l).values : initialValues(l))]
    next[axis] = value
    const option = findOption(l, next)
    setChoice(l, { values: next, targetId: option && option.inStock ? option.variantId : null, sameItem: false, other: null })
  }

  /** "Product · White / M → White / L" parts of one chosen line. */
  function multiSummary(l: LookupLine): { product: string; from: string; to: string } {
    const c = choiceOf(l)
    const target = c.targetId ? l.exchangeOptions?.find(o => o.variantId === c.targetId) : undefined
    return {
      product: l.productTitle,
      from: optionLabel(l.currentOptions, l.variantTitle),
      to: c.sameItem && multiSameOffer(l)?.inStock ? t('x3.replacement')
        : target ? optionLabel(target.options, target.title)
        : `${c.other?.productTitle ?? ''} · ${c.other?.title ?? ''}`,
    }
  }

  // P2: the refund-method step — asked when the store offers methods AND owes the customer: a refund, or an
  // exchange that leaves the customer owed money (never for the refund fallback alone, 2026-11-07). Then it's
  // required (the backend agrees).
  const offeredRefundMethods = (config?.refundMethods ?? []).filter(isRefundMethod)
  // F2 / F3 — the latest quote (declared here: an exchange that leaves the customer owed money asks how to pay them).
  const [feeQuote, setFeeQuote] = useState<{ key: string; quote: FeeQuote | null } | null>(null)
  const replacementId = replacementChosen ? exchangeLine!.variantId : exchangeTarget?.variantId ?? otherTarget?.variantId ?? null
  const owedNow = exchangeMode && Number(feeQuote?.quote?.customerOwed ?? 0) > 0
  const refundAsked = offeredRefundMethods.length > 0 && (!exchangeMode || owedNow)
  const chosenRefund = refundMethod && offeredRefundMethods.includes(refundMethod) ? refundMethod : null
  const refundFieldErrors = chosenRefund ? refundErrors(chosenRefund, refundFields) : {}
  const afterChoice: Step = refundAsked ? 'refund' : 'details'
  /** "Step n of total" — the refund step adds one when asked. */
  const stepLabel = (n: number) => t('p2.step', { step: n, total: addingTo ? 2 : (exchangeMode ? 3 : 2) + (refundAsked ? 1 : 0) })

  // P3: Continue waits for uploads in flight, and — when the store requires photos — for at least
  // one uploaded photo on every line being returned.
  const requirePhotos = config?.requirePhotos === true
  const photoLineKeys: string[] = exchangeMode
    ? (multi ? multiPicks : exchangeLine ? [lineKey(exchangeLine)] : [])
    : (order?.lines ?? []).filter(l => (selections[lineKey(l)]?.qty ?? 0) > 0).map(lineKey)
  const photosUploading = photoLineKeys.some(k => (linePhotos[k] ?? []).some(p => p.status === 'uploading'))
  const photosMissing = requirePhotos && photoLineKeys.some(k => !(linePhotos[k] ?? []).some(p => p.status === 'done'))
  const photosBlock = photosUploading || photosMissing
  const donePhotoIds = (k: string) => (linePhotos[k] ?? []).filter(p => p.status === 'done' && p.photoId).map(p => p.photoId!)

  function setTiles(k: string, fn: (tiles: PhotoTile[]) => PhotoTile[]) {
    setLinePhotos(m => ({ ...m, [k]: fn(m[k] ?? []) }))
  }

  async function startUpload(k: string, tileKey: string, blob: Blob) {
    if (!slug || !order) return
    setTiles(k, ts => ts.map(p => (p.key === tileKey ? { ...p, status: 'uploading', progress: 0 } : p)))
    try {
      const r = await uploadPhoto(slug, order.token, blob,
        f => setTiles(k, ts => ts.map(p => (p.key === tileKey ? { ...p, progress: f } : p)))).promise
      setTiles(k, ts => ts.map(p => (p.key === tileKey ? { ...p, status: 'done', progress: 1, photoId: r.photoId, blob: undefined } : p)))
    } catch (e) {
      const code = e instanceof PhotoPrepError ? e.code : 'failed'
      if (code === 'failed') {
        setTiles(k, ts => ts.map(p => (p.key === tileKey ? { ...p, status: 'failed' } : p)))
      } else {
        setTiles(k, ts => ts.filter(p => p.key !== tileKey))   // the server refused it: drop the tile
      }
      setPhotoErrors(m => ({ ...m, [k]: { code } }))
    }
  }

  async function pickPhotos(k: string, files: File[]) {
    setPhotoErrors(m => ({ ...m, [k]: null }))
    const room = MAX_PHOTOS_PER_LINE - (linePhotos[k]?.length ?? 0)
    const take = files.slice(0, Math.max(0, room))
    if (files.length > take.length) setPhotoErrors(m => ({ ...m, [k]: { code: 'tooMany', count: files.length - take.length } }))
    for (const file of take) {
      let prepared
      try {
        prepared = await preparePhoto(file)
      } catch (e) {
        const code = e instanceof PhotoPrepError ? e.code : 'unreadable'
        setPhotoErrors(m => ({ ...m, [k]: { code, name: file.name, size: `${(file.size / (1024 * 1024)).toFixed(1)} MB` } }))
        continue
      }
      const tileKey = `ph-${++photoSeq.current}`
      setTiles(k, ts => [...ts, { key: tileKey, dataUrl: prepared.dataUrl, status: 'uploading', progress: 0, blob: prepared.blob }])
      await startUpload(k, tileKey, prepared.blob)
    }
  }

  function retryPhoto(k: string, tileKey: string) {
    const tile = (linePhotos[k] ?? []).find(p => p.key === tileKey)
    if (!tile?.blob) return
    setPhotoErrors(m => ({ ...m, [k]: null }))
    startUpload(k, tileKey, tile.blob)
  }

  function removePhoto(k: string, tileKey: string) {
    setTiles(k, ts => ts.filter(p => p.key !== tileKey))
    setPhotoErrors(m => ({ ...m, [k]: null }))
  }

  const photoBlock = (line: LookupLine, qty: number) => (
    <LinePhotos
      lineId={lineKey(line)} title={line.productTitle} quantity={qty} required={requirePhotos}
      tiles={linePhotos[lineKey(line)] ?? []} error={photoErrors[lineKey(line)] ?? null}
      onPick={files => pickPhotos(lineKey(line), files)}
      onRemove={key => removePhoto(lineKey(line), key)}
      onRetry={key => retryPhoto(lineKey(line), key)}
    />
  )

  function continueFromRefund() {
    if (!chosenRefund) { setRefundMissing(true); return }
    if (Object.keys(refundErrors(chosenRefund, refundFields)).length > 0) { setRefundShowErrors(true); return }
    setStep('details')
  }

  function chooseExchangeLine(line: LookupLine) {
    setExchangeLineId(lineKey(line))
    setExchangeValues(initialValues(line))
    setExchangeTargetId(null)
    setSameItemChosen(false)
    setOtherTarget(null)
  }

  function pickValue(axis: number, value: string) {
    if (!exchangeLine) return
    const next = [...exchangeValues]
    next[axis] = value
    setExchangeValues(next)
    const option = findOption(exchangeLine, next)
    setExchangeTargetId(option && option.inStock ? option.variantId : null)
    setSameItemChosen(false)
    setOtherTarget(null)
  }

  // ── P3 ────────────────────────────────────────────────────────────────────
  const pickup = order?.pickup ?? null
  // Step 5c: an exchange courier delivers the new item and collects the old one in one visit, so
  // in exchange mode only districts that allow both are offered.
  const areaDistricts = pickup == null ? []
    : exchangeMode && pickup.exchangeDistrictIds
      ? pickup.districts.filter(d => pickup.exchangeDistrictIds!.includes(d.id))
      : pickup.districts
  // "Same address" (2026-11-07): Bosta needs a district on the pickup, so when the original delivery's district is
  // known and offered for this mode it is used as is — no city or area field at all. Only when it isn't known (or
  // can't be used, e.g. no drop-off there for an exchange) is the customer asked for the area (city fixed).
  const fixedArea = pickup?.preselectedDistrictId && areaDistricts.some(d => d.id === pickup.preselectedDistrictId)
    ? pickup.preselectedDistrictId : null
  const chosenArea = fixedArea ?? (areaDistricts.some(d => d.id === areaId) ? areaId : '')
  const areaMissing = pickup != null && !chosenArea
  // 2026-11-08: the area shown is our guess from the original address (not yet changed by the customer).
  const areaGuessed = !fixedArea && !!pickup?.suggestedDistrictId && chosenArea === pickup.suggestedDistrictId
  // ZONE_ONLY: the address names a zone with too many areas to pick one — show that zone's areas first.
  const zoneIds = pickup?.suggestedZoneDistrictIds
  const zoneDistricts = zoneIds ? areaDistricts.filter(d => zoneIds.includes(d.id)) : []
  const zoneFiltered = !fixedArea && zoneFilter && zoneDistricts.length > 0
  const pickerDistricts = zoneFiltered ? zoneDistricts : areaDistricts
  const zoneLabel = zoneDistricts.length > 0
    ? (lang === 'ar' ? zoneDistricts[0].zoneNameAr || zoneDistricts[0].zoneName : zoneDistricts[0].zoneName) : null

  // V117 — a different pickup address: offered only when lookup lists the cities.
  const cities = pickup?.cities ?? []
  const addressChoice = pickup != null && cities.length > 0
  const customChosen = addressChoice && addressSource === 'custom'
  const districtsKey = customChosen && customCityId ? `${customCityId}|${exchangeMode ? 'exchange' : 'refund'}` : null
  const loadedDistricts = customDistricts && customDistricts.key === districtsKey ? customDistricts : null

  useEffect(() => {
    if (!districtsKey || !slug || !order) return
    let live = true
    setCustomDistricts({ key: districtsKey, state: 'loading', districts: [] })
    getDistricts(slug, order.token, customCityId, exchangeMode).then(res => {
      if (!live) return
      if (res.ok) {
        setCustomDistricts({ key: districtsKey, state: 'ok', districts: res.data.districts })
      } else if (res.failure === 'unauthorized') {
        setOrder(null)
        setSelections({})
        setStartBanner('expired')
        setStep('start')
      } else {
        setCustomDistricts({ key: districtsKey, state: 'error', districts: [] })
      }
    })
    return () => { live = false }
    // customCityId and exchangeMode are both part of districtsKey.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [districtsKey, districtsAttempt, slug, order?.token])

  const customArea = loadedDistricts?.state === 'ok' && loadedDistricts.districts.some(d => d.id === customAreaId)
    ? customAreaId : ''
  const streetTrim = street.trim()
  const streetError: 'streetMissing' | 'streetShort' | null =
    !streetTrim ? 'streetMissing' : streetTrim.length < STREET_MIN ? 'streetShort' : null
  const customIncomplete = customChosen && (!customCityId || !customArea || streetError != null)
  const addressMissing = customChosen ? customIncomplete : areaMissing

  // Returns portal fees F2 — the items / mode / area part of the submission (no email, note, street or refund
  // details): what the fee depends on. Sent to /quote on the review step, and the base of the real submission.
  function choiceBody(): SubmitBody {
    // Merge exchange requests: a multi-item exchange — each line (quantity 1) carries its own replacement.
    if (multi) {
      return {
        mode: 'exchange' as const,
        lines: multiLines.map(l => ({
          ...lineRef(l), quantity: 1, reasonCode: choiceOf(l).reason,
          ...(donePhotoIds(lineKey(l)).length ? { photoIds: donePhotoIds(lineKey(l)) } : {}),
          replacementVariantId: multiReplacement(l) ?? undefined,
        })),
        refundFallbackOk: fallbackOk && !refundsOff,
      }
    }
    const linesPart: SubmitBody = exchangeMode && exchangeLine && replacementId
      ? {
          mode: 'exchange' as const,
          lines: [{ ...lineRef(exchangeLine), quantity: 1, reasonCode: exchangeReason,
            ...(donePhotoIds(lineKey(exchangeLine)).length ? { photoIds: donePhotoIds(lineKey(exchangeLine)) } : {}) }],
          replacementVariantId: replacementId,
          refundFallbackOk: fallbackOk && !refundsOff,
        }
      : {
          lines: selectedLines.map(l => ({
            ...lineRef(l), quantity: selections[lineKey(l)].qty, reasonCode: selections[lineKey(l)].reason,
            ...(donePhotoIds(lineKey(l)).length ? { photoIds: donePhotoIds(lineKey(l)) } : {}),
          })),
        }
    return linesPart
  }

  const feeApplies = !!order && (exchangeMode ? !!order.fees?.exchange || !!order.exchangePricing : !!order.fees?.refund)
  const quoteBody: SubmitBody | null = (step === 'details' || step === 'refund') && feeApplies && order
    ? { ...choiceBody(), ...(customChosen
        ? (customCityId ? { addressSource: 'custom' as const, cityId: customCityId, ...(customArea ? { districtId: customArea } : {}) } : {})
        : pickup && chosenArea ? { districtId: chosenArea } : {}) }
    : null
  const quoteKey = quoteBody ? JSON.stringify(quoteBody) : null
  useEffect(() => {
    if (!quoteKey || !slug || !order) return
    let live = true
    quote(slug, order.token, JSON.parse(quoteKey) as SubmitBody).then(q => { if (live) setFeeQuote({ key: quoteKey, quote: q }) })
    return () => { live = false }
    // quoteKey carries every input of the quote.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [quoteKey, slug, order?.token])
  const shownQuote = feeQuote && feeQuote.key === quoteKey ? feeQuote.quote : null

  /** "Nasr City, Cairo" — the delivery area when one is chosen, else just the city. */
  function samePlace(): string {
    if (!pickup) return ''
    const city = lang === 'ar' ? pickup.cityNameAr || pickup.cityName : pickup.cityName
    const area = areaDistricts.find(d => d.id === chosenArea)
    return area ? t('p3.place', { area: lang === 'ar' ? area.nameAr || area.name : area.name, city }) : city
  }

  async function send() {
    if (!slug || !order || sendingRef.current || addressMissing) return
    if (refundAsked && !chosenRefund) { setStep('refund'); return }
    const trimmedEmail = email.trim()
    if (trimmedEmail && (trimmedEmail.length > 254 || !EMAIL_RE.test(trimmedEmail))) {
      setEmailError(true)
      return
    }
    sendingRef.current = true
    setSending(true)
    setSendBanner(null)
    const res = await submit(slug, order.token, {
      ...choiceBody(),
      ...(refundAsked && chosenRefund
        ? { refundMethod: chosenRefund, ...(refundDetailsBody(chosenRefund, refundFields)
            ? { refundDetails: refundDetailsBody(chosenRefund, refundFields) } : {}) }
        : {}),
      ...(trimmedEmail ? { email: trimmedEmail } : {}),
      ...(note.trim() ? { note } : {}),
      ...(customChosen
        ? {
            addressSource: 'custom' as const,
            cityId: customCityId,
            districtId: customArea,
            firstLine: streetTrim,
            ...(landmark.trim() ? { secondLine: landmark.trim() } : {}),
            ...(building.trim() ? { buildingNumber: building.trim() } : {}),
            ...(floor.trim() ? { floor: floor.trim() } : {}),
            ...(apartment.trim() ? { apartment: apartment.trim() } : {}),
          }
        : pickup && chosenArea ? { districtId: chosenArea } : {}),
    })
    sendingRef.current = false
    setSending(false)
    if (res.ok) {
      setResult(res.data)
      setSentEmail(trimmedEmail || null)
      setStep('sent')
      return
    }
    if (res.failure === 'unauthorized' || res.failure === 'conflict') {
      setOrder(null)
      setSelections({})
      setStartBanner(res.failure === 'unauthorized' ? 'expired' : 'conflict')
      setStep('start')
      return
    }
    setRefusedCode(res.code ?? null)
    setSendBanner(res.failure === 'invalid' ? 'invalid' : res.failure === 'throttled' ? 'submitThrottled' : 'generic')
  }

  /** Merge exchange requests — the new item(s) go onto the customer's open exchange instead of a new request. */
  async function sendAdd() {
    if (!slug || !order || !addingTo || sendingRef.current || !multiReady) return
    sendingRef.current = true
    setSending(true)
    setAddBanner(null)
    const res = await addItems(slug, order.token, addingTo, { mode: 'exchange', lines: choiceBody().lines })
    sendingRef.current = false
    setSending(false)
    if (res.ok) {
      setAdded(res.data)
      setResult({ reference: res.data.reference, status: 'requested' })
      setSentEmail(null)
      setStep('sent')
      return
    }
    if (res.failure === 'decided') {
      // The store already handled that request: carry on as a NEW request with the same choices.
      setDecidedRef(addingTo)
      setOpenChoice('new')
      setStep(afterChoice)
      return
    }
    if (res.failure === 'unauthorized' || res.failure === 'conflict') {
      setOrder(null)
      setSelections({})
      setStartBanner(res.failure === 'unauthorized' ? 'expired' : 'conflict')
      setStep('start')
      return
    }
    setRefusedCode(res.code ?? null)
    setAddBanner(res.failure === 'invalid' ? 'invalid' : res.failure === 'throttled' ? 'submitThrottled' : 'generic')
  }

  // ── Render ────────────────────────────────────────────────────────────────
  const header = (onBack?: () => void) => (
    <Header
      onBack={onBack}
      config={configState === 'ok' ? config : null}
      onToggleLanguage={toggleLanguage}
    />
  )

  if (configState === 'unavailable') {
    return (
      <Shell style={rootStyle} header={header()}>
        <div className="pp-intro">
          <h1 className="pp-h1" tabIndex={-1}>{t('unavailable.title')}</h1>
          <p className="pp-lead">{t('unavailable.body')}</p>
        </div>
      </Shell>
    )
  }

  if (configState === 'error') {
    return (
      <Shell style={rootStyle} header={header()}>
        <div className="pp-banner pp-banner--error" role="alert"><p>{t('loadError.title')}</p></div>
        <button type="button" className="pp-btn pp-btn--primary" onClick={loadConfig}>{t('loadError.retry')}</button>
      </Shell>
    )
  }

  if (configState === 'loading' || !config) {
    return <Shell style={rootStyle} header={header()}><div aria-busy="true" className="pp-loading" /></Shell>
  }

  // Merge exchange requests — a multi-item exchange: several items, each with its own reason and (next step) its own
  // replacement; first, when the order has an open exchange, "add to RR-… or make a new request?".
  // V281 — returns off and this order can't be exchanged online (exchanges off / not offered for it / no line can be
  // exchanged), or the only replacement — the same item again — is sold out: contact the store, never a refund.
  if (order && refundsOff && (step === 'items' || step === 'variant')) {
    const noExchange = !exchangesOn
      || !order.lines.some(l => exchangeable(l) || replaceOnly(l, replacementReasons))
    const soldOut = step === 'variant' && !multi && !!exchangeLine && !exchangeable(exchangeLine)
      && !!sameItemOffer && !sameItemOffer.inStock
    if (noExchange || soldOut) {
      return (
        <Shell style={rootStyle} header={header(() => setStep(soldOut ? 'items' : 'start'))}>
          <div className="pp-intro" data-testid="contact-store" data-kind={soldOut ? 'soldOut' : 'noExchange'}>
            <h1 className="pp-h2" tabIndex={-1} ref={headingRef}>{t('contact.title', { store: '⁨' + store + '⁩' })}</h1>
            <p className="pp-lead">{t(soldOut ? 'contact.soldOut' : 'contact.noExchange', { store: '⁨' + store + '⁩' })}</p>
          </div>
          <button type="button" className="pp-btn pp-btn--secondary pp-btn--block" onClick={() => setStep('start')}>
            {t('contact.again')}
          </button>
        </Shell>
      )
    }
  }

  if (step === 'items' && order && multi) {
    const showLines = !openExchange || openChoice !== null
    const multiMissingReason = multiLines.some(l => !choiceOf(l).reason)
    const canContinueMulti = showLines && multiLines.length > 0 && !multiMissingReason && !photosBlock
    return (
      <Shell
        style={rootStyle}
        header={header(() => setStep('start'))}
        footer={showLines ? (
          <div className="pp-bar">
            {multiLines.length > 0 && photosBlock && (
              <div className="pp-bar__count" aria-live="polite">{photosUploading ? t('ph.barUploading') : t('ph.barMissing')}</div>
            )}
            <button type="button" className="pp-btn pp-btn--primary pp-btn--block" disabled={!canContinueMulti}
              onClick={() => setStep('variant')}>
              {t('p2.continue')}
            </button>
          </div>
        ) : undefined}
        hidePowered
      >
        <div className="pp-stephead">
          <div className="pp-eyebrow">{stepLabel(1)}</div>
          <h1 className="pp-h2" tabIndex={-1} ref={headingRef}>{t(refundsOff ? 'x1.titleExchangeOnly' : 'x1.title')}</h1>
          <div className="pp-muted">
            {t('p2.orderLine', { number: '⁨' + order.orderNumber + '⁩', date: shortDate(order.deliveredAt, lang) })}
          </div>
        </div>
        <CombinedNotes order={order} />
        {!refundsOff && <ModeChoice mode={mode} onChange={setMode} />}
        {openExchange && openChoice === null && (
          <section className="pp-card" data-testid="open-exchange" aria-labelledby="pp-open-title">
            <h2 className="pp-h3" id="pp-open-title">{t('open.title')}</h2>
            <p className="pp-small">
              <Trans t={t} i18nKey="open.body" values={{ reference: openExchange.reference, store }}
                components={{ x: <bdi dir="ltr" className="pp-mono" /> }} />
            </p>
            <ul className="pp-openitems">
              {openExchange.items.map((it, i) => (
                <li key={i} className="pp-item__sub" data-testid="open-exchange-item">
                  <bdi>{it.productTitle}{it.variantTitle ? ` · ${it.variantTitle}` : ''}</bdi>
                  {(it.replacementVariantTitle || it.replacementProductTitle) && (
                    <>{' → '}<bdi>{it.replacementProductTitle && it.replacementProductTitle !== it.productTitle
                      ? `${it.replacementProductTitle} · ${it.replacementVariantTitle ?? ''}` : it.replacementVariantTitle}</bdi></>
                  )}
                </li>
              ))}
            </ul>
            <p className="pp-small">{t('open.question')}</p>
            <div className="pp-openactions">
              <button type="button" className="pp-btn pp-btn--primary pp-btn--block" data-testid="open-exchange-add"
                onClick={() => { setOpenChoice('add'); setMultiPicks(p => p.slice(0, Math.max(1, (maxItems ?? 1) - openExchange.items.length))) }}>
                {t('open.add', { reference: openExchange.reference })}
              </button>
              <button type="button" className="pp-btn pp-btn--secondary pp-btn--block" data-testid="open-exchange-new"
                onClick={() => setOpenChoice('new')}>
                {t('open.new')}
              </button>
            </div>
          </section>
        )}
        {openExchange && openChoice === 'add' && (
          <p className="pp-small" data-testid="adding-to">
            <Trans t={t} i18nKey="open.adding" values={{ reference: openExchange.reference }}
              components={{ x: <bdi dir="ltr" className="pp-mono" /> }} />
            {' · '}
            <button type="button" className="pp-link" onClick={() => setOpenChoice('new')}>{t('open.newInstead')}</button>
          </p>
        )}
        {openExchange && openChoice === 'new' && !decidedRef && (
          <p className="pp-small">
            <button type="button" className="pp-link" onClick={() => setOpenChoice('add')}>
              {t('open.addInstead', { reference: openExchange.reference })}
            </button>
          </p>
        )}
        {showLines && (
          <fieldset className="pp-fieldset">
            <legend className="pp-label pp-legend">{t('x1.whichItems')}</legend>
            {order.lines.map(line => {
              const only = replaceOnly(line, replacementReasons)
              const can = exchangeable(line) || only
              const k = lineKey(line)
              const selected = multiPicks.includes(k)
              if (!can) {
                return (
                  <div key={k} className="pp-item pp-item--disabled" data-testid="exchange-line">
                    <Thumb src={line.imageUrl} muted />
                    <div className="pp-item__text">
                      <div className="pp-item__title"><bdi>{line.productTitle}</bdi></div>
                      <div className="pp-item__sub">
                        {line.variantTitle && <><bdi>{optionLabel(line.currentOptions, line.variantTitle)}</bdi> · </>}
                        {line.nonReturnable ? t('p2.cantReturn')
                          : line.returnableQuantity <= 0 ? t('p2.alreadyRequested') : t('x1.cantExchange')}
                      </div>
                    </div>
                  </div>
                )
              }
              const full = !selected && multiPicks.length >= multiLimit
              const reasonId = `pp-exchange-reason-${k}`
              return (
                <div key={k} className={'pp-item' + (selected ? ' pp-item--selected' : '')} data-testid="exchange-line">
                  <label className="pp-radioitem">
                    <input type="checkbox" checked={selected} disabled={full} onChange={() => toggleMulti(line)} />
                    <Thumb src={line.imageUrl} />
                    <span className="pp-item__text">
                      <span className="pp-item__title"><bdi>{line.productTitle}</bdi></span>
                      <span className="pp-item__sub"><bdi>{optionLabel(line.currentOptions, line.variantTitle)}</bdi></span>
                      {only && <span className="pp-item__sub" data-testid="replace-only-note">{t('x1.replaceOnlyReasons')}</span>}
                    </span>
                  </label>
                  {selected && (
                    <div className="pp-field">
                      <label htmlFor={reasonId} className="pp-label">{t('x1.reasonLabel')}</label>
                      <select
                        id={reasonId} className="pp-input" required aria-invalid={!choiceOf(line).reason}
                        value={choiceOf(line).reason}
                        onChange={e => setChoice(line, { reason: e.target.value, sameItem: false })}
                      >
                        <option value="" disabled>{t('p2.reasonPlaceholder')}</option>
                        {config.reasonCodes.filter(code => !only || replacementReasons.includes(code)).map(code => (
                          <option key={code} value={code}>{t(`reasons.${code}`, { defaultValue: code })}</option>
                        ))}
                      </select>
                    </div>
                  )}
                  {selected && photoBlock(line, 1)}
                </div>
              )
            })}
          </fieldset>
        )}
        {showLines && (
          <p className="pp-muted pp-small" data-testid="multi-limit">
            {multiPicks.length >= multiLimit ? t('x1.maxReached') : t('x1.upTo', { count: multiLimit })}
          </p>
        )}
      </Shell>
    )
  }

  if (step === 'variant' && order && multi && multiLines.length > 0) {
    return (
      <Shell
        style={rootStyle}
        header={header(() => setStep('items'))}
        footer={(
          <div className="pp-bar">
            <button type="button" className="pp-btn pp-btn--primary pp-btn--block" disabled={!multiReady || sending}
              aria-busy={sending} data-testid="multi-continue"
              onClick={() => (addingTo ? sendAdd() : setStep(afterChoice))}>
              {addingTo ? (sending ? t('open.sending') : t('open.send', { reference: addingTo })) : t('p2.continue')}
            </button>
          </div>
        )}
        hidePowered
      >
        <div className="pp-stephead">
          <div className="pp-eyebrow">{stepLabel(2)}</div>
          <h1 className="pp-h2" tabIndex={-1} ref={headingRef}>{t('x2.multiTitle')}</h1>
        </div>
        {multiLines.map((line, i) => {
          const k = lineKey(line)
          const c = choiceOf(line)
          const offer = multiSameOffer(line)
          const chosenSame = c.sameItem && !!offer?.inStock
          const target = c.targetId ? line.exchangeOptions?.find(o => o.variantId === c.targetId) ?? null : null
          const uid = `-${i}`
          return (
            <section key={k} className="pp-multiitem" data-testid="multi-item" aria-labelledby={`pp-multi-${i}`}>
              <div className="pp-eyebrow" id={`pp-multi-${i}`}>{t('x2.itemOf', { n: i + 1, total: multiLines.length })}</div>
              <section className="pp-card" data-testid="exchange-have">
                <div className="pp-item__head">
                  <Thumb src={line.imageUrl} small />
                  <div className="pp-item__text">
                    <div className="pp-item__title"><bdi>{line.productTitle}</bdi></div>
                    <div className="pp-item__sub">
                      {t('x2.youHave', { variant: '' })}<bdi>{optionLabel(line.currentOptions, line.variantTitle)}</bdi>
                    </div>
                  </div>
                </div>
              </section>
              {offer && (
                <SameItemChoice line={line} inStock={offer.inStock} chosen={chosenSame} uid={uid} noRefund={refundsOff}
                  onChoose={() => setChoice(line, { sameItem: true, targetId: null, other: null })} />
              )}
              {offer && exchangeable(line) && <h2 className="pp-label pp-legend">{t('x2.orAnother')}</h2>}
              {exchangeable(line) && (
                <VariantPicker line={line} values={c.values.length ? c.values : initialValues(line)} targetId={c.targetId} uid={uid}
                  onPickValue={(axis, value) => pickMultiValue(line, axis, value)}
                  onPickOption={o => setChoice(line, { targetId: o.variantId, sameItem: false, other: null })} />
              )}
              {target && (
                <section className="pp-card" data-testid="exchange-summary">
                  <div className="pp-item__title pp-item__title--sm">
                    <bdi>{line.productTitle} · {optionLabel(target.options, target.title)}</bdi>
                  </div>
                  {!order.exchangePricing || order.exchangePricing.freeVariantSwaps ? (
                    <div className="pp-success-text pp-small">{t('x2.inStockSamePrice')}</div>
                  ) : (
                    <div className="pp-success-text pp-small">
                      {target.price != null ? t('x2.inStockPrice', { price: portalMoney(target.price, lang) }) : t('x2.inStock')}
                      {' · '}{t('x2.differenceLater')}
                    </div>
                  )}
                </section>
              )}
              {order.exchangePricing?.anyProduct && slug && (
                <OtherProducts slug={slug} token={order.token} line={line} lang={lang} selectedId={c.other?.variantId ?? null} uid={uid}
                  onPick={other => setChoice(line, { other, targetId: null, sameItem: false })} />
              )}
              {c.other && (
                <section className="pp-card" data-testid="exchange-summary-other">
                  <div className="pp-item__title pp-item__title--sm"><bdi>{c.other.productTitle} · {c.other.title}</bdi></div>
                  <div className="pp-success-text pp-small">
                    {t('x2.inStockPrice', { price: portalMoney(c.other.price, lang) })}{' · '}{t('x2.differenceLater')}
                  </div>
                </section>
              )}
            </section>
          )
        })}
        {multiMixed && (
          <div className="pp-banner pp-banner--warn" role="alert" data-testid="multi-mixed"><p>{t('x2.mixedKinds')}</p></div>
        )}
        {!addingTo && !refundsOff && (
          <label className="pp-check">
            <input type="checkbox" checked={fallbackOk} onChange={e => setFallbackOk(e.target.checked)} />
            <span>{t('x2.fallback')}</span>
          </label>
        )}
        {addBanner && (
          <div className="pp-banner pp-banner--error" role="alert" data-testid="add-banner">
            <p>{bannerText(addBanner)}</p>
          </div>
        )}
      </Shell>
    )
  }

  if (step === 'items' && order && exchangeMode) {
    const canContinueExchange = exchangeLine != null && !!exchangeReason && !photosBlock
    return (
      <Shell
        style={rootStyle}
        header={header(() => setStep('start'))}
        footer={(
          <div className="pp-bar">
            {exchangeLine && photosBlock && (
              <div className="pp-bar__count" aria-live="polite">{photosUploading ? t('ph.barUploading') : t('ph.barMissing')}</div>
            )}
            <button type="button" className="pp-btn pp-btn--primary pp-btn--block" disabled={!canContinueExchange}
              onClick={() => setStep('variant')}>
              {t('p2.continue')}
            </button>
          </div>
        )}
        hidePowered
      >
        <div className="pp-stephead">
          <div className="pp-eyebrow">{stepLabel(1)}</div>
          <h1 className="pp-h2" tabIndex={-1} ref={headingRef}>{t(refundsOff ? 'x1.titleExchangeOnly' : 'x1.title')}</h1>
          <div className="pp-muted">
            {t('p2.orderLine', { number: '⁨' + order.orderNumber + '⁩', date: shortDate(order.deliveredAt, lang) })}
          </div>
        </div>
        <CombinedNotes order={order} />
        {!refundsOff && <ModeChoice mode={mode} onChange={setMode} />}
        <fieldset className="pp-fieldset">
          <legend className="pp-label pp-legend">{t('x1.whichItem')}</legend>
          {order.lines.map(line => {
            const only = replaceOnly(line, replacementReasons)
            const can = exchangeable(line) || only
            const selected = exchangeLineId === lineKey(line)
            if (!can) {
              return (
                <div key={lineKey(line)} className="pp-item pp-item--disabled" data-testid="exchange-line">
                  <Thumb src={line.imageUrl} muted />
                  <div className="pp-item__text">
                    <div className="pp-item__title"><bdi>{line.productTitle}</bdi></div>
                    <div className="pp-item__sub">
                      {line.variantTitle && <><bdi>{optionLabel(line.currentOptions, line.variantTitle)}</bdi> · </>}
                      {line.nonReturnable ? t('p2.cantReturn')
                        : line.returnableQuantity <= 0 ? t('p2.alreadyRequested') : t('x1.cantExchange')}
                    </div>
                  </div>
                </div>
              )
            }
            return (
              <div key={lineKey(line)} className={'pp-item' + (selected ? ' pp-item--selected' : '')} data-testid="exchange-line">
                <label className="pp-radioitem">
                  <input type="radio" name="pp-exchange-item" checked={selected} onChange={() => chooseExchangeLine(line)} />
                  <Thumb src={line.imageUrl} />
                  <span className="pp-item__text">
                    <span className="pp-item__title"><bdi>{line.productTitle}</bdi></span>
                    <span className="pp-item__sub"><bdi>{optionLabel(line.currentOptions, line.variantTitle)}</bdi></span>
                    {only && <span className="pp-item__sub" data-testid="replace-only-note">{t('x1.replaceOnlyReasons')}</span>}
                  </span>
                </label>
                {selected && (
                  <div className="pp-field">
                    <label htmlFor="pp-exchange-reason" className="pp-label">{t('x1.reasonLabel')}</label>
                    <select
                      id="pp-exchange-reason" className="pp-input" required aria-invalid={!exchangeReason}
                      value={exchangeReason} onChange={e => setExchangeReason(e.target.value)}
                    >
                      <option value="" disabled>{t('p2.reasonPlaceholder')}</option>
                      {config.reasonCodes.filter(code => !only || replacementReasons.includes(code)).map(code => (
                        <option key={code} value={code}>{t(`reasons.${code}`, { defaultValue: code })}</option>
                      ))}
                    </select>
                  </div>
                )}
                {selected && photoBlock(line, 1)}
              </div>
            )
          })}
        </fieldset>
        <p className="pp-muted pp-small">{t('x1.oneItem')}</p>
      </Shell>
    )
  }

  if (step === 'variant' && order && exchangeMode && exchangeLine) {
    return (
      <Shell
        style={rootStyle}
        header={header(() => setStep('items'))}
        footer={(
          <div className="pp-bar">
            <button type="button" className="pp-btn pp-btn--primary pp-btn--block" disabled={!replacementId}
              onClick={() => setStep(afterChoice)}>
              {t('p2.continue')}
            </button>
          </div>
        )}
        hidePowered
      >
        <div className="pp-stephead">
          <div className="pp-eyebrow">{stepLabel(2)}</div>
          <h1 className="pp-h2" tabIndex={-1} ref={headingRef}>
            {t(exchangeable(exchangeLine) ? 'x2.title' : 'x2.replaceTitle')}
          </h1>
        </div>
        <section className="pp-card" data-testid="exchange-have">
          <div className="pp-item__head">
            <Thumb src={exchangeLine.imageUrl} small />
            <div className="pp-item__text">
              <div className="pp-item__title"><bdi>{exchangeLine.productTitle}</bdi></div>
              <div className="pp-item__sub">
                {t('x2.youHave', { variant: '' })}<bdi>{optionLabel(exchangeLine.currentOptions, exchangeLine.variantTitle)}</bdi>
              </div>
            </div>
          </div>
        </section>
        {sameItemOffer && (
          <SameItemChoice line={exchangeLine} inStock={sameItemOffer.inStock} chosen={replacementChosen} noRefund={refundsOff}
            onChoose={() => { setSameItemChosen(true); setExchangeTargetId(null); setOtherTarget(null) }} />
        )}
        {sameItemOffer && exchangeable(exchangeLine) && <h2 className="pp-label pp-legend" data-testid="or-another">{t('x2.orAnother')}</h2>}
        {exchangeable(exchangeLine) && (
          <VariantPicker line={exchangeLine} values={exchangeValues} targetId={exchangeTargetId}
            onPickValue={pickValue} onPickOption={o => { setExchangeTargetId(o.variantId); setSameItemChosen(false); setOtherTarget(null) }} />
        )}
        {exchangeTarget && (
          <section className="pp-card" data-testid="exchange-summary">
            <div className="pp-item__title pp-item__title--sm">
              <bdi>{exchangeLine.productTitle} · {optionLabel(exchangeTarget.options, exchangeTarget.title)}</bdi>
            </div>
            {/* F3: "same price" is promised only while same-product swaps are free (today's copy). */}
            {!order.exchangePricing || order.exchangePricing.freeVariantSwaps ? (
              <div className="pp-success-text pp-small">{t('x2.inStockSamePrice')}</div>
            ) : (
              <div className="pp-success-text pp-small" data-testid="exchange-summary-price">
                {exchangeTarget.price != null ? t('x2.inStockPrice', { price: portalMoney(exchangeTarget.price, lang) }) : t('x2.inStock')}
                {' · '}{t('x2.differenceLater')}
              </div>
            )}
          </section>
        )}
        {order.exchangePricing?.anyProduct && slug && (
          <OtherProducts slug={slug} token={order.token} line={exchangeLine} lang={lang} selectedId={otherTarget?.variantId ?? null}
            onPick={target => { setOtherTarget(target); setExchangeTargetId(null); setSameItemChosen(false) }} />
        )}
        {otherTarget && (
          <section className="pp-card" data-testid="exchange-summary-other">
            <div className="pp-item__title pp-item__title--sm"><bdi>{otherTarget.productTitle} · {otherTarget.title}</bdi></div>
            <div className="pp-success-text pp-small">
              {t('x2.inStockPrice', { price: portalMoney(otherTarget.price, lang) })}{' · '}{t('x2.differenceLater')}
            </div>
          </section>
        )}
        {!refundsOff && (
          <label className="pp-check">
            <input type="checkbox" checked={fallbackOk} onChange={e => setFallbackOk(e.target.checked)} />
            <span>{t('x2.fallback')}</span>
          </label>
        )}
      </Shell>
    )
  }

  if (step === 'items' && order) {
    return (
      <Shell
        style={rootStyle}
        header={header(() => setStep('start'))}
        footer={(
          <div className="pp-bar">
            <div className="pp-bar__count" aria-live="polite">
              {selectedCount > 0
                ? (missingReason ? t('p2.reasonMissing')
                  : photosUploading ? t('ph.barUploading') : photosMissing ? t('ph.barMissing')
                    : t('p2.selected', { count: selectedCount }))
                : t('p2.noneSelected')}
            </div>
            <button type="button" className="pp-btn pp-btn--primary" disabled={!canContinue || photosBlock} onClick={() => setStep(afterChoice)}>
              {t('p2.continue')}
            </button>
          </div>
        )}
        hidePowered
      >
        <div className="pp-stephead">
          <div className="pp-eyebrow">{stepLabel(1)}</div>
          <h1 className="pp-h2" tabIndex={-1} ref={headingRef}>{t(exchangesOn ? 'x1.title' : 'p2.title')}</h1>
          <div className="pp-muted">
            {t('p2.orderLine', { number: '⁨' + order.orderNumber + '⁩', date: shortDate(order.deliveredAt, lang) })}
          </div>
        </div>
        <CombinedNotes order={order} />
        {exchangesOn && <ModeChoice mode={mode} onChange={setMode} />}
        {order.lines.map(line => {
          const sel = selections[lineKey(line)] ?? { qty: 0, reason: '' }
          const disabled = line.nonReturnable || line.returnableQuantity <= 0
          const reasonId = `reason-${lineKey(line)}`
          if (disabled) {
            return (
              <section key={lineKey(line)} className="pp-item pp-item--disabled" data-testid="portal-line">
                <Thumb src={line.imageUrl} muted />
                <div className="pp-item__text">
                  <div className="pp-item__title"><bdi>{line.productTitle}</bdi></div>
                  <div className="pp-item__sub">
                    {line.variantTitle && <><bdi>{line.variantTitle}</bdi> · </>}
                    {line.nonReturnable ? t('p2.cantReturn') : t('p2.alreadyRequested')}
                  </div>
                </div>
              </section>
            )
          }
          return (
            <section key={lineKey(line)} className={'pp-item' + (sel.qty > 0 ? ' pp-item--selected' : '')} data-testid="portal-line">
              <div className="pp-item__head">
                <Thumb src={line.imageUrl} />
                <div className="pp-item__text">
                  <div className="pp-item__title"><bdi>{line.productTitle}</bdi></div>
                  {line.variantTitle && <div className="pp-item__sub"><bdi>{line.variantTitle}</bdi></div>}
                </div>
              </div>
              <div className="pp-qty" role="group" aria-label={`${t('p2.quantity')} — ${line.productTitle}`}>
                <div className="pp-qty__label">{t('p2.quantity')}</div>
                <button
                  type="button" className="pp-stepbtn" aria-label={t('p2.decrease')}
                  disabled={sel.qty <= 0} onClick={() => setQty(lineKey(line), sel.qty - 1)}
                >−</button>
                <div className="pp-qty__value" aria-live="polite">{sel.qty}</div>
                <button
                  type="button" className="pp-stepbtn" aria-label={t('p2.increase')}
                  disabled={sel.qty >= line.returnableQuantity} onClick={() => setQty(lineKey(line), sel.qty + 1)}
                >+</button>
                <div className="pp-muted pp-qty__of">{t('p2.of', { count: line.returnableQuantity })}</div>
              </div>
              {sel.qty > 0 && (
                <div className="pp-field">
                  <label htmlFor={reasonId} className="pp-label">{t('p2.reasonLabel')}</label>
                  <select
                    id={reasonId} className="pp-input" required
                    aria-invalid={!sel.reason}
                    value={sel.reason}
                    onChange={e => setReason(lineKey(line), e.target.value)}
                  >
                    <option value="" disabled>{t('p2.reasonPlaceholder')}</option>
                    {config.reasonCodes.map(code => (
                      <option key={code} value={code}>{t(`reasons.${code}`, { defaultValue: code })}</option>
                    ))}
                  </select>
                </div>
              )}
              {sel.qty > 0 && photoBlock(line, sel.qty)}
            </section>
          )
        })}
      </Shell>
    )
  }

  if (step === 'refund' && order && refundAsked) {
    const store = config?.storeName ?? ''
    const err = (k: keyof RefundFields) => {
      const e = refundShowErrors ? refundFieldErrors[k] : undefined
      return e ? <p className="pp-fielderror" role="alert" id={`rf-${k}-error`}>{t(`rf.errors.${e}`)}</p> : null
    }
    const field = (k: Exclude<keyof RefundFields, 'provider'>, label: string, opts: { hint?: string; ltr?: boolean; mode?: 'tel' | 'email' | 'text' } = {}) => (
      <div className="pp-field">
        <label className="pp-label" htmlFor={`rf-${k}`}>{label}</label>
        <input
          id={`rf-${k}`} className="pp-input" value={refundFields[k]} dir={opts.ltr ? 'ltr' : undefined}
          inputMode={opts.mode === 'tel' ? 'tel' : opts.mode === 'email' ? 'email' : undefined}
          autoComplete="off" spellCheck={false}
          aria-invalid={refundShowErrors && !!refundFieldErrors[k]}
          aria-describedby={refundShowErrors && refundFieldErrors[k] ? `rf-${k}-error` : opts.hint ? `rf-${k}-hint` : undefined}
          onChange={e => setRefundFields(f => ({ ...f, [k]: e.target.value }))}
        />
        {opts.hint && !(refundShowErrors && refundFieldErrors[k]) && <p className="pp-hint" id={`rf-${k}-hint`}>{opts.hint}</p>}
        {err(k)}
      </div>
    )
    return (
      <Shell
        style={rootStyle}
        header={header(() => setStep(exchangeMode ? 'variant' : 'items'))}
        footer={(
          <div className="pp-bar">
            <button type="button" className="pp-btn pp-btn--primary pp-btn--block" onClick={continueFromRefund}>
              {t('p2.continue')}
            </button>
          </div>
        )}
        hidePowered
      >
        <div className="pp-stephead">
          <div className="pp-eyebrow">{stepLabel(exchangeMode ? 3 : 2)}</div>
          {/* F3: an exchange that leaves the customer owed money asks how to pay them back. */}
          <h1 className="pp-h2" tabIndex={-1} ref={headingRef}>
            {t(owedNow ? 'rf.titleOwed' : 'rf.title')}
          </h1>
          <p className="pp-lead">
            {owedNow
              ? t('rf.leadOwed', { store, amount: portalMoney(feeQuote?.quote?.customerOwed ?? '0', lang) })
              : t('rf.lead', { store })}
          </p>
        </div>
        <fieldset className="pp-methods" data-testid="refund-methods">
          <legend className="pp-visually-hidden">{t('rf.legend')}</legend>
          {offeredRefundMethods.map(m => {
            const on = chosenRefund === m
            return (
              <div key={m} className={'pp-method' + (on ? ' pp-method--on' : '')}>
                <label className="pp-method__head">
                  <input type="radio" name="pp-refund" className="pp-method__radio" checked={on}
                    onChange={() => { setRefundMethod(m); setRefundMissing(false); setRefundShowErrors(false) }} />
                  <span className="pp-method__ico" aria-hidden="true">{REFUND_ICON[m]}</span>
                  <span>
                    <span className="pp-method__t">{t(`rf.methods.${m}.title`)}</span>
                    <span className="pp-method__s">{t(`rf.methods.${m}.sub`)}</span>
                  </span>
                </label>
                {on && m === 'bank_transfer' && (
                  <div className="pp-method__body">
                    {field('holderName', t('rf.holderName'))}
                    {field('bankName', t('rf.bankName'))}
                    {field('account', t('rf.account'), { hint: t('rf.accountHint'), ltr: true })}
                  </div>
                )}
                {on && m === 'instapay' && (
                  <div className="pp-method__body">
                    {field('instapay', t('rf.instapay'), { hint: t('rf.instapayHint'), ltr: true, mode: 'email' })}
                  </div>
                )}
                {on && m === 'wallet' && (
                  <div className="pp-method__body">
                    <fieldset className="pp-fieldset">
                      <legend className="pp-label pp-legend">{t('rf.provider')}</legend>
                      <div className="pp-chips">
                        {WALLET_PROVIDERS.map(p => (
                          <label key={p} className={'pp-chip' + (refundFields.provider === p ? ' pp-chip--selected' : '')}>
                            <input type="radio" name="pp-wallet" checked={refundFields.provider === p}
                              onChange={() => setRefundFields(f => ({ ...f, provider: p }))} />
                            <span><bdi>{t(`rf.providers.${p}`)}</bdi></span>
                          </label>
                        ))}
                      </div>
                      {err('provider')}
                    </fieldset>
                    {field('walletNumber', t('rf.walletNumber'), { ltr: true, mode: 'tel' })}
                  </div>
                )}
              </div>
            )
          })}
        </fieldset>
        {refundMissing && <p className="pp-fielderror" role="alert">{t('rf.chooseMethod')}</p>}
        <div className="pp-note pp-note--privacy">
          <svg className="pp-note__icon" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
            <rect x="4" y="11" width="16" height="10" rx="2" /><path d="M8 11V7a4 4 0 0 1 8 0v4" />
          </svg>
          <p>{t('rf.privacy', { store })}</p>
        </div>
      </Shell>
    )
  }

  if (step === 'details' && order) {
    return (
      <Shell style={rootStyle} header={header(() => setStep(refundAsked ? 'refund' : exchangeMode ? 'variant' : 'items'))}>
        <div className="pp-stephead">
          <div className="pp-eyebrow">{stepLabel((exchangeMode ? 3 : 2) + (refundAsked ? 1 : 0))}</div>
          <h1 className="pp-h2" tabIndex={-1} ref={headingRef}>{t('p3.title')}</h1>
        </div>

        {decidedRef && (
          <div className="pp-banner pp-banner--warn" role="status" data-testid="decided-banner">
            <p>
              <Trans t={t} i18nKey="open.decided" values={{ reference: decidedRef, store }}
                components={{ x: <bdi dir="ltr" className="pp-mono" /> }} />
            </p>
          </div>
        )}
        {multi ? (
          <section className="pp-card">
            <div className="pp-card__head">
              <div className="pp-eyebrow">{t(multiAllSame ? 'x3.replacing' : 'x3.exchanging')}</div>
              <button type="button" className="pp-link" onClick={() => setStep('variant')}>{t('p3.edit')}</button>
            </div>
            {multiLines.map(l => {
              const sum = multiSummary(l)
              return (
                <div key={lineKey(l)} className="pp-item__head" data-testid="summary-line">
                  <Thumb src={l.imageUrl} small />
                  <div className="pp-item__text">
                    <div className="pp-item__title pp-item__title--sm">
                      <bdi>{sum.product} · {sum.from}</bdi>{' → '}<bdi>{sum.to}</bdi>
                    </div>
                    <div className="pp-item__sub">{t(`reasons.${choiceOf(l).reason}`)}</div>
                  </div>
                </div>
              )
            })}
          </section>
        ) : exchangeMode && exchangeLine && replacementId ? (
          <section className="pp-card">
            <div className="pp-card__head">
              <div className="pp-eyebrow">{t(replacementChosen ? 'x3.replacing' : 'x3.exchanging')}</div>
              <button type="button" className="pp-link" onClick={() => setStep('variant')}>{t('p3.edit')}</button>
            </div>
            <div className="pp-item__head" data-testid="summary-line">
              <Thumb src={exchangeLine.imageUrl} small />
              <div className="pp-item__text">
                <div className="pp-item__title pp-item__title--sm">
                  <bdi>{exchangeLine.productTitle} · {optionLabel(exchangeLine.currentOptions, exchangeLine.variantTitle)}</bdi>
                  {' → '}<bdi>{replacementChosen ? t('x3.replacement')
                    : exchangeTarget ? optionLabel(exchangeTarget.options, exchangeTarget.title)
                    : `${otherTarget?.productTitle ?? ''} · ${otherTarget?.title ?? ''}`}</bdi>
                </div>
                <div className="pp-item__sub">{t(`reasons.${exchangeReason}`)}</div>
              </div>
            </div>
          </section>
        ) : (
        <section className="pp-card">
          <div className="pp-card__head">
            <div className="pp-eyebrow">{t('p3.returning')}</div>
            <button type="button" className="pp-link" onClick={() => setStep('items')}>{t('p3.edit')}</button>
          </div>
          {selectedLines.map(l => (
            <div key={lineKey(l)} className="pp-item__head" data-testid="summary-line">
              <Thumb src={l.imageUrl} small />
              <div className="pp-item__text">
                <div className="pp-item__title pp-item__title--sm">
                  <bdi>{l.productTitle}{l.variantTitle && ` · ${l.variantTitle}`}</bdi>
                </div>
                <div className="pp-item__sub">
                  {t('p3.lineQty', { count: selections[lineKey(l)].qty, reason: t(`reasons.${selections[lineKey(l)].reason}`) })}
                </div>
              </div>
            </div>
          ))}
        </section>
        )}
        {refundAsked && chosenRefund && (
          <section className="pp-card" data-testid="refund-summary">
            <div className="pp-card__head">
              <div className="pp-eyebrow">{t('rf.summaryLabel')}</div>
              <button type="button" className="pp-link" onClick={() => setStep('refund')}>{t('p3.edit')}</button>
            </div>
            <div className="pp-item__title pp-item__title--sm">
              {t('rf.summary')} {t(`rf.methods.${chosenRefund}.title`)}
              {refundHint(chosenRefund, refundFields) && <> · <bdi dir="ltr">{refundHint(chosenRefund, refundFields)}</bdi></>}
            </div>
          </section>
        )}

        <section className="pp-card">
          <div className="pp-eyebrow">{t('p3.pickup')}</div>
          <p className="pp-muted pp-small">
            {t(customChosen
              ? (exchangeMode ? ((multi ? multiAllSame : replacementChosen) ? 'p3.pickupTextReplacementCustom' : 'p3.pickupTextExchangeCustom') : 'p3.pickupTextCustom')
              : exchangeMode ? ((multi ? multiAllSame : replacementChosen)
                ? (otherCourier ? 'p3.pickupTextReplacementOther' : 'p3.pickupTextReplacement')
                : (otherCourier ? 'p3.pickupTextExchangeOther' : 'p3.pickupTextExchange'))
              : otherCourier ? (otherCourier.carrierName ? 'p3.pickupTextOther' : 'p3.pickupText')
              : config.pickupBooking || pickup ? 'p3.pickupTextBooking' : 'p3.pickupText',
              { carrier: otherCourier?.carrierName ?? '', store })}
          </p>
          {pickup && addressChoice && (
            <fieldset className="pp-fieldset pp-addresschoice" data-testid="address-choice">
              <legend className="pp-label pp-legend">{t('p3.addressLegend')}</legend>
              <label className="pp-check">
                <input type="radio" name="pp-address" checked={addressSource === 'order'} onChange={() => setAddressSource('order')} />
                <span>{t('p3.addressSame', { place: samePlace() })}</span>
              </label>
              <label className="pp-check">
                <input type="radio" name="pp-address" checked={addressSource === 'custom'} onChange={() => setAddressSource('custom')} />
                <span>{t('p3.addressDifferent')}</span>
              </label>
            </fieldset>
          )}
          {customChosen && (
            <div className="pp-address" data-testid="custom-address">
              <div className="pp-field">
                <label htmlFor="pp-gov" className="pp-label">{t('p3.governorateLabel')}</label>
                <select
                  id="pp-gov" className="pp-input" required aria-invalid={!customCityId}
                  value={customCityId}
                  onChange={e => { setCustomCityId(e.target.value); setCustomAreaId('') }}
                >
                  <option value="" disabled>{t('p3.governoratePlaceholder')}</option>
                  {cities.map(c => (
                    <option key={c.id} value={c.id}>{lang === 'ar' ? c.nameAr || c.name : c.name}</option>
                  ))}
                </select>
              </div>
              <div className="pp-field">
                <label htmlFor="pp-custom-area" className="pp-label">{t('p3.areaLabel')}</label>
                <select
                  id="pp-custom-area" className="pp-input" required
                  aria-invalid={!!customCityId && !customArea}
                  aria-busy={loadedDistricts?.state === 'loading'}
                  disabled={!customCityId || loadedDistricts?.state !== 'ok' || loadedDistricts.districts.length === 0}
                  value={customArea}
                  onChange={e => setCustomAreaId(e.target.value)}
                >
                  <option value="" disabled>
                    {!customCityId ? t('p3.areaChooseGovernorate')
                      : loadedDistricts?.state === 'ok' ? t('p3.areaPlaceholder') : t('p3.areaLoading')}
                  </option>
                  {loadedDistricts?.state === 'ok' && groupByZone(loadedDistricts.districts, lang).map(g => {
                    const options = g.districts.map(d => (
                      <option key={d.id} value={d.id}>{lang === 'ar' ? d.nameAr || d.name : d.name}</option>
                    ))
                    return g.zone ? <optgroup key={g.zone} label={g.zone}>{options}</optgroup> : options
                  })}
                </select>
                {loadedDistricts?.state === 'error' && (
                  <p className="pp-fielderror" role="alert">
                    {t('p3.areaLoadError')}{' '}
                    <button type="button" className="pp-inlinelink" onClick={() => setDistrictsAttempt(n => n + 1)}>
                      {t('p3.areaRetry')}
                    </button>
                  </p>
                )}
                {loadedDistricts?.state === 'ok' && loadedDistricts.districts.length === 0 && (
                  <p className="pp-fielderror" role="alert">{t('p3.areaNone')}</p>
                )}
              </div>
              <div className="pp-field">
                <label htmlFor="pp-street" className="pp-label">{t('p3.streetLabel')}</label>
                <input
                  id="pp-street" className="pp-input" type="text" autoComplete="address-line1" dir="auto" required
                  maxLength={LINE_MAX} placeholder={t('p3.streetPlaceholder')}
                  aria-invalid={streetTouched && streetError != null}
                  aria-describedby={streetTouched && streetError ? 'pp-street-error' : undefined}
                  value={street} onChange={e => setStreet(e.target.value)} onBlur={() => setStreetTouched(true)}
                />
                {streetTouched && streetError && (
                  <p id="pp-street-error" className="pp-fielderror">{t(`p3.${streetError}`)}</p>
                )}
              </div>
              <div className="pp-row3">
                <ShortField id="pp-building" label={t('p3.buildingLabel')} value={building} onChange={setBuilding} />
                <ShortField id="pp-floor" label={t('p3.floorLabel')} value={floor} onChange={setFloor} />
                <ShortField id="pp-apartment" label={t('p3.apartmentLabel')} value={apartment} onChange={setApartment} />
              </div>
              <div className="pp-field">
                <label htmlFor="pp-landmark" className="pp-label">
                  {t('p3.landmarkLabel')} <span className="pp-optional">{t('common.optional')}</span>
                </label>
                <input
                  id="pp-landmark" className="pp-input" type="text" autoComplete="address-line2" dir="auto"
                  maxLength={LINE_MAX} placeholder={t('p3.landmarkPlaceholder')}
                  value={landmark} onChange={e => setLandmark(e.target.value)}
                />
              </div>
            </div>
          )}
          {pickup && !customChosen && fixedArea && !addressChoice && (
            <p className="pp-small" data-testid="pickup-place"><bdi>{t('p3.pickupFrom', { place: samePlace() })}</bdi></p>
          )}
          {pickup && !customChosen && !fixedArea && (
            <>
              <div className="pp-field">
                <label htmlFor="pp-city" className="pp-label">{t('p3.cityLabel')}</label>
                <input
                  id="pp-city" className="pp-input pp-input--readonly" type="text" readOnly
                  value={lang === 'ar' ? pickup.cityNameAr || pickup.cityName : pickup.cityName}
                />
              </div>
              <div className="pp-field">
                <label htmlFor="pp-area" className="pp-label">{t('p3.areaLabel')}</label>
                <select
                  id="pp-area" className="pp-input" required
                  aria-invalid={areaMissing}
                  value={chosenArea}
                  onChange={e => setAreaId(e.target.value)}
                >
                  <option value="" disabled>{t('p3.areaPlaceholder')}</option>
                  {groupByZone(pickerDistricts, lang).map(g => {
                    const options = g.districts.map(d => (
                      <option key={d.id} value={d.id}>{lang === 'ar' ? d.nameAr || d.name : d.name}</option>
                    ))
                    return g.zone ? <optgroup key={g.zone} label={g.zone}>{options}</optgroup> : options
                  })}
                </select>
                {areaGuessed && <p className="pp-muted pp-small" data-testid="area-guessed">{t('p3.areaGuessed')}</p>}
                {zoneFiltered && (
                  <p className="pp-muted pp-small" data-testid="area-zone-filter">
                    <bdi>{zoneLabel ? t('p3.areaZoneFiltered', { zone: zoneLabel }) : t('p3.areaZoneFilteredNoName')}</bdi>{' '}
                    <button type="button" className="pp-link" onClick={() => setZoneFilter(false)}>{t('p3.areaShowAll')}</button>
                  </p>
                )}
              </div>
            </>
          )}
        </section>

        <div className="pp-field">
          <label htmlFor="pp-note" className="pp-label">
            {t('p3.noteLabel')} <span className="pp-optional">{t('common.optional')}</span>
          </label>
          <textarea
            id="pp-note" className="pp-input pp-textarea" rows={3} maxLength={NOTE_MAX} dir="auto"
            aria-describedby="pp-note-count"
            value={note} onChange={e => setNote(e.target.value)}
          />
          <div id="pp-note-count" className="pp-counter" dir="ltr">{note.length} / {NOTE_MAX}</div>
        </div>

        <div className="pp-field">
          <label htmlFor="pp-email" className="pp-label">
            {t('p3.emailLabel')} <span className="pp-optional">{t('common.optional')}</span>
          </label>
          <input
            id="pp-email" className="pp-input" type="email" inputMode="email" autoComplete="email" dir="ltr"
            placeholder={t('p3.emailPlaceholder')}
            aria-invalid={emailError} aria-describedby={emailError ? 'pp-email-error' : undefined}
            value={email} onChange={e => { setEmail(e.target.value); setEmailError(false) }}
          />
          {emailError && <p id="pp-email-error" className="pp-fielderror" role="alert">{t('p3.emailInvalid')}</p>}
        </div>

        {shownQuote && <FeeSummary quote={shownQuote} lang={lang} />}

        {sendBanner && (
          <div className="pp-banner pp-banner--error" role="alert" data-testid="send-banner">
            <p>{bannerText(sendBanner)}</p>
          </div>
        )}

        <button type="button" className="pp-btn pp-btn--primary" disabled={sending || addressMissing || !!shownQuote?.blocked}
          aria-busy={sending} onClick={send}>
          {sending ? t('p3.sending') : t('p3.send')}
        </button>

        {config.policyText && <PolicyLine store={store} policyText={config.policyText} />}
      </Shell>
    )
  }

  if (step === 'sent' && result) {
    return (
      <Shell style={rootStyle} header={header()}>
        <SentScreen
          headingRef={headingRef}
          store={store}
          result={result}
          email={sentEmail}
          pickupBooking={config.pickupBooking && otherCourier == null}
          otherCourier={otherCourier != null}
          added={added}
          exchange={multi && multiLines.length > 0 ? {
            ...multiSummary(multiLines[0]),
            replacement: multiAllSame,
            lines: multiLines.map(multiSummary),
          } : exchangeMode && exchangeLine && replacementId ? {
            product: exchangeLine.productTitle,
            from: optionLabel(exchangeLine.currentOptions, exchangeLine.variantTitle),
            to: replacementChosen ? t('x3.replacement')
              : exchangeTarget ? optionLabel(exchangeTarget.options, exchangeTarget.title)
              : `${otherTarget?.productTitle ?? ''} · ${otherTarget?.title ?? ''}`,
            replacement: replacementChosen,
          } : null}
        />
      </Shell>
    )
  }

  // ── P1 / P5 / P6 ──────────────────────────────────────────────────────────
  const throttled = startBanner === 'throttled' && throttledOrder === orderNumber
  const warnBanner = startBanner === 'throttled' || startBanner === 'tooOld' || startBanner === 'unavailable' || startBanner === 'busy'
  const bannerClass = warnBanner ? 'pp-banner pp-banner--warn' : 'pp-banner pp-banner--error'
  const busySeconds = busyUntil === null ? 0 : Math.max(0, Math.ceil((busyUntil - now) / 1000))
  const countdown = `${Math.floor(busySeconds / 60)}:${String(busySeconds % 60).padStart(2, '0')}`
  // Editing a field clears the "too old" answer (it was about the order typed); BUSY keeps its wait.
  const editedField = () => { if (startBanner === 'tooOld') { setStartBanner(null); setTooOldDate(null) } }
  return (
    <Shell style={rootStyle} header={header()}>
      <div className="pp-intro">
        <h1 className="pp-h1" tabIndex={-1} ref={headingRef} dir="auto" data-testid="portal-title">
          <bdi>{portalTitle(config, lang, t(config.refundsEnabled === false ? 'p1.titleExchangeOnly' : 'p1.title'))}</bdi>
        </h1>
        <p className="pp-lead">{t('p1.intro')}</p>
      </div>

      {startBanner && (
        <div className={bannerClass} role="alert" data-testid="start-banner" data-kind={startBanner}>
          {startBanner === 'tooOld' ? <CalendarIcon /> : startBanner === 'unavailable' ? <WarnIcon />
            : startBanner === 'busy' ? <ClockIcon /> : <AlertIcon />}
          {startBanner === 'tooOld' || startBanner === 'unavailable' ? (
            <div className="pp-banner__body">
              <p>
                {startBanner === 'tooOld'
                  ? <Trans t={t} i18nKey="errors.tooOld" values={{ store, date: tooOldDate ? longDate(tooOldDate, lang) : '' }}
                      components={{ b: <b /> }} />
                  : t('errors.unavailable', { store })}
              </p>
              {config.policyText && <PolicyLink store={store} policyText={config.policyText} />}
            </div>
          ) : (
            <p>{t(`errors.${startBanner}`, { store })}</p>
          )}
        </div>
      )}

      <form className="pp-form" onSubmit={find} noValidate>
        <div className="pp-field">
          <label htmlFor="pp-order" className="pp-label">{t('p1.orderLabel')}</label>
          <input
            id="pp-order" className="pp-input pp-input--lg" type="text" autoComplete="off" dir="ltr"
            placeholder={t('p1.orderPlaceholder')} required ref={orderInputRef}
            aria-invalid={missing.order} aria-describedby={missing.order ? 'pp-order-missing' : undefined}
            value={orderNumber} onChange={e => { setOrderNumber(e.target.value); setMissing(m => ({ ...m, order: false })); editedField() }}
          />
          {missing.order && <p id="pp-order-missing" className="pp-fielderror">{t('p1.orderMissing')}</p>}
        </div>
        <div className="pp-field">
          <label htmlFor="pp-phone" className="pp-label">{t('p1.phoneLabel')}</label>
          <input
            id="pp-phone" className="pp-input pp-input--lg" type="tel" inputMode="tel" autoComplete="tel" dir="ltr"
            placeholder={t('p1.phonePlaceholder')} required ref={phoneInputRef}
            aria-invalid={missing.phone} aria-describedby={missing.phone ? 'pp-phone-missing' : undefined}
            value={phone} onChange={e => { setPhone(e.target.value); setMissing(m => ({ ...m, phone: false })); editedField() }}
          />
          {missing.phone && <p id="pp-phone-missing" className="pp-fielderror">{t('p1.phoneMissing')}</p>}
        </div>
        <button
          type="submit" className="pp-btn pp-btn--primary"
          disabled={finding || throttled || busySeconds > 0}
          aria-busy={finding}
          data-testid="find-button"
        >
          {finding
            ? <><span className="pp-spinner" aria-hidden="true" />{t('p1.finding')}</>
            : busySeconds > 0
              ? <Trans t={t} i18nKey="p1.tryAgainIn" values={{ time: countdown }}
                  components={{ time: <span className="pp-countdown" dir="ltr" /> }} />
              : startBanner === 'notFound' || startBanner === 'unavailable' || startBanner === 'busy'
                ? t('p1.tryAgain') : t('p1.find')}
        </button>
        {/* A reserved slot: nothing below moves when the line appears. */}
        <p className="pp-status" role="status" data-testid="find-status">{finding && slowLine ? t('p1.slow') : ''}</p>
      </form>

      {!startBanner && (
        <div className="pp-note">
          <InfoIcon />
          <p>
            {t(config.refundsEnabled === false ? 'p1.windowNoteExchange' : 'p1.windowNote', { count: config.returnWindowDays })}{' '}
            {t(config.pickupBooking && !config.otherCouriers ? 'p1.pickupNoteBooking' : 'p1.pickupNote')}
          </p>
        </div>
      )}
    </Shell>
  )
}

// ── Pieces ──────────────────────────────────────────────────────────────────

/**
 * Returns portal fees F2 — the fee and what the customer receives (refund) or pays (exchange), before they submit.
 * Amounts in EGP with Latin digits (as everywhere in the portal); approximate prices say so.
 */
function FeeSummary({ quote: q, lang }: { quote: FeeQuote; lang: PortalLang }) {
  const { t } = useTranslation()
  const money = (v: string | null | undefined) => portalMoney(v ?? '0', lang)
  const refund = q.kind === 'refund'
  // F3: an exchange priced by its difference — paid vs new price; the customer pays or gets back the net.
  const diff = !refund && q.priceDifference != null ? Number(q.priceDifference) : null
  const owed = Number(q.customerOwed ?? 0)
  if (!refund && diff != null) {
    return (
      <section className="pp-card" data-testid="fee-summary" aria-labelledby="pp-fee-title">
        <div className="pp-eyebrow" id="pp-fee-title">{t('fees.exchangePriceTitle')}</div>
        <div className="pp-fee__row">
          <span>{t('fees.priceDifference')}</span>
          <span dir="ltr" data-testid="fee-difference">
            {diff > 0 ? `+ ${money(String(diff))}` : diff < 0 ? `− ${money(String(-diff))}` : money('0')}
          </span>
        </div>
        {(q.mode != null || Number(q.fee) > 0) && (
          <div className="pp-fee__row">
            <span>{t('fees.exchangeFee')}</span>
            <span dir="ltr" data-testid="fee-amount">{q.feeWaived ? t('fees.waived') : money(q.fee)}</span>
          </div>
        )}
        <div className="pp-fee__row pp-fee__total">
          <span>{Number(q.collect ?? 0) > 0 ? t('fees.youPay') : owed > 0 ? t('fees.youGetBack') : t('fees.nothingToPay')}</span>
          <span dir="ltr" data-testid={owed > 0 ? 'fee-owed' : 'fee-collect'}>{money(owed > 0 ? q.customerOwed : q.collect)}</span>
        </div>
        {Number(q.collect ?? 0) > 0 && <p className="pp-item__sub" data-testid="fee-pay-note">{q.codBy === 'bosta' ? t('fees.bostaCollects', { amount: money(q.collect) }) : t('fees.exchangePayNote')}</p>}
        {owed > 0 && <p className="pp-item__sub">{t('fees.owedNote')}</p>}
        {diff === 0 && q.paidPrice != null && q.replacementPrice != null && Number(q.replacementPrice) < Number(q.paidPrice) && (
          <p className="pp-item__sub" data-testid="fee-difference-floored">{t('fees.differenceFloored')}</p>
        )}
        {q.approximate && <p className="pp-item__sub" data-testid="fee-approximate">{t('fees.approximate')}</p>}
        {q.blocked && (
          <div className="pp-banner pp-banner--error" role="alert" data-testid="fee-blocked">
            <p>{t(`fees.blocked.${q.blocked}`)}</p>
          </div>
        )}
      </section>
    )
  }
  // Q5: the difference applied but the price paid isn't known — none is added (the fee-only layout below says so).
  const differenceUnknown = !refund && q.priceDifferenceUnknown === true
  return (
    <section className="pp-card" data-testid="fee-summary" aria-labelledby="pp-fee-title">
      <div className="pp-eyebrow" id="pp-fee-title">{t(refund ? 'fees.refundTitle' : 'fees.exchangeTitle')}</div>
      {refund && (
        <div className="pp-fee__row">
          <span>{t('fees.itemValue')}</span><span dir="ltr" data-testid="fee-item-value">{money(q.itemValue)}</span>
        </div>
      )}
      <div className="pp-fee__row">
        <span>{t(refund ? 'fees.returnFee' : 'fees.exchangeFee')}</span>
        <span dir="ltr" data-testid="fee-amount">
          {q.feeWaived ? t('fees.waived') : refund ? `− ${money(q.fee)}` : money(q.fee)}
        </span>
      </div>
      {refund ? (
        <div className="pp-fee__row pp-fee__total">
          <span>{t('fees.youReceive')}</span><span dir="ltr" data-testid="fee-due">{money(q.refundDue)}</span>
        </div>
      ) : (
        <div className="pp-fee__row pp-fee__total">
          <span>{t('fees.youPay')}</span><span dir="ltr" data-testid="fee-collect">{money(q.collect)}</span>
        </div>
      )}
      {q.feeWaived && <p className="pp-item__sub">{t('fees.waivedNote')}</p>}
      {refund && q.nothingOwed && <p className="pp-item__sub" data-testid="fee-nothing-owed">{t('fees.nothingOwed')}</p>}
      {!refund && Number(q.collect ?? 0) > 0 && <p className="pp-item__sub" data-testid="fee-pay-note">{q.codBy === 'bosta' ? t('fees.bostaCollects', { amount: money(q.collect) }) : t('fees.exchangePayNote')}</p>}
      {differenceUnknown && <p className="pp-item__sub" data-testid="fee-difference-unknown">{t('fees.differenceUnknown')}</p>}
      {q.approximate && <p className="pp-item__sub" data-testid="fee-approximate">{t('fees.approximate')}</p>}
      {q.blocked && (
        <div className="pp-banner pp-banner--error" role="alert" data-testid="fee-blocked">
          <p>{t(`fees.blocked.${q.blocked}`)}</p>
        </div>
      )}
    </section>
  )
}

/** EGP with Latin digits (as everywhere in the portal); whole pounds without decimals. */
function portalMoney(v: string, lang: PortalLang): string {
  const n = Number(v)
  return i18nMoney(n.toLocaleString(lang === 'ar' ? 'ar-EG-u-nu-latn' : 'en-EG',
    { minimumFractionDigits: Number.isInteger(n) ? 0 : 2, maximumFractionDigits: 2 }), lang)
}

function i18nMoney(amount: string, lang: PortalLang): string {
  return lang === 'ar' ? `${amount} ج.م` : `EGP ${amount}`
}

/** F3 — the replacement chosen from another product. */
interface OtherTarget { variantId: string; productTitle: string; title: string; price: string }

/**
 * F3 — "Or choose a different product": loads the catalogue for this line on demand (GET /catalogue), with a title
 * search; each in-stock variant is a choice showing its price. Only today's catalogue price known for the item →
 * the store can't price another product, so only other sizes / colours are offered (the section says so).
 */
function OtherProducts({ slug, token, line, lang, selectedId, onPick, uid = '' }: {
  slug: string; token: string; line: LookupLine; lang: PortalLang; selectedId: string | null
  onPick: (target: OtherTarget) => void
  /** Merge exchange requests — distinguishes several items' radios on one page ('' = the single-item flow). */
  uid?: string
}) {
  const { t } = useTranslation()
  const [open, setOpen] = useState(false)
  const [query, setQuery] = useState('')
  const [answer, setAnswer] = useState<{ q: string; data: CatalogueAnswer } | null>(null)
  const [loading, setLoading] = useState(false)
  const ref = line.orderItemId ? { orderItemId: line.orderItemId } : { variantId: line.variantId }

  async function load(q: string) {
    setLoading(true)
    const data = await getCatalogue(slug, token, ref, q || undefined)
    setAnswer({ q, data })
    setLoading(false)
  }

  if (!open) {
    return (
      <button type="button" className="pp-btn pp-btn--secondary pp-btn--block" data-testid="other-products-open"
        onClick={() => { setOpen(true); void load('') }}>
        {t('x2.otherProduct')}
      </button>
    )
  }
  const data = answer?.data
  return (
    <section className="pp-card" data-testid="other-products" aria-labelledby={`pp-other-title${uid}`}>
      <div className="pp-eyebrow" id={`pp-other-title${uid}`}>{t('x2.otherProductTitle')}</div>
      {data && 'blocked' in data ? (
        <p className="pp-item__sub" data-testid="other-products-blocked">{t('x2.otherProductBlocked')}</p>
      ) : (
        <>
          <form className="pp-search" role="search" onSubmit={e => { e.preventDefault(); void load(query.trim()) }}>
            <label htmlFor={`pp-other-q${uid}`} className="pp-visually-hidden">{t('x2.search')}</label>
            <input id={`pp-other-q${uid}`} className="pp-input" type="search" dir="auto" placeholder={t('x2.search')}
              value={query} onChange={e => setQuery(e.target.value)} />
          </form>
          {loading && <p className="pp-item__sub">{t('x2.loading')}</p>}
          {!loading && data === null && <p className="pp-item__sub">{t('x2.otherProductUnavailable')}</p>}
          {!loading && data && 'products' in data && data.products.length === 0 && (
            <p className="pp-item__sub">{t('x2.noProducts')}</p>
          )}
          {!loading && data && 'products' in data && data.products.map(p => (
            <fieldset key={p.productId} className="pp-fieldset" data-testid="other-product">
              <legend className="pp-item__head">
                <Thumb src={p.imageUrl} small />
                <span className="pp-item__title pp-item__title--sm"><bdi>{p.title}</bdi></span>
              </legend>
              <div className="pp-chips">
                {p.variants.map(v => (
                  <label key={v.variantId} className={'pp-chip' + (selectedId === v.variantId ? ' pp-chip--selected' : '')}>
                    <input type="radio" name={`pp-other-variant${uid}`} checked={selectedId === v.variantId}
                      onChange={() => onPick({ variantId: v.variantId, productTitle: p.title, title: v.title, price: v.price })} />
                    <span><bdi>{v.title}</bdi> · <span dir="ltr">{portalMoney(v.price, lang)}</span></span>
                  </label>
                ))}
              </div>
            </fieldset>
          ))}
        </>
      )}
    </section>
  )
}

/** Merge exchange requests — "Your request RR-A was combined with RR-B" (never "closed" or "cancelled"). */
function CombinedNotes({ order }: { order: LookupResult }) {
  const { t } = useTranslation()
  const combined = order.combinedRequests
  if (!combined || combined.length === 0) return null
  return (
    <div className="pp-note" data-testid="combined-requests">
      <InfoIcon />
      <div className="pp-note__stack">
        {combined.map(c => (
          <p key={c.reference} data-testid="combined-request">
            <Trans t={t} i18nKey="combined" values={{ reference: c.reference, combinedWith: c.combinedWith }}
              components={{ x: <bdi dir="ltr" className="pp-mono" /> }} />
          </p>
        ))}
      </div>
    </div>
  )
}

function Shell({
  style, header, footer, children, hidePowered,
}: { style: CSSProperties; header: ReactNode; footer?: ReactNode; children: ReactNode; hidePowered?: boolean }) {
  const { t } = useTranslation()
  return (
    <div className="pp-root" style={style}>
      <div className="pp-column">
        {header}
        <main className="pp-main">{children}</main>
        {footer}
        {!hidePowered && <footer className="pp-powered">{t('common.poweredBy')}</footer>}
      </div>
    </div>
  )
}

function Header({
  onBack, config, onToggleLanguage,
}: { onBack?: () => void; config: PortalConfig | null; onToggleLanguage: () => void }) {
  const { t } = useTranslation()
  const [logoFailed, setLogoFailed] = useState(false)
  return (
    <header className={'pp-header' + (onBack ? '' : ' pp-header--noback')}>
      {onBack && (
        <button type="button" className="pp-iconbtn" aria-label={t('common.back')} onClick={onBack}>
          <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" className="pp-flip">
            <path d="M15 18l-6-6 6-6" />
          </svg>
        </button>
      )}
      {config && (config.logoUrl && !logoFailed
        ? <img className="pp-logo" src={config.logoUrl} alt={config.storeName} onError={() => setLogoFailed(true)} />
        : <div className="pp-wordmark" dir="auto">{config.storeName}</div>)}
      <div className="pp-spacer" />
      <button
        type="button" className="pp-lang" lang={t('common.switchToLang')}
        aria-label={t('common.switchLabel')} onClick={onToggleLanguage}
      >
        {t('common.switchTo')}
      </button>
    </header>
  )
}

/**
 * V248 — "Replace with the same item": the customer's own size and colour again, for a damaged or wrong item. Out of
 * stock → disabled with the reason; the customer can still pick another size / colour / product or go back for a refund.
 */
function SameItemChoice({ line, inStock, chosen, onChoose, uid = '', noRefund = false }: {
  line: LookupLine; inStock: boolean; chosen: boolean; onChoose: () => void
  /** V281 — the store doesn't take returns: the sold-out note says contact the store, not "choose a refund". */
  noRefund?: boolean
  /** Merge exchange requests — distinguishes several items' radios on one page ('' = the single-item flow). */
  uid?: string
}) {
  const { t } = useTranslation()
  const variant = optionLabel(line.currentOptions, line.variantTitle)
  return (
    // Sold out: the disabled grey, but the card stays a column (pp-item--disabled would lay it out as a row).
    <section className={'pp-card' + (chosen ? ' pp-item--selected' : '')} data-testid="same-item"
      style={inStock ? undefined : { background: '#F1F2EF' }}>
      <label className="pp-radioitem">
        <input type="radio" name={`pp-same-item${uid}`} checked={chosen} disabled={!inStock} onChange={onChoose}
          aria-describedby={`pp-same-item-note${uid}`} />
        <Thumb src={line.imageUrl} small muted={!inStock} />
        <span className="pp-item__text">
          <span className="pp-item__title pp-item__title--sm">{t('x2.sameItemTitle')}</span>
          <span className="pp-item__sub">{t('x2.sameItemSub', { variant: '' })}<bdi>{variant}</bdi></span>
          <span id={`pp-same-item-note${uid}`} className={inStock ? 'pp-success-text pp-small' : 'pp-item__sub'}
            data-testid={inStock ? 'same-item-in-stock' : 'same-item-out-of-stock'}>
            {inStock ? t('x2.sameItemNoDifference') : t('x2.sameItemOutOfStockShort')}
          </span>
        </span>
      </label>
      {!inStock && <p className="pp-muted pp-small" role="status" data-testid="same-item-sold-out">{t(noRefund ? 'x2.sameItemOutOfStockNoRefund' : 'x2.sameItemOutOfStock')}</p>}
    </section>
  )
}

/** X1 — Return (get a refund) or Exchange (another size or colour). */
function ModeChoice({ mode, onChange }: { mode: Mode; onChange: (m: Mode) => void }) {
  const { t } = useTranslation()
  return (
    <fieldset className="pp-modes">
      <legend className="pp-visually-hidden">{t('x1.modeLegend')}</legend>
      {(['refund', 'exchange'] as Mode[]).map(m => (
        <label key={m} className={'pp-mode' + (mode === m ? ' pp-mode--selected' : '')}>
          <input type="radio" name="pp-mode" checked={mode === m} onChange={() => onChange(m)} />
          <span>
            <span className="pp-mode__title">{t(m === 'refund' ? 'x1.return' : 'x1.exchange')}</span>
            <span className="pp-mode__sub">{t(m === 'refund' ? 'x1.returnSub' : 'x1.exchangeSub')}</span>
          </span>
        </label>
      ))}
    </fieldset>
  )
}

/**
 * X2 — one chip group per option axis. A value is offered when the resulting combination is
 * another variant of the product; out of stock → disabled "· out of stock"; the customer's own
 * combination → disabled "· yours"; no such variant → not shown. Without parsed options, the
 * other variants are listed by title.
 */
function VariantPicker({
  line, values, targetId, onPickValue, onPickOption, uid = '',
}: {
  line: LookupLine
  values: string[]
  targetId: string | null
  onPickValue: (axis: number, value: string) => void
  onPickOption: (o: ExchangeOption) => void
  /** Merge exchange requests — distinguishes several items' radios on one page ('' = the single-item flow). */
  uid?: string
}) {
  const { t } = useTranslation()
  const axes = line.optionAxes ?? []
  const current = line.currentOptions ?? []
  const options = line.exchangeOptions ?? []
  const usable = axes.length > 0 && current.length === axes.length && options.every(o => o.options.length === axes.length)

  if (!usable) {
    return (
      <fieldset className="pp-fieldset">
        <legend className="pp-label pp-legend">{t('x2.newVariant')}</legend>
        <div className="pp-chips">
          {options.map(o => (
            <label key={o.variantId} className={'pp-chip' + (targetId === o.variantId ? ' pp-chip--selected' : '') + (o.inStock ? '' : ' pp-chip--disabled')}>
              <input type="radio" name={`pp-variant${uid}`} disabled={!o.inStock} checked={targetId === o.variantId}
                onChange={() => onPickOption(o)} />
              <span><bdi>{o.title}</bdi>{!o.inStock && ` · ${t('x2.outOfStock')}`}</span>
            </label>
          ))}
        </div>
      </fieldset>
    )
  }

  return (
    <>
      {axes.map((axis, i) => {
        const valuesOnAxis: string[] = []
        for (const v of [current, ...options.map(o => o.options)]) {
          if (!valuesOnAxis.includes(v[i])) valuesOnAxis.push(v[i])
        }
        if (axis.kind === 'size') valuesOnAxis.sort((a, b) => sizeRank(a) - sizeRank(b))
        const label = axis.kind === 'colour' ? t('x2.colour') : axis.kind === 'size' ? t('x2.size') : (axis.name ?? t('x2.option'))
        return (
          <fieldset key={i} className="pp-fieldset">
            <legend className="pp-label pp-legend">{label}</legend>
            <div className="pp-chips">
              {valuesOnAxis.map(value => {
                const candidate = values.map((v, j) => (j === i ? value : v))
                const isCurrent = candidate.every((v, j) => v === current[j])
                const matches = isCurrent ? [] : matchingOptions(line, candidate)
                const disabled = isCurrent || !matches.some(o => o.inStock)
                const soldOut = !isCurrent && matches.length > 0 && disabled
                const chosen = values[i] === value
                return (
                  <label key={value} className={'pp-chip' + (chosen && !disabled ? ' pp-chip--selected' : '')
                    + (disabled ? ' pp-chip--disabled' : '')}>
                    <input type="radio" name={`pp-axis-${i}${uid}`} disabled={disabled}
                      checked={chosen && !disabled} onChange={() => onPickValue(i, value)} />
                    <span>
                      <bdi>{value}</bdi>
                      {isCurrent && ` · ${t('x2.yours')}`}
                      {soldOut && ` · ${t('x2.outOfStock')}`}
                    </span>
                  </label>
                )
              })}
            </div>
          </fieldset>
        )
      })}
    </>
  )
}

/** V117 — building / floor / apartment: short, optional. */
function ShortField({ id, label, value, onChange }: { id: string; label: string; value: string; onChange: (v: string) => void }) {
  const { t } = useTranslation()
  return (
    <div className="pp-field">
      <label htmlFor={id} className="pp-label">
        {label} <span className="pp-optional">{t('common.optional')}</span>
      </label>
      <input id={id} className="pp-input" type="text" dir="auto" maxLength={SHORT_MAX}
        value={value} onChange={e => onChange(e.target.value)} />
    </div>
  )
}

function Thumb({ src, muted, small }: { src: string | null; muted?: boolean; small?: boolean }) {
  const [failed, setFailed] = useState(false)
  const cls = 'pp-thumb' + (muted ? ' pp-thumb--muted' : '') + (small ? ' pp-thumb--sm' : '')
  if (src && !failed) {
    return <img className={cls} src={src} alt="" loading="lazy" onError={() => setFailed(true)} />
  }
  return (
    <div className={cls} aria-hidden="true">
      <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round">
        <path d="M21 8l-9-5-9 5v8l9 5 9-5V8z" /><path d="M3 8l9 5 9-5" /><path d="M12 13v8" />
      </svg>
    </div>
  )
}

function AlertIcon() {
  return (
    <svg className="pp-banner__icon" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <circle cx="12" cy="12" r="9" /><path d="M12 8v5M12 16h.01" />
    </svg>
  )
}

function CalendarIcon() {
  return (
    <svg className="pp-banner__icon" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <rect x="3" y="4" width="18" height="17" rx="2" /><path d="M3 9h18M8 2v4M16 2v4" />
    </svg>
  )
}

function WarnIcon() {
  return (
    <svg className="pp-banner__icon" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d="M12 3l10 18H2z" /><path d="M12 10v4M12 17h.01" />
    </svg>
  )
}

function ClockIcon() {
  return (
    <svg className="pp-banner__icon" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <circle cx="12" cy="13" r="8" /><path d="M12 9v4l2.5 2M9 2h6" />
    </svg>
  )
}

/** P4d — "12 August 2026" / "12 أغسطس 2026" (Arabic month names, Latin digits like the rest of the portal). */
export function longDate(isoDay: string, lang: PortalLang): string {
  const [y, m, d] = isoDay.split('-').map(Number)
  // Assembled from the parts: WebKit puts an Arabic comma before the year ("12 أغسطس، 2026"), Chromium
  // doesn't — the portal shows "day month year" the same in every browser.
  const parts = new Intl.DateTimeFormat(lang === 'ar' ? 'ar-EG-u-nu-latn' : 'en-GB',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' }).formatToParts(new Date(Date.UTC(y, m - 1, d)))
  const part = (type: string) => parts.find(p => p.type === type)?.value ?? ''
  return `${part('day')} ${part('month')} ${part('year')}`
}

/** P4d — the store's return policy, from a banner (the same dialog as step 3's policy line). */
function PolicyLink({ store, policyText }: { store: string; policyText: string }) {
  const { t } = useTranslation()
  const [open, setOpen] = useState(false)
  const triggerRef = useRef<HTMLButtonElement>(null)
  return (
    <>
      <button type="button" className="pp-inlinelink pp-banner__link" ref={triggerRef} onClick={() => setOpen(true)}>
        {t('errors.policyLink', { store })}
      </button>
      {open && <PolicyDialog text={policyText} onClose={() => { setOpen(false); triggerRef.current?.focus() }} />}
    </>
  )
}

function InfoIcon() {
  return (
    <svg className="pp-note__icon" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <circle cx="12" cy="12" r="9" /><path d="M12 11v5M12 8h.01" />
    </svg>
  )
}

function PolicyLine({ store, policyText }: { store: string; policyText: string }) {
  const { t } = useTranslation()
  const [open, setOpen] = useState(false)
  const triggerRef = useRef<HTMLButtonElement>(null)
  return (
    <>
      <p className="pp-fineprint">
        <Trans
          t={t}
          i18nKey="p3.policy"
          values={{ store }}
          components={{
            policy: <button type="button" className="pp-inlinelink" ref={triggerRef} onClick={() => setOpen(true)} />,
          }}
        />
      </p>
      {open && (
        <PolicyDialog
          text={policyText}
          onClose={() => { setOpen(false); triggerRef.current?.focus() }}
        />
      )}
    </>
  )
}

function PolicyDialog({ text, onClose }: { text: string; onClose: () => void }) {
  const { t } = useTranslation()
  const closeRef = useRef<HTMLButtonElement>(null)
  const dialogRef = useRef<HTMLDivElement>(null)

  useEffect(() => {
    closeRef.current?.focus()
    function onKey(e: KeyboardEvent) {
      if (e.key === 'Escape') { e.preventDefault(); onClose() }
      if (e.key === 'Tab' && dialogRef.current) {
        const focusables = dialogRef.current.querySelectorAll<HTMLElement>('button, [tabindex="0"]')
        const first = focusables[0], last = focusables[focusables.length - 1]
        if (e.shiftKey && document.activeElement === first) { e.preventDefault(); last.focus() }
        else if (!e.shiftKey && document.activeElement === last) { e.preventDefault(); first.focus() }
      }
    }
    document.addEventListener('keydown', onKey)
    return () => document.removeEventListener('keydown', onKey)
  }, [onClose])

  return (
    <div className="pp-overlay" onClick={onClose}>
      <div
        ref={dialogRef}
        className="pp-dialog" role="dialog" aria-modal="true" aria-labelledby="pp-policy-title"
        onClick={e => e.stopPropagation()}
      >
        <div className="pp-dialog__head">
          <h2 id="pp-policy-title" className="pp-h3">{t('p3.policyTitle')}</h2>
          <button type="button" ref={closeRef} className="pp-iconbtn" aria-label={t('common.close')} onClick={onClose}>
            <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden="true">
              <path d="M6 6l12 12M18 6L6 18" />
            </svg>
          </button>
        </div>
        <div className="pp-dialog__body" tabIndex={0} dir="auto">{text}</div>
      </div>
    </div>
  )
}

function SentScreen({
  headingRef, store, result, email, pickupBooking, exchange, otherCourier = false, added = null,
}: {
  headingRef: React.RefObject<HTMLHeadingElement>
  store: string
  result: SubmitResult
  email: string | null
  pickupBooking: boolean
  exchange: {
    product: string; from: string; to: string; replacement?: boolean
    /** Merge exchange requests — every item of a multi-item exchange. */
    lines?: Array<{ product: string; from: string; to: string }>
  } | null
  /** G4b — the order went out with another courier: the exchange step names no Bosta courier. */
  otherCourier?: boolean
  /** Merge exchange requests — the item(s) were added to the customer's open exchange ("Added to RR-…"). */
  added?: AddItemsResult | null
}) {
  const { t } = useTranslation()
  const [copied, setCopied] = useState(false)
  const [manual, setManual] = useState(false)
  const refEl = useRef<HTMLDivElement>(null)
  const approved = result.status === 'approved'

  async function copy() {
    try {
      if (!navigator.clipboard?.writeText) throw new Error('no clipboard')
      await navigator.clipboard.writeText(result.reference)
      setCopied(true)
      setManual(false)
    } catch {
      // Fall back to selecting the reference so it can be copied by hand.
      const sel = window.getSelection()
      if (sel && refEl.current) sel.selectAllChildren(refEl.current)
      setManual(true)
    }
  }

  const steps = exchange?.replacement
    ? [t('x3.stepReview', { store }),
       otherCourier ? t('x3.stepCourierReplacementOther', { store }) : t('x3.stepCourierReplacement'), t('x3.stepReadyReplacement')]
    : exchange
    ? [t('x3.stepReview', { store }), otherCourier ? t('x3.stepCourierOther', { store }) : t('x3.stepCourier'), t('x3.stepReady')]
    : [
        ...(approved ? [] : [t('p4.stepReview', { store })]),
        pickupBooking ? t('p4.stepCollectBooking') : t('p4.stepCollect', { store }),
        t('p4.stepRefund'),
      ]

  return (
    <>
      <div className="pp-success">
        <div className="pp-success__icon" aria-hidden="true">
          <svg width="36" height="36" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M5 12.5l4.5 4.5L19 7.5" />
          </svg>
        </div>
        <h1 className="pp-h1" tabIndex={-1} ref={headingRef}>
          {added ? t('open.addedTitle', { reference: added.reference })
            : t(exchange?.replacement ? 'x3.replacementTitle' : exchange ? 'x3.title' : 'p4.title')}
        </h1>
        {exchange?.lines ? (
          <div className="pp-lead" data-testid="sent-lead">
            {exchange.lines.map((l, i) => (
              <p key={i}><bdi>{l.product} · {l.from}</bdi>{' → '}<strong><bdi>{l.to}</bdi></strong></p>
            ))}
            {added && <p className="pp-muted pp-small" data-testid="added-count">{t('open.addedLead', { count: added.itemsCount })}</p>}
          </div>
        ) : exchange ? (
          <p className="pp-lead" data-testid="sent-lead">
            <bdi>{exchange.product} · {exchange.from}</bdi>{' → '}<strong><bdi>{exchange.to}</bdi></strong>
          </p>
        ) : (
          <p className="pp-lead" data-testid="sent-lead">
            {approved ? t(pickupBooking ? 'p4.approvedBooking' : 'p4.approved') : t('p4.review', { store })}
          </p>
        )}
      </div>

      <section className="pp-card pp-ref">
        <div className="pp-ref__text">
          <div className="pp-eyebrow">{t('p4.reference')}</div>
          <div className="pp-ref__value" ref={refEl} dir="ltr" data-testid="reference">{result.reference}</div>
        </div>
        <button type="button" className="pp-btn pp-btn--secondary" onClick={copy}>
          {copied ? t('p4.copied') : t('p4.copy')}
        </button>
      </section>
      {manual && <p className="pp-muted pp-small" role="status">{t('p4.copyManual')}</p>}

      <section className="pp-next">
        <h2 className="pp-h3">{t('p4.nextTitle')}</h2>
        <ol className="pp-steps">
          {steps.map((text, i) => (
            <li key={i}>
              <span className={'pp-steps__num' + (i === 0 ? ' pp-steps__num--active' : '')}>{i + 1}</span>
              <span className="pp-steps__text">{text}</span>
            </li>
          ))}
        </ol>
      </section>

      {email && (
        <p className="pp-muted pp-small" data-testid="sent-email">
          {t('p4.email', { email: '⁦' + maskEmail(email) + '⁩' })}
        </p>
      )}
    </>
  )
}

/** P2 — one small icon per refund method (inline, no image request). */
const REFUND_ICON: Record<RefundMethod, ReactNode> = {
  bank_transfer: (
    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M3 10l9-6 9 6M5 10v8M19 10v8M9 10v8M15 10v8M3 20h18" />
    </svg>
  ),
  instapay: (
    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M13 2L4 14h7l-1 8 9-12h-7z" />
    </svg>
  ),
  wallet: (
    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="6" y="2" width="12" height="20" rx="2" /><path d="M11 18h2" />
    </svg>
  ),
  cash: (
    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="3" y="6" width="18" height="12" rx="2" /><circle cx="12" cy="12" r="2.5" />
    </svg>
  ),
}
