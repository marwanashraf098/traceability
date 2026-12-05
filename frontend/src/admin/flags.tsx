// Super admin A3a — the founder flags of one merchant (test / ignore in health checks / note), shared by the Merchants
// list and the merchant 360 page. Saved to admin_tenant_flags; every change is logged (the note's text is not).
import { useEffect, useState } from 'react'
import { adminApi, AdminApiError, type TenantFlags } from './api'
import { passkeyErrorMessage } from './webauthn'

function errorText(e: unknown): string {
  return e instanceof AdminApiError ? e.message : passkeyErrorMessage(e)
}

export function FlagsEditor({ tenantId, flags, onSaved, onCancel }: {
  tenantId: string; flags: TenantFlags; onSaved: (f: TenantFlags) => void; onCancel?: () => void
}) {
  const [isTest, setIsTest] = useState(flags.isTest)
  const [ignore, setIgnore] = useState(flags.ignoreInHealth)
  const [note, setNote] = useState(flags.note ?? '')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  async function save() {
    setBusy(true)
    setError(null)
    try {
      onSaved(await adminApi.updateTenantFlags(tenantId, { isTest, ignoreInHealth: ignore, note }))
    } catch (e) {
      setError(errorText(e))
    } finally {
      setBusy(false)
    }
  }
  return (
    <div className="adm-flags" role="group" aria-label="Merchant flags">
      <label className="adm-check"><input type="checkbox" checked={isTest} onChange={(e) => setIsTest(e.target.checked)} />
        Test / demo account</label>
      <label className="adm-check"><input type="checkbox" checked={ignore} onChange={(e) => setIgnore(e.target.checked)} />
        Ignore in health checks</label>
      <label className="adm-label">Note
        <textarea className="adm-input" maxLength={500} rows={2} value={note} onChange={(e) => setNote(e.target.value)} />
      </label>
      <div className="adm-row">
        <button className="adm-btn adm-btn-primary" onClick={save} disabled={busy}>Save flags</button>
        {onCancel && <button className="adm-btn" onClick={onCancel} disabled={busy}>Cancel</button>}
        <span className="adm-muted-inline">{note.length}/500</span>
      </div>
      {error && <p className="adm-error" role="alert">{error}</p>}
    </div>
  )
}

export function FlagChips({ f }: { f: TenantFlags }) {
  return (
    <>
      {f.isTest && <span className="adm-chip adm-chip-muted">Test</span>}
      {f.ignoreInHealth && <span className="adm-chip adm-chip-muted">Ignored in health</span>}
      {f.note && <span className="adm-chip adm-chip-muted" title={f.note}>Note</span>}
      {!f.isTest && !f.ignoreInHealth && !f.note && <span className="adm-muted-inline">—</span>}
    </>
  )
}

/** The merchant 360 page's flags block. */
export function MerchantFlags({ tenantId }: { tenantId: string }) {
  const [flags, setFlags] = useState<TenantFlags | null>(null)
  const [editing, setEditing] = useState(false)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => {
    adminApi.tenantFlags(tenantId).then(setFlags).catch((e) => setError(errorText(e)))
  }, [tenantId])
  if (error) return <p className="adm-muted">Founder flags couldn’t be loaded: {error}</p>
  if (!flags) return null
  return (
    <section className="adm-section" aria-label="Founder flags">
      <div className="adm-section-head">
        <h2>Founder flags</h2>
        {!editing && <button className="adm-btn" onClick={() => setEditing(true)}>Edit flags</button>}
      </div>
      {editing
        ? <FlagsEditor tenantId={tenantId} flags={flags} onCancel={() => setEditing(false)}
                       onSaved={(f) => { setFlags(f); setEditing(false) }} />
        : <p className="adm-row adm-wrap"><FlagChips f={flags} />{flags.note && <span className="adm-muted-inline">{flags.note}</span>}</p>}
    </section>
  )
}

