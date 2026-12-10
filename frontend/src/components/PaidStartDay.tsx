import { useEffect, useId, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Link, useNavigate } from 'react-router-dom'
import { CalendarClock } from 'lucide-react'
import type { Me, PaidStartDay } from '../api'
import { cn } from './ui'

// Paid-start day (2026-12-09) — /me's paidStartDay: the store has no plan and paid plans start TODAY; it moves to Free
// at 03:00 Cairo tomorrow (the server sends deadline + deadlineText) unless the owner subscribes. A bar (not
// dismissible; billingBarFor: below past-due, above plan limit / trial / announcement) and a popup on EVERY full page
// load (2026-12-10): Later / OK / Esc close it until the next page load — kept in memory only, so in-app navigation
// (each page mounts its own Layout) never reopens it; nothing is recorded on the server. Owner: Subscribe now / Choose a plan → Settings › Billing #plans. Manager: "ask
// your store owner", no button. Rendered by Layout on the same routes as the other billing bars.

export const PLANS_LINK = '/settings?tab=billing#plans'

/** Closed during this page load — module memory, reset only by a full page load (never storage, never the server). */
let closedThisLoad = false

/** Tests only: simulate a full page load. */
export function resetPaidStartDayPopupForTest() {
  closedThisLoad = false
}

function deadlineFor(day: PaidStartDay, lang: string): string {
  return lang === 'ar' ? day.deadlineText.ar : day.deadlineText.en
}

// ── Bar ──────────────────────────────────────────────────────────────────────

export function PaidStartDayBar({ me }: { me: Me | null }) {
  const { t, i18n } = useTranslation()
  const day = me?.paidStartDay
  if (!day || (me?.role !== 'owner' && me?.role !== 'manager')) return null
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const owner = day.canChoosePlan && me?.role === 'owner'
  const deadline = deadlineFor(day, lang)
  return (
    <div role="alert" data-testid="paid-start-day-bar" dir={lang === 'ar' ? 'rtl' : 'ltr'}
      className="min-[900px]:order-first flex-shrink-0 border-b-2 border-trace-blue/50 bg-trace-blue/[0.16] ps-[18px] pe-3 max-[899px]:ps-4 py-3 flex items-center max-[640px]:items-start gap-3.5 max-[640px]:gap-2.5">
      <CalendarClock size={22} strokeWidth={2.2} aria-hidden="true"
        className="text-trace-blue flex-shrink-0 max-[640px]:mt-0.5 max-[640px]:w-5 max-[640px]:h-5" />
      <p className="flex-1 min-w-0 m-0 text-small text-primary">
        <strong className="font-bold">{t('paidStartDay.bar.lead')}</strong>{' '}
        {t(owner ? 'paidStartDay.bar.ownerRest' : 'paidStartDay.bar.managerRest', { deadline })}
      </p>
      {owner && (
        <Link to={PLANS_LINK} data-testid="paid-start-day-subscribe"
          className="flex-shrink-0 rounded-lg bg-trace-blue hover:bg-trace-blue-hover text-white text-small font-semibold px-3.5 py-1.5 whitespace-nowrap transition-colors">
          {t('paidStartDay.bar.subscribe')}
        </Link>
      )}
    </div>
  )
}

// ── Popup ────────────────────────────────────────────────────────────────────

export function PaidStartDayPopup({ me }: { me: Me | null }) {
  const { t, i18n } = useTranslation()
  const navigate = useNavigate()
  const [closed, setClosed] = useState(closedThisLoad)
  const dialogRef = useRef<HTMLDivElement>(null)
  const buttonRef = useRef<HTMLButtonElement>(null)
  const titleId = useId()
  const bodyId = useId()
  const day = me?.paidStartDay
  const open = !!day && day.showPopup && !closed && (me?.role === 'owner' || me?.role === 'manager')
  const owner = !!day?.canChoosePlan && me?.role === 'owner'

  function close() {
    closedThisLoad = true
    setClosed(true)
  }
  const closeRef = useRef(close)
  closeRef.current = close

  function choose() {
    close()
    navigate(PLANS_LINK)
  }

  // Focus the main button on open; Esc closes (until the next page load); Tab / Shift+Tab stay inside; focus goes back on close.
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

  if (!open || !day) return null
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const deadline = deadlineFor(day, lang)
  const primary = cn('btn rounded-xl transition-colors w-full h-11 px-4 text-body font-semibold text-white',
    'bg-trace-blue hover:bg-trace-blue-hover hover:shadow-glow active:bg-trace-blue-active active:shadow-none')

  return (
    <div className="fixed inset-0 bg-black/55 flex items-center justify-center z-overlay p-4" data-testid="paid-start-day-popup-scrim">
      <div ref={dialogRef} role="dialog" aria-modal="true" aria-labelledby={titleId} aria-describedby={bodyId}
        dir={lang === 'ar' ? 'rtl' : 'ltr'} data-testid="paid-start-day-popup"
        className="w-[520px] max-w-full max-h-full overflow-y-auto bg-surface rounded-2xl shadow-e4 p-8 max-[640px]:p-6 flex flex-col gap-5 animate-fadeIn z-modal">
        <div className="w-12 h-12 rounded-xl bg-trace-blue/15 flex items-center justify-center" aria-hidden="true">
          <CalendarClock size={24} strokeWidth={2.2} className="text-trace-blue" />
        </div>
        <div className="flex flex-col gap-3">
          <h2 id={titleId} className="m-0 text-h3 font-bold text-primary">{t('paidStartDay.popup.title')}</h2>
          <p className="m-0 text-body font-semibold text-primary" data-testid="paid-start-day-plans">
            {t('paidStartDay.popup.plans')}
          </p>
          <p id={bodyId} className="m-0 text-body text-muted">
            {t(owner ? 'paidStartDay.popup.ownerDeadline' : 'paidStartDay.popup.managerDeadline', { deadline })}
          </p>
          <p className="m-0 text-small text-muted">{t('paidStartDay.popup.nothingDeleted')}</p>
        </div>
        {owner ? (
          <div className="flex flex-col gap-2">
            <button ref={buttonRef} type="button" onClick={choose} data-testid="paid-start-day-choose" className={primary}>
              {t('paidStartDay.popup.choose')}
            </button>
            <button type="button" onClick={close} data-testid="paid-start-day-later"
              className="btn rounded-xl w-full h-11 px-4 text-body font-semibold text-muted hover:text-primary hover:bg-trace-blue/10 transition-colors">
              {t('paidStartDay.popup.later')}
            </button>
          </div>
        ) : (
          <button ref={buttonRef} type="button" onClick={close} data-testid="paid-start-day-ok" className={primary}>
            {t('paidStartDay.popup.ok')}
          </button>
        )}
      </div>
    </div>
  )
}
