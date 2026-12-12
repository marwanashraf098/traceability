import { useEffect, useState, type FormEvent } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import { CheckCircle2, Store } from 'lucide-react'
import AuthLayout from '../../components/AuthLayout'
import { Button, Checkbox, Input } from '../../components/ui'
import {
  refreshAccessToken, shopifyPendingLinkConfirm, shopifyPendingLinkPreview, shopifyPendingLinkPublicPreview,
  shopifyPendingLinkSignup, TransferCommandError,
} from '../../api'
import { getAccessToken, setAccessToken } from '../../auth'
import { ErrorAlert } from '../settings/connections/ConnectAlerts'

// /connect/shopify#link=<nonce>[&from=shopify_admin] — where a Shopify install that Traced could not attach to an
// account lands (Build D's embedded "I already have a Traced account", and since Shopify 2.2.2 the non-embedded
// install of a store no account owns yet).
//
//   Signed in  → "Connect <shop> to <business>?" → the existing confirm (owner only). A link from inside Shopify admin
//                (from=shopify_admin) goes back there; any other link stays in Traced (Settings → Connections).
//   Signed out → the shop, a signup form ("Create your Traced account") and "Already have an account? Sign in".
//                The signup creates the account with the store linked and signs the owner in; the onboarding gate
//                then asks for the warehouse address as after any signup.
//
// The link is a secret: it arrives in the URL FRAGMENT (never sent to a server, never in a log), is kept in
// sessionStorage for the trip through /login, and is removed from the address bar at once. No typed shop domain.

type State =
  | { kind: 'loading' }
  | { kind: 'confirm'; shop: string; business: string }
  | { kind: 'connecting'; shop: string; business: string }
  | { kind: 'signup'; shop: string }
  | { kind: 'done'; shop: string; toShopify: boolean }
  | { kind: 'invalid' }
  | { kind: 'notOwner' }
  | { kind: 'error'; message: string }

export const SHOPIFY_ADMIN = 'https://admin.shopify.com'
export const PENDING_LINK_STORAGE_KEY = 'traced.shopifyPendingLink'

interface PendingLink { link: string; fromShopifyAdmin: boolean }

/**
 * Reads the link from the fragment (or the old ?link= query an already-open tab may still carry), saves it for the
 * trip through /login and strips it from the address bar. With nothing in the URL, the saved link (back from /login).
 */
export function takePendingLink(): PendingLink | null {
  const hash = new URLSearchParams(window.location.hash.replace(/^#/, ''))
  const query = new URLSearchParams(window.location.search)
  const link = hash.get('link') || query.get('link') || ''
  if (link) {
    const fromShopifyAdmin = (hash.get('from') ?? query.get('from')) === 'shopify_admin'
    const found = { link, fromShopifyAdmin }
    try { sessionStorage.setItem(PENDING_LINK_STORAGE_KEY, JSON.stringify(found)) } catch { /* private mode */ }
    window.history.replaceState(window.history.state, '', window.location.pathname)
    return found
  }
  try {
    const saved = JSON.parse(sessionStorage.getItem(PENDING_LINK_STORAGE_KEY) ?? 'null') as PendingLink | null
    if (saved && typeof saved.link === 'string' && saved.link) return { link: saved.link, fromShopifyAdmin: !!saved.fromShopifyAdmin }
  } catch { /* unreadable → no link */ }
  return null
}

function forgetPendingLink() {
  try { sessionStorage.removeItem(PENDING_LINK_STORAGE_KEY) } catch { /* nothing to remove */ }
}

/** Local Egyptian mobile after the fixed +20 prefix, as on /signup. */
const EGYPT_LOCAL_MOBILE = /^1[0-9]{9}$/

export default function ConnectShopify({ onNavigate }: {
  /** Leaves Traced for Shopify admin — window.location by default; a seam for tests. */
  onNavigate?: (url: string) => void
}) {
  const { t, i18n } = useTranslation()
  const isAr = i18n.language === 'ar'
  const routerNavigate = useNavigate()
  const [pending] = useState(takePendingLink)
  const link = pending?.link ?? ''
  const [state, setState] = useState<State>({ kind: 'loading' })
  const leave = onNavigate ?? ((url: string) => { window.location.href = url })

  function fail(err: unknown) {
    if (err instanceof TransferCommandError) {
      if (err.code === 'PENDING_LINK_INVALID') { forgetPendingLink(); return setState({ kind: 'invalid' }) }
      return setState({ kind: 'error', message: isAr ? err.messageAr : err.messageEn })
    }
    if (err instanceof Error && err.message.startsWith('403')) return setState({ kind: 'notOwner' })
    setState({ kind: 'error', message: t('connectShopify.genericError') })
  }

  useEffect(() => {
    if (!link) { setState({ kind: 'invalid' }); return }
    let cancelled = false
    void (async () => {
      let signedIn = !!getAccessToken()
      if (!signedIn) {
        const token = await refreshAccessToken().catch(() => '')
        if (token) { setAccessToken(token); signedIn = true }
      }
      if (cancelled) return
      try {
        if (signedIn) {
          const p = await shopifyPendingLinkPreview(link)
          if (!cancelled) setState({ kind: 'confirm', shop: p.shopDomain, business: p.businessName })
        } else {
          const p = await shopifyPendingLinkPublicPreview(link)
          if (!cancelled) setState({ kind: 'signup', shop: p.shopDomain })
        }
      } catch (err) {
        if (!cancelled) fail(err)
      }
    })()
    return () => { cancelled = true }
  }, []) // eslint-disable-line react-hooks/exhaustive-deps

  async function confirm() {
    if (state.kind !== 'confirm') return
    setState({ kind: 'connecting', shop: state.shop, business: state.business })
    try {
      const res = await shopifyPendingLinkConfirm(link)
      forgetPendingLink()
      const toShopify = !!pending?.fromShopifyAdmin
      setState({ kind: 'done', shop: res.shopDomain, toShopify })
      if (toShopify) leave(res.redirectUrl)
      else routerNavigate('/settings?tab=connections', { replace: true })
    } catch (err) {
      fail(err)
    }
  }

  function signedUp(accessToken: string) {
    setAccessToken(accessToken)
    forgetPendingLink()
    routerNavigate('/', { replace: true })
  }

  const startAgain = (
    <a href={SHOPIFY_ADMIN} className="inline-flex items-center gap-1.5 text-small font-medium text-brand hover:underline">
      {t('connectShopify.startAgain')}
    </a>
  )

  const shopChip = (shop: string) => (
    <div className="flex items-center gap-3 rounded-xl border border-line bg-elevated px-3.5 py-3">
      <Store size={18} className="text-muted flex-shrink-0" />
      <span className="font-mono text-primary break-all" dir="ltr" data-testid="connect-shopify-shop">{shop}</span>
    </div>
  )

  return (
    <AuthLayout>
      <div className="card p-6 space-y-4" data-testid="connect-shopify">
        <div>
          <h2 className="text-h3 text-primary">
            {state.kind === 'signup' ? t('connectShopify.signupTitle') : t('connectShopify.title')}
          </h2>
          {state.kind === 'signup' && <p className="text-small text-muted mt-1">{t('connectShopify.signupBody')}</p>}
        </div>

        {state.kind === 'loading' && (
          <p className="text-small text-muted" role="status">{t('connectShopify.loading')}</p>
        )}

        {(state.kind === 'confirm' || state.kind === 'connecting') && (
          <>
            {shopChip(state.shop)}
            <p className="text-body text-primary">
              {t('connectShopify.question', { shop: state.shop, business: state.business })}
            </p>
            <p className="text-small text-muted">{t('connectShopify.explain')}</p>
            <div className="flex gap-2.5">
              <Button variant="ghost" onClick={() => leave(SHOPIFY_ADMIN)} disabled={state.kind === 'connecting'}>
                {t('connectShopify.cancel')}
              </Button>
              <Button variant="primary" className="flex-1" onClick={() => void confirm()} loading={state.kind === 'connecting'}>
                {t('connectShopify.connect')}
              </Button>
            </div>
          </>
        )}

        {state.kind === 'signup' && (
          <>
            {shopChip(state.shop)}
            <LinkSignupForm link={link} onSignedUp={signedUp} onInvalid={() => { forgetPendingLink(); setState({ kind: 'invalid' }) }} />
          </>
        )}

        {state.kind === 'done' && (
          <p className="flex items-center gap-2 font-semibold text-success" role="status">
            <CheckCircle2 size={18} />{state.toShopify ? t('connectShopify.done') : t('connectShopify.doneHere')}
          </p>
        )}

        {state.kind === 'invalid' && (
          <ErrorAlert title={t('connectShopify.invalidTitle')} body={t('connectShopify.invalidBody')} actions={startAgain} />
        )}
        {state.kind === 'notOwner' && (
          <ErrorAlert title={t('connectShopify.notOwnerTitle')} body={t('connectShopify.notOwnerBody')} />
        )}
        {state.kind === 'error' && <ErrorAlert title={state.message} actions={startAgain} />}
      </div>

      {state.kind === 'signup' && (
        <p className="text-center text-small text-muted mt-5">
          {t('signup.haveAccount')}{' '}
          <Link to="/login" state={{ from: '/connect/shopify' }} data-testid="connect-shopify-sign-in"
                className="text-brand hover:text-brand-hover transition-colors">
            {t('signup.signIn')}
          </Link>
        </p>
      )}
    </AuthLayout>
  )
}

/** The /signup form (same fields, same checks), posting to the pending-link signup. No shop field — ever. */
function LinkSignupForm({ link, onSignedUp, onInvalid }: {
  link: string
  onSignedUp: (accessToken: string) => void
  onInvalid: () => void
}) {
  const { t, i18n } = useTranslation()
  const isAr = i18n.language === 'ar'
  const [businessName, setBusinessName] = useState('')
  const [ownerName, setOwnerName] = useState('')
  const [email, setEmail] = useState('')
  const [phone, setPhone] = useState('')
  const [password, setPassword] = useState('')
  const [showPassword, setShowPassword] = useState(false)
  const [consent, setConsent] = useState(false)
  const [error, setError] = useState('')
  const [loading, setLoading] = useState(false)

  const phoneDigits = phone.replace(/\s+/g, '').replace(/^0+/, '')
  const phoneValid = EGYPT_LOCAL_MOBILE.test(phoneDigits)

  async function submit(e: FormEvent) {
    e.preventDefault()
    setError('')
    if (password.length < 8) { setError(t('signup.errors.passwordShort')); return }
    if (!phoneValid) { setError(t('signup.errors.phoneInvalid')); return }
    setLoading(true)
    try {
      const res = await shopifyPendingLinkSignup(link, {
        tenantName: businessName.trim(), name: ownerName.trim(), email: email.trim(),
        phone: `+20${phoneDigits}`, password, consent,
      })
      onSignedUp(res.accessToken)
    } catch (err) {
      if (err instanceof TransferCommandError) {
        if (err.code === 'PENDING_LINK_INVALID') { onInvalid(); return }
        if (err.code === 'EMAIL_TAKEN') { setError(t('connectShopify.emailTaken')); return }
        setError(isAr ? err.messageAr : err.messageEn)
        return
      }
      setError(t('signup.errors.generic'))
    } finally {
      setLoading(false)
    }
  }

  return (
    <form onSubmit={e => void submit(e)} className="space-y-4" noValidate data-testid="connect-shopify-signup">
      {error && (
        <div role="alert" className="text-small text-critical bg-critical/10 border border-critical/25 rounded-lg px-3 py-2">
          {error}
        </div>
      )}
      <div className="space-y-1.5">
        <label className="block text-small text-muted" htmlFor="cs-businessName">{t('signup.businessName')}</label>
        <Input id="cs-businessName" type="text" required value={businessName}
               onChange={e => setBusinessName(e.target.value)} autoComplete="organization" />
      </div>
      <div className="space-y-1.5">
        <label className="block text-small text-muted" htmlFor="cs-ownerName">{t('signup.ownerName')}</label>
        <Input id="cs-ownerName" type="text" required value={ownerName}
               onChange={e => setOwnerName(e.target.value)} autoComplete="name" />
      </div>
      <div className="space-y-1.5">
        <label className="block text-small text-muted" htmlFor="cs-email">{t('signup.email')}</label>
        <Input id="cs-email" type="email" required value={email} onChange={e => setEmail(e.target.value)} autoComplete="email" />
      </div>
      <div className="space-y-1.5">
        <label className="block text-small text-muted" htmlFor="cs-phone">{t('signup.phone')}</label>
        <Input id="cs-phone" type="tel" required prefix="+20" value={phone} onChange={e => setPhone(e.target.value)}
               placeholder={t('signup.phonePlaceholder')} autoComplete="tel-national" inputMode="numeric" dir="ltr"
               invalid={!!error && !phoneValid} />
        <p className="text-caption text-muted">{t('signup.phoneHint')}</p>
      </div>
      <div className="space-y-1.5">
        <label className="block text-small text-muted" htmlFor="cs-password">{t('signup.password')}</label>
        <Input id="cs-password" type={showPassword ? 'text' : 'password'} required value={password}
               onChange={e => setPassword(e.target.value)} autoComplete="new-password" minLength={8}
               endAdornment={
                 <button type="button" onClick={() => setShowPassword(v => !v)}
                         className="text-caption font-medium text-muted hover:text-primary transition-colors px-2 py-1">
                   {showPassword ? t('common.hidePassword') : t('common.showPassword')}
                 </button>
               } />
        <p className="text-caption text-muted">{t('signup.passwordHint')}</p>
      </div>
      <Checkbox checked={consent} onChange={setConsent} required label={
        <>
          {t('signup.consent.prefix')}{' '}
          <a href="/privacy" target="_blank" rel="noopener noreferrer"
             className="text-brand hover:text-brand-hover underline underline-offset-2 transition-colors">{t('signup.consent.privacy')}</a>
          {' '}{t('signup.consent.and')}{' '}
          <a href="/terms" target="_blank" rel="noopener noreferrer"
             className="text-brand hover:text-brand-hover underline underline-offset-2 transition-colors">{t('signup.consent.terms')}</a>
        </>
      } />
      <Button type="submit" variant="primary" loading={loading} className="w-full"
              disabled={loading || !businessName.trim() || !ownerName.trim() || !email.trim() || !phoneValid || !password || !consent}>
        {t('connectShopify.createAndConnect')}
      </Button>
    </form>
  )
}
