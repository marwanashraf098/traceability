import { useState, useEffect, useCallback } from 'react'
import { useTranslation } from 'react-i18next'
import { getAccessToken } from '../../auth'

function authHeaders(): Record<string, string> {
  const t = getAccessToken()
  return t ? { Authorization: `Bearer ${t}` } : {}
}

interface Location {
  id: string
  name: string
  type: string
  is_default: boolean
  is_fulfillment?: boolean
  /** Issue 2: while stock sits here (non-main locations only). */
  shopify_sync_mode?: 'remove' | 'leave'
  shopify_location_id: string | null
  shopify_sync_status: 'unsynced' | 'pending' | 'linked' | 'error'
  shopify_sync_error: string | null
  shopify_synced_at: string | null
}

const SYNC_BADGE: Record<string, { cls: string; dot: string }> = {
  unsynced: { cls: 'badge-gray',   dot: 'bg-secondary' },
  pending:  { cls: 'badge-yellow', dot: 'bg-warning' },
  linked:   { cls: 'badge-green',  dot: 'bg-success' },
  error:    { cls: 'badge-red',    dot: 'bg-danger' },
}

function SyncBadge({ status, error }: { status: string; error?: string | null }) {
  const { t } = useTranslation()
  const { cls } = SYNC_BADGE[status] ?? SYNC_BADGE.unsynced
  return (
    <span className={`badge ${cls}`} title={error ?? ''}>
      {t(`locations.syncStatus.${status}`, status)}
    </span>
  )
}

/** Kashier S6b — a coded refusal's message in the UI language (LOCATION_LIMIT_REACHED, LOCATION_NOT_EMPTY, …). */
async function serverMessage(res: Response, lang: string): Promise<string | null> {
  const body = await res.json().catch(() => null) as { message_en?: string; message_ar?: string; detail?: string } | null
  return (lang === 'ar' ? body?.message_ar : body?.message_en) || body?.detail || null
}

/**
 * Kashier S6b — "Archive" (owner / manager): only a location with no pieces in stock and no open transfer to it; never
 * the main warehouse or the default location. An archived location no longer counts toward the plan's location limit.
 * 2026-12-12: when everything left there was moved there for good (transferred out) and no transfer is open, the
 * refusal carries `canConfirmGone` — the owner / manager can confirm those pieces are gone and archive anyway (they
 * keep their history; nothing about them changes). Otherwise the refusal (Bring back) stands.
 */
function ArchiveButton({ loc, onArchived }: { loc: Location; onArchived: () => void }) {
  const { t, i18n } = useTranslation()
  const [busy, setBusy] = useState(false)
  const [err, setErr] = useState<string | null>(null)
  const [goneCount, setGoneCount] = useState<number | null>(null)
  const [confirmed, setConfirmed] = useState(false)
  if (loc.is_fulfillment || loc.is_default) return null
  async function archive(transferredOutGone: boolean) {
    setBusy(true); setErr(null)
    try {
      const res = await fetch(`/api/v1/locations/${loc.id}/archive`, {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify(transferredOutGone ? { transferredOutGone: true } : {}),
      })
      if (!res.ok) {
        const body = await res.json().catch(() => null) as {
          message_en?: string; message_ar?: string; detail?: string
          details?: { canConfirmGone?: boolean; transferredOut?: number }
        } | null
        setErr((i18n.language === 'ar' ? body?.message_ar : body?.message_en) || body?.detail || t('common.error'))
        setGoneCount(body?.details?.canConfirmGone ? (body.details.transferredOut ?? 0) : null)
        setConfirmed(false)
        return
      }
      setGoneCount(null)
      onArchived()
    } catch {
      setErr(t('common.error'))
    } finally {
      setBusy(false)
    }
  }
  return (
    <div>
      <button type="button" onClick={() => archive(false)} disabled={busy} className="btn btn-ghost text-small"
        data-testid={`archive-${loc.id}`}>
        {t('locations.archive')}
      </button>
      {err && <p className="text-xs text-danger mt-0.5 max-w-xs" role="alert" data-testid={`archive-error-${loc.id}`}>{err}</p>}
      {goneCount !== null && (
        <div className="mt-1 max-w-xs" data-testid={`archive-gone-${loc.id}`}>
          <label className="flex items-start gap-1.5 text-xs">
            <input type="checkbox" checked={confirmed} onChange={e => setConfirmed(e.target.checked)}
              data-testid={`archive-gone-confirm-${loc.id}`} />
            <span>{t('locations.archiveGoneConfirm', { count: goneCount })}</span>
          </label>
          <button type="button" onClick={() => archive(true)} disabled={busy || !confirmed}
            className="btn btn-ghost text-small mt-1" data-testid={`archive-gone-submit-${loc.id}`}>
            {t('locations.archiveGoneSubmit')}
          </button>
        </div>
      )}
    </div>
  )
}

function CreateForm({ onCreated }: { onCreated: () => void }) {
  const { t, i18n } = useTranslation()
  const [name, setName]   = useState('')
  const [busy, setBusy]   = useState(false)
  const [err,  setErr]    = useState<string | null>(null)
  const [open, setOpen]   = useState(false)

  async function submit(e: React.FormEvent) {
    e.preventDefault()
    if (!name.trim()) return
    setBusy(true)
    setErr(null)
    try {
      const res = await fetch('/api/v1/locations', {
        method:  'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body:    JSON.stringify({ name: name.trim() }),
      })
      if (!res.ok) {
        throw new Error(await serverMessage(res, i18n.language) ?? res.statusText)
      }
      setName('')
      setOpen(false)
      onCreated()
    } catch (e: unknown) {
      setErr(e instanceof Error ? e.message : t('common.error'))
    } finally {
      setBusy(false)
    }
  }

  if (!open) {
    return (
      <button onClick={() => setOpen(true)} className="btn btn-brand text-small">
        {t('locations.addLocation')}
      </button>
    )
  }

  return (
    <form onSubmit={submit} className="card p-4 space-y-3 max-w-sm">
      <h3 className="font-medium text-primary text-small">{t('locations.newTitle')}</h3>
      <input
        type="text"
        value={name}
        onChange={e => setName(e.target.value)}
        placeholder={t('locations.namePlaceholder')}
        className="input text-small w-full"
        autoFocus
        disabled={busy}
      />
      {err && <p className="text-xs text-danger" role="alert" data-testid="location-create-error">{err}</p>}
      <div className="flex gap-2">
        <button type="submit" disabled={busy || !name.trim()} className="btn btn-brand text-small">
          {busy ? t('common.loading') : t('locations.create')}
        </button>
        <button type="button" onClick={() => { setOpen(false); setErr(null) }}
          className="btn btn-ghost text-small">{t('common.cancel')}</button>
      </div>
      <p className="text-xs text-muted">{t('locations.shopifySyncNote')}</p>
    </form>
  )
}

/**
 * Issue 2 — "While stock is here": Remove from Shopify (default) / Leave Shopify unchanged. A
 * transfer snapshots this when it is sent, so a change applies to the next transfer.
 */
function SyncModeSelect({ loc, onSaved }: { loc: Location; onSaved: (mode: 'remove' | 'leave') => void }) {
  const { t, i18n } = useTranslation()
  const [busy, setBusy] = useState(false)
  const [err, setErr] = useState<string | false>(false)
  if (loc.is_fulfillment) {
    return <span className="text-xs text-muted">{t('locations.syncMode.mainNa')}</span>
  }
  async function change(mode: 'remove' | 'leave') {
    setBusy(true); setErr(false)
    try {
      const res = await fetch(`/api/v1/locations/${loc.id}/shopify-sync-mode`, {
        method: 'PUT',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode }),
      })
      if (!res.ok) {
        // Bazar B8: a location with an unsent bazar refuses the other mode (409 with a coded message) — show it.
        const body = await res.json().catch(() => null) as { message_en?: string; message_ar?: string } | null
        const msg = i18n.language === 'ar' ? body?.message_ar : body?.message_en
        setErr(msg || t('common.error'))
        return
      }
      onSaved(mode)
    } catch {
      setErr(t('common.error'))
    } finally {
      setBusy(false)
    }
  }
  return (
    <div>
      <select
        className="input text-small"
        aria-label={t('locations.syncMode.label')}
        value={loc.shopify_sync_mode ?? 'remove'}
        disabled={busy}
        onChange={e => change(e.target.value as 'remove' | 'leave')}
        data-testid={`sync-mode-${loc.id}`}
      >
        <option value="remove">{t('locations.syncMode.remove')}</option>
        <option value="leave">{t('locations.syncMode.leave')}</option>
      </select>
      {err && <p className="text-xs text-danger mt-0.5" role="alert">{err}</p>}
    </div>
  )
}

export default function LocationsTab() {
  const { t } = useTranslation()
  const [locations, setLocations] = useState<Location[]>([])
  const [loading, setLoading]     = useState(false)
  const [error, setError]         = useState<string | null>(null)

  const load = useCallback(async () => {
    setLoading(true)
    setError(null)
    try {
      const res = await fetch('/api/v1/locations', { headers: authHeaders() })
      if (!res.ok) throw new Error(res.statusText)
      setLocations(await res.json())
    } catch {
      setError(t('common.error'))
    } finally {
      setLoading(false)
    }
  }, [t])

  useEffect(() => { load() }, [load])

  return (
    <div className="space-y-5">
      <div className="flex items-center justify-between gap-4">
        <h2 className="text-h3 text-primary">{t('settings.tabs.locationsSubtitle')}</h2>
        <CreateForm onCreated={load} />
      </div>

      {loading && <p className="text-small text-muted">{t('common.loading')}</p>}
      {error   && <p className="text-small text-danger">{error}</p>}

      {!loading && !error && locations.length === 0 && (
        <div className="card p-8 text-center text-muted text-small">{t('locations.empty')}</div>
      )}

      {!loading && !error && locations.length > 0 && (
        <div className="card overflow-hidden">
          <table className="w-full">
            <thead>
              <tr>
                <th className="tbl-header text-start">{t('locations.col.name')}</th>
                <th className="tbl-header text-start">{t('locations.col.type')}</th>
                <th className="tbl-header text-start">{t('locations.col.shopifySync')}</th>
                <th className="tbl-header text-start">{t('locations.col.shopifyId')}</th>
                <th className="tbl-header text-start">{t('locations.col.syncedAt')}</th>
                <th className="tbl-header text-start">{t('locations.syncMode.label')}</th>
                <th className="tbl-header text-start"><span className="sr-only">{t('locations.archive')}</span></th>
              </tr>
            </thead>
            <tbody>
              {locations.map(loc => (
                <tr key={loc.id} className="tbl-row">
                  <td className="tbl-cell">
                    <div className="font-medium text-primary">{loc.name}</div>
                    {loc.is_default && (
                      <span className="text-xs text-muted">{t('locations.default')}</span>
                    )}
                  </td>
                  <td className="tbl-cell text-muted capitalize">{loc.type}</td>
                  <td className="tbl-cell">
                    <SyncBadge status={loc.shopify_sync_status} error={loc.shopify_sync_error} />
                    {loc.shopify_sync_status === 'error' && loc.shopify_sync_error && (
                      <div className="text-xs text-danger mt-0.5 max-w-xs truncate"
                           title={loc.shopify_sync_error}>
                        {loc.shopify_sync_error}
                      </div>
                    )}
                  </td>
                  <td className="tbl-cell text-muted text-xs font-mono">
                    {loc.shopify_location_id ?? t('common.na')}
                  </td>
                  <td className="tbl-cell text-muted text-xs">
                    {loc.shopify_synced_at
                      ? new Date(loc.shopify_synced_at).toLocaleString()
                      : t('common.na')}
                  </td>
                  <td className="tbl-cell">
                    <SyncModeSelect loc={loc} onSaved={mode =>
                      setLocations(prev => prev.map(l => l.id === loc.id ? { ...l, shopify_sync_mode: mode } : l))} />
                  </td>
                  <td className="tbl-cell">
                    <ArchiveButton loc={loc} onArchived={load} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <p className="px-4 py-3 text-xs text-muted border-t border-line" data-testid="sync-mode-help">
            {t('locations.syncMode.help')}
          </p>
        </div>
      )}
    </div>
  )
}
