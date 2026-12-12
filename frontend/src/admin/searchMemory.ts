// Super admin A2b — the last search, kept IN MEMORY only (never the URL, never storage: it may be a phone or an
// email), so "Search results" in a record's breadcrumb brings the same results back. Gone on reload or sign-out.
import type { SearchResult } from './api'

let memory: { q: string; result: SearchResult | null } | null = null
// Admin restyle — the top bar's quick search hands its query to the Search page here (memory only, never the URL);
// the Search page takes it once on mount and runs it.
let pending: string | null = null

export function rememberSearch(q: string, result: SearchResult | null): void {
  memory = { q, result }
}

export function lastSearch(): { q: string; result: SearchResult | null } | null {
  return memory
}

export function forgetSearch(): void {
  memory = null
  pending = null
}

export function requestSearch(q: string): void {
  pending = q
}

export function takePendingSearch(): string | null {
  const q = pending
  pending = null
  return q
}
