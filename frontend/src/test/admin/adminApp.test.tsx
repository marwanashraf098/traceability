import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import AdminApp from '../../admin/AdminApp'
import { bytesToB64u, b64uToBytes, credentialToJson } from '../../admin/webauthn'
import { readEnrollmentToken } from '../../admin/auth'

type Handler = (init: RequestInit | undefined) => { status: number; body?: unknown }

function stubApi(routes: Record<string, Handler>) {
  const calls: { method: string; path: string; init?: RequestInit }[] = []
  const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
    const method = init?.method ?? 'GET'
    const path = url.replace(/^\/admin-api/, '')
    calls.push({ method, path, init })
    const h = routes[`${method} ${path}`]
    const r = h ? h(init) : { status: 404 }
    return new Response(r.body === undefined ? '' : JSON.stringify(r.body), { status: r.status })
  })
  vi.stubGlobal('fetch', fetchMock)
  return calls
}

beforeEach(() => {
  window.history.replaceState(null, '', '/')
})
afterEach(() => {
  vi.unstubAllGlobals()
})

describe('admin app', () => {
  test('no session → the sign-in form; password then the passkey step', async () => {
    const calls = stubApi({
      'GET /auth/session': () => ({ status: 401 }),
      'POST /auth/login/password': () => ({ status: 200, body: { next: 'passkey' } }),
    })
    render(<AdminApp />)
    await screen.findByRole('heading', { name: 'Sign in' })
    expect(window.location.pathname).toBe('/sign-in')
    await userEvent.type(screen.getByLabelText('Email'), 'a@founders.test')
    await userEvent.type(screen.getByLabelText('Password'), 'correct horse battery staple')
    await userEvent.click(screen.getByRole('button', { name: 'Continue' }))
    await screen.findByRole('heading', { name: 'Confirm with your passkey' })
    const login = calls.find((c) => c.path === '/auth/login/password')!
    const headers = login.init!.headers as Record<string, string>
    expect(headers['X-Admin-CSRF']).toBe('1')
    expect(login.init!.credentials).toBe('same-origin')
  })

  test('a generic error stays generic', async () => {
    stubApi({
      'GET /auth/session': () => ({ status: 401 }),
      'POST /auth/login/password': () => ({
        status: 401, body: { code: 'SIGN_IN_FAILED', message_en: 'Sign-in failed. Check your details and try again.' },
      }),
    })
    render(<AdminApp />)
    await userEvent.type(await screen.findByLabelText('Email'), 'x@y.test')
    await userEvent.type(screen.getByLabelText('Password'), 'whatever-password')
    await userEvent.click(screen.getByRole('button', { name: 'Continue' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('Sign-in failed. Check your details and try again.')
  })

  test('signed in → the shell: every section, the slices not built yet marked Soon', async () => {
    stubApi({
      'GET /auth/session': () => ({ status: 200, body: { email: 'a@founders.test', stage: 'full', steppedUp: false } }),
      'GET /audit/mine': () => ({
        status: 200,
        body: [{ id: '1', action: 'login_succeeded', ip: '203.0.113.9', userAgent: 'UA', at: '2026-12-03T10:00:00Z', details: '{}' }],
      }),
    })
    render(<AdminApp />)
    await screen.findByText('a@founders.test')
    expect(window.location.pathname).toBe('/audit')
    const nav = screen.getByRole('navigation', { name: 'Admin' })
    for (const label of ['Search', 'Merchants', 'Health', 'Stock sync', 'Actions', 'Approvals', 'Support', 'Subscriptions']) {
      expect(nav).toHaveTextContent(label)
    }
    expect(screen.getAllByText('Soon')).toHaveLength(2)
    expect(within(screen.getByRole('link', { name: /Subscriptions/ })).queryByText('Soon')).not.toBeInTheDocument()
    expect(await screen.findByText('Signed in')).toBeInTheDocument()
    expect(within(screen.getByRole('link', { name: /Actions/ })).queryByText('Soon')).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('link', { name: /Approvals/ }))
    expect(screen.getByRole('heading', { name: 'Approvals is coming soon' })).toBeInTheDocument()
  })

  test('Security lists passkeys and sessions; remove is off at two passkeys; revoke calls the API', async () => {
    const calls = stubApi({
      'GET /auth/session': () => ({ status: 200, body: { email: 'a@founders.test', stage: 'full', steppedUp: true } }),
      'GET /passkeys': () => ({
        status: 200,
        body: [
          { id: 'p1', nickname: 'Laptop', createdAt: '2026-12-01T10:00:00Z', lastUsedAt: '', transports: [] },
          { id: 'p2', nickname: 'YubiKey', createdAt: '2026-12-01T10:00:00Z', lastUsedAt: '', transports: [] },
        ],
      }),
      'GET /sessions': () => ({
        status: 200,
        body: [
          { id: 's1', stage: 'full', createdAt: '2026-12-03T09:00:00Z', lastSeenAt: '2026-12-03T09:10:00Z', expiresAt: '', ip: '1.1.1.1', userAgent: 'A', current: true },
          { id: 's2', stage: 'full', createdAt: '2026-12-02T09:00:00Z', lastSeenAt: '2026-12-02T09:10:00Z', expiresAt: '', ip: '2.2.2.2', userAgent: 'B', current: false },
        ],
      }),
      'POST /sessions/s2/revoke': () => ({ status: 200, body: { ok: true } }),
    })
    window.history.replaceState(null, '', '/security')
    render(<AdminApp />)
    await screen.findByText('YubiKey')
    for (const b of screen.getAllByRole('button', { name: 'Remove' })) expect(b).toBeDisabled()
    expect(screen.getByText('This session')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Revoke' }))
    await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.path === '/sessions/s2/revoke')).toBe(true))
  })

  test('enrollment: the token is read from the fragment and removed from the address bar before any request', async () => {
    const token = 'A'.repeat(43)
    const calls = stubApi({
      'POST /auth/enroll/start': () => ({ status: 200, body: { email: 'new@founders.test', needsPassword: true } }),
    })
    window.history.replaceState(null, '', `/enroll#t=${token}`)
    render(<AdminApp />)
    await screen.findByRole('heading', { name: 'Set your password' })
    expect(window.location.hash).toBe('')
    expect(window.location.href).not.toContain(token)
    expect(calls.map((c) => `${c.method} ${c.path}`)).toEqual(['POST /auth/enroll/start'])
    expect(JSON.parse(calls[0].init!.body as string)).toEqual({ token })
  })

  test('enrollment without a token → "this link can\'t be used", no request', async () => {
    const calls = stubApi({})
    window.history.replaceState(null, '', '/enroll')
    render(<AdminApp />)
    await screen.findByRole('heading', { name: "This link can't be used" })
    expect(calls).toHaveLength(0)
  })
})

describe('webauthn glue', () => {
  test('base64url round trip', () => {
    const bytes = new Uint8Array([0, 1, 2, 250, 251, 252, 253, 254, 255])
    const s = bytesToB64u(bytes)
    expect(s).not.toMatch(/[+/=]/)
    expect(new Uint8Array(b64uToBytes(s))).toEqual(bytes)
  })

  test('an assertion is sent as PublicKeyCredential JSON', () => {
    const buf = (n: number) => new Uint8Array([n, n]).buffer
    const cred = {
      id: 'AQI', rawId: buf(1), type: 'public-key',
      response: { clientDataJSON: buf(2), authenticatorData: buf(3), signature: buf(4), userHandle: buf(5) },
      getClientExtensionResults: () => ({}),
    } as unknown as PublicKeyCredential
    expect(credentialToJson(cred)).toEqual({
      id: 'AQI', rawId: 'AQE', type: 'public-key',
      response: { clientDataJSON: 'AgI', authenticatorData: 'AwM', signature: 'BAQ', userHandle: 'BQU' },
      clientExtensionResults: {},
    })
  })

  test('readEnrollmentToken refuses anything but a 43-char token', () => {
    window.history.replaceState(null, '', '/enroll#t=short')
    expect(readEnrollmentToken()).toBeNull()
    expect(window.location.hash).toBe('')
  })
})
