import { useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Search, X } from 'lucide-react'
import { Input } from '../../components/ui'

// S5 (ClickUp 123ru7v3m7g) — the Fulfill page search: order number ("#3290" / "3290") or waybill (a raw label scan
// "N-07-4412676272", the bare number, Arabic-Indic digits). The server normalizes and matches (FulfillSearch) over each
// section's own rule; this box only debounces and clears. It NEVER auto-focuses and has no refocus handler, so it can't
// fight a scan input (and the top-bar ⌘K search is untouched); a scanner typing into it is just typing.

export const FULFILL_SEARCH_DEBOUNCE_MS = 300

export function FulfillSearchBox({ onSearch }: { onSearch: (q: string) => void }) {
  const { t } = useTranslation()
  const [value, setValue] = useState('')
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null)
  const latest = useRef(onSearch)
  latest.current = onSearch

  useEffect(() => () => { if (timer.current) clearTimeout(timer.current) }, [])

  function change(v: string) {
    setValue(v)
    if (timer.current) clearTimeout(timer.current)
    timer.current = setTimeout(() => latest.current(v.trim()), FULFILL_SEARCH_DEBOUNCE_MS)
  }

  function clear() {
    if (timer.current) clearTimeout(timer.current)
    setValue('')
    latest.current('')
  }

  return (
    <div className="max-w-md" data-testid="fulfill-search">
      <Input
        type="text"
        value={value}
        onChange={e => change(e.target.value)}
        onKeyDown={e => { if (e.key === 'Escape') clear() }}
        iconStart={Search}
        placeholder={t('fulfill.search.placeholder')}
        aria-label={t('fulfill.search.placeholder')}
        data-testid="fulfill-search-input"
        autoComplete="off"
        spellCheck={false}
        endAdornment={value ? (
          <button type="button" onClick={clear} aria-label={t('fulfill.search.clear')} data-testid="fulfill-search-clear"
            className="text-muted hover:text-primary transition-colors p-1">
            <X size={14} strokeWidth={2} />
          </button>
        ) : undefined}
      />
    </div>
  )
}

/** What one section found for the current search: its order ids (batches report none) and how many rows. */
export interface SectionResult { q: string; count: number; orderIds: string[] }

/** The page-level view of the sections' results for `q`: all in → empty / single-match highlight. */
export function searchSummary(q: string, results: Array<SectionResult | undefined>) {
  if (!q) return { loaded: false, empty: false, highlightOrderId: null as string | null }
  const current = results.filter((r): r is SectionResult => !!r && r.q === q)
  const loaded = current.length === results.length
  const ids = new Set(current.flatMap(r => r.orderIds))
  const total = current.reduce((n, r) => n + r.count, 0)
  return { loaded, empty: loaded && total === 0, highlightOrderId: loaded && ids.size === 1 ? [...ids][0] : null }
}
