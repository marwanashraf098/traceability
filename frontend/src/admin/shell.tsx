import { useCallback, useEffect, useState } from 'react'
import { adminApi, AdminApiError, type AdminSession, type AuditEvent, type Passkey } from './api'
import { RegisterPasskey } from './auth'
import { passkeyErrorMessage } from './webauthn'
import { Actions } from './actions'
import { Health } from './health'
import { Merchants } from './merchants'
import { Stock } from './stock'
import { Subscriptions } from './subscriptions'
import { RecordView, recordTitle } from './records'
import { Search } from './search'
import { forgetSearch, requestSearch } from './searchMemory'
import { Headline, Num, Tabs, Tile, TileRow, TopBar, type TabItem } from './ui'
import { withStepUp } from './stepUp'

export interface NavItem { path: string; label: string; ready: boolean }

/** The top bar's tabs. Items not ready are a later slice ("Soon"). */
export const NAV: NavItem[] = [
  { path: '/search', label: 'Search', ready: true },
  { path: '/merchants', label: 'Merchants', ready: true },
  { path: '/health', label: 'Health', ready: true },
  { path: '/stock-sync', label: 'Stock sync', ready: true },
  { path: '/actions', label: 'Actions', ready: true },
  { path: '/approvals', label: 'Approvals', ready: false },
  { path: '/support', label: 'Support', ready: false },
  { path: '/subscriptions', label: 'Subscriptions', ready: true },
  { path: '/audit', label: 'Audit log', ready: true },
  { path: '/security', label: 'Security', ready: true },
]

function when(iso: string): string {
  if (!iso) return '—'
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleString()
}

function message(e: unknown): string {
  return e instanceof AdminApiError ? e.message : passkeyErrorMessage(e)
}

export function Shell({ email, path, navigate, onSignedOut }: {
  email: string
  path: string
  navigate: (path: string) => void
  onSignedOut: () => void
}) {
  // /record/… (A2b's detail views, opened from Search) sits under Search.
  const current = NAV.find((n) => n.path === path) ?? NAV[0]
  const isRecord = path.startsWith('/record/')

  async function logout() {
    try {
      await adminApi.logout()
    } finally {
      forgetSearch()
      onSignedOut()
    }
  }

  const tabs: TabItem[] = NAV.map((n) => ({
    key: n.path, href: n.path, label: n.label,
    current: n.path === current.path, soon: !n.ready,
  }))

  // The top bar's quick search hands the query to Search in memory (never the URL); hidden on Search itself, which
  // has its own box.
  const quick = current.path === '/search' && !isRecord
    ? undefined
    : (q: string) => { requestSearch(q); navigate('/search') }

  return (
    <div className="adm-app">
      <TopBar email={email} onLogout={logout} onSearch={quick}
              tabs={<Tabs label="Admin" items={tabs} onSelect={navigate} />} />
      <main className="adm-main">
        <div className="adm-pagehead">
          <h1>{isRecord ? recordTitle(path) : current.label}</h1>
        </div>
        <div className="adm-page">
          {isRecord ? <RecordView path={path} navigate={navigate} />
            : current.path === '/search' ? <Search navigate={navigate} />
            : current.path === '/merchants' ? <Merchants navigate={navigate} />
            : current.path === '/health' ? <Health navigate={navigate} />
            : current.path === '/stock-sync' ? <Stock />
            : current.path === '/actions' ? <Actions />
            : current.path === '/subscriptions' ? <Subscriptions navigate={navigate} />
            : current.path === '/audit' ? <AuditLog />
            : current.path === '/security' ? <Security onSignedOut={onSignedOut} />
            : <ComingSoon label={current.label} />}
        </div>
      </main>
    </div>
  )
}

function ComingSoon({ label }: { label: string }) {
  return (
    <div className="adm-empty">
      <h2>{label} is coming soon</h2>
      <p className="adm-muted">This part of the admin panel is built in a later slice.</p>
    </div>
  )
}

const ACTION_LABELS: Record<string, string> = {
  login_password_ok: 'Password accepted',
  login_succeeded: 'Signed in',
  login_failed: 'Sign-in failed',
  login_blocked: 'Sign-in blocked',
  lockout: 'Locked after failed attempts',
  logout: 'Logged out',
  session_revoked: 'Session revoked',
  sessions_revoked_all: 'Logged out everywhere',
  step_up: 'Confirmed with passkey',
  step_up_failed: 'Passkey confirmation failed',
  enrollment_started: 'Enrollment link opened',
  enrollment_link_refused: 'Enrollment link refused',
  enrollment_completed: 'Enrollment completed',
  password_set: 'Password set',
  passkey_added: 'Passkey added',
  passkey_removed: 'Passkey removed',
  passkey_registration_failed: 'Passkey registration failed',
  cli_create_user: 'Created from the CLI',
  cli_disable_user: 'Disabled from the CLI',
  cli_reset_passkeys: 'Passkeys reset from the CLI',
  search: 'Searched',
  reveal: 'Revealed a customer field',
  view: 'Opened a record',
  merchants_list: 'Opened a merchants list',
  tenant_flags_changed: 'Changed merchant flags',
  health_view: 'Opened platform health',
  stock_sync_view: 'Opened stock sync',
  subscriptions_view: 'Opened subscriptions',
  merchant_billing_view: 'Opened a merchant’s billing',
}

export function AuditLog() {
  const [events, setEvents] = useState<AuditEvent[] | null>(null)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => {
    adminApi.myAudit().then(setEvents).catch((e) => setError(message(e)))
  }, [])
  if (error) return <p className="adm-error" role="alert">{error}</p>
  if (!events) return <p className="adm-muted">Loading…</p>
  const count = (...actions: string[]) => events.filter((e) => actions.includes(e.action)).length
  return (
    <section className="adm-stack-sm">
      <Headline sub="Your own security events, newest first. Append-only: nothing here can be edited or deleted.">
        <Num>{events.length}</Num> {events.length === 1 ? 'event' : 'events'} in your log.
      </Headline>
      <TileRow>
        <Tile label="Sign-ins" value={count('login_succeeded')} />
        <Tile label="Searches" value={count('search')} />
        <Tile label="Records viewed" value={count('view')} />
        <Tile label="Reveals" value={count('reveal')} />
        <Tile label="Passkey checks" value={count('step_up')} />
        <Tile label="Failed sign-ins" value={count('login_failed', 'login_blocked', 'lockout')}
              tone={count('login_failed', 'login_blocked', 'lockout') > 0 ? 'bad' : undefined} />
      </TileRow>
      <table className="adm-table">
        <thead><tr><th>When</th><th>Event</th><th>IP</th><th>Browser</th></tr></thead>
        <tbody>
          {events.map((ev) => (
            <tr key={ev.id}>
              <td>{when(ev.at)}</td>
              <td>{ACTION_LABELS[ev.action] ?? ev.action}</td>
              <td>{ev.ip || '—'}</td>
              <td className="adm-ua">{ev.userAgent || '—'}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
  )
}

export function Security({ onSignedOut }: { onSignedOut: () => void }) {
  const [passkeys, setPasskeys] = useState<Passkey[] | null>(null)
  const [sessions, setSessions] = useState<AdminSession[] | null>(null)
  const [adding, setAdding] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  const load = useCallback(() => {
    Promise.all([adminApi.passkeys(), adminApi.sessions()])
      .then(([p, s]) => { setPasskeys(p); setSessions(s) })
      .catch((e) => setError(message(e)))
  }, [])
  useEffect(load, [load])

  async function startAdd() {
    setError(null)
    setBusy(true)
    try {
      // Adding a passkey needs a passkey confirmation within the last 5 minutes.
      await withStepUp(() => adminApi.registerOptions())
      setAdding(true)
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  async function remove(p: Passkey) {
    if (!window.confirm(`Remove the passkey "${p.nickname}"?`)) return
    setError(null)
    setBusy(true)
    try {
      await withStepUp(() => adminApi.removePasskey(p.id))
      load()
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  async function revoke(s: AdminSession) {
    setError(null)
    try {
      await adminApi.revokeSession(s.id)
      if (s.current) onSignedOut()
      else load()
    } catch (e) {
      setError(message(e))
    }
  }

  async function revokeAll() {
    if (!window.confirm('Log out of every session, including this one?')) return
    try {
      await adminApi.revokeAll()
    } finally {
      onSignedOut()
    }
  }

  return (
    <div className="adm-stack">
      {error && <p className="adm-error" role="alert">{error}</p>}
      <section>
        <div className="adm-section-head">
          <h2>Passkeys</h2>
          {!adding && <button className="adm-btn" onClick={startAdd} disabled={busy}>Add passkey</button>}
        </div>
        <p className="adm-muted">You always keep at least two. Adding or removing one asks for a passkey first.</p>
        {adding && (
          <div className="adm-panel">
            <RegisterPasskey label="Name for the new passkey" defaultName="New passkey"
                             onCancel={() => setAdding(false)}
                             onDone={() => { setAdding(false); load() }} />
          </div>
        )}
        {!passkeys ? <p className="adm-muted">Loading…</p> : (
          <table className="adm-table">
            <thead><tr><th>Name</th><th>Added</th><th>Last used</th><th /></tr></thead>
            <tbody>
              {passkeys.map((p) => (
                <tr key={p.id}>
                  <td>{p.nickname}</td>
                  <td>{when(p.createdAt)}</td>
                  <td>{p.lastUsedAt ? when(p.lastUsedAt) : 'Never'}</td>
                  <td className="adm-right">
                    <button className="adm-btn adm-btn-danger" onClick={() => remove(p)}
                            disabled={busy || passkeys.length <= 2}
                            title={passkeys.length <= 2 ? 'Add another passkey first' : undefined}>
                      Remove
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>
      <section>
        <div className="adm-section-head">
          <h2>Sessions</h2>
          <button className="adm-btn adm-btn-danger" onClick={revokeAll}>Log out all my sessions</button>
        </div>
        {!sessions ? <p className="adm-muted">Loading…</p> : (
          <table className="adm-table">
            <thead><tr><th>Started</th><th>Last active</th><th>IP</th><th>Browser</th><th /></tr></thead>
            <tbody>
              {sessions.map((s) => (
                <tr key={s.id}>
                  <td>{when(s.createdAt)}{s.current && <span className="adm-tag">This session</span>}</td>
                  <td>{when(s.lastSeenAt)}</td>
                  <td>{s.ip || '—'}</td>
                  <td className="adm-ua">{s.userAgent || '—'}</td>
                  <td className="adm-right">
                    <button className="adm-btn" onClick={() => revoke(s)}>{s.current ? 'Log out' : 'Revoke'}</button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>
    </div>
  )
}
