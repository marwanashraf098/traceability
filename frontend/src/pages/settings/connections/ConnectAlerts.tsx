import { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { XCircle } from 'lucide-react'

// Error alerts of the Shopify connect screens (moved out of the removed "Find your store", 2026-12-03).

/** The bound store's address no longer answers in Shopify (initiate's STORE_NOT_FOUND). */
export function StoreNotFoundAlert({ shop, actions }: { shop: string; actions?: ReactNode }) {
  const { t } = useTranslation()
  return (
    <ErrorAlert title={<>{t('connections.shopify.finder.errNotFoundTitle')} <span className="font-mono">{shop}</span>.</>}
                body={t('connections.shopify.finder.errNotFoundBody')} actions={actions} />
  )
}

export function ErrorAlert({ title, body, actions }: { title: ReactNode; body?: ReactNode; actions?: ReactNode }) {
  return (
    <div role="alert" className="flex items-start gap-3 rounded-xl border border-danger/25 bg-danger/[0.06] p-3">
      <XCircle size={18} className="text-danger flex-shrink-0 mt-0.5" />
      <div className="flex-1 min-w-0 space-y-1">
        <p className="text-small font-semibold text-primary">{title}</p>
        {body && <p className="text-small text-muted">{body}</p>}
        {actions && <div className="flex flex-wrap gap-x-4 gap-y-1 pt-1">{actions}</div>}
      </div>
    </div>
  )
}
