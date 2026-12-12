// Super admin A3a — Merchants: one row per merchant (status, Shopify, couriers, barcoding, packing, portal requests,
// last activity, founder flags), the new-signups tab and the demo-leads tab. Read-only except the founder flags (test /
// ignore in health checks / note). Owner and lead contact details arrive masked; "Reveal" asks for a passkey and is
// logged. Hints (possible duplicate, test-like name, no activity) are badges only — never an action.
import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  adminApi, AdminApiError, type DemoLead, type Hint, type MerchantRow, type MerchantsList, type SignupRow,
  type TenantFlags,
} from './api'
import { FlagChips, FlagsEditor } from './flags'
import { recordPath, RevealFields } from './records'
import { SnapshotBar } from './snapshot'
import { withStepUp } from './stepUp'
import { ChipFilter, DataTable, Headline, Meter, Num, Pill, Tile, TileRow, type Tone } from './ui'
import { passkeyErrorMessage } from './webauthn'

type Nav = (path: string) => void
type Tab = 'all' | 'signups' | 'leads'

const DAY = 24 * 3600 * 1000

export function when(iso?: string | null): string {
  if (!iso) return '—'
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleDateString()
}

export function ago(iso?: string | null): string {
  if (!iso) return '—'
  const t = new Date(iso).getTime()
  if (Number.isNaN(t)) return iso
  const mins = Math.max(0, Math.round((Date.now() - t) / 60000))
  if (mins < 60) return `${mins} min ago`
  const hours = Math.round(mins / 60)
  if (hours < 48) return `${hours} h ago`
  return `${Math.round(hours / 24)} days ago`
}

function errorText(e: unknown): string {
  return e instanceof AdminApiError ? e.message : passkeyErrorMessage(e)
}


const STATUS_TONE: Record<string, Tone> = {
  active: 'good',
  receiving: 'info',
  went_quiet: 'warn',
  shopify_disconnected: 'bad',
}

/** The tiles, in the canvas order; Test / demo is counted but not a tile. */
const TILES = ['active', 'receiving', 'went_quiet', 'shopify_disconnected', 'integrated_only', 'signed_up_only']

export function StatusBadge({ status, label }: { status?: string; label?: string }) {
  if (!status) return <Pill className="adm-status">unavailable</Pill>
  return <Pill className="adm-status" tone={STATUS_TONE[status] ?? 'grey'}>{label ?? status}</Pill>
}

function statusCell(r: { computing?: boolean; unavailable?: boolean; status?: string; statusLabel?: string }) {
  if (r.computing) return <Pill className="adm-status">computing…</Pill>
  if (r.unavailable) return <Pill className="adm-status">unavailable</Pill>
  return <StatusBadge status={r.status} label={r.statusLabel} />
}

function HintBadges({ hints }: { hints: Hint[] }) {
  if (hints.length === 0) return null
  return (
    <span className="adm-hints">
      {hints.map((h, i) => <Pill key={i} tone="warn" className="adm-chip adm-chip-warn" title={h.label}>{h.label}</Pill>)}
    </span>
  )
}

function shopifyText(r: MerchantRow): string {
  const sh = r.shopify
  if (!sh) return '—'
  if (sh.state === 'none') return 'Not connected'
  if (sh.state === 'connected') return 'Connected'
  const why = sh.disconnectReason === 'app_uninstalled' ? 'app uninstalled'
    : sh.disconnectReason === 'user_pause' ? 'paused by owner'
      : sh.storeStatus ? sh.storeStatus.replace(/_/g, ' ') : null
  return ['Disconnected', sh.disconnectedAt ? `since ${when(sh.disconnectedAt)}` : null, why].filter(Boolean).join(' · ')
}

function courierText(r: MerchantRow): string {
  const c = r.couriers ?? []
  if (c.length === 0) return 'no courier'
  return c.map((x) => (x === 'bosta' ? 'Bosta' : x === 'other' ? 'Other couriers' : x)).join(', ')
}

const pct = (v?: number) => (v === undefined || v === null ? '—' : `${v}%`)

// ── all merchants ───────────────────────────────────────────────────────────────────────────────────────────────

type SortKey = 'name' | 'status' | 'createdAt' | 'packed' | 'barcoded' | 'pieces' | 'portal' | 'lastActivity'

function sortValue(r: MerchantRow, k: SortKey): string | number {
  switch (k) {
    case 'name': return r.name.toLowerCase()
    case 'status': return r.statusLabel ?? 'zzz'
    case 'createdAt': return r.createdAt ?? ''
    case 'packed': return r.packedInTracedPct ?? -1
    case 'barcoded': return r.barcodedPct ?? -1
    case 'pieces': return r.pieces ?? -1
    case 'portal': return r.openPortalRequests ?? -1
    case 'lastActivity': return r.lastActivityAt ?? ''
  }
}

function isJunk(r: MerchantRow): boolean {
  return r.flags.isTest || r.status === 'test' || r.hints.some((h) => h.kind === 'test_like_name' || h.kind === 'no_activity')
}

function AllMerchants({ data, navigate, onFlags }: {
  data: MerchantsList; navigate: Nav; onFlags: () => void
}) {
  const [q, setQ] = useState('')
  const [status, setStatus] = useState<string | null>(null)
  const [hideJunk, setHideJunk] = useState(false)
  const [sort, setSort] = useState<{ key: SortKey; desc: boolean }>({ key: 'createdAt', desc: true })
  const [editing, setEditing] = useState<string | null>(null)

  const counts = useMemo(() => {
    const c: Record<string, number> = {}
    for (const r of data.rows) if (r.status) c[r.status] = (c[r.status] ?? 0) + 1
    return c
  }, [data])
  const labels = useMemo(() => Object.fromEntries(data.statuses.map((s) => [s.key, s.label])), [data])

  const rows = useMemo(() => {
    const needle = q.trim().toLowerCase()
    const out = data.rows.filter((r) => (!needle || r.name.toLowerCase().includes(needle))
      && (!status || r.status === status) && (!hideJunk || !isJunk(r)))
    out.sort((a, b) => {
      const x = sortValue(a, sort.key), y = sortValue(b, sort.key)
      const c = x < y ? -1 : x > y ? 1 : 0
      return sort.desc ? -c : c
    })
    return out
  }, [data, q, status, hideJunk, sort])

  function th(label: string, key: SortKey) {
    const active = sort.key === key
    return (
      <th aria-sort={active ? (sort.desc ? 'descending' : 'ascending') : 'none'}>
        <button className="adm-sort" onClick={() => setSort({ key, desc: active ? !sort.desc : key !== 'name' })}>
          {label}{active ? (sort.desc ? ' ↓' : ' ↑') : ''}
        </button>
      </th>
    )
  }

  return (
    <div className="adm-stack-sm">
      <Headline sub="From the 5-minute snapshot. Tap a name for the merchant view, a column to sort.">
        <Num>{data.rows.length}</Num> merchants. <Num>{counts.active ?? 0}</Num> are active this week
        and <Num>{counts.went_quiet ?? 0}</Num> went quiet.
      </Headline>
      <TileRow label="Filter by status">
        {TILES.map((k) => (
          <Tile key={k} label={<span className={`adm-tile-dot adm-tile-dot-${STATUS_TONE[k] ?? 'grey'}`}>{labels[k] ?? k}</span>}
                value={counts[k] ?? 0} pressed={status === k} onClick={() => setStatus(status === k ? null : k)} />
        ))}
      </TileRow>
      <div className="adm-row adm-wrap">
        <label className="adm-sr" htmlFor="adm-merchant-q">Filter merchants by name</label>
        <input id="adm-merchant-q" className="adm-input adm-grow adm-filter-input" placeholder="Filter by name" value={q}
               onChange={(e) => setQ(e.target.value)} />
        <label className="adm-check"><input type="checkbox" checked={hideJunk} onChange={(e) => setHideJunk(e.target.checked)} />
          Hide test &amp; junk</label>
        {status && <button className="adm-btn adm-btn-ghost" onClick={() => setStatus(null)}>Show every status</button>}
        <span className="adm-muted-inline">{rows.length} of {data.rows.length}</span>
      </div>
      <DataTable wide>
          <thead><tr>
            {th('Merchant', 'name')}{th('Status', 'status')}{th('Signed up', 'createdAt')}
            <th>Shopify · courier</th>{th('Packed in Traced', 'packed')}{th('Barcoded', 'barcoded')}
            {th('Pieces', 'pieces')}{th('Portal req.', 'portal')}{th('Last activity', 'lastActivity')}<th>Flags</th>
          </tr></thead>
          <tbody>
            {rows.map((r) => (
              <MerchantTr key={r.tenantId} r={r} navigate={navigate} editing={editing === r.tenantId}
                          onEdit={() => setEditing(r.tenantId)} onCancel={() => setEditing(null)}
                          onSaved={() => { setEditing(null); onFlags() }} />
            ))}
          </tbody>
      </DataTable>
      <p className="adm-muted adm-footnote">“Packed in Traced” = share of orders shipped in the last 30 days that went through Pick &amp;
        Pack. Below 50% means Traced’s stock count can’t be trusted for that merchant. “Barcoded” = share of order lines in
        the last 30 days that carried a barcoded piece.</p>
    </div>
  )
}

function MerchantTr({ r, navigate, editing, onEdit, onCancel, onSaved }: {
  r: MerchantRow; navigate: Nav; editing: boolean; onEdit: () => void; onCancel: () => void
  onSaved: (f: TenantFlags) => void
}) {
  const to = recordPath('merchant', r.tenantId, r.tenantId)
  return (
    <>
      <tr>
        <td>
          <a href={to} className="adm-a adm-strong" onClick={(e) => { e.preventDefault(); navigate(to) }}>{r.name}</a>
          <HintBadges hints={r.hints} />
        </td>
        <td>{statusCell(r)}</td>
        <td className="adm-nowrap">{when(r.createdAt)}</td>
        <td>{r.unavailable || r.computing ? '—' : `${shopifyText(r)} · ${courierText(r)}`}</td>
        <td className={r.packedInTracedPct !== undefined && r.packedInTracedPct < 50 ? 'adm-bad' : undefined}>
          <span className="adm-meter-cell">
            {r.packedInTracedPct !== undefined && r.packedInTracedPct !== null
              && <Meter value={r.packedInTracedPct} tone={r.packedInTracedPct < 50 ? 'bad' : 'info'} />}
            <span className="adm-tnum">{pct(r.packedInTracedPct)}</span>
          </span>
          {r.shippedLast30Days ? <span className="adm-muted-inline"> of {r.shippedLast30Days}</span> : null}
        </td>
        <td className="adm-tnum">{pct(r.barcodedPct)}</td>
        <td className="adm-tnum">{r.pieces ?? '—'}</td>
        <td className="adm-tnum">{r.openPortalRequests ?? '—'}</td>
        <td className="adm-nowrap">{ago(r.lastActivityAt)}</td>
        <td>
          <span className="adm-row adm-wrap"><FlagChips f={r.flags} />
            {!editing && <button className="adm-link" onClick={onEdit} aria-label={`Edit flags for ${r.name}`}>Edit</button>}</span>
        </td>
      </tr>
      {editing && (
        <tr><td colSpan={10}><FlagsEditor tenantId={r.tenantId} flags={r.flags} onSaved={onSaved} onCancel={onCancel} /></td></tr>
      )}
    </>
  )
}

// ── signups + demo leads ────────────────────────────────────────────────────────────────────────────────────────

const STEP_NAMES = ['Signed up', 'Shopify', 'Connected', 'Stock in', 'Packing']
const STUCK = new Set(['signed_up_only', 'integrated_only'])
const ACTIVATED = new Set(['receiving', 'active', 'went_quiet'])

/** Which of the five steps a signup has reached, read from its status and Shopify store (no new data). */
function signupSteps(r: SignupRow): boolean[] {
  const shop = (r.shopDomains ?? []).length > 0 && r.status !== 'shopify_disconnected'
  const connected = !!r.status && r.status !== 'signed_up_only' && r.status !== 'test'
  const stock = r.status === 'receiving' || r.status === 'active' || r.status === 'went_quiet'
  const packing = r.status === 'active' || r.status === 'went_quiet'
  return [true, shop, connected || shop, stock, packing]
}

function signupBlocker(r: SignupRow): { text: string; tone: 'bad' | 'good' | 'warn' | 'grey' } {
  if (r.computing) return { text: 'Status not computed yet.', tone: 'grey' }
  if (r.unavailable) return { text: 'Status unavailable.', tone: 'grey' }
  switch (r.status) {
    case 'signed_up_only': return { text: 'Nothing connected yet.', tone: 'bad' }
    case 'integrated_only': return { text: 'Connected, no stock received yet.', tone: 'bad' }
    case 'receiving': return { text: 'Receiving stock, no order packed in Traced yet.', tone: 'warn' }
    case 'active': return { text: 'Packing orders in Traced.', tone: 'good' }
    case 'went_quiet': return { text: 'Used Traced, nothing in the last 7 days.', tone: 'warn' }
    case 'shopify_disconnected': return { text: 'Shopify disconnected.', tone: 'bad' }
    case 'test': return { text: 'Test / demo account.', tone: 'grey' }
    default: return { text: r.statusLabel ?? '—', tone: 'grey' }
  }
}

function Steps({ done }: { done: boolean[] }) {
  return (
    <ol className="adm-steps" aria-label={`${done.filter(Boolean).length} of ${done.length} steps`}>
      {STEP_NAMES.map((name, i) => (
        <li key={name} className={done[i] ? 'adm-step adm-step-on' : 'adm-step'}>
          <span className="adm-step-bar" aria-hidden="true" />
          <span className="adm-step-name">{name}{done[i] ? '' : <span className="adm-sr"> (not yet)</span>}</span>
        </li>
      ))}
    </ol>
  )
}

type SignupFilter = 'stuck' | 'activated'

function Signups({ rows, navigate }: { rows: SignupRow[]; navigate: Nav }) {
  const [only, setOnly] = useState<SignupFilter | null>(null)
  const weekAgo = Date.now() - 7 * DAY
  const week = rows.filter((r) => new Date(r.createdAt).getTime() >= weekAgo)
  const stuck = week.filter((r) => r.status && STUCK.has(r.status)).length
  const withShop = week.filter((r) => (r.shopDomains ?? []).length > 0).length
  const connected = week.filter((r) => signupSteps(r)[2]).length
  const activated = week.filter((r) => r.status && ACTIVATED.has(r.status)).length
  const shown = rows.filter((r) => only === null || (r.status
    && (only === 'stuck' ? STUCK.has(r.status) : ACTIVATED.has(r.status))))
  return (
    <div className="adm-stack-sm">
      <Headline sub="From the 5-minute snapshot. Contact details are masked until you reveal them with your passkey.">
        <Num>{week.length}</Num> {week.length === 1 ? 'merchant' : 'merchants'} signed up in the last 7 days.{' '}
        <Num>{stuck}</Num> {stuck === 1 ? 'is' : 'are'} stuck before their first scan.
      </Headline>
      <TileRow>
        <Tile label="Signed up" value={week.length} sub="last 7 days" />
        <Tile label="Connected Shopify" value={withShop}
              sub={week.length ? `${Math.round((withShop / week.length) * 100)}% of signups` : '—'} />
        <Tile label="Connected anything" value={connected} sub="Shopify or a courier" />
        <Tile label="First scan" value={activated} tone={activated > 0 ? 'good' : undefined} sub="receiving or packing" />
      </TileRow>
      <ChipFilter label="Filter signups" value={only} onChange={setOnly}
                  options={[{ value: 'stuck', label: 'Stuck' }, { value: 'activated', label: 'Activated' }]} />
      {shown.length === 0 ? <div className="adm-empty"><h2>No signups here</h2></div> : (
        <div className="adm-scards">
          {shown.map((r) => {
            const to = recordPath('merchant', r.tenantId, r.tenantId)
            const b = signupBlocker(r)
            const owner = [r.ownerEmail, r.ownerPhone].filter(Boolean).join(' · ')
            return (
              <article key={r.tenantId} className={`adm-scard adm-scard-${b.tone}`} aria-label={r.name}>
                <div className="adm-scard-head">
                  <a href={to} className="adm-a adm-strong" onClick={(e) => { e.preventDefault(); navigate(to) }}>{r.name}</a>
                  <span className="adm-muted-inline adm-nowrap">{ago(r.createdAt)}</span>
                </div>
                <Steps done={signupSteps(r)} />
                <p className={`adm-scard-blocker adm-tone-text-${b.tone}`}>{b.text}</p>
                <dl className="adm-scard-facts">
                  <div><dt>Status</dt><dd>{statusCell(r)}</dd></div>
                  <div><dt>Signed up</dt><dd>{when(r.createdAt)}</dd></div>
                  <div><dt>Shopify store</dt><dd>{(r.shopDomains ?? []).join(', ') || '—'}</dd></div>
                  <div><dt>Owner</dt><dd><span>{owner || '—'}</span>
                    {r.ownerUserId && <RevealFields tenantId={r.tenantId} entityType="user" entityId={r.ownerUserId}
                                                    fields={[r.ownerEmail && 'email', r.ownerPhone && 'phone'].filter(Boolean) as string[]} />}</dd></div>
                </dl>
                <HintBadges hints={r.hints} />
              </article>
            )
          })}
        </div>
      )}
    </div>
  )
}

function LeadReveal({ id, fields }: { id: string; fields: string[] }) {
  const [shown, setShown] = useState<Record<string, string>>({})
  const [error, setError] = useState<string | null>(null)
  async function reveal(field: string) {
    setError(null)
    try {
      const r = await withStepUp(() => adminApi.revealDemoLead(id, field))
      setShown((x) => ({ ...x, [field]: r.value }))
    } catch (e) {
      setError(errorText(e))
    }
  }
  return (
    <div className="adm-reveal adm-reveal-inline">
      {fields.map((f) => shown[f] !== undefined
        ? <span key={f} className="adm-revealed"><span className="adm-muted-inline">{f}:</span> {shown[f]}</span>
        : <button key={f} className="adm-link" onClick={() => reveal(f)}>Reveal {f}</button>)}
      {error && <span className="adm-error" role="alert">{error}</span>}
    </div>
  )
}

function DemoLeads({ rows }: { rows: DemoLead[] }) {
  if (rows.length === 0) return <div className="adm-empty"><h2>No demo leads yet</h2></div>
  return (
    <DataTable wide>
        <thead><tr><th>When</th><th>Name</th><th>Email</th><th>Phone</th><th>Source</th><th>Consented</th></tr></thead>
        <tbody>{rows.map((l) => (
          <tr key={l.id}>
            <td>{when(l.createdAt)}</td><td>{l.name ?? '—'}</td><td>{l.email ?? '—'}</td><td>{l.phone ?? '—'}
              <LeadReveal id={l.id} fields={['name', 'email', 'phone'].filter((f) => l[f as 'name' | 'email' | 'phone'])} /></td>
            <td>{l.source.replace(/_/g, ' ')}</td><td>{l.consented ? <Pill tone="good">Yes</Pill> : <Pill>No</Pill>}</td>
          </tr>
        ))}</tbody>
    </DataTable>
  )
}

// ── the page ────────────────────────────────────────────────────────────────────────────────────────────────────

export function Merchants({ navigate }: { navigate: Nav }) {
  const [tab, setTab] = useState<Tab>('all')
  const [list, setList] = useState<MerchantsList | null>(null)
  const [signups, setSignups] = useState<SignupRow[] | null>(null)
  const [leads, setLeads] = useState<DemoLead[] | null>(null)
  const [error, setError] = useState<string | null>(null)

  const load = useCallback((t: Tab) => {
    setError(null)
    const fail = (e: unknown) => setError(errorText(e))
    if (t === 'all') adminApi.merchants().then(setList).catch(fail)
    if (t === 'signups') adminApi.signups().then((r) => setSignups(r.rows)).catch(fail)
    if (t === 'leads') adminApi.demoLeads().then((r) => setLeads(r.rows)).catch(fail)
  }, [])
  useEffect(() => load(tab), [load, tab])

  const weekAgo = Date.now() - 7 * DAY
  const newSignups = signups?.filter((r) => new Date(r.createdAt).getTime() >= weekAgo).length
  const newLeads = leads?.filter((l) => new Date(l.createdAt).getTime() >= weekAgo).length

  function tabButton(t: Tab, label: string) {
    return <button role="tab" aria-selected={tab === t} className={tab === t ? 'adm-tab adm-tab-on' : 'adm-tab'}
                   onClick={() => setTab(t)}>{label}</button>
  }

  return (
    <div className="adm-stack-sm">
      <div className="adm-section-head adm-wrap">
        <p className="adm-muted">Who signed up, who connected, and who actually runs their warehouse through Traced.</p>
        <div role="tablist" aria-label="Merchant lists" className="adm-tabs">
          {tabButton('all', `All merchants${list ? ` · ${list.rows.length}` : ''}`)}
          {tabButton('signups', `New signups${newSignups !== undefined ? ` · ${newSignups} this week` : ''}`)}
          {tabButton('leads', `Demo leads${newLeads !== undefined ? ` · ${newLeads} new` : ''}`)}
        </div>
      </div>
      {error && <p className="adm-error" role="alert">{error}</p>}
      {tab === 'all' && list && <SnapshotBar asOf={list.asOf} onReload={() => load('all')} />}
      {tab === 'all' && (list
        ? <AllMerchants data={list} navigate={navigate} onFlags={() => load('all')} />
        : !error && <p className="adm-muted" role="status">Loading merchants…</p>)}
      {tab === 'signups' && (signups ? <Signups rows={signups} navigate={navigate} />
        : !error && <p className="adm-muted" role="status">Loading…</p>)}
      {tab === 'leads' && (leads ? <DemoLeads rows={leads} /> : !error && <p className="adm-muted" role="status">Loading…</p>)}
    </div>
  )
}
