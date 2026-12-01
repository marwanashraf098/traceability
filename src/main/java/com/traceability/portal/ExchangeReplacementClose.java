package com.traceability.portal;

import com.traceability.inventory.IllegalTransitionException;
import com.traceability.inventory.InventoryLedger;
import com.traceability.inventory.PieceStatus;
import com.traceability.inventory.StateConflictException;
import com.traceability.inventory.TransitionContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Closing a booked exchange cancels its replacement order (Marawan 2026-12-01, prod RR-3QN9QW: closed 'exchange_failed'
 * while EXC-1105682874 stayed in Pick &amp; Pack). THE one step every path that ends an exchange request runs —
 * {@link ReturnRequestLifecycle}'s close (every close_reason, rest-not-coming included), reject, and the merge close —
 * plus the drawer's "Cancel replacement order" once a packed replacement was unpacked.
 *
 * <p>For each replacement order of the request (the Bosta exchanges row's {@code outbound_order_id}, or the generic /
 * Lookup {@code replacement_order_id}; {@code internal:exchange:} orders only — never a Shopify-exchange shadow) that is
 * not cancelled / delivered / returned:
 * <ul>
 *   <li><b>Nothing has left</b> (no forward history past 'created', no piece past reserved —
 *       {@link LookupExchangeService#replacementLeft}, the same rule as Lookup's cancel-exchange): every reserved piece
 *       goes back to available through the ledger (reserved → available, event {@code unreserved}; allocation
 *       released), a generic 'created' replacement leg is cancelled, the order is cancelled (out of Pick &amp; Pack — the
 *       queue filter itself is untouched: a cancelled order isn't in its statuses). No Shopify write: nothing was ever
 *       decremented (the Step-5a −1 runs only when a piece leaves custody).</li>
 *   <li><b>Packed, still in the warehouse</b> (a piece packed / awaiting pickup, the leg never moved): nothing is
 *       cancelled and nothing moves — the merchant is told by the condition-only {@code closed_exchange_replacement_live}
 *       alert (ExceptionService; never a silent skip) and the drawer's "Cancel replacement order" once unpacked.</li>
 *   <li><b>Already left with the courier</b> (forward history past 'created', or a piece past awaiting pickup): nothing in
 *       Traced can stop it — not cancelled, a {@code replacement_not_cancelled} event, and the drawer's "cancel the
 *       waybill in Bosta" notice.</li>
 * </ul>
 * A Bosta waybill is NEVER cancelled or edited (no Bosta write): the drawer tells the merchant to cancel it in Bosta.
 * Not a bean: built on the caller's JdbcTemplate (its transaction, its tenant context).
 */
public final class ExchangeReplacementClose {

    private ExchangeReplacementClose() {}

    /** The replacement orders of request {@code rr} still live (alias rr = return_requests). */
    static final String LIVE_REPLACEMENT_ORDERS_SQL =
        "SELECT o.id FROM merchant_orders o " +
        "WHERE o.tenant_id = ? AND o.external_id LIKE 'internal:exchange:%' " +
        "  AND o.status::text NOT IN ('cancelled', 'delivered', 'returned') " +
        "  AND (o.id IN (SELECT e.outbound_order_id FROM exchanges e WHERE e.tenant_id = ? AND e.return_request_id = ?) " +
        "       OR o.id = (SELECT rr.replacement_order_id FROM return_requests rr WHERE rr.tenant_id = ? AND rr.id = ?)) " +
        "ORDER BY o.created_at, o.id";

    public record Result(int cancelled, int left, int piecesReleased) {}

    /** Runs the step for {@code requestId}; returns what it did (nothing for a request without a replacement order). */
    public static Result onRequestEnded(JdbcTemplate jdbc, UUID tenantId, UUID requestId, UUID actor) {
        List<UUID> orders = jdbc.queryForList(LIVE_REPLACEMENT_ORDERS_SQL, UUID.class,
            tenantId, tenantId, requestId, tenantId, requestId);
        int cancelled = 0, left = 0, released = 0;
        InventoryLedger ledger = new InventoryLedger(jdbc);
        ReturnRequestLifecycle lifecycle = new ReturnRequestLifecycle(jdbc);
        for (UUID order : orders) {
            if (LookupExchangeService.replacementLeft(jdbc, tenantId, order)) {
                left++;
                boolean shipped = Boolean.TRUE.equals(jdbc.queryForObject("SELECT " + leftWarehouseSql("?"), Boolean.class, order, order));
                lifecycle.event(tenantId, requestId, "replacement_not_cancelled", actor,
                    ReturnRequestLifecycle.meta("order_id", order.toString(), "reason", shipped ? "already_shipped" : "already_packed"));
                continue;
            }
            int n = 0;
            for (Map<String, Object> a : jdbc.queryForList(
                    "SELECT a.id, a.piece_id FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id " +
                    "WHERE oi.order_id = ? AND a.tenant_id = ? AND a.status = 'active' FOR UPDATE OF a", order, tenantId)) {
                try {
                    ledger.transition((String) a.get("piece_id"), PieceStatus.RESERVED, PieceStatus.AVAILABLE, "unreserved",
                        actor, new TransitionContext(order, null, null, null, null));
                } catch (StateConflictException | IllegalTransitionException e) {
                    // Raced past reserved since replacementLeft — leave it for the alert, cancel nothing.
                    throw new IllegalStateException("replacement piece moved while its request was closing", e);
                }
                jdbc.update("UPDATE allocations SET status = 'released' WHERE id = ?", a.get("id"));
                n++;
            }
            jdbc.update(
                "UPDATE shipments SET internal_state = 'cancelled', last_synced_at = now() WHERE order_id = ? AND tenant_id = ? " +
                "  AND provider = 'generic' AND shipment_leg = 'forward' AND internal_state = 'created'", order, tenantId);
            jdbc.update("UPDATE merchant_orders SET status = 'cancelled'::order_status WHERE id = ? AND tenant_id = ? " +
                "AND status::text <> 'cancelled'", order, tenantId);
            lifecycle.event(tenantId, requestId, "replacement_cancelled", actor,
                ReturnRequestLifecycle.meta("order_id", order.toString(), "pieces_released", n));
            cancelled++;
            released += n;
        }
        return new Result(cancelled, left, released);
    }

    /**
     * The replacement order {@code orderExpr} has LEFT the warehouse: its forward leg moved past 'created', or one of its
     * allocated pieces is past awaiting pickup. (Unqualified table refs; RLS / the caller scope the tenant.)
     */
    public static String leftWarehouseSql(String orderExpr) {
        return "(EXISTS (SELECT 1 FROM shipment_status_history h_lw JOIN shipments s_lw ON s_lw.id = h_lw.shipment_id " +
               "         WHERE s_lw.order_id = " + orderExpr + " AND s_lw.shipment_leg = 'forward' AND h_lw.internal_state <> 'created') " +
               " OR EXISTS (SELECT 1 FROM allocations a_lw JOIN order_items oi_lw ON oi_lw.id = a_lw.order_item_id " +
               "         JOIN pieces p_lw ON p_lw.id = a_lw.piece_id WHERE oi_lw.order_id = " + orderExpr +
               "           AND a_lw.status IN ('active', 'packed') " +
               "           AND p_lw.status::text NOT IN ('reserved', 'packed', 'awaiting_pickup')))";
    }

    /**
     * THE condition of the {@code closed_exchange_replacement_live} alert (alias rr = return_requests): an exchange
     * request that ended (closed / rejected / cancelled) whose replacement order is still live AND still in the
     * warehouse (not yet left — {@link #leftWarehouseSql}): packed and waiting, or never cancelled.
     */
    public static final String ENDED_WITH_LIVE_REPLACEMENT_SQL =
        "rr.type = 'exchange' AND rr.status::text IN ('closed', 'rejected', 'cancelled') " +
        "AND EXISTS (SELECT 1 FROM merchant_orders o WHERE o.tenant_id = rr.tenant_id " +
        "            AND o.external_id LIKE 'internal:exchange:%' " +
        "            AND o.status::text NOT IN ('cancelled', 'delivered', 'returned') " +
        "            AND (o.id IN (SELECT e.outbound_order_id FROM exchanges e WHERE e.tenant_id = rr.tenant_id " +
        "                          AND e.return_request_id = rr.id) OR o.id = rr.replacement_order_id) " +
        "            AND NOT " + leftWarehouseSql("o.id") + ") ";
}
