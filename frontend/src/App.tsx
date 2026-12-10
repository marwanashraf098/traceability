import { BrowserRouter, Routes, Route, Navigate, useLocation, useParams } from 'react-router-dom'
import { useState, useEffect, useRef, lazy, Suspense } from 'react'
import { getAccessToken, setAccessToken, clearAccessToken } from './auth'
import { getRoleFromToken, getJwtExpiry, refreshAccessToken } from './api'
import { ToastProvider } from './components/ui'
import Layout from './components/Layout'
import { StationProvider, useStation } from './components/StationProvider'
import StationGate from './components/StationGate'
import { PhoneScanProvider } from './phone/PhoneScanProvider'
import FreeGateHost from './components/freegate/FreeGateHost'
import { loadCapabilities } from './capabilities'
import PhoneControl from './phone/PhoneControl'
// StyleGuide is DEV-only — lazy import ensures Rollup dead-code-eliminates
// the entire module when import.meta.env.DEV === false (production build).
const StyleGuide = import.meta.env.DEV
  ? lazy(() => import('./pages/StyleGuide'))
  : null
import Login from './pages/Login'
// S6 phone as scanner — the phone's page (public, no login). Lazy so @zxing/* stays in its own
// chunk, never in the main bundle.
const ScanPairPage = lazy(() => import('./pages/scanpair/ScanPairPage'))
// Bazar POS B6 — the phone screens use the camera reader (@zxing): lazy, like ScanPairPage, so it stays out of the
// main bundle. The desktop setup screens are lazy too (only bazar tenants ever open them).
const BazarEvents     = lazy(() => import('./pages/bazar/BazarEvents'))
const BazarNewEvent   = lazy(() => import('./pages/bazar/BazarNewEvent'))
// Customer details on request: find / export / delete one bazar customer's name and phone (owner / manager).
const BazarCustomerDetails = lazy(() => import('./pages/bazar/BazarCustomerDetails'))
// Bazar B9b — the guided bazar setup for new bazar signups (only while GET /bazar-setup says it's on).
const BazarSetupWizard = lazy(() => import('./pages/bazar/setup/BazarSetupWizard'))
const BazarEventPage  = lazy(() => import('./pages/bazar/BazarEventPage'))
const BazarScanOut    = lazy(() => import('./pages/bazar/BazarScanOut'))
const BazarAddPieces  = lazy(() => import('./pages/bazar/BazarAddPieces'))
// Bazar R3: Close the day and End event as pages on the computer (in-shell). The phone keeps /close and /end.
const BazarCloseDayPage = lazy(() => import('./pages/bazar/r3/CloseDayPage'))
const BazarEndEventPage = lazy(() => import('./pages/bazar/r3/EndEventPage'))
const BazarPhoneHome  = lazy(() => import('./pages/bazar/phone/BazarPhoneHome'))
const BazarSell       = lazy(() => import('./pages/bazar/phone/BazarSell'))
const BazarReturn     = lazy(() => import('./pages/bazar/phone/BazarReturn'))
const BazarExchange   = lazy(() => import('./pages/bazar/phone/BazarExchange'))
const BazarCloseDay   = lazy(() => import('./pages/bazar/phone/BazarCloseDay'))
const BazarEndEvent   = lazy(() => import('./pages/bazar/phone/BazarEndEvent'))
const BazarReportPage = lazy(() => import('./pages/bazar/BazarReport'))
const BazarJoin       = lazy(() => import('./pages/bazar/phone/BazarJoin'))
const BazarInviteExpired = lazy(() => import('./pages/bazar/phone/BazarJoin').then(m => ({ default: m.BazarInviteExpired })))
const BazarInvite = lazy(() => import('./pages/bazar/phone/BazarInvite'))
// Analytics (behind VITE_ANALYTICS_ENABLED) — lazy, so its pages and charts are their own chunk.
const AnalyticsRoute = lazy(() => import('./pages/analytics/AnalyticsRoute'))
import { analyticsEnabled } from './analytics/flag'
import Signup from './pages/Signup'
import DemoLanding from './pages/DemoLanding'
import { DEMO_SESSION_MARKER, DEMO_ACCESS_TOKEN_KEY } from './demoConstants'
import ForgotPassword from './pages/ForgotPassword'
import ResetPassword from './pages/ResetPassword'
import Overview from './pages/Overview'
import Orders from './pages/Orders'
import { ReceivingRoute } from './pages/receiving/GuidedReceiving'
import HelpCenter from './pages/help/HelpCenter'
import HelpArticle from './pages/help/HelpArticle'
import { isWorkerArticle } from './help/helpRegistry'
import FulfillRoute from './pages/fulfill/FulfillRoute'
import GatherList from './pages/GatherList'
import StockTake from './pages/StockTake'
import StockTakeScan from './pages/StockTakeScan'
import TagStockScan from './pages/TagStockScan'
import FactoryReceivingScan from './pages/receiving/FactoryReceivingScan'
import TagStockSummary from './pages/TagStockSummary'
import ScanProbe from './pages/ScanProbe'
import StockTakeReview from './pages/StockTakeReview'
import Transfers from './pages/Transfers'
import TransferScanOut from './pages/TransferScanOut'
import TransferDetail from './pages/TransferDetail'
import TransferReconcile from './pages/TransferReconcile'
import LookupPage from './pages/Lookup'
import PutAway from './pages/putaway/PutAway'
import PutAwayScan from './pages/putaway/PutAwayScan'
import PutAwayListPage from './pages/putaway/PutAwayListPage'
import PlaceCountScan from './pages/placecount/PlaceCountScan'
import MoveBoxScan from './pages/putaway/MoveBoxScan'
import Returns from './pages/Returns'
import ExceptionsPage from './pages/Exceptions'
import ExchangeMapping from './pages/exchanges/ExchangeMapping'
import ExchangesRefunds from './pages/ExchangesRefunds'
import SettingsPage from './pages/settings/SettingsPage'
import BillingReturn from './pages/billing/BillingReturn'
import Inventory from './pages/Inventory'
import PickupSessions from './pages/PickupSessions'
import WorkerHome from './pages/WorkerHome'
import Privacy from './pages/Privacy'
import Terms from './pages/Terms'
import Refund from './pages/Refund'
import Contact from './pages/Contact'
import ConnectShopify from './pages/connect/ConnectShopify'
import { SetupGate, OnboardingRoute } from './components/SetupGate'
import { SetupBazarPage, SetupCourierPage, SetupReadyPage } from './pages/onboarding/SetupIntro'

type AuthRefreshState = 'loading' | 'authenticated' | 'unauthenticated'

/**
 * Shared by RequireAuth and RootRoute — one refresh attempt per fresh load. On page
 * reload the in-memory access token is gone, so we call POST /api/v1/auth/refresh —
 * the browser sends the traced_refresh httpOnly cookie automatically. If the cookie
 * is valid we get a new access token and proceed; if not (expired, revoked, or
 * absent) callers treat 'unauthenticated' as their logged-out case.
 *
 * Fast path: if the access token is already in memory (in-session navigation) we skip
 * the refresh call entirely — no spinner, no extra RTT.
 *
 * FIX 2 (FR-DEMO): a demo session has no cookie at all (by design — DemoLanding.tsx),
 * so a hard refresh would otherwise ALWAYS fall through to the cookie-based refresh
 * above, 401, and bounce to /demo?expired=1 even when the 90-minute demo token is
 * still perfectly valid. Before falling back to 'loading' (real-user path, unchanged),
 * check for a demo token stashed in sessionStorage (set only by DemoLanding's own
 * onSuccess — a real login NEVER writes this key, so this is a pure no-op for every
 * real user) and rehydrate it into memory if its `exp` claim is still in the future.
 * If it's expired, remove ONLY the token key — NOT the DEMO_SESSION_MARKER, which is
 * what drives the existing /demo?expired=1 redirect below; clearing it here would
 * silently send an expired demo visitor to the bare /login form instead.
 */
function useAuthRefresh(): AuthRefreshState {
  const { exitStationMode } = useStation()
  // Set (during the state initializer below, which runs before this ref's owning
  // effect) when a stashed demo token is found but already expired — read by the
  // effect right after, since calling a DIFFERENT component's state setter
  // (exitStationMode, from StationProvider) during THIS component's render is not
  // safe, but doing so from an effect after commit always is.
  const expiredDemoRef = useRef(false)

  const [state, setState] = useState<AuthRefreshState>(() => {
    if (getAccessToken() === null) {
      const demoToken = sessionStorage.getItem(DEMO_ACCESS_TOKEN_KEY)
      if (demoToken) {
        const exp = getJwtExpiry(demoToken)
        if (exp !== null && exp * 1000 > Date.now()) {
          setAccessToken(demoToken)
        } else {
          sessionStorage.removeItem(DEMO_ACCESS_TOKEN_KEY)
          expiredDemoRef.current = true
        }
      }
    }
    return getAccessToken() !== null ? 'authenticated' : 'loading'
  })

  useEffect(() => {
    // FIX 3(b): an expired demo token found above means this device's demo session
    // just ended — clear any stationMode trap left over from it so the /demo?expired=1
    // redirect below doesn't hand the visitor a fresh demo session that's immediately
    // stuck in the station gate. Only ever fires when a demo token was actually
    // present, so this never touches a real worker/owner's stationMode.
    if (expiredDemoRef.current) {
      exitStationMode()
      expiredDemoRef.current = false
    }
  }, [exitStationMode])

  useEffect(() => {
    if (state !== 'loading') return
    // The same shared refresh request()'s 401 path and the relay stream use (api.ts
    // refreshAccessToken): concurrent callers on this page join ONE /auth/refresh, so a reload
    // never rotates the cookie twice and loses the race to its own second call.
    refreshAccessToken()
      .then(token => {
        if (token) { setAccessToken(token); setState('authenticated') }
        else setState('unauthenticated')
      })
      .catch(() => setState('unauthenticated'))
  }, []) // eslint-disable-line react-hooks/exhaustive-deps

  return state
}

function AuthLoadingSpinner() {
  return (
    <div className="min-h-screen bg-base flex items-center justify-center">
      <div className="w-8 h-8 rounded-full border-2 border-brand/30 border-t-brand animate-spin" />
    </div>
  )
}

export function RequireAuth({ children }: { children: React.ReactNode }) {
  const state = useAuthRefresh()
  const { stationMode, currentWorker } = useStation()
  const location = useLocation()

  if (state === 'loading') {
    return <AuthLoadingSpinner />
  }
  if (state === 'unauthenticated') {
    clearAccessToken()
    // A lost DEMO session (no cookie by design — see DemoLanding.tsx) is not a real
    // logout: bouncing a never-signed-up visitor to the bare /login form is a dead
    // end. The marker is set only by a successful /demo/start and cleared on
    // reaching /demo?expired=1 or on a real login (see Login.tsx), so this never
    // catches an actual account holder.
    if (sessionStorage.getItem(DEMO_SESSION_MARKER) === '1') {
      return <Navigate to="/demo?expired=1" replace />
    }
    // Review mode S7 (fix A): come back here after signing in — e.g. the embedded app's
    // "Open Traced" deep link to /settings?tab=connections&shop=… (Login checks it's ours).
    return <Navigate to="/login" replace state={{ from: location.pathname + location.search }} />
  }
  // Worker Station Gate (Phase C): every fresh open (reload/reboot resets
  // currentWorker to null, in-memory only) lands on the gate whenever the
  // device is in station mode — never a silent fallback to whoever's access
  // token /auth/refresh happened to restore.
  if (stationMode && !currentWorker) {
    return <StationGate />
  }
  // Phone as scanner: PhoneControl (renders nothing) tells PhoneScanProvider a signed-in page is
  // showing — full-screen scan screens included. The visible controls live in the scan screens'
  // headers (PhoneScanButton) and Layout's top bar (PhoneTopbarIcon, only while paired).
  // Free plan gate: while the store is gated the signed-in app is replaced by the full-screen gate (server: 423).
  return <><FreeGateHost>{children}</FreeGateHost><PhoneControl /></>
}

/**
 * Root path "/". Marketing/landing content now lives standalone at
 * tracedtech.com — a logged-out visitor here is sent to /login. A logged-in
 * device (valid traced_refresh cookie) is forwarded into the app instead —
 * a warehouse tablet reopening the bare domain should never see a login form
 * it has to click through. Reuses the same one-shot /auth/refresh probe as
 * RequireAuth (no new auth mechanism) and the same stationMode/role routing
 * RequireAuth + OwnerOnlyRoute/WorkerOnlyRoute use elsewhere, so a fresh open
 * lands on the same screen App already sends that user to post-login.
 */
export function RootRoute() {
  const state = useAuthRefresh()
  const { stationMode, currentWorker } = useStation()
  // Bazar POS B6: a live bazar the caller may sell at opens first (GET /me bazarLive). undefined = not known yet.
  // Never on a station tablet — station mode keeps its own routing.
  const [bazarHome, setBazarHome] = useState<string | null | undefined>(undefined)
  useEffect(() => {
    if (state !== 'authenticated' || stationMode) return
    let cancelled = false
    loadCapabilities().then(c => {
      if (!cancelled) setBazarHome(c.bazarLive ? `/bazar/${encodeURIComponent(c.bazarLive.eventId)}/home` : null)
    })
    return () => { cancelled = true }
  }, [state, stationMode])

  if (state === 'loading') {
    return <AuthLoadingSpinner />
  }
  if (state === 'unauthenticated') {
    // Same demo-session redirect as RequireAuth above — see that branch's comment.
    if (sessionStorage.getItem(DEMO_SESSION_MARKER) === '1') {
      return <Navigate to="/demo?expired=1" replace />
    }
    return <Navigate to="/login" replace />
  }
  // Same precedence as RequireAuth: station-mode gate wins over role routing.
  if (stationMode && !currentWorker) {
    return <Navigate to="/overview" replace />
  }
  if (!stationMode) {
    if (bazarHome === undefined) return <AuthLoadingSpinner />
    if (bazarHome) return <Navigate to={bazarHome} replace />
  }
  if (getRoleFromToken() === 'worker') {
    return <Navigate to="/worker-home" replace />
  }
  return <Navigate to="/overview" replace />
}

/**
 * Guards the owner/manager-only screens (Overview, Orders, Inventory, Receiving,
 * Stock Take, Transfers, Exceptions, Settings — the same set hidden from the
 * worker sidebar nav in Layout.tsx). A worker who reaches one of these routes
 * (typed URL, stale bookmark, kiosk default) is redirected to /worker-home
 * instead of rendering a screen whose API calls will 403.
 */
export function OwnerOnlyRoute({ children }: { children: React.ReactNode }) {
  if (getRoleFromToken() === 'worker') {
    return <Navigate to="/worker-home" replace />
  }
  // Onboarding gate (V186): after the worker redirect, outside the screen's Layout.
  return <SetupGate>{children}</SetupGate>
}

/**
 * Owners only — managers AND workers are sent away (Analytics: every endpoint is OWNER-only, so a
 * manager would only see 403s). OwnerOnlyRoute above stays as it is: it admits managers.
 */
export function StrictOwnerRoute({ children }: { children: React.ReactNode }) {
  const role = getRoleFromToken()
  if (role === 'worker') return <Navigate to="/worker-home" replace />
  if (role !== 'owner') return <Navigate to="/overview" replace />
  return <SetupGate>{children}</SetupGate>
}

/** The help center — owners / managers (a worker is sent to /worker-home). */
export function HelpCenterRoute() {
  return <OwnerOnlyRoute><Layout><HelpCenter /></Layout></OwnerOnlyRoute>
}

/**
 * One help article. Owners / managers: every article. A worker: only the WORKER_ARTICLES (the bazar seller's guide);
 * any other article sends them to /worker-home, like the help center itself.
 */
export function HelpArticleRoute() {
  const { id = '' } = useParams()
  if (getRoleFromToken() === 'worker' && isWorkerArticle(id)) return <Layout><HelpArticle /></Layout>
  return <OwnerOnlyRoute><Layout><HelpArticle /></Layout></OwnerOnlyRoute>
}

/** /worker-home is worker-only — owner/manager land on /overview instead. */
export function WorkerOnlyRoute({ children }: { children: React.ReactNode }) {
  const role = getRoleFromToken()
  if (role === 'owner' || role === 'manager') {
    return <Navigate to="/overview" replace />
  }
  return <>{children}</>
}

export default function App() {
  return (
    // StationProvider sits ABOVE the router so currentWorker survives route
    // navigation between worker screens — only a true reload resets it.
    <StationProvider>
    {/* Q1: the tablet's phone scanner (pairing, the one relay stream, the target stack) —
        also above the router, so a pairing and its stream survive navigation. */}
    <PhoneScanProvider>
    <BrowserRouter>
      <ToastProvider>
      <Routes>
        <Route path="/"        element={<RootRoute />} />
        <Route path="/privacy" element={<Privacy />} />
        <Route path="/terms"   element={<Terms />} />
        <Route path="/refund"  element={<Refund />} />
        <Route path="/contact" element={<Contact />} />
        <Route path="/login"   element={<Login />} />
        {/* S6 phone as scanner — opened from the tablet's QR; outside RequireAuth and Layout. */}
        <Route path="/scan/:pairCode" element={<Suspense fallback={null}><ScanPairPage /></Suspense>} />
        <Route path="/signup" element={<Signup />} />
        <Route path="/demo"   element={<DemoLanding />} />
        <Route path="/forgot-password" element={<ForgotPassword />} />
        <Route path="/reset-password"  element={<ResetPassword />} />
        <Route
          path="/overview"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><Overview /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/orders"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><Orders /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        {/* /orders/:id (OrderDetail.tsx) intentionally unrouted — Orders fix pass:
            order-number link + row click both open OrderDrawer instead. OrderDetail.tsx
            is left in place (not deleted) since OrderDrawer still imports ShipmentCard/
            groupHistory/toRawDisplay from it. */}
        <Route
          path="/exchanges/:id"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><ExchangeMapping /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        {/* FR-EXCHANGE Step 4c — additive to /exchanges/:id above, never replaces it. */}
        <Route
          path="/exchanges"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><ExchangesRefunds /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        {/* Absorbed into /inventory Tab 1 (Stock by location) — Phase B consolidation. */}
        <Route path="/catalog" element={<Navigate to="/inventory" replace />} />
        <Route
          path="/receiving"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                {/* O4: ?guided=1 → the guided first receiving (full-screen), else the normal page in Layout. */}
                <ReceivingRoute />
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/fulfill"
          element={
            <RequireAuth>
              <SetupGate><FulfillRoute /></SetupGate>
            </RequireAuth>
          }
        />
        <Route
          path="/fulfill/gather"
          element={
            <RequireAuth>
              <SetupGate><GatherList /></SetupGate>
            </RequireAuth>
          }
        />
        <Route
          path="/stock-take"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><StockTake /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        {/* Flexible labeling — Tag stock lives in Inventory → Untagged (UI pass 2026-10-25); the old list URL
            redirects there. The scan loop (full-screen) and the session summary keep their routes. */}
        <Route path="/tag-stock" element={<Navigate to="/inventory?tab=untagged" replace />} />
        {/* Flexible labeling slice 6b — factory receiving's scan loop: full-screen (not Layout-wrapped). */}
        <Route
          path="/receiving/:id/scan"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <FactoryReceivingScan />
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/tag-stock/:id/scan"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <TagStockScan />
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/tag-stock/:id/summary"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><TagStockSummary /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        {/* S2 scanner probe — owner / manager diagnostic, full-screen, not in the sidebar. */}
        <Route
          path="/scan-probe"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <ScanProbe />
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        {/* NOT Layout-wrapped — full-screen, per the /fulfill precedent */}
        <Route
          path="/stock-take/:id/scan"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <StockTakeScan />
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/stock-take/:id/review"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><StockTakeReview /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/transfers"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><Transfers /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        {/* NOT Layout-wrapped — full-screen, per the /stock-take/:id/scan precedent */}
        <Route
          path="/transfers/:id/scan-out"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <TransferScanOut />
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/transfers/:id"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><TransferDetail /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/transfers/:id/reconcile"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><TransferReconcile /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/lookup"
          element={
            <RequireAuth>
              <SetupGate><Layout><LookupPage /></Layout></SetupGate>
            </RequireAuth>
          }
        />
        {/* Warehouse places S2 — Put away, every role (the API answers 404 without places; the page then leaves).
            The waiting list is in-shell; the scan loop is full-screen (not Layout-wrapped). */}
        <Route
          path="/put-away"
          element={
            <RequireAuth>
              <SetupGate><Layout><PutAway /></Layout></SetupGate>
            </RequireAuth>
          }
        />
        <Route
          path="/put-away/:id/scan"
          element={
            <RequireAuth>
              <SetupGate><PutAwayScan /></SetupGate>
            </RequireAuth>
          }
        />
        {/* Warehouse places S5 — Put away › Move a box: an active scan loop, full-screen. Before /put-away/:id/scan
            in reading order only; the paths don't overlap. */}
        <Route
          path="/put-away/move-box"
          element={
            <RequireAuth>
              <SetupGate><MoveBoxScan /></SetupGate>
            </RequireAuth>
          }
        />
        {/* Warehouse places S5 — counting one place: an active scan loop, full-screen (not Layout-wrapped). */}
        <Route
          path="/place-counts/:id"
          element={
            <RequireAuth>
              <SetupGate><PlaceCountScan /></SetupGate>
            </RequireAuth>
          }
        />
        {/* Warehouse places S4 — a put-away list (receipt / Tag stock / return session / transfer). A printable
            sheet like /fulfill/gather: not Layout-wrapped, its own Back. */}
        <Route
          path="/put-away/list/:source/:sourceId"
          element={
            <RequireAuth>
              <SetupGate><PutAwayListPage /></SetupGate>
            </RequireAuth>
          }
        />
        {/* NOT Layout-wrapped — full-screen open session, per the /fulfill precedent.
            Returns applies <Layout> internally around its landing (list) view only. */}
        <Route
          path="/returns"
          element={
            <RequireAuth>
              <SetupGate><Returns /></SetupGate>
            </RequireAuth>
          }
        />
        {/* Shown as "Alerts" since the sidebar reorg; /alerts is an alias with the same guards. */}
        <Route
          path="/exceptions"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><ExceptionsPage /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/alerts"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><ExceptionsPage /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/inventory"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><Inventory /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        <Route
          path="/pickups"
          element={
            <RequireAuth>
              <SetupGate><Layout><PickupSessions /></Layout></SetupGate>
            </RequireAuth>
          }
        />
        <Route
          path="/worker-home"
          element={
            <RequireAuth>
              <WorkerOnlyRoute>
                <Layout><WorkerHome /></Layout>
              </WorkerOnlyRoute>
            </RequireAuth>
          }
        />
        {/* Onboarding O6 — the help center (owner / manager; workers' "?" only replay tours). A worker may open
            only the WORKER_ARTICLES (the bazar seller's guide). */}
        <Route path="/help" element={<RequireAuth><HelpCenterRoute /></RequireAuth>} />
        <Route path="/help/:id" element={<RequireAuth><HelpArticleRoute /></RequireAuth>} />
        {/* Kashier S4 — back from Kashier's hosted payment page. The query was stripped before React started
            (billingReturnStrip, main.tsx); the page asks the server what happened. Owners only. */}
        <Route path="/billing/return" element={<RequireAuth><StrictOwnerRoute><Layout><BillingReturn /></Layout></StrictOwnerRoute></RequireAuth>} />
        <Route
          path="/settings"
          element={
            <RequireAuth>
              <OwnerOnlyRoute>
                <Layout><SettingsPage /></Layout>
              </OwnerOnlyRoute>
            </RequireAuth>
          }
        />
        {analyticsEnabled() && (
          <>
            <Route path="/analytics" element={<Navigate to="/analytics/summary" replace />} />
            <Route
              path="/analytics/:page"
              element={
                <RequireAuth>
                  <StrictOwnerRoute>
                    <Layout><Suspense fallback={null}><AnalyticsRoute /></Suspense></Layout>
                  </StrictOwnerRoute>
                </RequireAuth>
              }
            />
          </>
        )}
        {/* Absorbed into /settings — Settings consolidation. Old direct links keep resolving. */}
        {/* Build D: confirm a pending link from the embedded app ("I already have a Traced account").
            Any signed-in user reaches it; the API answers 403 to a non-owner and the page says so. */}
        <Route path="/connect/shopify" element={<RequireAuth><ConnectShopify /></RequireAuth>} />
        <Route path="/connections" element={<Navigate to="/settings?tab=connections" replace />} />
        <Route path="/users"       element={<Navigate to="/settings?tab=users" replace />} />
        <Route path="/locations"   element={<Navigate to="/settings?tab=locations" replace />} />
        {/* Onboarding gate (V186): the gate itself while setup isn't done (OwnerOnlyRoute's SetupGate);
            afterwards the warehouse-address form for the soft banner, else Overview. */}
        <Route path="/onboarding" element={<RequireAuth><OwnerOnlyRoute><OnboardingRoute /></OwnerOnlyRoute></RequireAuth>} />
        {/* Onboarding O2 — the setup intro after the gate (Flow-3 courier, Flow-4 "You're connected"). Deliberately
            OUTSIDE SetupGate so it can never lock anyone in; owner only, decided by GET /me setupIntro. */}
        <Route path="/setup/courier" element={<RequireAuth><SetupCourierPage /></RequireAuth>} />
        <Route path="/setup/ready"   element={<RequireAuth><SetupReadyPage /></RequireAuth>} />
        <Route path="/setup/bazar"   element={<RequireAuth><SetupBazarPage /></RequireAuth>} />
        {/* Absorbed into /inventory Tab 3 (Movement ledger) — Phase B consolidation. */}
        <Route path="/shopify-inventory" element={<Navigate to="/inventory" replace />} />
        {import.meta.env.DEV && StyleGuide && (
          <Route path="/_styleguide" element={<Suspense fallback={null}><StyleGuide /></Suspense>} />
        )}
        {/* Bazar POS B6. Setup (owner / manager): the list, New event and the event page are in-shell; the scan-out
            is the transfer scan loop, full-screen. The phone (every seller role; the API decides who sells): home and
            quick sell, full-screen like /fulfill — not behind SetupGate, a bazar phone must never be stopped there. */}
        <Route path="/bazar" element={<RequireAuth><OwnerOnlyRoute>
          <Layout><Suspense fallback={null}><BazarEvents /></Suspense></Layout>
        </OwnerOnlyRoute></RequireAuth>} />
        <Route path="/bazar/setup" element={<RequireAuth><StrictOwnerRoute>
          <Suspense fallback={null}><BazarSetupWizard /></Suspense>
        </StrictOwnerRoute></RequireAuth>} />
        <Route path="/bazar/customers" element={<RequireAuth><OwnerOnlyRoute>
          <Layout><Suspense fallback={null}><BazarCustomerDetails /></Suspense></Layout>
        </OwnerOnlyRoute></RequireAuth>} />
        <Route path="/bazar/new" element={<RequireAuth><OwnerOnlyRoute>
          <Layout><Suspense fallback={null}><BazarNewEvent /></Suspense></Layout>
        </OwnerOnlyRoute></RequireAuth>} />
        <Route path="/bazar/:id" element={<RequireAuth><OwnerOnlyRoute>
          <Layout><Suspense fallback={null}><BazarEventPage /></Suspense></Layout>
        </OwnerOnlyRoute></RequireAuth>} />
        <Route path="/bazar/:id/close-day" element={<RequireAuth><OwnerOnlyRoute>
          <Layout><Suspense fallback={null}><BazarCloseDayPage /></Suspense></Layout>
        </OwnerOnlyRoute></RequireAuth>} />
        <Route path="/bazar/:id/end-event" element={<RequireAuth><OwnerOnlyRoute>
          <Layout><Suspense fallback={null}><BazarEndEventPage /></Suspense></Layout>
        </OwnerOnlyRoute></RequireAuth>} />
        <Route path="/bazar/:id/scan-out" element={<RequireAuth><OwnerOnlyRoute>
          <Suspense fallback={null}><BazarScanOut /></Suspense>
        </OwnerOnlyRoute></RequireAuth>} />
        {/* Top-up (V245): add pieces to a live bazar — the scan-out screen on its open batch (full-screen). */}
        <Route path="/bazar/:id/add-pieces" element={<RequireAuth><OwnerOnlyRoute>
          <Suspense fallback={null}><BazarAddPieces /></Suspense>
        </OwnerOnlyRoute></RequireAuth>} />
        {/* B6b: an opened seller invite (/auth/seller-invite) lands here — pick a PIN, then Sell. The expired page
            needs no sign-in. */}
        <Route path="/bazar/join/:id" element={<RequireAuth>
          <Suspense fallback={<AuthLoadingSpinner />}><BazarJoin /></Suspense>
        </RequireAuth>} />
        <Route path="/bazar/invite-expired" element={<Suspense fallback={null}><BazarInviteExpired /></Suspense>} />
        {/* B10: the seller invite's landing page (no sign-in needed) — the link opens here; "Start selling" uses it. */}
        <Route path="/bazar/invite" element={<Suspense fallback={null}><BazarInvite /></Suspense>} />
        <Route path="/bazar/:id/home" element={<RequireAuth>
          <Suspense fallback={<AuthLoadingSpinner />}><BazarPhoneHome /></Suspense>
        </RequireAuth>} />
        <Route path="/bazar/:id/sell" element={<RequireAuth>
          <Suspense fallback={<AuthLoadingSpinner />}><BazarSell /></Suspense>
        </RequireAuth>} />
        <Route path="/bazar/:id/return" element={<RequireAuth>
          <Suspense fallback={<AuthLoadingSpinner />}><BazarReturn /></Suspense>
        </RequireAuth>} />
        <Route path="/bazar/:id/exchange" element={<RequireAuth>
          <Suspense fallback={<AuthLoadingSpinner />}><BazarExchange /></Suspense>
        </RequireAuth>} />
        {/* B4: owner / manager — the screen itself tells anyone else it isn't for them; the API answers 403. */}
        <Route path="/bazar/:id/close" element={<RequireAuth>
          <Suspense fallback={<AuthLoadingSpinner />}><BazarCloseDay /></Suspense>
        </RequireAuth>} />
        {/* B5: owner / manager — end the event, leftovers, summary (works after the event ended). */}
        <Route path="/bazar/:id/end" element={<RequireAuth>
          <Suspense fallback={<AuthLoadingSpinner />}><BazarEndEvent /></Suspense>
        </RequireAuth>} />
        <Route path="/bazar/:id/report" element={<RequireAuth><OwnerOnlyRoute>
          <Layout><Suspense fallback={null}><BazarReportPage /></Suspense></Layout>
        </OwnerOnlyRoute></RequireAuth>} />
        <Route path="*" element={<Navigate to="/overview" replace />} />
      </Routes>
      </ToastProvider>
    </BrowserRouter>
    </PhoneScanProvider>
    </StationProvider>
  )
}
