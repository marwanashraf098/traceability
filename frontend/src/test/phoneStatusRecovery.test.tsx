import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { act } from '@testing-library/react'
import { renderWithProviders, screen, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { setAccessToken, clearAccessToken, getAccessToken } from '../auth'
import { sessionSwitch } from '../session'
import type { RelayHandlers } from '../phone/relayStream'
import { scanPackWaybill, TransferCommandError, type Me, type PackSessionView, type ScanPairingStatus } from '../api'
import { PhoneScanProvider } from '../phone/PhoneScanProvider'
import PhoneControl from '../phone/PhoneControl'
import PackSessionScreen from '../pages/fulfill/PackSessionScreen'
import { useStation } from '../components/StationProvider'

// 2026-11-30 prod bug — "Use phone" missing on one station tablet. The pairing-status load went through
// transferCommandRequest, which had no 401 → refresh → retry, and PhoneScanProvider swallowed any failed load and left
// `pairing` null (PhoneScanButton renders nothing then) until the next PIN switch or reload. Now:
//   • transferCommandRequest goes through authFetch (refresh once, retry once, /login, B10 guard) — a–b, g;
//   • a failed status load falls back to 'none' (status_unavailable) so "Use phone" always renders, and retries with
//     capped backoff (5 s, 15 s, 30 s, then 60 s) that only ever replaces that fallback — c–f.

let relay: RelayHandlers | null = null
let streamsOpened = 0
vi.mock('../phone/relayStream', () => ({
  openRelayStream: (_deviceId: string, h: RelayHandlers) => {
    relay = h
    streamsOpened++
    return () => { relay = null }
  },
}))

/** A JWT-shaped token for user `sub` (only the payload is read client-side); `tag` makes each one distinct. */
const tok = (sub: string, tag: string) =>
  'h.' + btoa(JSON.stringify({ sub, tenant: 't1', role: 'worker', tag })).replace(/=+$/, '') + '.s'
const OLD = tok('u1', 'old')
const NEW = tok('u1', 'new')

const res = (data: unknown, status = 200) => Promise.resolve(new Response(
  status === 204 ? null : JSON.stringify(data), { status, headers: { 'content-type': 'application/json' } }))

const CONNECTED: ScanPairingStatus = { status: 'connected', pairingId: 'p1', deviceLabel: 'iPhone · Safari',
  pairCodeExpiresAt: '2026-10-04T07:02:00Z', claimedAt: '2026-10-04T07:01:00Z', expiresAt: '2026-10-04T19:00:00Z', reason: null }
const NONE: ScanPairingStatus = { status: 'none', pairingId: null, deviceLabel: null, pairCodeExpiresAt: null,
  claimedAt: null, expiresAt: null, reason: null }
const CREATED = () => ({ pairingId: 'p1', pairUrl: 'https://app.tracedtech.com/scan/AbC_123-xyz',
  pairCodeExpiresAt: new Date(Date.now() + 90_000).toISOString(), expiresAt: new Date(Date.now() + 12 * 3600_000).toISOString() })
const VIEW = { id: 'sess-1', mode: 'waybill_scan', status: 'open', startedAt: '2026-10-04T07:00:00Z', workerName: 'Ahmed',
  counters: { packed: 0, setAside: 0, rejected: 0, left: 0 }, recent: [], openOrder: null } as unknown as PackSessionView

interface Call { method: string; url: string; auth: string | null; at: number }
let calls: Call[]
/** The token the server accepts right now (real semantics: any other bearer → 401, before the controller runs). */
let serverToken: string
/** What /auth/refresh hands out (the refresh cookie's user). */
let refreshToken: string
/** GET /station/pairings/current answers, in order (the last one repeats). */
let statusReplies: Array<{ status: number; body?: unknown } | Promise<{ status: number; body?: unknown }>>
let store: Map<string, string>

const pairingGets = () => calls.filter(c => c.method === 'GET' && c.url.includes('/station/pairings/current'))
const pairingPosts = () => calls.filter(c => c.method === 'POST' && c.url.endsWith('/station/pairings'))
const refreshes = () => calls.filter(c => c.url.endsWith('/auth/refresh'))

function backend(url: string, opts: RequestInit = {}) {
  const method = (opts.method ?? 'GET').toUpperCase()
  const auth = (opts.headers as Record<string, string> | undefined)?.Authorization ?? null
  calls.push({ method, url, auth, at: Date.now() })
  if (url.endsWith('/auth/refresh')) return res({ accessToken: refreshToken })
  if (auth !== `Bearer ${serverToken}`) return res({}, 401)
  if (url.includes('/station/pairings/current') && method === 'GET') {
    const next = statusReplies.length > 1 ? statusReplies.shift()! : statusReplies[0]
    return Promise.resolve(next).then(r => res(r.body ?? {}, r.status))
  }
  if (url.endsWith('/station/pairings') && method === 'POST') return res(CREATED())
  if (url.includes('/station/pairings/current') && method === 'DELETE') return res(null, 204)
  return res({})
}

function packWithPhone() {
  return renderWithProviders(
    <PhoneScanProvider><PackSessionScreen initial={VIEW} onEnded={() => {}} /><PhoneControl /></PhoneScanProvider>)
}
const header = () => within(screen.getByTestId('pack-session'))

beforeEach(() => {
  vi.stubGlobal('AudioContext', undefined)
  store = new Map()
  vi.stubGlobal('localStorage', {
    getItem: (k: string) => store.get(k) ?? null,
    setItem: (k: string, v: string) => { store.set(k, v) },
    removeItem: (k: string) => { store.delete(k) },
  })
  relay = null; streamsOpened = 0
  calls = []
  serverToken = NEW
  refreshToken = NEW
  statusReplies = [{ status: 200, body: NONE }]
  setAccessToken(NEW)
  stubFetchWithShellDefaults(vi.fn(backend))
})
afterEach(() => { vi.useRealTimers(); clearAccessToken(); vi.restoreAllMocks(); vi.unstubAllGlobals() })

describe('expired access token (transferCommandRequest → authFetch)', () => {
  test('a. the status load 401s → one refresh (same user) → retried with the new token → "Use phone" in the pack header', async () => {
    setAccessToken(OLD)
    packWithPhone()
    expect(await header().findByRole('button', { name: 'Use phone' })).toBeInTheDocument()
    expect(pairingGets()).toHaveLength(2)
    expect(pairingGets()[0].auth).toBe(`Bearer ${OLD}`)
    expect(pairingGets()[1].auth).toBe(`Bearer ${NEW}`)
    expect(refreshes()).toHaveLength(1)
  })

  test('b. tapping "Use phone" with an expired token: POST 401 → refresh → 200 → the QR opens (exactly 2 POSTs)', async () => {
    const user = userEvent.setup()
    packWithPhone()
    const button = await header().findByRole('button', { name: 'Use phone' })
    serverToken = tok('u1', 'later')                  // the in-memory token expired while the tablet sat idle
    refreshToken = serverToken
    await user.click(button)
    expect(await screen.findByTestId('pair-modal')).toBeInTheDocument()
    await within(screen.getByTestId('pair-modal')).findByTestId('pair-qr')
    expect(pairingPosts()).toHaveLength(2)
    expect(pairingPosts()[1].auth).toBe(`Bearer ${serverToken}`)
    expect(screen.queryByText("Couldn't start pairing. Try again.")).toBeNull()
  })
})

describe('a failed status load never hides "Use phone"', () => {
  test('c. GET 500 → "Use phone" still shows', async () => {
    statusReplies = [{ status: 500 }]
    packWithPhone()
    expect(await header().findByRole('button', { name: 'Use phone' })).toBeInTheDocument()
  })
})

describe('retries with capped backoff (fake timers)', () => {
  /** Lets promise chains (fetch → json → setState) run between fake-timer jumps. */
  const advance = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms) })

  test('d. 500, 500, then connected: retries at +5 s and +15 s → the chip shows the phone and the stream opens', async () => {
    vi.useFakeTimers()
    statusReplies = [{ status: 500 }, { status: 500 }, { status: 200, body: CONNECTED }]
    packWithPhone()
    await advance(0)
    expect(header().getByRole('button', { name: 'Use phone' })).toBeInTheDocument()
    expect(pairingGets()).toHaveLength(1)
    const t0 = pairingGets()[0].at

    await advance(4_999)
    expect(pairingGets()).toHaveLength(1)
    await advance(1)
    expect(pairingGets()).toHaveLength(2)
    expect(pairingGets()[1].at - t0).toBe(5_000)
    expect(header().getByRole('button', { name: 'Use phone' })).toBeInTheDocument()   // still the fallback

    await advance(14_999)
    expect(pairingGets()).toHaveLength(2)
    await advance(1)
    expect(pairingGets()).toHaveLength(3)
    expect(pairingGets()[2].at - pairingGets()[1].at).toBe(15_000)
    expect(header().getByTestId('phone-chip')).toHaveTextContent('Phone connected · iPhone · Safari')
    expect(streamsOpened).toBe(1)
    expect(relay).not.toBeNull()

    await advance(5 * 60_000)                         // a successful load ends the retries — no polling
    expect(pairingGets()).toHaveLength(3)
  })

  test('d2. the backoff is capped: 5 s, 15 s, 30 s, then every 60 s', async () => {
    vi.useFakeTimers()
    statusReplies = [{ status: 500 }]
    packWithPhone()
    await advance(0)
    await advance(5_000 + 15_000 + 30_000 + 60_000 + 60_000)
    const at = pairingGets().map(c => c.at)
    expect(at.slice(1).map((t, i) => t - at[i])).toEqual([5_000, 15_000, 30_000, 60_000, 60_000])
  })

  test('e. a retry in flight when the worker taps "Use phone" never overwrites the new pairing; no more retries', async () => {
    // shouldAdvanceTime: Testing Library's async wrapper around a user-event click drains on a setTimeout(0) that it only
    // advances for jest's fake timers — without real time moving the vitest clock, the click never returns.
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime })
    let answerRetry!: (r: { status: number; body?: unknown }) => void
    statusReplies = [{ status: 500 }, new Promise(r => { answerRetry = r })]
    packWithPhone()
    await advance(0)
    await advance(5_000)                              // the retry GET is now in flight
    expect(pairingGets()).toHaveLength(2)

    await user.click(header().getByRole('button', { name: 'Use phone' }))
    expect(await screen.findByTestId('pair-modal')).toBeInTheDocument()   // lazy QR modal
    expect(header().getByTestId('phone-chip')).toHaveAttribute('data-state', 'waiting')

    answerRetry({ status: 200, body: NONE })           // the late answer: 'none'
    await advance(0)
    expect(header().getByTestId('phone-chip')).toHaveAttribute('data-state', 'waiting')
    expect(screen.getByTestId('pair-modal')).toBeInTheDocument()

    await advance(2 * 60_000)
    expect(pairingGets()).toHaveLength(2)
  })

  test('f. leaving the page (unmount) cancels the retries', async () => {
    vi.useFakeTimers()
    statusReplies = [{ status: 500 }]
    const { unmount } = packWithPhone()
    await advance(0)
    expect(header().getByRole('button', { name: 'Use phone' })).toBeInTheDocument()
    await advance(5_000)
    expect(pairingGets()).toHaveLength(2)             // retrying while the page is up
    unmount()
    await advance(2 * 60_000)
    expect(pairingGets()).toHaveLength(2)
  })

  test('f2. a worker change cancels the old retries (one fresh load, then its own backoff)', async () => {
    vi.useFakeTimers()
    statusReplies = [{ status: 500 }]
    let signIn!: (me: Me) => void
    function Worker() { signIn = useStation().signInWorker; return null }
    renderWithProviders(
      <PhoneScanProvider><Worker /><PackSessionScreen initial={VIEW} onEnded={() => {}} /><PhoneControl /></PhoneScanProvider>)
    await advance(0)
    await advance(3_000)                              // 2 s before the old schedule's first retry
    expect(pairingGets()).toHaveLength(1)
    act(() => signIn({ id: 'u2', name: 'Ziad', role: 'worker' } as unknown as Me))
    await advance(0)
    expect(pairingGets()).toHaveLength(2)             // the new worker's load
    const tSwitch = pairingGets()[1].at
    await advance(2_000)                              // the old 5 s retry would have fired here
    expect(pairingGets()).toHaveLength(2)
    await advance(3_000)                              // the new schedule's own first retry
    expect(pairingGets()).toHaveLength(3)
    expect(pairingGets()[2].at - tSwitch).toBe(5_000)
  })
})

describe('transferCommandRequest callers: one refresh, one retry, then /login; B10; the error-body contract', () => {
  const waybillPosts = () => calls.filter(c => c.method === 'POST' && c.url.endsWith('/pack-sessions/sess-1/waybill'))

  test('g1. scanPackWaybill after a 401: refreshed once, retried once (exactly 2 POSTs) with the new token', async () => {
    setAccessToken(OLD)
    const r = await scanPackWaybill('sess-1', 'D-07-74821903')
    expect(r).toEqual({})
    expect(waybillPosts()).toHaveLength(2)
    expect(waybillPosts()[1].auth).toBe(`Bearer ${NEW}`)
    expect(refreshes()).toHaveLength(1)
  })

  test('g2. still 401 after the refresh → no loop: exactly 2 POSTs, then logged out', async () => {
    setAccessToken(OLD)
    serverToken = tok('u1', 'nobody-has-this')
    await expect(scanPackWaybill('sess-1', 'D-07-74821903')).rejects.toThrow('Unauthenticated')
    expect(waybillPosts()).toHaveLength(2)
    expect(refreshes()).toHaveLength(1)
    expect(getAccessToken()).toBeNull()
  })

  test('g3. the refresh returns ANOTHER user (B10) → the app reloads as them; the scan is not retried', async () => {
    const reload = vi.spyOn(sessionSwitch, 'reload').mockImplementation(() => {})
    setAccessToken(OLD)
    refreshToken = tok('u2', 'other-user')
    serverToken = refreshToken
    await expect(scanPackWaybill('sess-1', 'D-07-74821903')).rejects.toThrow('Unauthenticated')
    expect(reload).toHaveBeenCalledTimes(1)
    expect(waybillPosts()).toHaveLength(1)
  })

  test('g4. a 409 with a body is still a TransferCommandError carrying message_en / message_ar; sent once', async () => {
    stubFetchWithShellDefaults(vi.fn((url: string, opts: RequestInit = {}) => {
      calls.push({ method: (opts.method ?? 'GET').toUpperCase(), url, auth: null, at: Date.now() })
      expect((opts.headers as Record<string, string>)['Content-Type']).toBe('application/json')
      expect(opts.credentials).toBe('include')
      return res({ code: 'SESSION_ENDED', message_en: 'This pack session has ended.', message_ar: 'انتهت جلسة التغليف.' }, 409)
    }))
    const err = await scanPackWaybill('sess-1', 'D-07-74821903').catch(e => e)
    expect(err).toBeInstanceOf(TransferCommandError)
    expect(err.code).toBe('SESSION_ENDED')
    expect(err.messageEn).toBe('This pack session has ended.')
    expect(err.messageAr).toBe('انتهت جلسة التغليف.')
    expect(waybillPosts()).toHaveLength(1)
  })
})
