import { useCallback, useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { BostaReturnLocation, ReturnLocationsError, getReturnLocations } from '../../../api'
import { Button, cn } from '../../../components/ui'
import { EditedTag, RadioCards, SectionCard, SwitchRow } from './ui'

/**
 * Approval & pickup — how requests are approved (cards on the same autoApprove boolean), Bosta pickup booking and
 * where returns go back to. Booking can be switched ON only with Bosta connected and a return location — since Pass B
 * a location chosen in the same draft counts (the one save sends it in the same PUT, and the backend stores the
 * location first). Bosta's default is only suggested ("Use this location"), never filled in by itself. The reason
 * shows under it.
 */
export default function ApprovalSection({
  autoApprove, onAutoApprove, savedPickupBooking,
  bookingOn, onBooking, bookingDisabled, bookingNote, bookingError,
  savedLocationName, locationId, onLocation, locationError, edited, refundsOff = false,
}: {
  /** V281 — returns off: automatic approval doesn't apply (exchanges always wait for the merchant). */
  refundsOff?: boolean
  autoApprove: boolean
  onAutoApprove: (v: boolean) => void
  /** The saved booking switch — the auto-approve description says what happens with it (as before). */
  savedPickupBooking: boolean
  bookingOn: boolean
  onBooking: (v: boolean) => void
  bookingDisabled: boolean
  bookingNote?: string
  bookingError?: string
  savedLocationName: string | null
  locationId: string | null
  onLocation: (id: string) => void
  locationError?: string
  edited: { autoApprove: boolean; booking: boolean; location: boolean }
}) {
  const { t } = useTranslation()
  return (
    <SectionCard id="portal-approval" title={t('settings.portal.sections.approval.title')}
      description={t('settings.portal.sections.approval.description')}>
      <div className="px-6 py-5 space-y-3">
        <div className="flex items-center">
          <p id="portal-approval-mode" className="text-body font-semibold text-primary">{t('settings.portal.approval.title')}</p>
          {edited.autoApprove && <EditedTag />}
        </div>
        <RadioCards labelledBy="portal-approval-mode" value={autoApprove ? 'auto' : 'manual'} testId="approval-mode"
          onChange={v => onAutoApprove(v === 'auto')}
          options={[
            { value: 'manual', title: t('settings.portal.approval.manual'), description: t('settings.portal.approval.manualDesc') },
            { value: 'auto', title: t('settings.portal.approval.auto'),
              description: t(savedPickupBooking ? 'settings.portal.approval.autoDescBooking' : 'settings.portal.approval.autoDesc') },
          ]} />
        {refundsOff && (
          <p className="text-small text-muted rounded-lg bg-elevated px-3.5 py-3" data-testid="approval-exchanges-only">
            {t('settings.portal.approval.exchangesOnly')}
          </p>
        )}
      </div>

      <SwitchRow
        title={t('settings.portal.booking.title')}
        description={t('settings.portal.booking.description')}
        extra={edited.booking ? <EditedTag /> : undefined}
        checked={bookingOn}
        disabled={bookingDisabled}
        note={bookingNote}
        error={bookingError}
        onChange={onBooking}
      />

      <ReturnLocationRow savedName={savedLocationName} value={locationId} onChange={onLocation} error={locationError}
        edited={edited.location} />
    </SectionCard>
  )
}

/** "Returns go back to" — the tenant's Bosta pickup locations, loaded live. */
function ReturnLocationRow({
  savedName, value, onChange, error, edited,
}: { savedName: string | null; value: string | null; onChange: (id: string) => void; error?: string; edited: boolean }) {
  const { t } = useTranslation()
  const [locations, setLocations] = useState<BostaReturnLocation[] | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)

  const load = useCallback(async () => {
    setLoadError(null)
    setLocations(null)
    try {
      setLocations(await getReturnLocations())
    } catch (e) {
      setLoadError(e instanceof ReturnLocationsError && e.code ? e.code : 'generic')
    }
  }, [])

  useEffect(() => { load() }, [load])

  // Nothing saved yet: Bosta's default is SHOWN, not filled in — the draft stays equal to saved (no unsaved change)
  // until the merchant picks it ("Use this location") or another one.
  const defaultLocation = locations?.find(l => l.isDefault) ?? null

  const label = (l: BostaReturnLocation) => {
    const name = l.cityName ? `${l.name} · ${l.cityName}` : l.name
    return l.isDefault ? t('settings.portal.returnLocation.default', { name }) : name
  }

  return (
    <div className="px-6 py-5 flex flex-wrap items-start justify-between gap-x-6 gap-y-3" data-testid="return-location-row">
      <div className="min-w-0 flex-1 basis-60">
        <div className="flex items-center">
          <label htmlFor="portal-return-location" className="text-body font-semibold text-primary block">
            {t('settings.portal.returnLocation.label')}
          </label>
          {edited && <EditedTag />}
        </div>
        <p id="portal-return-location-help" className="text-small text-muted mt-0.5">{t('settings.portal.returnLocation.help')}</p>
      </div>
      <div className="flex-1 basis-72 max-w-md space-y-2">
        {loadError ? (
          <div className="space-y-2">
            <p className="text-small text-critical" role="alert" data-testid="return-location-error">
              {t(`settings.portal.returnLocation.errors.${loadError}`, {
                defaultValue: t('settings.portal.returnLocation.errors.generic'),
              })}
            </p>
            {savedName && (
              <p className="text-small text-muted"><bdi>{t('settings.portal.returnLocation.saved', { name: savedName })}</bdi></p>
            )}
            {loadError !== 'NO_BOSTA_ACCOUNT' && (
              <Button variant="outline" size="sm" onClick={load}>{t('settings.portal.returnLocation.retry')}</Button>
            )}
          </div>
        ) : locations === null ? (
          <p className="text-small text-muted" aria-busy="true">{t('settings.portal.returnLocation.loading')}</p>
        ) : locations.length === 0 ? (
          <p className="text-small text-muted">{t('settings.portal.returnLocation.empty')}</p>
        ) : (
          <>
          {!value && defaultLocation && (
            <div className="rounded-md border border-warning/40 bg-warning/10 px-3 py-2.5 space-y-2" data-testid="default-location-hint">
              <p className="text-small text-primary font-semibold"><bdi>{label(defaultLocation)}</bdi></p>
              <p className="text-small text-muted">{t('settings.portal.returnLocation.notSaved')}</p>
              <Button variant="outline" size="sm" onClick={() => onChange(defaultLocation.id)}>
                {t('settings.portal.returnLocation.useThis')}
              </Button>
            </div>
          )}
          <select
            id="portal-return-location"
            className={cn('input w-full', error && 'border-critical')}
            aria-invalid={!!error}
            aria-describedby="portal-return-location-help"
            value={value ?? ''}
            onChange={e => { if (e.target.value) onChange(e.target.value) }}
          >
            {!value && <option value="" disabled>{t('settings.portal.returnLocation.label')}</option>}
            {locations.map(l => <option key={l.id} value={l.id}>{label(l)}</option>)}
          </select>
          </>
        )}
        {error && <p className="text-small text-critical" role="alert" data-testid="error-returnLocationId">{error}</p>}
      </div>
    </div>
  )
}
