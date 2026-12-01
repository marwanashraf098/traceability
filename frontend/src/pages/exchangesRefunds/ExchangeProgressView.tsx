import { ReactNode, useState } from 'react'
import { useTranslation } from 'react-i18next'
import FeeBreakdown from './FeeBreakdown'
import OwedPayment from './OwedPayment'
import ItemPhotos from './ItemPhotos'
import { Check } from 'lucide-react'
import { bookExchangeNow, ReturnRequestDetail, TransferCommandError } from '../../api'
import { Button, cn, useToast } from '../../components/ui'
import { dateTimeLabel } from './requestFormat'
import { CloseDialog, ReplacementCameBack, UntrackedArrivedControls } from './RequestLifecycle'
import { BookingState } from './ReturnRequestDrawer'
import CustomerRefundChoice from './CustomerRefundChoice'
import ManualCourierPanel from './ManualCourierPanel'
import LookupExchangePanel from './LookupExchangePanel'
import { replacementLabel } from './replacementLabel'

/**
 * Step 5c (mockup X5) — an approved exchange request: what goes out, the Bosta exchange trip,
 * and its progress, derived from the request, the Traced exchange (internal replacement order +
 * its forward leg) and the old item's intake. Nothing here is stored as a stage of its own.
 *
 * Approved → Exchange trip booked (AWB) → Replacement being packed → Replacement with courier →
 * Swapped at the door → Old item scanned in → Exchanged.
 */
type StepState = 'done' | 'current' | 'todo'
type Step = { key: string; label: string; state: StepState; meta?: ReactNode }

const OPEN = ['approved', 'pickup_booked', 'received']
const PACKED_ORDER = ['packed', 'awaiting_pickup', 'with_courier', 'delivered']
const LEFT_SHIPMENT = ['with_courier', 'delivered', 'returning', 'returned', 'exception', 'lost']

export default function ExchangeProgressView({
  detail, onReload, onBookingStarted,
}: {
  detail: ReturnRequestDetail
  onReload: () => Promise<void>
  /** The drawer's "Booking…" refresh, started after Book now / Retry / confirm. */
  onBookingStarted?: () => void
}) {
  const { t, i18n } = useTranslation()
  const { toast } = useToast()
  const [booking, setBooking] = useState(false)
  const [closing, setClosing] = useState(false)
  const item = detail.items[0]
  const ex = detail.exchange ?? null
  const open = OPEN.includes(detail.status)
  const history = detail.history ?? []
  const eventAt = (type: string) => history.find(e => e.type === type)?.occurredAt ?? null
  const when = (iso: string | null | undefined) => (iso ? dateTimeLabel(i18n.language, iso) : null)

  // G4b: an exchange the merchant books with their own courier (detail.otherCourier) — the replacement exists from
  // approval, so "booked" means its outbound waybill was entered; no Bosta booking row.
  const generic = detail.otherCourier != null
  const carrier = detail.otherCourier?.carrierName ?? detail.otherCourier?.forwardCarrierName ?? null
  const booked = generic ? ex?.trackingNumber != null
    : ex != null || detail.bookingStatus === 'booked' || detail.bookingStatus === 'needs_review'
  const packed = ex != null && (PACKED_ORDER.includes(ex.orderStatus ?? '') || LEFT_SHIPMENT.includes(ex.shipmentState ?? ''))
  const withCourier = ex != null && (ex.withCourierAt != null || LEFT_SHIPMENT.includes(ex.shipmentState ?? ''))
  const swapped = ex != null && ex.shipmentState === 'delivered'
  const scanned = item?.itemStatus === 'arrived' || item?.itemStatus === 'done'
  const exchanged = detail.status === 'exchanged'

  const flags: Array<[string, boolean, ReactNode?]> = [
    ['approved', detail.decidedAt != null, [when(detail.decidedAt), detail.decidedByName].filter(Boolean).join(' · ')],
    ['booked', booked, booked
      ? [when(eventAt('pickup_booked')), generic ? carrier : t('exchangesRefunds.requests.exchange.progress.byTraced')]
          .filter(Boolean).join(' · ')
      : undefined],
    ['packing', packed],
    ['withCourier', withCourier, when(ex?.withCourierAt)],
    ['swapped', swapped, when(ex?.deliveredAt)],
    ['scanned', scanned, when(item?.arrivedAt)],
    ['exchanged', exchanged, when(eventAt('exchanged'))],
  ]
  // C2: an exchange made in Lookup is never packed — its reserved piece goes to the courier when the waybill is entered.
  if (detail.otherCourier?.replacement?.lookupExchange) flags.splice(flags.findIndex(f => f[0] === 'packing'), 1)
  const firstTodo = open ? flags.findIndex(f => !f[1]) : -1
  const steps: Step[] = flags.map(([key, done, meta], i) => ({
    key,
    label: t(`exchangesRefunds.requests.exchange.progress.${generic && (key === 'booked' || key === 'swapped') ? key + 'Other' : key}`),
    state: done ? 'done' : i === firstTodo ? 'current' : 'todo',
    meta: done ? (meta || undefined)
      : i === firstTodo && key === 'packing' && ex != null ? t('exchangesRefunds.requests.exchange.progress.packingNow')
        : undefined,
  }))

  async function bookNow() {
    setBooking(true)
    let started = false
    try {
      await bookExchangeNow(detail.id)
      toast({ tone: 'success', message: t('exchangesRefunds.requests.exchange.progress.bookNowDone') })
      started = onBookingStarted != null
      onBookingStarted?.()
    } catch (e) {
      // A typed refusal (e.g. REVIEW_MODE_UNAVAILABLE) says why; anything else stays generic.
      toast({ tone: 'error', message: e instanceof TransferCommandError
        ? (i18n.language === 'ar' ? e.messageAr : e.messageEn)
        : t('exchangesRefunds.requests.drawer.actionFailed') })
    } finally {
      setBooking(false)
      if (!started) await onReload()
    }
  }

  const bookingProblem = !generic && detail.bookingStatus != null && detail.bookingStatus !== 'booked'

  return (
    <>
      <div className="flex-1 overflow-y-auto p-6 space-y-5" data-testid="exchange-progress-body">
        {/* S5: the replacement came back after it was delivered — until the request ends. */}
        {['approved', 'pickup_booked', 'received'].includes(detail.status) && <ReplacementCameBack detail={detail} />}
        {item && (
          <section className="rounded-xl border border-line bg-elevated px-4 py-3 space-y-1" data-testid="exchange-summary-card">
            <p className="text-body font-semibold text-primary">
              <bdi>{item.productTitle}</bdi>
              {item.variantTitle && <> · <bdi>{item.variantTitle}</bdi></>}
              {' '}<span aria-hidden="true" className="inline-block rtl:rotate-180">→</span>{' '}
              {/* 2026-11-13: another product is named in full; a same-product swap keeps "→ <variant>". */}
              <bdi data-testid="exchange-summary-replacement">
                {item.replacementProductTitle != null ? replacementLabel(item) : item.replacementVariantTitle}
              </bdi>
            </p>
            <ItemPhotos requestId={detail.id} item={item} />
            {/* 2026-12-01: an exchange with several items (multi-item / combined requests) lists each one. */}
            {detail.items.slice(1).map(it => (
              <p key={it.id} className="text-body font-semibold text-primary" data-testid="exchange-summary-extra">
                <bdi>{it.productTitle}</bdi>
                {it.variantTitle && <> · <bdi>{it.variantTitle}</bdi></>}
                {' '}<span aria-hidden="true" className="inline-block rtl:rotate-180">→</span>{' '}
                <bdi>{it.replacementProductTitle != null ? replacementLabel(it) : it.replacementVariantTitle}</bdi>
              </p>
            ))}
            {generic && ex?.orderNumber && (
              <p className="text-small text-secondary" data-testid="exchange-trip-line">
                {t('exchangesRefunds.requests.exchange.progress.order')}{' '}
                <bdi className="font-mono" dir="ltr" data-testid="exchange-order-number">{ex.orderNumber}</bdi>
              </p>
            )}
            {!generic && (detail.bostaTrackingNumber || ex?.orderNumber) && (
              <p className="text-small text-secondary" data-testid="exchange-trip-line">
                {detail.bostaTrackingNumber && (
                  <>
                    {t('exchangesRefunds.requests.exchange.progress.trip')}{' '}
                    <bdi className="font-mono" dir="ltr">AWB {detail.bostaTrackingNumber}</bdi>
                  </>
                )}
                {detail.bostaTrackingNumber && ex?.orderNumber && ' · '}
                {ex?.orderNumber && (
                  <>
                    {t('exchangesRefunds.requests.exchange.progress.order')}{' '}
                    <bdi className="font-mono" dir="ltr" data-testid="exchange-order-number">{ex.orderNumber}</bdi>
                  </>
                )}
              </p>
            )}
          </section>
        )}

        {/* Step 6b — an untracked old item has no label to scan: it's marked Arrived here (or on the parcel card). */}
        {item && item.tracked === false && (item.itemStatus === 'awaiting' || item.arrivedCondition != null) && (
          <section className="rounded-lg border border-line px-4 py-3 flex flex-wrap items-center gap-3" data-testid="exchange-untracked-old-item">
            <div className="flex-1 min-w-0">
              <p className="text-body font-semibold text-primary">{t('exchangesRefunds.requests.untracked.oldItem')}</p>
              <p className="text-small text-muted">
                {item.arrivedCondition
                  ? t(item.arrivedCondition === 'damaged' ? 'exchangesRefunds.requests.outcome.damaged' : 'exchangesRefunds.requests.outcome.toReceive')
                  : t('exchangesRefunds.requests.untracked.notTrackedHint')}
              </p>
            </div>
            <UntrackedArrivedControls detail={detail} item={item} onChanged={onReload} />
          </section>
        )}

        {detail.bookNowAvailable && (
          <div className="rounded-lg border border-info/30 bg-info/[0.08] px-4 py-3 flex items-center gap-3" data-testid="book-now">
            <p className="text-small text-primary flex-1 min-w-0">{t('exchangesRefunds.requests.exchange.progress.bookNowHint')}</p>
            <Button size="sm" loading={booking} disabled={booking} onClick={bookNow}>
              {t('exchangesRefunds.requests.exchange.progress.bookNow')}
            </Button>
          </div>
        )}

        {generic && detail.bookingStatus === 'manual' && (
          <dl className="grid grid-cols-2 gap-x-4 gap-y-3" data-testid="exchange-manual">
            {/* C2: an exchange made in Lookup — the reserved piece, its warning and Cancel exchange */}
            {detail.otherCourier?.replacement?.lookupExchange && <LookupExchangePanel detail={detail} onChanged={onReload} />}
            <ManualCourierPanel detail={detail} onChanged={onReload} />
          </dl>
        )}

        {bookingProblem && (
          <section className="text-body" data-testid="exchange-booking">
            <h3 className="text-body font-semibold text-primary mb-1.5">{t('exchangesRefunds.requests.exchange.progress.bookingLabel')}</h3>
            {detail.bookingStatus === 'pending'
              ? <p className="text-secondary" data-testid="booking-pending">{t('exchangesRefunds.requests.drawer.bookingPending')}</p>
              : <BookingState detail={detail} onChanged={onReload} onBookingStarted={onBookingStarted} />}
          </section>
        )}

        {detail.status === 'closed' && detail.closeReason && (
          <section data-testid="request-close-reason">
            <h3 className="text-body font-semibold text-primary mb-1">{t('exchangesRefunds.requests.drawer.closeReason')}</h3>
            <p className="text-body text-primary">{t(`exchangesRefunds.requests.closeReasons.${detail.closeReason}`)}</p>
            {detail.closeNote && <p className="text-body text-secondary whitespace-pre-wrap mt-1" dir="auto">{detail.closeNote}</p>}
          </section>
        )}

        <FeeBreakdown detail={detail} onChanged={onReload} />
        <OwedPayment detail={detail} onChanged={onReload} />

        <CustomerRefundChoice detail={detail} />

        <section>
          <h3 className="text-body font-semibold text-primary mb-3">{t('exchangesRefunds.requests.exchange.progress.title')}</h3>
          <ol className="space-y-0" data-testid="exchange-steps">
            {steps.map((s, i) => (
              <li key={s.key} className="flex gap-3" data-testid={`exchange-step-${s.key}`} data-state={s.state}>
                <div className="flex flex-col items-center">
                  <span className={cn('w-[22px] h-[22px] rounded-full flex items-center justify-center flex-shrink-0',
                    s.state === 'done' && 'bg-success text-white',
                    s.state === 'current' && 'border-2 border-accent',
                    s.state === 'todo' && 'border-2 border-line')} aria-hidden="true">
                    {s.state === 'done' && <Check size={13} strokeWidth={3} />}
                  </span>
                  {i < steps.length - 1 && (
                    <span className={cn('w-0.5 flex-1 min-h-[14px]', s.state === 'done' ? 'bg-success' : 'bg-line')} aria-hidden="true" />
                  )}
                </div>
                <div className="pb-3 min-w-0 -mt-0.5">
                  <p className={cn('text-body',
                    s.state === 'done' && 'font-semibold text-primary',
                    s.state === 'current' && 'font-semibold text-accent',
                    s.state === 'todo' && 'text-secondary')}>
                    {s.label}
                    {s.state !== 'todo' && <span className="sr-only"> — {t(`exchangesRefunds.requests.exchange.progress.state.${s.state}`)}</span>}
                  </p>
                  {s.meta && <p className="text-small text-muted"><bdi>{s.meta}</bdi></p>}
                </div>
              </li>
            ))}
          </ol>
        </section>
      </div>

      {open && (
        <div className="p-5 border-t border-line flex justify-end" data-testid="close-footer">
          <Button variant="outline" className="!border-critical/40 !text-critical hover:!bg-critical/5" onClick={() => setClosing(true)}>
            {t('exchangesRefunds.requests.drawer.closeRequest')}
          </Button>
        </div>
      )}
      {closing && open && <CloseDialog detail={detail} onClose={() => setClosing(false)} onDone={onReload} />}
    </>
  )
}
