import { useEffect, useMemo, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { KeepView, ServerMessageError, getKeepView, saveKeepChoice } from '../../api'
import { Button, cn } from '../../components/ui'
import { BillingError, cairoDate } from './billingUi'
import KeepPiecesPicker from '../../components/freegate/KeepPiecesPicker'
import FreeKeepPanel from './FreeKeepPanel'

// Kashier S7b — "Choose what to keep". Shown in Settings › Billing only while a plan boundary is coming up (a scheduled
// downgrade / cancel at the period end, or a past-due store's move to Free + 7 days) AND the new plan would put
// something aside. Users (the owner locked), locations (main locked, with piece counts) and pieces per variant (keep N
// of what's in stock) with a running total against the new limit. Saving records the choice; nothing moves until the
// boundary, where the server re-checks it. Renders nothing otherwise.

export default function KeepPanel({ onSaved, onReady, bare = false }: {
  onSaved?: () => void
  /** Called once the view has loaded (rendered or not) — the tab's #keep scroll waits for it. */
  onReady?: () => void
  /** Inside the scheduled / cancel banner: no card of its own. */
  bare?: boolean
}) {
  const { t, i18n } = useTranslation()
  const [view, setView] = useState<KeepView | null>(null)
  const [users, setUsers] = useState<Record<string, boolean>>({})
  const [locations, setLocations] = useState<Record<string, boolean>>({})
  const [pieces, setPieces] = useState<Record<string, number>>({})
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  function load(v: KeepView | null) {
    setView(v)
    if (!v || !v.boundary) return
    setUsers(Object.fromEntries((v.users ?? []).map(u => [u.id, u.keep])))
    setLocations(Object.fromEntries((v.locations ?? []).map(l => [l.id, l.keep])))
    setPieces(Object.fromEntries((v.pieces?.variants ?? []).map(p => [p.variantId, p.keep])))
  }

  useEffect(() => {
    getKeepView().then(load).catch(() => setView(null)).finally(() => onReady?.())
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const totals = useMemo(() => {
    if (!view?.pieces) return { pieces: 0, users: 0, locations: 0 }
    const keptPieces = view.pieces.variants.reduce((n, v) => n + (pieces[v.variantId] ?? v.keep), 0)
    return {
      pieces: view.pieces.notHoldable + keptPieces,
      users: Object.values(users).filter(Boolean).length,
      locations: Object.values(locations).filter(Boolean).length,
    }
  }, [view, pieces, users, locations])

  if (view && !view.boundary) return <FreeKeepPanel />
  if (!view || !view.boundary || !view.limits) return null
  const limits = view.limits
  const over = {
    pieces: limits.pieces != null && view.pieces != null && view.pieces.counted > limits.pieces,
    users: limits.users != null && (view.users?.length ?? 0) > limits.users,
    locations: limits.locations != null && (view.locations?.length ?? 0) > limits.locations,
  }
  if (!over.pieces && !over.users && !over.locations) return null

  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const when = new Intl.DateTimeFormat(lang === 'ar' ? 'ar-EG' : 'en-GB',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'Africa/Cairo' }).format(new Date(view.boundary.at))

  async function save() {
    if (!view?.boundary) return
    setBusy(true)
    setMsg(null)
    setError(null)
    try {
      const next = await saveKeepChoice({
        boundaryKey: view.boundary.key,
        userIds: Object.entries(users).filter(([, k]) => k).map(([id]) => id),
        locationIds: Object.entries(locations).filter(([, k]) => k).map(([id]) => id),
        pieces,
      })
      load(next)
      setMsg(t('billing.keep.saved'))
      onSaved?.()
    } catch (e) {
      setError(e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('billing.keep.saveError'))
    } finally {
      setBusy(false)
    }
  }

  return (
    <section id="keep" aria-labelledby="billing-keep-title" data-testid="billing-keep"
      className={cn('flex flex-col gap-4 scroll-mt-4', !bare && 'rounded-2xl border border-warning/40 bg-surface px-6 max-sm:px-4 py-5')}>
      <div className="flex flex-col gap-1">
        <h3 id="billing-keep-title" className="text-body font-semibold text-primary">{t('billing.keep.title')}</h3>
        <p className="text-small text-muted">
          {t(`billing.keep.intro.${view.boundary.trigger}`, { when, plan: t(`settings.billing.plans.${view.boundary.planCode}`) })}
        </p>
        <p className="text-caption text-muted">{t('billing.keep.defaultRule')}</p>
        {view.applies === false && <p className="text-caption text-muted">{t('billing.keep.notApplied')}</p>}
        {view.chosen && <p className="text-caption text-muted" data-testid="billing-keep-chosen">{t('billing.keep.chosen')}</p>}
      </div>

      {((over.users && limits.users != null) || (over.locations && limits.locations != null)) && (
      <div className="grid gap-7 md:grid-cols-2">
      {over.users && limits.users != null && (
        <fieldset className="flex flex-col gap-2 min-w-0" data-testid="billing-keep-users">
          <legend className="w-full flex justify-between gap-2 pb-1.5 text-small font-semibold text-primary">
            <span>{t('billing.keep.users.title')}</span>{' '}
            <Count used={totals.users} limit={limits.users} />
          </legend>
          {(view.users ?? []).map(u => (
            <label key={u.id} className="flex items-center gap-2.5 min-h-[36px] border-b border-line last:border-b-0 text-small text-primary">
              <input type="checkbox" checked={users[u.id] ?? u.keep} disabled={u.locked}
                onChange={e => setUsers(s => ({ ...s, [u.id]: e.target.checked }))} />
              <span className="flex-1 min-w-0 truncate">{u.name}{' '}
                <span className="text-muted">· {t(`billing.keep.role.${u.role}`, { defaultValue: u.role })}</span></span>
              {u.locked && <span className="text-caption text-muted">{t('billing.keep.users.locked')}</span>}
            </label>
          ))}
          <p className="text-caption text-muted">{t('billing.keep.users.note')}</p>
        </fieldset>
      )}

      {over.locations && limits.locations != null && (
        <fieldset className="flex flex-col gap-2 min-w-0" data-testid="billing-keep-locations">
          <legend className="w-full flex justify-between gap-2 pb-1.5 text-small font-semibold text-primary">
            <span>{t('billing.keep.locations.title')}</span>{' '}
            <Count used={totals.locations} limit={limits.locations} />
          </legend>
          {(view.locations ?? []).map(l => (
            <div key={l.id} className="flex flex-col border-b border-line last:border-b-0">
              <label className="flex items-center gap-2.5 min-h-[36px] text-small text-primary">
                <input type="checkbox" checked={locations[l.id] ?? l.keep} disabled={l.locked}
                  onChange={e => setLocations(s => ({ ...s, [l.id]: e.target.checked }))} />
                <span className="flex-1 min-w-0 truncate">{l.name}{' '}
                  <span className="text-muted">· {t('billing.keep.locations.pieces', { count: l.pieces })}</span></span>
                {l.locked && <span className="text-caption text-muted">{t('billing.keep.locations.main')}</span>}
              </label>
              {!(locations[l.id] ?? l.keep) && (l.blockers ?? []).map((b, n) => (
                <p key={n} className="text-caption text-warning-text ps-6 pb-1.5" data-testid={`billing-keep-blocker-${l.id}-${n}`}>
                  {t('billing.keep.locations.archivedOn', { date: cairoDate(view.boundary!.at, i18n.language),
                    text: i18n.language === 'ar' ? b.textAr : b.textEn })}
                </p>
              ))}
              {!(locations[l.id] ?? l.keep) && (l.piecesHere ?? 0) > 0 && (
                <p className="text-caption text-muted ps-6 pb-1.5" data-testid={`billing-keep-pieces-here-${l.id}`}>
                  {t('billing.keep.locations.piecesHere', { count: l.piecesHere })}
                </p>
              )}
            </div>
          ))}
          <p className="text-caption text-muted">{t('billing.keep.locations.note')}</p>
        </fieldset>
      )}
      </div>
      )}

      {over.pieces && limits.pieces != null && view.pieces && (
        <div className="flex flex-col gap-2" data-testid="billing-keep-pieces">
          <p className="text-small font-semibold text-primary">{t('freeGate.settings.title')}</p>
          {view.pieces.lostDestroyed > 0 && (
            <p className="text-caption text-muted" data-testid="billing-keep-lost-note">
              {t('billing.keep.pieces.lostDestroyed', { count: view.pieces.lostDestroyed })}
            </p>
          )}
          <p className="text-caption text-muted">{t('freeGate.settings.boundaryNote', { date: when })}</p>
          {/* Free plan gate (2026-12-10): the same 3-method picker as the gate's step 3, saved as you go. */}
          <KeepPiecesPicker />
        </div>
      )}

      <div className="flex flex-wrap items-center gap-3">
        <Button onClick={save} disabled={busy} data-testid="billing-keep-save">{t('billing.keep.save')}</Button>
        {msg && <p role="status" className="text-small text-primary">{msg}</p>}
      </div>
      {error && <BillingError>{error}</BillingError>}
    </section>
  )
}

function Count({ used, limit }: { used: number; limit: number }) {
  const { t } = useTranslation()
  return (
    <span className={cn('text-caption font-normal', used > limit ? 'text-danger' : 'text-muted')} data-testid="billing-keep-count">
      {t('billing.keep.count', { used, limit })}
    </span>
  )
}
