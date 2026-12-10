import { useCallback, useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { CheckCircle2, XCircle } from 'lucide-react'
import {
  KeepMethod, KeepPiecesSummary, KeepPiecesView, KeepScanResult, ServerMessageError,
  clearKeepScans, getKeepPieces, scanKeepPiece, setKeepMethod, tickKeepVariant, undoKeepScan,
} from '../../api'
import { useScanner, ScanMeta } from '../../hooks/useScanner'
import { usePhoneScanTarget } from '../../phone/usePhoneScanTarget'
import { PhoneScanButton } from '../../phone/PhoneScanButton'
import { ScanShell } from '../ScanShell'
import { Button, Spinner, cn } from '../ui'

// Free plan gate — "Which pieces stay sellable?" — the ONE keep picker: the gate's step 3 and Settings › Billing (a
// scheduled downgrade, or changing the choice while on Free). Three methods, mixable, every action saved on the server
// at once (the server decides what is kept; this only shows its answer):
//   variants — tick a variant to keep all its pieces; too big for the room left → "Scan part of it"; no room → disabled
//   keep     — scan each piece to keep; unscanned pieces are put aside
//   aside    — scan each piece to put aside; "Done" only once enough are aside

const METHODS: KeepMethod[] = ['variants', 'keep', 'aside']

export default function KeepPiecesPicker({ onView, onDone }: {
  /** Every fresh answer (the gate's Continue reads fits). */
  onView?: (v: KeepPiecesView) => void
  /** The aside method's Done (the gate moves on). */
  onDone?: () => void
}) {
  const { t, i18n } = useTranslation()
  const [view, setView] = useState<KeepPiecesView | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)
  const [last, setLast] = useState<{ ok: boolean; text: string; pieceId?: string } | null>(null)

  const show = useCallback((v: KeepPiecesView | null) => {
    setView(v)
    if (v) onView?.(v)
  }, [onView])

  const reload = useCallback(() => getKeepPieces().then(show).catch(() => setError(t('freeGate.pieces.errors.generic'))),
    [show, t])

  useEffect(() => {
    reload().finally(() => setLoading(false))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const viewRef = useRef(view)
  viewRef.current = view

  const merge = useCallback((s: KeepPiecesSummary) => {
    // A scan answers the totals only; the per-variant rows are refreshed in the background.
    if (viewRef.current) show({ ...viewRef.current, ...s })
    void reload()
  }, [show, reload])

  function fail(e: unknown) {
    setError(e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('freeGate.pieces.errors.generic'))
  }

  async function chooseMethod(m: KeepMethod) {
    setError(null)
    setLast(null)
    try { show(await setKeepMethod(m)) } catch (e) { fail(e) }
  }

  async function tick(variantId: string, keep: boolean) {
    setError(null)
    try { show(await tickKeepVariant(variantId, keep)) } catch (e) { fail(e); void reload() }
  }

  async function undo(pieceId: string) {
    setLast(null)
    try { merge(await undoKeepScan(pieceId)) } catch (e) { fail(e) }
  }

  async function clear(mode: 'keep' | 'aside') {
    setLast(null)
    try { show(await clearKeepScans(mode)) } catch (e) { fail(e) }
  }

  const mode: 'keep' | 'aside' = view?.method === 'aside' ? 'aside' : 'keep'
  const scanning = view != null && view.method !== 'variants'

  const phone = usePhoneScanTarget({
    label: t('freeGate.pieces.title'),
    describe: (_code, o) => o.label,
    active: scanning,
  })

  const scanner = phone.attach(useScanner({
    onScan: phone.wrap(async (code: string, meta?: ScanMeta) => {
      const relayEventId = typeof meta?.relayEventId === 'string' ? meta.relayEventId : undefined
      let r: KeepScanResult
      try {
        r = await scanKeepPiece(code, mode, relayEventId)
      } catch (e) {
        const text = e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('freeGate.pieces.errors.generic')
        setLast({ ok: false, text })
        return { success: false, label: text }
      }
      const name = [r.productTitle, r.variantTitle && r.variantTitle !== 'Default Title' ? r.variantTitle : null]
        .filter(Boolean).join(' / ') || r.pieceCode || code
      if (r.result === 'ok') {
        const text = t(r.mode === 'keep' ? 'freeGate.pieces.toastKept' : 'freeGate.pieces.toastAside', { name })
        setLast({ ok: true, text, pieceId: r.pieceId })
        merge(r.summary)
        return { success: true, label: text }
      }
      const text = scanError(r)
      setLast({ ok: false, text })
      return { success: false, label: text }
    }),
  }))

  function scanError(r: Extract<KeepScanResult, { result: 'rejected' }>): string {
    const status = r.status ? t(`freeGate.pieces.status.${r.status}`, { defaultValue: r.status }) : ''
    const order = r.orderNumber ? t('freeGate.pieces.orderSuffix', { number: r.orderNumber }) : ''
    return t(`freeGate.pieces.errors.${r.code}`, { status, order, location: view?.location.name ?? '' })
  }

  if (loading) return <div className="py-8 flex justify-center"><Spinner /></div>
  if (!view) return error ? <p role="alert" className="text-small text-danger">{error}</p> : null

  const needed = view.aside + view.stillToPutAside
  const bd = view.alwaysKeptBreakdown

  return (
    <div className="flex flex-col gap-4" data-testid="keep-pieces-picker">
      <div className="flex flex-col gap-1">
        <p className="text-small text-muted">
          {t('freeGate.pieces.body', { limit: view.limit, alwaysKept: view.alwaysKept, room: view.room,
                                       location: view.location.name ?? '' })}
        </p>
        {view.alwaysKept > 0 && (
          <p className="text-caption text-muted" data-testid="keep-always-breakdown">
            {t('freeGate.pieces.breakdown', { reserved: bd.reserved, packed: bd.packed, damaged: bd.damaged, lost: bd.lost })}
          </p>
        )}
      </div>

      <div role="radiogroup" aria-label={t('freeGate.pieces.methodsLabel')}
        className="grid grid-cols-3 max-sm:grid-cols-1 gap-2">
        {METHODS.map(m => (
          <button key={m} type="button" role="radio" aria-checked={view.method === m} data-testid={`keep-method-${m}`}
            onClick={() => chooseMethod(m)}
            className={cn('rounded-xl border px-3 py-2.5 text-start text-small font-semibold transition-colors',
              view.method === m ? 'border-trace-blue bg-trace-blue/[0.08] text-primary' : 'border-line bg-surface text-muted hover:text-primary')}>
            {t(`freeGate.pieces.methods.${m}`)}
          </button>
        ))}
      </div>
      <p className="text-caption text-muted">{t(`freeGate.pieces.methodHints.${view.method}`)}</p>

      <Counter view={view} needed={needed} />

      {scanning && (
        <div className="flex flex-col gap-2" data-testid="keep-scan">
          <div className="flex items-center gap-2 justify-end"><PhoneScanButton /></div>
          <ScanShell scanner={scanner} placeholder={t('freeGate.pieces.scanPlaceholder')} />
          {last && (
            <div role="status" data-testid="keep-scan-last"
              className={cn('flex items-center gap-2 rounded-lg border px-3 py-2 text-small font-medium',
                last.ok ? 'border-success/40 bg-success/[0.08] text-success-text' : 'border-danger/40 bg-danger/[0.08] text-danger')}>
              {last.ok ? <CheckCircle2 size={16} aria-hidden /> : <XCircle size={16} aria-hidden />}
              <span className="flex-1 min-w-0"><bdi>{last.text}</bdi></span>
              {last.ok && last.pieceId && (
                <button type="button" className="underline font-semibold" data-testid="keep-scan-undo"
                  onClick={() => undo(last.pieceId!)}>{t('freeGate.pieces.undo')}</button>
              )}
            </div>
          )}
          <div className="flex flex-wrap items-center gap-3 text-caption text-muted">
            {view.keepScans > 0 && <span>{t('freeGate.pieces.keepScanned', { count: view.keepScans })}</span>}
            {view.asideScans > 0 && <span>{t('freeGate.pieces.asideScanned', { count: view.asideScans })}</span>}
            {(mode === 'keep' ? view.keepScans : view.asideScans) > 0 && (
              <button type="button" className="underline" onClick={() => clear(mode)}>{t('freeGate.pieces.clear')}</button>
            )}
          </div>
        </div>
      )}

      {error && <p role="alert" className="text-small text-danger" data-testid="keep-error">{error}</p>}

      <ul className="rounded-xl border border-line divide-y divide-line" data-testid="keep-variants">
        {view.variants.map(v => {
          const name = [v.productTitle, v.variantTitle && v.variantTitle !== 'Default Title' ? v.variantTitle : null]
            .filter(Boolean).join(' / ')
          const noRoom = view.method === 'variants' && !v.ticked && view.roomLeft <= 0 && view.kept > 0
          const disabled = view.method === 'variants' && !v.ticked && (v.tooBig || noRoom)
          return (
            <li key={v.variantId} className="flex items-center gap-3 px-3 py-2 min-h-[44px]" data-testid={`keep-variant-${v.variantId}`}>
              {view.method === 'variants' && (
                <input type="checkbox" checked={v.ticked} disabled={disabled} aria-label={name}
                  onChange={e => tick(v.variantId, e.target.checked)} />
              )}
              <span className="flex-1 min-w-0">
                <span className="block text-small text-primary truncate"><bdi>{name}</bdi></span>
                {view.method === 'variants' && disabled && (
                  <span className="block text-caption text-muted">
                    {noRoom ? t('freeGate.pieces.noRoom') : (
                      <>{t('freeGate.pieces.tooBig')}{' '}
                        <button type="button" className="underline text-trace-blue font-semibold"
                          data-testid={`keep-scan-part-${v.variantId}`}
                          onClick={() => chooseMethod('keep')}>{t('freeGate.pieces.scanPart')}</button></>
                    )}
                  </span>
                )}
              </span>
              <span className="text-caption text-muted tabular-nums whitespace-nowrap">
                {t('freeGate.pieces.keptOf', { kept: v.kept, count: v.inStock })}
              </span>
            </li>
          )
        })}
      </ul>

      {view.asideElsewhere > 0 && (
        <p className="text-caption text-muted" data-testid="keep-elsewhere">
          {t('freeGate.pieces.elsewhere', { count: view.asideElsewhere })}
        </p>
      )}

      {view.method === 'aside' && onDone && (
        <div><Button onClick={onDone} disabled={!view.fits}>{t('freeGate.pieces.done')}</Button></div>
      )}
    </div>
  )
}

function Counter({ view, needed }: { view: KeepPiecesView; needed: number }) {
  const { t } = useTranslation()
  const aside = view.method === 'aside'
  const pct = aside
    ? (needed > 0 ? Math.min(100, Math.round(100 * view.aside / needed)) : 100)
    : (view.room > 0 ? Math.min(100, Math.round(100 * view.kept / view.room)) : 100)
  return (
    <div className="flex flex-col gap-1.5" data-testid="keep-counter">
      <div className="flex items-center justify-between gap-3">
        <span className="text-body font-semibold text-primary tabular-nums" data-testid="keep-counter-text">
          {aside ? t('freeGate.pieces.asideCounter', { aside: view.aside, needed })
                 : t('freeGate.pieces.keptCounter', { kept: view.kept, room: view.room })}
        </span>
        <span className={cn('text-caption font-semibold', view.fits ? 'text-success-text' : 'text-warning-text')}
          data-testid="keep-fits">
          {view.fits ? t('freeGate.pieces.fits') : t('freeGate.pieces.notFits', { count: view.stillToPutAside })}
        </span>
      </div>
      <div className="h-2 rounded-full bg-line overflow-hidden" aria-hidden>
        <div className={cn('h-full rounded-full', view.fits ? 'bg-success' : 'bg-trace-blue')} style={{ width: `${pct}%` }} />
      </div>
    </div>
  )
}
