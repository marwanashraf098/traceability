// Super admin A3p — "Updated N min ago" + "Refresh now" for the pages that read the background snapshot.
import { useEffect, useState } from 'react'
import { adminApi, AdminApiError } from './api'

/** "Updated just now" / "Updated 4 min ago" / "Updated 2 h ago". */
export function updatedText(iso?: string | null): string {
  if (!iso) return 'Not computed yet'
  const t = new Date(iso).getTime()
  if (Number.isNaN(t)) return 'Updated'
  const mins = Math.max(0, Math.floor((Date.now() - t) / 60000))
  if (mins < 1) return 'Updated just now'
  if (mins < 60) return `Updated ${mins} min ago`
  return `Updated ${Math.floor(mins / 60)} h ago`
}

/** A list page's bar: when the snapshot was updated, and a queued full refresh (at most one per 2 min). */
export function SnapshotBar({ asOf, onReload, extra }: { asOf?: string | null; onReload: () => void; extra?: string }) {
  const [note, setNote] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const refresh = () => {
    setBusy(true)
    setNote(null)
    adminApi.refreshSnapshot()
      .then(() => setNote('Refreshing every merchant — reload in a minute.'))
      .catch((e) => setNote(e instanceof AdminApiError ? e.message : 'Couldn’t start a refresh.'))
      .finally(() => setBusy(false))
  }
  return (
    <div className="adm-row adm-wrap">
      <p className="adm-muted">{updatedText(asOf)}{extra ? ` · ${extra}` : ''}</p>
      <button className="adm-btn" onClick={onReload}>Reload</button>
      <button className="adm-btn" onClick={refresh} disabled={busy}>Refresh now</button>
      {note && <span className="adm-muted-inline" role="status">{note}</span>}
    </div>
  )
}

/** The merchant page's line: this merchant's snapshot, recomputed inline on "Refresh now". */
export function MerchantSnapshot({ tenantId }: { tenantId: string }) {
  const [state, setState] = useState<{ computedAt?: string; computing?: boolean } | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => {
    let live = true
    adminApi.snapshotStatus(tenantId).then((r) => { if (live) setState(r) }).catch(() => { if (live) setState(null) })
    return () => { live = false }
  }, [tenantId])
  const refresh = () => {
    setBusy(true)
    setError(null)
    adminApi.refreshMerchantSnapshot(tenantId).then(setState)
      .catch((e) => setError(e instanceof AdminApiError ? e.message : 'Couldn’t refresh.'))
      .finally(() => setBusy(false))
  }
  return (
    <div className="adm-row adm-wrap" aria-label="Merchant snapshot">
      <span className="adm-muted-inline">
        Merchants / Health / Stock sync numbers: {state?.computing || !state ? 'computing…' : updatedText(state.computedAt).toLowerCase()}
      </span>
      <button className="adm-btn" onClick={refresh} disabled={busy}>{busy ? 'Refreshing…' : 'Refresh now'}</button>
      {error && <span className="adm-error" role="alert">{error}</span>}
    </div>
  )
}
