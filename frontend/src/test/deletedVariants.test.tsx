import { test, expect, vi, afterEach } from 'vitest'
import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { renderWithProviders } from './renderWithProviders'
import StockTab from '../pages/inventory/StockTab'

// Deleted Shopify variants, Part B:
//   dv1 — a variant with shopifyDeleted shows the "Deleted in Shopify" badge and "Move pieces"; its live twin doesn't
//   dv2 — "Move pieces" loads the candidates (dry run) and the confirm POSTs /variants/{id}/remap {toVariantId}
//   dv3 — the alert's link (?remap=<id>) opens the dialog directly

const json = (body: unknown) => new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } })

const stock = {
  items: [{
    id: 'p1', title: 'Jacket', imageUrl: null, status: 'active', onHand: 3, committed: 0, available: 3,
    variants: [
      { id: 'dead', title: 'XL', sku: 'S1', price: 100, onHand: 3, committed: 0, available: 3, shopifySync: 'failed', shopifyDeleted: true },
      { id: 'live', title: 'XL', sku: 'S1', price: 100, onHand: 0, committed: 0, available: 0, shopifySync: 'synced' },
    ],
  }],
  nextCursor: null,
}

const candidates = {
  variantId: 'dead', productTitle: 'Jacket', title: 'XL', shopifyDeleted: true,
  candidates: [{ variantId: 'live', title: 'XL', sku: 'S1', status: 'would_apply', reason: null, moving: { available: 3 } }],
}

function stub() {
  const calls: { url: string; init?: RequestInit }[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    calls.push({ url, init })
    if (url.includes('/inventory/stock')) return json(stock)
    if (url.includes('/remap-candidates')) return json(candidates)
    if (url.includes('/remap')) return json({ status: 'applied' })
    return json([])
  }))
  return calls
}

afterEach(() => { vi.unstubAllGlobals() })

test('dv1: badge + Move pieces only on the deleted variant', async () => {
  const user = userEvent.setup()
  stub()
  renderWithProviders(<StockTab />)
  await user.click(await screen.findByText('Jacket'))
  expect(await screen.findByText('Deleted in Shopify')).toBeTruthy()
  expect(screen.getByTestId('remap-dead')).toBeTruthy()
  expect(screen.queryByTestId('remap-live')).toBeNull()
  expect(screen.getAllByText('Deleted in Shopify')).toHaveLength(1)
})

test('dv2: Move pieces → candidates → confirm posts the remap', async () => {
  const user = userEvent.setup()
  const calls = stub()
  renderWithProviders(<StockTab />)
  await user.click(await screen.findByText('Jacket'))
  await user.click(await screen.findByTestId('remap-dead'))
  expect(await screen.findByText('3 piece(s) will move')).toBeTruthy()
  await user.click(screen.getByTestId('remap-confirm-live'))
  await screen.findByTestId('remap-done')
  const post = calls.find(c => c.url.endsWith('/variants/dead/remap'))!
  expect(post.init?.method).toBe('POST')
  expect(JSON.parse(String(post.init?.body))).toEqual({ toVariantId: 'live' })
})

test('dv3: ?remap=<id> opens the dialog', async () => {
  const calls = stub()
  renderWithProviders(<StockTab />, { initialEntries: ['/inventory?remap=dead'] })
  expect(await screen.findByTestId('remap-dialog')).toBeTruthy()
  await waitFor(() => expect(calls.some(c => c.url.includes('/variants/dead/remap-candidates'))).toBe(true))
  expect(await screen.findByText(/Jacket — XL was deleted in Shopify/)).toBeTruthy()
})
