import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { PackageMinus } from 'lucide-react'
import { FreeGateHeld, Me, getFreeGateHeld } from '../../api'
import { cairoDate } from '../../pages/settings/billingUi'
import { Modal, Spinner } from '../ui'
import { PLANS_LINK } from '../PaidStartDay'

// Free plan gate — from the confirm until the Shopify date (/me freeGate.state = scheduled; owner + manager): "On
// <date>, your Shopify stock goes down by <N> pieces. Pay now to keep it." Pay now (owner) → Settings › Billing plans;
// "See which" → per variant: held, Shopify today → after. Not dismissible; gone once the date passes or the store pays.

export default function FreeGateBar({ me }: { me: Me | null }) {
  const { t, i18n } = useTranslation()
  const [open, setOpen] = useState(false)
  const g = me?.freeGate
  if (!g || g.state !== 'scheduled') return null
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const date = cairoDate(g.hideAt, lang)
  return (
    <div role="alert" data-testid="free-gate-bar" dir={lang === 'ar' ? 'rtl' : 'ltr'}
      className="min-[900px]:order-first flex-shrink-0 border-b-2 border-warning/50 bg-warning/[0.12] ps-[18px] pe-3 max-[899px]:ps-4 py-3 flex items-center max-[640px]:flex-wrap gap-3">
      <PackageMinus size={20} aria-hidden className="text-warning-text flex-shrink-0" />
      <p className="flex-1 min-w-0 m-0 text-small text-primary" data-testid="free-gate-bar-text">
        {t('freeGate.bar.text', { date, count: g.heldPieces })}
      </p>
      <button type="button" onClick={() => setOpen(true)} data-testid="free-gate-bar-which"
        className="text-small font-semibold underline text-primary whitespace-nowrap">{t('freeGate.bar.seeWhich')}</button>
      {g.canPay && (
        <Link to={PLANS_LINK} data-testid="free-gate-bar-pay"
          className="flex-shrink-0 rounded-lg bg-trace-blue hover:bg-trace-blue-hover text-white text-small font-semibold px-3.5 py-1.5 whitespace-nowrap">
          {t('freeGate.bar.payNow')}
        </Link>
      )}
      {open && <HeldDialog date={date} onClose={() => setOpen(false)} />}
    </div>
  )
}

function HeldDialog({ date, onClose }: { date: string; onClose: () => void }) {
  const { t } = useTranslation()
  const [held, setHeld] = useState<FreeGateHeld | null>(null)
  const [failed, setFailed] = useState(false)
  useEffect(() => {
    let live = true
    getFreeGateHeld().then(h => { if (live) setHeld(h) }).catch(() => { if (live) setFailed(true) })
    return () => { live = false }
  }, [])
  return (
    <Modal title={t('freeGate.bar.dialogTitle')} onClose={onClose}>
      <div className="flex flex-col gap-3" data-testid="free-gate-held">
        <p className="text-small text-muted" data-testid="free-gate-held-intro">
          {held ? t('freeGate.bar.dialogIntro', { date, held: held.heldPieces, down: held.shopifyDown }) : null}
        </p>
        {!held && !failed && <div className="flex justify-center py-4"><Spinner /></div>}
        {failed && <p role="alert" className="text-small text-danger">{t('freeGate.pieces.errors.generic')}</p>}
        {held && (
          <div className="max-h-80 overflow-y-auto rounded-xl border border-line">
            <table className="w-full text-small">
              <thead>
                <tr className="text-caption text-muted">
                  <th className="text-start font-medium px-3 py-2">{t('freeGate.bar.variant')}</th>
                  <th className="text-end font-medium px-3 py-2">{t('freeGate.bar.held')}</th>
                  <th className="text-end font-medium px-3 py-2">{t('freeGate.bar.shopify')}</th>
                </tr>
              </thead>
              <tbody>
                {held.variants.map(v => (
                  <tr key={v.variantId} className="border-t border-line" data-testid={`free-gate-held-${v.variantId}`}>
                    <td className="px-3 py-1.5 text-primary">
                      <bdi>{v.productTitle}{v.variantTitle && v.variantTitle !== 'Default Title' ? ` / ${v.variantTitle}` : ''}</bdi>
                    </td>
                    <td className="px-3 py-1.5 text-end tabular-nums">{v.held}</td>
                    <td className="px-3 py-1.5 text-end tabular-nums" dir="ltr">{v.shopifyToday} → {v.shopifyAfter}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </Modal>
  )
}
