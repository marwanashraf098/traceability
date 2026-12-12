// Super admin A3c — Shopify stock sync, read-only: one row per merchant (failed / ambiguous / waiting pushes, held,
// main warehouse link, last error, drift from the latest Main reconcile sweep) and a drill-down to the failing SKUs,
// failing batch pushes, locations and drift rows. No retry button (A4). Never calls Shopify.
import { useCallback, useEffect, useState } from 'react'
import { adminApi, AdminApiError, type StockDetail, type StockDrift, type StockLevel, type StockRow } from './api'
import { ago } from './merchants'
import { SnapshotBar } from './snapshot'
import { ChipFilter, DataTable, Headline, Num, Pill, Tile, TileRow, type Tone } from './ui'

const LEVEL: Record<StockLevel, { text: string; cls: string; tone: Tone }> = {
  red: { text: 'Problem', cls: 'adm-level-red', tone: 'bad' },
  amber: { text: 'Watch', cls: 'adm-level-amber', tone: 'warn' },
  green: { text: 'In sync', cls: 'adm-level-green', tone: 'good' },
  grey: { text: 'Unavailable', cls: 'adm-level-grey', tone: 'grey' },
  off: { text: 'Sync off', cls: 'adm-level-grey', tone: 'grey' },
}

const HOLD: Record<string, string> = {
  NEEDS_REAUTH: 'Held — store needs a reconnect',
  LOCATION_INACTIVE: 'Held — Traced location deactivated in Shopify',
  LOCATION_DELETED: 'Held — Traced location deleted in Shopify',
}

const SETUP: Record<string, string> = {
  NO_STORE: 'No connected store',
  MISSING_SCOPE: 'Missing inventory scope',
  LOCATION_NOT_LINKED: 'Main warehouse not linked',
}

const PROBLEM: Record<string, string> = {
  main_not_linked: 'Main warehouse not linked to Shopify',
  link_error: 'Link to Shopify failed',
  shopify_location_inactive: 'Linked Shopify location is deactivated',
  shopify_location_deleted: 'Linked Shopify location was deleted',
}

function Level({ level }: { level: StockLevel }) {
  return <Pill tone={LEVEL[level].tone} className={LEVEL[level].cls}>{LEVEL[level].text}</Pill>
}

function state(r: StockRow): string {
  if (r.computing) return 'computing…'
  if (r.notChecked) return 'Not checked (test / ignored)'
  if (r.unavailable) return 'Couldn’t be checked'
  if (!r.syncEnabled) return r.storeStatus ? 'Inventory sync is off' : 'No connected store'
  if (r.hold) return HOLD[r.hold] ?? r.hold
  if (r.setup) return SETUP[r.setup] ?? r.setup
  return ''
}

function asOf(iso: string): string {
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso
    : d.toLocaleString(undefined, { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })
}

// "Drift as of <sweep completed time>" + what it found; an amber "stale" badge when the sweep is over 24 h old
// (decided by the server: StockSyncFacts.DRIFT_STALE_AFTER).
function DriftCell({ d }: { d?: StockDrift | null }) {
  if (!d) return <span className="adm-muted-inline">not available</span>
  return (
    <span className="adm-drift">
      <span>Drift as of {asOf(d.at)}</span>
      {d.stale && <Pill tone="warn" className="adm-chip adm-chip-warn" title="The last completed sweep is more than 24 h old">stale</Pill>}
      <span className="adm-muted-inline">{d.confirmed === 0 ? `none (${d.variantsChecked} checked)` : `${d.confirmed} SKU(s) differ`}</span>
    </span>
  )
}

function Detail({ tenantId, onBack }: { tenantId: string; onBack: () => void }) {
  const [d, setD] = useState<StockDetail | null>(null)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => {
    adminApi.stockMerchant(tenantId).then(setD)
      .catch((e) => setError(e instanceof AdminApiError ? e.message : 'Couldn’t load this merchant.'))
  }, [tenantId])
  if (error) return <p className="adm-error" role="alert">{error}</p>
  if (!d) return <p className="adm-muted" role="status">Loading…</p>
  const s = d.summary
  return (
    <div className="adm-stack-sm adm-sections" aria-label={`Stock sync for ${d.name}`}>
      <div>
        <button className="adm-back adm-back-btn" onClick={onBack}>← All merchants</button>
      </div>
      <div className="adm-row adm-wrap adm-detail-title">
        <h2>{d.name}</h2>
        <Level level={d.level} />
      </div>
      <dl className="adm-facts adm-box">
        <div><dt>Inventory sync</dt><dd>{s.syncEnabled ? 'On' : 'Off'}{s.storeStatus ? ` · store ${s.storeStatus}` : ''}</dd></div>
        <div><dt>Held</dt><dd>{s.hold ? (HOLD[s.hold] ?? s.hold) : 'No'}</dd></div>
        <div><dt>Per-unit updates</dt><dd>{s.adjustments.failed.count} failed · {s.adjustments.ambiguous.count} unconfirmed ·{' '}
          {s.adjustments.waiting.count} waiting · {s.adjustments.gaveUp.count} gave up</dd></div>
        <div><dt>Last error</dt><dd>{s.lastError ? `${s.lastError.source} · ${ago(s.lastError.at)} · ${s.lastError.message ?? s.lastError.errorClass}` : 'none'}</dd></div>
        <div><dt>Drift</dt><dd><DriftCell d={s.drift} /></dd></div>
      </dl>

      <section className="adm-section" aria-label="Failing SKUs">
        <h3>Failing SKUs</h3>
        {d.failingSkus.length === 0 ? <p className="adm-muted">None.</p> : (
          <div className="adm-scroll"><table className="adm-table adm-table-wide">
            <thead><tr><th>SKU</th><th>Product</th><th>Failed</th><th>Unconfirmed</th><th>Oldest</th><th>From</th><th>Last error</th></tr></thead>
            <tbody>{d.failingSkus.map((k) => (
              <tr key={k.variantId}>
                <td className="adm-mono">{k.sku ?? '—'}</td>
                <td>{[k.product, k.variant].filter(Boolean).join(' · ')}</td>
                <td>{k.count}</td>
                <td>{k.ambiguous > 0 ? <span className="adm-level-red">{k.ambiguous}</span> : 0}</td>
                <td>{ago(k.oldestAt)}</td>
                <td>{k.sources.join(', ')}</td>
                <td className="adm-muted-inline">{k.lastError ?? ''}</td>
              </tr>))}
            </tbody>
          </table></div>
        )}
        <p className="adm-muted">Unconfirmed updates may already be in Shopify — Traced never re-sends them on its own.</p>
      </section>

      {d.failingBatches.length > 0 && (
        <section className="adm-section" aria-label="Failing batch pushes">
          <h3>Failing batch pushes</h3>
          <table className="adm-table">
            <thead><tr><th>Kind</th><th>Status</th><th>When</th><th>Attempts</th><th>Error</th></tr></thead>
            <tbody>{d.failingBatches.map((b) => (
              <tr key={b.id}><td>{b.kind.replace('_', ' ')}</td><td>{b.status}</td><td>{ago(b.createdAt)}</td>
                <td>{b.attempts ?? '—'}</td><td className="adm-muted-inline">{b.error ?? ''}</td></tr>))}
            </tbody>
          </table>
        </section>
      )}

      <section className="adm-section" aria-label="Locations">
        <h3>Locations</h3>
        <table className="adm-table">
          <thead><tr><th>Location</th><th>Shopify link</th><th>While stock is here</th><th>Problem</th></tr></thead>
          <tbody>{d.locations.map((l) => (
            <tr key={l.id}>
              <td>{l.name}{l.isMain ? ' (main)' : ''}</td>
              <td>{l.linked ? `linked · ${l.shopifyState}` : l.syncStatus}</td>
              <td>{l.isMain ? '—' : l.mode}</td>
              <td>{l.problem ? <span className="adm-level-red">{PROBLEM[l.problem] ?? l.problem}</span> : ''}</td>
            </tr>))}
          </tbody>
        </table>
      </section>

      <section className="adm-section" aria-label="Drift">
        <h3>Drift (latest Main reconcile sweep)</h3>
        {s.drift && <p><DriftCell d={s.drift} /></p>}
        {!s.drift ? <p className="adm-muted">Drift not available — no completed Main reconcile sweep is stored for this merchant.</p>
          : d.driftRows.length === 0 ? <p className="adm-muted">No differences in the sweep of {ago(s.drift.at)}.</p> : (
            <div className="adm-scroll"><table className="adm-table adm-table-wide">
              <thead><tr><th>SKU</th><th>Product</th><th>Traced</th><th>Shopify on hand</th><th>Shopify available</th><th>Difference</th><th>Status</th></tr></thead>
              <tbody>{d.driftRows.map((r) => (
                <tr key={r.variantId}>
                  <td className="adm-mono">{r.sku ?? '—'}</td>
                  <td>{[r.product, r.variant].filter(Boolean).join(' · ')}</td>
                  <td>{r.traced ?? '—'}</td><td>{r.shopifyOnHand ?? '—'}</td><td>{r.shopifyAvailable ?? '—'}</td>
                  <td>{r.delta === null || r.delta === undefined ? '—' : r.delta > 0 ? `+${r.delta}` : r.delta}</td>
                  <td>{r.status}{r.skipReason ? ` · ${r.skipReason}` : ''}</td>
                </tr>))}
              </tbody>
            </table></div>
          )}
        <p className="adm-muted">Read from what the last sweep stored — the panel never asks Shopify.</p>
      </section>
    </div>
  )
}

export function Stock() {
  const [rows, setRows] = useState<StockRow[] | null>(null)
  const [asOf, setAsOf] = useState<string>('')
  const [error, setError] = useState<string | null>(null)
  const [open, setOpen] = useState<string | null>(null)
  const [only, setOnly] = useState<StockLevel | null>(null)
  const load = useCallback(() => {
    setError(null)
    adminApi.stock().then((r) => { setRows(r.merchants); setAsOf(r.asOf) })
      .catch((e) => setError(e instanceof AdminApiError ? e.message : 'Couldn’t load stock sync.'))
  }, [])
  useEffect(() => load(), [load])

  if (open) return <Detail tenantId={open} onBack={() => setOpen(null)} />
  if (error) return <p className="adm-error" role="alert">{error}</p>
  if (!rows) return <p className="adm-muted" role="status">Checking every merchant…</p>
  const count = (l: StockLevel) => rows.filter((r) => r.level === l).length
  const checked = rows.filter((r) => !r.computing && !r.notChecked && !r.unavailable)
  const sum = (f: (r: StockRow) => number | undefined) => checked.reduce((t, r) => t + (f(r) ?? 0), 0)
  const failed = sum((r) => r.failing)
  const failingAt = checked.filter((r) => (r.failing ?? 0) + (r.ambiguous ?? 0) > 0).length
  const drifting = sum((r) => r.drift?.confirmed)

  return (
    <div className="adm-stack-sm">
      <Headline sub="Drift comes from each merchant's last Main reconcile sweep. Read-only: the panel never calls Shopify.">
        {failed === 0 && failingAt === 0 ? <>No stock push to Shopify is failing.</>
          : <><Num>{failed}</Num> stock {failed === 1 ? 'push' : 'pushes'} to Shopify failed at <Num>{failingAt}</Num>{' '}
            {failingAt === 1 ? 'merchant' : 'merchants'}.</>}
        {' '}<Num>{sum((r) => r.waiting)}</Num> waiting.
      </Headline>
      <SnapshotBar asOf={asOf} onReload={load} extra="read-only, from what Traced stored" />
      <TileRow>
        <Tile label="Failed pushes" value={failed} tone={failed > 0 ? 'bad' : undefined} />
        <Tile label="Unconfirmed" value={sum((r) => r.ambiguous)} tone={sum((r) => r.ambiguous) > 0 ? 'bad' : undefined}
              sub="may already be in Shopify" />
        <Tile label="Waiting" value={sum((r) => r.waiting)} />
        <Tile label="Location problems" value={sum((r) => r.locationProblems)} tone={sum((r) => r.locationProblems) > 0 ? 'warn' : undefined} />
        <Tile label="SKUs drifting" value={drifting} sub="last sweep" />
        <Tile label="Sync turned off" value={count('off')} />
      </TileRow>
      <ChipFilter label="Filter by state" value={only} onChange={setOnly}
                  options={(['red', 'amber', 'green', 'off'] as StockLevel[]).map((l) => ({
                    value: l, label: LEVEL[l].text, count: count(l), tone: LEVEL[l].tone }))} />
      <DataTable wide label="Stock sync by merchant">
          <thead><tr><th>Merchant</th><th>State</th><th>Failed</th><th>Unconfirmed</th><th>Waiting</th><th>Oldest failure</th>
            <th>Main warehouse</th><th>Drift</th><th>Last error</th></tr></thead>
          <tbody>{rows.filter((r) => only === null || r.level === only).map((r) => (
            <tr key={r.tenantId}>
              <td><button className="adm-link" onClick={() => setOpen(r.tenantId)}>{r.name}</button></td>
              <td><Level level={r.level} /> <span className="adm-muted-inline">{state(r)}</span></td>
              {r.computing || r.notChecked || r.unavailable
                ? <td colSpan={7} className="adm-muted-inline">{r.computing ? 'computing…' : r.notChecked ? 'not checked' : 'unavailable'}</td> : <>
                <td>{r.failing}</td>
                <td>{r.ambiguous ? <span className="adm-level-red">{r.ambiguous}</span> : 0}</td>
                <td>{r.waiting}</td>
                <td>{r.oldestFailingAt ? ago(r.oldestFailingAt) : '—'}</td>
                <td>{r.mainLinked ? 'linked' : 'not linked'}{r.locationProblems ? ` · ${r.locationProblems} problem(s)` : ''}</td>
                <td><DriftCell d={r.drift} /></td>
                <td className="adm-muted-inline">{r.lastError ? `${r.lastError.source}: ${r.lastError.message ?? r.lastError.errorClass}` : ''}</td>
              </>}
            </tr>))}
          </tbody>
      </DataTable>
    </div>
  )
}
