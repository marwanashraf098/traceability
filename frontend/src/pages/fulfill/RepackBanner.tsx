import { useEffect, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import { getRepackNeeded, RepackChange } from '../../api'
import { Button } from '../../components/ui'

// ClickUp 123ru7v2cc2 (S3) — the Pick & Pack banner, both packing modes: "⚠ N packed orders were changed in Shopify
// and need repacking" + "Review & repack" (the Packed list, filtered to those orders). Every role that opens Pick &
// Pack sees it; it can't be dismissed and is gone at 0. It reloads with the page's own lists (refreshKey) — page
// load and after every pack / unpack — never on a timer. Which orders count is the server's rule (RepackNeeded).

export const REPACK_FILTER_URL = '/fulfill?tab=packed&filter=repack'

export function RepackBanner({ refreshKey }: { refreshKey: unknown }) {
  const { t } = useTranslation()
  const navigate = useNavigate()
  const [count, setCount] = useState(0)

  useEffect(() => {
    let cancelled = false
    getRepackNeeded()
      .then(r => { if (!cancelled) setCount(typeof r?.count === 'number' ? r.count : 0) })
      .catch(() => { if (!cancelled) setCount(0) })
    return () => { cancelled = true }
  }, [refreshKey])

  if (count < 1) return null
  return (
    <div role="alert" data-testid="repack-banner"
      className="rounded-xl border border-danger/30 bg-danger/[0.08] px-4 py-3 flex flex-wrap items-center gap-3">
      <p className="text-body font-semibold text-danger flex-1 min-w-[12rem]">
        {t('fulfill.repack.banner', { count })}
      </p>
      <Button size="sm" variant="destructive" onClick={() => navigate(REPACK_FILTER_URL)}>
        {t('fulfill.repack.review')}
      </Button>
    </div>
  )
}

/**
 * The change, "Box has: Raw Denim - 36 ×1 · Order now: Raw Denim - 38 ×1", built from the server's items so each
 * product name and quantity stays left-to-right inside Arabic text (the server's textAr is the same words).
 */
export function RepackChangeText({ change }: { change: RepackChange }) {
  const { t } = useTranslation()
  const side = (items: RepackChange['boxHas']) => items.length === 0 ? t('fulfill.repack.nothing') : items.map((it, i) => (
    <span key={it.variantId}>{i > 0 && ', '}<bdi dir="ltr">{it.name} ×{it.quantity}</bdi></span>
  ))
  return (
    <>
      {t('fulfill.repack.boxHas')} {side(change.boxHas)} · {t('fulfill.repack.orderNow')} {side(change.orderNow)}
    </>
  )
}
