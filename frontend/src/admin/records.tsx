// Super admin A2b — record detail views: order, piece, AWB, merchant 360. Read-only; every open is logged by the
// server. Customer data arrives masked; "Reveal" goes through the A2a reveal endpoint (passkey step-up). The URL holds
// only the record's type, merchant and id — never a search query (that stays in memory, for "Back to results").
import { useEffect, useState, type ReactNode } from 'react'
import { MerchantBilling } from './subscriptions'
import { BILLING_ACTIONS, type BillingActionRequest } from './billingActions'
import { DataTable, Pill, Tile, TileRow, type Tone } from './ui'
import { MerchantSnapshot } from './snapshot'
import { adminApi, AdminApiError, type BillingActionKind, type RecordResponse } from './api'
import { MerchantFlags } from './flags'
import { lastSearch } from './searchMemory'
import { withStepUp } from './stepUp'
import { passkeyErrorMessage } from './webauthn'

type J = Record<string, unknown>
type Nav = (path: string) => void

export function recordPath(type: string, tenantId: string, id: string): string {
  return `/record/${encodeURIComponent(type)}/${encodeURIComponent(tenantId)}/${encodeURIComponent(id)}`
}

export function parseRecordPath(path: string): { type: string; tenantId: string; id: string } | null {
  const m = /^\/record\/([^/]+)\/([^/]+)\/([^/]+)$/.exec(path)
  return m ? { type: decodeURIComponent(m[1]), tenantId: decodeURIComponent(m[2]), id: decodeURIComponent(m[3]) } : null
}

const FIELD_LABELS: Record<string, string> = {
  customer_name: 'name', customer_phone: 'phone', address: 'address', customer_email: 'email',
}

const KIND_LABELS: Record<string, string> = {
  shopify: 'Shopify order',
  portal_pre_connect: 'Portal pre-connect order',
  shopify_exchange_shadow: 'Shopify exchange (shadow)',
  exchange_replacement: 'Exchange replacement',
  internal: 'Internal order',
}

type State =
  | { kind: 'loading' }
  | { kind: 'not-found' }
  | { kind: 'unavailable'; message: string }
  | { kind: 'error'; message: string }
  | { kind: 'done'; data: RecordResponse }

// ── helpers ───────────────────────────────────────────────────────────────────────────────────────────────────────

const s = (o: J | undefined, k: string): string | null =>
  o && typeof o[k] === 'string' && o[k] !== '' ? (o[k] as string) : null
const n = (o: J | undefined, k: string): number | null => (o && typeof o[k] === 'number' ? (o[k] as number) : null)
const arr = (o: J | undefined, k: string): J[] => (o && Array.isArray(o[k]) ? (o[k] as J[]) : [])
const obj = (o: J | undefined, k: string): J | undefined =>
  o && o[k] && typeof o[k] === 'object' && !Array.isArray(o[k]) ? (o[k] as J) : undefined
const words = (v: string | null) => (v ? v.replace(/^status\./, '').replace(/_/g, ' ') : '—')

function when(iso: unknown): string {
  if (typeof iso !== 'string' || !iso) return '—'
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleString()
}

function day(iso: unknown): string {
  if (typeof iso !== 'string' || !iso) return '—'
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleDateString(undefined, { day: 'numeric', month: 'short' })
}

function Link({ to, navigate, children }: { to: string; navigate: Nav; children: ReactNode }) {
  return <a href={to} className="adm-a" onClick={(e) => { e.preventDefault(); navigate(to) }}>{children}</a>
}

function Facts({ items }: { items: [string, ReactNode][] }) {
  return (
    <dl className="adm-facts">
      {items.filter(([, v]) => v !== null && v !== undefined && v !== '').map(([k, v]) => (
        <div key={k}><dt>{k}</dt><dd>{v}</dd></div>
      ))}
    </dl>
  )
}

function Section({ title, count, children }: { title: string; count?: number; children: ReactNode }) {
  return (
    <section className="adm-section" aria-label={title}>
      <h2>{title}{count !== undefined && <span className="adm-muted-inline"> {count}</span>}</h2>
      {children}
    </section>
  )
}

function None({ text }: { text: string }) {
  return <p className="adm-muted">{text}</p>
}

function Flag({ children, tone }: { children: ReactNode; tone?: 'warn' | 'bad' }) {
  return <span className={tone === 'bad' ? 'adm-chip adm-chip-bad' : tone === 'warn' ? 'adm-chip adm-chip-warn' : 'adm-chip'}>{children}</span>
}

export function RevealFields({ tenantId, entityType, entityId, fields }: {
  tenantId: string; entityType: string; entityId: string; fields: string[]
}) {
  const [shown, setShown] = useState<Record<string, string>>({})
  const [error, setError] = useState<string | null>(null)
  if (fields.length === 0) return null
  async function reveal(field: string) {
    setError(null)
    try {
      const r = await withStepUp(() => adminApi.reveal(tenantId, entityType, entityId, field))
      setShown((x) => ({ ...x, [field]: r.value }))
    } catch (e) {
      setError(e instanceof AdminApiError ? e.message : passkeyErrorMessage(e))
    }
  }
  return (
    <div className="adm-reveal adm-reveal-inline">
      {fields.map((f) => shown[f] !== undefined
        ? <span key={f} className="adm-revealed"><span className="adm-muted-inline">{FIELD_LABELS[f] ?? f}:</span> {shown[f]}</span>
        : <button key={f} className="adm-link" onClick={() => reveal(f)}>Reveal {FIELD_LABELS[f] ?? f}</button>)}
      {error && <span className="adm-error" role="alert">{error}</span>}
    </div>
  )
}

function WhyStuck({ w }: { w: J | undefined }) {
  const [open, setOpen] = useState(false)
  if (!w) return null
  const findings = arr(w, 'findings')
  const rule = s(w, 'rule')
  return (
    <section className={rule ? 'adm-why adm-why-stuck' : 'adm-why'} aria-label="Why is this stuck">
      <h2>Why is this stuck?</h2>
      <p className="adm-why-line">{s(w, 'line')}</p>
      {rule && <p className="adm-muted-inline">Rule: <code>{rule}</code></p>}
      {findings.length > 0 && (
        <>
          <button className="adm-link" aria-expanded={open} onClick={() => setOpen(!open)}>
            {open ? 'Hide details' : `Details (${findings.length})`}
          </button>
          {open && (
            <ul className="adm-why-list">
              {findings.map((f, i) => (
                <li key={i}>
                  <span>{s(f, 'line')}</span>
                  {f.blocking === false && <span className="adm-muted-inline"> · context</span>}
                  <br /><code className="adm-muted-inline">{s(f, 'rule')}</code>
                  {s(f, 'detail') && <><br /><span className="adm-muted-inline">{s(f, 'detail')}</span></>}
                </li>
              ))}
            </ul>
          )}
        </>
      )}
    </section>
  )
}

function Alerts({ list }: { list: J[] }) {
  return (
    <Section title="Open alerts" count={list.length}>
      {list.length === 0 ? <None text="No open alerts." /> : (
        <table className="adm-table">
          <thead><tr><th>Severity</th><th>Alert</th><th>Since</th></tr></thead>
          <tbody>{list.map((a, i) => (
            <tr key={i}>
              <td>{s(a, 'severity')}</td>
              <td>{s(a, 'descriptionEn') ?? s(a, 'type')}<br /><code className="adm-muted-inline">{s(a, 'type')}</code></td>
              <td>{when(a.occurredAt)}</td>
            </tr>))}
          </tbody>
        </table>
      )}
    </Section>
  )
}

function Timeline({ rows }: { rows: J[] }) {
  return (
    <Section title="Timeline" count={rows.length}>
      {rows.length === 0 ? <None text="Nothing recorded yet." /> : (
        <ol className="adm-timeline">
          {rows.map((r, i) => (
            <li key={i} className={r.problem ? 'adm-tl-problem' : undefined}>
              <time>{when(r.at)}</time>
              <span className="adm-chip adm-chip-muted">{s(r, 'source')}</span>
              <span className="adm-tl-key">{words(s(r, 'key'))}</span>
              {s(r, 'detail') && <span> · {s(r, 'detail')}</span>}
              {s(r, 'from') && <span> · {s(r, 'from')} → {s(r, 'to')}</span>}
              {s(r, 'trackingNumber') && <span> · AWB {s(r, 'trackingNumber')}</span>}
              {s(r, 'location') && <span className="adm-muted-inline"> · {s(r, 'location')}</span>}
              {s(r, 'actor') && <span className="adm-muted-inline"> · {s(r, 'actor')}</span>}
            </li>
          ))}
        </ol>
      )}
    </Section>
  )
}

function LegFlags({ l }: { l: J }) {
  return (
    <>
      {s(l, 'supersededAt') && <Flag tone="warn">superseded {s(l, 'supersededReason') ? `(${words(s(l, 'supersededReason'))})` : ''}</Flag>}
      {s(l, 'deletedInBostaAt') && <Flag tone="bad">deleted in Bosta</Flag>}
    </>
  )
}

// ── views ─────────────────────────────────────────────────────────────────────────────────────────────────────────

function OrderView({ v, tenantId, navigate }: { v: J; tenantId: string; navigate: Nav }) {
  const o = obj(v, 'order') ?? {}
  const totals = obj(o, 'totals')
  const go = (type: string, id: string) => recordPath(type, tenantId, id)
  return (
    <div className="adm-record">
      <section className="adm-summary" aria-label="Order summary">
        <div className="adm-summary-head">
          <h2>Order {s(o, 'number')}</h2>
          <Flag>{KIND_LABELS[s(o, 'kind') ?? ''] ?? s(o, 'kind')}</Flag>
          <span className={`adm-status adm-tone-${s(o, 'statusTone') ?? 'neutral'}`}>{words(s(o, 'status'))}</span>
          {o.onHold === true && <Flag tone="warn">on hold</Flag>}
          {o.redacted === true && <Flag>redacted</Flag>}
        </div>
        <Facts items={[
          ['Placed', when(o.placedAt)],
          ['Stored status', s(o, 'orderStatus')],
          ['Payment', [s(o, 'paymentMethod'), n(o, 'codAmount') !== null ? `COD EGP ${n(o, 'codAmount')}` : null].filter(Boolean).join(' · ') || null],
          ['Items', totals ? `${n(totals, 'units')} units · ${n(totals, 'lines')} lines` : null],
          ['Customer', [s(o, 'customer'), s(o, 'phone')].filter(Boolean).join(' · ') || null],
          ['Hold reason', s(o, 'holdReason')],
          ['Shipping', s(o, 'shippingBadge')],
          ['With the courier', o.physicallyWithCourier === true ? 'yes' : null],
        ]} />
        <RevealFields tenantId={tenantId} entityType="order" entityId={s(o, 'id') ?? ''}
                      fields={Array.isArray(o.revealable) ? (o.revealable as string[]) : []} />
      </section>

      <WhyStuck w={obj(v, 'whyStuck')} />

      <Section title="Lines" count={arr(v, 'lines').length}>
        <table className="adm-table">
          <thead><tr><th>Product</th><th>SKU</th><th className="adm-right">Qty</th></tr></thead>
          <tbody>{arr(v, 'lines').map((l, i) => (
            <tr key={i}><td>{[s(l, 'product'), s(l, 'variant')].filter(Boolean).join(' · ')}
              {s(l, 'exchangeFor') && <span className="adm-muted-inline"> · {s(l, 'exchangeFor')}</span>}</td>
              <td>{s(l, 'sku') ?? '—'}</td><td className="adm-right">{n(l, 'quantity')}</td></tr>))}
          </tbody>
        </table>
      </Section>

      <Section title="Pieces" count={arr(v, 'pieces').length}>
        {arr(v, 'pieces').length === 0 ? <None text="No piece was ever on this order." /> : (
          <table className="adm-table">
            <thead><tr><th>Piece</th><th>Product</th><th>Status now</th><th>Location</th><th>On this order</th></tr></thead>
            <tbody>{arr(v, 'pieces').map((p) => (
              <tr key={s(p, 'id')}>
                <td><Link to={go('piece', s(p, 'id') ?? '')} navigate={navigate}>{s(p, 'code')}</Link></td>
                <td>{[s(p, 'product'), s(p, 'variant')].filter(Boolean).join(' · ')}</td>
                <td>{words(s(p, 'status'))}</td>
                <td>{s(p, 'location') ?? '—'}</td>
                <td>{p.onOrderNow === true ? 'now' : 'earlier'}{p.cameBack === true && <> · <Flag>came back</Flag></>}
                  {s(p, 'allocation') && <span className="adm-muted-inline"> · {s(p, 'allocation')}</span>}</td>
              </tr>))}
            </tbody>
          </table>
        )}
      </Section>

      <Section title="Shipments" count={arr(v, 'shipments').length}>
        {arr(v, 'shipments').length === 0 ? <None text="No waybill." /> : (
          <table className="adm-table">
            <thead><tr><th>AWB</th><th>Leg</th><th>Courier</th><th>State</th><th>Flags</th></tr></thead>
            <tbody>{arr(v, 'shipments').map((l) => (
              <tr key={s(l, 'id')}>
                <td><Link to={go('shipment', s(l, 'id') ?? '')} navigate={navigate}>{s(l, 'trackingNumber')}</Link></td>
                <td>{s(l, 'leg')}</td>
                <td>{s(l, 'provider') === 'generic' ? (s(l, 'carrierName') ?? 'Other courier') : 'Bosta'}</td>
                <td>{words(s(l, 'internalState'))}{s(l, 'legStatus') && <span className="adm-muted-inline"> · {words(s(l, 'legStatus'))}</span>}</td>
                <td><LegFlags l={l} /></td>
              </tr>))}
            </tbody>
          </table>
        )}
      </Section>

      <Section title="Returns & exchanges" count={arr(v, 'returnRequests').length + arr(v, 'exchanges').length}>
        {arr(v, 'returnRequests').length + arr(v, 'exchanges').length === 0 ? <None text="None." /> : (
          <table className="adm-table">
            <thead><tr><th>Record</th><th>Status</th><th>Booking</th><th>Created</th></tr></thead>
            <tbody>
              {arr(v, 'returnRequests').map((r) => (
                <tr key={s(r, 'id')}><td>{s(r, 'reference')} · {s(r, 'type')}</td><td>{words(s(r, 'status'))}</td>
                  <td>{s(r, 'bookingStatus') ?? '—'}{s(r, 'trackingNumber') && ` · AWB ${s(r, 'trackingNumber')}`}</td>
                  <td>{when(r.createdAt)}</td></tr>))}
              {arr(v, 'exchanges').map((e) => (
                <tr key={s(e, 'id')}><td>Exchange AWB {s(e, 'trackingNumber')} · {s(e, 'role')}
                  {s(e, 'otherOrderId') && <> · <Link to={go('order', s(e, 'otherOrderId')!)} navigate={navigate}>other order</Link></>}</td>
                  <td>{words(s(e, 'status'))}</td><td>{e.fromRequest ? 'from a request' : 'Bosta dashboard'}</td>
                  <td>{when(e.createdAt)}</td></tr>))}
            </tbody>
          </table>
        )}
      </Section>

      <Alerts list={arr(v, 'exceptions')} />
      <Timeline rows={arr(v, 'timeline')} />
    </div>
  )
}

function PieceView({ v, tenantId, navigate }: { v: J; tenantId: string; navigate: Nav }) {
  const p = obj(v, 'piece') ?? {}
  return (
    <div className="adm-record">
      <section className="adm-summary" aria-label="Piece summary">
        <div className="adm-summary-head">
          <h2>Piece {s(p, 'code')}</h2>
          <span className="adm-status">{words(s(p, 'status'))}</span>
        </div>
        <Facts items={[
          ['Product', [s(p, 'product'), s(p, 'variant')].filter(Boolean).join(' · ') || null],
          ['SKU', s(p, 'sku')],
          ['Barcode', s(p, 'barcode')],
          ['Location', s(p, 'location')],
          ['Condition', s(p, 'condition')],
          ['Received', when(p.createdAt)],
        ]} />
      </section>
      <Section title="Orders over time" count={arr(v, 'orders').length}>
        {arr(v, 'orders').length === 0 ? <None text="Never on an order." /> : (
          <table className="adm-table">
            <thead><tr><th>Order</th><th>Kind</th><th>First</th><th>Last</th><th>Now</th></tr></thead>
            <tbody>{arr(v, 'orders').map((o) => (
              <tr key={s(o, 'orderId')}>
                <td><Link to={recordPath('order', tenantId, s(o, 'orderId') ?? '')} navigate={navigate}>{s(o, 'number') ?? 'order'}</Link></td>
                <td>{KIND_LABELS[s(o, 'kind') ?? ''] ?? '—'}</td>
                <td>{when(o.firstAt)}</td><td>{when(o.lastAt)}</td>
                <td>{s(o, 'orderId') === s(p, 'currentOrderId') ? 'current' : ''}</td>
              </tr>))}
            </tbody>
          </table>
        )}
      </Section>
      <Timeline rows={arr(v, 'timeline')} />
    </div>
  )
}

function AwbView({ v, tenantId, navigate }: { v: J; tenantId: string; navigate: Nav }) {
  const legs = arr(v, 'legs')
  return (
    <div className="adm-record">
      <section className="adm-summary" aria-label="AWB summary">
        <div className="adm-summary-head">
          <h2>AWB {s(v, 'trackingNumber')}</h2>
          {legs.length === 0 && <Flag tone="warn">not linked to an order</Flag>}
        </div>
        {s(v, 'orderId') && (
          <p><Link to={recordPath('order', tenantId, s(v, 'orderId')!)} navigate={navigate}>
            Open order {s(legs[0], 'orderNumber') ?? ''}</Link></p>
        )}
      </section>
      <WhyStuck w={obj(v, 'whyStuck')} />
      <Section title="Legs" count={legs.length}>
        {legs.length === 0 ? <None text="No shipment carries this AWB." /> : legs.map((l) => (
          <div key={s(l, 'id')} className="adm-leg">
            <p className="adm-row adm-wrap">
              <strong>{s(l, 'leg')} leg</strong>
              <span>{s(l, 'provider') === 'generic' ? (s(l, 'carrierName') ?? 'Other courier') : 'Bosta'}</span>
              <span>{words(s(l, 'internalState'))}</span>
              {n(l, 'providerState') !== null && <span className="adm-muted-inline">Bosta state {n(l, 'providerState')}</span>}
              {s(l, 'orderNumber') && <span className="adm-muted-inline">order {s(l, 'orderNumber')}</span>}
              <LegFlags l={l} />
            </p>
            <table className="adm-table">
              <thead><tr><th>When</th><th>State</th><th>Bosta</th><th>Source</th></tr></thead>
              <tbody>{arr(l, 'history').map((h, i) => (
                <tr key={i}><td>{when(h.occurredAt)}</td><td>{words(s(h, 'state'))}</td>
                  <td>{n(h, 'providerState') ?? '—'}{s(h, 'exceptionReason') && ` · ${s(h, 'exceptionReason')}`}</td>
                  <td>{s(h, 'source') ?? 'bosta'}</td></tr>))}
              </tbody>
            </table>
          </div>
        ))}
      </Section>
      <Section title="Unlinked deliveries" count={arr(v, 'unlinked').length}>
        {arr(v, 'unlinked').length === 0 ? <None text="None for this AWB." /> : (
          <table className="adm-table">
            <thead><tr><th>Seen</th><th>Bosta</th><th>Why unlinked</th><th>Relink</th><th>Resolved</th></tr></thead>
            <tbody>{arr(v, 'unlinked').map((u) => (
              <tr key={String(u.id)}><td>{when(u.firstSeenAt)} → {when(u.lastSeenAt)}</td>
                <td>{s(u, 'bostaType')} · {n(u, 'bostaState')}</td><td>{s(u, 'matchReason') ?? '—'}</td>
                <td>{s(u, 'relinkOutcome') ?? '—'}</td><td>{u.resolved ? 'yes' : 'no'}</td></tr>))}
            </tbody>
          </table>
        )}
      </Section>
      <Alerts list={arr(v, 'exceptions')} />
    </div>
  )
}

/** The merchant page's Actions menu: the six subscription actions open their dialog in the Billing section (the same
 *  dry run → passkey → typed name flow as there); sign-out and delete open the guided wizard on the Actions page. */
const MENU_BILLING: BillingActionKind[] = [
  'trial_extend', 'complimentary_month', 'plan_downgrade', 'cancel_at_period_end', 'receipt_copy', 'retry_charge',
]

function ActionsMenu({ onBilling, navigate, onClose }: {
  onBilling: (k: BillingActionKind) => void; navigate: Nav; onClose: () => void
}) {
  return (
    <div id="adm-m360-actions" className="adm-actmenu" role="group" aria-label="Merchant actions">
      <div className="adm-actmenu-grid">
        {MENU_BILLING.map((k) => (
          <button key={k} type="button" className="adm-actmenu-item"
                  onClick={() => { onClose(); onBilling(k) }}>{BILLING_ACTIONS.find((a) => a.kind === k)?.label ?? k}</button>
        ))}
        <button type="button" className="adm-actmenu-item" onClick={() => navigate('/actions?wizard=purge')}>Sign everyone out</button>
        <button type="button" className="adm-actmenu-item adm-actmenu-danger"
                onClick={() => navigate('/actions?wizard=purge')}>Delete merchant…</button>
      </div>
      <p className="adm-muted adm-actmenu-note">Every action shows a dry run, asks for your passkey, and emails all founders
        when it runs. Sign everyone out and Delete merchant open the guided wizard on the Actions page.</p>
    </div>
  )
}

const STATE_TONE: Record<string, Tone> = { active: 'good', trialing: 'info', past_due: 'bad', free: 'grey' }

function MerchantView({ v, tenantId, navigate }: { v: J; tenantId: string; navigate: Nav }) {
  const conn = obj(v, 'connections') ?? {}
  const billing = obj(v, 'billing') ?? {}
  const counts = obj(v, 'counts') ?? {}
  const pieces = obj(counts, 'piecesByStatus') ?? {}
  const sev = obj(counts, 'openExceptions') ?? {}
  const portal = obj(conn, 'returnsPortal') ?? {}
  const stores = arr(conn, 'stores')
  const couriers = arr(conn, 'couriers')
  const [menu, setMenu] = useState(false)
  const [request, setRequest] = useState<BillingActionRequest | null>(null)
  const pieceTotal = Object.values(pieces).reduce<number>((t, c) => t + (typeof c === 'number' ? c : 0), 0)
  const alertTotal = ['critical', 'high', 'medium', 'low'].reduce((t, k) => t + (n(sev, k) ?? 0), 0)
  const billingState = s(billing, 'state')
  const planPill = s(billing, 'plan')
    ? [billingState === 'trialing' ? 'Trial' : null, s(billing, 'plan')?.replace(/^./, (c) => c.toUpperCase()),
      billingState === 'trialing' && s(billing, 'trialEndsAt') ? `ends ${day(billing.trialEndsAt)}` : null].filter(Boolean).join(' · ')
    : null
  return (
    <div className="adm-record adm-m360">
      <a href="/merchants" className="adm-back" onClick={(e) => { e.preventDefault(); navigate('/merchants') }}>← Merchants</a>
      <section className="adm-summary adm-m360-head" aria-label="Merchant summary">
        <div className="adm-m360-top">
          <div className="adm-m360-id">
            <div className="adm-summary-head">
              <h2 className="adm-m360-name">{s(v, 'name')}</h2>
            </div>
            <div className="adm-m360-pills">
              {v.demo === true && <Pill tone="warn">demo</Pill>}
              {s(v, 'status') && <Pill className="adm-status" tone={s(v, 'status') === 'active' ? 'good' : 'grey'}>{s(v, 'status')}</Pill>}
              {planPill && <Pill tone={STATE_TONE[billingState ?? ''] ?? 'grey'}>{planPill}</Pill>}
              {stores.map((st) => (
                <Pill key={s(st, 'shopDomain')} tone={s(st, 'status') === 'connected' ? 'good' : 'bad'}>
                  Shopify {s(st, 'status') === 'connected' ? 'connected' : words(s(st, 'status'))}</Pill>))}
              {couriers.map((c, i) => (
                <Pill key={i} tone={s(c, 'keyHealth') === 'rejected' ? 'bad' : s(c, 'status') === 'active' ? 'good' : 'grey'}>
                  {(s(c, 'provider') ?? 'courier').replace(/^./, (x) => x.toUpperCase())}{' '}
                  {s(c, 'keyHealth') === 'rejected' ? 'key rejected' : words(s(c, 'status'))}</Pill>))}
            </div>
          </div>
          <div className="adm-m360-buttons">
            <button type="button" className="adm-btn adm-btn-primary" aria-expanded={menu} aria-controls="adm-m360-actions"
                    onClick={() => setMenu(!menu)}>Actions <span aria-hidden="true">▾</span></button>
          </div>
        </div>
        {menu && <ActionsMenu navigate={navigate} onClose={() => setMenu(false)}
                              onBilling={(k) => setRequest((r) => ({ kind: k, n: (r?.n ?? 0) + 1 }))} />}
        <Facts items={[
          ['Since', when(v.createdAt)],
          ['Owner', [s(obj(v, 'owner'), 'name'), s(obj(v, 'owner'), 'email')].filter(Boolean).join(' · ') || null],
          ['Packing mode', words(s(v, 'packingMode'))],
          ['Plan', [s(billing, 'plan'), s(billing, 'interval'), words(s(billing, 'state'))].filter((x) => x && x !== '—').join(' · ') || null],
          ['Billing', [s(billing, 'pastDueSince') && `past due since ${when(billing.pastDueSince)}`,
            s(billing, 'trialEndsAt') && `trial ends ${when(billing.trialEndsAt)}`,
            s(billing, 'currentPeriodEnd') && `period ends ${when(billing.currentPeriodEnd)}`,
            billing.cancelAtPeriodEnd === true && 'cancels at period end',
            s(billing, 'scheduledPlan') && `→ ${s(billing, 'scheduledPlan')}`].filter(Boolean).join(' · ') || null],
        ]} />
      </section>
      <MerchantSnapshot tenantId={tenantId} />
      <section className="adm-section adm-m360-counts" aria-label="Counts">
        <h2>Counts</h2>
        <TileRow>
          <Tile label="Orders, last 30 days" value={n(counts, 'ordersLast30Days') ?? 0} />
          <Tile label="Open alerts" value={alertTotal} tone={(n(sev, 'critical') ?? 0) + (n(sev, 'high') ?? 0) > 0 ? 'bad' : undefined}
                sub={['critical', 'high', 'medium', 'low'].map((k) => `${n(sev, k) ?? 0} ${k}`).join(' · ')} />
          <Tile label="Pieces" value={pieceTotal}
                sub={Object.keys(pieces).length === 0 ? 'none'
                  : Object.entries(pieces).map(([k, c]) => `${c} ${k.replace(/_/g, ' ')}`).join(' · ')} />
          <Tile label="Returns portal" value={portal.enabled === true ? 'On' : 'Off'} sub={s(portal, 'slug') ?? undefined} />
        </TileRow>
      </section>
      <div className="adm-m360-grid">
        <div className="adm-m360-col">
          <Section title="Connections">
            <DataTable>
              <thead><tr><th>Connection</th><th>Status</th><th>Details</th></tr></thead>
              <tbody>
                {stores.map((st) => (
                  <tr key={s(st, 'shopDomain')}><td>Shopify · {s(st, 'shopDomain')}</td><td>{s(st, 'status')}</td>
                    <td>{[s(st, 'connectionType'), s(st, 'disconnectReason'), s(st, 'returnsAccess') && `returns ${s(st, 'returnsAccess')}`,
                      s(st, 'lastSyncAt') && `synced ${when(st.lastSyncAt)}`].filter(Boolean).join(' · ')}</td></tr>))}
                {couriers.map((c, i) => (
                  <tr key={i}><td>Courier · {s(c, 'provider')}</td><td>{s(c, 'status')}</td>
                    <td>{s(c, 'keyHealth') === 'rejected'
                      ? <Flag tone="bad">API key rejected since {when(c.keyRejectedSince)}</Flag> : 'key ok'}</td></tr>))}
                {conn.simulatedCourier === true && <tr><td>Courier</td><td>simulated</td><td>review mode</td></tr>}
                <tr><td>Returns portal</td><td>{portal.enabled === true ? 'on' : 'off'}</td><td>{s(portal, 'slug') ?? '—'}</td></tr>
              </tbody>
            </DataTable>
          </Section>
          <Section title="Last orders" count={arr(v, 'recentOrders').length}>
            {arr(v, 'recentOrders').length === 0 ? <None text="No orders yet." /> : (
              <DataTable>
                <thead><tr><th>Order</th><th>Status</th><th>Placed</th></tr></thead>
                <tbody>{arr(v, 'recentOrders').map((o) => (
                  <tr key={s(o, 'id')}><td><Link to={recordPath('order', tenantId, s(o, 'id') ?? '')} navigate={navigate}>{s(o, 'number')}</Link></td>
                    <td><span className={`adm-status adm-tone-${s(o, 'statusTone') ?? 'neutral'}`}>{words(s(o, 'status'))}</span></td>
                    <td className="adm-nowrap">{when(o.placedAt)}</td></tr>))}
                </tbody>
              </DataTable>
            )}
          </Section>
        </div>
        <div className="adm-m360-col">
          <MerchantFlags tenantId={tenantId} />
        </div>
      </div>
      <MerchantBilling tenantId={tenantId} tenantName={s(v, 'name') ?? ''} request={request} />
    </div>
  )
}

// ── the page ──────────────────────────────────────────────────────────────────────────────────────────────────────

const TITLES: Record<string, string> = {
  order: 'Order', piece: 'Piece', shipment: 'AWB', unlinked_delivery: 'AWB', merchant: 'Merchant',
  return_request: 'Order', exchange: 'Order', user: 'Merchant',
}

/** The shell's page title for a /record/… path (A3 follow-up — it said "Search" on every record page). */
export function recordTitle(path: string): string {
  const ref = parseRecordPath(path)
  return ref ? (TITLES[ref.type] ?? 'Record') : 'Record'
}

export function RecordView({ path, navigate }: { path: string; navigate: Nav }) {
  const ref = parseRecordPath(path)
  const [state, setState] = useState<State>({ kind: 'loading' })

  useEffect(() => {
    if (!ref) { setState({ kind: 'not-found' }); return }
    let live = true
    setState({ kind: 'loading' })
    adminApi.record(ref.type, ref.tenantId, ref.id)
      .then((data) => live && setState({ kind: 'done', data }))
      .catch((e) => {
        if (!live) return
        if (e instanceof AdminApiError && e.status === 404) setState({ kind: 'not-found' })
        else if (e instanceof AdminApiError && e.status === 503) setState({ kind: 'unavailable', message: e.message })
        else setState({ kind: 'error', message: e instanceof Error ? e.message : 'Something went wrong.' })
      })
    return () => { live = false }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [path])

  const q = lastSearch()
  const data = state.kind === 'done' ? state.data : null
  const tenantId = data?.tenantId ?? ref?.tenantId ?? ''
  return (
    <div className="adm-record-page">
      <nav className="adm-crumbs" aria-label="Breadcrumb">
        <a href="/search" className="adm-a" onClick={(e) => { e.preventDefault(); navigate('/search') }}>
          {q ? 'Search results' : 'Search'}
        </a>
        {data?.tenantName && data.type !== 'merchant' && (
          <> <span aria-hidden="true">›</span> <Link to={recordPath('merchant', tenantId, tenantId)} navigate={navigate}>{data.tenantName}</Link></>
        )}
        {data && <> <span aria-hidden="true">›</span> <span>{TITLES[data.type] ?? data.type}</span></>}
      </nav>
      {state.kind === 'loading' && <p className="adm-muted" role="status">Loading…</p>}
      {state.kind === 'not-found' && (
        <div className="adm-empty" role="alert">
          <h2>Record not found</h2>
          <p className="adm-muted">It doesn’t exist, or it isn’t this merchant’s.</p>
        </div>
      )}
      {state.kind === 'unavailable' && (
        <div className="adm-empty" role="alert">
          <h2>Details are unavailable</h2>
          <p className="adm-muted">{state.message}</p>
        </div>
      )}
      {state.kind === 'error' && (
        <div className="adm-empty" role="alert">
          <h2>Couldn’t load this record</h2>
          <p className="adm-muted">{state.message}</p>
        </div>
      )}
      {data && <p className="adm-muted">Read-only · opening a record is logged</p>}
      {data && data.type === 'order' && <OrderView v={data.view} tenantId={tenantId} navigate={navigate} />}
      {data && data.type === 'piece' && <PieceView v={data.view} tenantId={tenantId} navigate={navigate} />}
      {data && (data.type === 'shipment' || data.type === 'unlinked_delivery') && <AwbView v={data.view} tenantId={tenantId} navigate={navigate} />}
      {data && data.type === 'merchant' && <MerchantView v={data.view} tenantId={tenantId} navigate={navigate} />}
    </div>
  )
}
