import { useEffect, useState, useCallback } from 'react'
import { useParams, useNavigate } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import { useScanner, ScanMeta } from '../hooks/useScanner'
import { usePhoneScanTarget } from '../phone/usePhoneScanTarget'
import { PhoneScanButton } from '../phone/PhoneScanButton'
import { ScanShell } from '../components/ScanShell'
import { PageTour, TourHelpButton } from '../tours/TourCard'
import { Badge, Button, Spinner } from '../components/ui'
import {
  getTransfer, getVariantPickPlaces, scanOutTransferPiece, returnScanOutTransferPiece, TransferDetail, TransferLine,
  VariantPickPlaces,
} from '../api'
import { useCapabilities } from '../capabilities'
import TransferCollectList from './putaway/TransferCollectList'
import { bazarScanOut, batchScan, getCurrentBazarBatch, type BazarBatch, type BazarError, type OnlineStock } from '../bazar/api'
import { sellErrorText, variantName } from '../bazar/format'
import { RemoveCount, RemoveScanButton, SendByCountPanel } from './bazar/SendByCount'
import { BatchFooter } from './bazar/BatchFooter'
import { HelpLink } from '../help/HelpLink'

// FR-22.9 — Send-out scan screen (open state only). Same scan UX as the pick
// screen / StockTakeScan.tsx: useScanner + ScanShell own all scan mechanics,
// this component only supplies the onScan callback and renders the running
// per-variant qty_out. NOT Layout-wrapped, matching /fulfill and
// /stock-take/:id/scan.

/** Bazar POS B6: the same screen drives a bazar event's linked transfer — its scans go through the bazar's own
 *  scan-out endpoint (the generic one refuses a bazar transfer) and Back / Done return to the event. */
export interface BazarScanOutTarget {
  eventId: string
  transferId: string
  /** Top-up (V245): a live bazar's open batch — the same screen lists pieces on it (nothing moves until "Send these
   *  to the bazar"); its lines are the batch's, not the transfer's. */
  batchId?: string
  /** Top-up: the bazar's online stock choice (the footer's note). */
  onlineStock?: OnlineStock
}

export default function TransferScanOut({ bazar }: { bazar?: BazarScanOutTarget } = {}) {
  const params = useParams<{ id: string }>()
  const id = bazar ? bazar.transferId : params.id
  const backTo = bazar ? `/bazar/${bazar.eventId}` : `/transfers/${id}`
  const { t, i18n } = useTranslation()
  const isAr = i18n.language === 'ar'
  const navigate = useNavigate()
  const [transfer, setTransfer] = useState<TransferDetail | null>(null)
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState<string | null>(null)
  // Bazar B7d: a refused ✕ (piece no longer on the send).
  const [removeError, setRemoveError] = useState<string | null>(null)
  // Top-up: the open batch's list (null once it was sent / discarded elsewhere).
  const batchId = bazar?.batchId
  const bazarEventId = bazar?.eventId
  const [batch, setBatch] = useState<BazarBatch | null | undefined>(undefined)

  const load = useCallback(() => {
    if (!id) return Promise.resolve()
    const readBatch = batchId && bazarEventId
      ? getCurrentBazarBatch(bazarEventId).then(r => setBatch(r.batch && r.batch.id === batchId ? r.batch : null))
      : Promise.resolve()
    return Promise.all([getTransfer(id).then(setTransfer), readBatch])
      .then(() => undefined)
      .catch(e => setLoadError(e instanceof Error ? e.message : String(e)))
  }, [id, batchId, bazarEventId])

  useEffect(() => {
    load().finally(() => setLoading(false))
  }, [load])

  // The place the pieces leave from / go to — the header's reference for this transfer.
  const ref = transfer
    ? (transfer.transfer_mode === 'relocate_return' ? transfer.source_location_name : transfer.destination_location_name) ?? ''
    : ''

  // Q1b — phone scans: this screen is the tablet's scan target while open. The phone's line is
  // "Scanned out", or the backend's own rejection text.
  const phone = usePhoneScanTarget({
    label: t('phone.target.transferOut', { ref }),
    describe: (_code, o) => (o.success ? t('phone.scannedOut') : o.label),
  })

  // Queued scans are dropped by useScanner when this screen unmounts (leaving it).
  const scanner = phone.attach(useScanner({
    onScan: phone.wrap(async (barcode: string, meta?: ScanMeta) => {
      if (!id) return { success: false }
      // A phone scan names its relay event; the server decides whether it counts as one.
      const relayEventId = typeof meta?.relayEventId === 'string' ? meta.relayEventId : undefined
      const send = bazar && batchId
        ? (_tid: string, code: string) => batchScan(bazar.eventId, batchId, code)
        : bazar
        ? (_tid: string, code: string, relay?: string) => bazarScanOut(bazar.eventId, code, relay)
        : transfer?.transfer_mode === 'relocate_return' ? returnScanOutTransferPiece : scanOutTransferPiece
      // relocate_return's send-out leg pulls transferred_out pieces off the terminal at B
      // (a different backend precondition than every other transfer's available->out_on_transfer
      // scan) — same screen, different API call, mirroring TransferDetail's mode branching.
      const result = relayEventId ? await send(id, barcode, relayEventId) : await send(id, barcode)

      if (result.success) {
        // Refetch so the per-variant table (names + qty_out) stays authoritative —
        // the scan response alone doesn't carry a variant display name for a
        // line that was just created by this very scan.
        await load()
        // B1: a damaged piece left on a "send out and back" transfer — the line shows a Damaged badge.
        const sentDamaged = 'sentDamaged' in result && result.sentDamaged === true
        return { success: true, label: `${t('transfers.scanOut.progress')}: ${result.qtyOut}`,
          ...(sentDamaged ? { data: { sentDamaged: true } } : {}) }
      }

      // Rejected — render the backend's own bilingual message verbatim, never
      // re-derive text from `code` on the frontend.
      const message = isAr ? result.message_ar : result.message_en
      return { success: false, label: message ?? result.code }
    }),
  }))

  // Warehouse places S4 — with places: where to collect each line's variant at the main warehouse (S3's batch
  // places, one request for every line). Display only; re-read whenever the transfer reloads (after each scan), never
  // awaited. Not for a bring-back: its pieces are transferred_out at the other location, which holds no place.
  // The lines shown: the transfer's, or (top-up) the batch's list as transfer lines.
  const lines: TransferLine[] = batchId
    ? (batch?.lines ?? []).map(l => ({ id: l.variant_id, variant_id: l.variant_id, sku: l.sku,
        variant_title: l.variant_title ?? '', product_title: l.product_title, qty_out: l.count,
        qty_returned_good: 0, qty_condemned: 0, qty_sold: 0, qty_lost: 0 }))
    : transfer?.lines ?? []

  const { places } = useCapabilities()
  const [collect, setCollect] = useState<Map<string, VariantPickPlaces> | null>(null)
  useEffect(() => {
    if (!places || !transfer || transfer.transfer_mode === 'relocate_return' || lines.length === 0) return
    let cancelled = false
    getVariantPickPlaces(lines.map(l => l.variant_id))
      .then(r => { if (!cancelled) setCollect(new Map(r.variants.map(v => [v.variantId, v]))) })
      .catch(() => { /* keep the last list */ })
    return () => { cancelled = true }
  }, [places, transfer, batch]) // eslint-disable-line react-hooks/exhaustive-deps

  if (loading || (batchId && batch === undefined)) {
    return (
      <div className="flex items-center justify-center h-screen bg-base">
        <Spinner size={32} />
      </div>
    )
  }

  if (loadError || !transfer || !id) {
    return (
      <div className="flex flex-col items-center justify-center h-screen bg-base gap-4 px-6 text-center">
        <p className="text-danger text-body">{loadError ?? t('transfers.scanOut.notFound')}</p>
        <Button variant="secondary" onClick={() => navigate(bazar ? backTo : '/transfers')}>
          {t('transfers.scanOut.back')}
        </Button>
      </div>
    )
  }

  if (batchId && batch === null) {
    return (
      <div className="flex flex-col items-center justify-center h-screen bg-base gap-4 px-6 text-center" data-testid="batch-gone">
        <p className="text-body text-primary">{t('bazar.topup.gone')}</p>
        <Button variant="secondary" onClick={() => navigate(backTo)}>{t('transfers.scanOut.back')}</Button>
      </div>
    )
  }

  if (!batchId && transfer.status !== 'preparing') {
    return (
      <div className="flex flex-col items-center justify-center h-screen bg-base gap-4 px-6 text-center">
        <p className="text-danger text-body">{t('transfers.scanOut.notOpenTitle')}</p>
        <Button variant="secondary" onClick={() => navigate(backTo)}>
          {t('transfers.scanOut.viewTransfer')}
        </Button>
      </div>
    )
  }

  return (
    <div className="flex flex-col h-screen bg-base" data-testid="transfer-scan-out">
      {!bazar && <PageTour tourId="transfers" />}
      {/* Header */}
      <div className="bg-panel border-b border-line px-6 py-3 flex items-center justify-between gap-3">
        <Button variant="tertiary" size="sm" onClick={() => navigate(backTo)}>
          ← {t('transfers.scanOut.back')}
        </Button>
        <div className="flex items-center gap-3 min-w-0">
        {!bazar && <TourHelpButton tourId="transfers" />}
        {/* Phone as scanner — in the header flow, next to the header actions. */}
        <PhoneScanButton />
        <div className="text-end min-w-0">
          {/* relocate_return's send-out leg happens AT the origin B — showing the
              destination (always Main Warehouse for a return) here would be misleading. */}
          <p className="text-body font-medium text-primary">
            {transfer.transfer_mode === 'relocate_return'
              ? transfer.source_location_name
              : transfer.destination_location_name}
          </p>
          <p className="text-caption text-muted" data-testid={batchId ? 'batch-title' : undefined}>
            {batchId && batch
              ? t('bazar.topup.title', { n: batch.batch_no })
              : transfer.transfer_mode === 'relocate_return'
              ? t('transfers.return.scanOutSubtitle')
              : t(`transfers.type.${transfer.transfer_type}`)}
          </p>
          {/* A bazar's scan-out (or top-up batch) links to its Help article; a plain transfer shows nothing. */}
          {bazar && <HelpLink screen={batchId ? 'bazarTopUp' : 'bazarScanOut'} className="mt-1" />}
        </div>
        </div>
      </div>

      {/* Scan input + flash overlay */}
      <div className="bg-panel border-b border-line px-6 py-4" data-tour-anchor="transfers-scan">
        <ScanShell scanner={scanner} placeholder={t('transfers.scanOut.placeholder')} />
        {scanner.recentScans[0] && (
          <div
            data-testid="last-scan-feedback"
            className={`mt-2 text-small font-medium ${scanner.recentScans[0].success ? 'text-success' : 'text-danger'}`}
          >
            {scanner.recentScans[0].success ? '✓ ' : '✗ '}
            <span className="font-mono">{scanner.recentScans[0].barcode}</span>
            {' — '}{scanner.recentScans[0].label}
          </div>
        )}
      </div>

      {/* Per-variant running send-out count */}
      <div className="flex-1 overflow-y-auto p-6 space-y-6">
        {/* Bazar B7d: send N of a size without scanning — bazar mode only. */}
        {bazar && <SendByCountPanel eventId={bazar.eventId} batchId={batchId} onSent={() => { load() }} />}
        <div className="space-y-2">
          <h2 className="text-caption text-muted uppercase tracking-widest">{t('transfers.scanOut.progress')}</h2>
          {lines.length === 0 ? (
            <p className="text-small text-muted">{t('transfers.scanOut.noScansYet')}</p>
          ) : (
            <div className="card overflow-hidden">
              <table className="min-w-full">
                <tbody>
                  {lines.map(line => (
                    <tr key={line.id} className="tbl-row">
                      <td className="tbl-cell text-primary">
                        {line.product_title}{variantName(line.variant_title) && ` · ${variantName(line.variant_title)}`}
                        {line.sku && <span className="font-mono text-caption text-muted ms-2">{line.sku}</span>}
                      </td>
                      <td className="tbl-cell text-end font-mono text-h3 text-primary">{line.qty_out}</td>
                      {bazar && (
                        <td className="tbl-cell text-end w-0 whitespace-nowrap">
                          {line.qty_out > 0 && (
                            <RemoveCount eventId={bazar.eventId} variantId={line.variant_id} max={line.qty_out}
                                         batchId={batchId} onRemoved={() => { load() }} />
                          )}
                        </td>
                      )}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>

        {collect && transfer.transfer_mode !== 'relocate_return' && (
          <TransferCollectList lines={lines} places={collect} />
        )}

        <div className="space-y-2">
          <h2 className="text-caption text-muted uppercase tracking-widest">{t('transfers.scanOut.recent')}</h2>
          {bazar && removeError && <p role="alert" className="text-small text-danger" data-testid="remove-scan-error">{removeError}</p>}
          {scanner.recentScans.length === 0 ? (
            <p className="text-small text-muted">{t('transfers.scanOut.noScansYet')}</p>
          ) : (
            <div className="space-y-2">
              {scanner.recentScans.map(entry => (
                <div
                  key={entry.key}
                  className="flex items-center justify-between bg-panel rounded border border-line px-3 py-2"
                >
                  <span className="font-mono text-small text-primary">{entry.barcode.slice(-10)}</span>
                  <span className="flex items-center gap-2">
                    {entry.success && (entry.data as { sentDamaged?: boolean } | undefined)?.sentDamaged && (
                      <span data-testid="scan-damaged-badge"><Badge tone="critical" label={t('transfers.scanOut.damagedBadge')} /></span>
                    )}
                    <span className={`text-caption ${entry.success ? 'text-success' : 'text-danger'}`}>
                      {entry.label}
                    </span>
                    {bazar && entry.success && (
                      <RemoveScanButton eventId={bazar.eventId} code={entry.barcode} batchId={batchId}
                        onRemoved={() => { setRemoveError(null); scanner.removeRecentScan(entry.key); load() }}
                        onError={(e: BazarError) => {
                          const { title, detail } = sellErrorText(t, i18n.language, e)
                          setRemoveError(detail && detail !== title ? `${title} — ${detail}` : title)
                        }} />
                    )}
                  </span>
                </div>
              ))}
            </div>
          )}
        </div>
      </div>

      {/* Done — or, for a top-up batch, Send these to the bazar / Discard */}
      {bazar && batchId && batch ? (
        <BatchFooter eventId={bazar.eventId} batch={batch} onlineStock={bazar.onlineStock}
                     onDone={() => navigate(`${backTo}?tab=pieces`)} onBack={() => navigate(backTo)} />
      ) : (
      <div className="bg-panel border-t border-line px-6 py-4">
        <Button className="w-full" onClick={() => navigate(backTo)}>
          {bazar ? t('bazar.transfer.scanDone') : t('transfers.scanOut.done')}
        </Button>
      </div>
      )}
    </div>
  )
}
