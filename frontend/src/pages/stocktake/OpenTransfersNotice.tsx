import { Link } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import { Alert } from '../../components/ui'
import type { StockTakeOpenTransfer } from '../../api'

/**
 * 123ru7v3w65 — open transfers with pieces in this count's scope: coming INTO the location (not received yet) or going
 * OUT of it (scanned out, not sent yet). Information only: shown on the open screen and as a banner on the scan
 * screen, never blocks anything. Renders nothing when the list is empty.
 */
export function OpenTransfersNotice({ transfers }: { transfers: StockTakeOpenTransfer[] | undefined }) {
  const { t } = useTranslation()
  if (!transfers || transfers.length === 0) return null
  return (
    <div data-testid="stocktake-open-transfers">
      <Alert tone="warning" title={t('stocktake.openTransfers.title')}>
        <p className="text-small text-muted">{t('stocktake.openTransfers.body')}</p>
        <ul className="mt-2 space-y-1">
          {transfers.map(tr => (
            <li key={tr.id} data-testid={`open-transfer-${tr.id}`} className="flex flex-wrap items-center gap-x-3 gap-y-1 text-small">
              <span>
                {tr.direction === 'inbound'
                  ? t('stocktake.openTransfers.inbound', { from: tr.from ?? '', count: tr.pieceCount })
                  : t('stocktake.openTransfers.outbound', { to: tr.to ?? '', count: tr.pieceCount })}
              </span>
              <Link to={`/transfers/${tr.id}`} className="font-semibold text-trace-blue hover:underline">
                {t('stocktake.openTransfers.open')}
              </Link>
            </li>
          ))}
        </ul>
      </Alert>
    </div>
  )
}
