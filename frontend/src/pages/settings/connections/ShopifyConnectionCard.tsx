import { useState, useEffect, useCallback } from 'react'
import { useTranslation } from 'react-i18next'
import { useSearchParams } from 'react-router-dom'
import { Check, AlertTriangle, ArrowUpRight, X } from 'lucide-react'
import { Badge, Button, cn } from '../../../components/ui'
import ShippingRatesInstruction, { ShippingRatesConfirmed, ShippingCoverage, ShippingCheckButton } from './ShippingRatesInstruction'
import { ErrorAlert, StoreNotFoundAlert } from './ConnectAlerts'
import InstallFromShopify from './InstallFromShopify'
import {
  shopifyInitiate, shopifyDisconnect, TransferCommandError,
  listLocations, checkShopifyLocation, resendShopifyLocationFailures, getRoleFromToken,
  tracedLocationNeedsTurnBackOn, turnTracedLocationBackOn,
  ConnectionsStatus, LocationRow,
} from '../../../api'

type UiState = 'disconnected' | 'connected-ea' | 'connected-official' | 'attention'

// custom_app (legacy dev-only /connect) has no official/early-access distinction of its
// own in the product model — it's treated as "early access" for badge purposes, same as
// custom_app_cc, since neither is the public OAuth app.
function deriveUiState(shopify: ConnectionsStatus['shopify']): UiState {
  if (shopify.connected) {
    return shopify.connectionType === 'oauth' ? 'connected-official' : 'connected-ea'
  }
  if (shopify.status === 'needs_reauth' || shopify.status === 'error') return 'attention'
  return 'disconnected'
}

// Codes the OAuth install/callback redirect puts in ?shopify_error= (ShopifyOAuthController
// .BrowserError). The URL value is only ever used to pick one of these keys — it's never
// rendered itself; anything else (unknown, empty, tampered) falls back to the generic message.
const CALLBACK_ERROR_CODES = ['SHOP_LINKED_ELSEWHERE', 'SHOP_MISMATCH', 'INSTALL_EXPIRED', 'INSTALL_FAILED']

export function callbackErrorKey(code: string): string {
  return CALLBACK_ERROR_CODES.includes(code)
    ? `connections.shopify.callbackError.${code}`
    : 'connections.shopify.callbackError.generic'
}

function ShopifyLogo() {
  return (
    <div className="w-10 h-10 rounded-xl bg-[#5a31f4]/10 border border-[#5a31f4]/20 flex items-center justify-center flex-shrink-0">
      <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="#5a31f4" strokeWidth="1.75">
        <path d="M6 2L3 6v14a2 2 0 002 2h14a2 2 0 002-2V6l-3-4z" />
        <line x1="3" y1="6" x2="21" y2="6" />
        <path d="M16 10a4 4 0 01-8 0" />
      </svg>
    </div>
  )
}

function connectErrorMessage(err: unknown, isAr: boolean, fallback: string): string {
  if (err instanceof TransferCommandError) return isAr ? err.messageAr : err.messageEn
  return fallback
}

// ── The Traced location in Shopify (V196, 2026-10-30) ──────────────────────────
// Deactivated / deleted in Shopify → every stock update waits (backend hold). The notice says so with a
// "check now" (the periodic check runs every 10 min anyway); once it is active again the owner can re-send
// the updates that used up their attempts meanwhile.

function LocationStateNotice({ shopify, reload }: {
  shopify: ConnectionsStatus['shopify']
  reload: () => Promise<void>
}) {
  const { t } = useTranslation()
  const isOwner = getRoleFromToken() === 'owner'
  const [busy, setBusy] = useState<'check' | 'resend' | null>(null)
  const [message, setMessage] = useState<{ tone: 'danger' | 'muted' | 'success'; text: string } | null>(null)
  const state = shopify.locationState ?? null
  const resendable = shopify.resendableFailed ?? 0

  async function handleCheck() {
    setBusy('check'); setMessage(null)
    try {
      const r = await checkShopifyLocation()
      if (r.locationState === 'active') await reload()
      else setMessage({ tone: 'muted', text: t('connections.shopify.location.stillInactive') })
    } catch {
      setMessage({ tone: 'danger', text: t('connections.shopify.location.checkFailed') })
    } finally {
      setBusy(null)
    }
  }

  async function handleResend() {
    setBusy('resend'); setMessage(null)
    try {
      const r = await resendShopifyLocationFailures()
      setMessage({ tone: 'success', text: t('connections.shopify.location.resendDone',
        { applied: r.applied, total: r.increments + r.pieceUpdates }) })
      await reload()
    } catch {
      setMessage({ tone: 'danger', text: t('connections.shopify.location.resendFailed') })
    } finally {
      setBusy(null)
    }
  }

  const note = message && (
    <p role={message.tone === 'danger' ? 'alert' : 'status'}
       className={cn('text-small', message.tone === 'danger' ? 'text-danger'
         : message.tone === 'success' ? 'text-success-text' : 'text-muted')}>
      {message.text}
    </p>
  )

  if (state === 'inactive' || state === 'deleted') {
    return (
      <div role="alert" data-testid="shopify-location-notice"
           className="rounded-xl border border-warning/25 bg-warning/10 p-4 space-y-3">
        <div className="flex items-start gap-3">
          <AlertTriangle size={18} className="text-warning flex-shrink-0 mt-0.5" />
          <div className="space-y-1">
            <h4 className="text-body font-semibold text-primary">
              {t(state === 'deleted' ? 'connections.shopify.location.deletedTitle' : 'connections.shopify.location.inactiveTitle')}
            </h4>
            <p className="text-small text-muted">
              {t(state === 'deleted' ? 'connections.shopify.location.deletedBody' : 'connections.shopify.location.inactiveBody')}
            </p>
          </div>
        </div>
        {state === 'inactive' && (
          <Button variant="secondary" size="sm" onClick={handleCheck} disabled={busy !== null}>
            {busy === 'check' ? t('connections.shopify.location.checking') : t('connections.shopify.location.checkCta')}
          </Button>
        )}
        {note}
      </div>
    )
  }

  if (state === 'active' && resendable > 0 && isOwner) {
    return (
      <div data-testid="shopify-location-resend" className="rounded-xl border border-line bg-elevated p-4 space-y-3">
        <div className="space-y-1">
          <h4 className="text-body font-semibold text-primary">
            {t('connections.shopify.location.resendTitle', { count: resendable })}
          </h4>
          <p className="text-small text-muted">{t('connections.shopify.location.resendBody')}</p>
        </div>
        <Button variant="primary" size="sm" onClick={handleResend} disabled={busy !== null}>
          {busy === 'resend' ? t('connections.shopify.location.resending') : t('connections.shopify.location.resendCta')}
        </Button>
        {note}
      </div>
    )
  }
  return note
}

// ── New Shopify permissions (Shopify-native returns S1; generalised L1b-2) ──────────
// Owner only (the backend sends each key only to an owner, only while it applies):
//  - openAppUrl: the store hasn't granted the returns / fulfillment-order scopes (required) — opening the app in the
//    Shopify admin shows Shopify's own approval prompt.
//  - marketsRequestUrl: a MARKET-DRIVEN store hasn't granted the OPTIONAL read_markets — Shopify's request URL asks for
//    it (opening the app doesn't). Read only: Traced checks that Traced Main is in the store's shipping rates.

export function NewPermissionsNotice({ shopify }: { shopify: ConnectionsStatus['shopify'] }) {
  const { t } = useTranslation()
  const url = shopify.newPermissions?.openAppUrl
  const marketsUrl = shopify.newPermissions?.marketsRequestUrl
  const reconnect = !!shopify.newPermissions?.reconnect
  const marketsReconnect = !!shopify.newPermissions?.marketsReconnect
  const [busy, setBusy] = useState<'all' | 'markets' | null>(null)
  const [error, setError] = useState(false)
  if ((!url && !marketsUrl && !reconnect && !marketsReconnect) || getRoleFromToken() !== 'owner') return null

  // Shopify 2.2.2: the legacy install flow can't request scopes from the app — the owner's Reconnect asks Shopify,
  // carrying read_markets when the markets card's button is used (the server also keeps one the token already holds).
  async function startReconnect(withMarkets: boolean) {
    setBusy(withMarkets ? 'markets' : 'all')
    setError(false)
    try {
      const { consentUrl } = await shopifyInitiate(withMarkets ? { withMarkets: true } : undefined)
      window.location.href = consentUrl
    } catch {
      setError(true)
      setBusy(null)
    }
  }

  return (
    <>
      {(url || reconnect) && (
        <div data-testid="shopify-new-permissions" className="rounded-xl border border-line bg-elevated p-4 space-y-3">
          <div className="space-y-1">
            <h4 className="text-body font-semibold text-primary">{t('connections.shopify.newPermissions.title')}</h4>
            <p className="text-small text-muted">
              {t(url ? 'connections.shopify.newPermissions.body' : 'connections.shopify.newPermissions.reconnectBody')}
            </p>
          </div>
          {url ? (
            <a href={url} target="_blank" rel="noopener noreferrer"
               className="inline-flex items-center gap-1.5 text-small font-medium text-accent hover:underline">
              {t('connections.shopify.newPermissions.cta')}
              <ArrowUpRight size={14} />
            </a>
          ) : (
            <button type="button" className="btn btn-outline text-small" data-testid="shopify-new-permissions-reconnect"
              disabled={busy !== null} onClick={() => startReconnect(false)}>
              {t(busy === 'all' ? 'connections.shopify.newPermissions.reconnecting' : 'connections.shopify.newPermissions.reconnectCta')}
            </button>
          )}
        </div>
      )}
      {(marketsUrl || marketsReconnect) && (
        <div data-testid="shopify-markets-permission" className="rounded-xl border border-line bg-elevated p-4 space-y-3">
          <div className="space-y-1">
            <h4 className="text-body font-semibold text-primary">{t('connections.shopify.newPermissions.marketsTitle')}</h4>
            <p className="text-small text-muted">{t('connections.shopify.newPermissions.marketsBody')}</p>
          </div>
          {marketsUrl ? (
            <a href={marketsUrl} target="_blank" rel="noopener noreferrer" data-testid="shopify-markets-permission-link"
               className="inline-flex items-center gap-1.5 text-small font-medium text-accent hover:underline">
              {t('connections.shopify.newPermissions.marketsCta')}
              <ArrowUpRight size={14} />
            </a>
          ) : (
            <button type="button" className="btn btn-outline text-small" data-testid="shopify-markets-permission-reconnect"
              disabled={busy !== null} onClick={() => startReconnect(true)}>
              {t(busy === 'markets' ? 'connections.shopify.newPermissions.reconnecting' : 'connections.shopify.newPermissions.marketsReconnectCta')}
            </button>
          )}
        </div>
      )}
      {error && (
        <p className="text-small text-danger" role="alert" data-testid="shopify-new-permissions-error">
          {t('connections.shopify.newPermissions.reconnectError')}
        </p>
      )}
    </>
  )
}

// ── Selling online from Traced Main Warehouse (the shipping item) ───────────────
//
// Shown only once Part A has linked the Traced Main Warehouse to Shopify. L1b-2 (2026-11-16): Traced never adds the
// location to a delivery profile or a shipping rate — the item shows what Traced READ (TracedShippingReadiness, from
// the server) and, when the location isn't in the store's shipping yet, the owner's instruction + deep link + "Check
// again". When "Fulfill online orders" is off, it shows TurnBackOnItem (the one setting Traced turns back on).

// L1 (2026-11-12) — Traced's own location was found switched off in Shopify on a reconnect (read only). One click
// for the owner; everyone else is told to ask the owner. Takes no input — the server always targets the tenant's own
// Traced Main Warehouse.
function TurnBackOnItem({ onDone }: { onDone: () => void }) {
  const { t, i18n } = useTranslation()
  const isAr = i18n.language === 'ar'
  const isOwner = getRoleFromToken() === 'owner'
  const [busy, setBusy] = useState(false)
  const [errorMsg, setErrorMsg] = useState('')

  async function handle() {
    setErrorMsg('')
    setBusy(true)
    try {
      const r = await turnTracedLocationBackOn()
      if (r.onlineStatus !== 'on') {
        setErrorMsg(t('connections.shopify.tracedLocationOff.partial'))
      }
      onDone()
    } catch (err) {
      setErrorMsg(err instanceof TransferCommandError
        ? (isAr ? err.messageAr : err.messageEn)
        : t('connections.shopify.tracedLocationOff.error'))
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="pt-2 border-t border-line/40 space-y-2" data-testid="traced-location-off">
      <p className="text-small font-medium text-primary flex items-center gap-1.5">
        <AlertTriangle className="w-4 h-4 text-warning flex-shrink-0" aria-hidden="true" />
        {t('connections.shopify.tracedLocationOff.title')}
      </p>
      <p className="text-xs text-muted">{t('connections.shopify.tracedLocationOff.bodyOnline')}</p>
      {errorMsg && <p role="alert" className="text-xs text-danger">{errorMsg}</p>}
      {isOwner ? (
        <button
          type="button"
          onClick={handle}
          disabled={busy}
          className="btn btn-brand text-small"
          data-testid="turn-back-on-btn"
        >
          {busy ? t('connections.shopify.tracedLocationOff.turning') : t('connections.shopify.tracedLocationOff.button')}
        </button>
      ) : (
        <p className="text-xs text-muted" data-testid="turn-back-on-owner-only">
          {t('connections.shopify.tracedLocationOff.ownerOnly')}
        </p>
      )}
    </div>
  )
}

function FulfillmentActivationItem({
  importStatus, lastSyncAt, shopDomain,
}: {
  importStatus: string | null
  lastSyncAt: string | null
  shopDomain?: string | null
}) {
  const { t } = useTranslation()

  const [loading,   setLoading]   = useState(true)
  const [loadError, setLoadError] = useState(false)
  const [location,  setLocation]  = useState<LocationRow | null>(null)

  const load = useCallback(async () => {
    setLoadError(false)
    try {
      const locations = await listLocations()
      setLocation(locations.find(l => l.is_fulfillment) ?? null)
    } catch {
      setLocation(null)
      setLoadError(true)
    } finally {
      setLoading(false)
    }
  }, [])

  // Re-runs whenever the parent's import-status snapshot changes (ConnectionsTab polls
  // getConnections() while an import is in flight) — not mount-once. This is what makes
  // the card appear once Part A's async location-provisioning job actually finishes,
  // instead of forever reflecting whatever `listLocations()` returned at first mount.
  useEffect(() => { load() }, [load, importStatus, lastSyncAt])

  // A failed listLocations() must not look identical to "not ready yet" —
  // distinct state, with its own retry, checked before the "nothing to show" early return.
  if (loadError) {
    return (
      <div className="pt-2 border-t border-line/40 space-y-2" data-testid="fulfillment-activation-error">
        <p role="alert" className="text-xs text-danger">
          {t('connections.shopify.fulfillmentActivation.loadError')}
        </p>
        <button
          type="button"
          onClick={load}
          className="btn btn-outline text-small"
          data-testid="fulfillment-retry-btn"
        >
          {t('connections.shopify.fulfillmentActivation.retry')}
        </button>
      </div>
    )
  }

  // Nothing to show until Part A has linked the location.
  if (loading || !location || location.shopify_sync_status !== 'linked') return null

  // L1 — "Fulfill online orders" is off in Shopify: warn, the owner turns it back on (never silent).
  if (tracedLocationNeedsTurnBackOn(location)) return <TurnBackOnItem onDone={load} />

  const readiness = location.shopify_shipping_readiness
  const locationNumber = location.shopify_location_id?.replace(/^.*\//, '') ?? null

  // Not in the store's shipping yet: legacy → the General profile; market-driven → its shipping rates. The server's
  // readiness decides; the instruction only says what to do and links to it.
  if (readiness === 'add_to_shipping_rates' || readiness === 'activate_needed' || readiness === 'profile_removed') {
    return (
      <div className="pt-2 border-t border-line/40 space-y-2" data-testid="fulfillment-activation">
        <ShippingRatesInstruction shopDomain={shopDomain} locationNumber={locationNumber}
          profileNumber={location.shopify_delivery_profile_number}
          model={readiness === 'add_to_shipping_rates' ? location.shopify_shipping_model : 'legacy'}
          removed={readiness === 'profile_removed'}
          marketCheck={location.shopify_market_check ?? location.shopify_market_shipping_status}
          notAddedFor={location.shopify_market_shipping_missing}
          onConfirmed={load} onChecked={load} />
      </div>
    )
  }
  if (readiness === 'owner_confirmed') {
    return (
      <div className="pt-2 border-t border-line/40 space-y-2" data-testid="fulfillment-activation">
        <ShippingRatesConfirmed onChecked={load} />
      </div>
    )
  }

  // "live" ONLY when the server's readiness rule says 'ready' (never on unknown).
  return (
    <div className="pt-2 border-t border-line/40 space-y-2" data-testid="fulfillment-activation">
      <p className="text-small font-medium text-primary">
        {t('connections.shopify.fulfillmentActivation.title')}
      </p>
      {readiness === 'ready' ? (
        <>
          <p data-testid="fulfillment-activated" className="text-small text-success flex items-center gap-1.5">
            <span className="w-2 h-2 rounded-full bg-success flex-shrink-0" />
            {t('connections.shopify.fulfillmentActivation.live')}
          </p>
          <ShippingCoverage coveredBy={location.shopify_market_shipping_covered_by}
            notAddedFor={location.shopify_market_shipping_missing} />
        </>
      ) : (
        <>
          <p className="text-xs text-muted" data-testid="fulfillment-shipping-unknown">
            {t('tracedShipping.unknown')}
          </p>
          <ShippingCheckButton onChecked={load} />
        </>
      )}
    </div>
  )
}

// ── Shopify connection card ─────────────────────────────────────────────────────
//
// App Store requirement 2.3.1 (2026-12-03): no state of this card asks for a shop domain.
//   - A store the account is bound to (disconnected / needs_reauth / error): one button reconnects THAT store through
//     OAuth — /oauth/initiate reads the shop on the server (nothing is sent).
//   - No store (or a review tenant, whose old disconnected rows /connections never returns): "Install from the
//     Shopify App Store" (appStoreListingUrl); Shopify opens Traced inside the admin and the embedded onboarding
//     links the store to this account. The custom-app wizard and "Find your store" were removed.
// The state is derived from `shopify` on every prop update; a disconnect calls `reload()` (the parent's re-fetch).

export default function ShopifyConnectionCard({
  shopify, oauthAvailable, appStoreListingUrl, reload,
}: {
  shopify: ConnectionsStatus['shopify']
  oauthAvailable: boolean
  appStoreListingUrl: string | null
  reload: () => Promise<void>
}) {
  const { t, i18n } = useTranslation()
  const isAr = i18n.language === 'ar'

  // Reconnect (a linked, disconnected shop): no input — one button that runs initiate on that shop.
  const [reconnecting, setReconnecting] = useState(false)
  const [reconnectError, setReconnectError] = useState<{ notFound: true } | { text: string } | null>(null)

  const [upgrading, setUpgrading] = useState(false)
  const [upgradeError, setUpgradeError] = useState('')

  const [disconnecting, setDisconnecting] = useState(false)
  const [disconnectError, setDisconnectError] = useState('')

  const [attentionReconnecting, setAttentionReconnecting] = useState(false)
  const [attentionError, setAttentionError] = useState('')

  // A failed Shopify connect lands back here as ?shopify_error=CODE. Captured once on
  // mount, then stripped from the URL (replace, so Back/refresh don't re-show it).
  const [searchParams, setSearchParams] = useSearchParams()
  const [callbackError, setCallbackError] = useState<string | null>(() => searchParams.get('shopify_error'))
  useEffect(() => {
    if (!searchParams.has('shopify_error')) return
    setSearchParams(prev => {
      const next = new URLSearchParams(prev)
      next.delete('shopify_error')
      return next
    }, { replace: true })
  }, [searchParams, setSearchParams])

  const uiState: UiState = deriveUiState(shopify)

  // Shop binding rule (ShopifySameShopGuard): a tenant whose store is disconnected can only reconnect that same shop —
  // /connections returns its domain (never for a review tenant: its disconnected rows are hidden), shown as a notice.
  const linkedShop = !shopify.connected && shopify.status === 'disconnected' ? shopify.shopDomain : null

  // The app-wide upgrade notice links here with ?focus=upgrade: bring the upgrade banner into view and mark it.
  const focusUpgrade = searchParams.get('focus') === 'upgrade'
  const upgradeBannerRef = useCallback((el: HTMLDivElement | null) => {
    if (el && focusUpgrade) el.scrollIntoView?.({ behavior: 'smooth', block: 'center' })
  }, [focusUpgrade])
  // Reconnect the linked shop through the official app: /oauth/initiate reads the bound shop on the server and runs the
  // store check (only a clear not-found — the store was deleted — comes back as STORE_NOT_FOUND).
  async function handleReconnect() {
    if (!linkedShop) return
    setReconnectError(null)
    setReconnecting(true)
    try {
      const res = await shopifyInitiate()
      window.location.href = res.consentUrl
    } catch (err) {
      setReconnectError(err instanceof TransferCommandError && err.code === 'STORE_NOT_FOUND'
        ? { notFound: true }
        : { text: connectErrorMessage(err, isAr, t('connections.shopify.error')) })
      setReconnecting(false)
    }
  }

  async function handleOAuthConnect(onError: (msg: string) => void, endLoading: () => void) {
    try {
      const res = await shopifyInitiate()
      window.location.href = res.consentUrl
    } catch (err) {
      onError(connectErrorMessage(err, isAr, t('connections.shopify.error')))
      endLoading()
    }
  }

  async function handleUpgrade() {
    if (!shopify.shopDomain) return
    setUpgradeError('')
    setUpgrading(true)
    await handleOAuthConnect(setUpgradeError, () => setUpgrading(false))
  }

  // Every store needing attention reconnects through the official app — a custom-app store with it upgrades to OAuth
  // (Build C: same row, same tenant). The custom-app credential form is gone (App Store 2.3.1).
  async function handleAttentionReconnect() {
    if (!shopify.shopDomain) return
    setAttentionError('')
    setAttentionReconnecting(true)
    await handleOAuthConnect(setAttentionError, () => setAttentionReconnecting(false))
  }

  async function handleDisconnect() {
    if (!shopify.storeId) return
    if (!window.confirm(t('connections.shopify.disconnectConfirm', { shop: shopify.shopDomain }))) return
    setDisconnectError('')
    setDisconnecting(true)
    try {
      await shopifyDisconnect(shopify.storeId)
      await reload()
    } catch {
      setDisconnectError(t('connections.shopify.disconnectError'))
    } finally {
      setDisconnecting(false)
    }
  }

  const statusPillTone = uiState === 'attention' ? 'warning' : uiState.startsWith('connected') ? 'success' : 'neutral'
  const statusPillLabel =
    uiState === 'attention' ? t('connections.shopify.actionNeeded')
    : uiState.startsWith('connected') ? t('connections.shopify.connected')
    : t('connections.shopify.disconnected')

  return (
    <div className="card p-5 space-y-4">
      <div className="flex items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <ShopifyLogo />
          <h2 className="text-h3 text-primary">{t('connections.shopify.title')}</h2>
        </div>
        <Badge tone={statusPillTone} label={statusPillLabel} />
      </div>

      {callbackError !== null && (
        <div role="alert" className="flex items-start gap-3 rounded-xl border border-warning/25 bg-warning/10 p-3">
          <AlertTriangle size={18} className="text-warning flex-shrink-0 mt-0.5" />
          <p className="text-small text-primary flex-1">{t(callbackErrorKey(callbackError))}</p>
          <button
            type="button"
            onClick={() => setCallbackError(null)}
            aria-label={t('connections.shopify.callbackError.dismiss')}
            className="text-muted hover:text-primary flex-shrink-0"
          >
            <X size={16} />
          </button>
        </div>
      )}

      {uiState === 'disconnected' && (
        <div className="space-y-3">
          {linkedShop ? (
            <>
              <p className="text-small text-muted rounded-xl border border-line bg-elevated px-4 py-3" data-testid="shopify-linked-shop">
                {t('connections.shopify.linkedShop', { shop: linkedShop })}
              </p>
              <div className="space-y-2" data-testid="shopify-reconnect">
                <span className="inline-block text-xs font-semibold text-brand bg-brand/10 rounded-full px-2.5 py-0.5">
                  {t('connections.shopify.reviewer.badge')}
                </span>
                <h4 className="text-body-lg font-semibold text-primary">{t('connections.shopify.reviewer.title')}</h4>
                <p className="text-small text-muted">{t('connections.shopify.reviewer.body')}</p>
                {reconnectError && ('notFound' in reconnectError
                  ? <StoreNotFoundAlert shop={linkedShop} />
                  : <ErrorAlert title={reconnectError.text} />)}
                <Button variant="primary" className="w-full" onClick={() => void handleReconnect()} loading={reconnecting}>
                  {reconnecting ? t('connections.shopify.connecting') : t('connections.shopify.reviewer.cta')}
                </Button>
              </div>
            </>
          ) : (
            <div className="space-y-2">
              <h4 className="text-body-lg font-semibold text-primary">{t('connections.shopify.install.title')}</h4>
              <InstallFromShopify listingUrl={appStoreListingUrl} />
            </div>
          )}
        </div>
      )}

      {(uiState === 'connected-ea' || uiState === 'connected-official') && (
        <div className="space-y-4">
          <div className="flex items-center gap-3">
            <span className="w-9 h-9 rounded-full bg-success text-white flex items-center justify-center flex-shrink-0">
              <Check size={18} strokeWidth={2.5} />
            </span>
            <div className="flex-1 min-w-0">
              <strong className="block text-body font-semibold text-primary">{t('connections.shopify.connectedPanel.title')}</strong>
              <span className="block text-small text-muted" dir="ltr">{shopify.shopDomain}</span>
            </div>
            <Badge
              tone={uiState === 'connected-official' ? 'success' : 'warning'}
              label={uiState === 'connected-official'
                ? t('connections.shopify.connectedPanel.badgeOfficial')
                : t('connections.shopify.connectedPanel.badgeEa')}
            />
          </div>

          <div className="flex gap-6 py-3 border-y border-line text-small">
            <div>
              <div className="text-xs text-muted">{t('connections.shopify.lastSync')}</div>
              <div className="text-primary font-medium mt-0.5">
                {shopify.lastSyncAt ? new Date(shopify.lastSyncAt).toLocaleString() : t('connections.never')}
              </div>
            </div>
            {shopify.importStatus && (
              <div>
                <div className="text-xs text-muted">{t('connections.shopify.importStatus')}</div>
                <div className="text-primary font-medium mt-0.5">{shopify.importStatus}</div>
              </div>
            )}
          </div>

          <NewPermissionsNotice shopify={shopify} />

          <LocationStateNotice shopify={shopify} reload={reload} />

          <FulfillmentActivationItem
            importStatus={shopify.importStatus}
            lastSyncAt={shopify.lastSyncAt}
            shopDomain={shopify.shopDomain}
          />

          {uiState === 'connected-ea' && oauthAvailable && (
            <div
              ref={upgradeBannerRef}
              data-testid="shopify-card-upgrade-banner"
              data-highlighted={focusUpgrade ? 'true' : undefined}
              className={cn('rounded-xl border border-brand/20 bg-brand/5 p-4 space-y-2',
                focusUpgrade && 'ring-2 ring-warning ring-offset-2 ring-offset-bg')}
            >
              <h4 className="text-body font-semibold text-primary">{t('connections.shopify.connectedPanel.upgradeBanner.title')}</h4>
              <p className="text-small text-muted">{t('connections.shopify.connectedPanel.upgradeBanner.body')}</p>
              {upgradeError && (
                <p role="alert" className="text-small text-danger">{upgradeError}</p>
              )}
              <Button variant="primary" size="sm" onClick={handleUpgrade} disabled={upgrading}>
                {upgrading ? t('connections.shopify.connecting') : t('connections.shopify.connectedPanel.upgradeBanner.cta')}
              </Button>
            </div>
          )}

          <div className="pt-1 space-y-2">
            {disconnectError && (
              <p role="alert" className="text-xs text-danger">{disconnectError}</p>
            )}
            <button
              type="button"
              onClick={handleDisconnect}
              disabled={disconnecting || !shopify.storeId}
              className="text-small text-muted hover:text-danger font-medium"
              data-testid="shopify-disconnect-btn"
            >
              {disconnecting ? t('connections.shopify.disconnecting') : t('connections.shopify.disconnectBtn')}
            </button>
          </div>
        </div>
      )}

      {uiState === 'attention' && (
        <div className="space-y-4">
          <div className="flex items-start gap-3">
            <span className="w-9 h-9 rounded-xl bg-warning/10 text-warning flex items-center justify-center flex-shrink-0">
              <AlertTriangle size={18} />
            </span>
            <div>
              <h3 className="text-h4 text-primary">{t('connections.shopify.attention.title')}</h3>
              <p className="text-small text-muted mt-0.5">{t('connections.shopify.attention.body')}</p>
            </div>
          </div>
          {attentionError && (
            <p role="alert" className="text-small text-danger">{attentionError}</p>
          )}
          <Button variant="primary" onClick={handleAttentionReconnect} disabled={attentionReconnecting}>
            {attentionReconnecting ? t('connections.shopify.connecting') : t('connections.shopify.attention.cta')}
          </Button>
        </div>
      )}
    </div>
  )
}
