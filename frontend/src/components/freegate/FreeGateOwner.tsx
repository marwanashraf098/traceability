import { useCallback, useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Check, Sparkles } from 'lucide-react'
import {
  FreeGateMe, FreeGateOwnerView, FreeGatePlan, KeepPiecesView, PlanChangeQuote, ServerMessageError,
  confirmFreeGate, getFreeGate, getPlanChangeQuote, isKashierPaymentUrl, logoutThisDevice, saveFreeGateLocations,
  saveFreeGateStep, saveFreeGateUsers, startCheckout, upgradePlan,
} from '../../api'
import { clearAccessToken } from '../../auth'
import {
  FitConfirmDialog, FitNote, IntervalToggle, SUPPORT_PHONE, cairoDate, countText, countTexts, egp, hostedUpgradeText,
  planMisses, smallestFitting,
} from '../../pages/settings/billingUi'
import { Button, Modal, Spinner, cn } from '../ui'
import KeepPiecesPicker from './KeepPiecesPicker'

// Free plan gate — the owner's full-screen setup (no sidebar): 1 Users (info), 2 Location (main warehouse kept, busy
// locations must be resolved first), 3 Pieces (the shared keep picker), 4 Confirm. Every step has the top bar ("Keep
// everything from EGP 999 / month" + Pay now); steps 1–3 have the "Skip all of this" panel with the smallest plan that
// keeps everything. The step is saved on the server; nothing moves until "Confirm and continue".
//
// Paid plan gate (2026-12-10): the same screen for a store that activated a paid plan (Plus / Pro) its usage doesn't
// fit — "Choose what to keep on <Plan>", the plan's limits, users / locations picked up to the limit when the plan
// allows more than one, and "Skip all of this" = the existing upgrade (quote + upgrade) to the smallest fitting plan,
// or "Need a bigger plan? Contact us on WhatsApp" while upgrades can't be bought (no saved card / changes off).

const STEPS = ['users', 'location', 'pieces', 'confirm'] as const

export default function FreeGateOwner({ onCleared }: { onCleared: () => Promise<FreeGateMe | null> }) {
  const { t, i18n } = useTranslation()
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const [view, setView] = useState<FreeGateOwnerView | null>(null)
  const [step, setStep] = useState(1)
  const [pieces, setPieces] = useState<KeepPiecesView | null>(null)
  const [plansOpen, setPlansOpen] = useState(false)
  const [paying, setPaying] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const [fitAsk, setFitAsk] = useState<FreeGatePlan | null>(null)
  const [saving, setSaving] = useState(false)
  // The plans dialog's Monthly / Yearly toggle (2026-12-11); a yearly paid gate only offers yearly.
  const [dialogInterval, setDialogInterval] = useState<'month' | 'year'>('month')
  const [fitInterval, setFitInterval] = useState<'month' | 'year'>('month')
  // An upgrade paid on Kashier's hosted page (no usable saved card): what it costs, before the page opens.
  const [hostedAsk, setHostedAsk] = useState<{ code: string; interval: 'month' | 'year'; quote: PlanChangeQuote } | null>(null)

  const reload = useCallback(async () => {
    const v = await getFreeGate()
    if (v.state !== 'setup') { await onCleared(); return null }
    const owner = v as FreeGateOwnerView
    setView(owner)
    return owner
  }, [onCleared])

  useEffect(() => {
    reload().then(v => { if (v) setStep(Math.min(4, Math.max(1, v.step))) })
      .catch(() => setError(t('freeGate.pieces.errors.generic')))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  function fail(e: unknown) {
    setError(e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('freeGate.pieces.errors.generic'))
  }

  async function go(next: number) {
    setError(null)
    setStep(next)
    window.scrollTo?.(0, 0)
    try { await saveFreeGateStep(next) } catch { /* the step is a convenience — the screen still moves */ }
    if (next === 2 || next === 4) reload().catch(fail)
  }

  async function pay(code: string, interval: 'month' | 'year') {
    setPaying(code)
    setError(null)
    try {
      const { redirectUrl } = await startCheckout(code, interval)
      if (!isKashierPaymentUrl(redirectUrl)) throw new Error('bad_redirect')
      window.location.assign(redirectUrl)
    } catch (e) {
      fail(e)
      setPaying(null)
    }
  }

  /**
   * Paid gate: the existing upgrade flow — a fresh quote, then the upgrade with the amount shown. With no usable saved
   * card the quote says `hosted`: the owner first sees what it costs, then pays on Kashier's page (2026-12-11).
   */
  async function upgrade(code: string, interval: 'month' | 'year', confirmed?: PlanChangeQuote) {
    setPaying(code)
    setError(null)
    setNotice(null)
    try {
      const q = confirmed ?? await getPlanChangeQuote(code, interval)
      if (!confirmed && q.hosted && !q.free) { setHostedAsk({ code, interval, quote: q }); setPaying(null); return }
      const r = await upgradePlan(code, interval, q.chargeMinor)
      if (r.status === 'redirect') {
        if (!r.redirectUrl || !isKashierPaymentUrl(r.redirectUrl)) throw new Error('bad_redirect')
        window.location.assign(r.redirectUrl)
        return
      }
      if (r.status === 'upgraded') { await onCleared(); return }
      if (r.status === 'checking') setNotice(t('freeGate.paid.checking'))
      else setError(t('freeGate.paid.declined'))
    } catch (e) {
      fail(e)
    }
    setPaying(null)
  }

  /**
   * Every "pay / upgrade" button: a plan that doesn't fit the store asks first (Choose <fitting> / Continue). The plans
   * dialog passes its toggle's interval; the other buttons are monthly — except on a yearly paid gate (yearly only).
   */
  function choosePlan(p: FreeGatePlan, asked = false, iv?: 'month' | 'year') {
    if (!view) return
    const interval: 'month' | 'year' = view.planInterval === 'year' ? 'year' : iv ?? 'month'
    if (!asked && planMisses(p.limits, view.counts).length > 0) { setFitAsk(p); setFitInterval(interval); return }
    setFitAsk(null)
    setPlansOpen(false)
    if (view.planCode && view.planCode !== 'free') upgrade(p.code, interval)
    else pay(p.code, interval)
  }

  async function saveUsers(ids: string[]) {
    setSaving(true)
    setError(null)
    try { await saveFreeGateUsers(ids); await reload() } catch (e) { fail(e) }
    setSaving(false)
  }

  async function saveLocations(ids: string[]) {
    setSaving(true)
    setError(null)
    try { await saveFreeGateLocations(ids); await reload() } catch (e) { fail(e) }
    setSaving(false)
  }

  async function signOut() {
    try { await logoutThisDevice() } catch { /* signing out anyway */ }
    clearAccessToken()
    window.location.href = '/login'
  }

  if (!view) {
    return (
      <main className="min-h-screen bg-bg flex items-center justify-center" data-testid="free-gate-owner">
        {error ? <p role="alert" className="text-small text-danger">{error}</p> : <Spinner />}
      </main>
    )
  }

  const plans = view.plans
  const cheapest = plans[0]
  const recommended = plans.find(p => p.code === view.recommendedPlan) ?? plans[plans.length - 1]
  const priceOf = (p?: FreeGatePlan) => (p ? `EGP ${egp(p.amountMinor, lang)}` : '')
  const yearlyOnly = view.planInterval === 'year'
  const shownInterval: 'month' | 'year' = yearlyOnly ? 'year' : dialogInterval
  const priceIn = (p: FreeGatePlan, iv: 'month' | 'year') =>
    `EGP ${egp(iv === 'year' ? (p.amountYearMinor ?? p.amountMinor) : p.amountMinor, lang)}`
  const free = view.limits ?? view.freeLimits
  const paidGate = !!view.planCode && view.planCode !== 'free'
  const planName = t(`settings.billing.plans.${view.planCode ?? 'free'}`, { defaultValue: view.planCode })
  // Paid gate: buying a bigger plan is possible only while upgrades are (save card on, a saved card, changes on).
  const canBuy = !paidGate || !!view.upgradesAvailable
  const smallest = smallestFitting(plans, view.counts)
  const owner = view.users.find(u => u.you) ?? view.users.find(u => u.keeps)
  const others = view.users.filter(u => u !== owner && !(paidGate && u.keeps))
  const keptOthers = view.users.filter(u => u !== owner && u.keeps)
  const date = cairoDate(view.hideAt, lang)
  const keptLocationIds = view.locations.filter(l => l.kept && !l.main).map(l => l.id)
  const keptLocationCount = view.locations.filter(l => l.kept).length

  return (
    <main dir={lang === 'ar' ? 'rtl' : 'ltr'} className="min-h-screen bg-bg flex flex-col" data-testid="free-gate-owner">
      {/* Top bar — every step. */}
      <div className="flex-shrink-0 bg-primary text-white px-5 py-3 flex flex-wrap items-center gap-3" data-testid="free-gate-topbar">
        <Sparkles size={18} aria-hidden className="text-trace-blue" />
        <p className="flex-1 min-w-0 m-0 text-small font-semibold">
          {paidGate
            ? (canBuy ? t('freeGate.paid.topBar')
              : <>{t('freeGate.paid.whatsapp')} <span dir="ltr" className="whitespace-nowrap">{SUPPORT_PHONE}</span></>)
            : t('freeGate.topBar.keep', { price: priceOf(cheapest) })}
        </p>
        {canBuy && plans.length > 0 && (
          <button type="button" onClick={() => setPlansOpen(true)} data-testid="free-gate-topbar-pay"
            className="rounded-lg bg-trace-blue hover:bg-trace-blue-hover text-white text-small font-semibold px-3.5 py-1.5">
            {t('freeGate.topBar.payNow')}
          </button>
        )}
        <button type="button" onClick={signOut} className="text-caption text-white/70 underline">{t('freeGate.topBar.signOut')}</button>
      </div>

      <div className="flex-1 w-full max-w-5xl mx-auto px-5 max-sm:px-3 py-8 flex flex-col gap-6">
        <header className="flex flex-col gap-2">
          <p className="text-caption text-muted uppercase tracking-wider">{t('freeGate.stepOf', { step })}</p>
          <h1 className="text-h1 text-primary" data-testid="free-gate-title">
            {paidGate ? t('freeGate.paid.title', { plan: planName }) : t('freeGate.title')}
          </h1>
          <p className="text-small text-muted max-w-3xl">
            {paidGate
              ? t('freeGate.paid.intro', { plan: planName, ...countTexts(free, t) })
              : t('freeGate.intro', countTexts(free, t))}
          </p>
          <ol className="flex flex-wrap gap-2 mt-1" aria-label={t('freeGate.stepOf', { step })}>
            {STEPS.map((s, i) => (
              <li key={s} aria-current={step === i + 1 ? 'step' : undefined}
                className={cn('rounded-full px-3 py-1 text-caption font-semibold border',
                  step === i + 1 ? 'border-trace-blue bg-trace-blue text-white'
                    : step > i + 1 ? 'border-success/40 bg-success/[0.08] text-success-text' : 'border-line text-muted')}>
                {step > i + 1 && <Check size={12} aria-hidden className="inline me-1" />}
                {i + 1}. {t(`freeGate.steps.${s}`)}
              </li>
            ))}
          </ol>
        </header>

        <div className={cn('grid gap-6', step < 4 && 'lg:grid-cols-[1fr_320px]')}>
          <section className="rounded-2xl border border-line bg-surface p-6 max-sm:p-4 flex flex-col gap-4 min-w-0">
            {step === 1 && (
              <div className="flex flex-col gap-4" data-testid="free-gate-step-users">
                <h2 className="text-h2 text-primary">{t('freeGate.users.title')}</h2>
                <p className="text-small text-muted">
                  {!paidGate ? t('freeGate.users.body', { limit: free.users ?? 1 })
                    : view.canPickUsers ? t('freeGate.paid.usersPick', { plan: planName, limit: free.users ?? '∞' })
                      : t('freeGate.paid.usersInfo', { plan: planName, limit: free.users ?? 1 })}
                </p>
                {paidGate && view.canPickUsers && (
                  <p className="text-caption text-muted" data-testid="free-gate-users-count">
                    {t('freeGate.paid.usersCount', { kept: keptOthers.length + (owner ? 1 : 0), limit: free.users ?? '∞' })}
                  </p>
                )}
                <ul className="rounded-xl border border-line divide-y divide-line">
                  {owner && (
                    <li className="flex items-center gap-3 px-3 py-2.5">
                      <span className="flex-1 text-small text-primary font-semibold"><bdi>{owner.name}</bdi></span>
                      <span className="text-caption text-success-text font-semibold">{t('freeGate.users.you')}</span>
                    </li>
                  )}
                  {paidGate && view.canPickUsers ? view.users.filter(u => u !== owner).map(u => {
                    const full = free.users != null && keptOthers.length + 1 >= free.users
                    return (
                      <li key={u.id} className="flex items-center gap-3 px-3 py-2.5" data-testid={`free-gate-user-${u.id}`}>
                        <input type="checkbox" checked={u.keeps} disabled={saving || (!u.keeps && full)}
                          aria-label={u.name}
                          onChange={e => saveUsers(e.target.checked ? [...keptOthers.map(k => k.id), u.id]
                            : keptOthers.filter(k => k.id !== u.id).map(k => k.id))} />
                        <span className="flex-1 text-small text-primary"><bdi>{u.name}</bdi>{' '}
                          <span className="text-muted">· {t(`billing.keep.role.${u.role}`, { defaultValue: u.role })}</span></span>
                        <span className={cn('text-caption', u.keeps ? 'text-success-text font-semibold' : 'text-muted')}>
                          {u.keeps ? t('freeGate.paid.keeps') : t('freeGate.users.signedOut')}
                        </span>
                      </li>
                    )
                  }) : others.map(u => (
                    <li key={u.id} className="flex items-center gap-3 px-3 py-2.5">
                      <span className="flex-1 text-small text-primary"><bdi>{u.name}</bdi>{' '}
                        <span className="text-muted">· {t(`billing.keep.role.${u.role}`, { defaultValue: u.role })}</span></span>
                      <span className="text-caption text-muted">{t('freeGate.users.signedOut')}</span>
                    </li>
                  ))}
                </ul>
                {!paidGate && <Nudge plans={plans} />}
              </div>
            )}

            {step === 2 && (
              <div className="flex flex-col gap-4" data-testid="free-gate-step-location">
                <h2 className="text-h2 text-primary">{t('freeGate.location.title')}</h2>
                <p className="text-small text-muted">
                  {!paidGate ? t('freeGate.location.body', { limit: free.locations ?? 1 })
                    : view.canPickLocations ? t('freeGate.paid.locationsPick', { plan: planName, limit: free.locations ?? '∞' })
                      : t('freeGate.paid.locationsInfo', { plan: planName, limit: free.locations ?? 1 })}
                </p>
                {paidGate && view.canPickLocations && (
                  <p className="text-caption text-muted" data-testid="free-gate-locations-count">
                    {t('freeGate.paid.locationsCount', { kept: keptLocationCount, limit: free.locations ?? '∞' })}
                  </p>
                )}
                <ul className="flex flex-col gap-2">
                  {view.locations.map(l => (
                    <li key={l.id} data-testid={`free-gate-location-${l.id}`}
                      className={cn('rounded-xl border px-4 py-3 flex flex-col gap-1.5',
                        l.kept ? 'border-trace-blue bg-trace-blue/[0.06]' : (l.blockers?.length ?? 0) > 0 ? 'border-warning/50 bg-warning/[0.06]' : 'border-line')}>
                      <div className="flex items-center gap-3">
                        {paidGate && view.canPickLocations ? (
                          <input type="checkbox" checked={l.kept} aria-label={l.name}
                            data-testid={`free-gate-location-pick-${l.id}`}
                            disabled={saving || l.main
                              || (!l.kept && free.locations != null && keptLocationCount >= free.locations)}
                            onChange={e => saveLocations(e.target.checked ? [...keptLocationIds, l.id]
                              : keptLocationIds.filter(id => id !== l.id))} />
                        ) : (
                          <input type="radio" checked={l.kept} readOnly disabled aria-label={l.name} />
                        )}
                        <span className="flex-1 text-small font-semibold text-primary"><bdi>{l.name}</bdi></span>
                        <span className="text-caption text-muted">{t('freeGate.location.pieces', { count: l.pieces })}</span>
                        <span className={cn('text-caption font-semibold', l.kept ? 'text-trace-blue' : 'text-muted')}>
                          {l.kept ? t('freeGate.location.kept') : t('freeGate.location.archived')}
                        </span>
                      </div>
                      {!l.kept && (l.blockers ?? []).map((b, n) => (
                        <p key={n} className="text-caption text-primary" data-testid={`free-gate-blocker-${l.id}-${n}`}>
                          {t('freeGate.location.archivedNote', { text: lang === 'ar' ? b.textAr : b.textEn })}
                        </p>
                      ))}
                      {!l.kept && (l.piecesHere ?? 0) > 0 && (
                        <p className="text-caption text-muted" data-testid={`free-gate-pieces-here-${l.id}`}>
                          {t('freeGate.location.piecesHere', { count: l.piecesHere })}
                        </p>
                      )}
                    </li>
                  ))}
                </ul>
              </div>
            )}

            {step === 3 && (
              <div className="flex flex-col gap-4" data-testid="free-gate-step-pieces">
                <h2 className="text-h2 text-primary">{t('freeGate.pieces.title')}</h2>
                <KeepPiecesPicker onView={setPieces} onDone={() => go(4)} />
              </div>
            )}

            {step === 4 && (
              <Confirm view={view} date={date} priceOf={priceOf} recommended={recommended} paying={paying}
                paidGate={paidGate} canBuy={canBuy}
                onPay={code => { const p = plans.find(x => x.code === code); if (p) choosePlan(p) }}
                onBack={() => go(3)} onPlans={() => setPlansOpen(true)} onConfirmed={onCleared} />
            )}

            {error && <p role="alert" className="text-small text-danger" data-testid="free-gate-error">{error}</p>}
            {notice && <p role="status" className="text-small text-primary" data-testid="free-gate-notice">{notice}</p>}

            {step < 4 && (
              <div className="flex items-center justify-between gap-3 pt-2 border-t border-line">
                <Button variant="secondary" onClick={() => go(step - 1)} disabled={step === 1}>{t('freeGate.confirm.back')}</Button>
                <Button onClick={() => go(step + 1)}
                  disabled={step === 3 && !(pieces?.fits ?? false)}>
                  {t('freeGate.confirm.continue')}
                </Button>
              </div>
            )}
          </section>

          {step < 4 && paidGate && !canBuy && (
            <aside className="rounded-2xl bg-primary text-white p-6 flex flex-col gap-3 h-fit" data-testid="free-gate-skip">
              <h2 className="text-h3">{t('freeGate.skip.title')}</h2>
              <p className="text-small text-white/80" data-testid="free-gate-skip-whatsapp">
                {t('freeGate.paid.whatsapp')}{' '}
                <span dir="ltr" className="font-semibold whitespace-nowrap">{SUPPORT_PHONE}</span>
              </p>
              <p className="text-caption text-white/60">{t('freeGate.deadline', { date: cairoDate(view.defaultAt, lang) })}</p>
            </aside>
          )}
          {step < 4 && paidGate && canBuy && (smallest ?? recommended) && (
            <aside className="rounded-2xl bg-primary text-white p-6 flex flex-col gap-3 h-fit" data-testid="free-gate-skip">
              <h2 className="text-h3">{t('freeGate.skip.title')}</h2>
              <p className="text-small text-white/80">
                {smallest
                  ? t('freeGate.paid.skipBody', { plan: t(`settings.billing.plans.${smallest.code}`), ...countTexts(view.counts, t) })
                  : t('freeGate.skip.bodyNoFit', { plan: t(`settings.billing.plans.${recommended.code}`) })}
              </p>
              <button type="button" disabled={paying != null} onClick={() => choosePlan(smallest ?? recommended)}
                data-testid="free-gate-skip-pay"
                className="rounded-lg bg-trace-blue hover:bg-trace-blue-hover text-white text-small font-semibold px-4 py-2.5 disabled:opacity-60">
                {t('freeGate.paid.upgradeNow', { plan: t(`settings.billing.plans.${(smallest ?? recommended).code}`) })}
              </button>
              <button type="button" onClick={() => setPlansOpen(true)} className="text-small underline text-white/80">
                {t('freeGate.skip.seeAll')}
              </button>
              <p className="text-caption text-white/60">{t('freeGate.deadline', { date: cairoDate(view.defaultAt, lang) })}</p>
            </aside>
          )}
          {step < 4 && !paidGate && recommended && (
            <aside className="rounded-2xl bg-primary text-white p-6 flex flex-col gap-3 h-fit" data-testid="free-gate-skip">
              <h2 className="text-h3">{t('freeGate.skip.title')}</h2>
              <p className="text-small text-white/80">
                {recommended.fits
                  ? t('freeGate.skip.body', { plan: t(`settings.billing.plans.${recommended.code}`), ...countTexts(view.counts, t) })
                  : t('freeGate.skip.bodyNoFit', { plan: t(`settings.billing.plans.${recommended.code}`) })}
              </p>
              <button type="button" disabled={paying != null} onClick={() => choosePlan(recommended)} data-testid="free-gate-skip-pay"
                className="rounded-lg bg-trace-blue hover:bg-trace-blue-hover text-white text-small font-semibold px-4 py-2.5 disabled:opacity-60">
                {t('freeGate.skip.payNow', { price: priceOf(recommended) })}
              </button>
              <button type="button" onClick={() => setPlansOpen(true)} className="text-small underline text-white/80">
                {t('freeGate.skip.seeAll')}
              </button>
              <p className="text-caption text-white/60">{t('freeGate.deadline', { date: cairoDate(view.defaultAt, lang) })}</p>
            </aside>
          )}
        </div>
      </div>

      {plansOpen && (
        <Modal title={t('freeGate.plansDialog.title')} onClose={() => setPlansOpen(false)}>
          {!yearlyOnly && (
            <div className="mb-3" data-testid="free-gate-plans-interval">
              <IntervalToggle value={dialogInterval} onChange={setDialogInterval} />
            </div>
          )}
          <ul className="flex flex-col gap-2" data-testid="free-gate-plans">
            {plans.map(p => (
              <li key={p.code} className={cn('rounded-xl border px-4 py-3 flex items-center gap-3',
                p.code === recommended?.code ? 'border-trace-blue' : 'border-line')}>
                <div className="flex-1 min-w-0">
                  <p className="text-small font-semibold text-primary">
                    {t(`settings.billing.plans.${p.code}`)} · {shownInterval === 'year'
                      ? t('freeGate.plansDialog.perYear', { price: priceIn(p, 'year') })
                      : t('freeGate.plansDialog.perMonth', { price: priceIn(p, 'month') })}
                    {p.code === recommended?.code && <span className="ms-2 text-caption text-trace-blue">{t('freeGate.confirm.recommended')}</span>}
                  </p>
                  <p className="text-caption text-muted">{t('freeGate.plansDialog.limits', countTexts(p.limits, t))}</p>
                  <FitNote plan={p} counts={view.counts} smallest={smallest?.code ?? null} testId={`free-gate-plans-${p.code}`} />
                </div>
                <Button size="sm" onClick={() => choosePlan(p, false, shownInterval)} disabled={paying != null} loading={paying === p.code}>
                  {paidGate ? t('freeGate.paid.upgradeNow', { plan: t(`settings.billing.plans.${p.code}`) })
                    : t('freeGate.plansDialog.pay', { price: priceIn(p, shownInterval) })}
                </Button>
              </li>
            ))}
          </ul>
        </Modal>
      )}
      {fitAsk && (
        <FitConfirmDialog plan={fitAsk} fitting={smallest} onClose={() => setFitAsk(null)}
          onFitting={p => choosePlan(p, true, fitInterval)} onContinue={p => choosePlan(p, true, fitInterval)} />
      )}
      {hostedAsk && (
        <Modal title={t('settings.billing.change.upgradeTitle', { plan: t(`settings.billing.plans.${hostedAsk.code}`) })}
          onClose={() => paying == null && setHostedAsk(null)}>
          <div className="space-y-3" data-testid="free-gate-hosted-upgrade">
            <p className="text-small text-primary">{hostedUpgradeText(hostedAsk.quote, t, lang)}</p>
            <div className="flex flex-wrap justify-end gap-2 pt-1">
              <Button variant="secondary" onClick={() => setHostedAsk(null)} disabled={paying != null}>
                {t('settings.billing.change.back')}
              </Button>
              <Button onClick={() => upgrade(hostedAsk.code, hostedAsk.interval, hostedAsk.quote)}
                loading={paying === hostedAsk.code} disabled={paying != null}>
                {t('settings.billing.change.confirmUpgradeHosted', { amount: egp(hostedAsk.quote.chargeMinor, lang) })}
              </Button>
            </div>
          </div>
        </Modal>
      )}
    </main>
  )
}

function Nudge({ plans }: { plans: FreeGatePlan[] }) {
  const { t } = useTranslation()
  const plus = plans.find(p => p.code === 'plus')?.limits.users
  const pro = plans.find(p => p.code === 'pro')?.limits.users
  if (plus == null || pro == null) return null
  return <p className="text-caption text-muted" data-testid="free-gate-users-nudge">{t('freeGate.users.nudge', { plus, pro })}</p>
}

function Confirm({ view, date, priceOf, recommended, paying, paidGate, canBuy, onPay, onBack, onPlans, onConfirmed }: {
  view: FreeGateOwnerView
  date: string
  paidGate: boolean
  canBuy: boolean
  priceOf: (p?: FreeGatePlan) => string
  recommended?: FreeGatePlan
  paying: string | null
  onPay: (code: string) => void
  onBack: () => void
  onPlans: () => void
  onConfirmed: () => Promise<FreeGateMe | null>
}) {
  const { t, i18n } = useTranslation()
  const [ack, setAck] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const c = view.confirm
  const owner = view.users.find(u => u.keeps)

  async function confirm() {
    setBusy(true)
    setError(null)
    try {
      await confirmFreeGate(true)
      await onConfirmed()
    } catch (e) {
      setError(e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('freeGate.pieces.errors.generic'))
      setBusy(false)
    }
  }

  const removes = (p: FreeGatePlan) => {
    const parts = [
      p.removes.users > 0 ? t('freeGate.confirm.removeUsers', { count: p.removes.users }) : null,
      p.removes.locations > 0 ? t('freeGate.confirm.removeLocations', { count: p.removes.locations }) : null,
      p.removes.pieces > 0 ? t('freeGate.confirm.removePieces', { count: p.removes.pieces }) : null,
    ].filter(Boolean)
    return parts.length === 0 ? t('freeGate.confirm.keepsAll') : t('freeGate.confirm.stillRemoves', { what: parts.join(', ') })
  }

  return (
    <div className="flex flex-col gap-5" data-testid="free-gate-step-confirm">
      <h2 className="text-h2 text-primary">{t('freeGate.confirm.title')}</h2>
      <div className="grid gap-4 md:grid-cols-2">
        <div className="rounded-xl border border-success/40 bg-success/[0.05] p-4 flex flex-col gap-2">
          <h3 className="text-small font-semibold text-success-text">{t('freeGate.confirm.keep')}</h3>
          <ul className="text-small text-primary flex flex-col gap-1 list-disc ps-5">
            {owner && <li>{t('freeGate.confirm.keepUser', { name: owner.name })}</li>}
            {paidGate && view.users.filter(u => u !== owner && u.keeps).map(u => <li key={u.id}><bdi>{u.name}</bdi></li>)}
            {paidGate && (c.keptLocations ?? []).length > 0
              ? (c.keptLocations ?? []).map(n => <li key={n}>{t('freeGate.confirm.keepLocation', { name: n })}</li>)
              : c.keptLocation && <li>{t('freeGate.confirm.keepLocation', { name: c.keptLocation })}</li>}
            <li>{t('freeGate.confirm.keepPieces', { count: c.total, sellable: c.sellableKept, always: c.alwaysKept })}</li>
          </ul>
        </div>
        <div className="rounded-xl border border-warning/40 bg-warning/[0.05] p-4 flex flex-col gap-2" data-testid="free-gate-aside">
          <h3 className="text-small font-semibold text-warning-text">
            {paidGate ? t('freeGate.paid.aside') : t('freeGate.confirm.aside')}
          </h3>
          <ul className="text-small text-primary flex flex-col gap-1 list-disc ps-5">
            {c.signedOut > 0 && <li>{t('freeGate.confirm.usersOut', { count: c.signedOut })}</li>}
            {c.archived > 0 && <li>{t('freeGate.confirm.locationsArchived', { count: c.archived })}</li>}
            {(c.actions ?? []).map((a, n) => (
              <li key={`a${n}`} data-testid={`free-gate-action-${n}`}>{i18n.language === 'ar' ? a.textAr : a.textEn}</li>
            ))}
            {c.held > 0 && <li>{t('freeGate.confirm.piecesHeld', { count: c.held })}</li>}
            {c.held > 0 && <li>{t('freeGate.confirm.shopify', { count: c.held, date })}</li>}
            {!paidGate && <li>{t('freeGate.confirm.features')}</li>}
          </ul>
        </div>
      </div>

      {paidGate && !canBuy ? (
        <p className="rounded-2xl bg-primary text-white p-5 text-small" data-testid="free-gate-pay-panel-whatsapp">
          {t('freeGate.paid.whatsapp')} <span dir="ltr" className="font-semibold whitespace-nowrap">{SUPPORT_PHONE}</span>
        </p>
      ) : (
      <div className="rounded-2xl bg-primary text-white p-5 flex flex-col gap-3" data-testid="free-gate-pay-panel">
        <h3 className="text-h3">{t('freeGate.confirm.payTitle')}</h3>
        <ul className="grid gap-2 sm:grid-cols-3">
          {view.plans.map(p => (
            <li key={p.code} data-testid={`free-gate-plan-${p.code}`}
              className={cn('rounded-xl border p-3 flex flex-col gap-1',
                p.code === recommended?.code ? 'border-trace-blue bg-trace-blue/20' : 'border-white/20')}>
              <span className="text-small font-semibold">
                {t(`settings.billing.plans.${p.code}`)} · {priceOf(p)}
                {p.code === recommended?.code && <span className="ms-2 text-caption">{t('freeGate.confirm.recommended')}</span>}
              </span>
              <span className="text-caption text-white/75">{removes(p)}</span>
            </li>
          ))}
        </ul>
        {recommended && (
          <button type="button" disabled={paying != null} onClick={() => onPay(recommended.code)} data-testid="free-gate-pay-big"
            className="rounded-xl bg-trace-blue hover:bg-trace-blue-hover text-white text-body font-semibold px-5 py-3 disabled:opacity-60">
            {paidGate ? t('freeGate.paid.upgradeNow', { plan: t(`settings.billing.plans.${recommended.code}`) })
              : t('freeGate.confirm.payBig', { plan: t(`settings.billing.plans.${recommended.code}`), price: priceOf(recommended) })}
          </button>
        )}
      </div>
      )}

      <label className="flex items-start gap-3 text-small text-primary" data-testid="free-gate-ack">
        <input type="checkbox" checked={ack} onChange={e => setAck(e.target.checked)} className="mt-1" />
        <span>{t('freeGate.confirm.ack', { pieces: c.held, piecesText: countText('pieces', c.held, t), date,
                                           usersText: countText('users', c.signedOut, t) })}</span>
      </label>

      {error && <p role="alert" className="text-small text-danger" data-testid="free-gate-confirm-error">{error}</p>}

      <div className="flex flex-wrap items-center justify-between gap-3 pt-2 border-t border-line">
        <Button variant="secondary" onClick={onBack}>{t('freeGate.confirm.back')}</Button>
        <div className="flex flex-wrap gap-2">
          {canBuy && <Button variant="secondary" onClick={onPlans}>{t('freeGate.confirm.payInstead')}</Button>}
          <Button onClick={confirm} disabled={!ack || busy || !c.fits} loading={busy}>
            {t('freeGate.confirm.confirmContinue')}
          </Button>
        </div>
      </div>
    </div>
  )
}
