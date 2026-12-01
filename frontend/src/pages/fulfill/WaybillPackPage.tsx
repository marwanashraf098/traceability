import { useCallback, useEffect, useState } from 'react'
import { Link, useNavigate, useSearchParams } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import { ChevronRight, Layers, Printer, ScanLine } from 'lucide-react'
import Layout from '../../components/Layout'
import { Alert, Button, Skeleton, StatCard } from '../../components/ui'
import {
  getFulfillQueue, getPackSummary, getRoleFromToken, startPackSession, TransferCommandError,
  FulfillQueueRow, PackSessionView,
} from '../../api'
import PrintWaybillsDialog from './PrintWaybillsDialog'
import PrintForPackingDialog from './PrintForPackingDialog'
import { useCapabilities } from '../../capabilities'
import PackSessionScreen from './PackSessionScreen'
import SessionSummaryScreen from './SessionSummaryScreen'
import { PrintBatchesToday, PrintedNotPacked } from './PackLists'
import { PackedOrdersList } from './PackedOrdersList'
import { RepackBanner } from './RepackBanner'
import { FulfillSearchBox, SectionResult, searchSummary } from './FulfillSearchBox'
import { TourHelpButton } from '../../tours/TourCard'
import { ExchangesToMapSection, useExchangesToMap } from './ExchangesToMap'

// Pick & Pack S3/S4 — the Pick & Pack page in waybill-scan mode (design/pick-pack-waybill-mockup/
// Main.html: header, tiles, print batches today, printed but not packed). Three internal views:
// the page itself (inside <Layout>), the pack session and its end-of-session summary (both
// full-screen, no <Layout>). The summary's session id is kept in the URL (?summary=<id>) so a
// reload lands on it again.

export default function WaybillPackPage() {
  const { i18n, t } = useTranslation()
  const [session, setSession] = useState<PackSessionView | null>(null)
  const [searchParams, setSearchParams] = useSearchParams()
  const summaryId = searchParams.get('summary')
  const [starting, setStarting] = useState(false)
  const [startError, setStartError] = useState<string | null>(null)

  if (session) {
    const endedId = session.id
    return <PackSessionScreen initial={session} onEnded={() => { setSession(null); setSearchParams({ summary: endedId }) }} />
  }
  if (summaryId) {
    return (
      <SessionSummaryScreen
        sessionId={summaryId}
        starting={starting}
        startError={startError}
        onBack={() => { setStartError(null); setSearchParams({}) }}
        onNewSession={async () => {
          if (starting) return
          setStarting(true)
          setStartError(null)
          try {
            const s = await startPackSession()
            setSearchParams({})
            setSession(s)
          } catch (e) {
            setStartError(e instanceof TransferCommandError
              ? (i18n.language === 'ar' ? e.messageAr : e.messageEn) : t('fulfill.waybill.session.error'))
          } finally {
            setStarting(false)
          }
        }}
      />
    )
  }
  return <WaybillMain onSession={setSession} />
}

function WaybillMain({ onSession }: { onSession: (s: PackSessionView) => void }) {
  // S5: the Fulfill search — one query for the three sections; each answers with what it found for that query.
  const [search, setSearch] = useState('')
  const [results, setResults] = useState<{ batches?: SectionResult; notPacked?: SectionResult; packed?: SectionResult }>({})
  const found = searchSummary(search, [results.batches, results.notPacked, results.packed])
  const { t, i18n } = useTranslation()
  const navigate = useNavigate()
  const [searchParams] = useSearchParams()
  const [queue, setQueue] = useState<FulfillQueueRow[] | null>(null)
  const [packedToday, setPackedToday] = useState<number | null>(null)
  const [openSessionId, setOpenSessionId] = useState<string | null>(null)
  const [showPrint, setShowPrint] = useState(false)
  const [starting, setStarting] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [listsKey, setListsKey] = useState(0)
  // 2026-11-16 — Bosta exchanges of pre-connect orders still to be mapped (nothing to scan until they are).
  const exchangesToMap = useExchangesToMap(listsKey)
  // Switch on: ONE "Print" (waybills + piece labels — label printing in waybill mode). Off: exactly as before.
  const { flexibleLabeling } = useCapabilities()
  const isOwner = getRoleFromToken() === 'owner'

  const load = useCallback(async () => {
    try {
      const [q, s] = await Promise.all([getFulfillQueue(), getPackSummary()])
      setQueue(q ?? [])
      setPackedToday(s?.packedToday ?? 0)
      setOpenSessionId(s?.openSessionId ?? null)
    } catch {
      setQueue([])
      setError(t('fulfill.waybill.session.error'))
    }
  }, [t])

  useEffect(() => { load() }, [load])

  async function start() {
    if (starting) return
    setStarting(true)
    setError(null)
    try {
      onSession(await startPackSession())
    } catch (e) {
      setError(e instanceof TransferCommandError
        ? (i18n.language === 'ar' ? e.messageAr : e.messageEn)
        : t('fulfill.waybill.session.error'))
    } finally {
      setStarting(false)
    }
  }

  const ready = (queue ?? []).filter(o => !o.is_self_pickup && o.status !== 'self_pickup_pending')
  const printed = ready.filter(o => o.awb_printed).length
  const selfPickup = (queue ?? []).filter(o => o.is_self_pickup || o.status === 'self_pickup_pending').length

  return (
    <Layout>
      <div data-testid="waybill-pack-page" className="space-y-6">
        <div className="flex flex-wrap items-start justify-between gap-4">
          <div>
            <div className="flex items-center gap-2">
            <h1 className="text-h1 text-primary">{t('fulfill.title')}</h1>
            <TourHelpButton tourId="pick_pack_mode" />
          </div>
            <div className="flex flex-wrap items-center gap-2 mt-1.5">
              <span className="inline-flex items-center gap-1.5 text-caption font-semibold text-trace-blue bg-trace-blue/[0.10] border border-trace-blue/30 rounded-full px-2.5 py-0.5">
                <ScanLine size={12} strokeWidth={2} />
                {t('fulfill.waybill.modeChip')}
              </span>
              {isOwner && (
                <Link to="/settings?tab=pickpack" className="text-caption text-muted hover:text-primary underline-offset-2 hover:underline">
                  {t('fulfill.waybill.changeInSettings')}
                </Link>
              )}
            </div>
          </div>
          <div className="flex items-center gap-3">
            {flexibleLabeling ? (
              <Button variant="secondary" iconStart={Printer} onClick={() => setShowPrint(true)} disabled={ready.length === 0}>
                {t('fulfill.print.button')}
              </Button>
            ) : (
              <Button variant="secondary" iconStart={Printer} onClick={() => setShowPrint(true)} disabled={ready.length === 0}>
                {t('fulfill.printBatch.button')}
              </Button>
            )}
            {/* The same pick list as the queue page (every pickable order); a print batch's own list stays
                on PrintWaybillsDialog (?batch=). */}
            <Button variant="secondary" iconStart={Layers} onClick={() => navigate('/fulfill/gather')}>
              {t('fulfill.gatherBtn')}
            </Button>
            <Button iconStart={ScanLine} loading={starting} onClick={start}>
              {openSessionId ? t('fulfill.waybill.resumeSession') : t('fulfill.waybill.startSession')}
            </Button>
          </div>
        </div>

        {/* ClickUp 123ru7v2cc2: reloads with the page's lists (page load, after a session, after an unpack). */}
        <RepackBanner refreshKey={listsKey} />

        {error && <Alert tone="critical" title={error} />}

        {queue === null ? (
          <div className="grid grid-cols-2 lg:grid-cols-4 gap-4">
            {Array.from({ length: 4 }).map((_, i) => <Skeleton key={i} className="h-28 rounded-2xl" />)}
          </div>
        ) : (
          <div className="grid grid-cols-2 lg:grid-cols-4 gap-4" data-testid="waybill-tiles">
            <StatCard label={t('fulfill.waybill.tiles.ready')} value={ready.length} accent />
            <StatCard label={t('fulfill.waybill.tiles.printed')} value={printed} />
            <StatCard label={t('fulfill.waybill.tiles.notPrinted')} value={ready.length - printed}
              tone={ready.length - printed > 0 ? 'warning' : undefined} />
            <StatCard label={t('fulfill.waybill.tiles.packedToday')} value={packedToday ?? 0} tone="success" />
          </div>
        )}

        {selfPickup > 0 && (
          <Link
            to="/fulfill?view=self-pickup"
            className="card p-4 flex items-center justify-between gap-3 hover:bg-elevated transition-colors"
            data-testid="self-pickup-entry"
          >
            <span>
              <span className="block text-body font-semibold text-primary">
                {t('fulfill.waybill.selfPickup', { count: selfPickup })}
              </span>
              <span className="block text-small text-muted">{t('fulfill.waybill.selfPickupHint')}</span>
            </span>
            <ChevronRight size={16} strokeWidth={2} className="text-muted rtl:rotate-180" />
          </Link>
        )}

        <ExchangesToMapSection rows={exchangesToMap} />
        <FulfillSearchBox onSearch={setSearch} />
        {found.empty && (
          <p className="text-small text-muted py-6 text-center card" data-testid="fulfill-search-empty">
            {t('fulfill.search.noMatch', { q: search })}
          </p>
        )}
        <PrintBatchesToday refreshKey={listsKey} query={search} onResult={r => setResults(x => ({ ...x, batches: r }))} />
        <PrintedNotPacked refreshKey={listsKey} query={search} highlightOrderId={found.highlightOrderId}
          onResult={r => setResults(x => ({ ...x, notPacked: r }))} />
        <PackedOrdersList refreshKey={listsKey} focusOrderId={searchParams.get('order')} query={search}
          highlightOrderId={found.highlightOrderId} onResult={r => setResults(x => ({ ...x, packed: r }))}
          onUnpacked={() => { load(); setListsKey(k => k + 1) }} />
      </div>

      {showPrint && flexibleLabeling && (
        <PrintForPackingDialog
          onClose={didPrint => { setShowPrint(false); if (didPrint) { load(); setListsKey(k => k + 1) } }} />
      )}
      {showPrint && !flexibleLabeling && (
        <PrintWaybillsDialog
          newCount={ready.length - printed}
          allCount={ready.length}
          onClose={didPrint => { setShowPrint(false); if (didPrint) { load(); setListsKey(k => k + 1) } }}
        />
      )}
    </Layout>
  )
}
