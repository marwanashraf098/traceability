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

// A3a — Merchants
export interface TenantFlags { isTest: boolean; ignoreInHealth: boolean; note?: string; updatedAt?: string }
export interface Hint { kind: string; label: string; match?: string; otherTenantId?: string }
export interface MerchantRow {
  tenantId: string; name: string; createdAt: string; flags: TenantFlags; hints: Hint[]; unavailable?: boolean
  computing?: boolean; computedAt?: string; partial?: boolean
  status?: string; statusLabel?: string; couriers?: string[]
  shopify?: { state: 'none' | 'connected' | 'disconnected'; shopDomains?: string[]; disconnectedAt?: string;
    disconnectReason?: string; storeStatus?: string }
  pieces?: number; barcodedPct?: number; shippedLast30Days?: number; packedInTracedPct?: number
  openPortalRequests?: number; lastActivityAt?: string
}
export interface MerchantsList { asOf: string; statuses: { key: string; label: string }[]; rows: MerchantRow[] }
export interface SignupRow {
  tenantId: string; name: string; createdAt: string; unavailable?: boolean; computing?: boolean
  status?: string; statusLabel?: string
  ownerUserId?: string; ownerEmail?: string; ownerPhone?: string; shopDomains?: string[]; hints: Hint[]
}
export interface DemoLead {
  id: string; name?: string; email?: string; phone?: string; source: string; consented: boolean; createdAt: string
}

// A3b — Health
export type Level = 'green' | 'amber' | 'red' | 'grey'
export interface HealthTile { key: string; label: string; level: Level; lines: string[] }
export interface TenantHealth {
  tenantId: string; name: string; level: Level; unavailable?: boolean; computing?: boolean; computedAt?: string
  shopify?: { level: Level; received15m: number; processed15m: number; received1h: number; processed1h: number;
    failed1h: number; oldestUnprocessedMinutes?: number }
  bosta?: { level: Level; account: boolean; keyRejected: boolean; pollNeeded: boolean; lastPolledAt?: string;
    minutesSincePoll?: number; errors1h: number }
  disconnectedStores?: { shopDomain: string; disconnectedAt?: string; webhooksLastHour: number }[]
}
export interface HealthAlert {
  rule: string; tenantId?: string; tenantName?: string; firing: boolean; firstFiredAt: string; lastSeenAt: string
  lastNotifiedAt?: string; resolvedAt?: string; numbers: Record<string, unknown>
}
export interface HealthPage {
  asOf: string; tiles: HealthTile[]; tenants: TenantHealth[]; ignored: { tenantId: string; name: string }[]
  alerts: HealthAlert[]; alertsEnabled: boolean; billing?: HealthBilling
  platform: null | {
    db_size_bytes?: number; max_connections?: number; connections_by_state?: Record<string, number>
    longest_active_query_seconds?: number | null; oldest_idle_in_transaction_seconds?: number | null
    statements?: { queryid: number; calls: number; mean_ms: number; total_ms: number; query: string }[] | null
    jobrunr?: null | { servers?: number; newest_heartbeat_age_seconds?: number | null; jobs_by_state?: Record<string, number>;
      failed_last_15m?: number; failed_last_1h?: number; failed_last_24h?: number;
      top_failing?: { signature: string; count: number }[] }
  }
}

// A3c — Shopify stock sync (read-only)
export type StockLevel = 'red' | 'amber' | 'green' | 'grey' | 'off'
export interface StockDrift { at: string; mode: string; variantsChecked: number; differences: number; confirmed: number; stale: boolean }
export interface StockLastError { source: string; at: string; errorClass?: string; message?: string }
export interface StockRow {
  tenantId: string; name: string; level: StockLevel; unavailable?: boolean; computing?: boolean
  notChecked?: boolean; computedAt?: string
  syncEnabled?: boolean; storeStatus?: string | null; hold?: string | null; setup?: string | null
  failing?: number; ambiguous?: number; gaveUp?: number; waiting?: number; oldestFailingAt?: string | null
  lastError?: StockLastError | null; mainLinked?: boolean; locationProblems?: number; drift?: StockDrift | null
}
export interface StockBucket { count: number; oldestAt?: string | null }
export interface StockDetail {
  tenantId: string; name: string; level: StockLevel
  summary: { storeConnected: boolean; storeStatus?: string | null; syncEnabled: boolean; hold?: string | null; setup?: string | null
    adjustments: Record<string, StockBucket>; batches: Record<string, Record<string, StockBucket>>
    lastError?: StockLastError | null; mainLinked: boolean; locationProblems: number; drift?: StockDrift | null }
  failingSkus: { variantId: string; sku?: string | null; variant?: string | null; product?: string | null; count: number;
    ambiguous: number; oldestAt?: string; sources: string[]; lastError?: string | null }[]
  failingBatches: { kind: string; id: string; status: string; createdAt: string; attempts?: number | null; error?: string | null }[]
  locations: { id: string; name: string; isMain: boolean; linked: boolean; syncStatus: string; shopifyState: string;
    mode: string; syncError?: string | null; problem?: string | null }[]
  driftRows: { variantId: string; sku?: string | null; variant?: string | null; product?: string | null; status: string;
    traced?: number | null; shopifyOnHand?: number | null; shopifyAvailable?: number | null; shopifyDamaged?: number | null;
    tracedDamaged?: number | null; delta?: number | null; since?: string | null; skipReason?: string | null }[]
}

// A5a — Subscriptions (read-only; from the background snapshot) + the merchant Billing section (live, one tenant)
export interface SubUsage { used: number; limit?: number }
export interface SubRow {
  tenantId: string; name: string; test?: boolean; computing?: boolean; paidStartDate?: string; factsAt?: string
  plan?: string; status?: string; interval?: string | null; mode?: string | null; amountMinor?: number
  currentPeriodEnd?: string; nextRenewal?: string; renewalOverdue?: boolean; trialEndsAt?: string; cancelling?: boolean
  scheduledChange?: string; pastDueSince?: string
  lastCharge?: { kind: string; status: string; mode: string; amountMinor: number; at?: string; code?: string }
  cardOnFile?: boolean; card?: { brand?: string; last4?: string; mode: string }; chargeStuck?: boolean
  effectivePlan?: string | null; planSource?: string; billingOn?: boolean
  usage?: { pieces: SubUsage; users: SubUsage; locations: SubUsage }
  planHeld?: boolean; planHeldPieces?: number; overLimit?: boolean; receivingStopped?: boolean
}
export interface SubSummary {
  byPlan: Record<string, number>; byStatus: Record<string, number>; cancelling: number; planHeld: number
  mrrMinor: number; mrrTestMinor: number; paidThisMonthMinor: number; paidThisMonthTestMinor: number
  failedCharges7d: number; trialsEnding7d: number; paidStartNext7d: number; billingDayMerchants: number
  upcomingPaidStarts: Record<string, number>; computing: number; testFlagged: number
}
export interface SubscriptionsPage {
  asOf: string; switches: Record<string, string>; billingDay: string; summary: SubSummary; merchants: SubRow[]
}
export type BillingDetail = Record<string, unknown>
export interface HealthBilling {
  switches: Record<string, string>; info?: string[]; level: Level; merchants: number; withFacts: number; testFlagged: number
  rules: { rule: string; title: string; firing: { tenantId?: string; tenantName?: string; numbers: Record<string, unknown> }[] }[]
}

// A4a — Actions (code-registered only: sign_out, purge) + A5b billing kinds (run through billing's own services)
export type BillingActionKind = 'trial_extend' | 'trial_extend_undo' | 'complimentary_month' | 'plan_downgrade'
  | 'cancel_at_period_end' | 'cancel_undo' | 'receipt_copy' | 'retry_charge'
export type ActionKind = 'sign_out' | 'purge' | BillingActionKind
export interface BillingActionParams { days?: number; planCode?: string; interval?: string; receiptId?: string }
/** A5b — billing's dry run: the subscription now, what changes, who is e-mailed — or why it's refused. */
export interface BillingPreview {
  kind: BillingActionKind; found: boolean; tenant?: { name: string }; runningMode?: string | null
  params?: Record<string, unknown>; before?: Record<string, unknown>; after?: Record<string, unknown>
  emails?: { to: string; notice?: string; what?: string; sent: boolean; why?: string }[]; notes?: string[]
  refusal?: { code: string; message: string }
}
export interface ActionCheck { key: string; ok: boolean; count: number }
export interface ActionPreview {
  kind: ActionKind; found: boolean; tenant: { id: string; name: string; created_at: string }
  checks: ActionCheck[]; counts?: Record<string, number>; tables?: Record<string, number>; total_rows?: number
  backup_bytes_estimate?: number; row_limit?: number; cross_tenant_links?: Record<string, number>
  signed_out_at?: string | null; trial_claims?: number; stores?: { shop_domain: string; status: string; reason?: string | null }[]
  courier_accounts?: number; liveRunId?: string
}
export interface ActionRun {
  id: string; kind: ActionKind; kindLabel: string; billing?: boolean; typedName?: boolean; tenantId: string; tenantName: string; status: string
  createdBy: string; createdAt: string; confirmedBy?: string | null; confirmedAt?: string | null
  executedAt?: string | null; endedAt?: string | null; error?: string | null
  backupDeletedAt?: string | null; backupKeptUntil?: string | null; totalRows?: number
  params?: Record<string, unknown>; dryRun?: ActionPreview | BillingPreview; result?: Record<string, unknown> | null
}
export interface PurgeAccount {
  tenantId: string; tenantName: string; matchedAs: string[]; ownerEmail?: string | null; shopDomains?: string[]
  duplicateHints?: Hint[]; demoOrSimulated?: boolean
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
  merchants: () => call<MerchantsList>('GET', '/merchants'),
  signups: () => call<{ asOf: string; rows: SignupRow[] }>('GET', '/merchants/signups'),
  demoLeads: () => call<{ rows: DemoLead[]; limit: number }>('GET', '/merchants/demo-leads'),
  revealDemoLead: (id: string, field: string) =>
    call<{ value: string }>('POST', `/merchants/demo-leads/${encodeURIComponent(id)}/reveal`, { field }),
  tenantFlags: (tenantId: string) => call<TenantFlags>('GET', `/merchants/${encodeURIComponent(tenantId)}/flags`),
  updateTenantFlags: (tenantId: string, change: { isTest?: boolean; ignoreInHealth?: boolean; note?: string }) =>
    call<TenantFlags>('PUT', `/merchants/${encodeURIComponent(tenantId)}/flags`, change),
  health: () => call<HealthPage>('GET', '/health'),
  subscriptions: () => call<SubscriptionsPage>('GET', '/subscriptions'),
  merchantBilling: (tenantId: string) => call<BillingDetail>('GET', `/merchants/${encodeURIComponent(tenantId)}/billing`),
  stock: () => call<{ asOf: string; merchants: StockRow[] }>('GET', '/stock'),
  stockMerchant: (tenantId: string) => call<StockDetail>('GET', `/stock/${encodeURIComponent(tenantId)}`),
  snapshotStatus: (tenantId: string) =>
    call<{ computing?: boolean; computedAt?: string; tier?: string }>('GET', `/snapshot/${encodeURIComponent(tenantId)}`),
  refreshMerchantSnapshot: (tenantId: string) =>
    call<{ computing?: boolean; computedAt?: string; tier?: string }>('POST', `/snapshot/${encodeURIComponent(tenantId)}/refresh`),
  refreshSnapshot: () => call<{ queued: boolean }>('POST', '/snapshot/refresh'),
  actions: (filter: { kind?: string; status?: string; tenantId?: string } = {}) => {
    const q = new URLSearchParams(Object.entries(filter).filter(([, v]) => v) as [string, string][]).toString()
    return call<{ runs: ActionRun[] }>('GET', `/actions${q ? `?${q}` : ''}`)
  },
  action: (id: string) => call<ActionRun>('GET', `/actions/${encodeURIComponent(id)}`),
  actionFind: (q: string) => call<{ accounts: PurgeAccount[] }>('GET', `/actions/find?q=${encodeURIComponent(q)}`),
  actionPreview: (kind: ActionKind, tenantId: string) =>
    call<ActionPreview>('GET', `/actions/preview?kind=${kind}&tenantId=${encodeURIComponent(tenantId)}`),
  actionCreate: (kind: ActionKind, tenantId: string, releaseTrialClaim = false) =>
    call<ActionRun>('POST', '/actions', { kind, tenantId, releaseTrialClaim }),
  actionConfirm: (id: string, typedName: string) =>
    call<ActionRun>('POST', `/actions/${encodeURIComponent(id)}/confirm`, { typedName }),
  actionCancel: (id: string) => call<ActionRun>('POST', `/actions/${encodeURIComponent(id)}/cancel`),
  billingActionPreview: (kind: BillingActionKind, tenantId: string, params: BillingActionParams = {}) => {
    const q = new URLSearchParams({ kind, tenantId })
    for (const [k, v] of Object.entries(params)) if (v !== undefined && v !== null && v !== '') q.set(k, String(v))
    return call<BillingPreview>('GET', `/actions/preview?${q.toString()}`)
  },
  billingActionCreate: (kind: BillingActionKind, tenantId: string, params: BillingActionParams = {}) =>
    call<ActionRun>('POST', '/actions', { kind, tenantId, ...params }),
  record: (type: string, tenantId: string, id: string) =>
    call<RecordResponse>('GET',
      `/records/${encodeURIComponent(type)}/${encodeURIComponent(tenantId)}/${encodeURIComponent(id)}`),
}
