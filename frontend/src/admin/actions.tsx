// Super admin A4a — the Actions page (run history + run detail) and the guided purge wizard. Only the two
// code-registered actions exist (sign out everyone, delete merchant); the server re-checks everything at execute time.
import { useCallback, useEffect, useState } from 'react'
import {
  adminApi, AdminApiError, type ActionCheck, type ActionKind, type ActionPreview, type ActionRun, type PurgeAccount,
} from './api'
import { withStepUp } from './stepUp'
import { BILLING_ACTIONS, BeforeAfter, BillingDryRun } from './billingActions'
import type { BillingPreview } from './api'
import { passkeyErrorMessage } from './webauthn'
import { Headline, Num, Pill, type Tone } from './ui'

function errorText(e: unknown): string {
  return e instanceof AdminApiError ? e.message : passkeyErrorMessage(e)
}

function when(iso?: string | null): string {
  if (!iso) return '—'
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleString()
}

function bytes(n?: number): string {
  if (n == null) return '—'
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / 1024 / 1024).toFixed(1)} MB`
}

export const SIGN_OUT_WAIT_MS = 30 * 60 * 1000

export const CHECK_LABELS: Record<string, string> = {
  tenant_allowed: 'Not the demo or a review account',
  coverage: 'Every table holding merchant data is covered',
  signed_out: 'Everyone signed out at least 30 minutes ago',
  shopify_uninstalled: 'Traced app uninstalled from Shopify (or never connected)',
  no_courier_work: 'No parcel with the courier and no pickup booking in flight',
  billing_settled: 'No active subscription, payment in flight or saved card',
  never_paid: 'Never paid (a merchant who paid is anonymised, not deleted)',
  nothing_open: 'No open session, bazar or transfer',
  queues_drained: 'Webhooks and background jobs for this merchant are done',
  shopify_writes_settled: 'No Shopify stock update in flight',
  no_cross_tenant_links: 'No other merchant’s data points at this one',
  within_size_limit: 'Small enough for the panel (bigger: use the manual script)',
}

const STATUS_TONE: Record<string, Tone> = { done: 'good', failed: 'bad', executing: 'info', confirmed: 'info', draft: 'grey' }

const STATUS_LABELS: Record<string, string> = {
  draft: 'Draft', confirmed: 'Confirmed', executing: 'Running', done: 'Done', failed: 'Failed',
  cancelled: 'Cancelled', expired: 'Expired',
}

/** The message a founder may copy and send to the merchant. Never sent automatically. */
export function merchantMessageAr(name: string): string {
  return `أهلاً،\nتم حذف حساب «${name}» على Traced وكل البيانات المرتبطة بيه، زي ما طلبت.\n`
    + 'لو حبيت ترجع تستخدم Traced في أي وقت، تقدر تسطّب التطبيق تاني من متجر تطبيقات Shopify وتبدأ من جديد.\n'
    + 'شكراً إنك جربت Traced.'
}

// ── page ──────────────────────────────────────────────────────────────────────────────────────────────────────────

type Mode = { kind: 'list' } | { kind: 'run'; id: string } | { kind: 'purge' }

function initialMode(): Mode {
  const q = new URLSearchParams(window.location.search)
  if (q.get('run')) return { kind: 'run', id: q.get('run') as string }
  if (q.get('wizard') === 'purge') return { kind: 'purge' }
  return { kind: 'list' }
}

export function Actions() {
  const [mode, setModeState] = useState<Mode>(initialMode)
  const setMode = useCallback((m: Mode) => {
    const q = m.kind === 'run' ? `?run=${encodeURIComponent(m.id)}` : m.kind === 'purge' ? '?wizard=purge' : ''
    window.history.replaceState(null, '', `/actions${q}`)
    setModeState(m)
  }, [])
  if (mode.kind === 'run') return <RunDetail id={mode.id} onBack={() => setMode({ kind: 'list' })} />
  if (mode.kind === 'purge') {
    return <PurgeWizard onExit={() => setMode({ kind: 'list' })} onOpenRun={(id) => setMode({ kind: 'run', id })} />
  }
  return <RunHistory onOpen={(id) => setMode({ kind: 'run', id })} onPurge={() => setMode({ kind: 'purge' })} />
}

// ── history ───────────────────────────────────────────────────────────────────────────────────────────────────────

function RunHistory({ onOpen, onPurge }: { onOpen: (id: string) => void; onPurge: () => void }) {
  const [kind, setKind] = useState('')
  const [status, setStatus] = useState('')
  const [runs, setRuns] = useState<ActionRun[] | null>(null)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => {
    setError(null)
    adminApi.actions({ kind, status }).then((r) => setRuns(r.runs)).catch((e) => setError(errorText(e)))
  }, [kind, status])
  const weekAgo = Date.now() - 7 * 24 * 3600 * 1000
  const ranThisWeek = (runs ?? []).filter((r) => r.executedAt && new Date(r.executedAt).getTime() >= weekAgo).length
  return (
    <div className="adm-stack-sm adm-sections">
      {runs && (
        <Headline sub="Only actions built into Traced appear here; there is no free-form SQL.">
          <Num>{ranThisWeek}</Num> {ranThisWeek === 1 ? 'action' : 'actions'} ran in the last 7 days, all confirmed by a
          founder with a passkey.
        </Headline>
      )}
      <section className="adm-section" aria-label="Start an action">
        <div className="adm-section-head">
          <h2>Start an action</h2>
        </div>
        <div className="adm-startgrid">
          <div className="adm-startcard adm-startcard-danger">
            <span className="adm-startcard-title">Delete a merchant</span>
            <span className="adm-muted-inline">Release checks, sign everyone out, backup, delete, verify.</span>
            <button className="adm-btn adm-btn-primary" onClick={onPurge}>Delete a merchant…</button>
          </div>
          {BILLING_ACTIONS.filter((a) => a.kind !== 'trial_extend_undo' && a.kind !== 'cancel_undo').map((a) => (
            <div key={a.kind} className="adm-startcard">
              <span className="adm-startcard-title">{a.label}</span>
              <Pill tone="info">From a merchant’s page</Pill>
            </div>
          ))}
        </div>
        <p className="adm-muted">Every action needs a passkey confirmation; deleting, signing out, cancelling and a free
          month also need the merchant’s name typed. Each one is logged and e-mailed to every founder. Subscription
          actions start from a merchant’s Billing section or the Subscriptions page.</p>
      </section>
      <section className="adm-section" aria-label="Actions">
      <div className="adm-section-head"><h2>Run history</h2></div>
      <div className="adm-row adm-filters">
        <label className="adm-label">Action
          <select className="adm-input" value={kind} onChange={(e) => setKind(e.target.value)}>
            <option value="">All</option>
            <option value="sign_out">Sign everyone out</option>
            <option value="purge">Delete merchant</option>
            {BILLING_ACTIONS.map((a) => <option key={a.kind} value={a.kind}>{a.label}</option>)}
          </select>
        </label>
        <label className="adm-label">Status
          <select className="adm-input" value={status} onChange={(e) => setStatus(e.target.value)}>
            <option value="">All</option>
            {Object.entries(STATUS_LABELS).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
          </select>
        </label>
      </div>
      {error && <p className="adm-error" role="alert">{error}</p>}
      {runs && runs.length === 0 && <p className="adm-empty">No actions yet.</p>}
      {runs && runs.length > 0 && (
        <div className="adm-scroll">
          <table className="adm-table">
            <thead><tr><th>When</th><th>Action</th><th>Merchant</th><th>Status</th><th>By</th><th>Backup</th></tr></thead>
            <tbody>
              {runs.map((r) => (
                <tr key={r.id}>
                  <td><a href={`/actions?run=${r.id}`} className="adm-link"
                         onClick={(e) => { e.preventDefault(); onOpen(r.id) }}>{when(r.createdAt)}</a></td>
                  <td>{r.kindLabel}</td>
                  <td>{r.tenantName}<br /><span className="adm-muted-inline adm-mono">{r.tenantId}</span></td>
                  <td><Pill tone={STATUS_TONE[r.status] ?? 'grey'}>{STATUS_LABELS[r.status] ?? r.status}</Pill>
                    {r.error && <span className="adm-muted-inline"> · {r.error}</span>}</td>
                  <td>{r.confirmedBy ?? r.createdBy}</td>
                  <td>{backupText(r)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      </section>
    </div>
  )
}

function backupText(r: ActionRun): string {
  if (r.kind !== 'purge' || !r.executedAt) return '—'
  if (r.backupDeletedAt) return `Backup deleted on ${when(r.backupDeletedAt)}`
  return `Kept until ${when(r.backupKeptUntil)}`
}

// ── run detail ────────────────────────────────────────────────────────────────────────────────────────────────────

function RunDetail({ id, onBack }: { id: string; onBack: () => void }) {
  const [run, setRun] = useState<ActionRun | null>(null)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => {
    adminApi.action(id).then(setRun).catch((e) => setError(errorText(e)))
  }, [id])
  return (
    <section className="adm-section adm-card-section" aria-label="Action run">
      <button className="adm-back adm-back-btn" onClick={onBack}><span aria-hidden="true">← </span>All actions</button>
      <div className="adm-section-head adm-detail-title">
        <h2>{run ? `${run.kindLabel} — ${run.tenantName}` : 'Action'}</h2>
        {run && <Pill tone={STATUS_TONE[run.status] ?? 'grey'}>{STATUS_LABELS[run.status] ?? run.status}</Pill>}
      </div>
      {error && <p className="adm-error" role="alert">{error}</p>}
      {run && (
        <>
          <dl className="adm-facts">
            <div><dt>Status</dt><dd>{STATUS_LABELS[run.status] ?? run.status}</dd></div>
            <div><dt>Merchant id</dt><dd className="adm-mono">{run.tenantId}</dd></div>
            <div><dt>Started by</dt><dd>{run.createdBy} · {when(run.createdAt)}</dd></div>
            <div><dt>Confirmed by</dt><dd>{run.confirmedBy ?? '—'} · {when(run.confirmedAt)}</dd></div>
            <div><dt>Ran</dt><dd>{when(run.executedAt)}</dd></div>
            {run.error && <div><dt>Code</dt><dd className="adm-mono">{run.error}</dd></div>}
            {run.kind === 'purge' && run.executedAt && <div><dt>Backup</dt><dd>{backupText(run)}</dd></div>}
            {run.kind === 'purge' && <div><dt>Trial claim</dt>
              <dd>{run.params?.release_trial_claim ? 'Released' : 'Kept (this shop can’t start another trial)'}</dd></div>}
          </dl>
          <h2>Dry run</h2>
          {run.dryRun && (run.billing
            ? <BillingDryRun preview={run.dryRun as BillingPreview} />
            : <DryRun preview={run.dryRun as ActionPreview} />)}
          <h2>Result</h2>
          {!run.result ? <p className="adm-muted">No result — it didn’t run.</p>
            : run.billing ? <BillingResult result={run.result} />
            : <ResultTable result={run.result} />}
        </>
      )}
    </section>
  )
}

function BillingResult({ result }: { result: Record<string, unknown> }) {
  const refusal = result.refusal as { code?: string; message?: string } | undefined
  return (
    <>
      {typeof result.outcome === 'string' && <p>Outcome: <span className="adm-mono">{result.outcome}</span></p>}
      {refusal && <p className="adm-error">Refused: {refusal.message} <span className="adm-mono">({refusal.code})</span></p>}
      {(result.before !== undefined || result.after !== undefined) && (
        <BeforeAfter before={result.before as Record<string, unknown>} after={result.after as Record<string, unknown>} />
      )}
      {typeof result.note === 'string' && <p className="adm-muted">{result.note}</p>}
    </>
  )
}

function ResultTable({ result }: { result: Record<string, unknown> }) {
  const deleted = (result.deleted ?? {}) as Record<string, number>
  const plain = Object.entries(result).filter(([k, v]) => k !== 'deleted' && typeof v !== 'object')
  return (
    <>
      <dl className="adm-facts">
        {plain.map(([k, v]) => <div key={k}><dt>{k.replace(/_/g, ' ')}</dt><dd>{String(v)}</dd></div>)}
      </dl>
      {Object.keys(deleted).length > 0 && <CountsTable counts={deleted} label="Rows deleted" />}
    </>
  )
}

function CountsTable({ counts, label }: { counts: Record<string, number>; label: string }) {
  const rows = Object.entries(counts).sort((a, b) => b[1] - a[1])
  return (
    <div className="adm-scroll">
      <table className="adm-table" aria-label={label}>
        <thead><tr><th>Table</th><th className="adm-right">{label}</th></tr></thead>
        <tbody>{rows.map(([t, n]) => <tr key={t}><td className="adm-mono">{t}</td><td className="adm-right">{n}</td></tr>)}</tbody>
      </table>
    </div>
  )
}

export function Checks({ checks }: { checks: ActionCheck[] }) {
  return (
    <ul className="adm-checks" aria-label="Release checks">
      {checks.map((c) => (
        <li key={c.key} data-check={c.key} data-ok={c.ok ? 'yes' : 'no'}>
          <Pill tone={c.ok ? 'good' : 'bad'} className={c.ok ? 'adm-level-green' : 'adm-level-red'}>{c.ok ? '✓ Pass' : '✗ Blocked'}</Pill>{' '}
          {CHECK_LABELS[c.key] ?? c.key}
          {!c.ok && c.count > 0 && <span className="adm-muted-inline"> ({c.count})</span>}
        </li>
      ))}
    </ul>
  )
}

function DryRun({ preview }: { preview: ActionPreview }) {
  if (preview.kind === 'sign_out') {
    return <CountsTable counts={(preview.counts ?? {}) as Record<string, number>} label="To change" />
  }
  return (
    <>
      <p>{preview.total_rows} rows in total · backup about {bytes(preview.backup_bytes_estimate)}
        {preview.row_limit != null && <span className="adm-muted-inline"> (panel limit {preview.row_limit} rows)</span>}</p>
      <CountsTable counts={preview.tables ?? {}} label="Rows to delete" />
    </>
  )
}

// ── typed-name confirmation (both actions) ────────────────────────────────────────────────────────────────────────

function ConfirmRun({ run, verb, onDone }: { run: ActionRun; verb: string; onDone: (r: ActionRun) => void }) {
  const [typed, setTyped] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  async function go() {
    setBusy(true)
    setError(null)
    try {
      onDone(await withStepUp(() => adminApi.actionConfirm(run.id, typed)))
    } catch (e) {
      setError(errorText(e))
    } finally {
      setBusy(false)
    }
  }
  return (
    <div className="adm-form" role="group" aria-label={`Confirm ${run.kindLabel}`}>
      <label className="adm-label">Type <strong>{run.tenantName}</strong> to confirm
        <input className="adm-input" value={typed} onChange={(e) => setTyped(e.target.value)} autoComplete="off" />
      </label>
      <p className="adm-muted">You’ll confirm with a passkey. It runs as soon as you confirm.</p>
      <div className="adm-row">
        <button className="adm-btn adm-btn-destroy" onClick={go} disabled={busy || typed.trim() === ''}>
          {verb}
        </button>
      </div>
      {error && <p className="adm-error" role="alert">{error}</p>}
    </div>
  )
}

// ── the purge wizard ──────────────────────────────────────────────────────────────────────────────────────────────

type Step = 'find' | 'checks' | 'confirm' | 'done'

export function PurgeWizard({ onExit, onOpenRun, now = () => Date.now() }: {
  onExit: () => void; onOpenRun: (id: string) => void; now?: () => number
}) {
  const [step, setStep] = useState<Step>('find')
  const [account, setAccount] = useState<PurgeAccount | null>(null)
  const [preview, setPreview] = useState<ActionPreview | null>(null)
  const [releaseTrial, setReleaseTrial] = useState(false)
  const [signOutRun, setSignOutRun] = useState<ActionRun | null>(null)
  const [draft, setDraft] = useState<ActionRun | null>(null)
  const [done, setDone] = useState<ActionRun | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  const load = useCallback(async (tenantId: string) => {
    setError(null)
    try {
      setPreview(await adminApi.actionPreview('purge', tenantId))
    } catch (e) {
      setError(errorText(e))
    }
  }, [])

  async function choose(a: PurgeAccount) {
    setAccount(a)
    setStep('checks')
    await load(a.tenantId)
  }

  async function startSignOut() {
    if (!account) return
    setBusy(true)
    setError(null)
    try {
      setSignOutRun(await adminApi.actionCreate('sign_out' as ActionKind, account.tenantId))
    } catch (e) {
      setError(errorText(e))
    } finally {
      setBusy(false)
    }
  }

  async function continueToConfirm() {
    if (!account) return
    setBusy(true)
    setError(null)
    try {
      setDraft(await adminApi.actionCreate('purge', account.tenantId, releaseTrial))
      setStep('confirm')
    } catch (e) {
      setError(errorText(e))
      await load(account.tenantId)
    } finally {
      setBusy(false)
    }
  }

  async function back() {
    if (draft && draft.status === 'draft') await adminApi.actionCancel(draft.id).catch(() => undefined)
    setDraft(null)
    setStep('checks')
    if (account) await load(account.tenantId)
  }

  const allOk = preview?.checks.every((c) => c.ok) ?? false
  const signedOut = preview?.checks.find((c) => c.key === 'signed_out')

  return (
    <section className="adm-section adm-card-section" aria-label="Delete a merchant">
      <button className="adm-back adm-back-btn" onClick={onExit}><span aria-hidden="true">← </span>Back to actions</button>
      <div className="adm-section-head adm-detail-title">
        <h2>Delete a merchant</h2>
      </div>
      <p className="adm-muted">Deletes one merchant’s data for good, after a backup that is kept 30 days. Audit rows are
        always kept.</p>
      <ol className="adm-wsteps" aria-label="Steps">
        {(['find', 'checks', 'confirm', 'done'] as Step[]).map((s, i, all) => (
          <li key={s} aria-current={s === step ? 'step' : undefined}
              className={s === step ? 'adm-wstep adm-wstep-on' : all.indexOf(step) > i ? 'adm-wstep adm-wstep-done' : 'adm-wstep'}>
            <span className="adm-wstep-n">{i + 1}</span>
            {{ find: 'Find the account', checks: 'Checks + dry run', confirm: 'Confirm', done: 'Done' }[s]}
          </li>
        ))}
      </ol>
      {error && <p className="adm-error" role="alert">{error}</p>}

      {step === 'find' && <FindAccount onChoose={choose} />}

      {step === 'checks' && account && (
        <>
          <h2>{account.tenantName}</h2>
          {preview ? (
            <>
              <Checks checks={preview.checks} />
              {signedOut && !signedOut.ok && (
                <SignOutStep preview={preview} run={signOutRun} busy={busy} now={now} onStart={startSignOut}
                             onDone={(r) => { setSignOutRun(r); void load(account.tenantId) }}
                             onRefresh={() => load(account.tenantId)} />
              )}
              <h3>Dry run</h3>
              <DryRun preview={preview} />
              <label className="adm-check">
                <input type="checkbox" checked={releaseTrial} onChange={(e) => setReleaseTrial(e.target.checked)} />
                Release trial claim (let this Shopify store start a new free trial)
              </label>
              <div className="adm-row">
                <button className="adm-btn" onClick={() => load(account.tenantId)}>Check again</button>
                <button className="adm-btn adm-btn-primary" onClick={continueToConfirm} disabled={!allOk || busy}>
                  Continue
                </button>
              </div>
              {!allOk && <p className="adm-muted">Every check must pass before you can continue.</p>}
            </>
          ) : <p className="adm-muted">Checking…</p>}
        </>
      )}

      {step === 'confirm' && draft && (
        <>
          <h2>Confirm — {draft.tenantName}</h2>
          <p className="adm-warn">This backs up and deletes every row of this merchant. The backup is kept 30 days.
            This can’t be undone from the panel.</p>
          {draft.dryRun && <DryRun preview={draft.dryRun as ActionPreview} />}
          <ConfirmRun run={draft} verb="Delete merchant" onDone={(r) => { setDone(r); setStep('done') }} />
          <button className="adm-btn" onClick={back}>Back</button>
        </>
      )}

      {step === 'done' && done && <DoneStep run={done} onOpenRun={onOpenRun} />}
    </section>
  )
}

function FindAccount({ onChoose }: { onChoose: (a: PurgeAccount) => void }) {
  const [q, setQ] = useState('')
  const [rows, setRows] = useState<PurgeAccount[] | null>(null)
  const [error, setError] = useState<string | null>(null)
  async function find(e: React.FormEvent) {
    e.preventDefault()
    setError(null)
    try {
      setRows((await adminApi.actionFind(q)).accounts)
    } catch (err) {
      setError(errorText(err))
    }
  }
  return (
    <>
      <form className="adm-row" onSubmit={find}>
        <label className="adm-label">Merchant id, owner email, shop domain or name
          <input className="adm-input" value={q} onChange={(e) => setQ(e.target.value)} />
        </label>
        <button className="adm-btn adm-btn-primary" type="submit" disabled={q.trim() === ''}>Find</button>
      </form>
      {error && <p className="adm-error" role="alert">{error}</p>}
      {rows && rows.length === 0 && <p className="adm-empty">No account found.</p>}
      {rows && rows.length > 0 && (
        <table className="adm-table" aria-label="Accounts">
          <thead><tr><th>Merchant</th><th>Owner</th><th>Shops</th><th>Likely duplicates</th><th /></tr></thead>
          <tbody>
            {rows.map((a) => (
              <tr key={a.tenantId}>
                <td>{a.tenantName}<br /><span className="adm-muted-inline adm-mono">{a.tenantId}</span></td>
                <td>{a.ownerEmail ?? '—'}</td>
                <td>{(a.shopDomains ?? []).join(', ') || '—'}</td>
                <td>{(a.duplicateHints ?? []).map((h) => <div key={`${h.match}:${h.otherTenantId}`}>{h.label}</div>)}
                  {(a.duplicateHints ?? []).length === 0 && '—'}</td>
                <td><button className="adm-btn" onClick={() => onChoose(a)} disabled={a.demoOrSimulated}>Choose</button></td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  )
}

function SignOutStep({ preview, run, busy, now, onStart, onDone, onRefresh }: {
  preview: ActionPreview; run: ActionRun | null; busy: boolean; now: () => number
  onStart: () => void; onDone: (r: ActionRun) => void; onRefresh: () => void
}) {
  const signedOutAt = preview.signed_out_at ? new Date(preview.signed_out_at).getTime() : null
  const [tick, setTick] = useState(now())
  useEffect(() => {
    if (!signedOutAt) return
    const t = setInterval(() => setTick(now()), 1000)
    return () => clearInterval(t)
  }, [signedOutAt, now])
  if (signedOutAt) {
    const left = signedOutAt + SIGN_OUT_WAIT_MS - tick
    if (left > 0) {
      const m = Math.floor(left / 60000)
      const s = Math.floor((left % 60000) / 1000)
      return (
        <p className="adm-info" role="timer" aria-label="Wait before deleting">
          Everyone was signed out at {when(preview.signed_out_at)}. You can delete in{' '}
          <strong>{m}:{String(s).padStart(2, '0')}</strong> (anything they had in progress finishes first).
        </p>
      )
    }
    return (
      <p className="adm-info">The wait is over. <button className="adm-btn" onClick={onRefresh}>Check again</button></p>
    )
  }
  if (run && run.status === 'draft') {
    return (
      <div className="adm-info">
        <p>Sign everyone out: ends every session and paired phone, turns every team member off and stops Bosta updates.
          Deleting can start 30 minutes later.</p>
        <ConfirmRun run={run} verb="Sign everyone out" onDone={onDone} />
      </div>
    )
  }
  return (
    <div className="adm-info">
      <p>First sign everyone out. The delete can start 30 minutes after that.</p>
      <button className="adm-btn" onClick={onStart} disabled={busy}>Sign everyone out…</button>
    </div>
  )
}

function DoneStep({ run, onOpenRun }: { run: ActionRun; onOpenRun: (id: string) => void }) {
  const msg = merchantMessageAr(run.tenantName)
  const [copied, setCopied] = useState(false)
  async function copy() {
    try {
      await navigator.clipboard.writeText(msg)
      setCopied(true)
    } catch {
      setCopied(false)
    }
  }
  return (
    <>
      <p className="adm-info" role="status">Deleted {run.tenantName}: {String(run.result?.total_rows ?? '')} rows. Backup kept
        until {when(run.backupKeptUntil)}.</p>
      {run.result && <ResultTable result={run.result} />}
      <h3>Message for the merchant (copy — it isn’t sent)</h3>
      <textarea className="adm-input" dir="rtl" lang="ar" rows={5} readOnly value={msg} aria-label="Message for the merchant" />
      <div className="adm-row">
        <button className="adm-btn" onClick={copy}>{copied ? 'Copied' : 'Copy message'}</button>
        <button className="adm-btn" onClick={() => onOpenRun(run.id)}>Open the run</button>
      </div>
    </>
  )
}
