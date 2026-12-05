import { useCallback, useEffect, useState } from 'react'
import { adminApi, AdminApiError, type SessionInfo } from './api'
import { Card, Enroll, SecondPasskey, SignIn } from './auth'
import { NAV, Shell } from './shell'

type View =
  | { kind: 'loading' }
  | { kind: 'error'; message: string }
  | { kind: 'sign-in'; resume: boolean }
  | { kind: 'enroll'; resume: boolean }
  | { kind: 'second-passkey' }
  | { kind: 'shell'; email: string }

function viewFor(s: SessionInfo): View {
  switch (s.stage) {
    case 'full': return { kind: 'shell', email: s.email }
    case 'second_passkey': return { kind: 'second-passkey' }
    case 'enrolling': return { kind: 'enroll', resume: true }
    default: return { kind: 'sign-in', resume: true }
  }
}

/** Super admin A1b — the admin panel (admin.tracedtech.com). One page; the path picks the screen. */
export default function AdminApp() {
  const [path, setPath] = useState(window.location.pathname)
  const [view, setView] = useState<View>({ kind: 'loading' })

  const navigate = useCallback((to: string) => {
    if (to !== window.location.pathname + window.location.search) window.history.pushState(null, '', to)
    setPath(to.split('?')[0])
  }, [])

  const refresh = useCallback(() => {
    adminApi.session()
      .then((s) => {
        const v = viewFor(s)
        setView(v)
        const known = NAV.some((n) => n.path === window.location.pathname) || window.location.pathname.startsWith('/record/')
        if (v.kind === 'shell' && !known) navigate('/audit')
      })
      .catch((e) => {
        if (e instanceof AdminApiError && e.status === 401) {
          if (window.location.pathname !== '/sign-in') navigate('/sign-in')
          setView({ kind: 'sign-in', resume: false })
        } else {
          setView({ kind: 'error', message: e instanceof Error ? e.message : 'Something went wrong.' })
        }
      })
  }, [navigate])

  useEffect(() => {
    const onPop = () => setPath(window.location.pathname)
    window.addEventListener('popstate', onPop)
    return () => window.removeEventListener('popstate', onPop)
  }, [])

  useEffect(() => {
    // The enrollment link opens a session of its own — never check (or reuse) another one first.
    if (window.location.pathname === '/enroll') setView({ kind: 'enroll', resume: false })
    else refresh()
  }, [refresh])

  const signedOut = useCallback(() => {
    navigate('/sign-in')
    setView({ kind: 'sign-in', resume: false })
  }, [navigate])

  switch (view.kind) {
    case 'loading':
      return <Card title="Loading…"><p className="adm-muted">One moment.</p></Card>
    case 'error':
      return <Card title="Something went wrong"><p className="adm-error" role="alert">{view.message}</p></Card>
    case 'enroll':
      return <Enroll resume={view.resume} onFinished={signedOut} />
    case 'sign-in':
      return <SignIn resume={view.resume} onSignedIn={refresh} onSecondPasskey={() => setView({ kind: 'second-passkey' })} />
    case 'second-passkey':
      return <SecondPasskey onDone={refresh} />
    case 'shell':
      return <Shell email={view.email} path={path} navigate={navigate} onSignedOut={signedOut} />
  }
}
