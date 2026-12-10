/**
 * Local EN/AR copy for the embedded Free plan gate card (like disconnectedCopy — no i18next in the embedded bundle).
 * Shown when a dashboard call answers 423 FREE_PLAN_SETUP_REQUIRED: the store moved to Free and is over its limits,
 * and the owner hasn't chosen what to keep. Everything is done in Traced, never in this read-only embedded app.
 */
export interface FreeGateCopy {
  pageTitle: string
  badge: string
  heading: string
  body: string
  openTraced: string
}

export const freeGateCopy: Record<'en' | 'ar', FreeGateCopy> = {
  en: {
    pageTitle: 'Traced',
    badge: 'Free plan',
    heading: 'Your store moved to the Free plan',
    body: 'Traced is paused for this store until the store owner chooses a plan or chooses what to keep on the Free plan. Shopify orders and sync keep running in the background.',
    openTraced: 'Open Traced →',
  },
  ar: {
    pageTitle: 'Traced',
    badge: 'الباقة المجانية',
    heading: 'انتقل متجرك إلى الباقة المجانية',
    body: 'تم إيقاف Traced مؤقتًا لهذا المتجر إلى أن يختار مالك المتجر باقة أو يحدد ما يريد الاحتفاظ به في الباقة المجانية. تستمر طلبات Shopify والمزامنة في العمل في الخلفية.',
    openTraced: 'فتح Traced ←',
  },
}
