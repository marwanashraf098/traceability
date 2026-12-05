import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { render, screen, waitFor, within } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import PortalApp from '../portal/PortalApp'
import { createPortalI18n } from '../portal/i18n'
import type { LookupLine, LookupResult, PortalConfig } from '../portal/api'

// V281 slice 2 — "Allow returns" off: the portal is exchange-only. Config carries refundsEnabled:false only then.
//   ro1 start page: "Start an exchange" + the exchange window note (EN); AR/RTL the same
//   ro2 no Return / Exchange choice — the exchange list straight away; no refund fallback; submit sends it false
//   ro3 the order can't be exchanged (exchangesOffered:false / exchanges off / no line can be) → contact the store, EN + AR/RTL
//   ro4 the only replacement (the same item again) sold out → contact the store, never "choose a refund"
//   ro5 a refused exchange (EXCHANGE_NOT_OFFERED) says contact the store, not "ask for a return"
//   ro6 control: refunds on (no key) → the choice and the fallback are still there

const CONFIG: PortalConfig = {
  storeName: 'Nour Studio', returnWindowDays: 30, reasonCodes: ['wrong_size', 'damaged', 'other'],
  logoUrl: null, brandColor: '#1F5C4A', policyText: null, autoApprove: false, pickupBooking: false,
  exchangesEnabled: true, refundsEnabled: false, replacementReasons: ['damaged'],
}

const SHIRT: LookupLine = {
  variantId: 'v-white-m', productTitle: 'Linen Shirt', variantTitle: 'White / M', imageUrl: null,
  deliveredQuantity: 1, returnableQuantity: 1, nonReturnable: false,
  optionAxes: [{ name: null, kind: 'colour' }, { name: null, kind: 'size' }],
  currentOptions: ['White', 'M'],
  exchangeOptions: [{ variantId: 'v-white-l', title: 'White / L', options: ['White', 'L'], inStock: true }],
}

const TOTE: LookupLine = {
  variantId: 'v-tote', productTitle: 'Canvas Tote', variantTitle: 'Sand', imageUrl: null,
  deliveredQuantity: 1, returnableQuantity: 1, nonReturnable: false,
  optionAxes: [{ name: null, kind: 'option' }], currentOptions: ['Sand'], exchangeOptions: [],
}

function lookupWith(lines: LookupLine[], extra: Partial<LookupResult> = {}): LookupResult {
  return { token: 'tok.sig', orderNumber: '#1047', deliveredAt: '2026-11-28T10:00:00Z', lines, pickup: null, ...extra }
}

function respond(status: number, body?: unknown) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status,
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' && body !== undefined ? 'application/json' : null) },
    json: async () => structuredClone(body), text: async () => JSON.stringify(body ?? ''),
  })
}

let config: PortalConfig
let lookupBody: LookupResult
let submitAnswer: [number, unknown]
let calls: Array<{ url: string; init: RequestInit }>

beforeEach(() => {
  config = CONFIG
  lookupBody = lookupWith([SHIRT, TOTE])
  submitAnswer = [201, { reference: 'RR-7K3F9M', status: 'requested' }]
  calls = []
  localStorage.clear()
  vi.stubGlobal('fetch', vi.fn((url: string, init: RequestInit = {}) => {
    calls.push({ url, init })
    if (url.endsWith('/config')) return respond(200, config)
    if (url.endsWith('/lookup')) return respond(200, lookupBody)
    if (url.endsWith('/requests')) return respond(...submitAnswer)
    return respond(404)
  }))
})

afterEach(() => {
  vi.unstubAllGlobals()
  document.documentElement.dir = 'ltr'
  document.documentElement.lang = 'en'
})

async function start(lang: 'en' | 'ar' = 'en') {
  const user = userEvent.setup()
  render(<I18nextProvider i18n={createPortalI18n('en')}><PortalApp slug="nourstudio" /></I18nextProvider>)
  await screen.findByRole('heading', { name: 'Start an exchange' })
  if (lang === 'ar') {
    await user.click(screen.getByRole('button', { name: 'Switch to Arabic' }))
    await waitFor(() => expect(document.documentElement.dir).toBe('rtl'))
  }
  return user
}

async function find(user: ReturnType<typeof userEvent.setup>, lang: 'en' | 'ar' = 'en') {
  await user.type(screen.getByLabelText(lang === 'ar' ? 'رقم الطلب' : 'Order number'), '#1047')
  await user.type(screen.getByLabelText(lang === 'ar' ? 'رقم الهاتف' : 'Phone number'), '010 1234 5678')
  await user.click(screen.getByRole('button', { name: lang === 'ar' ? 'ابحث عن طلبي' : 'Find my order' }))
}

function submitted() {
  const call = calls.find(c => c.url.endsWith('/requests'))
  return call ? JSON.parse(call.init.body as string) : null
}

describe('returns off — exchange-only portal', () => {
  test('ro1 — start page says exchange (EN, then AR/RTL)', async () => {
    await start()
    expect(screen.getByText(/Exchanges are accepted within 30 days of delivery\./)).toBeInTheDocument()
    expect(screen.queryByText(/Returns are accepted/)).toBeNull()
    const user = userEvent.setup()
    await user.click(screen.getByRole('button', { name: 'Switch to Arabic' }))
    expect(await screen.findByRole('heading', { name: 'ابدأ الاستبدال' })).toBeInTheDocument()
    expect(document.documentElement.dir).toBe('rtl')
    expect(screen.getByText(/يُقبل الاستبدال خلال 30 يوم من التوصيل\./)).toBeInTheDocument()
  })

  test('ro2 — no Return / Exchange choice, no refund fallback; the request carries refundFallbackOk false', async () => {
    const user = await start()
    await find(user)
    await screen.findByRole('heading', { name: 'Exchange an item' })
    expect(screen.queryByRole('radio', { name: /Return/ })).toBeNull()
    expect(screen.queryByText('Get a refund')).toBeNull()
    await user.click(within(screen.getAllByTestId('exchange-line')[0]).getByRole('radio'))
    await user.selectOptions(screen.getByLabelText('Why are you exchanging it?'), 'wrong_size')
    await user.click(screen.getByRole('button', { name: 'Continue' }))
    await screen.findByRole('heading', { name: 'Choose your new size or colour' })
    expect(screen.queryByRole('checkbox', { name: /refund instead/ })).toBeNull()
    await user.click(within(screen.getByRole('group', { name: 'Size' })).getByRole('radio', { name: 'L' }))
    await user.click(screen.getByRole('button', { name: 'Continue' }))
    await screen.findByRole('heading', { name: 'Almost done' })
    await user.click(screen.getByRole('button', { name: 'Send return request' }))
    await screen.findByRole('heading', { name: 'Exchange requested' })
    expect(submitted()).toMatchObject({ mode: 'exchange', replacementVariantId: 'v-white-l', refundFallbackOk: false })
  })

  test.each([
    ['exchangesOffered:false', () => { lookupBody = lookupWith([SHIRT], { exchangesOffered: false }) }],
    ['exchanges off', () => { config = { ...CONFIG, exchangesEnabled: undefined } }],
    ['no line can be exchanged', () => { lookupBody = lookupWith([TOTE]) }],
  ])('ro3 — %s → contact the store (EN)', async (_name, arrange) => {
    arrange()
    const user = await start()
    await find(user)
    const box = await screen.findByTestId('contact-store')
    expect(box).toHaveAttribute('data-kind', 'noExchange')
    expect(within(box).getByRole('heading', { name: 'Contact ⁨Nour Studio⁩' })).toBeInTheDocument()
    expect(box).toHaveTextContent("This order can't be exchanged online")
    expect(screen.queryByText(/refund instead|Get a refund/)).toBeNull()
    expect(screen.queryByRole('heading', { name: 'What would you like to return?' })).toBeNull()
    await user.click(screen.getByRole('button', { name: 'Look up another order' }))
    await screen.findByRole('heading', { name: 'Start an exchange' })
  })

  test('ro3 — Arabic / RTL', async () => {
    lookupBody = lookupWith([SHIRT], { exchangesOffered: false })
    const user = await start('ar')
    await find(user, 'ar')
    const box = await screen.findByTestId('contact-store')
    expect(document.documentElement.dir).toBe('rtl')
    expect(box).toHaveTextContent('تواصل مع')
    expect(box).toHaveTextContent('لا يمكن استبدال هذا الطلب عبر الإنترنت')
    expect(screen.getByRole('button', { name: 'ابحث عن طلب آخر' })).toBeInTheDocument()
  })

  test('ro4 — the only replacement (the same item) sold out → contact the store', async () => {
    lookupBody = lookupWith([{ ...TOTE, sameItem: { inStock: false } }])
    const user = await start()
    await find(user)
    await screen.findByRole('heading', { name: 'Exchange an item' })
    await user.click(within(screen.getAllByTestId('exchange-line')[0]).getByRole('radio'))
    await user.selectOptions(screen.getByLabelText('Why are you exchanging it?'), 'damaged')
    await user.click(screen.getByRole('button', { name: 'Continue' }))
    const box = await screen.findByTestId('contact-store')
    expect(box).toHaveAttribute('data-kind', 'soldOut')
    expect(box).toHaveTextContent('The same item is out of stock right now')
    expect(screen.queryByText(/choose a refund/)).toBeNull()
  })

  test('ro5 — EXCHANGE_NOT_OFFERED says contact the store', async () => {
    submitAnswer = [400, { message: 'x', code: 'EXCHANGE_NOT_OFFERED' }]
    const user = await start()
    await find(user)
    await screen.findByRole('heading', { name: 'Exchange an item' })
    await user.click(within(screen.getAllByTestId('exchange-line')[0]).getByRole('radio'))
    await user.selectOptions(screen.getByLabelText('Why are you exchanging it?'), 'wrong_size')
    await user.click(screen.getByRole('button', { name: 'Continue' }))
    await user.click(within(await screen.findByRole('group', { name: 'Size' })).getByRole('radio', { name: 'L' }))
    await user.click(screen.getByRole('button', { name: 'Continue' }))
    await user.click(await screen.findByRole('button', { name: 'Send return request' }))
    expect(await screen.findByText("Exchanges aren't available for this order. Please contact the store.")).toBeInTheDocument()
    expect(screen.queryByText(/ask for a return instead/)).toBeNull()
  })

  test('ro6 — control: returns on keeps the choice and the fallback', async () => {
    config = { ...CONFIG, refundsEnabled: undefined }
    const user = userEvent.setup()
    render(<I18nextProvider i18n={createPortalI18n('en')}><PortalApp slug="nourstudio" /></I18nextProvider>)
    await screen.findByRole('heading', { name: 'Start a return' })
    await find(user)
    await screen.findByRole('heading', { name: 'What would you like to do?' })
    expect(screen.getByRole('radio', { name: /Return/ })).toBeChecked()
  })
})
