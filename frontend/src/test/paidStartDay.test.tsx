import { test, expect, describe, vi, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { render, screen, waitFor, within } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { Link, MemoryRouter, Route, Routes } from 'react-router-dom'
import { PaidStartDayBar, resetPaidStartDayPopupForTest } from '../components/PaidStartDay'
import { renderWithProviders } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import Layout from '../components/Layout'
import { billingBarFor } from '../components/BillingTrialBar'
import i18n from '../i18n'
import { setAccessToken, clearAccessToken } from '../auth'
import type { BillingTrial, Me, PaidStartDay } from '../api'

// Paid-start day (2026-12-09) — /me's paidStartDay in the shell:
//   b1 owner bar: the approved wording + "Subscribe now" → Settings › Billing #plans; not dismissible
//   b2 manager bar: "ask your store owner", no button; a worker sees nothing (even if the server sent it)
//   b3 Arabic, RTL, the server's Arabic deadline text
//   o1 priority: failed payment > paid-start day > plan limit > trial > announcement (pure + in the shell)
//   p1 owner popup: plans line, deadline, the Shopify-stock line; "Choose a plan" closes + opens #plans, records nothing
//   p2 (2026-12-10) "Later" closes it, records nothing; in-app navigation doesn't reopen it; a full page load does
//   p3 manager popup: "ask your store owner" + OK (records nothing), no Choose a plan; a worker never sees it
//   p4 no paidStartDay in /me (the store subscribed) → no popup, no bar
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

const DAY = (over: Partial<PaidStartDay> = {}): PaidStartDay => ({
  paidStartDate: '2026-12-10', deadline: '2026-12-11T01:00:00Z',
  deadlineText: { en: 'tonight at 3:00 AM (Cairo time)', ar: 'الساعة 3:00 فجرًا الليلة (بتوقيت القاهرة)' },
  canChoosePlan: true, showPopup: false, ...over,
})

type Posted = { url: string; body: unknown }

function shell(role: 'owner' | 'manager' | 'worker', extra: Partial<Me>) {
  setAccessToken(fakeJwt(role))
  const posted: Posted[] = []
  stubFetchWithShellDefaults((url: string, opts?: RequestInit) => {
    if (url.includes('/me/paid-start-day')) {
      posted.push({ url, body: JSON.parse(String(opts?.body ?? '{}')) })
      return ok({ ...DAY(), showPopup: false })
    }
    return ok({})
  }, { me: { name: 'Some One', email: 'x@y.z', role, ...extra } as Me })
  return posted
}

function renderShell(path = '/orders') {
  return renderWithProviders(<Layout><p>page</p></Layout>, { initialEntries: [path] })
}

afterEach(async () => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  clearAccessToken()
  localStorage.removeItem('stationMode')
  resetPaidStartDayPopupForTest()
  await i18n.changeLanguage('en')
})

const OWNER_BAR = 'Paid plans start today. Choose your plan and subscribe before tonight at 3:00 AM (Cairo time), or '
  + 'your account moves to the Free plan (150 pieces, 1 user, 1 location). Stock above 150 pieces is hidden from your Shopify store until you subscribe — nothing is deleted.'

describe('paid-start day bar', () => {
  test('b1 — owner: wording + Subscribe now → #plans, no dismiss', async () => {
    shell('owner', { paidStartDay: DAY() })
    renderShell()
    const b = await screen.findByTestId('paid-start-day-bar')
    expect(b).toHaveTextContent(OWNER_BAR + 'Subscribe now')
    const link = within(b).getByTestId('paid-start-day-subscribe')
    expect(link).toHaveTextContent('Subscribe now')
    expect(link.getAttribute('href')).toBe('/settings?tab=billing#plans')
    expect(within(b).queryByRole('button')).toBeNull()
  })

  test('b2 — manager: ask the owner, no button; worker: nothing', async () => {
    shell('manager', { paidStartDay: DAY({ canChoosePlan: false }) })
    const { unmount } = renderShell()
    const b = await screen.findByTestId('paid-start-day-bar')
    expect(b).toHaveTextContent('Paid plans start today. Ask your store owner to choose a plan before tonight at '
      + '3:00 AM (Cairo time), or your account moves to the Free plan (150 pieces, 1 user, 1 location). Stock above 150 pieces is hidden from your Shopify store until you subscribe — nothing is deleted.')
    expect(within(b).queryByTestId('paid-start-day-subscribe')).toBeNull()
    unmount()
    vi.unstubAllGlobals()
    shell('worker', { paidStartDay: DAY() })
    renderShell()
    await screen.findByText('page')
    await new Promise(r => setTimeout(r, 50))
    expect(screen.queryByTestId('paid-start-day-bar')).toBeNull()
  })

  test('b3 — Arabic: RTL, the server text, Latin digits', async () => {
    await i18n.changeLanguage('ar')
    render(<I18nextProvider i18n={i18n}><MemoryRouter>
      <PaidStartDayBar me={{ name: 'x', email: 'x', role: 'owner', paidStartDay: DAY() } as Me} />
    </MemoryRouter></I18nextProvider>)
    const b = screen.getByTestId('paid-start-day-bar')
    expect(b.getAttribute('dir')).toBe('rtl')
    expect(b).toHaveTextContent('تبدأ الباقات المدفوعة اليوم.')
    expect(b).toHaveTextContent('قبل الساعة 3:00 فجرًا الليلة (بتوقيت القاهرة)')
    expect(b).toHaveTextContent('150 قطعة')
    expect(b).toHaveTextContent('سيُخفى المخزون الذي يتجاوز 150 قطعة من متجرك على Shopify حتى تشترك — لن يُحذف أي شيء.')
    expect(b.textContent).not.toMatch(/[٠-٩]/)
  })

  test('r1 — never on a scan flow route', async () => {
    shell('owner', { paidStartDay: DAY({ showPopup: true }) })
    renderShell('/fulfill')
    await new Promise(r => setTimeout(r, 50))
    expect(screen.queryByTestId('paid-start-day-bar')).toBeNull()
    expect(screen.queryByTestId('paid-start-day-popup')).toBeNull()
  })
})

describe('one billing bar (with the paid-start day)', () => {
  const pastDue = { kind: 'past_due', reason: 'declined', downgradeAt: '2026-12-20T01:00:00Z' } as const
  const limit = { kind: 'limit_100', dimension: 'pieces', used: 150, limit: 150 } as const
  const ann = { paidStartDate: '2026-12-10', showBar: true, showPopup: false }
  const trial: BillingTrial = { trialEndsAt: '2026-12-18T22:00:00Z', paidStartDate: '2026-12-19', lastDay: '2026-12-18',
    daysLeft: 6, showBar: true, canChoosePlan: true }
  const owner = (m: Partial<Me>) => ({ name: 'x', email: 'x', role: 'owner', ...m }) as Me
  const manager = (m: Partial<Me>) => ({ name: 'x', email: 'x', role: 'manager', ...m }) as Me

  test('o1 — failed payment > paid-start day > plan limit > trial > announcement', () => {
    expect(billingBarFor(owner({ billingNotice: pastDue, paidStartDay: DAY(), planLimitNotice: limit })))
      .toBe('pastDue')
    expect(billingBarFor(owner({ paidStartDay: DAY(), planLimitNotice: limit, billingTrial: trial,
      paidPlansAnnouncement: ann }))).toBe('paidStartDay')
    expect(billingBarFor(manager({ paidStartDay: DAY({ canChoosePlan: false }), billingTrial: trial })))
      .toBe('paidStartDay')
    expect(billingBarFor({ ...owner({ paidStartDay: DAY() }), role: 'worker' } as Me)).toBeNull()
    expect(billingBarFor(owner({ planLimitNotice: limit, billingTrial: trial }))).toBe('planLimit')
  })

  test('o1 — in the shell only the higher bar renders', async () => {
    shell('owner', { paidStartDay: DAY(), planLimitNotice: limit, billingTrial: trial, paidPlansAnnouncement: ann })
    renderShell()
    await screen.findByTestId('paid-start-day-bar')
    expect(screen.queryByTestId('plan-limit-bar')).toBeNull()
    expect(screen.queryByTestId('billing-trial-bar')).toBeNull()
    expect(screen.queryByTestId('paid-plans-bar')).toBeNull()
  })

  test('o1 — failed payment beats it in the shell', async () => {
    shell('owner', { billingNotice: pastDue, paidStartDay: DAY() })
    renderShell()
    await screen.findByTestId('billing-past-due-bar')
    expect(screen.queryByTestId('paid-start-day-bar')).toBeNull()
  })
})

describe('paid-start day popup', () => {
  test('p1 — owner: content; Choose a plan closes and opens #plans, records nothing', async () => {
    const posted = shell('owner', { paidStartDay: DAY({ showPopup: true }) })
    renderShell()
    const dlg = await screen.findByTestId('paid-start-day-popup')
    expect(within(dlg).getByRole('heading')).toHaveTextContent('Paid plans start today')
    expect(dlg).toHaveTextContent('Free · Plus EGP 999 · Pro EGP 1,199 · Max EGP 2,499 / month, prices incl. VAT.')
    expect(dlg).toHaveTextContent('Choose your plan and subscribe before tonight at 3:00 AM (Cairo time), or your '
      + 'account moves to the Free plan (150 pieces, 1 user, 1 location).')
    expect(dlg).toHaveTextContent(
      'Stock above 150 pieces is hidden from your Shopify store until you subscribe — nothing is deleted.')
    expect(within(dlg).getByTestId('paid-start-day-later')).toHaveTextContent('Later')
    await userEvent.click(within(dlg).getByTestId('paid-start-day-choose'))
    expect(screen.queryByTestId('paid-start-day-popup')).toBeNull()
    expect(posted).toHaveLength(0)
  })

  test('p2 — Later closes it until the next page load: in-app navigation keeps it closed, a reload shows it again', async () => {
    const posted = shell('owner', { paidStartDay: DAY({ showPopup: true }) })
    // Two pages, each with its own Layout (as the app's routes are).
    const routes = (
      <Routes>
        <Route path="/orders" element={<Layout><Link to="/transfers">go</Link></Layout>} />
        {/* wrapped differently, so React mounts a NEW Layout (and popup) — as pages of different shape do */}
        <Route path="/transfers" element={<section><Layout><p>transfers page</p></Layout></section>} />
      </Routes>
    )
    const first = renderWithProviders(routes, { initialEntries: ['/orders'] })
    await userEvent.click(await screen.findByTestId('paid-start-day-later'))
    expect(screen.queryByTestId('paid-start-day-popup')).toBeNull()
    await userEvent.click(screen.getByText('go'))
    await screen.findByText('transfers page')
    await screen.findByTestId('paid-start-day-bar')
    expect(screen.queryByTestId('paid-start-day-popup')).toBeNull()
    expect(posted).toHaveLength(0)
    first.unmount()

    // A full page load (browser refresh): shown again.
    resetPaidStartDayPopupForTest()
    renderWithProviders(routes, { initialEntries: ['/transfers'] })
    expect(await screen.findByTestId('paid-start-day-popup')).toBeTruthy()
  })

  test('p3 — manager: ask the owner + OK closes, records nothing; a worker never sees it', async () => {
    const posted = shell('manager', { paidStartDay: DAY({ showPopup: true, canChoosePlan: false }) })
    const { unmount } = renderShell()
    const dlg = await screen.findByTestId('paid-start-day-popup')
    expect(dlg).toHaveTextContent('Ask your store owner to choose a plan before tonight at 3:00 AM (Cairo time)')
    expect(dlg).toHaveTextContent(
      'Stock above 150 pieces is hidden from your Shopify store until you subscribe — nothing is deleted.')
    expect(within(dlg).queryByTestId('paid-start-day-choose')).toBeNull()
    await userEvent.click(within(dlg).getByTestId('paid-start-day-ok'))
    expect(screen.queryByTestId('paid-start-day-popup')).toBeNull()
    expect(posted).toHaveLength(0)
    unmount()
    vi.unstubAllGlobals()
    resetPaidStartDayPopupForTest()
    shell('worker', { paidStartDay: DAY({ showPopup: true }) })
    renderShell()
    await screen.findByText('page')
    await new Promise(r => setTimeout(r, 0))
    expect(screen.queryByTestId('paid-start-day-popup')).toBeNull()
  })

  test('p4 — the store subscribed (no paidStartDay in /me): no popup, no bar', async () => {
    shell('owner', {})
    renderShell()
    await screen.findByText('page')
    await new Promise(r => setTimeout(r, 0))
    expect(screen.queryByTestId('paid-start-day-popup')).toBeNull()
    expect(screen.queryByTestId('paid-start-day-bar')).toBeNull()
  })
})
