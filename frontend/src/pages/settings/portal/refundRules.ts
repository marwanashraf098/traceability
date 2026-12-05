/**
 * V281 — "Allow returns (refunds)" in Settings → Returns portal: the pure rules the tab greys controls by. Nothing here
 * changes a saved value — a control that doesn't apply keeps its value for when it applies again.
 */

/** What the exchange pricing on screen allows; null while exchange pricing is hidden for the store (fees off). */
export interface ExchangeMoneyInput {
  anyProduct: boolean
  freeVariantSwaps: boolean
  sameProductSwapRefunds: boolean
  /** Slice 3 — "Block cheaper exchanges"; absent = off. */
  blockCheaper?: boolean
}

/**
 * THE refund-methods rule: are customers ever asked how they want their money back? The portal asks only when the
 * store owes the customer (PortalService.refundChoice): a refund, or an exchange to something cheaper. So the methods
 * apply when returns are on, or when exchanges are on and an exchange can leave the store owing money — a price
 * difference is used (another product, or same-product swaps that aren't free and may refund) and cheaper exchanges
 * aren't blocked. Without exchange pricing an exchange is never priced, so never owed.
 */
export function refundMethodsApply(s: { refundsOn: boolean; exchangesOn: boolean; pricing: ExchangeMoneyInput | null }): boolean {
  if (s.refundsOn) return true
  if (!s.exchangesOn || !s.pricing) return false
  const p = s.pricing
  if (p.blockCheaper) return false
  return p.anyProduct || (!p.freeVariantSwaps && p.sameProductSwapRefunds)
}

/** "Customers need at least one": which switch may not be turned off with the draft as it stands. */
export function atLeastOneLocks(s: { refundsOn: boolean; exchangesOn: boolean }): { refunds: boolean; exchanges: boolean } {
  return { refunds: s.refundsOn && !s.exchangesOn, exchanges: s.exchangesOn && !s.refundsOn }
}
