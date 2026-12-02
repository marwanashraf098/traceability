package com.traceability.integrations.bosta;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * THE rule for "a Bosta exchange (type 30) forward leg is delivered for good" (2026-12-02, exchange 41 ticket, D3).
 *
 * <p>Once a type-30 forward leg's {@code internal_state} is {@code 'delivered'}, nothing changes it again: Bosta keeps
 * moving the same delivery after the doorstep swap (the old item travels back to the merchant — in transit, a refusal,
 * on hold, route assigned 20), and its timeline can even lose the date of {@code out_for_return}, so the live reading
 * steps "back" to in_transit / with_courier. Prod: 1105682874 (Nuvira, 25 Oct) and 7691061285 (Dolt.eg, 11 Nov) went
 * delivered → with_courier that way while their pieces stayed delivered.
 *
 * <p>Every writer of a Bosta leg's state goes through {@code BostaWebhookJob.applyMappedState} (the live webhook / poll /
 * settlement-refresh pipeline, advance-at-commit, the leg repair, the admin re-interpret), which asks this rule twice:
 * {@link #isFrozen} under the row lock to skip piece moves, and {@link #FROZEN_CASE_SQL} as the first branch of the
 * {@code internal_state} CASE so the column itself can never be overwritten. Later events still refresh raw /
 * provider_state / last_synced_at and write a history row (what Bosta reported). Every other type, and the
 * 'created' monotonic guard, are untouched.
 *
 * <p>{@link #regressedSql} names the legs this rule came too late for (delivered in history, not delivered now) — only
 * {@code BostaWebhookJob.repairExchangeLeg} restores them, through the same writer.
 */
public final class ExchangeDeliveredLeg {

    private ExchangeDeliveredLeg() {}

    /** Bosta's exchange delivery type code. */
    public static final int EXCHANGE_TYPE_CODE = 30;

    /**
     * The CASE condition on the {@code shipments} row being updated (unqualified columns); one parameter: the type code
     * of the delivery being applied.
     */
    public static final String FROZEN_CASE_SQL =
        "? = " + EXCHANGE_TYPE_CODE + " AND shipment_leg = 'forward' AND internal_state = 'delivered'";

    /** True when the leg is frozen: call inside the applying transaction (it takes the row lock). */
    public static boolean isFrozen(JdbcTemplate jdbc, UUID shipmentId, int deliveryTypeCode) {
        if (deliveryTypeCode != EXCHANGE_TYPE_CODE) return false;
        return Boolean.TRUE.equals(jdbc.query(
            "SELECT (shipment_leg = 'forward' AND internal_state = 'delivered') AS frozen FROM shipments WHERE id = ? FOR UPDATE",
            rs -> rs.next() && rs.getBoolean(1), shipmentId));
    }

    /**
     * A type-30 forward leg that WAS delivered (a 'delivered' history row) but isn't now — went back before this rule
     * existed. {@code alias} = the shipments alias; {@code typeCode} = SQL for the leg's Bosta type code.
     */
    public static String regressedSql(String alias) {
        return alias + ".shipment_leg = 'forward' AND " + alias + ".provider = 'bosta' " +
            "AND " + alias + ".raw #>> '{type,code}' = '" + EXCHANGE_TYPE_CODE + "' " +
            "AND " + alias + ".internal_state <> 'delivered' " +
            "AND EXISTS (SELECT 1 FROM shipment_status_history h WHERE h.shipment_id = " + alias + ".id " +
            "            AND h.internal_state = 'delivered')";
    }
}
