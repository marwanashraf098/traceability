import { useTranslation } from 'react-i18next'
import { ExternalLink, ShoppingBag } from 'lucide-react'

// App Store requirement 2.3.1 (2026-12-03): Traced never asks for a shop domain. A store is added only by installing
// Traced from its Shopify App Store listing; Shopify then opens Traced inside the admin, where the embedded onboarding
// (Build D) links the store to this account (pending link → /connect/shopify, which is outside the setup gate).
//
// `listingUrl` is GET /connections' appStoreListingUrl (SHOPIFY_APP_STORE_LISTING_URL). null = not configured: no
// button, the copy just says to install Traced from the Shopify App Store. Same-tab link (no pop-up): the merchant
// comes back to Traced from Shopify. Used by the Settings card and onboarding gate step 1.
export default function InstallFromShopify({ listingUrl, comeBack = false, testId = 'shopify-install' }: {
  listingUrl: string | null | undefined
  /** Onboarding gate: one line saying they come back here after approving in Shopify. */
  comeBack?: boolean
  testId?: string
}) {
  const { t } = useTranslation()
  const url = listingUrl && /^https:\/\//.test(listingUrl) ? listingUrl : null
  return (
    <div className="space-y-3" data-testid={testId}>
      <p className="text-small text-muted">{url ? t('connections.shopify.install.body') : t('connections.shopify.install.noListing')}</p>
      {url && (
        <a
          href={url}
          rel="noopener noreferrer"
          data-testid={`${testId}-button`}
          className="btn rounded-xl transition-colors bg-trace-blue hover:bg-trace-blue-hover hover:shadow-glow active:bg-trace-blue-active active:shadow-none text-white px-4 py-2 text-body w-full justify-center"
        >
          <ShoppingBag size={16} strokeWidth={2} />
          {t('connections.shopify.install.cta')}
          <ExternalLink size={14} strokeWidth={2} />
        </a>
      )}
      {comeBack && <p className="text-small text-muted" data-testid={`${testId}-come-back`}>{t('connections.shopify.install.comeBack')}</p>}
    </div>
  )
}
