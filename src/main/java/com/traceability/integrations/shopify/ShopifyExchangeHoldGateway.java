package com.traceability.integrations.shopify;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Returns → Shopify R4 (approved 2026-12-08) — the ONLY Shopify surface for a Traced exchange line: create the return
 * WITH the exchange line, process that line, move its fulfillment order to the Traced Main location, hold / release it,
 * fulfil it at dispatch, undo it (refundCreate restockType CANCEL). Called only by portal.ShopifyReturnSyncService
 * (the create) and portal.ShopifyExchangeHoldService (the rest). Every write is ONE attempt
 * ({@link ShopifyGateway#executeReturnsWriteOnce}); reads use the normal transport.
 *
 * <p>Never sent (ShopifyExchangeHoldGuardTest): a fee (restockingFee / returnShippingFee), a refund transaction or
 * refund method, a RESTOCKED / RETURN restock type (only CANCEL), notifyCustomer / notify true, orderMarkAsPaid, a hold
 * with any handle but {@code traced-exchange}, a move to any location but the one the caller passes (the Traced Main
 * location — checked by the caller). Queries validated against Admin GraphQL 2026-04 on the dev store (2026-12-08).
 */
public interface ShopifyExchangeHoldGateway {

    /** The handle of every hold Traced places — and the only Traced hold it ever releases. */
    String HOLD_HANDLE = "traced-exchange";

    /** One exchange line to create: the replacement variant and Traced's discount on it (null = none). */
    record ExchangeLineIn(String variantGid, int quantity, BigDecimal discount, String discountNote, String currencyCode) {}

    /** returnCreate WITH exchange lines (+ the returned lines, as S5b) — no fee, no notification. */
    ReturnsWriteResponse returnCreateWithExchange(String shopDomain, String token, String orderGid, Instant requestedAt,
                                                  List<ShopifyReturnsWriteGateway.CreateLine> returnLines,
                                                  List<ExchangeLineIn> exchangeLines);

    /** returnProcess of the return's EXCHANGE lines only (id → quantity), notifyCustomer false. */
    ReturnsWriteResponse returnProcessExchange(String shopDomain, String token, String returnGid,
                                               Map<String, Integer> exchangeLines);

    /**
     * READ — the return's exchange lines (id, quantity, processedQuantity, variant, the order LineItems they became with
     * their unit price after discounts) and the order's fulfillment orders (id, status, location, holds, lines).
     */
    JsonNode exchangeState(String shopDomain, String token, String returnGid);

    /** READ — unit prices by id: a LineItem → its discounted unit price; a ProductVariant → its current price. */
    Map<String, BigDecimal> prices(String shopDomain, String token, List<String> ids);

    /** fulfillmentOrderMove of the whole FO to {@code locationGid} (the Traced Main location). */
    ReturnsWriteResponse fulfillmentOrderMove(String shopDomain, String token, String foGid, String locationGid);

    /** fulfillmentOrderHold: reason OTHER, handle {@link #HOLD_HANDLE}, notifyMerchant false. */
    ReturnsWriteResponse fulfillmentOrderHold(String shopDomain, String token, String foGid, String reasonNotes);

    /** fulfillmentOrderReleaseHold of exactly these holds (Traced's own + AWAITING_PAYMENT — chosen by the caller). */
    ReturnsWriteResponse fulfillmentOrderReleaseHold(String shopDomain, String token, String foGid, List<String> holdIds);

    /** fulfillmentCreate of the whole FO with the tracking number, notifyCustomer false. */
    ReturnsWriteResponse fulfillmentCreate(String shopDomain, String token, String foGid, String company, String number);

    /**
     * refundCreate @idempotent: the exchange line's units CANCELLED (restockType CANCEL at {@code locationGid}, the FO's
     * current location) — no transaction, no refund method, notify false.
     */
    ReturnsWriteResponse exchangeLineCancel(String shopDomain, String token, String orderGid, String lineItemGid,
                                            int quantity, String locationGid, String note, String idempotencyKey);
}
