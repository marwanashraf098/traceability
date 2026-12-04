import type { TFunction } from 'i18next'
import type { StockTakeScanResult } from '../../api'

/**
 * 123ru7v3w65 — the scan line's words for an out_of_scope piece: the reason's copy with its context filled in, or null
 * when the server sent no reason (the screen then shows today's "Out of scope"). Statuses are labelled with the
 * existing piece-status labels, never the raw value.
 */
export function outOfScopeText(result: StockTakeScanResult, t: TFunction): string | null {
  const reason = result.reason
  if (!reason) return null
  const status = result.pieceStatus
    ? t(`lookup.pieceStatus.${result.pieceStatus}`, { defaultValue: result.pieceStatus })
    : ''
  return t(`stocktake.outOfScope.${reason}`, {
    from: result.transfer?.from ?? '',
    to: result.transfer?.to ?? '',
    location: result.locationName ?? '',
    status,
  })
}
