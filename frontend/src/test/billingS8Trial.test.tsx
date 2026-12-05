import { test, expect, describe, vi, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { render, screen, waitFor, within } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { renderWithProviders } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import Layout from '../components/Layout'
import BillingTrialBar, { billingBarFor } from '../components/BillingTrialBar'
import i18n from '../i18n'
import { setAccessToken, clearAccessToken } from '../auth'
import type { BillingTrial, Me } from '../api'
import BillingTab from '../pages/settings/BillingTab'

// Kashier S8 — the free trial bar (Layout, from /me's billingTrial):
//   t1 owner: the approved wording + "Choose a plan" → Settings › Billing
//   t2 manager: the same text, no "Choose a plan"; a worker sees nothing (even if the server sent it)
//   t3 dismiss hides it at once and POSTs bar_dismissed once
//   t4 Arabic wording, RTL, Latin digits
//   o1 ONE bar: failed payment > plan limit > trial > announcement
//   r1 never on a scan flow route

function fakeJwt(role: 'owner' | 'manager' | 'worker'): string {
  return `h.${btoa(JSON.stringify({ role, exp: Math.floor(Date.now() / 1000) + 3600 }))}.s`
}

function ok(body: unknown, status = 200) {
  return Promise.resolve({
    ok: status < 400, status,
    headers: { get: (k: string) => (k === 'content-type' && status !== 204 ? 'application/json' : null) },
    json: async () => structuredClone(body),
  })
}

const TRIAL = (over: Partial<BillingTrial> = {}): BillingTrial => ({
  trialEndsAt: '2026-12-18T22:00:00Z', paidStartDate: '2026-12-19', lastDay: '2026-12-18', daysLeft: 6,
  showBar: true, canChoosePlan: true, ...over,
})

type Posted = { url: string; body: unknown }

function shell(role: 'owner' | 'manager' | 'worker', extra: Partial<Me>) {
  setAccessToken(fakeJwt(role))
  const posted: Posted[] = []
  stubFetchWithShellDefaults((url: string, opts?: RequestInit) => {
    if (url.includes('/me/billing-trial')) {
      posted.push({ url, body: JSON.parse(String(opts?.body ?? '{}')) })
      return ok({ ...TRIAL(), showBar: false })
    }
    return ok({})
  }, { me: { name: 'Some One', email: 'x@y.z', role, ...extra } as Me })
  return posted
}

function renderShell(path = '/orders') {
  return renderWithProviders(<Layout><p>page</p></Layout>, { initialEntries: [path] })
}

const bar = () => screen.queryByTestId('billing-trial-bar')

afterEach(async () => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  clearAccessToken()
  localStorage.removeItem('stationMode')
  await i18n.changeLanguage('en')
})

describe('free trial bar', () => {
  test('t1 — owner: wording + Choose a plan', async () => {
    shell('owner', { billingTrial: TRIAL() })
    renderShell()
    const b = await screen.findByTestId('billing-trial-bar')
    expect(b).toHaveTextContent(
      "Your free Max trial runs until the end of 18 December 2026. From 19 December 2026 you'll be on Free unless you choose a plan.")
    const link = within(b).getByTestId('billing-trial-bar-link')
    expect(link).toHaveTextContent('Choose a plan')
    expect(link.getAttribute('href')).toBe('/settings?tab=billing')
  })

  test('t2 — manager: no Choose a plan; worker: nothing', async () => {
    shell('manager', { billingTrial: TRIAL({ canChoosePlan: false }) })
    const { unmount } = renderShell()
    const b = await screen.findByTestId('billing-trial-bar')
    expect(within(b).queryByTestId('billing-trial-bar-link')).toBeNull()
    unmount()
    vi.unstubAllGlobals()

    shell('worker', { billingTrial: TRIAL() })
    renderShell()
    await screen.findByText('page')
    await new Promise(r => setTimeout(r, 0))
    expect(bar()).toBeNull()
  })

  test('t3 — dismiss hides it and records it once', async () => {
    const posted = shell('owner', { billingTrial: TRIAL() })
    renderShell()
    const b = await screen.findByTestId('billing-trial-bar')
    await userEvent.click(within(b).getByTestId('billing-trial-bar-dismiss'))
    expect(bar()).toBeNull()
    await waitFor(() => expect(posted).toHaveLength(1))
    expect(posted[0].body).toEqual({ action: 'bar_dismissed' })
  })

  test('t4 — Arabic', async () => {
    await i18n.changeLanguage('ar')
    vi.stubGlobal('fetch', () => ok({}))
    render(<I18nextProvider i18n={i18n}><MemoryRouter>
      <BillingTrialBar me={{ name: 'x', email: 'x', role: 'owner', billingTrial: TRIAL() } as Me} onUpdate={() => {}} />
    </MemoryRouter></I18nextProvider>)
    const b = screen.getByTestId('billing-trial-bar')
    expect(b.getAttribute('dir')).toBe('rtl')
    expect(b).toHaveTextContent('تجربتك المجانية لباقة Max شغالة لحد آخر يوم 18 ديسمبر 2026.')
    expect(b).toHaveTextContent('من 19 ديسمبر 2026 هتتحول للباقة المجانية إلا لو اخترت باقة.')
    expect(within(b).getByTestId('billing-trial-bar-link')).toHaveTextContent('اختار باقة')
  })

  test('r1 — never on a scan flow', async () => {
    shell('owner', { billingTrial: TRIAL() })
    renderShell('/fulfill')
    await new Promise(r => setTimeout(r, 50))
    expect(bar()).toBeNull()
  })
})

describe('one billing bar', () => {
  const pastDue = { kind: 'past_due', reason: 'declined', downgradeAt: '2026-12-20T01:00:00Z' } as const
  const limit = { kind: 'limit_100', dimension: 'pieces', used: 150, limit: 150 } as const
  const ann = { paidStartDate: '2026-12-19', showBar: true, showPopup: false }
  const owner = (m: Partial<Me>) => ({ name: 'x', email: 'x', role: 'owner', ...m }) as Me

  test('o1 — priority: failed payment > plan limit > trial > announcement', () => {
    expect(billingBarFor(owner({ billingNotice: pastDue, planLimitNotice: limit, billingTrial: TRIAL(),
      paidPlansAnnouncement: ann }))).toBe('pastDue')
    expect(billingBarFor(owner({ planLimitNotice: limit, billingTrial: TRIAL(), paidPlansAnnouncement: ann })))
      .toBe('planLimit')
    expect(billingBarFor(owner({ billingTrial: TRIAL(), paidPlansAnnouncement: ann }))).toBe('trial')
    expect(billingBarFor(owner({ billingTrial: TRIAL({ showBar: false }), paidPlansAnnouncement: ann })))
      .toBe('announcement')
    expect(billingBarFor(owner({}))).toBeNull()
  })

  test('o1 — in the shell only the higher bar renders', async () => {
    shell('owner', { planLimitNotice: limit, billingTrial: TRIAL() })
    renderShell()
    await screen.findByTestId('plan-limit-bar')
    expect(bar()).toBeNull()
    expect(screen.queryByTestId('paid-plans-bar')).toBeNull()
  })
})

describe('Settings › Billing', () => {
  function page(overview: Record<string, unknown>) {
    setAccessToken(fakeJwt('owner'))
    vi.stubGlobal('fetch', (url: string) => {
      if (url.endsWith('/billing')) return ok({ subscription: { state: 'trialing', planCode: 'max' }, plans: [], ...overview })
      if (url.includes('/billing/plan-change')) return ok({}, 404)
      if (url.includes('/billing/keep')) return ok({ boundary: null })
      if (url.includes('/billing/payments')) return ok({ items: [], total: 0 })
      return ok({})
    })
    return render(<I18nextProvider i18n={i18n}><MemoryRouter><BillingTab /></MemoryRouter></I18nextProvider>)
  }

  test('p1 — a running trial: the dates, days left, and the checkout note', async () => {
    page({ trial: { trialEndsAt: '2026-12-18T22:00:00Z', paidStartDate: '2026-12-19', lastDay: '2026-12-18', daysLeft: 6 } })
    expect(await screen.findByTestId('billing-trial')).toHaveTextContent(
      "Your free Max trial runs until the end of 18 December 2026. From 19 December 2026 you'll be on Free unless you choose a plan.")
    expect(screen.getByTestId('billing-trial')).toHaveTextContent('6 days left in your trial.')
    expect(screen.getByTestId('billing-trial-checkout-note')).toHaveTextContent(
      "Your Max trial ends now — the 6 days left aren't added to your plan.")
  })

  test('p2 — shop already had a trial / a store from before the trial', async () => {
    page({ subscription: { state: 'free', planCode: 'free' }, noTrial: 'shop_already_claimed' })
    expect(await screen.findByTestId('billing-no-trial')).toHaveTextContent('already had its free trial')
    vi.unstubAllGlobals()
  })

  test('p4 — Arabic panel: colloquial, plural days', async () => {
    await i18n.changeLanguage('ar')
    page({ trial: { trialEndsAt: '2026-12-18T22:00:00Z', paidStartDate: '2026-12-19', lastDay: '2026-12-18', daysLeft: 2 } })
    const p = await screen.findByTestId('billing-trial')
    expect(p).toHaveTextContent('تجربتك المجانية لباقة Max شغالة لحد آخر يوم 18 ديسمبر 2026.')
    expect(p).toHaveTextContent('فاضل يومين في تجربتك.')
    expect(screen.getByTestId('billing-trial-checkout-note')).toHaveTextContent('واليومين الفاضلين مش هيتضافوا لباقتك.')
  })

  test('p3 — before the paid start date (no subscription yet)', async () => {
    page({ subscription: { state: 'free', planCode: 'free' }, beforePaidStart: { paidStartDate: '2026-12-10' } })
    expect(await screen.findByTestId('billing-before-paid-start')).toHaveTextContent(
      'Everything keeps working as today until 10 December 2026.')
  })
})
