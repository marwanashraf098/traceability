import { useEffect, useState } from 'react'
import { Navigate, useLocation, useParams } from 'react-router-dom'
import { isReadyPage } from '../../analytics/flag'
import SummaryPage from './SummaryPage'
import RevenuePage from './RevenuePage'
import DeliveryPage from './DeliveryPage'
import MoneyPage from './MoneyPage'
import OrdersPage from './OrdersPage'
import ProductsPage from './ProductsPage'
import StockPage from './StockPage'
import CustomersPage from './CustomersPage'
import { AnalyticsDrawers } from './drawers'
import { useLoadedCapabilities } from '../../capabilities'
import { PLAN_FEATURE_LOCKED_EVENT } from '../../api'
import FinancesLocked from './FinancesLocked'

/**
 * /analytics/:page — lazy-loaded from App.tsx so analytics code stays out of the main bundle.
 * A page that isn't built yet (or a typo) lands on Summary, keeping the period in the URL.
 */
export default function AnalyticsRoute() {
  const { page } = useParams()
  const { search } = useLocation()
  // Plan features (2026-12-10) — Finances is Pro / Max only. Nothing renders until /me answered, so a locked plan
  // never fires an analytics request; a 403 PLAN_FEATURE_LOCKED from any page (the plan changed while it was open)
  // switches to the locked page too.
  const caps = useLoadedCapabilities()
  const [lockedByServer, setLockedByServer] = useState(false)
  useEffect(() => {
    const onLocked = (e: Event) => {
      const feature = (e as CustomEvent<string | null>).detail
      if (feature == null || feature === 'analytics') setLockedByServer(true)
    }
    window.addEventListener(PLAN_FEATURE_LOCKED_EVENT, onLocked)
    return () => window.removeEventListener(PLAN_FEATURE_LOCKED_EVENT, onLocked)
  }, [])
  if (!caps) return null
  if (!caps.planFeatures.analytics || lockedByServer) return <FinancesLocked billing={caps.billing} />
  if (!page || !isReadyPage(page)) return <Navigate to={`/analytics/summary${search}`} replace />
  const body = page === 'summary' ? <SummaryPage />
    : page === 'revenue' ? <RevenuePage />
    : page === 'delivery' ? <DeliveryPage />
    : page === 'money' ? <MoneyPage />
    : page === 'orders' ? <OrdersPage />
    : page === 'products' ? <ProductsPage />
    : page === 'stock' ? <StockPage />
    : page === 'customers' ? <CustomersPage />
    : null
  if (!body) return <Navigate to={`/analytics/summary${search}`} replace />
  // The SKU drawer and the drill-down open from the URL on any page (?sku=, ?drill=).
  return <>{body}<AnalyticsDrawers /></>
}
