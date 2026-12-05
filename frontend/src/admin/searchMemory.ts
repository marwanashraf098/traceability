// Super admin A2b — the last search, kept IN MEMORY only (never the URL, never storage: it may be a phone or an
// email), so "Search results" in a record's breadcrumb brings the same results back. Gone on reload or sign-out.
import type { SearchResult } from './api'

let memory: { q: string; result: SearchResult | null } | null = null

export function rememberSearch(q: string, result: SearchResult | null): void {
  memory = { q, result }
}

export function lastSearch(): { q: string; result: SearchResult | null } | null {
  return memory
}

export function forgetSearch(): void {
  memory = null
}
