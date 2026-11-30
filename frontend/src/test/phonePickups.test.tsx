import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { act } from '@testing-library/react'
import { renderWithProviders, screen, waitFor, within } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import { setAccessToken, clearAccessToken } from '../auth'
import type { RelayHandlers } from '../phone/relayStream'
import { PhoneScanProvider } from '../phone/PhoneScanProvider'
import PhoneControl from '../phone/PhoneControl'
import PickupSessions, { pickupScanKey } from '../pages/PickupSessions'

// P1 — Pickups as a phone target. A keyboard scan's body is byte-identical to before; a phone scan
// carries its relayEventId (the server alone decides "via phone"). The OPEN session registers as
// "Pickup · <date> · <slot>" with the header phone button; a closed session is not a target; the
// close confirm pauses it. Each phone scan gets one outcome line. Phone and hardware scans share
// one single-flight queue. D2: a DUPLICATE of the parcel just accepted is quiet. "via phone" tags
// on rows and the manifest; "N of M scans came from a phone" on the session and the close confirm.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

let relay: RelayHandlers | null = null
vi.mock('../phone/relayStream', () => ({
  openRelayStream: (_d: string, h: RelayHandlers) => { relay = h; return () => { relay = null } },
}))

const json = (data: unknown, status = 200) => Promise.resolve({
  ok: status >= 200 && status < 300, status, statusText: '',
  headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : k.toLowerCase() === 'content-length' ? '10' : null) },
  json: async () => structuredClone(data), text: async () => JSON.stringify(data),
})

const CONNECTED = { status: 'connected', pairingId: 'p1', deviceLabel: 'iPhone · Safari', pairCodeExpiresAt: null,
  claimedAt: null, expiresAt: null, reason: null }

type Entry = Record<string, unknown>
const entry = (tn: string, over: Entry = {}): Entry => ({ shipmentId: `sh-${tn}`, trackingNumber: tn, orderNumber: `#${tn.slice(-4)}`,
  codAmount: 450, scannedAt: '2026-11-30T08:01:00Z', scannedByName: 'Mona', ...over })
const base = { id: 'pk-1', scheduledDate: '2026-11-30', scheduledTimeSlot: '10:00 to 13:00', openedByName: 'Mona',
  createdAt: '2026-11-30T08:00:00Z', notes: null, closedByName: null, closedAt: null }

let status: 'open' | 'closed'
let scans: Entry[]
let scanBodies: string[]
let calls: Array<{ method: string; url: string; body?: Record<string, unknown> }>
/** The server's answer per scanned code (default: ACCEPTED, recorded). */
let answer: (code: string, phone: boolean) => Record<string, unknown> | Promise<Record<string, unknown>>

function accepted(code: string, phone: boolean) {
  const tn = pickupScanKey(code)
  if (scans.some(s => s.trackingNumber === tn)) return { outcome: 'DUPLICATE', entry: {} }
  const e = entry(tn, phone ? { scanDevice: 'phone' } : {})
  scans = [e, ...scans]
  return { outcome: 'ACCEPTED', entry: e }
}

function backend(url: string, opts: RequestInit = {}) {
  const method = (opts.method ?? 'GET').toUpperCase()
  const body = opts.body ? JSON.parse(String(opts.body)) : undefined
  calls.push({ method, url, body })
  if (url.includes('/station/pairings/current') && method === 'GET') return json(CONNECTED)
  if (url.endsWith('/pickup-sessions') && method === 'GET') return json([{ ...base, sessionStatus: status, scannedCount: scans.length }])
  if (url.endsWith('/pickup-sessions/pk-1') && method === 'GET') return json({ ...base, sessionStatus: status, scannedCount: scans.length, scans })
  if (url.endsWith('/pickup-sessions/pk-1/manifest') && method === 'GET') return json({ pickupId: 'pk-1', scheduledDate: base.scheduledDate,
    timeSlot: base.scheduledTimeSlot, closedByName: 'Mona', closedAt: '2026-11-30T09:00:00Z', packageCount: scans.length, shipments: scans })
  if (url.endsWith('/pickup-sessions/pk-1/scans') && method === 'POST') {
    scanBodies.push(String(opts.body))
    return Promise.resolve(answer(body!.trackingNumber as string, !!body!.relayEventId)).then(r => json(r))
  }
  if (url.endsWith('/pickup-sessions/pk-1/close') && method === 'POST') {
    status = 'closed'
    return json({ shipmentsClosed: scans.length, pieceExceptions: [], leftOut: [] })
  }
  return json({})
}

beforeEach(() => {
  vi.stubGlobal('AudioContext', undefined)
  vi.stubGlobal('print', vi.fn())
  setAccessToken('h.' + btoa(JSON.stringify({ sub: 'u1', tenant: 't1', role: 'worker' })).replace(/=+$/, '') + '.s')
  relay = null; status = 'open'; scans = []; scanBodies = []; calls = []
  answer = accepted
  stubFetchWithShellDefaults(vi.fn(backend))
})
afterEach(() => { clearAccessToken(); vi.unstubAllGlobals() })

const outcomes = () => calls.filter(c => c.method === 'POST' && c.url.includes('/station/relay-events/'))
  .map(c => [c.url.split('/relay-events/')[1].split('/')[0], c.body!.result, c.body!.message])
const targets = () => calls.filter(c => c.method === 'PUT' && c.url.includes('/station/pairings/current/target')).map(c => c.body!.label)
const phoneScan = (id: string, code: string) => act(() => relay!.onScan({ id, seq: 1, code, createdAt: '' }))
const scanInput = () => screen.getByPlaceholderText('Scan or type AWB…') as HTMLInputElement

async function openSession() {
  const user = userEvent.setup()
  renderWithProviders(<PhoneScanProvider><PickupSessions /><PhoneControl /></PhoneScanProvider>)
  await waitFor(() => expect(document.querySelector('tr.tbl-row')).toBeTruthy())
  await user.click(document.querySelector<HTMLElement>('tr.tbl-row')!)
  await waitFor(() => expect(relay).not.toBeNull())
  return user
}

describe('the scan request body', () => {
  test('a keyboard scan\'s body is byte-identical to before — no relayEventId key at all', async () => {
    const user = await openSession()
    await user.type(scanInput(), '6979330903{Enter}')
    await waitFor(() => expect(scanBodies).toHaveLength(1))
    expect(scanBodies[0]).toBe('{"trackingNumber":"6979330903"}')
  })

  test('a phone scan goes to the open session and its body carries its relayEventId', async () => {
    await openSession()
    phoneScan('ev-1', '6979330904')
    await waitFor(() => expect(scanBodies).toHaveLength(1))
    expect(scanBodies[0]).toBe('{"trackingNumber":"6979330904","relayEventId":"ev-1"}')
  })
})

describe('Pickups as a phone target', () => {
  test('the open session registers as "Pickup · <date> · <slot>" with the header phone button', async () => {
    await openSession()
    expect(await screen.findByTestId('phone-chip')).toHaveTextContent('Phone connected · iPhone · Safari')
    await waitFor(() => expect(targets()).toContain('Pickup · 2026-11-30 · 10:00 to 13:00'))
  })

  test('each phone scan gets one outcome line', async () => {
    answer = code => code === '1' ? { outcome: 'LEG_ENDED', entry: {} }
      : code === '2' ? { outcome: 'WRONG_CARRIER', entry: {}, carrier: 'Aramex' }
      : code === '3' ? { outcome: 'NOT_PACKED', entry: {} }
      : accepted(code, true)
    await openSession()
    phoneScan('ev-1', '6979330905')
    await waitFor(() => expect(outcomes()).toEqual([['ev-1', 'accepted', 'Added · #0905']]))
    phoneScan('ev-2', '1')
    await waitFor(() => expect(outcomes()).toHaveLength(2))
    expect(outcomes()[1]).toEqual(['ev-2', 'rejected', "Cancelled in Bosta — don't hand over"])
    phoneScan('ev-3', '2')
    await waitFor(() => expect(outcomes()).toHaveLength(3))
    expect(outcomes()[2]).toEqual(['ev-3', 'rejected', "This parcel goes with Aramex — keep it for that courier's pickup."])
    phoneScan('ev-4', '3')
    await waitFor(() => expect(outcomes()).toHaveLength(4))
    expect(outcomes()[3]).toEqual(['ev-4', 'rejected', 'Shipment not in packed state'])
  })

  test('the close confirm pauses it: "Tablet busy — finish the dialog", nothing sent', async () => {
    const user = await openSession()
    await user.type(scanInput(), '6979330906{Enter}')
    await waitFor(() => expect(scanBodies).toHaveLength(1))
    await user.click(await screen.findByRole('button', { name: 'Close session' }))
    phoneScan('ev-9', '6979330907')
    await waitFor(() => expect(outcomes()).toEqual([['ev-9', 'rejected', 'Tablet busy — finish the dialog']]))
    expect(scanBodies).toHaveLength(1)
  })

  test('a closed session is not a target: "No scanning screen open on the tablet"', async () => {
    status = 'closed'
    scans = [entry('6979330908')]
    await openSession()
    await screen.findByTestId('pickup-manifest')
    phoneScan('ev-5', '6979330909')
    await waitFor(() => expect(outcomes()).toEqual([['ev-5', 'rejected', 'No scanning screen open on the tablet']]))
    expect(scanBodies).toHaveLength(0)
  })

  test('closing the session stops it being a target', async () => {
    const user = await openSession()
    await user.type(scanInput(), '6979330910{Enter}')
    await waitFor(() => expect(scanBodies).toHaveLength(1))
    await user.click(await screen.findByRole('button', { name: 'Close session' }))
    await user.click(await screen.findByRole('button', { name: /Confirm handover/ }))
    await screen.findByTestId('pickup-manifest')
    phoneScan('ev-6', '6979330911')
    await waitFor(() => expect(outcomes()).toEqual([['ev-6', 'rejected', 'No scanning screen open on the tablet']]))
  })
})

describe('one queue for phone and hardware scans', () => {
  test('a phone scan waits for the hardware scan in flight, then goes — one request at a time, in order', async () => {
    let release!: () => void
    const gate = new Promise<void>(r => { release = r })
    answer = (code, phone) => code === '6979330912' ? gate.then(() => accepted(code, phone)) : accepted(code, phone)
    const user = await openSession()
    await user.type(scanInput(), '6979330912{Enter}')
    await waitFor(() => expect(scanBodies).toHaveLength(1))
    phoneScan('ev-7', '6979330913')
    await new Promise(r => setTimeout(r, 50))
    expect(scanBodies).toHaveLength(1)           // nothing else in flight
    release()
    await waitFor(() => expect(scanBodies).toHaveLength(2))
    expect(scanBodies[1]).toBe('{"trackingNumber":"6979330913","relayEventId":"ev-7"}')
    await waitFor(() => expect(outcomes()).toEqual([['ev-7', 'accepted', 'Added · #0913']]))
  })
})

describe('D2 — quiet duplicates', () => {
  test('the parcel just accepted, read again by the phone as its QR: green banner kept, phone "Already in this pickup"', async () => {
    const user = await openSession()
    await user.type(scanInput(), 'D-07-6979330914{Enter}')
    expect(await screen.findByTestId('pickup-scan-feedback')).toHaveTextContent('✓ Accepted')
    phoneScan('ev-8', 'BOSTA_6979330914')
    await waitFor(() => expect(outcomes()).toEqual([['ev-8', 'accepted', 'Already in this pickup']]))
    expect(scanBodies).toHaveLength(2)
    expect(screen.getByTestId('pickup-scan-feedback')).toHaveTextContent('✓ Accepted')
    expect(screen.queryByText('Already scanned in this session')).toBeNull()
  })

  test('control: a DUPLICATE of another parcel shows as today', async () => {
    scans = [entry('6979330915')]
    const user = await openSession()
    await user.type(scanInput(), '6979330916{Enter}')
    expect(await screen.findByTestId('pickup-scan-feedback')).toHaveTextContent('✓ Accepted')
    phoneScan('ev-10', '6979330915')
    await waitFor(() => expect(outcomes()).toEqual([['ev-10', 'rejected', 'Already scanned in this session']]))
    expect(screen.getByTestId('pickup-scan-feedback')).toHaveTextContent('Already scanned in this session')
  })

  test('control: a hardware DUPLICATE of an older scan shows as today', async () => {
    scans = [entry('6979330917')]
    const user = await openSession()
    await user.type(scanInput(), '6979330917{Enter}')
    expect(await screen.findByTestId('pickup-scan-feedback')).toHaveTextContent('Already scanned in this session')
  })
})

describe('"via phone"', () => {
  test('rows carry the tag; the session and the close confirm say "N of M scans came from a phone"', async () => {
    scans = [entry('6979330918', { scanDevice: 'phone' }), entry('6979330919')]
    const user = await openSession()
    await screen.findByText('6979330918')
    expect(screen.getAllByTestId('via-phone')).toHaveLength(1)
    expect(screen.getByTestId('pickup-phone-scans')).toHaveTextContent('1 of 2 scans came from a phone')
    await user.click(screen.getByRole('button', { name: 'Close session' }))
    expect(await screen.findByTestId('pickup-close-phone-scans')).toHaveTextContent('1 of 2 scans came from a phone')
  })

  test('nothing phone-related without a phone scan', async () => {
    scans = [entry('6979330920')]
    await openSession()
    await screen.findByText('6979330920')
    expect(screen.queryByTestId('via-phone')).toBeNull()
    expect(screen.queryByTestId('pickup-phone-scans')).toBeNull()
  })

  test('the manifest marks a phone scan', async () => {
    status = 'closed'
    scans = [entry('6979330921', { scanDevice: 'phone' }), entry('6979330922')]
    const user = await openSession()
    await user.click(await screen.findByRole('button', { name: 'Print / Download manifest' }))
    const manifest = await screen.findByTestId('pickup-manifest')
    await waitFor(() => expect(within(manifest).getAllByTestId('via-phone')).toHaveLength(1))
  })
})

test('pickupScanKey: the three reads of one Bosta label share a key', () => {
  expect(pickupScanKey('D-07-6979330914')).toBe('6979330914')
  expect(pickupScanKey('bosta_6979330914')).toBe('6979330914')
  expect(pickupScanKey(' 6979330914 ')).toBe('6979330914')
  expect(pickupScanKey('SMSA-ABC123')).toBe('SMSA-ABC123')
})
