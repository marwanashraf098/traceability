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
import { useCapabilities } from '../../capabilities'

/**
 * /analytics/:page — lazy-loaded from App.tsx so analytics code stays out of the main bundle.
 * A page that isn't built yet (or a typo) lands on Summary, keeping the period in the URL.
 */
export default function AnalyticsRoute() {
  const { page } = useParams()
  const { search } = useLocation()
  // Kashier S6b — Analytics isn't in the plan (Free / Plus while limits are enforced): leave for the overview.
  const caps = useCapabilities()
  if (!caps.planFeatures.analytics) return <Navigate to="/overview" replace />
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
