import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import {
  ShopifyReturnsSyncSettings, TransferCommandError, getShopifyReturnsSync, setShopifyExchangeHold, setShopifyReturnsSync,
} from '../../api'
import { Toggle, useToast } from '../../components/ui'
import { SavesRightAway } from './portal/ui'

/**
 * Shopify-native returns S5a — "Create returns in Shopify" (Settings › Returns portal). Shown only when the backend
 * says visible (the tenant is in the rollout list); saves right away; only the owner can switch it.
 */
export default function ShopifyReturnsSyncCard({ owner }: { owner: boolean }) {
  const { t, i18n } = useTranslation()
  const { toast } = useToast()
  const [s, setS] = useState<ShopifyReturnsSyncSettings | null>(null)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    let live = true
    getShopifyReturnsSync().then(r => { if (live) setS(r) }).catch(() => { if (live) setS(null) })
    return () => { live = false }
  }, [])

  if (!s || s.visible !== true) return null
  const k = 'settings.portal.shopifySync'

  async function change(v: boolean) {
    setBusy(true)
    try {
      setS(await setShopifyReturnsSync(v))
      toast({ tone: 'success', message: t(v ? `${k}.turnedOn` : `${k}.turnedOff`) })
    } catch (e) {
      toast({ tone: 'error', message: e instanceof TransferCommandError
        ? (i18n.language === 'ar' ? e.messageAr : e.messageEn) : t(`${k}.saveFailed`) })
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="rounded-2xl border border-line bg-surface p-5 space-y-2" data-testid="shopify-returns-sync-card">
      <p className="text-body font-semibold text-primary">{t(`${k}.title`)}{owner && <SavesRightAway />}</p>
      <p className="text-small text-muted">{t(`${k}.body`)}</p>
      <Toggle checked={!!s.enabled} onChange={change} disabled={!owner || busy} label={t(`${k}.toggle`)} />
      {s.enabled && s.permissionGranted === false && (
        <p className="text-small text-warning-text" data-testid="shopify-returns-sync-permission">{t(`${k}.permissionMissing`)}</p>
      )}
      {s.enabled && <p className="text-caption text-muted">{t(`${k}.fromNowOn`)}</p>}
      {s.exchangeHold && <ExchangeHoldControls s={s} owner={owner} onSaved={setS} />}
    </section>
  )
}

const RELEASE_DAYS = Array.from({ length: 30 }, (_, i) => i + 1)

/** R4 — "Put exchange items aside in Shopify" + "Release held exchange items if not approved within N days". */
function ExchangeHoldControls({ s, owner, onSaved }: {
  s: ShopifyReturnsSyncSettings
  owner: boolean
  onSaved: (s: ShopifyReturnsSyncSettings) => void
}) {
  const { t, i18n } = useTranslation()
  const { toast } = useToast()
  const [busy, setBusy] = useState(false)
  const h = s.exchangeHold!
  const k = 'settings.portal.exchangeHold'

  async function save(enabled: boolean, releaseDays: number | null, message: string) {
    setBusy(true)
    try {
      onSaved(await setShopifyExchangeHold(enabled, releaseDays))
      toast({ tone: 'success', message: t(message) })
    } catch (e) {
      toast({ tone: 'error', message: e instanceof TransferCommandError
        ? (i18n.language === 'ar' ? e.messageAr : e.messageEn) : t('settings.portal.shopifySync.saveFailed') })
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="mt-3 space-y-2 border-t border-line pt-3" data-testid="shopify-exchange-hold">
      <p className="text-body font-semibold text-primary">{t(`${k}.title`)}</p>
      <p className="text-small text-muted">{t(`${k}.body`)}</p>
      <Toggle checked={h.enabled} disabled={!owner || busy || (!h.enabled && !s.enabled)} label={t(`${k}.toggle`)}
        onChange={v => save(v, h.releaseDays, v ? `${k}.turnedOn` : `${k}.turnedOff`)} />
      {!s.enabled && <p className="text-caption text-muted" data-testid="shopify-exchange-hold-needs-returns">{t(`${k}.needsReturns`)}</p>}
      {h.enabled && !h.permissionGranted && (
        <p className="text-small text-warning-text" data-testid="shopify-exchange-hold-permission">{t(`${k}.permissionMissing`)}</p>
      )}
      {h.enabled && (
        <label className="block space-y-1">
          <span className="text-small text-secondary">{t(`${k}.releaseLabel`)}</span>
          <select className="input w-full max-w-md py-1" data-testid="shopify-exchange-hold-release"
            value={h.releaseDays == null ? 'keep' : String(h.releaseDays)} disabled={!owner || busy}
            onChange={e => save(true, e.target.value === 'keep' ? null : Number(e.target.value), `${k}.saved`)}>
            {RELEASE_DAYS.map(d => <option key={d} value={String(d)}>{t(`${k}.releaseAfter`, { count: d })}</option>)}
            <option value="keep">{t(`${k}.keep`)}</option>
          </select>
        </label>
      )}
    </div>
  )
}
