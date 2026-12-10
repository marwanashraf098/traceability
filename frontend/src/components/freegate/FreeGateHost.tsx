import { ReactNode, useCallback, useEffect, useState } from 'react'
import { useLocation } from 'react-router-dom'
import { FREE_GATE_EVENT, FreeGateMe, getMe } from '../../api'
import { getAccessToken } from '../../auth'
import FreeGateOwner from './FreeGateOwner'
import FreeGateWaiting from './FreeGateWaiting'

// Free plan gate — while /me's freeGate is setup (owner) or waiting (manager / worker) the signed-in app is replaced by
// the full-screen gate (no sidebar). The server is the guard (every other API call answers 423
// FREE_PLAN_SETUP_REQUIRED); this only shows the right screen. It makes NO call of its own until FREE_GATE_EVENT fires —
// api.ts fires it on that 423, Layout on a /me carrying a setup / waiting freeGate — then reads /me (cached per access
// token) so a store gated mid-session switches at once and a store that isn't gated costs no extra request.

/** Pages that must render while gated: Kashier's return page (it settles the payment that lifts the gate). */
const PASS_THROUGH = ['/billing/return']
/** The owner only (the gate's location step links here): receiving / cancelling open transfers, ending a bazar. The
 *  server allows exactly those calls for the owner (FreeGateFilter.OWNER). */
const OWNER_PASS_THROUGH = ['/transfers/', '/bazar/']

let cache: { token: string; promise: Promise<FreeGateMe | null> } | null = null

function load(force = false): Promise<FreeGateMe | null> {
  const token = getAccessToken()
  if (!token) return Promise.resolve(null)
  if (force || cache?.token !== token) {
    cache = { token, promise: getMe().then(me => me?.freeGate ?? null).catch(() => null) }
  }
  return cache.promise
}

/** Tests only. */
export function resetFreeGateCache() {
  cache = null
}

export default function FreeGateHost({ children }: { children: ReactNode }) {
  const { pathname } = useLocation()
  const [gate, setGate] = useState<FreeGateMe | null | undefined>(undefined)

  const refresh = useCallback((force: boolean) => {
    let cancelled = false
    load(force).then(g => { if (!cancelled) setGate(g) })
    return () => { cancelled = true }
  }, [])

  // Already known for this token (e.g. after a navigation) → show it without waiting for another event.
  useEffect(() => { if (cache && cache.token === getAccessToken()) return refresh(false) }, [refresh])

  useEffect(() => {
    const on = () => { void refresh(true) }
    window.addEventListener(FREE_GATE_EVENT, on)
    return () => window.removeEventListener(FREE_GATE_EVENT, on)
  }, [refresh])

  const recheck = useCallback(async () => {
    const g = await load(true)
    setGate(g)
    return g
  }, [])

  if (PASS_THROUGH.some(p => pathname.startsWith(p))) return <>{children}</>
  if (gate?.state === 'setup' && OWNER_PASS_THROUGH.some(p => pathname.startsWith(p))) return <>{children}</>
  if (gate?.state === 'setup') return <FreeGateOwner onCleared={recheck} />
  if (gate?.state === 'waiting') return <FreeGateWaiting gate={gate} onCheck={recheck} />
  return <>{children}</>
}
