import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import { renderWithProviders } from './renderWithProviders'
import FreeGateHost, { resetFreeGateCache } from '../components/freegate/FreeGateHost'
import { setAccessToken, clearAccessToken } from '../auth'
import i18next from 'i18next'
import { I18nextProvider, initReactI18next } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import ar from '../locales/ar.json'
import { StationProvider } from '../components/StationProvider'
import { ToastProvider } from '../components/ui'
import { FREE_GATE_EVENT, type FreeGateOwnerView, type KeepPiecesView, type PlanBlocker } from '../api'

// Plan keep, 2026-12-10 — the gate never blocks on a busy location: every other location is archived at confirm and
// Traced resolves the blockers itself (server: PlanKeepAutoResolveHttpAppUserTest).
//   g1 step 2: a busy row says "Archived — <what Traced will do>" (EN, and AR in Arabic); Continue is enabled; no
//      link to Transfers / Bazar
//   g2 confirm: every automatic action is listed; Confirm is enabled once the box is ticked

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
      { id: 'l1', name: 'Main Warehouse', pieces: 170, main: true, kept: true },
      { id: 'l2', name: 'Showroom', pieces: 10, main: false, kept: false },
    ],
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


const PREP: PlanBlocker = { kind: 'preparing_transfer', transferId: 't1', name: 'Main Warehouse', pieces: 2,
  textEn: 'Traced will cancel the transfer being prepared with Main Warehouse (2 pieces go back where they were).',
  textAr: 'سيلغي Traced النقل قيد التجهيز مع Main Warehouse (2 قطعة تعود إلى مكانها).' }
const LIVE: PlanBlocker = { kind: 'bazar_live', transferId: 't2', bazarId: 'b1', name: 'Zamalk', pieces: 4,
  textEn: 'Traced will end the bazar “Zamalk” — unsold pieces stay there, held.',
  textAr: 'سينهي Traced البازار «Zamalk» — القطع غير المباعة تبقى هناك ومحجوزة.' }

function busyView(step: number): FreeGateOwnerView {
  return ownerView({ step, locations: [
    { id: 'l1', name: 'Main Warehouse', pieces: 170, main: true, kept: true },
    { id: 'l2', name: 'Showroom', pieces: 10, main: false, kept: false, blockers: [PREP] },
    { id: 'l3', name: 'Zamalek bazar', pieces: 4, main: false, kept: false, blockers: [LIVE] },
  ], confirm: { keptLocation: 'Main Warehouse', sellableKept: 140, alwaysKept: 10, total: 150, limit: 150,
    signedOut: 2, archived: 2, held: 30, fits: true, actions: [
      { kind: 'preparing_transfer', textEn: 'Cancels 1 transfer being prepared (2 pieces)', textAr: 'يلغي نقلًا واحدًا قيد التجهيز (2 قطعة)' },
      { kind: 'bazar_live', textEn: 'Ends bazar “Zamalk”', textAr: 'ينهي البازار «Zamalk»' },
    ] } })
}

describe('busy locations never block', () => {
  test('g1 step 2: busy rows say what Traced will do; Continue enabled; no Transfers / Bazar links', async () => {
    gatedOwner(busyView(2))
    renderHost()
    const step = await screen.findByTestId('free-gate-step-location')
    expect(within(step).getByTestId('free-gate-blocker-l2-0')).toHaveTextContent(
      'Archived — Traced will cancel the transfer being prepared with Main Warehouse (2 pieces go back where they were).')
    expect(within(step).getByTestId('free-gate-blocker-l3-0')).toHaveTextContent(
      'Archived — Traced will end the bazar “Zamalk” — unsold pieces stay there, held.')
    expect(within(step).queryByRole('link')).toBeNull()
    expect(screen.getByRole('button', { name: 'Continue' })).toBeEnabled()
  })

  test('g1 in Arabic: the Arabic copy', async () => {
    const arI18n = i18next.createInstance()
    await arI18n.use(initReactI18next).init({ lng: 'ar', fallbackLng: 'ar', initImmediate: false,
      resources: { ar: { translation: ar } }, interpolation: { escapeValue: false } })
    gatedOwner(busyView(2))
    render(<StationProvider><MemoryRouter><I18nextProvider i18n={arI18n}><ToastProvider>
      <FreeGateHost><p>page</p></FreeGateHost></ToastProvider></I18nextProvider></MemoryRouter></StationProvider>)
    act(() => { window.dispatchEvent(new Event(FREE_GATE_EVENT)) })
    const row = await screen.findByTestId('free-gate-blocker-l3-0')
    expect(row).toHaveTextContent('سيُؤرشف — سينهي Traced البازار «Zamalk»')
  })

  test('g2 confirm lists every automatic action and is enabled once ticked', async () => {
    gatedOwner(busyView(4), pickerView(), (m, p) =>
      p === '/free-gate/confirm' ? { held: 30, hideAt: SETUP.hideAt, shopifyNow: false } : undefined)
    renderHost()
    const step = await screen.findByTestId('free-gate-step-confirm')
    expect(within(step).getByTestId('free-gate-action-0')).toHaveTextContent('Cancels 1 transfer being prepared (2 pieces)')
    expect(within(step).getByTestId('free-gate-action-1')).toHaveTextContent('Ends bazar “Zamalk”')
    const btn = screen.getByRole('button', { name: 'Confirm and continue' })
    await userEvent.click(within(step).getByTestId('free-gate-ack').querySelector('input')!)
    expect(btn).toBeEnabled()
    await userEvent.click(btn)
    await waitFor(() => expect(calls.find(c => c.path === '/free-gate/confirm')?.body).toEqual({ acknowledged: true }))
  })
})
