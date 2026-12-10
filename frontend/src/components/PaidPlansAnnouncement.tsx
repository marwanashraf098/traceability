import { useEffect, useId, useRef, useState } from 'react'
import { useTranslation, Trans } from 'react-i18next'
import { CalendarDays, Check, X } from 'lucide-react'
import { recordPaidPlansAnnouncement, type Me, type PaidPlansAnnouncement } from '../api'
import { cn } from './ui'

// Paid plans announcement — the top bar (every role) and the once-per-user login popup (owner / manager), both from
// /me's paidPlansAnnouncement (the server decides whether: the switch, demo / review tenants, the tenant's date, the
// user's own dismiss / "Got it"). The screen decides where: never on a scan / worker flow route, never in station
// (tablet / kiosk) mode. No link to plans or checkout — nothing to do yet. Rendered by Layout.

/** Fallback only (the server sends launchDate): the paid start date's launch day — the bar / popup say "start on" instead of "start for your account on". */
export const PAID_PLANS_LAUNCH = '2026-12-10'

// Routes the announcement never shows on: scanning, receiving, pick & pack, pickups scan, stock take, bazar POS and
// every other worker scan flow. (Public pages, the returns portal, the embedded Shopify app and the full-screen scan
// loops never render Layout at all.)
export const PAID_PLANS_EXCLUDED_ROUTES: readonly RegExp[] = [
  /^\/fulfill(\/|$)/,                                 // Pick & Pack: queue, pick, handover, gather
  /^\/receiving(\/|$)/,                               // Receiving: list + scan
  /^\/pickups(\/|$)/,                                 // Pickups scan session
  /^\/stock-take(\/|$)/,                              // Stock take: list, scan, review
  /^\/returns(\/|$)/,                                 // Scan returns
  /^\/lookup(\/|$)/,                                  // Lookup (scan a piece / AWB)
  /^\/tag-stock(\/|$)/,                               // Tag stock scan + summary
  /^\/put-away(\/|$)/,                                // Put away: scan, move box, lists
  /^\/place-counts(\/|$)/,                            // Place count scan
  /^\/transfers\/[^/]+\/(scan-out|reconcile)\/?$/,    // Transfer scan-out / scan-back
  /^\/scan-probe(\/|$)/,                              // Scanner probe
  /^\/scan(\/|$)/,                                    // Phone-as-scanner pairing
  /^\/bazar(\/|$)/,                                   // Bazar POS + seller / event screens
  /^\/billing(\/|$)/,                                 // Kashier return page
]

export function hidesPaidPlansAnnouncement(pathname: string): boolean {
  return PAID_PLANS_EXCLUDED_ROUTES.some(re => re.test(pathname))
}

/** "15 December 2026" / "15 ديسمبر 2026" (Latin digits), or without the year — a YYYY-MM-DD date, no zone shift. */
export function formatPaidDate(ymd: string, lang: string, withYear = true): string {
  const [y, m, d] = ymd.split('-').map(Number)
  if (!y || !m || !d) return ymd
  return new Date(Date.UTC(y, m - 1, d)).toLocaleDateString(lang === 'ar' ? 'ar-EG-u-nu-latn' : 'en-GB',
    withYear ? { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' }
             : { day: 'numeric', month: 'long', timeZone: 'UTC' })
}

type OnUpdate = (next: PaidPlansAnnouncement) => void

// ── Top bar ────────────────────────────────────────────────────────────────────

export function PaidPlansBar({ me, onUpdate }: { me: Me | null; onUpdate: OnUpdate }) {
  const { t, i18n } = useTranslation()
  const [hidden, setHidden] = useState(false)
  const ann = me?.paidPlansAnnouncement
  if (!ann || !ann.showBar || hidden) return null
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const date = formatPaidDate(ann.paidStartDate, lang)
  const lead = ann.paidStartDate === (ann.launchDate ?? PAID_PLANS_LAUNCH)
    ? t('paidPlans.bar.launch', { date }) : t('paidPlans.bar.later', { date })

  function dismiss() {
    setHidden(true)   // gone now; the server keeps it gone on every device until a return day
    recordPaidPlansAnnouncement('bar_dismissed').then(onUpdate).catch(() => { /* it may show again next load */ })
  }

  return (
    <div role="status" data-testid="paid-plans-bar" dir={lang === 'ar' ? 'rtl' : 'ltr'}
      className="min-[900px]:order-first flex-shrink-0 border-b border-trace-blue/25 bg-trace-blue/[0.08] ps-[18px] pe-3 max-[899px]:ps-4 max-[899px]:pe-1 py-2.5 flex items-center max-[640px]:items-start gap-3.5 max-[640px]:gap-2.5">
      <CalendarDays size={20} strokeWidth={2} aria-hidden="true"
        className="text-trace-blue flex-shrink-0 max-[640px]:mt-0.5 max-[640px]:w-[18px] max-[640px]:h-[18px]" />
      <p className="flex-1 min-w-0 m-0 text-small text-primary">
        <strong className="font-semibold">{lead}</strong> {t('paidPlans.bar.rest')}
      </p>
      <button type="button" onClick={dismiss} aria-label={t('paidPlans.bar.dismiss')} data-testid="paid-plans-bar-dismiss"
        className="flex-shrink-0 w-8 h-8 max-[640px]:w-11 max-[640px]:h-11 max-[640px]:-mt-2.5 rounded-lg flex items-center justify-center text-muted hover:text-primary hover:bg-trace-blue/10 transition-colors">
        <X size={16} strokeWidth={2} />
      </button>
    </div>
  )
}

// ── Login popup ────────────────────────────────────────────────────────────────

export function PaidPlansPopup({ me, onUpdate }: { me: Me | null; onUpdate: OnUpdate }) {
  const { t, i18n } = useTranslation()
  const [closed, setClosed] = useState(false)
  const dialogRef = useRef<HTMLDivElement>(null)
  const buttonRef = useRef<HTMLButtonElement>(null)
  const titleId = useId()
  const bodyId = useId()
  const ann = me?.paidPlansAnnouncement
  const open = !!ann && ann.showPopup && !closed && (me?.role === 'owner' || me?.role === 'manager')

  function close() {
    setClosed(true)
    recordPaidPlansAnnouncement('popup_seen').then(onUpdate).catch(() => { /* it may show again next load */ })
  }
  const closeRef = useRef(close)
  closeRef.current = close

  // Focus the button on open; Esc closes (and records); Tab / Shift+Tab stay inside; focus goes back on close.
  useEffect(() => {
    if (!open) return
    const before = document.activeElement as HTMLElement | null
    buttonRef.current?.focus()
    function onKey(e: KeyboardEvent) {
      if (e.key === 'Escape') { e.preventDefault(); closeRef.current(); return }
      if (e.key !== 'Tab' || !dialogRef.current) return
      const items = Array.from(dialogRef.current.querySelectorAll<HTMLElement>(
        'a[href], button:not([disabled]), input, select, textarea, [tabindex]:not([tabindex="-1"])'))
      if (items.length === 0) return
      const first = items[0], last = items[items.length - 1]
      const active = document.activeElement
      if (e.shiftKey && (active === first || !dialogRef.current.contains(active))) { e.preventDefault(); last.focus() }
      else if (!e.shiftKey && (active === last || !dialogRef.current.contains(active))) { e.preventDefault(); first.focus() }
    }
    document.addEventListener('keydown', onKey)
    return () => {
      document.removeEventListener('keydown', onKey)
      if (before && typeof before.focus === 'function' && document.contains(before)) before.focus()
    }
  }, [open])

  if (!open || !ann) return null
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const date = formatPaidDate(ann.paidStartDate, lang)
  const shortDate = formatPaidDate(ann.paidStartDate, lang, false)
  const introKey = ann.paidStartDate === (ann.launchDate ?? PAID_PLANS_LAUNCH) ? 'paidPlans.popup.introLaunch' : 'paidPlans.popup.introLater'
  const points = [t('paidPlans.popup.point1'), t('paidPlans.popup.point2'), t('paidPlans.popup.point3', { date: shortDate })]

  return (
    <div className="fixed inset-0 bg-black/55 flex items-center justify-center z-overlay p-4" data-testid="paid-plans-popup-scrim">
      <div ref={dialogRef} role="dialog" aria-modal="true" aria-labelledby={titleId} aria-describedby={bodyId}
        dir={lang === 'ar' ? 'rtl' : 'ltr'} data-testid="paid-plans-popup"
        className="w-[520px] max-w-full max-h-full overflow-y-auto bg-surface rounded-2xl shadow-e4 p-8 max-[640px]:p-6 flex flex-col gap-5 animate-fadeIn z-modal">
        <div className="w-12 h-12 rounded-xl bg-trace-blue/10 flex items-center justify-center" aria-hidden="true">
          <CalendarDays size={24} strokeWidth={2} className="text-trace-blue" />
        </div>
        <div className="flex flex-col gap-2">
          <h2 id={titleId} className="m-0 text-h3 font-bold text-primary">{t('paidPlans.popup.title')}</h2>
          <p id={bodyId} className="m-0 text-body text-muted">
            <Trans i18nKey={introKey} values={{ date }}
              components={{ b: <strong className="font-semibold text-primary" /> }} />
          </p>
        </div>
        <ul className="m-0 p-0 list-none flex flex-col gap-3">
          {points.map((p, i) => (
            <li key={i} className="flex gap-2.5 text-small text-primary">
              <Check size={18} strokeWidth={2.4} aria-hidden="true" className="text-trace-blue flex-shrink-0 mt-0.5" />
              <span>{p}</span>
            </li>
          ))}
        </ul>
        {ann.supportContact && (
          <p className="m-0 text-caption text-muted" data-testid="paid-plans-support">
            {t('paidPlans.popup.support', { contact: ann.supportContact })}
          </p>
        )}
        {/* The shared Button's primary look; a plain button because it needs a ref (focus on open). */}
        <button ref={buttonRef} type="button" onClick={close} data-testid="paid-plans-got-it"
          className={cn('btn rounded-xl transition-colors w-full h-11 px-4 text-body font-semibold text-white',
            'bg-trace-blue hover:bg-trace-blue-hover hover:shadow-glow active:bg-trace-blue-active active:shadow-none')}>
          {t('paidPlans.popup.gotIt')}
        </button>
      </div>
    </div>
  )
}
