// Super admin A5a — Subscriptions (READ-ONLY). Tiles + one row per merchant, all from the background snapshot (no
// merchant is read on page load); filters by plan / status and a "billing day" view (paid plans start 10 Dec).
// MerchantBilling is the merchant record's Billing section: one live read of one merchant, opened on demand.
// A5b: the Billing section and each row's menu offer the subscription actions (billingActions.tsx) — each one a
// passkey-confirmed admin action run through billing's own services; nothing here writes billing directly.
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { BILLING_ACTIONS, BillingActionDialog, BillingActions, type BillingActionRequest } from './billingActions'
import type { BillingActionKind } from './api'
import { adminApi, AdminApiError, type SubRow, type SubscriptionsPage, type SubUsage } from './api'
import { recordPath } from './records'
import { ago } from './merchants'
import { SnapshotBar } from './snapshot'
import { Headline, Num, Pill, type Tone } from './ui'

type Nav = (path: string) => void

/** Piastres → "EGP 1,234.50" (whole pounds without decimals). */
export function egp(minor?: number | null): string {
  if (minor === undefined || minor === null) return '—'
  const v = minor / 100
  return `EGP ${v.toLocaleString('en-US', { minimumFractionDigits: Number.isInteger(v) ? 0 : 2, maximumFractionDigits: 2 })}`
}

function day(iso?: string | null): string {
  if (!iso) return '—'
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleDateString()
}

const STATUS_TEXT: Record<string, string> = {
  trialing: 'Trial', active: 'Active', past_due: 'Payment failed', failed_to_free: 'Failed → Free',
  cancelled: 'Cancelled', free: 'Free', none: 'No subscription',
}
const PLAN_TEXT: Record<string, string> = { free: 'Free', plus: 'Plus', pro: 'Pro', max: 'Max', none: 'None' }
const STATUS_TONE: Record<string, Tone> = { trialing: 'info', active: 'good', past_due: 'bad', failed_to_free: 'warn' }

function usageText(u?: SubUsage): string {
  if (!u) return '—'
  return u.limit === undefined ? `${u.used}` : `${u.used} / ${u.limit}`
}

function Tile({ label, value, sub }: { label: string; value: string; sub?: string }) {
  return (
    <div role="listitem" aria-label={label} className="adm-tile2 adm-stile">
      <span className="adm-tile2-label">{label}</span>
      <span className="adm-stile-value">{value}</span>
      {sub && <span className="adm-tile2-sub">{sub}</span>}
    </div>
  )
}

export function Subscriptions({ navigate }: { navigate: Nav }) {
  const [page, setPage] = useState<SubscriptionsPage | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [plan, setPlan] = useState('all')
  const [status, setStatus] = useState('all')
  const [billingDay, setBillingDay] = useState(false)
  const load = useCallback(() => {
    setError(null)
    adminApi.subscriptions().then(setPage)
      .catch((e) => setError(e instanceof AdminApiError ? e.message : 'Couldn’t load subscriptions.'))
  }, [])
  useEffect(() => load(), [load])

  const rows = useMemo(() => {
    if (!page) return []
    return page.merchants.filter((r) =>
      (plan === 'all' || r.plan === plan)
      && (status === 'all' || r.status === status || (status === 'cancelling' && r.cancelling)
        || (status === 'plan_held' && r.planHeld))
      && (!billingDay || r.paidStartDate === page.billingDay))
  }, [page, plan, status, billingDay])

  if (error) return <p className="adm-error" role="alert">{error}</p>
  if (!page) return <p className="adm-muted" role="status">Loading subscriptions…</p>
  const s = page.summary
  const sw = page.switches

  const paying = (s.byStatus.active ?? 0) + (s.byStatus.past_due ?? 0)
  const trial = s.byStatus.trialing ?? 0
  return (
    <div className="adm-stack-sm adm-sections">
      <Headline sub={`Renewals: ${sw.renewals}. Kashier mode: ${sw.runningMode}. Read-only: actions run through billing's own rules, with a dry run and your passkey.`}>
        <Num>{paying}</Num> {paying === 1 ? 'merchant pays' : 'merchants pay'} so far. <Num>{trial}</Num> {trial === 1 ? 'is' : 'are'} on
        a trial, and <Num>{s.trialsEnding7d}</Num> {s.trialsEnding7d === 1 ? 'ends' : 'end'} in the next 7 days.
      </Headline>
      <SnapshotBar asOf={page.asOf} onReload={load}
                   extra={`Kashier ${sw.runningMode} · renewals ${sw.renewals} · downgrade ${sw.downgrade} · trial ${sw.trial} · notices ${sw.notices}`} />
      <div className="adm-sgrid" role="list" aria-label="Subscription tiles">
        <Tile label="MRR" value={egp(s.mrrMinor)} sub={`monthly + yearly ÷ 12, VAT incl. · test mode ${egp(s.mrrTestMinor)}`} />
        <Tile label="Paid this month" value={egp(s.paidThisMonthMinor)} sub={`test mode ${egp(s.paidThisMonthTestMinor)}`} />
        <Tile label="Failed charges (7 days)" value={String(s.failedCharges7d)} sub={`Kashier ${sw.runningMode} mode`} />
        <Tile label="Trials ending (7 days)" value={String(s.trialsEnding7d)} />
        <Tile label="Paid start (7 days)" value={String(s.paidStartNext7d)}
              sub={`${s.billingDayMerchants} on billing day ${day(page.billingDay)}`} />
        <Tile label="Per plan" value={Object.entries(s.byPlan).map(([k, v]) => `${PLAN_TEXT[k] ?? k} ${v}`).join(' · ')} />
        <Tile label="Per status" value={Object.entries(s.byStatus).filter(([, v]) => v > 0)
          .map(([k, v]) => `${STATUS_TEXT[k] ?? k} ${v}`).join(' · ') || 'none'}
              sub={`${s.cancelling} cancelling · ${s.planHeld} with plan-held pieces`} />
      </div>
      {(s.computing > 0 || s.testFlagged > 0) && (
        <p className="adm-muted">{s.computing > 0 && `${s.computing} merchant(s) not computed yet. `}
          {s.testFlagged > 0 && `${s.testFlagged} test account(s) left out of the tiles.`}</p>
      )}

      <section className="adm-section" aria-label="Merchants">
        <div className="adm-row adm-wrap adm-filters">
          <label>Plan{' '}
            <select className="adm-input" aria-label="Plan" value={plan} onChange={(e) => setPlan(e.target.value)}>
              <option value="all">All</option>
              {Object.keys(PLAN_TEXT).map((k) => <option key={k} value={k}>{PLAN_TEXT[k]}</option>)}
            </select>
          </label>
          <label>Status{' '}
            <select className="adm-input" aria-label="Status" value={status} onChange={(e) => setStatus(e.target.value)}>
              <option value="all">All</option>
              {Object.keys(STATUS_TEXT).map((k) => <option key={k} value={k}>{STATUS_TEXT[k]}</option>)}
              <option value="cancelling">Cancelling</option>
              <option value="plan_held">Plan-held pieces</option>
            </select>
          </label>
          <label className="adm-check"><input type="checkbox" checked={billingDay} onChange={(e) => setBillingDay(e.target.checked)} />
            {' '}Billing day only ({day(page.billingDay)})</label>
          <span className="adm-muted-inline">{rows.length} merchant(s)</span>
        </div>
        <div className="adm-scroll">
          <table className="adm-table adm-table-wide">
            <thead><tr><th>Merchant</th><th>Plan</th><th>Status</th><th>Renews / period end</th><th>Trial ends</th>
              <th>Paid start</th><th>Pieces</th><th>Users</th><th>Locations</th><th>Last charge</th><th>Card</th><th>Flags</th><th>Actions</th></tr></thead>
            <tbody>{rows.map((r) => <Row key={r.tenantId} r={r} navigate={navigate} />)}</tbody>
          </table>
        </div>
      </section>
    </div>
  )
}

function Row({ r, navigate }: { r: SubRow; navigate: Nav }) {
  const [act, setAct] = useState<BillingActionKind | null>(null)
  const flags = [
    r.test && 'test account',
    r.renewalOverdue && 'renewal overdue',
    r.chargeStuck && 'charge stuck',
    r.cancelling && 'cancelling',
    r.scheduledChange && `→ ${r.scheduledChange}`,
    r.planHeld && `${r.planHeldPieces} plan-held`,
    r.receivingStopped ? 'receiving stopped' : r.overLimit && 'over limit',
  ].filter(Boolean) as string[]
  const lc = r.lastCharge
  return (
    <tr>
      <td><a href={recordPath('merchant', r.tenantId, r.tenantId)} className="adm-a"
             onClick={(e) => { e.preventDefault(); navigate(recordPath('merchant', r.tenantId, r.tenantId)) }}>{r.name}</a></td>
      {r.plan === undefined ? <td colSpan={2} className="adm-muted-inline">{r.computing ? 'computing…' : 'unavailable'}</td> : <>
        <td>{PLAN_TEXT[r.plan] ?? r.plan}{r.interval ? ` · ${r.interval}ly` : ''}{r.amountMinor ? ` · ${egp(r.amountMinor)}` : ''}</td>
        <td><Pill tone={STATUS_TONE[r.status ?? ''] ?? 'grey'}>{STATUS_TEXT[r.status ?? ''] ?? r.status}{r.mode === 'test' ? ' (test)' : ''}</Pill></td>
      </>}
      <td>{day(r.nextRenewal ?? r.currentPeriodEnd)}</td>
      <td>{day(r.trialEndsAt)}</td>
      <td>{r.paidStartDate ?? '—'}</td>
      <td>{usageText(r.usage?.pieces)}</td>
      <td>{usageText(r.usage?.users)}</td>
      <td>{usageText(r.usage?.locations)}</td>
      <td>{lc ? `${lc.status}${lc.code ? ` (${lc.code})` : ''} · ${egp(lc.amountMinor)} · ${ago(lc.at)}` : '—'}</td>
      <td>{r.cardOnFile ? `yes${r.card?.brand ? ` · ${r.card.brand}` : ''}${r.card?.last4 ? ` ••${r.card.last4}` : ''}` : 'no'}</td>
      <td>{flags.length ? flags.join(' · ') : '—'}</td>
      <td>
        <select className="adm-input" aria-label={`Actions for ${r.name}`} value=""
                onChange={(e) => setAct((e.target.value || null) as BillingActionKind | null)}>
          <option value="">Actions…</option>
          {BILLING_ACTIONS.filter((a) => a.kind !== 'receipt_copy').map((a) => <option key={a.kind} value={a.kind}>{a.label}</option>)}
        </select>
        {act && (
          <BillingActionDialog key={act} kind={act} tenantId={r.tenantId} tenantName={r.name} onClose={() => setAct(null)} />
        )}
      </td>
    </tr>
  )
}

// ── the merchant record's Billing section ─────────────────────────────────────────────────────────────────────

type J = Record<string, unknown>
const arr = (v: unknown): J[] => (Array.isArray(v) ? (v as J[]) : [])
const str = (v: unknown): string => (v === undefined || v === null ? '—' : String(v))

function Table({ label, head, rows }: { label: string; head: string[]; rows: (string | number)[][] }) {
  return (
    <section className="adm-section" aria-label={label}>
      <h3>{label} <span className="adm-muted-inline">{rows.length}</span></h3>
      {rows.length === 0 ? <p className="adm-muted">None.</p> : (
        <div className="adm-scroll">
          <table className="adm-table">
            <thead><tr>{head.map((h) => <th key={h}>{h}</th>)}</tr></thead>
            <tbody>{rows.map((r, i) => <tr key={i}>{r.map((c, j) => <td key={j}>{c}</td>)}</tr>)}</tbody>
          </table>
        </div>
      )}
    </section>
  )
}

/** Opened on demand (each open is one audited, live read of this merchant's billing). */
export function MerchantBilling({ tenantId, tenantName = '', request }: {
  tenantId: string; tenantName?: string
  /** An action picked in the merchant page's Actions menu: opens this section and that action's dialog. */
  request?: BillingActionRequest | null
}) {
  const [open, setOpen] = useState(false)
  const ref = useRef<HTMLDetailsElement>(null)
  const [pending, setPending] = useState<BillingActionRequest | null>(null)
  useEffect(() => {
    if (!request || !ref.current) return
    setPending(request)
    ref.current.open = true
    setOpen(true)
    ref.current.scrollIntoView?.({ block: 'start', behavior: 'smooth' })
  }, [request])
  const [data, setData] = useState<J | null>(null)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => {
    if (!open || data) return
    adminApi.merchantBilling(tenantId).then(setData)
      .catch((e) => setError(e instanceof AdminApiError ? e.message : 'Couldn’t load billing.'))
  }, [open, data, tenantId])

  return (
    <details ref={ref} className="adm-section adm-billing" aria-label="Billing" onToggle={(e) => setOpen((e.target as HTMLDetailsElement).open)}>
      <summary>Billing</summary>
      {error ? <p className="adm-error" role="alert">{error}</p>
        : !data ? (open ? <p className="adm-muted" role="status">Loading billing…</p> : null)
        : <BillingBody d={data} tenantId={tenantId} tenantName={tenantName} request={pending} onRequestTaken={() => setPending(null)}
                       onChanged={() => setData(null)} />}
    </details>
  )
}

function BillingBody({ d, tenantId, tenantName, request, onRequestTaken, onChanged }: {
  d: J; tenantId: string; tenantName: string; request?: BillingActionRequest | null; onRequestTaken?: () => void
  onChanged: () => void
}) {
  const core = (d.core ?? {}) as J
  const sub = (core.subscription ?? null) as J | null
  const usage = (d.usage ?? {}) as J
  const lim = (k: string, l: string) => `${str(usage[k])}${usage[l] === undefined || usage[l] === null ? '' : ` / ${usage[l]}`}`
  return (
    <div className="adm-stack-sm">
      <dl className="adm-facts">
        <div><dt>Subscription</dt><dd>{sub ? `${str(sub.planCode)} · ${str(sub.interval)} · ${str(sub.state)} · ${str(sub.mode)} mode`
          : 'No subscription'}</dd></div>
        <div><dt>Paid start</dt><dd>{str(d.paidStartDate)}</dd></div>
        <div><dt>Effective plan</dt><dd>{`${str(usage.effectivePlan)} (${str(usage.source)})${usage.refusing ? ' · limits enforced' : ''}`}</dd></div>
        <div><dt>Usage</dt><dd>{`pieces ${lim('pieces', 'piecesLimit')} · users ${lim('users', 'usersLimit')} · locations ${lim('locations', 'locationsLimit')}`
          + (Number(usage.planHeldPieces) > 0 ? ` · ${usage.planHeldPieces} plan-held` : '')}</dd></div>
        <div><dt>Kashier mode running</dt><dd>{str(d.runningMode)}</dd></div>
        {Number(d.trialExtensionDays) > 0 && <div><dt>Trial extended</dt><dd>{`${str(d.trialExtensionDays)} days`}</dd></div>}
      </dl>
      <BillingActions tenantId={tenantId} tenantName={tenantName}
                      receipts={arr(d.receipts).filter((r) => r.id).map((r) => ({ id: String(r.id), number: str(r.number) }))}
                      request={request} onRequestTaken={onRequestTaken}
                      onDone={(r) => { if (r.status === 'done') onChanged() }} />
      <Table label="Charge attempts" head={['When', 'Kind', 'Status', 'Amount', 'Mode', 'Code']}
             rows={arr(d.attempts).map((a) => [day(a.createdAt as string), str(a.kind), str(a.status), egp(a.amountMinor as number),
               str(a.mode), [a.code, a.failureCode].filter(Boolean).join(' / ') || '—'])} />
      <Table label="Billing periods" head={['Start', 'End', 'Plan', 'Amount', 'Status']}
             rows={arr(d.periods).map((p) => [day(p.start as string), day(p.end as string), `${str(p.plan)} ${str(p.interval)}`,
               egp(p.amountMinor as number), str(p.status)])} />
      <Table label="Receipts" head={['Number', 'Paid', 'Amount', 'E-mail']}
             rows={arr(d.receipts).map((r) => [str(r.number), day(r.paidAt as string), egp(r.amountMinor as number),
               `${str(r.sendStatus)}${r.lastError ? ` (${r.lastError})` : ''}`])} />
      <Table label="Notices sent" head={['When', 'Kind', 'Key', 'Status', 'Tries']}
             rows={arr(d.notices).map((n) => [day(n.createdAt as string), str(n.kind), str(n.key),
               `${str(n.sendStatus)}${n.lastError ? ` (${n.lastError})` : ''}`, str(n.sendAttempts)])} />
      <Table label="Cards" head={['Brand', 'Last 4', 'Mode', 'Status', 'Added']}
             rows={arr(d.cards).map((c) => [str(c.brand), str(c.last4), str(c.mode), str(c.status), day(c.addedAt as string)])} />
      <Table label="Keep runs" head={['Created', 'Trigger', 'Status', 'Due', 'Held / deactivated / archived', 'Released / back']}
             rows={arr(d.keepRuns).map((k) => [day(k.createdAt as string), str(k.trigger), str(k.status), day(k.dueAt as string),
               `${str(k.heldPieces)} / ${str(k.deactivatedUsers)} / ${str(k.archivedLocations)}`,
               `${str(k.releasedPieces)} / ${str(k.reactivatedUsers)} / ${str(k.unarchivedLocations)}`])} />
      <Table label="Plan-hold Shopify syncs" head={['Created', 'Status', 'Pieces', 'Tries', 'Error']}
             rows={arr(d.planHoldSyncs).map((h) => [day(h.createdAt as string), `${str(h.status)}${h.reason ? ` (${h.reason})` : ''}`,
               str(h.pieces), str(h.attempts), str(h.error)])} />
      <Table label="Kashier webhooks" head={['Received', 'Status', 'Read-back', 'Code']}
             rows={arr(d.webhooks).map((w) => [day(w.receivedAt as string), str(w.status), str(w.verifyResult), str(w.code)])} />
      <Table label="Timeline" head={['When', 'Event', 'By', 'Details']}
             rows={arr(d.timeline).map((t) => [new Date(String(t.at)).toLocaleString(), str(t.type), str(t.actor),
               Object.entries((t.details ?? {}) as J).map(([k, v]) => `${k.replace(/_/g, ' ')}: ${String(v)}`).join(' · ') || '—'])} />
    </div>
  )
}
