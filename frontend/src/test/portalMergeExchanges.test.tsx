import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { render, screen, waitFor, within } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import PortalApp from '../portal/PortalApp'
import { createPortalI18n } from '../portal/i18n'
import type { LookupLine, LookupResult, PortalConfig } from '../portal/api'

// Merge exchange requests (2026-12-01) — the customer portal. Fakes match PortalService: the lookup carries
// exchangeMaxItems (10) only when this order may have a multi-item exchange, openExchange {reference, items,
// exchangeKind?} when the customer has a requested exchange they can add to, combinedRequests [{reference,
// combinedWith}] when the store combined requests. Multi-item submit / quote: every line (quantity 1) carries its own
// replacementVariantId; "add to it" POSTs the same lines body to /requests/{reference}/items → 200
// {reference, status, itemsCount}, or 409 {code: REQUEST_ALREADY_DECIDED} (then it's sent as a new request).

const CONFIG: PortalConfig = {
  storeName: 'Nour Studio', returnWindowDays: 30, reasonCodes: ['wrong_size', 'other'],
  logoUrl: null, brandColor: '#1F5C4A', policyText: null, autoApprove: false, pickupBooking: false,
  exchangesEnabled: true,
}

const SHIRT: LookupLine = {
  variantId: 'v-white-m', productTitle: 'Linen Shirt', variantTitle: 'White / M', imageUrl: null,
  deliveredQuantity: 1, returnableQuantity: 1, nonReturnable: false,
  optionAxes: [{ name: null, kind: 'colour' }, { name: null, kind: 'size' }], currentOptions: ['White', 'M'],
  exchangeOptions: [
    { variantId: 'v-white-l', title: 'White / L', options: ['White', 'L'], inStock: true },
    { variantId: 'v-black-m', title: 'Black / M', options: ['Black', 'M'], inStock: true },
  ],
}

const PANTS: LookupLine = {
  variantId: 'v-pants-32', productTitle: 'Chino Pants', variantTitle: '32', imageUrl: null,
  deliveredQuantity: 1, returnableQuantity: 1, nonReturnable: false,
  optionAxes: [{ name: null, kind: 'size' }], currentOptions: ['32'],
  exchangeOptions: [
    { variantId: 'v-pants-30', title: '30', options: ['30'], inStock: true },
    { variantId: 'v-pants-34', title: '34', options: ['34'], inStock: true },
  ],
}

function lookupWith(extra: Partial<LookupResult> = {}): LookupResult {
  return { token: 'tok.sig', orderNumber: '#3613', deliveredAt: '2026-11-18T10:00:00Z', lines: [SHIRT, PANTS], pickup: null,
    exchangeMaxItems: 10, ...extra }
}

function respond(status: number, body?: unknown) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status,
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' && body !== undefined ? 'application/json' : null) },
    json: async () => structuredClone(body), text: async () => JSON.stringify(body ?? ''),
  })
}

let lookupBody: LookupResult
let addStatus: number
let calls: Array<{ url: string; init: RequestInit }>

beforeEach(() => {
  lookupBody = lookupWith()
  addStatus = 200
  calls = []
  localStorage.clear()
  vi.stubGlobal('fetch', vi.fn((url: string, init: RequestInit = {}) => {
    calls.push({ url, init })
    if (url.endsWith('/config')) return respond(200, CONFIG)
    if (url.endsWith('/lookup')) return respond(200, lookupBody)
    if (url.endsWith('/items')) {
      return addStatus === 200 ? respond(200, { reference: 'RR-OPEN01', status: 'requested', itemsCount: 2 })
        : respond(409, { code: 'REQUEST_ALREADY_DECIDED' })
    }
    if (url.endsWith('/requests')) return respond(201, { reference: 'RR-NEW001', status: 'requested' })
    if (url.endsWith('/quote')) {
      return respond(200, { applies: true, kind: 'exchange', currency: 'EGP', itemValue: '1000', approximate: false, fee: '50',
        feeWaived: false, waiveReason: null, mode: 'fixed', percent: null, refundDue: null, collect: '250', nothingOwed: false,
        priceDifference: '200', paidPrice: '1000', replacementPrice: '1200', customerOwed: '0', codBy: 'bosta' })
    }
    return respond(404)
  }))
})

afterEach(() => {
  vi.unstubAllGlobals()
  document.documentElement.dir = 'ltr'
  document.documentElement.lang = 'en'
})

async function toItems() {
  const user = userEvent.setup()
  render(<I18nextProvider i18n={createPortalI18n('en')}><PortalApp slug="nourstudio" /></I18nextProvider>)
  await screen.findByRole('heading', { name: 'Start a return' })
  await user.type(screen.getByLabelText('Order number'), '#3613')
  await user.type(screen.getByLabelText('Phone number'), '010 1234 5678')
  await user.click(screen.getByRole('button', { name: 'Find my order' }))
  await screen.findByRole('heading', { name: 'What would you like to do?' })
  return user
}

function bodyOf(suffix: string) {
  const call = calls.find(c => c.url.endsWith(suffix))
  return call ? JSON.parse(call.init.body as string) : null
}

/** Exchange mode → tick the given lines (by index) with a reason each → Continue. */
async function pickLines(user: ReturnType<typeof userEvent.setup>, indexes: number[]) {
  for (const i of indexes) {
    const line = screen.getAllByTestId('exchange-line')[i]
    await user.click(within(line).getByRole('checkbox'))
    await user.selectOptions(within(screen.getAllByTestId('exchange-line')[i]).getByLabelText('Why are you exchanging it?'), 'wrong_size')
  }
  await user.click(screen.getByRole('button', { name: 'Continue' }))
}

describe('multi-item exchange', () => {
  test('several lines, each with its OWN replacement → lines[].replacementVariantId, no top-level one', async () => {
    const user = await toItems()
    await user.click(screen.getByRole('radio', { name: /Exchange/ }))
    expect(screen.getAllByTestId('exchange-line').every(l => within(l).queryByRole('checkbox') != null)).toBe(true)
    expect(screen.getByTestId('multi-limit')).toHaveTextContent('You can exchange up to 10 items in one request.')
    await pickLines(user, [0, 1])

    await screen.findByRole('heading', { name: 'Choose the new size or colour for each item' })
    const items = screen.getAllByTestId('multi-item')
    expect(items).toHaveLength(2)
    expect(screen.getByRole('button', { name: 'Continue' })).toBeDisabled()
    await user.click(within(within(items[0]).getByRole('group', { name: 'Size' })).getByRole('radio', { name: 'L' }))
    await user.click(within(within(items[1]).getByRole('group', { name: 'Size' })).getByRole('radio', { name: '34' }))
    await user.click(screen.getByRole('button', { name: 'Continue' }))

    const summary = await screen.findAllByTestId('summary-line')
    expect(summary.map(s => s.textContent)).toEqual([
      expect.stringContaining('Linen Shirt · White · M → White · L'), expect.stringContaining('Chino Pants · 32 → 34'),
    ])
    await user.click(screen.getByRole('button', { name: 'Send return request' }))
    await screen.findByTestId('reference')
    const body = bodyOf('/requests')
    expect(body.mode).toBe('exchange')
    expect(body.replacementVariantId).toBeUndefined()
    expect(body.lines).toEqual([
      { variantId: 'v-white-m', quantity: 1, reasonCode: 'wrong_size', replacementVariantId: 'v-white-l' },
      { variantId: 'v-pants-32', quantity: 1, reasonCode: 'wrong_size', replacementVariantId: 'v-pants-34' },
    ])
    expect(screen.getByTestId('sent-lead')).toHaveTextContent('Linen Shirt · White · M → White · L')
    expect(screen.getByTestId('sent-lead')).toHaveTextContent('Chino Pants · 32 → 34')
  })

  test('the quote carries the same per-line replacements and shows ONE total for the request', async () => {
    lookupBody = lookupWith({ fees: { refund: false, exchange: true } })
    const user = await toItems()
    await user.click(screen.getByRole('radio', { name: /Exchange/ }))
    await pickLines(user, [0, 1])
    const items = await screen.findAllByTestId('multi-item')
    await user.click(within(within(items[0]).getByRole('group', { name: 'Size' })).getByRole('radio', { name: 'L' }))
    await user.click(within(within(items[1]).getByRole('group', { name: 'Size' })).getByRole('radio', { name: '34' }))
    await user.click(screen.getByRole('button', { name: 'Continue' }))
    const fee = await screen.findByTestId('fee-summary')
    expect(within(fee).getByTestId('fee-collect')).toHaveTextContent('EGP 250')
    const q = bodyOf('/quote')
    expect(q.mode).toBe('exchange')
    expect(q.lines.map((l: { replacementVariantId: string }) => l.replacementVariantId)).toEqual(['v-white-l', 'v-pants-34'])
  })

  test('no more lines than exchangeMaxItems can be ticked', async () => {
    lookupBody = lookupWith({ exchangeMaxItems: 1 })
    const user = await toItems()
    await user.click(screen.getByRole('radio', { name: /Exchange/ }))
    const [first, second] = screen.getAllByTestId('exchange-line')
    await user.click(within(first).getByRole('checkbox'))
    expect(within(second).getByRole('checkbox')).toBeDisabled()
    expect(screen.getByTestId('multi-limit')).toHaveTextContent("That's the most items for one exchange.")
  })
})

describe('add to the open exchange', () => {
  const OPEN = { reference: 'RR-OPEN01', items: [{ productTitle: 'Linen Shirt', variantTitle: 'White / M',
    replacementProductTitle: 'Linen Shirt', replacementVariantTitle: 'White / L' }] }

  test('offered first; "Add to RR-…" POSTs the lines to /requests/{ref}/items → "Added to RR-…"', async () => {
    lookupBody = lookupWith({ openExchange: OPEN, lines: [{ ...SHIRT, returnableQuantity: 0 }, PANTS] })
    const user = await toItems()
    await user.click(screen.getByRole('radio', { name: /Exchange/ }))
    const offer = screen.getByTestId('open-exchange')
    expect(offer).toHaveTextContent('Request RR-OPEN01 for this order is waiting for Nour Studio')
    expect(within(offer).getByTestId('open-exchange-item')).toHaveTextContent('Linen Shirt · White / M → White / L')
    expect(screen.queryAllByTestId('exchange-line')).toHaveLength(0)
    await user.click(within(offer).getByRole('button', { name: 'Add to RR-OPEN01' }))
    expect(screen.getByTestId('adding-to')).toHaveTextContent('Adding to RR-OPEN01')
    await pickLines(user, [1])
    await user.click(within(screen.getByRole('group', { name: 'Size' })).getByRole('radio', { name: '30' }))
    await user.click(screen.getByRole('button', { name: 'Add to RR-OPEN01' }))

    await screen.findByRole('heading', { name: 'Added to RR-OPEN01' })
    const call = calls.find(c => c.url.endsWith('/requests/RR-OPEN01/items'))!
    expect((call.init.headers as Record<string, string>).Authorization).toBe('Bearer tok.sig')
    expect(JSON.parse(call.init.body as string)).toEqual({ mode: 'exchange',
      lines: [{ variantId: 'v-pants-32', quantity: 1, reasonCode: 'wrong_size', replacementVariantId: 'v-pants-30' }] })
    expect(calls.some(c => c.url.endsWith('/requests'))).toBe(false)
    expect(screen.getByTestId('reference')).toHaveTextContent('RR-OPEN01')
    expect(screen.getByTestId('added-count')).toHaveTextContent('Your exchange now has 2 items.')
  })

  test('409 REQUEST_ALREADY_DECIDED → told so, and it continues as a NEW request', async () => {
    addStatus = 409
    lookupBody = lookupWith({ openExchange: OPEN })
    const user = await toItems()
    await user.click(screen.getByRole('radio', { name: /Exchange/ }))
    await user.click(screen.getByRole('button', { name: 'Add to RR-OPEN01' }))
    await pickLines(user, [1])
    await user.click(within(screen.getByRole('group', { name: 'Size' })).getByRole('radio', { name: '30' }))
    await user.click(screen.getByRole('button', { name: 'Add to RR-OPEN01' }))

    expect(await screen.findByTestId('decided-banner'))
      .toHaveTextContent('Nour Studio already handled RR-OPEN01, so this is sent as a new request.')
    await user.click(screen.getByRole('button', { name: 'Send return request' }))
    await screen.findByTestId('reference')
    expect(screen.getByTestId('reference')).toHaveTextContent('RR-NEW001')
    expect(bodyOf('/requests').lines).toEqual([
      { variantId: 'v-pants-32', quantity: 1, reasonCode: 'wrong_size', replacementVariantId: 'v-pants-30' }])
  })

  test('the customer can decline and make a new request', async () => {
    lookupBody = lookupWith({ openExchange: OPEN })
    const user = await toItems()
    await user.click(screen.getByRole('radio', { name: /Exchange/ }))
    await user.click(screen.getByRole('button', { name: 'Make a new request' }))
    expect(screen.queryByTestId('open-exchange')).toBeNull()
    expect(screen.getAllByTestId('exchange-line')).toHaveLength(2)
    await pickLines(user, [0])
    expect(screen.getByRole('button', { name: 'Continue' })).toBeInTheDocument()
  })
})

describe('combined requests', () => {
  test('"Your request RR-A was combined with RR-B" — never closed or cancelled', async () => {
    lookupBody = lookupWith({ combinedRequests: [{ reference: 'RR-AAAA11', combinedWith: 'RR-BBBB22' }] })
    await toItems()
    const note = screen.getByTestId('combined-requests')
    expect(note).toHaveTextContent('Your request RR-AAAA11 was combined with RR-BBBB22.')
    expect(note.textContent).not.toMatch(/closed|cancel/i)
  })

  test('Arabic', async () => {
    lookupBody = lookupWith({ combinedRequests: [{ reference: 'RR-AAAA11', combinedWith: 'RR-BBBB22' }] })
    const user = await toItems()
    await user.click(screen.getByRole('button', { name: 'Switch to Arabic' }))
    await waitFor(() => expect(document.documentElement.dir).toBe('rtl'))
    expect(screen.getByTestId('combined-requests')).toHaveTextContent('تم دمج طلبك RR-AAAA11 مع RR-BBBB22.')
  })
})
