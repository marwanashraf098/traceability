// Super admin A3b — Platform health: four tiles (Shopify webhooks, Bosta, background jobs, database), what needs
// attention per merchant, founder alerts (firing + resolved in the last 24 h) and the slowest queries. Read-only; merchants
// flagged "ignore in health checks" are listed collapsed at the bottom and not checked.
import { useCallback, useEffect, useState } from 'react'
import { adminApi, AdminApiError, type HealthAlert, type HealthPage, type Level, type TenantHealth } from './api'
import { recordPath } from './records'
import { ago } from './merchants'
import { SnapshotBar } from './snapshot'

type Nav = (path: string) => void

const LEVEL_TEXT: Record<Level, string> = { green: 'OK', amber: 'Watch', red: 'Problem', grey: 'Unknown' }

const RULES: Record<string, string> = {
  webhook_stall: 'Shopify webhooks stalled (> 5 min)',
  job_heartbeat_stale: 'Background job server heartbeat stale (> 2 min)',
  failed_jobs: 'More than 10 failed jobs in 15 min',
  connections_high: 'Database connections above 80 %',
  disconnected_store_webhooks: 'Disconnected store still receiving webhooks',
  bosta_poll_stale: 'Bosta polling stale (> 30 min) for a merchant that needs it',
}

function LevelText({ level }: { level: Level }) {
  return <span className={`adm-level-${level}`}>{LEVEL_TEXT[level]}</span>
}

function bytes(n?: number): string {
  if (n === undefined || n === null) return '—'
  const gb = n / 1024 ** 3
  return gb >= 1 ? `${gb.toFixed(1)} GB` : `${(n / 1024 ** 2).toFixed(0)} MB`
}

function numbersText(n: Record<string, unknown>): string {
  return Object.entries(n).filter(([k]) => !k.startsWith('threshold'))
    .map(([k, v]) => `${k.replace(/_/g, ' ')}: ${v === null || v === undefined ? 'unknown' : String(v)}`).join(' · ')
}

function needsAttention(t: TenantHealth): string[] {
  const out: string[] = []
  const s = t.shopify, b = t.bosta
  if (s?.oldestUnprocessedMinutes !== undefined && s.oldestUnprocessedMinutes >= 2) {
    out.push(`Shopify webhook waiting ${s.oldestUnprocessedMinutes} min`)
  }
  if (s && s.failed1h > 0) out.push(`${s.failed1h} Shopify webhook(s) failed in the last hour`)
  if (b?.pollNeeded && (b.minutesSincePoll === undefined || b.minutesSincePoll >= 15)) {
    out.push(b.minutesSincePoll === undefined ? 'Bosta never polled' : `Bosta last polled ${b.minutesSincePoll} min ago`)
  }
  if (b?.keyRejected) out.push('Bosta API key rejected')
  if (b && b.errors1h > 0) out.push(`${b.errors1h} Bosta error(s) in the last hour`)
  for (const d of t.disconnectedStores ?? []) {
    if (d.webhooksLastHour > 0) out.push(`${d.shopDomain} disconnected but sent ${d.webhooksLastHour} webhook(s) in the last hour`)
  }
  return out
}

function Alerts({ alerts, enabled, navigate }: { alerts: HealthAlert[]; enabled: boolean; navigate: Nav }) {
  return (
    <section className="adm-section" aria-label="Founder alerts">
      <div className="adm-section-head">
        <h2>Founder alerts</h2>
        <span className="adm-muted-inline">{enabled ? 'E-mails on — every founder, re-sent every 2 h while firing'
          : 'E-mails off (ADMIN_ALERTS_ENABLED)'}</span>
      </div>
      {alerts.length === 0 ? <p className="adm-muted">Nothing fired in the last 24 hours.</p> : (
        <table className="adm-table">
          <thead><tr><th>Alert</th><th>Merchant</th><th>State</th><th>Since</th><th>Numbers</th></tr></thead>
          <tbody>{alerts.map((a, i) => (
            <tr key={i}>
              <td>{RULES[a.rule] ?? a.rule}</td>
              <td>{a.tenantId
                ? <a href={recordPath('merchant', a.tenantId, a.tenantId)} className="adm-a"
                     onClick={(e) => { e.preventDefault(); navigate(recordPath('merchant', a.tenantId!, a.tenantId!)) }}>{a.tenantName}</a>
                : 'Platform'}</td>
              <td>{a.firing ? <span className="adm-level-red">Firing</span> : <span className="adm-level-green">Resolved {ago(a.resolvedAt)}</span>}</td>
              <td>{ago(a.firstFiredAt)}</td>
              <td className="adm-muted-inline">{numbersText(a.numbers)}</td>
            </tr>))}
          </tbody>
        </table>
      )}
      <details className="adm-muted">
        <summary>Alert all founders when…</summary>
        <ul>{Object.values(RULES).map((r) => <li key={r}>{r}</li>)}</ul>
      </details>
    </section>
  )
}

export function Health({ navigate }: { navigate: Nav }) {
  const [page, setPage] = useState<HealthPage | null>(null)
  const [error, setError] = useState<string | null>(null)
  const load = useCallback(() => {
    setError(null)
    adminApi.health().then(setPage).catch((e) => setError(e instanceof AdminApiError ? e.message : 'Couldn’t load health.'))
  }, [])
  useEffect(() => load(), [load])

  if (error) return <p className="adm-error" role="alert">{error}</p>
  if (!page) return <p className="adm-muted" role="status">Checking every merchant…</p>
  const p = page.platform
  const attention = page.tenants.map((t) => ({ t, items: t.computing ? [] : t.unavailable ? ['Couldn’t be checked'] : needsAttention(t) }))
    .filter((x) => x.items.length > 0)

  return (
    <div className="adm-stack-sm">
      <SnapshotBar asOf={page.asOf} onReload={load} extra="platform numbers at most 30 s old" />
      <div className="adm-card-grid" role="list" aria-label="Health tiles">
        {page.tiles.map((t) => (
          <div key={t.key} role="listitem" aria-label={t.label} className={`adm-metric adm-metric-${t.level}`}>
            <div className="adm-metric-head"><span>{t.label}</span><LevelText level={t.level} /></div>
            {t.lines.filter(Boolean).map((l, i) => <span key={i} className={i === 0 ? '' : 'adm-metric-sub'}>{l}</span>)}
          </div>
        ))}
      </div>

      <section className="adm-section" aria-label="Needs attention">
        <h2>Needs attention</h2>
        {attention.length === 0 ? <p className="adm-muted">Every checked merchant looks fine.</p> : (
          <table className="adm-table">
            <thead><tr><th>Merchant</th><th>State</th><th>What</th></tr></thead>
            <tbody>{attention.map(({ t, items }) => (
              <tr key={t.tenantId}>
                <td><a href={recordPath('merchant', t.tenantId, t.tenantId)} className="adm-a"
                       onClick={(e) => { e.preventDefault(); navigate(recordPath('merchant', t.tenantId, t.tenantId)) }}>{t.name}</a></td>
                <td><LevelText level={t.level} /></td>
                <td>{items.join(' · ')}</td>
              </tr>))}
            </tbody>
          </table>
        )}
      </section>

      <Alerts alerts={page.alerts} enabled={page.alertsEnabled} navigate={navigate} />

      <section className="adm-section" aria-label="Every merchant">
        <h2>Every merchant <span className="adm-muted-inline">{page.tenants.length}</span></h2>
        <div className="adm-scroll">
          <table className="adm-table adm-table-wide">
            <thead><tr><th>Merchant</th><th>State</th><th>Shopify webhooks 15 min</th><th>1 h</th><th>Oldest waiting</th>
              <th>Bosta poll</th><th>Bosta errors 1 h</th></tr></thead>
            <tbody>{page.tenants.map((t) => (
              <tr key={t.tenantId}>
                <td>{t.name}</td>
                <td><LevelText level={t.level} /></td>
                {t.computing ? <td colSpan={5} className="adm-muted-inline">computing…</td>
                  : t.unavailable ? <td colSpan={5} className="adm-muted-inline">unavailable</td> : <>
                  <td>{t.shopify!.processed15m} / {t.shopify!.received15m}</td>
                  <td>{t.shopify!.processed1h} / {t.shopify!.received1h}</td>
                  <td>{t.shopify!.oldestUnprocessedMinutes !== undefined ? `${t.shopify!.oldestUnprocessedMinutes} min` : '—'}</td>
                  <td>{!t.bosta!.account ? 'no Bosta' : !t.bosta!.pollNeeded ? 'not needed'
                    : t.bosta!.minutesSincePoll !== undefined ? `${t.bosta!.minutesSincePoll} min ago` : 'never'}</td>
                  <td>{t.bosta!.errors1h}</td>
                </>}
              </tr>))}
            </tbody>
          </table>
        </div>
      </section>

      {p && (
        <section className="adm-section" aria-label="Database and jobs">
          <h2>Database and jobs</h2>
          <dl className="adm-facts">
            <div><dt>Database size</dt><dd>{bytes(p.db_size_bytes)}</dd></div>
            <div><dt>Connections</dt><dd>{Object.entries(p.connections_by_state ?? {}).map(([k, v]) => `${v} ${k}`).join(' · ') || '—'}</dd></div>
            <div><dt>Longest running query</dt><dd>{p.longest_active_query_seconds ?? 0} s</dd></div>
            <div><dt>Oldest idle in transaction</dt><dd>{p.oldest_idle_in_transaction_seconds ?? 0} s</dd></div>
            <div><dt>Jobs by state</dt><dd>{p.jobrunr ? Object.entries(p.jobrunr.jobs_by_state ?? {}).map(([k, v]) => `${v} ${k.toLowerCase()}`).join(' · ') : 'not available'}</dd></div>
            <div><dt>Failing jobs (24 h)</dt><dd>{p.jobrunr?.top_failing?.length
              ? p.jobrunr.top_failing.map((f) => `${f.signature} × ${f.count}`).join(' · ') : 'none'}</dd></div>
          </dl>
          {p.statements && p.statements.length > 0 && (
            <details>
              <summary>Slowest queries (pg_stat_statements, by mean time)</summary>
              <table className="adm-table">
                <thead><tr><th>Mean</th><th>Calls</th><th>Total</th><th>Query</th></tr></thead>
                <tbody>{p.statements.map((q) => (
                  <tr key={q.queryid}><td>{q.mean_ms} ms</td><td>{q.calls}</td><td>{Math.round(q.total_ms / 1000)} s</td>
                    <td className="adm-mono">{q.query}</td></tr>))}
                </tbody>
              </table>
            </details>
          )}
        </section>
      )}

      {page.ignored.length > 0 && (
        <details className="adm-section">
          <summary>{page.ignored.length} merchant(s) ignored in health checks</summary>
          <ul>{page.ignored.map((i) => <li key={i.tenantId}>{i.name}</li>)}</ul>
        </details>
      )}
    </div>
  )
}
