// Admin restyle (ClickUp 123ru7v4th5) — the shared pieces of the "signups board" look. Every admin page builds its
// chrome from these; the colours and sizes live in ./tokens.css. No inline styles (strict CSP): widths and tones are
// classes. Imports only react (src/test/admin/isolation.test.ts).
import { useState, type FormEvent, type ReactNode } from 'react'

export type Tone = 'good' | 'warn' | 'bad' | 'info' | 'grey'

// ── Top bar ─────────────────────────────────────────────────────────────────────────────────────────────────────
export function Wordmark() {
  return (
    <span className="adm-wordmark">
      <span className="adm-wordmark-text">traced<span className="adm-wordmark-dot" aria-hidden="true" /></span>
      <span className="adm-wordmark-pill">admin</span>
    </span>
  )
}

/** The sticky bar: wordmark, quick search (when `onSearch` is given), who is signed in, then the section tabs. */
export function TopBar({ email, onLogout, onSearch, tabs, below }: {
  email: string
  onLogout: () => void
  onSearch?: (q: string) => void
  tabs: ReactNode
  below?: ReactNode
}) {
  return (
    <header className="adm-topbar">
      <div className="adm-topbar-inner">
        <div className="adm-topbar-row">
          <Wordmark />
          <div className="adm-topbar-right">
            {onSearch && <QuickSearch onSearch={onSearch} />}
            <span className="adm-topbar-who">{email}</span>
            <button className="adm-btn adm-btn-ghost" onClick={onLogout}>Log out</button>
          </div>
        </div>
        {tabs}
        {below && <div className="adm-topbar-below">{below}</div>}
      </div>
    </header>
  )
}

function QuickSearch({ onSearch }: { onSearch: (q: string) => void }) {
  const [q, setQ] = useState('')
  function submit(e: FormEvent) {
    e.preventDefault()
    if (!q.trim()) return
    onSearch(q)
    setQ('')
  }
  return (
    <form className="adm-quick" onSubmit={submit} role="search" aria-label="Quick search">
      <svg className="adm-quick-icon" viewBox="0 0 20 20" width="16" height="16" aria-hidden="true">
        <circle cx="8.5" cy="8.5" r="5.5" fill="none" stroke="currentColor" strokeWidth="2" />
        <path d="M13 13l4 4" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />
      </svg>
      <input type="search" className="adm-quick-input" aria-label="Search everything" value={q} maxLength={200}
             autoComplete="off" spellCheck={false} onChange={(e) => setQ(e.target.value)}
             placeholder="AWB, order, piece, phone, email, merchant" />
    </form>
  )
}

// ── Tabs ────────────────────────────────────────────────────────────────────────────────────────────────────────
export interface TabItem {
  key: string
  href: string
  label: string
  current: boolean
  /** Not built yet: shown muted with a "Soon" tag. */
  soon?: boolean
  count?: number
}

/** The section tabs under the top bar: links with a blue underline on the current one. */
export function Tabs({ label, items, onSelect }: { label: string; items: TabItem[]; onSelect: (href: string) => void }) {
  return (
    <nav className="adm-tabbar" aria-label={label}>
      <ul>
        {items.map((t) => (
          <li key={t.key}>
            <a href={t.href} aria-current={t.current ? 'page' : undefined}
               className={`adm-tablink${t.current ? ' adm-tablink-on' : ''}${t.soon ? ' adm-tablink-soon' : ''}`}
               onClick={(e) => { e.preventDefault(); onSelect(t.href) }}>
              {t.label}
              {t.count != null && t.count > 0 && <span className="adm-tabcount">{t.count}</span>}
              {t.soon && <span className="adm-soon">Soon</span>}
            </a>
          </li>
        ))}
      </ul>
    </nav>
  )
}

// ── Headline ────────────────────────────────────────────────────────────────────────────────────────────────────
/** A page's one-sentence headline (wrap the numbers in <Num>) and its muted sub-line. */
export function Headline({ children, sub }: { children: ReactNode; sub?: ReactNode }) {
  return (
    <div className="adm-headline">
      <p className="adm-headline-text">{children}</p>
      {sub && <p className="adm-headline-sub">{sub}</p>}
    </div>
  )
}

export function Num({ children }: { children: ReactNode }) {
  return <b className="adm-num">{children}</b>
}

// ── Tiles ───────────────────────────────────────────────────────────────────────────────────────────────────────
export type ChangeDir = 'up' | 'down' | 'flat'

/** ▲ / ▼ / – change chip: green, red or grey. `good` flips the colour when "down" is the good direction. */
export function ChangeChip({ dir, children, good }: { dir: ChangeDir; children: ReactNode; good?: 'up' | 'down' }) {
  const arrow = dir === 'up' ? '▲' : dir === 'down' ? '▼' : '–'
  const goodDir = good ?? 'up'
  const tone = dir === 'flat' ? 'flat' : dir === goodDir ? 'up' : 'down'
  return <span className={`adm-chg adm-chg-${tone}`}><span aria-hidden="true">{arrow} </span>{children}</span>
}

/** A number tile: label, big number, optional change chip and "before: X". With `onClick` it is a toggle button. */
export function Tile({ label, value, tone, change, before, sub, onClick, pressed }: {
  label: ReactNode
  value: ReactNode
  tone?: Tone
  change?: ReactNode
  before?: ReactNode
  sub?: ReactNode
  onClick?: () => void
  pressed?: boolean
}) {
  const cls = `adm-tile2${tone ? ` adm-tile2-${tone}` : ''}${pressed ? ' adm-tile2-on' : ''}`
  const body = (
    <>
      <span className="adm-tile2-label">{label}</span>
      <span className="adm-tile2-value">{value}</span>
      {(change || before) && (
        <span className="adm-tile2-foot">{change}{before && <span className="adm-tile2-before">before: {before}</span>}</span>
      )}
      {sub && <span className="adm-tile2-sub">{sub}</span>}
    </>
  )
  if (onClick) {
    return <button type="button" className={cls} aria-pressed={pressed ?? false} onClick={onClick}>{body}</button>
  }
  return <div className={cls}>{body}</div>
}

export function TileRow({ label, children }: { label?: string; children: ReactNode }) {
  return <div className="adm-tilerow" role={label ? 'group' : undefined} aria-label={label}>{children}</div>
}

// ── Pill ────────────────────────────────────────────────────────────────────────────────────────────────────────
export function Pill({ tone = 'grey', children, title, className }: {
  tone?: Tone; children: ReactNode; title?: string; className?: string
}) {
  return <span className={`adm-pill adm-pill-${tone}${className ? ` ${className}` : ''}`} title={title}>{children}</span>
}

// ── Meter ───────────────────────────────────────────────────────────────────────────────────────────────────────
/** A small progress bar (SVG — the admin CSP allows no inline styles). Decorative: the number sits next to it. */
export function Meter({ value, max = 100, tone = 'info', width = 56 }: {
  value: number; max?: number; tone?: Tone; width?: number
}) {
  const share = max > 0 ? Math.max(0, Math.min(1, value / max)) : 0
  return (
    <svg className={`adm-meter adm-meter-${tone}`} width={width} height="6" viewBox={`0 0 ${width} 6`} aria-hidden="true"
         focusable="false">
      <rect className="adm-meter-track" x="0" y="0" width={width} height="6" rx="3" />
      {share > 0 && <rect className="adm-meter-fill" x="0" y="0" width={Math.max(3, share * width)} height="6" rx="3" />}
    </svg>
  )
}

// ── Card ────────────────────────────────────────────────────────────────────────────────────────────────────────
/** A white rounded card. With `title` it is a labelled region with a header row (title + `actions`). */
export function Card({ title, actions, children, className, label }: {
  title?: ReactNode
  actions?: ReactNode
  children: ReactNode
  className?: string
  /** Accessible name when `title` isn't plain text. */
  label?: string
}) {
  const cls = `adm-box${className ? ` ${className}` : ''}`
  const name = label ?? (typeof title === 'string' ? title : undefined)
  return (
    <section className={cls} aria-label={name}>
      {(title || actions) && (
        <div className="adm-box-head">
          {title && <h2>{title}</h2>}
          {actions && <div className="adm-box-actions">{actions}</div>}
        </div>
      )}
      {children}
    </section>
  )
}

// ── Table ───────────────────────────────────────────────────────────────────────────────────────────────────────
/** A table in a rounded white box that scrolls sideways on a phone. Pass the <thead>/<tbody> as children. */
export function DataTable({ label, children, wide }: { label?: string; children: ReactNode; wide?: boolean }) {
  return (
    <div className="adm-tablebox">
      <table className={`adm-dtable${wide ? ' adm-dtable-wide' : ''}`} aria-label={label}>{children}</table>
    </div>
  )
}

// ── Chip filter ─────────────────────────────────────────────────────────────────────────────────────────────────
/** A row of round filter chips (label + count). Pressing the pressed chip again clears the filter. */
export function ChipFilter<T extends string>({ label, options, value, onChange }: {
  label: string
  options: { value: T; label: ReactNode; count?: number; tone?: Tone }[]
  value: T | null
  onChange: (v: T | null) => void
}) {
  return (
    <div className="adm-chips" role="group" aria-label={label}>
      {options.map((o) => (
        <button key={o.value} type="button" aria-pressed={value === o.value} onClick={() => onChange(value === o.value ? null : o.value)}
                className={`adm-chipf${value === o.value ? ' adm-chipf-on' : ''}${o.tone ? ` adm-chipf-${o.tone}` : ''}`}>
          {o.label}{o.count != null && <span className="adm-chipf-count">{o.count}</span>}
        </button>
      ))}
    </div>
  )
}

// ── Range segment ───────────────────────────────────────────────────────────────────────────────────────────────
/** A small segmented choice (e.g. 7 days / 30 days / 90 days): toggle buttons, one pressed. */
export function RangeSegment<T extends string>({ label, options, value, onChange }: {
  label: string
  options: { value: T; label: string }[]
  value: T
  onChange: (v: T) => void
}) {
  return (
    <div className="adm-seg" role="group" aria-label={label}>
      {options.map((o) => (
        <button key={o.value} type="button" className={`adm-seg-btn${o.value === value ? ' adm-seg-on' : ''}`}
                aria-pressed={o.value === value} onClick={() => onChange(o.value)}>{o.label}</button>
      ))}
    </div>
  )
}
