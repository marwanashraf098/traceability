import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import AdminApp from '../../admin/AdminApp'

// Admin restyle (123ru7v4th5) — the sticky top bar: wordmark, tabs, quick search. The quick search opens Search and
// runs the query there; the query never goes into the page URL, and Search keeps its own box (no second one there).

function stub() {
  const calls: string[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const method = init?.method ?? 'GET'
    const path = url.replace(/^\/admin-api/, '').split('?')[0]
    calls.push(`${method} ${url}`)
    if (method === 'GET' && path === '/auth/session') {
      return new Response(JSON.stringify({ email: 'a@founders.test', stage: 'full', steppedUp: false }), { status: 200 })
    }
    if (method === 'GET' && path === '/search') {
      return new Response(JSON.stringify({ query: '445040939', detected: [], total: 0, truncated: false, cap: 50, groups: [] }), { status: 200 })
    }
    return new Response('', { status: 404 })
  }))
  return calls
}

beforeEach(() => window.history.replaceState(null, '', '/audit'))
afterEach(() => vi.unstubAllGlobals())

describe('admin top bar', () => {
  test('t1: wordmark, tabs with the current one marked, email and Log out', async () => {
    stub()
    render(<AdminApp />)
    const nav = await screen.findByRole('navigation', { name: 'Admin' })
    expect(screen.getByText('traced')).toBeInTheDocument()
    expect(screen.getByText('admin')).toBeInTheDocument()
    expect(nav.querySelector('[aria-current="page"]')?.textContent).toBe('Audit log')
    expect(screen.getByText('a@founders.test')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Log out' })).toBeInTheDocument()
  })

  test('t2: quick search opens Search and runs the query once, never in the URL', async () => {
    const calls = stub()
    render(<AdminApp />)
    const quick = await screen.findByRole('searchbox', { name: 'Search everything' })
    await userEvent.type(quick, '445040939{Enter}')
    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent('Search')
    expect(screen.getByRole('textbox', { name: 'Search' })).toHaveValue('445040939')
    await screen.findByText(/No match/i)
    expect(calls.filter((c) => c.startsWith('GET /admin-api/search')).length).toBe(1)
    expect(window.location.pathname).toBe('/search')
    expect(window.location.href).not.toContain('445040939')
    // Search has its own box, so the top bar's is gone there.
    expect(screen.queryByRole('searchbox', { name: 'Search everything' })).toBeNull()
  })
})
