import { test, expect, describe, vi, beforeEach, afterEach } from 'vitest'
import { Routes, Route, MemoryRouter } from 'react-router-dom'
import { render } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import userEvent from '@testing-library/user-event'
import { screen, waitFor } from './renderWithProviders'
import { ToastProvider } from '../components/ui'
import { StationProvider } from '../components/StationProvider'
import * as api from '../api'
import i18n from '../i18n'
import StockTake from '../pages/StockTake'

// 123ru7v3w65 — the open screen warns about open transfers with pieces in the chosen scope. Information only: the
// count still opens.

vi.mock('../api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api')>()
  return {
    ...actual,
    listStockTakeSessions: vi.fn(),
    getStockTakeSummary: vi.fn(),
    previewStockTakeOpenTransfers: vi.fn(),
    openStockTakeSession: vi.fn(),
    searchVariants: vi.fn(),
  }
})

const BRING_BACK: api.StockTakeOpenTransfer = {
  id: '572a4af9-bb2d-4a7b-8bf2-368a26ec3aa8', mode: 'relocate_return', status: 'preparing', direction: 'inbound',
  from: 'Lokaminia', to: 'Main Warehouse', pieceCount: 30,
}
const SEND_OUT: api.StockTakeOpenTransfer = {
  id: '6e5969e3-fb92-4af4-be2c-b83285d959e7', mode: 'round_trip', status: 'preparing', direction: 'outbound',
  from: 'Main Warehouse', to: 'Showroom', pieceCount: 2,
}

function renderLanding() {
  return render(
    <StationProvider>
      <MemoryRouter initialEntries={['/stock-take']}>
        <I18nextProvider i18n={i18n}>
          <ToastProvider>
            <Routes>
              <Route path="/stock-take" element={<StockTake />} />
              <Route path="/stock-take/:id/scan" element={<p>scan screen</p>} />
            </Routes>
          </ToastProvider>
        </I18nextProvider>
      </MemoryRouter>
    </StationProvider>,
  )
}

async function openCreateForm() {
  await userEvent.click(await screen.findByRole('button', { name: new RegExp(i18n.t('stocktake.new')) }))
}

describe('123ru7v3w65 — open-time warning on the New Stock Take screen', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.listStockTakeSessions).mockResolvedValue([])
    vi.mocked(api.getStockTakeSummary).mockResolvedValue({
      countsThisMonth: 0, piecesWrittenOff: 0, avgVariancePercent: null, openSessions: 0 })
  })
  afterEach(async () => { await i18n.changeLanguage('en') })

  test('otw1 — lists inbound + outbound transfers with links, and the count still opens', async () => {
    await i18n.changeLanguage('en')
    vi.mocked(api.previewStockTakeOpenTransfers).mockResolvedValue({ locationId: 'loc-1', openTransfers: [SEND_OUT, BRING_BACK] })
    vi.mocked(api.openStockTakeSession).mockResolvedValue({
      sessionId: 'session-9', locationId: 'loc-1', scopeType: 'all', piecesSnapshotted: 14, openTransfers: [SEND_OUT, BRING_BACK] })
    renderLanding()
    await openCreateForm()

    const notice = await screen.findByTestId('stocktake-open-transfers')
    expect(api.previewStockTakeOpenTransfers).toHaveBeenCalledWith(undefined)
    expect(notice).toHaveTextContent('Some pieces in this count are on open transfers')
    expect(screen.getByTestId(`open-transfer-${BRING_BACK.id}`))
      .toHaveTextContent('Coming from Lokaminia — not received yet · Pieces: 30')
    expect(screen.getByTestId(`open-transfer-${SEND_OUT.id}`))
      .toHaveTextContent('Going to Showroom — not sent yet · Pieces: 2')
    expect(screen.getByTestId(`open-transfer-${BRING_BACK.id}`).querySelector('a'))
      .toHaveAttribute('href', `/transfers/${BRING_BACK.id}`)

    await userEvent.click(screen.getByRole('button', { name: i18n.t('stocktake.create.submit') }))
    await waitFor(() => expect(api.openStockTakeSession).toHaveBeenCalledTimes(1))
    expect(await screen.findByText('scan screen')).toBeInTheDocument()
  })

  test('otw2 — nothing on the way: no warning; a preview that fails never blocks either', async () => {
    vi.mocked(api.previewStockTakeOpenTransfers).mockRejectedValue(new Error('network down'))
    vi.mocked(api.openStockTakeSession).mockResolvedValue({
      sessionId: 'session-10', locationId: 'loc-1', scopeType: 'all', piecesSnapshotted: 3 })
    renderLanding()
    await openCreateForm()
    await waitFor(() => expect(api.previewStockTakeOpenTransfers).toHaveBeenCalled())
    expect(screen.queryByTestId('stocktake-open-transfers')).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: i18n.t('stocktake.create.submit') }))
    expect(await screen.findByText('scan screen')).toBeInTheDocument()
  })

  test('otw3 — Arabic / RTL: the same warning in Arabic', async () => {
    await i18n.changeLanguage('ar')
    vi.mocked(api.previewStockTakeOpenTransfers).mockResolvedValue({ locationId: 'loc-1', openTransfers: [BRING_BACK, SEND_OUT] })
    renderLanding()
    await openCreateForm()
    const notice = await screen.findByTestId('stocktake-open-transfers')
    expect(notice).toHaveTextContent('بعض القطع ضمن هذا الجرد على عمليات نقل مفتوحة')
    expect(notice).toHaveTextContent('قادمة من Lokaminia — لم تُستلم بعد · عدد القطع: 30')
    expect(notice).toHaveTextContent('ذاهبة إلى Showroom — لم تُرسل بعد · عدد القطع: 2')
    expect(notice).toHaveTextContent('افتح عملية النقل')
    expect(document.documentElement.dir).toBe('rtl')
  })
})
