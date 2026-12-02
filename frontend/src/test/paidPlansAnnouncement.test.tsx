import { test, expect, describe, vi, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { render, screen, waitFor, within } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { renderWithProviders } from './renderWithProviders'
import { stubFetchWithShellDefaults } from './mockShellFetch'
import Layout from '../components/Layout'
import {
  PaidPlansBar, PaidPlansPopup, hidesPaidPlansAnnouncement, formatPaidDate, PAID_PLANS_EXCLUDED_ROUTES,
} from '../components/PaidPlansAnnouncement'
import i18n from '../i18n'
import { setAccessToken, clearAccessToken } from '../auth'
import type { Me, PaidPlansAnnouncement } from '../api'

// Paid plans announcement (Layout, from /me's paidPlansAnnouncement):
//   b1 the bar shows for owner / manager / worker; launch-day copy vs "for your account on {date}"
//   b2 dismiss (×) hides it at once and POSTs bar_dismissed once
//   p1 owner / manager get the popup; a worker never does (even if the server said so)
//   p2 "Got it" closes it and POSTs popup_seen; Esc does the same; focus starts on the button and stays inside
//   p3 support line only with supportContact
//   r1 hidden on every excluded route, shown on /orders, /transfers/:id, /worker-home; never in station mode
//   f1 no announcement in /me (flag off, demo / review, date passed) → nothing
//   a1 Arabic: RTL, the Arabic copy and date, Latin digits
//   n1 no link / button to plans or checkout anywhere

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

const ANN = (over: Partial<PaidPlansAnnouncement> = {}): PaidPlansAnnouncement =>
  ({ paidStartDate: '2026-12-10', showBar: true, showPopup: true, ...over })

function me(role: 'owner' | 'manager' | 'worker', ann?: PaidPlansAnnouncement): Me {
  return { name: 'Some One', email: 'x@y.z', role, ...(ann ? { paidPlansAnnouncement: ann } : {}) } as Me
}

type Posted = { url: string; body: unknown }

function shell(role: 'owner' | 'manager' | 'worker', ann?: PaidPlansAnnouncement) {
  setAccessToken(fakeJwt(role))
  const posted: Posted[] = []
  stubFetchWithShellDefaults((url: string, opts?: RequestInit) => {
    if (url.includes('/me/paid-plans-announcement')) {
      const body = JSON.parse(String(opts?.body ?? '{}'))
      posted.push({ url, body })
      return ok({ ...ann!, ...(body.action === 'popup_seen' ? { showPopup: false } : { showBar: false }) })
    }
    return ok({})
  }, { me: me(role, ann) })
  return posted
}

function renderShell(path = '/orders') {
  return renderWithProviders(<Layout><p>page</p></Layout>, { initialEntries: [path] })
}

const bar = () => screen.queryByTestId('paid-plans-bar')
const popup = () => screen.queryByRole('dialog')

afterEach(async () => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  clearAccessToken()
  localStorage.removeItem('stationMode')
  await i18n.changeLanguage('en')
})

describe('paid plans bar', () => {
  test.each(['owner', 'manager', 'worker'] as const)('b1 — %s sees the bar (launch-day copy)', async role => {
    shell(role, ANN({ showPopup: false }))
    renderShell()
    const b = await screen.findByTestId('paid-plans-bar')
    expect(b).toHaveTextContent(
      "Paid plans start on 10 December 2026. Nothing to do now and no card needed. We'll let you know when you can choose your plan.")
    expect(within(b).getByText('Paid plans start on 10 December 2026.').tagName).toBe('STRONG')
  })

  test('b1 — a later date: "for your account on"', async () => {
    shell('worker', ANN({ paidStartDate: '2026-12-15', showPopup: false }))
    renderShell()
    expect(await screen.findByTestId('paid-plans-bar')).toHaveTextContent(
      "Paid plans start for your account on 15 December 2026. Nothing to do now and no card needed.")
  })

  test('b2 — dismiss hides it at once and records it once', async () => {
    const posted = shell('worker', ANN({ showPopup: false }))
    renderShell()
    const b = await screen.findByTestId('paid-plans-bar')
    await userEvent.click(within(b).getByRole('button', { name: 'Dismiss' }))
    expect(bar()).toBeNull()
    await waitFor(() => expect(posted).toHaveLength(1))
    expect(posted[0].body).toEqual({ action: 'bar_dismissed' })
  })

  test('b2 — the server says no bar → none', async () => {
    shell('owner', ANN({ showBar: false, showPopup: false }))
    renderShell()
    await screen.findByText('page')
    await new Promise(r => setTimeout(r, 0))
    expect(bar()).toBeNull()
  })
})

describe('paid plans popup', () => {
  test.each(['owner', 'manager'] as const)('p1 — %s gets the popup, labelled, with the copy', async role => {
    shell(role, ANN())
    renderShell()
    const d = await screen.findByRole('dialog', { name: 'Traced is moving to paid plans' })
    expect(d).toHaveAttribute('aria-modal', 'true')
    expect(d).toHaveTextContent('Starting 10 December 2026, Traced will move to paid plans. Here is what that means for you:')
    expect(d).toHaveTextContent('Until then, everything keeps working exactly as it does today.')
    expect(d).toHaveTextContent("There is nothing to do now, and we won't ask for a card.")
    expect(d).toHaveTextContent("Before 10 December, we'll share the plans and your account owner will be able to choose one.")
  })

  test('p1 — a later date uses the account variant and that date in point 3', async () => {
    shell('owner', ANN({ paidStartDate: '2026-12-22' }))
    renderShell()
    const d = await screen.findByRole('dialog')
    expect(d).toHaveTextContent('Paid plans start for your account on 22 December 2026. Here is what that means for you:')
    expect(d).toHaveTextContent("Before 22 December, we'll share the plans")
  })

  test('p1 — a worker never gets the popup, even if /me said showPopup', async () => {
    const posted = shell('worker', ANN({ showPopup: true }))
    renderShell()
    await screen.findByTestId('paid-plans-bar')
    expect(popup()).toBeNull()
    expect(posted).toHaveLength(0)
  })

  test('p2 — "Got it" closes and records; focus starts on it and Tab stays inside', async () => {
    const posted = shell('owner', ANN())
    renderShell()
    const d = await screen.findByRole('dialog')
    const btn = within(d).getByRole('button', { name: 'Got it' })
    await waitFor(() => expect(btn).toHaveFocus())
    await userEvent.tab()
    expect(btn).toHaveFocus()
    await userEvent.tab({ shift: true })
    expect(btn).toHaveFocus()
    await userEvent.click(btn)
    expect(popup()).toBeNull()
    await waitFor(() => expect(posted).toHaveLength(1))
    expect(posted[0].body).toEqual({ action: 'popup_seen' })
  })

  test('p2 — Esc closes and records too', async () => {
    const posted = shell('manager', ANN())
    renderShell()
    await screen.findByRole('dialog')
    await userEvent.keyboard('{Escape}')
    expect(popup()).toBeNull()
    await waitFor(() => expect(posted.map(p => p.body)).toEqual([{ action: 'popup_seen' }]))
  })

  test('p2 — the server says already seen → no popup', async () => {
    shell('owner', ANN({ showPopup: false }))
    renderShell()
    await screen.findByTestId('paid-plans-bar')
    expect(popup()).toBeNull()
  })

  test('p3 — the support line only with a contact', async () => {
    shell('owner', ANN({ supportContact: 'hello@traced.test' }))
    const { unmount } = renderShell()
    expect(await screen.findByTestId('paid-plans-support')).toHaveTextContent('Questions? Reach us at hello@traced.test.')
    unmount()
    vi.unstubAllGlobals()
    shell('owner', ANN())
    renderShell()
    await screen.findByRole('dialog')
    expect(screen.queryByTestId('paid-plans-support')).toBeNull()
    expect(screen.queryByText(/Questions\?/)).toBeNull()
  })
})

describe('where it shows', () => {
  const EXCLUDED = [
    '/fulfill', '/fulfill/gather', '/receiving', '/receiving/r1/scan', '/pickups', '/stock-take', '/stock-take/s1/scan',
    '/stock-take/s1/review', '/returns', '/lookup', '/tag-stock/t1/scan', '/tag-stock/t1/summary', '/put-away',
    '/put-away/p1/scan', '/put-away/move-box', '/put-away/list/receipt/r1', '/place-counts/c1',
    '/transfers/t1/scan-out', '/transfers/t1/reconcile', '/scan-probe', '/scan/ABC123', '/bazar', '/bazar/e1/sell',
    '/bazar/e1/home', '/bazar/join/e1', '/billing/return',
  ]

  test('r1 — the excluded-route rule', () => {
    for (const p of EXCLUDED) expect(hidesPaidPlansAnnouncement(p), p).toBe(true)
    for (const p of ['/overview', '/orders', '/inventory', '/transfers', '/transfers/t1', '/exchanges', '/alerts',
                     '/exceptions', '/settings', '/analytics/summary', '/worker-home', '/help']) {
      expect(hidesPaidPlansAnnouncement(p), p).toBe(false)
    }
    expect(PAID_PLANS_EXCLUDED_ROUTES.length).toBeGreaterThan(0)
  })

  test.each(EXCLUDED)('r1 — hidden on %s (bar and popup)', async path => {
    shell('owner', ANN())
    renderShell(path)
    await screen.findByText('page')
    await new Promise(r => setTimeout(r, 0))
    expect(bar()).toBeNull()
    expect(popup()).toBeNull()
  })

  test.each(['/orders', '/transfers/t1', '/worker-home'])('r1 — shown on %s', async path => {
    shell('owner', ANN())
    renderShell(path)
    expect(await screen.findByTestId('paid-plans-bar')).toBeInTheDocument()
    expect(await screen.findByRole('dialog')).toBeInTheDocument()
  })

  test('r1 — never in station (tablet / kiosk) mode', async () => {
    localStorage.setItem('stationMode', 'true')
    shell('worker', ANN({ showPopup: false }))
    renderShell('/worker-home')
    await screen.findByText('page')
    await new Promise(r => setTimeout(r, 0))
    expect(bar()).toBeNull()
  })

  test('f1 — no paidPlansAnnouncement in /me (switch off, demo / review, date passed) → nothing', async () => {
    const posted = shell('owner', undefined)
    renderShell()
    await screen.findByText('page')
    await new Promise(r => setTimeout(r, 0))
    expect(bar()).toBeNull()
    expect(popup()).toBeNull()
    expect(posted).toHaveLength(0)
  })
})

describe('Arabic', () => {
  function renderAr(ui: React.ReactElement) {
    return render(<I18nextProvider i18n={i18n}>{ui}</I18nextProvider>)
  }

  test('a1 — the bar and popup render RTL with the Arabic copy and Latin digits', async () => {
    await i18n.changeLanguage('ar')
    vi.stubGlobal('fetch', () => ok({}))
    renderAr(<><PaidPlansBar me={me('owner', ANN())} onUpdate={() => {}} />
               <PaidPlansPopup me={me('owner', ANN({ supportContact: 'hello@traced.test' }))} onUpdate={() => {}} /></>)
    const b = screen.getByTestId('paid-plans-bar')
    expect(b).toHaveAttribute('dir', 'rtl')
    expect(b).toHaveTextContent('الباقات المدفوعة هتبدأ يوم 10 ديسمبر 2026. مفيش حاجة مطلوبة منك دلوقتي ومش محتاج كارت. هنبلغك لما تقدر تختار باقتك.')
    expect(within(b).getByRole('button', { name: 'إغلاق' })).toBeInTheDocument()
    const d = screen.getByRole('dialog', { name: 'تريسد هيبدأ الباقات المدفوعة' })
    expect(d).toHaveAttribute('dir', 'rtl')
    expect(d).toHaveTextContent('ابتداءً من 10 ديسمبر 2026 تريسد هيبقى بباقات مدفوعة. ده معناه إيه بالنسبالك:')
    expect(d).toHaveTextContent('قبل 10 ديسمبر هنبعتلك الباقات، وصاحب الحساب هيقدر يختار منها.')
    expect(d).toHaveTextContent('عندك أسئلة؟ كلمنا على hello@traced.test.')
    expect(within(d).getByRole('button', { name: 'تمام' })).toBeInTheDocument()
  })

  test('a1 — the later-date variant in Arabic', async () => {
    await i18n.changeLanguage('ar')
    vi.stubGlobal('fetch', () => ok({}))
    renderAr(<PaidPlansBar me={me('worker', ANN({ paidStartDate: '2026-12-15' }))} onUpdate={() => {}} />)
    expect(screen.getByTestId('paid-plans-bar')).toHaveTextContent('الباقات المدفوعة هتبدأ لحسابك يوم 15 ديسمبر 2026.')
    expect(formatPaidDate('2026-12-15', 'ar')).toBe('15 ديسمبر 2026')
    expect(formatPaidDate('2026-12-15', 'en')).toBe('15 December 2026')
    expect(formatPaidDate('2026-12-15', 'en', false)).toBe('15 December')
  })
})

describe('no plans / checkout link', () => {
  test('n1 — neither the bar nor the popup has a link, and the only buttons are dismiss / Got it', async () => {
    shell('owner', ANN({ supportContact: 'hello@traced.test' }))
    renderShell()
    const b = await screen.findByTestId('paid-plans-bar')
    const d = await screen.findByRole('dialog')
    for (const el of [b, d]) {
      expect(within(el).queryAllByRole('link')).toHaveLength(0)
      expect(el.querySelector('a, [href]')).toBeNull()
      expect(el.textContent).not.toMatch(/checkout|choose a plan|see plans|billing/i)
    }
    expect(within(b).getAllByRole('button').map(x => x.getAttribute('aria-label'))).toEqual(['Dismiss'])
    expect(within(d).getAllByRole('button').map(x => x.textContent)).toEqual(['Got it'])
  })
})
