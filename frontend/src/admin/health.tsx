// Super admin A3b — Platform health: four tiles (Shopify webhooks, Bosta, background jobs, database), what needs
// attention per merchant, founder alerts (firing + resolved in the last 24 h) and the slowest queries. Read-only; merchants
// flagged "ignore in health checks" are listed collapsed at the bottom and not checked.
import { useCallback, useEffect, useState } from 'react'
import { adminApi, AdminApiError, type HealthAlert, type HealthBilling, type HealthPage, type Level, type TenantHealth } from './api'
import { recordPath } from './records'
import { ago } from './merchants'
import { SnapshotBar } from './snapshot'
import { Headline, Num, Pill, type Tone } from './ui'

type Nav = (path: string) => void

const LEVEL_TEXT: Record<Level, string> = { green: 'OK', amber: 'Watch', red: 'Problem', grey: 'Unknown' }

const RULES: Record<string, string> = {
  webhook_stall: 'Shopify webhooks stalled (> 5 min)',
  job_heartbeat_stale: 'Background job server heartbeat stale (> 2 min)',
  failed_jobs: 'More than 10 failed jobs in 15 min',
  connections_high: 'Database connections above 80 %',
  disconnected_store_webhooks: 'Disconnected store still receiving webhooks',
  bosta_poll_stale: 'Bosta polling stale (> 30 min) for a merchant that needs it',
  snapshot_stale: 'Merchant snapshot stale',
  billing_webhook_problem: 'Kashier webhooks failing read-back, or none for 24 h while charges ran',
  billing_charge_stuck: 'A billing charge with no outcome (> 30 min after it was sent)',
  billing_card_check_stuck: 'Card check stuck — a Change card check with no outcome (> 30 min)',
  billing_renewal_not_attempted: 'A renewal due but not attempted (> 2 h after the 10:00 run)',
  billing_downgrade_overdue: 'A failed payment not moved to Free after the 3 AM run',
  billing_plan_hold_sync: 'Plan-hold Shopify sync failed or pending > 1 h',
  billing_notice_failed: 'A billing e-mail (trial reminder, failure notice, receipt) not sent',
  billing_failed_charges_spike: 'More than 3 failed charges in 1 h, all merchants',
}

function BillingSection({ b, navigate }: { b: HealthBilling; navigate: Nav }) {
  const sw = b.switches
  const firing = b.rules.filter((r) => r.firing.length > 0)
  return (
    <section className="adm-section" aria-label="Billing">
      <div className="adm-section-head">
        <h2>Billing <LevelText level={b.level} /></h2>
        <span className="adm-muted-inline">Kashier {sw.runningMode} · renewals {sw.renewals} · downgrade {sw.downgrade} ·
          {' '}notices {sw.notices} · trial {sw.trial} · plan-hold Shopify {sw.planHoldShopify}</span>
      </div>
      {(b.info ?? []).map((line) => <p key={line} className="adm-info" role="note">{line}</p>)}
      <p className="adm-muted">{b.withFacts} of {b.merchants} merchant(s) checked{b.testFlagged > 0 ? ` · ${b.testFlagged} test account(s) not checked` : ''}.
        {' '}Signature-failed Kashier webhooks are never stored — check the app log for “kashier webhook rejected”.</p>
      {firing.length === 0 ? <p className="adm-muted">No billing rule firing.</p> : (
        <table className="adm-table">
          <thead><tr><th>Rule</th><th>Merchant</th><th>Numbers</th></tr></thead>
          <tbody>{firing.flatMap((r) => r.firing.map((f, i) => (
            <tr key={`${r.rule}-${i}`}>
              <td>{r.title}</td>
              <td>{f.tenantId
                ? <a href={recordPath('merchant', f.tenantId, f.tenantId)} className="adm-a"
                     onClick={(e) => { e.preventDefault(); navigate(recordPath('merchant', f.tenantId!, f.tenantId!)) }}>{f.tenantName}</a>
                : 'Platform'}</td>
              <td className="adm-muted-inline">{numbersText(f.numbers)}</td>
            </tr>)))}
          </tbody>
        </table>
      )}
    </section>
  )
}

const LEVEL_TONE: Record<Level, Tone> = { green: 'good', amber: 'warn', red: 'bad', grey: 'grey' }

function LevelText({ level }: { level: Level }) {
  return <Pill tone={LEVEL_TONE[level]} className={`adm-level-${level}`}>{LEVEL_TEXT[level]}</Pill>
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
              <td>{a.firing ? <Pill tone="bad" className="adm-level-red">Firing</Pill>
                : <Pill tone="good" className="adm-level-green">Resolved {ago(a.resolvedAt)}</Pill>}</td>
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

  const firing = page.alerts.filter((a) => a.firing).length
  const checked = page.tenants.length
  return (
    <div className="adm-stack-sm adm-sections">
      <Headline sub={<>{page.alertsEnabled ? 'Founder emails are on.' : 'Founder emails are off.'}
        {page.ignored.length > 0 && ` ${page.ignored.length} merchant(s) are left out of health checks.`}</>}>
        {firing === 0 ? 'No alerts open.' : <><Num>{firing}</Num> {firing === 1 ? 'alert' : 'alerts'} open.</>}
        {' '}{attention.length === 0 ? <>All <Num>{checked}</Num> watched merchants look fine.</>
          : <><Num>{attention.length}</Num> of <Num>{checked}</Num> watched merchants need a look.</>}
      </Headline>
      <SnapshotBar asOf={page.asOf} onReload={load} extra="platform numbers at most 30 s old" />
      <div className="adm-hgrid" role="list" aria-label="Health tiles">
        {page.tiles.map((t) => {
          const lines = t.lines.filter(Boolean)
          return (
            <div key={t.key} role="listitem" aria-label={t.label} className={`adm-tile2 adm-htile adm-htile-${t.level}`}>
              <span className="adm-htile-head"><span className="adm-tile2-label">{t.label}</span><LevelText level={t.level} /></span>
              {lines[0] && <span className="adm-htile-main">{lines[0]}</span>}
              {lines.slice(1).map((l, i) => <span key={i} className="adm-tile2-sub">{l}</span>)}
            </div>
          )
        })}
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

      {page.billing && <BillingSection b={page.billing} navigate={navigate} />}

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
