import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import userEvent from '@testing-library/user-event'
import { renderWithProviders, screen, waitFor } from './renderWithProviders'
import LocationsTab from '../pages/settings/LocationsTab'
import { setAccessToken, clearAccessToken } from '../auth'

// 2026-12-12 (Allshades › Lokaminia) — Settings › Locations › Archive: when the server's refusal says everything left
// at the location was moved there for good (details.canConfirmGone), the owner can tick "they're gone" and archive
// anyway; the second request carries transferredOutGone. Without canConfirmGone there is no such option.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return { ...actual, getRoleFromToken: vi.fn(() => 'owner') }
})

function fakeResponse(data: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300, status, statusText: status === 409 ? 'Conflict' : '',
    headers: { get: (k: string) => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    json: async () => structuredClone(data),
  })
}

const rows = [
  { id: 'main', name: 'Main Warehouse', type: 'warehouse', is_default: true, is_fulfillment: true,
    shopify_location_id: null, shopify_sync_status: 'unsynced', shopify_sync_error: null, shopify_synced_at: null },
  { id: 'lok', name: 'Lokaminia', type: 'warehouse', is_default: false, is_fulfillment: false, shopify_sync_mode: 'remove',
    shopify_location_id: null, shopify_sync_status: 'unsynced', shopify_sync_error: null, shopify_synced_at: null },
]

beforeEach(() => setAccessToken('test-token-archive-gone'))
afterEach(() => { vi.unstubAllGlobals(); clearAccessToken() })

describe('Locations — Archive with transferred-out pieces', () => {
  test('the refusal offers the confirm; ticking it sends transferredOutGone and reloads', async () => {
    const bodies: unknown[] = []
    let lists = 0
    vi.stubGlobal('fetch', vi.fn((url: string, opts?: RequestInit) => {
      if (url === '/api/v1/locations' && !opts?.method) { lists++; return fakeResponse(rows) }
      if (url === '/api/v1/locations/lok/archive') {
        const body = JSON.parse(String(opts?.body ?? '{}'))
        bodies.push(body)
        return body.transferredOutGone
          ? fakeResponse({ id: 'lok', archived: true })
          : fakeResponse({ code: 'LOCATION_NOT_EMPTY',
              message_en: 'This location still has 8 pieces. 8 of them were moved here for good — use Transfers › Bring back to return them.',
              message_ar: 'هذا الموقع ما زال به 8 قطعة.',
              details: { pieces: 8, openTransfers: 0, transferredOut: 8, canConfirmGone: true } }, 409)
      }
      return fakeResponse({})
    }))
    const user = userEvent.setup()
    renderWithProviders(<LocationsTab />)
    await user.click(await screen.findByTestId('archive-lok'))

    expect(await screen.findByTestId('archive-error-lok')).toHaveTextContent('Bring back')
    const confirm = screen.getByTestId('archive-gone-confirm-lok')
    expect(screen.getByTestId('archive-gone-lok'))
      .toHaveTextContent('These 8 pieces were moved here for good and are no longer there — archive anyway.')
    expect(screen.getByTestId('archive-gone-submit-lok')).toBeDisabled()

    await user.click(confirm)
    await user.click(screen.getByTestId('archive-gone-submit-lok'))
    await waitFor(() => expect(lists).toBe(2))
    expect(bodies).toEqual([{}, { transferredOutGone: true }])
  })

  test('no canConfirmGone (something still in stock there) → only the refusal, no confirm', async () => {
    vi.stubGlobal('fetch', vi.fn((url: string, opts?: RequestInit) => {
      if (url === '/api/v1/locations' && !opts?.method) return fakeResponse(rows)
      if (url === '/api/v1/locations/lok/archive') {
        return fakeResponse({ code: 'LOCATION_NOT_EMPTY', message_en: 'This location still has 9 pieces.',
          message_ar: 'ما زال به 9 قطع.', details: { pieces: 9, openTransfers: 0, transferredOut: 8 } }, 409)
      }
      return fakeResponse({})
    }))
    const user = userEvent.setup()
    renderWithProviders(<LocationsTab />)
    await user.click(await screen.findByTestId('archive-lok'))
    expect(await screen.findByTestId('archive-error-lok')).toHaveTextContent('still has 9 pieces')
    expect(screen.queryByTestId('archive-gone-lok')).toBeNull()
  })
})
