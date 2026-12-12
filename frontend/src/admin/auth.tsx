import { useEffect, useRef, useState, type FormEvent } from 'react'
import { adminApi, AdminApiError } from './api'
import { createPasskey, getPasskey, passkeyErrorMessage } from './webauthn'
import { Pill, Wordmark } from './ui'

function errorText(e: unknown): string {
  if (e instanceof AdminApiError) return e.message
  return passkeyErrorMessage(e)
}

export function Card({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <main className="adm-auth">
      <section className="adm-card" aria-labelledby="adm-card-title">
        <div className="adm-auth-brand"><Wordmark /><Pill>Founders only</Pill></div>
        <h1 id="adm-card-title">{title}</h1>
        {children}
        <p className="adm-auth-foot">Sessions end after 30 minutes idle or 8 hours.</p>
      </section>
    </main>
  )
}

function ErrorLine({ text }: { text: string | null }) {
  return text ? <p className="adm-error" role="alert">{text}</p> : null
}

/** Email + password, then the passkey. `resume` = a password-stage session already exists (page reloaded). */
export function SignIn({ resume, onSignedIn, onSecondPasskey }: {
  resume?: boolean
  onSignedIn: () => void
  onSecondPasskey: () => void
}) {
  const [step, setStep] = useState<'password' | 'passkey'>(resume ? 'passkey' : 'password')
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  async function submitPassword(ev: FormEvent) {
    ev.preventDefault()
    setBusy(true)
    setError(null)
    try {
      await adminApi.loginPassword(email, password)
      setPassword('')
      setStep('passkey')
    } catch (e) {
      setError(errorText(e))
    } finally {
      setBusy(false)
    }
  }

  async function passkey() {
    setBusy(true)
    setError(null)
    try {
      const options = await adminApi.loginPasskeyOptions()
      const credential = await getPasskey(options)
      const res = await adminApi.loginPasskeyFinish(credential)
      if (res.next === 'second_passkey') onSecondPasskey()
      else onSignedIn()
    } catch (e) {
      if (e instanceof AdminApiError && e.status === 401) {
        setStep('password')
      }
      setError(errorText(e))
    } finally {
      setBusy(false)
    }
  }

  if (step === 'passkey') {
    return (
      <Card title="Confirm with your passkey">
        <p className="adm-muted">Use one of your registered passkeys to finish signing in.</p>
        <ErrorLine text={error} />
        <button className="adm-btn adm-btn-primary" onClick={passkey} disabled={busy}>
          {busy ? 'Waiting for your passkey…' : 'Use passkey'}
        </button>
      </Card>
    )
  }
  return (
    <Card title="Sign in">
      <form onSubmit={submitPassword} className="adm-form">
        <label className="adm-label">
          Email
          <input className="adm-input" type="email" autoComplete="username" value={email}
                 onChange={(e) => setEmail(e.target.value)} required />
        </label>
        <label className="adm-label">
          Password
          <input className="adm-input" type="password" autoComplete="current-password" value={password}
                 onChange={(e) => setPassword(e.target.value)} required />
        </label>
        <ErrorLine text={error} />
        <button className="adm-btn adm-btn-primary" type="submit" disabled={busy}>
          {busy ? 'Checking…' : 'Continue'}
        </button>
      </form>
    </Card>
  )
}

/** Registers one passkey; used by enrollment, the forced second passkey and Security → Add passkey. */
export function RegisterPasskey({ label, defaultName, onDone, onCancel, onPasswordFirst }: {
  label: string
  defaultName: string
  onDone: (next: string) => void
  onCancel?: () => void
  onPasswordFirst?: () => void
}) {
  const [name, setName] = useState(defaultName)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  async function submit(ev: FormEvent) {
    ev.preventDefault()
    setBusy(true)
    setError(null)
    try {
      const options = await adminApi.registerOptions()
      const credential = await createPasskey(options)
      const res = await adminApi.registerFinish(credential, name.trim())
      onDone(res.next)
    } catch (e) {
      if (e instanceof AdminApiError && e.code === 'PASSWORD_FIRST' && onPasswordFirst) {
        onPasswordFirst()
        return
      }
      setError(errorText(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <form onSubmit={submit} className="adm-form">
      <label className="adm-label">
        {label}
        <input className="adm-input" value={name} maxLength={60} onChange={(e) => setName(e.target.value)} required />
      </label>
      <ErrorLine text={error} />
      <div className="adm-row">
        <button className="adm-btn adm-btn-primary" type="submit" disabled={busy || !name.trim()}>
          {busy ? 'Waiting for your passkey…' : 'Register passkey'}
        </button>
        {onCancel && <button type="button" className="adm-btn" onClick={onCancel} disabled={busy}>Cancel</button>}
      </div>
    </form>
  )
}

/** Signed in with the only passkey left: register a second before anything else. */
export function SecondPasskey({ onDone }: { onDone: () => void }) {
  return (
    <Card title="Add a second passkey">
      <p className="adm-muted">
        Every admin keeps at least two passkeys, so losing one never locks you out. Register another one now —
        a security key or a different device.
      </p>
      <RegisterPasskey label="Name for this passkey" defaultName="Backup passkey"
                       onDone={(next) => { if (next === 'done') onDone() }} />
    </Card>
  )
}

/** Reads the one-time token from the URL fragment, removes it from the address bar at once, then starts. */
export function readEnrollmentToken(): string | null {
  const m = /(?:^#|&)t=([A-Za-z0-9_-]{43})(?:&|$)/.exec(window.location.hash)
  if (window.location.hash) {
    window.history.replaceState(null, '', window.location.pathname)
  }
  return m ? m[1] : null
}

/** Enrollment: the CLI link → set the password → register two passkeys → sign in. */
export function Enroll({ resume, onFinished }: { resume?: boolean; onFinished: () => void }) {
  const [phase, setPhase] = useState<'starting' | 'password' | 'first' | 'second' | 'done' | 'invalid'>(
    resume ? 'first' : 'starting')
  const [email, setEmail] = useState('')
  const [pw, setPw] = useState('')
  const [pw2, setPw2] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const started = useRef(false)

  useEffect(() => {
    if (resume || started.current) return
    started.current = true
    const token = readEnrollmentToken()
    if (!token) {
      setPhase('invalid')
      return
    }
    adminApi.enrollStart(token)
      .then((r) => {
        setEmail(r.email)
        setPhase(r.needsPassword ? 'password' : 'first')
      })
      .catch((e) => {
        setError(errorText(e))
        setPhase('invalid')
      })
  }, [resume])

  async function savePassword(ev: FormEvent) {
    ev.preventDefault()
    if (pw !== pw2) {
      setError('The two passwords are different.')
      return
    }
    setBusy(true)
    setError(null)
    try {
      await adminApi.enrollPassword(pw)
      setPw('')
      setPw2('')
      setPhase('first')
    } catch (e) {
      setError(errorText(e))
    } finally {
      setBusy(false)
    }
  }

  if (phase === 'starting') return <Card title="Checking your link…"><p className="adm-muted">One moment.</p></Card>
  if (phase === 'invalid') {
    return (
      <Card title="This link can't be used">
        <ErrorLine text={error ?? 'Open the full enrollment link from the terminal.'} />
        <p className="adm-muted">Enrollment links work once and expire after 15 minutes. Ask for a new one.</p>
      </Card>
    )
  }
  if (phase === 'password') {
    return (
      <Card title="Set your password">
        {email && <p className="adm-muted">Admin: {email}</p>}
        <form onSubmit={savePassword} className="adm-form">
          <label className="adm-label">
            Password (12 characters or more)
            <input className="adm-input" type="password" autoComplete="new-password" minLength={12} maxLength={128}
                   value={pw} onChange={(e) => setPw(e.target.value)} required />
          </label>
          <label className="adm-label">
            Repeat the password
            <input className="adm-input" type="password" autoComplete="new-password" minLength={12} maxLength={128}
                   value={pw2} onChange={(e) => setPw2(e.target.value)} required />
          </label>
          <ErrorLine text={error} />
          <button className="adm-btn adm-btn-primary" type="submit" disabled={busy}>
            {busy ? 'Saving…' : 'Save password'}
          </button>
        </form>
      </Card>
    )
  }
  if (phase === 'done') {
    return (
      <Card title="You're set up">
        <p className="adm-muted">Both passkeys are registered. Sign in with your email, password and a passkey.</p>
        <button className="adm-btn adm-btn-primary" onClick={onFinished}>Go to sign in</button>
      </Card>
    )
  }
  const first = phase === 'first'
  return (
    <Card title={first ? 'Register your first passkey' : 'Register a second passkey'}>
      <p className="adm-muted">
        {first
          ? 'Your passkey must ask for your PIN, fingerprint or face. You will register two.'
          : 'Use a different device or security key, so losing one never locks you out.'}
      </p>
      <RegisterPasskey key={phase} label="Name for this passkey" defaultName={first ? 'Laptop' : 'Security key'}
                       onPasswordFirst={() => setPhase('password')}
                       onDone={(next) => {
                         if (next === 'sign_in') setPhase('done')
                         else setPhase('second')
                       }} />
    </Card>
  )
}
