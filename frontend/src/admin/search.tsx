// Super admin A2a — global search. One box; the server detects what was typed (never the browser) and answers with
// every match across merchants, grouped by record type, with masked summaries only. The query is never put in the
// page URL (it may be a phone or an email). Reveal shows one unmasked field after a passkey step-up; the server logs
// every search and every reveal.
import { useState, type FormEvent } from 'react'
import { adminApi, AdminApiError, type SearchMatch, type SearchResult } from './api'
import { withStepUp } from './stepUp'
import { passkeyErrorMessage } from './webauthn'

const GROUP_LABELS: Record<string, string> = {
  order: 'Orders',
  shipment: 'Shipments',
  piece: 'Pieces',
  return_request: 'Return requests',
  unlinked_delivery: 'Unlinked deliveries',
  exchange: 'Exchanges',
  tenant: 'Merchants',
  user: 'Team members',
}

const FIELD_LABELS: Record<string, string> = {
  customer_name: 'name',
  customer_phone: 'phone',
  address: 'address',
  customer_email: 'email',
  name: 'name',
  email: 'email',
  phone: 'phone',
}

type State =
  | { kind: 'idle' }
  | { kind: 'loading' }
  | { kind: 'done'; result: SearchResult }
  | { kind: 'error'; title: string; message: string }

function errorState(e: unknown): State {
  if (e instanceof AdminApiError) {
    if (e.status === 429) return { kind: 'error', title: 'Slow down', message: e.message }
    if (e.status === 503) return { kind: 'error', title: 'Search is unavailable', message: e.message }
    if (e.status === 400) return { kind: 'error', title: 'Check what you typed', message: e.message }
    return { kind: 'error', title: 'Search failed', message: e.message }
  }
  return { kind: 'error', title: 'Search failed', message: 'Something went wrong. Try again.' }
}

function when(iso: unknown): string | null {
  if (typeof iso !== 'string' || !iso) return null
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleDateString()
}

/** One line of masked facts per record type — whatever the server sent, nothing derived here. */
function summaryLine(m: SearchMatch): string[] {
  const s = m.summary ?? {}
  const str = (k: string) => (typeof s[k] === 'string' && s[k] !== '' ? (s[k] as string) : null)
  const parts: (string | null)[] = []
  switch (m.entityType) {
    case 'order':
      parts.push(str('status')?.replace(/^status\./, '').replace(/_/g, ' ') ?? null, when(s.placedAt) && `placed ${when(s.placedAt)}`,
        str('awb') && `AWB ${str('awb')}`, str('customer'), str('phone'))
      if (s.redacted) parts.push('redacted')
      break
    case 'shipment':
      parts.push(str('courier'), str('leg') && `${str('leg')} leg`, str('state')?.replace(/_/g, ' ') ?? null,
        str('orderNumber') && `order ${str('orderNumber')}`)
      if (s.superseded) parts.push('superseded')
      if (s.deletedInBosta) parts.push('deleted in Bosta')
      break
    case 'piece':
      parts.push([str('product'), str('variant')].filter(Boolean).join(' · ') || null, str('status')?.replace(/_/g, ' ') ?? null,
        str('location'))
      break
    case 'return_request':
      parts.push(str('type'), str('status')?.replace(/_/g, ' ') ?? null, str('orderNumber') && `order ${str('orderNumber')}`,
        str('email'), when(s.createdAt))
      break
    case 'unlinked_delivery':
      parts.push(s.resolved ? 'resolved' : 'unresolved', str('matchReason'), str('relinkOutcome'), when(s.lastSeenAt) && `seen ${when(s.lastSeenAt)}`)
      break
    case 'exchange':
      parts.push(str('status')?.replace(/_/g, ' ') ?? null, str('orderNumber') && `order ${str('orderNumber')}`,
        s.fromRequest ? 'from a return request' : 'from the Bosta dashboard')
      break
    case 'tenant':
      parts.push(str('status'), when(s.createdAt) && `since ${when(s.createdAt)}`,
        Array.isArray(s.shops) ? (s.shops as string[]).join(', ') : null)
      if (s.demo) parts.push('demo')
      break
    case 'user':
      parts.push(str('role'), s.active === false ? 'inactive' : 'active', str('name'), str('email'))
      break
  }
  return parts.filter((p): p is string => typeof p === 'string' && p !== '')
}

function Reveal({ m }: { m: SearchMatch }) {
  const fields = Array.isArray(m.summary?.revealable) ? (m.summary!.revealable as string[]) : []
  const [shown, setShown] = useState<Record<string, string>>({})
  const [error, setError] = useState<string | null>(null)
  if (fields.length === 0) return null
  async function reveal(field: string) {
    setError(null)
    try {
      const r = await withStepUp(() => adminApi.reveal(m.tenantId, m.entityType, m.entityId, field))
      setShown((s) => ({ ...s, [field]: r.value }))
    } catch (e) {
      setError(e instanceof AdminApiError ? e.message : passkeyErrorMessage(e))
    }
  }
  return (
    <div className="adm-reveal">
      {fields.map((f) => shown[f] !== undefined
        ? <span key={f} className="adm-revealed"><span className="adm-muted-inline">{FIELD_LABELS[f] ?? f}:</span> {shown[f]}</span>
        : <button key={f} className="adm-link" onClick={() => reveal(f)}>Reveal {FIELD_LABELS[f] ?? f}</button>)}
      {error && <span className="adm-error" role="alert">{error}</span>}
    </div>
  )
}

export function Search({ navigate }: { navigate: (path: string) => void }) {
  const [q, setQ] = useState('')
  const [state, setState] = useState<State>({ kind: 'idle' })

  async function submit(e: FormEvent) {
    e.preventDefault()
    if (!q.trim()) return
    setState({ kind: 'loading' })
    try {
      setState({ kind: 'done', result: await adminApi.search(q) })
    } catch (err) {
      setState(errorState(err))
    }
  }

  function open(m: SearchMatch) {
    const p = new URLSearchParams({ type: m.entityType, id: m.entityId, tenant: m.tenantId })
    navigate(`/record?${p.toString()}`)
  }

  return (
    <div className="adm-search">
      <form className="adm-search-form" onSubmit={submit} role="search">
        <label className="adm-sr" htmlFor="adm-q">Search</label>
        <input id="adm-q" className="adm-input adm-search-box" value={q} autoFocus autoComplete="off" spellCheck={false}
               maxLength={200} onChange={(e) => setQ(e.target.value)}
               placeholder="AWB, order number, piece code, phone, email, RR- reference, merchant or shop…" />
        <button className="adm-btn adm-btn-primary" type="submit" disabled={state.kind === 'loading' || !q.trim()}>Search</button>
      </form>
      <p className="adm-muted">Read-only · every search is logged</p>

      {state.kind === 'idle' && (
        <div className="adm-empty">
          <h2>Find anything, across every merchant</h2>
          <p className="adm-muted">Paste a Bosta AWB, an order number (#1043), a piece code (P000123 or PC-…), a customer
            phone, an email, an RR- reference, a merchant name or a shop domain.</p>
        </div>
      )}
      {state.kind === 'loading' && <p className="adm-muted" role="status">Searching…</p>}
      {state.kind === 'error' && (
        <div className="adm-empty" role="alert">
          <h2>{state.title}</h2>
          <p className="adm-muted">{state.message}</p>
        </div>
      )}
      {state.kind === 'done' && <Results result={state.result} open={open} />}
    </div>
  )
}

function Results({ result, open }: { result: SearchResult; open: (m: SearchMatch) => void }) {
  return (
    <section aria-label="Results">
      <div className="adm-row adm-wrap">
        {result.detected.length === 0
          ? <span className="adm-chip adm-chip-muted">Not an identifier we know</span>
          : result.detected.map((d) => <span key={d.kind} className="adm-chip">{d.label}</span>)}
        <span className="adm-muted-inline">{result.total} {result.total === 1 ? 'match' : 'matches'} for “{result.query}”</span>
      </div>
      {result.truncated && (
        <p className="adm-warn" role="status">
          Showing the first {result.cap}. There are more — type the full identifier to narrow it down.
        </p>
      )}
      {result.total === 0 && (
        <div className="adm-empty">
          <h2>No match</h2>
          <p className="adm-muted">Nothing in any merchant matches “{result.query}”. Check for a typo, or try the full number.</p>
        </div>
      )}
      {result.groups.map((g) => (
        <div key={g.entityType} className="adm-group">
          <h2>{GROUP_LABELS[g.entityType] ?? g.entityType} <span className="adm-muted-inline">{g.matches.length}</span></h2>
          <ul className="adm-results">
            {g.matches.map((m) => (
              <li key={`${m.entityType}:${m.entityId}`} className="adm-result">
                <button className="adm-result-main" onClick={() => open(m)}>
                  <span className="adm-result-merchant">{m.tenantName}</span>
                  <span className="adm-result-label">{m.label}</span>
                  <span className="adm-result-summary">
                    {m.summary ? summaryLine(m).join(' · ') : 'No summary for this record yet'}
                  </span>
                </button>
                <Reveal m={m} />
              </li>
            ))}
          </ul>
        </div>
      ))}
    </section>
  )
}

/** A2a placeholder — A2b builds the detail views. */
export function RecordPlaceholder({ navigate }: { navigate: (path: string) => void }) {
  const p = new URLSearchParams(window.location.search)
  return (
    <div className="adm-empty">
      <h2>Record details arrive in the next slice</h2>
      <p className="adm-muted">{GROUP_LABELS[p.get('type') ?? ''] ?? 'Record'} · {p.get('id')}</p>
      <button className="adm-btn" onClick={() => navigate('/search')}>Back to search</button>
    </div>
  )
}
