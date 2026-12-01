import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { render, screen, within } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import PortalApp from '../portal/PortalApp'
import { createPortalI18n, PortalLang } from '../portal/i18n'
import type { LookupResult, PortalConfig } from '../portal/api'
import en from '../portal/locales/en.json'
import ar from '../portal/locales/ar.json'

// Prod incident 2026-12-01: every refused submission said only "We couldn't accept this return request". The 400 now
// carries a reason code and the portal shows that reason in the customer's language (EN + AR); an unknown code or none
// keeps the generic line.

const CONFIG: PortalConfig = {
  storeName: 'Nour Studio', returnWindowDays: 30,
  reasonCodes: ['wrong_size', 'damaged', 'not_as_pictured', 'wrong_item', 'changed_mind', 'other'],
  logoUrl: null, brandColor: '#1F5C4A', policyText: null,
  autoApprove: false, pickupBooking: false,
}

const LOOKUP: LookupResult = {
  token: 'tok.sig', orderNumber: '#1047', deliveredAt: '2026-09-18T10:00:00Z',
  lines: [
    { variantId: 'v-shirt', productTitle: 'Linen Shirt', variantTitle: 'White · M', imageUrl: null, deliveredQuantity: 1, returnableQuantity: 1, nonReturnable: false },
  ],
}

type Reply = { status: number; body?: unknown }
let submitReply: Reply

function respond({ status, body }: Reply) {
  return Promise.resolve({
    ok: status >= 200 && status < 300,
    status,
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' && body !== undefined ? 'application/json' : null) },
    json: async () => structuredClone(body),
    text: async () => JSON.stringify(body ?? ''),
  })
}

function fakeFetch(url: string) {
  if (url.endsWith('/config')) return respond({ status: 200, body: CONFIG })
  if (url.endsWith('/lookup')) return respond({ status: 200, body: LOOKUP })
  if (url.endsWith('/requests')) return respond(submitReply)
  return respond({ status: 404 })
}

beforeEach(() => {
  localStorage.clear()
  vi.stubGlobal('fetch', vi.fn(fakeFetch))
})

afterEach(() => {
  vi.unstubAllGlobals()
  document.documentElement.dir = 'ltr'
  document.documentElement.lang = 'en'
})

type Dict = Record<string, unknown>
/** A key's text in a locale ("a.b.c"). */
function at(dict: Dict, path: string): string {
  return path.split('.').reduce<unknown>((d, k) => (d as Dict)[k], dict) as string
}

/** Lookup → choose the shirt → details, in the given language, then send. */
async function sendIn(lang: PortalLang) {
  const L = (path: string) => at((lang === 'ar' ? ar : en) as Dict, path)
  const user = userEvent.setup()
  render(<I18nextProvider i18n={createPortalI18n(lang)}><PortalApp slug="nourstudio" /></I18nextProvider>)
  await screen.findByRole('heading', { name: L('p1.title') })
  await user.type(screen.getByLabelText(L('p1.orderLabel')), '#1047')
  await user.type(screen.getByLabelText(L('p1.phoneLabel')), '010 1234 5678')
  await user.click(screen.getByRole('button', { name: L('p1.find') }))
  await screen.findByRole('heading', { name: L('p2.title') })
  const shirt = screen.getByText('Linen Shirt').closest('section')!
  await user.click(within(shirt).getByRole('button', { name: L('p2.increase') }))
  await user.selectOptions(within(shirt).getByLabelText(L('p2.reasonLabel')), 'wrong_size')
  await user.click(screen.getByRole('button', { name: L('p2.continue') }))
  await screen.findByRole('heading', { name: L('p3.title') })
  await user.click(screen.getByRole('button', { name: L('p3.send') }))
  return screen.findByTestId('send-banner')
}

describe('a refused submission says why (2026-12-01)', () => {
  test('EN: the reason code shows its own message, not the generic one', async () => {
    submitReply = { status: 400, body: { message: "We couldn't accept this return request. Please start again.", code: 'ITEM_NOT_AVAILABLE' } }
    const banner = await sendIn('en')
    expect(banner).toHaveTextContent(en.errors.invalidCode.ITEM_NOT_AVAILABLE)
    expect(banner).not.toHaveTextContent(en.errors.invalid)
  })

  test('AR: the same reason in Arabic (RTL)', async () => {
    submitReply = { status: 400, body: { message: "We couldn't accept this return request. Please start again.", code: 'REPLACEMENT_MISSING' } }
    const banner = await sendIn('ar')
    expect(document.documentElement.dir).toBe('rtl')
    expect(banner).toHaveTextContent(ar.errors.invalidCode.REPLACEMENT_MISSING)
  })

  test('an unknown code (or none) keeps the generic line', async () => {
    submitReply = { status: 400, body: { message: 'x', code: 'SOMETHING_NEW' } }
    expect(await sendIn('en')).toHaveTextContent(en.errors.invalid)
  })

  test('every reason code has Arabic copy', () => {
    expect(Object.keys(ar.errors.invalidCode).sort()).toEqual(Object.keys(en.errors.invalidCode).sort())
  })
})
