package com.traceability.analytics;

/**
 * Analytics slice 3 — the shared SQL definitions for Bosta money, used by both the refresh job
 * and the money endpoints so they can never disagree. All take a shipments alias.
 */
final class SettlementSql {

    private SettlementSql() {}

    // Every fragment is padded with spaces: callers splice them after text blocks, whose
    // trailing spaces Java strips ("SELECT """ + x would otherwise glue to "SELECTx").

    /** A leg Bosta has finished with — the only legs that carry fees / settlement. */
    static final String TERMINAL_STATES = " ('delivered', 'returned', 'lost', 'terminated') ";

    /** When the leg finished: delivered / returned stamps, else its last status change, else creation. */
    static String terminalAt(String s) {
        return " COALESCE(" + s + ".delivered_at, " + s + ".returned_at, "
            + "(SELECT MAX(h.occurred_at) FROM shipment_status_history h WHERE h.shipment_id = " + s + ".id), "
            + s + ".last_synced_at, " + s + ".created_at) ";
    }

    /**
     * The leg's money category:
     *   exchange — a type 30 leg;
     *   return   — a type 25 leg (customer return pickup) or any return leg;
     *   failed   — a forward leg that turned Return to Origin (type 20) or went returning / returned;
     *   shipping — every other forward leg.
     */
    static String legKind(String s) {
        return " (CASE WHEN " + s + ".type_code = '30' THEN 'exchange' "
            + "WHEN " + s + ".type_code = '25' OR " + s + ".shipment_leg = 'return' THEN 'return' "
            + "WHEN " + s + ".type_code = '20' OR " + s + ".internal_state IN ('returning', 'returned') THEN 'failed' "
            + "ELSE 'shipping' END) ";
    }

    /**
     * Exchange trips (2026-11-12) — THE rule for the customer order a Bosta exchange trip (type 30)
     * belongs to. Every exchange trip sits on its internal {@code internal:exchange:<AWB>} order
     * (number EXC-<AWB>), which is never a sale; its money belongs to the order the customer is
     * exchanging from: the exchanges row's matched_order_id, else the order of the return request
     * that booked it (by its tracking number, or by the exchanges row's return_request_id). Only a
     * real merchant order counts (never an internal:* order, never a portal pre-connect row) and
     * never the leg's own order. NULL = not an exchange trip, or no original found ("unmatched" —
     * it stays on its EXC order). Since 2026-11-28 also a leg on a Shopify-native exchange's shadow order
     * ({@link #shadowOriginal}). Callers never re-derive this.
     */
    static String exchangeOriginal(String s) {
        String match = "xe.tenant_id = " + s + ".tenant_id AND xe.tracking_number = " + s + ".tracking_number";
        return " COALESCE((CASE WHEN " + s + ".type_code = '30' THEN (SELECT xo.id FROM merchant_orders xo WHERE xo.id = COALESCE("
            + "(SELECT xe.matched_order_id FROM exchanges xe WHERE " + match + "), "
            + "(SELECT xr.order_id FROM return_requests xr WHERE xr.tenant_id = " + s + ".tenant_id "
            + "    AND xr.bosta_tracking_number = " + s + ".tracking_number), "
            + "(SELECT xr.order_id FROM exchanges xe JOIN return_requests xr ON xr.id = xe.return_request_id "
            + "    WHERE " + match + ")) "
            + " AND xo.external_id NOT LIKE 'internal:%' AND xo.id <> " + s + ".order_id) END), "
            + shadowOriginal(s) + ") ";
    }

    /**
     * 2026-11-28 (#16, approved): a Bosta leg on a Shopify-native exchange's shadow order
     * ({@code internal:shopify-exchange:}, S3d links its Send / exchange trip there) belongs to the shadow's ORIGINAL
     * order (shopify_exchange_shadows.original_order_id) — a real merchant order only. NULL for any other leg.
     */
    static String shadowOriginal(String s) {
        return " (SELECT so.id FROM shopify_exchange_shadows sh JOIN merchant_orders so ON so.id = sh.original_order_id "
            + " WHERE sh.tenant_id = " + s + ".tenant_id AND sh.order_id = " + s + ".order_id "
            + "   AND so.external_id NOT LIKE 'internal:%') ";
    }

    /** The order a leg's money is shown on: its exchange original ({@link #exchangeOriginal}), else its own order. */
    static String moneyOrder(String s) {
        return " COALESCE(" + exchangeOriginal(s) + ", " + s + ".order_id) ";
    }

    /**
     * A CTE body: the tenant's exchange trips that belong to an original order ({@link #exchangeOriginal}
     * not NULL) — columns shipment_id, original_id. Order-level money adds these to the original and
     * leaves them off the leg's own (EXC) order. One parameter: tenant id.
     */
    static final String EXCHANGE_TRIPS =
        " AS MATERIALIZED (SELECT t.shipment_id, t.original_id FROM ("
        + " SELECT s.id AS shipment_id, " + exchangeOriginal("s") + " AS original_id "
        + " FROM shipments s WHERE s.tenant_id = ? AND s.provider = 'bosta' AND (s.type_code = '30' "
        + "   OR EXISTS (SELECT 1 FROM shopify_exchange_shadows sx WHERE sx.tenant_id = s.tenant_id AND sx.order_id = s.order_id))) t "
        + " WHERE t.original_id IS NOT NULL) ";

    /** Bosta charges for the leg (slice 7's rule): settled, or not cancelled / terminated before pickup. */
    static String charged(String s) {
        return " (" + settled(s) + " OR NOT (" + s + ".internal_state = 'cancelled' "
            + " OR (" + s + ".internal_state = 'terminated' AND " + s + ".collected_from_business_at IS NULL))) ";
    }

    /** The leg settled — Bosta's own figures exist. */
    static String settled(String s) {
        return " (" + s + ".settlement_status IN ('deposited', 'paid') AND " + s + ".bosta_fees IS NOT NULL) ";
    }

    /**
     * The leg's fee incl. VAT: Bosta's settled bosta_fees, else the quoted shipmentFees × 1.14
     * (Egyptian VAT on the quote — the settled bosta_fees = shipmentFees + vat on every settled
     * prod row). NULL when neither is known.
     */
    static String fee(String s) {
        return " (CASE WHEN " + settled(s) + " THEN " + s + ".bosta_fees "
            + "ELSE ROUND(" + s + ".shipment_fees_quoted * 1.14, 2) END) ";
    }

    /** The order's COD: the column, else the Bosta payload's cod. */
    static String cod(String s) {
        return " COALESCE(" + s + ".cod_amount, " + s + ".raw_cod, 0) ";       // raw_cod: V149 generated column
    }

    /**
     * Joins the leg's order and store with the analytics floor (stores.orders_ingest_from, else
     * the analytics.floor-overrides day). Two parameters: override shop domains, override days
     * (text[] each). Use with {@link #POST_FLOOR}.
     */
    static String floorJoin(String s) {
        return " JOIN merchant_orders fo ON fo.id = " + s + ".order_id " + FLOOR_STORE_JOIN;
    }

    /**
     * {@link #floorJoin} for the Money pages (2026-11-28, #16): over {@code warehouse_orders} — every order but the
     * returns-portal pre-connect rows — so a Bosta leg on a Shopify-native exchange's shadow order is not dropped (its
     * money is shown on the original, {@link #shadowOriginal}). Portal pre-connect rows stay out. SettlementRefreshJob
     * keeps {@link #floorJoin}.
     */
    static String moneyFloorJoin(String s) {
        return " JOIN warehouse_orders fo ON fo.id = " + s + ".order_id " + FLOOR_STORE_JOIN;
    }

    private static final String FLOOR_STORE_JOIN = ""
            + " JOIN stores fst ON fst.id = fo.store_id "
            + " LEFT JOIN unnest(?::text[], ?::text[]) AS fov(shop_domain, floor_day) "
            + "        ON fov.shop_domain = lower(fst.shop_domain) ";

    static final String POST_FLOOR =
        " (COALESCE(fst.orders_ingest_from, (fov.floor_day::date::timestamp AT TIME ZONE 'Africa/Cairo')) IS NULL "
        + " OR fo.placed_at >= COALESCE(fst.orders_ingest_from, (fov.floor_day::date::timestamp AT TIME ZONE 'Africa/Cairo'))) ";

    /**
     * A ZERO cash cycle (B1, 2026-10-08): Bosta settled the leg for exactly 0 — e.g. a fee-free
     * Return to Origin, or a COD that equalled the fees — and no cashout names it. Nothing is owed,
     * and Bosta never sends a cashout for it (prod 2026-10-08: 9 of 10 zero cycles had none, while
     * every negative deposit got one, netted in a batch). Such a leg is never 'unresolved', never
     * delivered-not-paid, never awaiting payout, and the refresh job stops re-reading it.
     */
    static String zeroCycle(String s) {
        return " (" + s + ".cash_cycle_id IS NOT NULL AND " + s + ".deposited_amt = 0 AND "
            + s + ".cashout_txn_id IS NULL) ";
    }

    /**
     * Delivered, not paid (slice 3 — the ONE rule, used by /money/stuck and the order finance list):
     * the leg was deposited, its settlement was refreshed within 24 hours (so "no payout" is current
     * news, not a stale read), and two of the tenant's payout days have passed since the deposit — a
     * payout day is any of the tenant's payout weekdays ({@link #PAYOUT_WEEKDAYS}; 2026-11-27: a tenant
     * Bosta pays on several weekdays counts each of them) — 14 days when no weekday is known.
     * {@code now} is a timestamptz SQL expression, {@code weekdays} an int[] SQL expression (NULL or
     * empty = unknown), usually "?::timestamptz" / "?::int[]"; they are spliced in this order: now,
     * weekdays, now, now, weekdays.
     */
    static String deliveredNotPaid(String s, String now, String weekdays) {
        return " (" + s + ".settlement_status = 'deposited' AND " + s + ".deposited_at IS NOT NULL AND NOT " + zeroCycle(s)
            + " AND " + s + ".settlement_refreshed_at > " + now + " - interval '24 hours' "
            + " AND CASE WHEN COALESCE(cardinality(" + weekdays + "), 0) = 0 THEN " + s + ".deposited_at < " + now + " - interval '14 days' "
            + "          ELSE (SELECT COUNT(*) FROM generate_series((" + s + ".deposited_at AT TIME ZONE 'Africa/Cairo')::date + 1, "
            + "                                                    (" + now + " AT TIME ZONE 'Africa/Cairo')::date, "
            + "                                                    interval '1 day') g(d) "
            + "                WHERE EXTRACT(ISODOW FROM g.d)::int = ANY(" + weekdays + ")) >= 2 END) ";
    }

    /** Stuck with Bosta (slice 3): picked up, still moving, no status change for 7 days. */
    static String stuckWithBosta(String s, String lastChange, String now) {
        return " (" + s + ".internal_state IN ('with_courier', 'returning', 'exception') "
            + " AND " + lastChange + " < " + now + " - interval '7 days') ";
    }

    /**
     * Booked, never picked up (slice 3): a forward leg still 'created' 7 days after it was booked. 2026-11-28 (#19,
     * approved): never a leg Bosta no longer has — confirmed deleted (provider_deleted_at) or suspected
     * (provider_not_found_at); such a leg leaves this list only (one that is with the courier stays in transit).
     */
    static String neverPickedUp(String s, String now) {
        return " (" + s + ".shipment_leg = 'forward' AND " + s + ".internal_state = 'created' "
            + " AND " + s + ".provider_not_found_at IS NULL AND " + s + ".provider_deleted_at IS NULL "
            + " AND " + s + ".created_at < " + now + " - interval '7 days') ";
    }

    /** The leg's last status change: its newest history row, else its creation. */
    static String lastChange(String s) {
        return " COALESCE((SELECT MAX(h.occurred_at) FROM shipment_status_history h WHERE h.shipment_id = "
            + s + ".id), " + s + ".created_at) ";
    }

    /**
     * Payout lag (B1, 2026-10-08 — ONE definition, /money/fees and the cash forecast): the MEDIAN of
     * payout day − Cairo delivery day over paid forward legs that were delivered and paid on or
     * after the delivery day. Each caller adds its own window on the payout day. Use with
     * {@link #floorJoin} / {@link #POST_FLOOR}.
     */
    static String medianPayoutLag(String s) {
        return " percentile_cont(0.5) WITHIN GROUP (ORDER BY " + s + ".cashout_date - ("
            + s + ".delivered_at AT TIME ZONE 'Africa/Cairo')::date) ";
    }

    static String payoutLagLeg(String s) {
        return " (" + s + ".shipment_leg = 'forward' AND " + s + ".settlement_status = 'paid' "
            + " AND " + s + ".cashout_date IS NOT NULL AND " + s + ".delivered_at IS NOT NULL "
            + " AND " + s + ".cashout_date >= (" + s + ".delivered_at AT TIME ZONE 'Africa/Cairo')::date) ";
    }

    /**
     * The tenant's payout weekdays (ISO, 1 = Monday; 2026-11-27 — replaces the single PAYOUT_WEEKDAY):
     * every weekday on which at least two distinct cashout dates fell in the 90 days before now, most
     * frequent first (ties: Monday first). Empty when no weekday has two — fewer than two payouts
     * known, or no weekday repeated — and every caller then keeps its "unknown cadence" behaviour.
     * Parameters: tenant id, now (the caller's Clock — never the database clock, so tests can fix time).
     */
    static final String PAYOUT_WEEKDAYS = """
        SELECT d FROM (
            SELECT EXTRACT(ISODOW FROM cashout_date)::int AS d, COUNT(DISTINCT cashout_date) AS n
            FROM shipments
            WHERE tenant_id = ? AND cashout_date IS NOT NULL
              AND cashout_date > (?::timestamptz AT TIME ZONE 'Africa/Cairo')::date - 90
            GROUP BY 1
        ) w
        WHERE n >= 2
        ORDER BY n DESC, d
        """;

    /** {@link #PAYOUT_WEEKDAYS} for a tenant, as a list (empty = unknown). Runs on the caller's connection / transaction. */
    static java.util.List<Integer> payoutWeekdays(org.springframework.jdbc.core.JdbcTemplate jdbc, java.util.UUID tenantId,
                                                  java.time.Instant now) {
        return jdbc.queryForList(PAYOUT_WEEKDAYS, Integer.class, tenantId, java.sql.Timestamp.from(now));
    }

    /** Binds a weekday list as an int[] parameter; an empty list binds NULL ("unknown"). */
    static void bindWeekdays(java.sql.PreparedStatement ps, int index, java.util.List<Integer> weekdays)
            throws java.sql.SQLException {
        if (weekdays == null || weekdays.isEmpty()) ps.setNull(index, java.sql.Types.ARRAY);
        else ps.setArray(index, ps.getConnection().createArrayOf("integer", weekdays.toArray()));
    }

    /** The first of the given ISO weekdays on or after {@code from}; null when none is known. */
    static java.time.LocalDate nextPayoutDay(java.time.LocalDate from, java.util.List<Integer> weekdays) {
        if (weekdays == null || weekdays.isEmpty()) return null;
        java.time.LocalDate best = null;
        for (int w : weekdays) {
            java.time.LocalDate d = from.with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.of(w)));
            if (best == null || d.isBefore(best)) best = d;
        }
        return best;
    }
}
