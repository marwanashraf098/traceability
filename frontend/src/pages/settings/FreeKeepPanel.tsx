import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { KeepPiecesView, ServerMessageError, getKeepPieces, reapplyFreeGate } from '../../api'
import { Button } from '../../components/ui'
import KeepPiecesPicker from '../../components/freegate/KeepPiecesPicker'
import { BillingError } from './billingUi'

// Free plan gate — Settings › Billing while the store is on Free and pieces are put aside: the same 3-method picker as
// the gate's step 3. Every pick is saved on the server as you go; "Apply my choice now" re-applies it (newly put-aside
// pieces held, pieces now kept released; Shopify follows only after the gate's Shopify date). Renders nothing when the
// store isn't on Free or nothing is put aside.

export default function FreeKeepPanel() {
  const { t, i18n } = useTranslation()
  const [first, setFirst] = useState<KeepPiecesView | null>(null)
  const [fits, setFits] = useState(true)
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    let live = true
    getKeepPieces().then(v => { if (live) setFirst(v) }).catch(() => { if (live) setFirst(null) })
    return () => { live = false }
  }, [])

  if (!first || !first.target?.onFree || (first.aside + (first.asideElsewhere ?? 0) === 0 && first.fits)) return null

  async function apply() {
    setBusy(true)
    setMsg(null)
    setError(null)
    try {
      const r = await reapplyFreeGate()
      setMsg(t('freeGate.settings.applied', { held: r.held, released: r.released }))
    } catch (e) {
      setError(e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('freeGate.pieces.errors.generic'))
    } finally {
      setBusy(false)
    }
  }

  return (
    <section id="keep" aria-labelledby="free-keep-title" data-testid="free-keep"
      className="flex flex-col gap-4 scroll-mt-4 rounded-2xl border border-warning/40 bg-surface px-6 max-sm:px-4 py-5">
      <div className="flex flex-col gap-1">
        <h3 id="free-keep-title" className="text-body font-semibold text-primary">{t('freeGate.settings.title')}</h3>
        <p className="text-caption text-muted">{t('freeGate.settings.onFreeNote')}</p>
      </div>
      <KeepPiecesPicker onView={v => setFits(v.fits)} />
      <div className="flex flex-wrap items-center gap-3">
        <Button onClick={apply} disabled={busy || !fits} loading={busy}>
          {t('freeGate.settings.apply')}
        </Button>
        {msg && <p role="status" className="text-small text-primary" data-testid="free-keep-applied">{msg}</p>}
      </div>
      {error && <BillingError>{error}</BillingError>}
    </section>
  )
}
