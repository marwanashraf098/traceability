import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { act, screen, waitFor, within } from '@testing-library/react'
import { renderWithProviders } from './renderWithProviders'
import FreeGateHost, { resetFreeGateCache } from '../components/freegate/FreeGateHost'
import FreeGateBar from '../components/freegate/FreeGateBar'
import FreeKeepPanel from '../pages/settings/FreeKeepPanel'
import { billingBarFor } from '../components/BillingTrialBar'
import Layout from '../components/Layout'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { setAccessToken, clearAccessToken } from '../auth'
import { FREE_GATE_EVENT, request, type FreeGateOwnerView, type KeepPiecesView, type Me } from '../api'

// Free plan gate (2026-12-10) — the screens; the server is the guard (FreeGateHttpAppUserTest).
//   h1 not gated → the page; gated owner → the full-screen setup (top bar, step 1 users, nudge, skip panel)
//   y1 Layout's own /me (setup / waiting) fires the event; the host makes no call of its own before it
//   h2 a 423 FREE_PLAN_SETUP_REQUIRED from any call re-reads /me and switches to the gate
//   w1 manager / worker: "Waiting for your store owner", remind once (then the hour note), 429 → message,
//      Check again lets them in once the gate is gone
//   l1 location step: a busy location blocks Continue and links to the transfer / bazar
//   v1 picker, whole variants: tick sends PUT; too big → disabled + "Scan part of it" switches to scanning
//   s1 picker, scanning: ok → toast + Undo (DELETE); every refusal shows its message (status + order for kept)
//   c1 confirm: the tick box is required; Confirm posts {acknowledged: true} and re-reads /me
//   b1 bar: priority after a failed payment; N + date; See which lists held, Shopify today → after
//   a1 Settings on Free: the picker + "Apply my choice now" posts /free-gate/reapply

function fakeJwt(role: 'owner' | 'manager' | 'worker'): string {
  return `h.${btoa(JSON.stringify({ role, exp: Math.floor(Date.now() / 1000) + 3600 }))}.s`
}

function fake(body: unknown, status: number): Record<string, unknown> {
  return {
    ok: status < 400, status, statusText: String(status),
    headers: { get: (k: string) => (k === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(body),
    clone: () => fake(body, status),
  }
}

function res(body: unknown, status = 200) {
  return Promise.resolve(fake(body, status))
}

type Call = { method: string; path: string; body: unknown }
type Handler = (method: string, path: string, body: unknown) => unknown

let calls: Call[] = []
let handler: Handler = () => ({})

function router(h: Handler) {
  handler = h
  calls = []
  vi.stubGlobal('fetch', (url: string, opts?: RequestInit) => {
    const path = url.replace(/^\/api\/v1/, '')
    const method = (opts?.method ?? 'GET').toUpperCase()
    const body = opts?.body ? JSON.parse(String(opts.body)) : undefined
    calls.push({ method, path, body })
    const out = handler(method, path, body)
    if (out && typeof out === 'object' && '__status' in (out as Record<string, unknown>)) {
      const o = out as { __status: number; body: unknown }
      return res(o.body, o.__status)
    }
    return res(out ?? {})
  })
}

const SETUP = { state: 'setup', step: 1, hideAt: '2026-12-17T01:00:00Z', defaultAt: '2026-12-17T01:00:00Z',
  recommendedPlan: { code: 'pro', amountMinor: 199900, interval: 'month' }, counts: { users: 3, locations: 2, pieces: 180 } }

function plans() {
  return [
    { code: 'plus', interval: 'month', amountMinor: 99900, limits: { pieces: 1000, users: 2, locations: 2 },
      removes: { users: 1, locations: 0, pieces: 0 }, fits: false },
    { code: 'pro', interval: 'month', amountMinor: 199900, limits: { pieces: 5000, users: 5, locations: 5 },
      removes: { users: 0, locations: 0, pieces: 0 }, fits: true },
    { code: 'max', interval: 'month', amountMinor: 399900, limits: { pieces: null, users: null, locations: null },
      removes: { users: 0, locations: 0, pieces: 0 }, fits: true },
  ]
}

function ownerView(over: Partial<FreeGateOwnerView> = {}): FreeGateOwnerView {
  return {
    state: 'setup', step: 1, hideAt: '2026-12-17T01:00:00Z', defaultAt: '2026-12-17T01:00:00Z',
    counts: { users: 3, locations: 2, pieces: 180 }, freeLimits: { users: 1, locations: 1, pieces: 150 },
    plans: plans(), recommendedPlan: 'pro',
    users: [
      { id: 'u1', name: 'Mona Owner', role: 'owner', keeps: true },
      { id: 'u2', name: 'Sam Manager', role: 'manager', keeps: false },
      { id: 'u3', name: 'Walid Worker', role: 'worker', keeps: false },
    ],
    locations: [
      { id: 'l1', name: 'Main Warehouse', pieces: 170, main: true, kept: true, busy: false },
      { id: 'l2', name: 'Showroom', pieces: 10, main: false, kept: false, busy: false },
    ],
    locationsBlocked: false,
    confirm: { keptLocation: 'Main Warehouse', sellableKept: 140, alwaysKept: 10, total: 150, limit: 150,
               signedOut: 2, archived: 1, held: 30, fits: true },
    ...over,
  }
}

function pickerView(over: Partial<KeepPiecesView> = {}): KeepPiecesView {
  return {
    target: { planCode: 'free', pieceLimit: 150, at: '2026-12-17T01:00:00Z', onFree: true },
    location: { id: 'l1', name: 'Main Warehouse' }, method: 'variants', limit: 150, alwaysKept: 10,
    alwaysKeptBreakdown: { reserved: 4, packed: 3, damaged: 2, lost: 1, other: 0 },
    room: 140, sellable: 170, kept: 120, aside: 50, asideElsewhere: 10, roomLeft: 20, stillToPutAside: 0, fits: true,
    keepScans: 0, asideScans: 0,
    variants: [
      { variantId: 'va', productTitle: 'Hoodie', variantTitle: 'L', sku: 'H', inStock: 120, kept: 120, aside: 0,
        keepScanned: 0, asideScanned: 0, ticked: true, tooBig: false },
      { variantId: 'vb', productTitle: 'Cap', variantTitle: 'Default Title', sku: 'C', inStock: 50, kept: 0, aside: 50,
        keepScanned: 0, asideScanned: 0, ticked: false, tooBig: true },
    ],
    ...over,
  }
}

function Page() { return <p data-testid="the-page">page</p> }

/** Renders the host, then fires FREE_GATE_EVENT the way Layout does after its own /me (the host makes no call of its own). */
function renderHost(path = '/orders', fire = true) {
  const r = renderWithProviders(<FreeGateHost><Page /></FreeGateHost>, { initialEntries: [path] })
  if (fire) act(() => { window.dispatchEvent(new Event(FREE_GATE_EVENT)) })
  return r
}

beforeEach(() => {
  resetFreeGateCache()
  vi.clearAllMocks()
})
afterEach(() => {
  vi.unstubAllGlobals()
  clearAccessToken()
})

describe('host', () => {
  test('h1 not gated → the page; gated owner → full-screen setup', async () => {
    setAccessToken(fakeJwt('owner'))
    router((m, p) => (p === '/me' ? { name: 'Mona', role: 'owner' } : {}))
    const quiet = renderHost('/orders', false)
    expect(screen.getByTestId('the-page')).toBeInTheDocument()
    expect(calls).toHaveLength(0)            // no request of its own until the event
    quiet.unmount()
    const { unmount } = renderHost()
    expect(await screen.findByTestId('the-page')).toBeInTheDocument()
    unmount()

    resetFreeGateCache()
    router((m, p) => {
      if (p === '/me') return { name: 'Mona', role: 'owner', freeGate: SETUP }
      if (p === '/free-gate') return ownerView()
      return {}
    })
    renderHost()
    expect(await screen.findByTestId('free-gate-owner')).toBeInTheDocument()
    expect(screen.queryByTestId('the-page')).toBeNull()
    expect(await screen.findByTestId('free-gate-topbar')).toHaveTextContent('Keep everything from EGP 999 / month')
    const step = screen.getByTestId('free-gate-step-users')
    expect(within(step).getByText('Mona Owner')).toBeInTheDocument()
    expect(within(step).getAllByText('Signed out')).toHaveLength(2)
    expect(screen.getByTestId('free-gate-users-nudge')).toHaveTextContent('Plus has 2 users, Pro has 5.')
    const skip = screen.getByTestId('free-gate-skip')
    expect(skip).toHaveTextContent('Skip all of this')
    expect(skip).toHaveTextContent('Pro fits your store')
    expect(within(skip).getByTestId('free-gate-skip-pay')).toHaveTextContent('Pay now — EGP 1,999 / month')
  })

  test('h2 a 423 from any call re-reads /me and shows the gate', async () => {
    setAccessToken(fakeJwt('owner'))
    let gated = false
    router((m, p) => {
      if (p === '/me') return gated ? { name: 'Mona', role: 'owner', freeGate: SETUP } : { name: 'Mona', role: 'owner' }
      if (p === '/free-gate') return ownerView()
      if (p === '/orders') return { __status: 423, body: { code: 'FREE_PLAN_SETUP_REQUIRED', message: 'x' } }
      return {}
    })
    renderHost('/orders', false)
    expect(await screen.findByTestId('the-page')).toBeInTheDocument()
    gated = true
    await act(async () => { await request('/orders').catch(() => null) })
    expect(await screen.findByTestId('free-gate-owner')).toBeInTheDocument()
    // Another 423 (not ours) does nothing.
    const seen = calls.filter(c => c.path === '/me').length
    window.dispatchEvent(new Event('unrelated'))
    expect(calls.filter(c => c.path === '/me').length).toBe(seen)
    expect(FREE_GATE_EVENT).toBe('traced:free-gate')
  })

  test('h3 Kashier return page renders while gated', async () => {
    setAccessToken(fakeJwt('owner'))
    router((m, p) => (p === '/me' ? { name: 'Mona', role: 'owner', freeGate: SETUP } : {}))
    renderHost('/billing/return')
    expect(await screen.findByTestId('the-page')).toBeInTheDocument()
  })
})

describe('layout', () => {
  test('y1 Layout fires the gate event when its /me carries a setup / waiting gate, not for scheduled', async () => {
    const seen = vi.fn()
    window.addEventListener(FREE_GATE_EVENT, seen)
    try {
      setAccessToken(fakeJwt('owner'))
      stubFetchWithShellDefaults(() => res({}), { me: { name: 'Mona', role: 'owner', freeGate: SETUP } })
      const a = renderWithProviders(<Layout><p>page</p></Layout>, { initialEntries: ['/orders'] })
      await waitFor(() => expect(seen).toHaveBeenCalledTimes(1))
      a.unmount()
      seen.mockClear()
      stubFetchWithShellDefaults(() => res({}), { me: { name: 'Mona', role: 'owner',
        freeGate: { state: 'scheduled', hideAt: SETUP.hideAt, heldPieces: 3, canPay: true } } })
      renderWithProviders(<Layout><p>page</p></Layout>, { initialEntries: ['/orders'] })
      expect(await screen.findByTestId('free-gate-bar')).toBeInTheDocument()
      expect(seen).not.toHaveBeenCalled()
    } finally {
      window.removeEventListener(FREE_GATE_EVENT, seen)
    }
  })
})

describe('waiting', () => {
  test('w1 remind once, the hour note, 429 message, Check again lets them in', async () => {
    setAccessToken(fakeJwt('manager'))
    let gated = true
    let remindStatus = 200
    router((m, p) => {
      if (p === '/me') return gated ? { name: 'Sam', role: 'manager', freeGate: { state: 'waiting', hideAt: SETUP.hideAt,
        defaultAt: SETUP.defaultAt, ownerName: 'Mona Owner' } } : { name: 'Sam', role: 'manager' }
      if (p === '/free-gate/remind') {
        return remindStatus === 200 ? { remindedAt: new Date().toISOString() }
          : { __status: 429, body: { code: 'REMIND_RATE_LIMITED', message_en: 'Already reminded.' } }
      }
      return {}
    })
    renderHost()
    const w = await screen.findByTestId('free-gate-waiting')
    expect(w).toHaveTextContent('Waiting for your store owner')
    expect(w).toHaveTextContent('Mona Owner needs to choose a plan')
    await userEvent.click(screen.getByRole('button', { name: 'Remind the owner to pay' }))
    expect(await screen.findByTestId('free-gate-reminded')).toHaveTextContent('Reminder sent')
    expect(screen.getByRole('button', { name: 'Remind the owner to pay' })).toBeDisabled()
    expect(calls.filter(c => c.path === '/free-gate/remind' && c.method === 'POST')).toHaveLength(1)
    gated = false
    await userEvent.click(screen.getByRole('button', { name: 'Check again' }))
    expect(await screen.findByTestId('the-page')).toBeInTheDocument()
  })

  test('w2 a 429 shows the hourly-limit message', async () => {
    setAccessToken(fakeJwt('worker'))
    router((m, p) => {
      if (p === '/me') return { name: 'W', role: 'worker', freeGate: { state: 'waiting', hideAt: SETUP.hideAt,
        defaultAt: SETUP.defaultAt, ownerName: null } }
      if (p === '/free-gate/remind') return { __status: 429, body: { code: 'REMIND_RATE_LIMITED', message_en: 'x' } }
      return {}
    })
    renderHost()
    expect(await screen.findByTestId('free-gate-waiting')).toHaveTextContent('The store owner needs to choose')
    await userEvent.click(screen.getByRole('button', { name: 'Remind the owner to pay' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('A reminder was sent less than an hour ago.')
  })
})

function gatedOwner(view: FreeGateOwnerView, picker = pickerView(), extra: Handler = () => undefined) {
  setAccessToken(fakeJwt('owner'))
  let current = picker
  router((m, p, b) => {
    const x = extra(m, p, b)
    if (x !== undefined) return x
    if (p === '/me') return { name: 'Mona', role: 'owner', freeGate: { ...SETUP, step: view.step } }
    if (p === '/free-gate') return view
    if (p === '/free-gate/step') return { step: (b as { step: number }).step }
    if (p === '/billing/keep/pieces') return current
    if (p === '/billing/keep/pieces/method') { current = { ...current, method: (b as { method: KeepPiecesView['method'] }).method }; return current }
    if (p.startsWith('/billing/keep/pieces/variants/')) return current
    return {}
  })
}

describe('owner steps', () => {
  test('l1 a busy location blocks Continue and links to what to resolve', async () => {
    gatedOwner(ownerView({ step: 2, locationsBlocked: true, locations: [
      { id: 'l1', name: 'Main Warehouse', pieces: 170, main: true, kept: true, busy: false },
      { id: 'l2', name: 'Showroom', pieces: 10, main: false, kept: false, busy: true,
        transfers: [{ id: 't1', source: 'Main Warehouse', destination: 'Showroom', pieces: 6 },
                    { id: 't2', source: 'Main Warehouse', destination: 'Showroom', pieces: 4, bazarId: 'b1', bazarName: 'Winter' }] },
    ] }))
    renderHost()
    const step = await screen.findByTestId('free-gate-step-location')
    expect(within(step).getByTestId('free-gate-location-l2')).toHaveTextContent("Can't be archived yet")
    expect(within(step).getByTestId('free-gate-resolve-t1')).toHaveAttribute('href', '/transfers/t1')
    expect(within(step).getByTestId('free-gate-resolve-t2')).toHaveAttribute('href', '/bazar/b1')
    expect(screen.getByTestId('free-gate-locations-blocked')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Continue' })).toBeDisabled()
  })

  test('v1 whole variants: tick → PUT; too big → disabled + Scan part of it → scanning', async () => {
    gatedOwner(ownerView({ step: 3 }))
    renderHost()
    const picker = await screen.findByTestId('keep-pieces-picker')
    expect(screen.getByTestId('keep-counter-text')).toHaveTextContent('Kept 120 / 140')
    expect(screen.getByTestId('keep-elsewhere')).toHaveTextContent('10 pieces at other locations')
    expect(screen.getByTestId('keep-always-breakdown')).toHaveTextContent('4 reserved · 3 packed · 2 damaged · 1 lost')
    const cap = within(picker).getByTestId('keep-variant-vb')
    expect(within(cap).getByRole('checkbox')).toBeDisabled()
    expect(cap).toHaveTextContent('Too big for the room left.')
    await userEvent.click(within(picker).getByTestId('keep-variant-va').querySelector('input')!)
    await waitFor(() => expect(calls.some(c => c.method === 'PUT' && c.path === '/billing/keep/pieces/variants/va'
      && (c.body as { keep: boolean }).keep === false)).toBe(true))
    await userEvent.click(within(cap).getByTestId('keep-scan-part-vb'))
    await waitFor(() => expect(calls.some(c => c.path === '/billing/keep/pieces/method'
      && (c.body as { method: string }).method === 'keep')).toBe(true))
    expect(await screen.findByTestId('keep-scan')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Continue' })).toBeEnabled()
  })

  test('v2 no room left: an unticked variant says so', async () => {
    gatedOwner(ownerView({ step: 3 }), pickerView({ kept: 140, roomLeft: 0, variants: [
      { variantId: 'vb', productTitle: 'Cap', variantTitle: null, sku: 'C', inStock: 5, kept: 0, aside: 5,
        keepScanned: 0, asideScanned: 0, ticked: false, tooBig: true },
    ] }))
    renderHost()
    expect(await screen.findByTestId('keep-variant-vb')).toHaveTextContent('No room left — untick another')
  })

  test('s1 scanning: ok → toast + Undo; every refusal has its message', async () => {
    const answers: Record<string, unknown> = {
      OK1: { result: 'ok', mode: 'keep', pieceId: 'p1', pieceCode: 'OK1', productTitle: 'Hoodie', variantTitle: 'L',
             summary: { room: 140, kept: 1, aside: 169, keepScans: 1, asideScans: 0, stillToPutAside: 0, roomLeft: 139, fits: true } },
      KEPT: { result: 'rejected', code: 'ALWAYS_KEPT', status: 'reserved', orderNumber: '#1047' },
      GONE: { result: 'rejected', code: 'UNKNOWN_PIECE' },
      SOLD: { result: 'rejected', code: 'NOT_IN_STOCK' },
      AWAY: { result: 'rejected', code: 'NOT_IN_KEPT_LOCATION' },
      DUP: { result: 'rejected', code: 'ALREADY_SCANNED' },
      FULL: { result: 'rejected', code: 'NO_ROOM' },
    }
    gatedOwner(ownerView({ step: 3 }), pickerView({ method: 'keep' }), (m, p, b) => {
      if (p === '/billing/keep/pieces/scan') return answers[(b as { code: string }).code]
      if (m === 'DELETE' && p === '/billing/keep/pieces/scans/p1') return answers.OK1 && (answers.OK1 as { summary: unknown }).summary
      return undefined
    })
    renderHost()
    const input = await screen.findByPlaceholderText('Scan a piece label')
    await userEvent.type(input, 'OK1{Enter}')
    expect(await screen.findByTestId('keep-scan-last')).toHaveTextContent('Kept · Hoodie / L')
    await userEvent.click(screen.getByTestId('keep-scan-undo'))
    await waitFor(() => expect(calls.some(c => c.method === 'DELETE' && c.path === '/billing/keep/pieces/scans/p1')).toBe(true))
    const expectMsg = async (code: string, text: string) => {
      await userEvent.type(screen.getByPlaceholderText('Scan a piece label'), `${code}{Enter}`)
      await waitFor(() => expect(screen.getByTestId('keep-scan-last')).toHaveTextContent(text))
    }
    await expectMsg('KEPT', 'Already kept — this piece is reserved for order #1047.')
    await expectMsg('GONE', "This label isn't a piece of your store.")
    await expectMsg('SOLD', "This piece isn't in stock.")
    await expectMsg('AWAY', "This piece isn't at Main Warehouse.")
    await expectMsg('DUP', 'Already scanned.')
    await expectMsg('FULL', 'No room left')
  })

  test('s2 aside method: Done only when it fits', async () => {
    gatedOwner(ownerView({ step: 3 }), pickerView({ method: 'aside', fits: false, aside: 20, stillToPutAside: 5 }))
    renderHost()
    expect(await screen.findByTestId('keep-counter-text')).toHaveTextContent('Put aside 20 / 25')
    expect(screen.getByRole('button', { name: 'Done' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Continue' })).toBeDisabled()
  })

  test('c1 confirm needs the tick box; posts acknowledged and re-reads /me', async () => {
    let confirmed = false
    gatedOwner(ownerView({ step: 4 }), pickerView(), (m, p) => {
      if (p === '/free-gate/confirm') { confirmed = true; return { held: 30, hideAt: SETUP.hideAt, shopifyNow: false } }
      if (p === '/me' && confirmed) return { name: 'Mona', role: 'owner', freeGate: { state: 'scheduled', hideAt: SETUP.hideAt, heldPieces: 30, canPay: true } }
      return undefined
    })
    renderHost()
    const step = await screen.findByTestId('free-gate-step-confirm')
    expect(within(step).getByTestId('free-gate-aside')).toHaveTextContent('2 users signed out')
    expect(within(step).getByTestId('free-gate-aside')).toHaveTextContent('30 pieces held')
    expect(within(step).getByTestId('free-gate-plan-pro')).toHaveTextContent('Recommended')
    expect(within(step).getByTestId('free-gate-plan-plus')).toHaveTextContent('Would still remove: 1 users')
    expect(within(step).getByTestId('free-gate-ack')).toHaveTextContent(
      'I understand 30 pieces will be held and my Shopify stock goes down by 30 on 17 December 2026, and 2 users will be signed out.')
    const btn = screen.getByRole('button', { name: 'Confirm and continue' })
    expect(btn).toBeDisabled()
    await userEvent.click(within(step).getByTestId('free-gate-ack').querySelector('input')!)
    expect(btn).toBeEnabled()
    await userEvent.click(btn)
    await waitFor(() => expect(calls.find(c => c.path === '/free-gate/confirm')?.body).toEqual({ acknowledged: true }))
    expect(await screen.findByTestId('the-page')).toBeInTheDocument()
  })
})

describe('bar', () => {
  test('b1 priority, N + date, See which', async () => {
    const scheduled = { state: 'scheduled' as const, hideAt: '2026-12-17T01:00:00Z', heldPieces: 30, canPay: true }
    const me = (over: Partial<Me>): Me => ({ name: 'M', email: null, role: 'owner', freeGate: scheduled, ...over })
    expect(billingBarFor(me({}))).toBe('freeGate')
    expect(billingBarFor(me({ role: 'manager' }))).toBe('freeGate')
    expect(billingBarFor(me({ role: 'worker' }))).toBeNull()
    expect(billingBarFor(me({ billingNotice: { kind: 'renewal_failed' } as unknown as Me['billingNotice'] }))).toBe('pastDue')

    setAccessToken(fakeJwt('owner'))
    router((m, p) => p === '/free-gate/held' ? { hideAt: scheduled.hideAt, heldPieces: 34, shopifyDown: 30, variants: [
      { variantId: 'va', productTitle: 'Hoodie', variantTitle: 'L', sku: 'H', held: 34, shopifyDown: 30, shopifyToday: 120, shopifyAfter: 90 },
    ] } : {})
    renderWithProviders(<FreeGateBar me={me({})} />)
    expect(screen.getByTestId('free-gate-bar-text')).toHaveTextContent(
      'On 17 December 2026, your Shopify stock goes down by 30 pieces. Pay now to keep it.')
    expect(screen.getByTestId('free-gate-bar-pay')).toHaveAttribute('href', '/settings?tab=billing#plans')
    await userEvent.click(screen.getByTestId('free-gate-bar-which'))
    expect(await screen.findByTestId('free-gate-held-va')).toHaveTextContent('Hoodie / L34120 → 90')
    // the bar's N (30) is what Shopify loses; the held count (34) stays in the breakdown
    expect(screen.getByTestId('free-gate-held-intro')).toHaveTextContent(
      "34 pieces are held in Traced. On 17 December 2026, Shopify's available stock goes down by 30 of them")
  })

  test('b2 manager: no Pay now', () => {
    renderWithProviders(<FreeGateBar me={{ name: 'M', email: null, role: 'manager',
      freeGate: { state: 'scheduled', hideAt: '2026-12-17T01:00:00Z', heldPieces: 3, canPay: false } }} />)
    expect(screen.getByTestId('free-gate-bar')).toBeInTheDocument()
    expect(screen.queryByTestId('free-gate-bar-pay')).toBeNull()
  })
})

describe('settings', () => {
  test('a1 on Free with pieces aside: picker + Apply my choice now', async () => {
    setAccessToken(fakeJwt('owner'))
    router((m, p) => {
      if (p === '/billing/keep/pieces') return pickerView()
      if (p === '/free-gate/reapply') return { held: 3, released: 2, heldPieces: 50 }
      return {}
    })
    renderWithProviders(<FreeKeepPanel />)
    expect(await screen.findByTestId('free-keep')).toBeInTheDocument()
    expect(await screen.findByTestId('keep-pieces-picker')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Apply my choice now' }))
    expect(await screen.findByTestId('free-keep-applied')).toHaveTextContent('Applied: 3 pieces held, 2 released.')
  })

  test('a2 not on Free → nothing', async () => {
    setAccessToken(fakeJwt('owner'))
    router(() => ({ __status: 409, body: { code: 'NOTHING_TO_CHOOSE' } }))
    const { container } = renderWithProviders(<FreeKeepPanel />)
    await waitFor(() => expect(calls.length).toBeGreaterThan(0))
    expect(container.querySelector('[data-testid="free-keep"]')).toBeNull()
  })
})
