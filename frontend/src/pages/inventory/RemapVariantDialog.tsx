import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Modal, Spinner } from '../../components/ui'
import { getRemapCandidates, remapVariant, RemapCandidates } from '../../api'

/**
 * Deleted variants Part B — move a deleted Shopify variant's pieces to its live twin (POST /variants/{id}/remap).
 * Loads the candidates with a dry run each (GET /variants/{id}/remap-candidates) and asks to confirm.
 */
export default function RemapVariantDialog({ variantId, name, onClose, onDone }: {
  variantId: string
  name: string
  onClose: () => void
  onDone: () => void
}) {
  const { t } = useTranslation()
  const [data, setData] = useState<RemapCandidates | null>(null)
  const [loadError, setLoadError] = useState(false)
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<'done' | 'failed' | null>(null)

  useEffect(() => {
    let live = true
    getRemapCandidates(variantId).then(d => { if (live) setData(d) }).catch(() => { if (live) setLoadError(true) })
    return () => { live = false }
  }, [variantId])

  const move = async (to: string) => {
    setBusy(true)
    try {
      await remapVariant(variantId, to)
      setResult('done')
      onDone()
    } catch {
      setResult('failed')
    } finally {
      setBusy(false)
    }
  }

  return (
    <Modal title={t('inventory.deletedVariant.title')} onClose={onClose}>
      <div className="space-y-4" data-testid="remap-dialog">
        <p className="text-body text-muted">{t('inventory.deletedVariant.intro', { name: name || (data ? `${data.productTitle} — ${data.title}` : '') })}</p>
        {result === 'done' && <p className="text-body text-success" data-testid="remap-done">{t('inventory.deletedVariant.done')}</p>}
        {result === 'failed' && <p className="text-body text-critical">{t('inventory.deletedVariant.failed')}</p>}
        {!data && !loadError && (
          <div className="flex items-center gap-2 text-muted"><Spinner size={14} />{t('inventory.deletedVariant.loading')}</div>
        )}
        {loadError && <p className="text-body text-critical">{t('inventory.deletedVariant.failed')}</p>}
        {data && result !== 'done' && data.candidates.length === 0 && (
          <p className="text-body">{t('inventory.deletedVariant.none')}</p>
        )}
        {data && result !== 'done' && data.candidates.map(c => {
          const count = Object.values(c.moving ?? {}).reduce((a, b) => a + b, 0)
          return (
            <div key={c.variantId} className="border border-line rounded-xl p-3 space-y-2">
              <div className="text-body font-semibold">
                {c.title}{c.sku && <span className="text-caption font-mono ms-1.5">· {c.sku}</span>}
              </div>
              {c.status === 'would_apply'
                ? <>
                    <div className="text-small text-muted">{t('inventory.deletedVariant.pieces', { count })}</div>
                    <button type="button" className="btn-primary text-small px-4 py-1.5" disabled={busy}
                      data-testid={`remap-confirm-${c.variantId}`} onClick={() => move(c.variantId)}>
                      {busy ? <Spinner size={14} /> : t('inventory.deletedVariant.confirm')}
                    </button>
                  </>
                : <div className="text-small text-critical">{t('inventory.deletedVariant.refused', { reason: c.reason })}</div>}
            </div>
          )
        })}
        <div className="flex justify-end">
          <button type="button" className="btn-outline text-small px-4 py-1.5" onClick={onClose}>
            {t('inventory.deletedVariant.cancel')}
          </button>
        </div>
      </div>
    </Modal>
  )
}
