import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Hourglass } from 'lucide-react'
import { FreeGateMe, ServerMessageError, logoutThisDevice, remindOwner } from '../../api'
import { clearAccessToken } from '../../auth'
import { Button } from '../ui'

// Free plan gate — managers and workers while the store is gated: "Waiting for your store owner". Remind the owner
// (one email per store per hour, the server's limit), Check again, and an automatic re-check every 30 s that lets them
// in as soon as the owner has paid or confirmed.

const AUTO_CHECK_MS = 30_000

type Waiting = Extract<FreeGateMe, { state: 'waiting' }>

export default function FreeGateWaiting({ gate, onCheck }: { gate: Waiting; onCheck: () => Promise<FreeGateMe | null> }) {
  const { t, i18n } = useTranslation()
  const lang = i18n.language === 'ar' ? 'ar' : 'en'
  const [remindedAt, setRemindedAt] = useState<string | null>(gate.remindedAt ?? null)
  const [msg, setMsg] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    const id = window.setInterval(() => { void onCheck() }, AUTO_CHECK_MS)
    return () => window.clearInterval(id)
  }, [onCheck])

  const next = remindedAt ? new Date(new Date(remindedAt).getTime() + 3_600_000) : null
  const limited = next != null && next.getTime() > Date.now()
  const time = next ? new Intl.DateTimeFormat(lang === 'ar' ? 'ar-EG' : 'en-GB',
    { hour: 'numeric', minute: '2-digit', timeZone: 'Africa/Cairo' }).format(next) : ''

  async function remind() {
    setBusy(true)
    setMsg(null)
    try {
      const r = await remindOwner()
      setRemindedAt(r.remindedAt)
    } catch (e) {
      if (e instanceof ServerMessageError && e.status === 429) setMsg(t('freeGate.waiting.rateLimited'))
      else setMsg(e instanceof ServerMessageError ? e.messageFor(i18n.language) : t('freeGate.pieces.errors.generic'))
    } finally {
      setBusy(false)
    }
  }

  async function check() {
    setBusy(true)
    try { await onCheck() } finally { setBusy(false) }
  }

  async function signOut() {
    try { await logoutThisDevice() } catch { /* signing out anyway */ }
    clearAccessToken()
    window.location.href = '/login'
  }

  return (
    <main dir={lang === 'ar' ? 'rtl' : 'ltr'} data-testid="free-gate-waiting"
      className="min-h-screen bg-bg flex items-center justify-center p-6">
      <div className="w-full max-w-md rounded-2xl border border-line bg-surface shadow-e2 p-8 flex flex-col items-center text-center gap-4">
        <span className="w-12 h-12 rounded-full bg-trace-blue/10 text-trace-blue flex items-center justify-center">
          <Hourglass size={24} aria-hidden />
        </span>
        <h1 className="text-h2 text-primary">{t('freeGate.waiting.title')}</h1>
        <p className="text-small text-muted">
          {gate.ownerName ? t('freeGate.waiting.body', { owner: gate.ownerName }) : t('freeGate.waiting.bodyNoName')}
        </p>
        <div className="flex flex-col gap-2 w-full">
          <Button onClick={remind} disabled={busy || limited}>{t('freeGate.waiting.remind')}</Button>
          <Button variant="secondary" onClick={check} disabled={busy}>{t('freeGate.waiting.checkAgain')}</Button>
        </div>
        {limited && <p role="status" className="text-caption text-muted" data-testid="free-gate-reminded">{t('freeGate.waiting.reminded', { time })}</p>}
        {msg && <p role="alert" className="text-caption text-danger">{msg}</p>}
        <button type="button" onClick={signOut} className="text-caption text-muted underline">{t('freeGate.waiting.signOut')}</button>
      </div>
    </main>
  )
}
