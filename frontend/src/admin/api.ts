// Super admin A1b — the admin panel's API client. Same origin only; the session is the __Host-traced_admin cookie
// (HttpOnly — never readable here). Every write carries X-Admin-CSRF: 1 (the server also checks Origin).

export class AdminApiError extends Error {
  constructor(public status: number, public code: string, message: string) {
    super(message)
  }
}

async function call<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (method !== 'GET') {
    headers['X-Admin-CSRF'] = '1'
    headers['Content-Type'] = 'application/json'
  }
  const res = await fetch(`/admin-api${path}`, {
    method,
    headers,
    credentials: 'same-origin',
    cache: 'no-store',
    body: method === 'GET' ? undefined : JSON.stringify(body ?? {}),
  })
  const text = await res.text()
  const data = text ? JSON.parse(text) : null
  if (!res.ok) {
    const code = (data && typeof data.code === 'string' && data.code) || (res.status === 401 ? 'UNAUTHENTICATED' : 'ERROR')
    const message =
      (data && typeof data.message_en === 'string' && data.message_en) ||
      (res.status === 401 ? 'Your session ended. Sign in again.' : 'Something went wrong. Try again.')
    throw new AdminApiError(res.status, code, message)
  }
  return data as T
}

export type Stage = 'password' | 'enrolling' | 'second_passkey' | 'full'
export interface SessionInfo { email: string; stage: Stage; steppedUp: boolean }
export interface Passkey { id: string; nickname: string; createdAt: string; lastUsedAt: string; transports: string[] }
export interface AdminSession {
  id: string; stage: string; createdAt: string; lastSeenAt: string; expiresAt: string
  ip: string; userAgent: string; current: boolean
}
export interface AuditEvent { id: string; action: string; ip: string; userAgent: string; at: string; details: string }

export interface SearchMatch {
  tenantId: string; tenantName: string; entityType: string; entityId: string; label: string
  matchedAs: string[]; summary?: Record<string, unknown>
}
export interface SearchResult {
  query: string; detected: { kind: string; label: string }[]; total: number; truncated: boolean; cap: number
  groups: { entityType: string; matches: SearchMatch[] }[]
}

export interface RecordResponse {
  type: string; id: string; tenantId: string; tenantName: string | null; view: Record<string, unknown>
}

export const adminApi = {
  session: () => call<SessionInfo>('GET', '/auth/session'),
  loginPassword: (email: string, password: string) =>
    call<{ next: string }>('POST', '/auth/login/password', { email, password }),
  loginPasskeyOptions: () => call<unknown>('POST', '/auth/login/passkey/options'),
  loginPasskeyFinish: (credential: unknown) => call<{ next: string }>('POST', '/auth/login/passkey/finish', credential),
  stepUpOptions: () => call<unknown>('POST', '/auth/step-up/options'),
  stepUpFinish: (credential: unknown) => call<{ steppedUpUntil: string }>('POST', '/auth/step-up/finish', credential),
  enrollStart: (token: string) =>
    call<{ email: string; needsPassword: boolean }>('POST', '/auth/enroll/start', { token }),
  enrollPassword: (password: string) => call<{ next: string }>('POST', '/auth/enroll/password', { password }),
  registerOptions: () => call<unknown>('POST', '/passkeys/register/options'),
  registerFinish: (credential: unknown, nickname: string) =>
    call<{ next: string }>('POST', '/passkeys/register/finish', { credential, nickname }),
  passkeys: () => call<Passkey[]>('GET', '/passkeys'),
  removePasskey: (id: string) => call<{ ok: boolean }>('DELETE', `/passkeys/${encodeURIComponent(id)}`),
  sessions: () => call<AdminSession[]>('GET', '/sessions'),
  revokeSession: (id: string) => call<{ ok: boolean }>('POST', `/sessions/${encodeURIComponent(id)}/revoke`),
  revokeAll: () => call<{ revoked: number }>('POST', '/sessions/revoke-all'),
  myAudit: () => call<AuditEvent[]>('GET', '/audit/mine'),
  logout: () => call<{ ok: boolean }>('POST', '/auth/logout'),
  search: (q: string) => call<SearchResult>('GET', `/search?q=${encodeURIComponent(q)}`),
  reveal: (tenantId: string, entityType: string, entityId: string, field: string) =>
    call<{ value: string }>('POST', '/reveal', { tenantId, entityType, entityId, field }),
  record: (type: string, tenantId: string, id: string) =>
    call<RecordResponse>('GET',
      `/records/${encodeURIComponent(type)}/${encodeURIComponent(tenantId)}/${encodeURIComponent(id)}`),
}
