// Super admin A5b — subscription actions on a merchant's behalf. Each one: choose → dry run (what changes, who is
// e-mailed, or why it's refused) → passkey (and the merchant's name typed for cancel / next month free) → it runs →
// the result shows before / after. History lives on the Actions page. Billing re-checks everything at execute time.
import { useEffect, useState } from 'react'
import {
  adminApi, AdminApiError, type ActionRun, type BillingActionKind, type BillingActionParams, type BillingPreview,
} from './api'
import { withStepUp } from './stepUp'
import { passkeyErrorMessage } from './webauthn'

export const BILLING_ACTIONS: { kind: BillingActionKind; label: string; typedName: boolean }[] = [
  { kind: 'trial_extend', label: 'Extend trial', typedName: false },
  { kind: 'trial_extend_undo', label: 'Undo last trial extension', typedName: false },
  { kind: 'complimentary_month', label: 'Next month free', typedName: true },
  { kind: 'plan_downgrade', label: 'Downgrade at period end', typedName: false },
  { kind: 'cancel_at_period_end', label: 'Cancel at period end', typedName: true },
  { kind: 'cancel_undo', label: 'Undo cancel', typedName: false },
  { kind: 'receipt_copy', label: 'Send a receipt copy', typedName: false },
  { kind: 'retry_charge', label: 'Retry the failed charge', typedName: false },
]

/** Field names of the subscription summary, in plain words. */
const FIELD_LABELS: Record<string, string> = {
  state: 'State', mode: 'Kashier mode', planCode: 'Plan', interval: 'Interval', planVersion: 'Plan version',
  currentPeriodStart: 'Period start', currentPeriodEnd: 'Period end / renews', trialEndsAt: 'Trial ends',
  trialLastDay: 'Last trial day', trialExtensionDays: 'Trial extension (days)', cancelAtPeriodEnd: 'Cancel at period end',
  cancelSource: 'Cancelled by', scheduledPlanCode: 'Scheduled plan', scheduledInterval: 'Scheduled interval',
  scheduledPlanVersion: 'Scheduled version', nextPeriodStatus: 'Next period', complimentaryPeriodStart: 'Free month from',
  complimentaryPeriodEnd: 'Free month until', nextChargeAt: 'Next charge', amountMinor: 'Amount',
  renewalPriceMinor: 'Renewal price', effectiveAt: 'Takes effect', movesToFreeAt: 'Moves to Free', renewsAt: 'Renews',
  receiptNumber: 'Receipt', receiptKind: 'Receipt kind', receiptMode: 'Receipt mode', chargeAmountMinor: 'Charge',
  periodStart: 'Period start', periodEnd: 'Period end', triesToday: 'Tries today', dailyCap: 'Daily limit',
  onSuccess: 'If it succeeds',
}

function errorText(e: unknown): string {
  return e instanceof AdminApiError ? e.message : passkeyErrorMessage(e)
}

function show(k: string, v: unknown): string {
  if (v === undefined || v === null || v === '') return '—'
  if (typeof v === 'boolean') return v ? 'yes' : 'no'
  if (k.endsWith('Minor') && typeof v === 'number') {
    const egp = v / 100
    return `EGP ${egp.toLocaleString('en-US', { maximumFractionDigits: 2 })}`
  }
  if (typeof v === 'string' && /^\d{4}-\d{2}-\d{2}T/.test(v)) {
    const d = new Date(v)
    return Number.isNaN(d.getTime()) ? v : d.toLocaleString()
  }
  return String(v)
}

/** Before → after, the changed fields first. */
export function BeforeAfter({ before, after }: { before?: Record<string, unknown>; after?: Record<string, unknown> }) {
  const b = before ?? {}
  const a = after ?? {}
  const keys = Array.from(new Set([...Object.keys(a), ...Object.keys(b)]))
  const changed = keys.filter((k) => k in a && show(k, a[k]) !== show(k, b[k]))
  const rest = keys.filter((k) => !changed.includes(k) && k in b && b[k] !== null && b[k] !== undefined)
  return (
    <div className="adm-scroll">
      <table className="adm-table" aria-label="Before and after">
        <thead><tr><th>Field</th><th>Now</th><th>After</th></tr></thead>
        <tbody>
          {changed.map((k) => (
            <tr key={k} data-changed="yes"><td>{FIELD_LABELS[k] ?? k}</td><td>{show(k, b[k])}</td><td><strong>{show(k, a[k])}</strong></td></tr>
          ))}
          {rest.map((k) => (
            <tr key={k}><td>{FIELD_LABELS[k] ?? k}</td><td>{show(k, b[k])}</td><td className="adm-muted-inline">unchanged</td></tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

export function BillingDryRun({ preview }: { preview: BillingPreview }) {
  return (
    <div className="adm-stack-sm">
      {preview.runningMode && <p className="adm-muted">Kashier mode running: {preview.runningMode}</p>}
      {preview.refusal ? (
        <p className="adm-error" role="alert" data-refusal={preview.refusal.code}>
          Can’t do this: {preview.refusal.message} <span className="adm-mono">({preview.refusal.code})</span>
        </p>
      ) : (
        <>
          <BeforeAfter before={preview.before} after={preview.after} />
          {(preview.notes ?? []).map((n) => <p key={n} className="adm-muted">{n}</p>)}
          <h4>E-mails</h4>
          <ul aria-label="E-mails">
            {(preview.emails ?? []).map((e, i) => (
              <li key={i}>{e.sent ? 'Sent' : 'Not sent'} — {e.what ?? e.notice} to {e.to}{e.why ? ` (${e.why})` : ''}</li>
            ))}
            <li>Every founder gets the action notice (ids and codes only).</li>
          </ul>
        </>
      )}
    </div>
  )
}

export interface ReceiptOption { id: string; number: string }

/** An action chosen elsewhere (the merchant page's Actions menu); `n` changes on every pick. */
export interface BillingActionRequest { kind: BillingActionKind; n: number }

/** The buttons + one dialog at a time. `receipts` (from the Billing section) enables "Send a receipt copy". */
export function BillingActions({ tenantId, tenantName, receipts, onDone, request, onRequestTaken }: {
  tenantId: string; tenantName: string; receipts?: ReceiptOption[]; onDone?: (r: ActionRun) => void
  request?: BillingActionRequest | null; onRequestTaken?: () => void
}) {
  const [kind, setKind] = useState<BillingActionKind | null>(null)
  const actions = BILLING_ACTIONS.filter((a) => a.kind !== 'receipt_copy' || (receipts && receipts.length > 0))
  const [noReceipts, setNoReceipts] = useState(false)
  useEffect(() => {
    if (!request) return
    const missing = request.kind === 'receipt_copy' && !(receipts && receipts.length > 0)
    setNoReceipts(missing)
    if (!missing) setKind(request.kind)
    onRequestTaken?.()
    // only a new pick opens a dialog
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [request?.n])
  return (
    <section className="adm-section" aria-label="Subscription actions">
      <h3>Subscription actions</h3>
      <div className="adm-row">
        {actions.map((a) => (
          <button key={a.kind} type="button" className="adm-btn" aria-pressed={kind === a.kind}
                  onClick={() => { setNoReceipts(false); setKind(a.kind) }}>{a.label}</button>
        ))}
      </div>
      {noReceipts && !kind && <p className="adm-muted" role="status">No receipts to send yet.</p>}
      {kind && (
        <BillingActionDialog key={kind} kind={kind} tenantId={tenantId} tenantName={tenantName} receipts={receipts}
                             onClose={() => setKind(null)} onDone={onDone} />
      )}
    </section>
  )
}

type Step = 'params' | 'preview' | 'confirm' | 'done'

export function BillingActionDialog({ kind, tenantId, tenantName, receipts, onClose, onDone }: {
  kind: BillingActionKind; tenantId: string; tenantName: string; receipts?: ReceiptOption[]
  onClose: () => void; onDone?: (r: ActionRun) => void
}) {
  const meta = BILLING_ACTIONS.find((a) => a.kind === kind)!
  const [step, setStep] = useState<Step>('params')
  const [days, setDays] = useState(7)
  const [planCode, setPlanCode] = useState('plus')
  const [interval, setPlanInterval] = useState('month')
  const [receiptId, setReceiptId] = useState(receipts?.[0]?.id ?? '')
  const [preview, setPreview] = useState<BillingPreview | null>(null)
  const [run, setRun] = useState<ActionRun | null>(null)
  const [typed, setTyped] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  function params(): BillingActionParams {
    if (kind === 'trial_extend') return { days }
    if (kind === 'plan_downgrade') return { planCode, interval }
    if (kind === 'receipt_copy') return { receiptId }
    return {}
  }

  async function doPreview() {
    setBusy(true); setError(null)
    try {
      setPreview(await adminApi.billingActionPreview(kind, tenantId, params()))
      setStep('preview')
    } catch (e) { setError(errorText(e)) } finally { setBusy(false) }
  }

  async function doDraft() {
    setBusy(true); setError(null)
    try {
      setRun(await adminApi.billingActionCreate(kind, tenantId, params()))
      setStep('confirm')
    } catch (e) { setError(errorText(e)) } finally { setBusy(false) }
  }

  async function doConfirm() {
    if (!run) return
    setBusy(true); setError(null)
    try {
      const done = await withStepUp(() => adminApi.actionConfirm(run.id, meta.typedName ? typed : ''))
      setRun(done); setStep('done'); onDone?.(done)
    } catch (e) {
      setError(errorText(e))
    } finally { setBusy(false) }
  }

  async function doCancel() {
    if (run && step === 'confirm') {
      try { await adminApi.actionCancel(run.id) } catch { /* it expires on its own */ }
    }
    onClose()
  }

  return (
    <div className="adm-form" role="dialog" aria-label={meta.label}>
      <h4>{meta.label} — {tenantName}</h4>
      {step === 'params' && (
        <>
          {kind === 'trial_extend' && (
            <label className="adm-label">Days to add (1–30, at most 30 in total)
              <input className="adm-input" type="number" min={1} max={30} value={days}
                     onChange={(e) => setDays(Number(e.target.value))} />
            </label>
          )}
          {kind === 'plan_downgrade' && (
            <div className="adm-row">
              <label className="adm-label">Plan
                <select className="adm-input" value={planCode} onChange={(e) => setPlanCode(e.target.value)}>
                  <option value="plus">Plus</option><option value="pro">Pro</option><option value="max">Max</option>
                </select>
              </label>
              <label className="adm-label">Interval
                <select className="adm-input" value={interval} onChange={(e) => setPlanInterval(e.target.value)}>
                  <option value="month">Monthly</option><option value="year">Yearly</option>
                </select>
              </label>
            </div>
          )}
          {kind === 'receipt_copy' && (
            <label className="adm-label">Receipt
              <select className="adm-input" value={receiptId} onChange={(e) => setReceiptId(e.target.value)}>
                {(receipts ?? []).map((r) => <option key={r.id} value={r.id}>{r.number}</option>)}
              </select>
            </label>
          )}
          <div className="adm-row">
            <button type="button" className="adm-btn adm-btn-primary" disabled={busy} onClick={doPreview}>Show what will change</button>
            <button type="button" className="adm-btn" onClick={onClose}>Close</button>
          </div>
        </>
      )}
      {step === 'preview' && preview && (
        <>
          <BillingDryRun preview={preview} />
          <div className="adm-row">
            {!preview.refusal && <button type="button" className="adm-btn adm-btn-primary" disabled={busy} onClick={doDraft}>Continue</button>}
            <button type="button" className="adm-btn" onClick={() => setStep('params')}>Back</button>
            <button type="button" className="adm-btn" onClick={onClose}>Close</button>
          </div>
        </>
      )}
      {step === 'confirm' && run && (
        <>
          {meta.typedName && (
            <label className="adm-label">Type <strong>{run.tenantName}</strong> to confirm
              <input className="adm-input" value={typed} onChange={(e) => setTyped(e.target.value)} autoComplete="off" />
            </label>
          )}
          <p className="adm-muted">You’ll confirm with a passkey. It runs as soon as you confirm.</p>
          <div className="adm-row">
            <button type="button" className="adm-btn adm-btn-danger" disabled={busy || (meta.typedName && !typed.trim())}
                    onClick={doConfirm}>Confirm with passkey</button>
            <button type="button" className="adm-btn" disabled={busy} onClick={doCancel}>Cancel</button>
          </div>
        </>
      )}
      {step === 'done' && run && (
        <>
          <p role="status">{run.status === 'done' ? 'Done.' : `Ended: ${run.status}${run.error ? ` (${run.error})` : ''}`}</p>
          {run.result && (
            <BeforeAfter before={run.result.before as Record<string, unknown>}
                         after={run.result.after as Record<string, unknown>} />
          )}
          <div className="adm-row"><button type="button" className="adm-btn" onClick={onClose}>Close</button></div>
        </>
      )}
      {error && <p className="adm-error" role="alert">{error}</p>}
    </div>
  )
}
