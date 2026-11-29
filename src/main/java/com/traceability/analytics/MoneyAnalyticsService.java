package com.traceability.analytics;

import com.traceability.tenancy.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Analytics slice 3 — Bosta money: the cash pipeline, fees, the failed / exchange / return shipping
 * drill-down, stuck shipments and payouts. Bosta legs only — orders shipped with another carrier
 * (Wijha) or not shipped never appear in money. Live aggregation as app_user under RLS, every
 * statement also tenant-bound.
 *
 * Money is counted by money dates: fees by the leg's terminal date ({@link SettlementSql#terminalAt}),
 * payouts by cashout_date, money in the bank by cashout_date. The pipeline's first three stages are
 * point-in-time (now). Fees are Bosta's settled bosta_fees where the leg settled, else the quoted
 * shipmentFees × 1.14; every fee figure says how many legs were estimated.
 *
 * Never a batch "shortfall": Bosta's payout batch total covers every delivery of the business, tracked
 * by Traced or not, so /payouts shows only Traced's part (net + its breakdown, never the batch), and "delivered,
 * not paid" is judged per shipment (two payout days after the deposit, refreshed within 24 h,
 * still no payout id).
 */
@Service
public class MoneyAnalyticsService {

    /**
     * Shopify Egypt province codes → Bosta city names, for orders not booked with Bosta yet.
     * The one definition lives in {@link com.traceability.geo.EgyptProvinces#TO_BOSTA_CITY}.
     */
    static final Map<String, String> PROVINCE_TO_BOSTA_CITY = com.traceability.geo.EgyptProvinces.TO_BOSTA_CITY;

    // ── Response records ────────────────────────────────────────────────────

    /**
     * A pipeline stage. value: face value (order value / COD). expected: what should reach the bank —
     * 2026-11-27: net of Bosta's fees (fees, the fees deducted; feesEstimated, how many of them are a quote
     * or the tenant's typical fee rather than Bosta's settled figure — the UI marks the total "estimated"
     * when it is > 0). prepaid: orders / legs paid before shipping, which bring only a fee (cod 0).
     */
    public record Stage(long count, BigDecimal value, BigDecimal expected, BigDecimal fees, long feesEstimated,
                        long prepaid) {}

    /** A count and an amount. */
    public record FeePart(long count, BigDecimal amount) {}

    /**
     * Bosta fees still to be deducted from future payouts (2026-11-27) — fees of legs no other stage
     * already nets: in-flight legs bringing no COD (returning / Return to Origin, and forward legs on a
     * cancelled order), in-flight customer return pickups (type 25 / return legs), and finished legs Bosta
     * hasn't settled that aren't "delivered, awaiting payout". Always estimates (unsettled: quote × 1.14).
     * Exchange trips (type 30) in flight are In transit and already net their fee there.
     */
    public record FeesToDeduct(long count, BigDecimal amount, FeePart returning, FeePart customerReturns,
                               FeePart finishedUnsettled) {}

    public record AwaitingPayout(long count, BigDecimal deposited, LocalDate nextCashoutDate,
                                 long deliveredNotYetSettled, BigDecimal deliveredNotYetSettledEstimate) {}

    public record InBank(long shipments, BigDecimal deposited, long payouts, LocalDate lastTransferDate) {}

    public record Pipeline(AnalyticsPeriod.Range range, Instant asOf, Stage notFulfilled, Stage inTransit,
                           AwaitingPayout awaitingPayout, FeesToDeduct feesToDeduct, InBank inYourBank,
                           int openOrderDays) {}

    public record FeeFigure(long legs, BigDecimal amount, long estimatedCount) {}

    public record FeeComponents(long settledLegs, BigDecimal shippingFees, BigDecimal openingPackageFees,
                                BigDecimal collectionFees, BigDecimal insuranceFees, BigDecimal flexShipFees,
                                BigDecimal promotionDiscount, BigDecimal vat) {}

    public record Fees(AnalyticsPeriod.Range range, FeeFigure shipping, FeeFigure failed, FeeFigure exchange,
                       FeeFigure returned, FeeFigure total, FeeComponents settledComponents,
                       BigDecimal costPerSuccessfulDelivery, long deliveredCount,
                       BigDecimal costPerUnsuccessfulDelivery, long refusedCount,
                       BigDecimal payoutLagDays, long payoutLagShipments) {}

    public record ExtraByAwb(String trackingNumber, String orderNumber, String type, BigDecimal fee,
                             boolean estimated, String reason, LocalDate date, String city, List<String> skus) {}

    public record ExtraBySku(UUID variantId, String sku, String productTitle, String variantTitle,
                             long failed, long exchanges, long returns, BigDecimal extraFees) {}

    public record ExtraFees(AnalyticsPeriod.Range range, String groupBy, List<ExtraByAwb> shipments,
                            List<ExtraBySku> skus, BigDecimal total, long estimatedCount) {}

    /** {@code exchange}: TRUE for an exchange trip (orderNumber is then its original order's, else its EXC- order's); absent otherwise. */
    public record StuckShipment(String trackingNumber, String orderNumber, String lastStatus, long days,
                                BigDecimal cod,
                                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                Boolean exchange) {}

    public record NotPaidShipment(String trackingNumber, String orderNumber, LocalDate depositedOn,
                                  BigDecimal deposited, long days,
                                  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                  Boolean exchange) {}

    /** An exchange trip's order number on the money lists: its original's (SettlementSql.exchangeOriginal), else its own. */
    static final String LIST_ORDER_NUMBER =
        " COALESCE((SELECT xn.number FROM merchant_orders xn WHERE xn.id = " + SettlementSql.exchangeOriginal("s") + "), fo.number) ";

    private static Boolean exchangeFlag(java.sql.ResultSet rs) throws SQLException {
        return rs.getBoolean("is_exchange") ? Boolean.TRUE : null;
    }

    /** payoutWeekday: the most frequent of payoutWeekdays (SettlementSql.PAYOUT_WEEKDAYS), null when none is known. */
    public record Stuck(Instant asOf, List<StuckShipment> neverPickedUp, List<StuckShipment> stuckWithBosta,
                        List<NotPaidShipment> deliveredNotPaid, Integer payoutWeekday, List<Integer> payoutWeekdays,
                        long unresolved) {}

    /**
     * One Bosta payout as Traced sees it (2026-11-27): Traced's net for it — Σ deposited_amt of the
     * tenant's tracked shipments that the payout names — and how that net breaks down: the COD Bosta
     * collected (Σ cod_settled), Bosta's fees (Σ bosta_fees, VAT included) and the negative deposits
     * (legs that brought no COD and only cost a fee — prepaid deliveries, Return to Origin, return
     * pickups) by count and amount. Bosta's own batch total (cashout_amount) is no longer read: it
     * covers deliveries Traced doesn't track, so it is never compared to Traced's figure.
     */
    public record Payout(String transactionId, LocalDate date, long trackedShipments,
                         BigDecimal trackedDeposited, BigDecimal codCollected, BigDecimal bostaFees,
                         long negativeDeposits, BigDecimal negativeDepositsAmount) {}

    public record Payouts(AnalyticsPeriod.Range range, List<Payout> payouts) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final AnalyticsFloorOverrides overrides;
    private final int openOrderDays;

    public MoneyAnalyticsService(JdbcTemplate jdbc, Clock clock, AnalyticsFloorOverrides overrides,
                                 @Value("${analytics.money.open-order-days:60}") int openOrderDays) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.overrides = overrides;
        this.openOrderDays = openOrderDays;
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(AnalyticsPeriod.CAIRO));
    }

    // ── /pipeline ───────────────────────────────────────────────────────────

    /*
     * City success rates over the tenant's orders placed in the 90 days before now (the service Clock) that went out with
     * Bosta: each order's deciding forward leg (the s2 rule — SalesAnalyticsService.LEG_OUTCOME_WHENS,
     * Wijha-ended legs left out), rate = delivered ÷ (delivered + failed), failed = refused + other
     * terminal (the one success-rate definition, 2026-10-08). And the overall rate. Parameters:
     * tenant id, now.
     */
    static final String RATES = """
        rates AS (
            SELECT dl.city,
                   COUNT(*) FILTER (WHERE dl.outcome = 'delivered')                     AS delivered,
                   COUNT(*) FILTER (WHERE dl.outcome IN ('refused', 'other_terminal'))  AS failed
            FROM (
                SELECT leg.city,
                       CASE WHEN leg.internal_state IN ('terminated', 'cancelled')
                                 AND o.shipping_carrier_class = 'other_known' THEN 'wijha'
            """ + SalesAnalyticsService.LEG_OUTCOME_WHENS + """
                       END AS outcome
                FROM merchant_orders o
                CROSS JOIN LATERAL (
                    SELECT s.id AS shipment_id, s.internal_state, s.collected_from_business_at, s.type_code AS type_code,
                           s.city_name AS city
                    FROM shipments s
                    WHERE s.order_id = o.id AND s.tenant_id = o.tenant_id AND s.provider = 'bosta' AND s.shipment_leg = 'forward'
                      AND COALESCE(s.type_code, '10') NOT IN ('25', '30')
                    ORDER BY (s.internal_state IN ('terminated', 'cancelled')), s.created_at DESC, s.id DESC
                    LIMIT 1
                ) leg
                LEFT JOIN LATERAL (
                    SELECT MIN(hh.occurred_at) FILTER (WHERE hh.internal_state = 'delivered')                AS first_delivered,
                           MIN(hh.occurred_at) FILTER (WHERE hh.internal_state IN ('returning', 'returned')) AS first_return,
                           COALESCE(bool_or(hh.internal_state IN ('with_courier', 'returning', 'returned', 'delivered', 'lost')), false)
                                                                                                              AS picked_up
                    FROM shipment_status_history hh
                    WHERE hh.shipment_id = leg.shipment_id
                ) h ON true
                WHERE o.tenant_id = ? AND o.placed_at > ?::timestamptz - interval '90 days'
            ) dl
            GROUP BY dl.city
        ),
        overall AS (
            SELECT SUM(delivered)::numeric / NULLIF(SUM(delivered + failed), 0) AS rate FROM rates
        ),
        city_rate AS (
            SELECT city, delivered::numeric / NULLIF(delivered + failed, 0) AS rate FROM rates
        )
        """;

    /*
     * In transit with Bosta (the pipeline's stage, shared with the cash forecast): forward legs picked
     * up and still moving, not turned Return to Origin (20), not a customer return pickup (25),
     * post-floor, order counted (CancelledOrders — not cancelled before pickup). An exchange trip (30) counts (2026-11-12): it carries real COD
     * (price difference / fee), valued at its city's success rate like any delivery. Columns cod,
     * city. Parameters: override domains, override days, tenant id.
     */
    static final String IN_TRANSIT_LEGS = """
                SELECT """ + SettlementSql.cod("s") + """
                        AS cod, s.city_name AS city,
                       """ + SettlementSql.fee("s") + """
                        AS fee,
                       """ + SettlementSql.settled("s") + """
                        AS settled
                FROM shipments s""" + SettlementSql.moneyFloorJoin("s") + """
                WHERE s.tenant_id = ? AND s.provider = 'bosta' AND """ + inTransitLeg("s");

    /**
     * THE in-transit leg (the pipeline's stage, the cash forecast): see IN_TRANSIT_LEGS. Needs
     * {@link SettlementSql#floorJoin}'s fo alias.
     */
    static String inTransitLeg(String s) {
        return " (" + s + ".shipment_leg = 'forward' AND COALESCE(" + s + ".type_code, '10') NOT IN ('20', '25') "
            + " AND " + s + ".internal_state IN ('with_courier', 'exception') "
            + " AND " + CancelledOrders.countsSql("fo") + ") ";
    }

    /*
     * The tenant's typical Bosta fee (incl. VAT) — for a delivery not booked yet, or a leg Bosta gave no quote
     * for: the average fee of its
     * forward Send legs delivered in the 90 days before now (SettlementSql.fee — settled, else the quote).
     * Parameters: tenant id, now.
     */
    static final String TYPICAL_FEE = """
        typical_fee AS (
            SELECT AVG(""" + SettlementSql.fee("tf") + """
                   ) AS fee
            FROM shipments tf
            WHERE tf.tenant_id = ? AND tf.provider = 'bosta' AND tf.shipment_leg = 'forward'
              AND COALESCE(tf.type_code, '10') = '10' AND tf.internal_state = 'delivered'
              AND tf.delivered_at > ?::timestamptz - interval '90 days'
        )
        """;

    /*
     * Fees still to be deducted (FeesToDeduct): one row per category (and, for finished legs, per Cairo
     * finish day — the cash forecast places them like delivered, not-settled legs). Columns cat, day, n,
     * amount. A leg with neither a settled fee nor a quote counts the tenant's typical Send fee. Parameters:
     * tenant id, now (typical fee), override domains, override days, tenant id.
     */
    static final String FEES_TO_DEDUCT = "WITH " + TYPICAL_FEE + """
        SELECT x.cat, CASE WHEN x.cat = 'finished_unsettled' THEN (x.terminal_at AT TIME ZONE 'Africa/Cairo')::date END AS day,
               COUNT(*) AS n, COALESCE(SUM(COALESCE(x.fee, (SELECT fee FROM typical_fee))), 0) AS amount
        FROM (
            SELECT CASE WHEN s.internal_state IN """ + SettlementSql.TERMINAL_STATES + """
                             THEN 'finished_unsettled'
                        WHEN s.type_code = '25' OR s.shipment_leg = 'return' THEN 'customer_returns'
                        ELSE 'returning' END AS cat,
                   """ + SettlementSql.fee("s") + """
                    AS fee,
                   """ + SettlementSql.terminalAt("s") + """
                    AS terminal_at
            FROM shipments s""" + SettlementSql.moneyFloorJoin("s") + """
            WHERE s.tenant_id = ? AND s.provider = 'bosta' AND """ + SettlementSql.POST_FLOOR + """
              AND NOT """ + SettlementSql.settled("s") + """
              AND ( (s.internal_state IN ('with_courier', 'exception', 'returning') AND NOT """ + inTransitLeg("s") + """
                    )
                 OR (s.internal_state IN """ + SettlementSql.TERMINAL_STATES + """
                     AND s.settlement_status = 'none' AND """ + SettlementSql.charged("s") + """
                     AND NOT (s.internal_state = 'delivered' AND s.shipment_leg = 'forward')) )
        ) x
        GROUP BY 1, 2
        """;

    /** One FEES_TO_DEDUCT row. */
    record FeeRow(String category, LocalDate day, long count, BigDecimal amount) {}

    /** The tenant's fees still to be deducted, by category (and finish day) — shared with the cash forecast. */
    List<FeeRow> feesToDeductRows(UUID tid, Instant now) {
        return jdbc.query(FEES_TO_DEDUCT, ps -> {
            ps.setObject(1, tid);
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setArray(3, ps.getConnection().createArrayOf("text", overrides.shopDomains()));
            ps.setArray(4, ps.getConnection().createArrayOf("text", overrides.days()));
            ps.setObject(5, tid);
        }, (rs, n) -> {
            Date d = rs.getDate("day");
            return new FeeRow(rs.getString("cat"), d == null ? null : d.toLocalDate(), rs.getLong("n"),
                money(rs.getBigDecimal("amount")));
        });
    }

    static FeesToDeduct feesToDeduct(List<FeeRow> rows) {
        Map<String, long[]> n = new LinkedHashMap<>();
        Map<String, BigDecimal> a = new LinkedHashMap<>();
        for (String c : List.of("returning", "customer_returns", "finished_unsettled")) { n.put(c, new long[1]); a.put(c, BigDecimal.ZERO); }
        for (FeeRow r : rows) {
            n.get(r.category())[0] += r.count();
            a.merge(r.category(), r.amount(), BigDecimal::add);
        }
        FeePart ret = new FeePart(n.get("returning")[0], money(a.get("returning")));
        FeePart crp = new FeePart(n.get("customer_returns")[0], money(a.get("customer_returns")));
        FeePart fin = new FeePart(n.get("finished_unsettled")[0], money(a.get("finished_unsettled")));
        return new FeesToDeduct(ret.count() + crp.count() + fin.count(),
            money(ret.amount().add(crp.amount()).add(fin.amount())), ret, crp, fin);
    }


    /** Awaiting payout, deposited: Bosta settled the leg into the wallet, no payout yet. */
    static final String AWAITING_DEPOSITED = " (s.settlement_status = 'deposited' AND NOT " + SettlementSql.zeroCycle("s") + ") ";

    /** Awaiting payout, not settled yet: a delivered forward leg with no cash cycle. */
    static final String AWAITING_UNSETTLED =
        " (s.settlement_status = 'none' AND s.internal_state = 'delivered' AND s.shipment_leg = 'forward') ";

    @Transactional(readOnly = true)
    public Pipeline pipeline(AnalyticsPeriod period) {
        UUID tid = TenantContext.require();
        Instant now = clock.instant();
        LocalDate today = today();
        AnalyticsPeriod open = new AnalyticsPeriod(today.minusDays(openOrderDays - 1L), today);

        // Not fulfilled + in transit: order values (slice-1 sold lines over the open window), each
        // order's expected value at its city's success rate.
        String stagesSql = SalesAnalyticsService.soldLines(false) + ", " + RATES + ", " + TYPICAL_FEE + """
            , open_orders AS (
                SELECT l.order_id, SUM(l.revenue) AS value FROM lines l
                JOIN merchant_orders o ON o.id = l.order_id
                WHERE COALESCE(o.shipping_carrier_class, '') <> 'other_known'
                  AND NOT """ + SalesAnalyticsService.liveGenericLeg("l.order_id") + """
                  AND EXISTS (SELECT 1 FROM courier_accounts ca
                              WHERE ca.tenant_id = o.tenant_id AND ca.provider = 'bosta' AND ca.status = 'active')
                GROUP BY l.order_id
            ),
            leg AS (
                SELECT DISTINCT ON (s.order_id) s.order_id, s.internal_state,
                       s.type_code AS type_code,
                       s.city_name AS city,
                       COALESCE(s.cod_amount, s.raw_cod) AS leg_cod,
                       """ + SettlementSql.fee("s") + """
                        AS fee,
                       """ + SettlementSql.settled("s") + """
                        AS settled
                FROM shipments s
                JOIN open_orders oo ON oo.order_id = s.order_id
                WHERE s.tenant_id = ? AND s.provider = 'bosta' AND s.shipment_leg = 'forward'
                  AND COALESCE(s.type_code, '10') NOT IN ('25', '30')
                ORDER BY s.order_id, (s.internal_state IN ('terminated', 'cancelled')), s.created_at DESC, s.id DESC
            ),
            province AS (
                SELECT * FROM unnest(?::text[], ?::text[]) AS p(code, city)
            ),
            not_fulfilled AS (
                SELECT oo.order_id, oo.value,
                       COALESCE(cr.rate, (SELECT rate FROM overall)) AS rate,
                       leg.order_id IS NOT NULL AS has_leg, leg.leg_cod, o.payment_group,
                       leg.fee AS leg_fee, COALESCE(leg.settled, false) AS leg_settled
                FROM open_orders oo
                JOIN merchant_orders o ON o.id = oo.order_id
                LEFT JOIN leg ON leg.order_id = oo.order_id
                LEFT JOIN province pv ON pv.code = o.ship_province
                LEFT JOIN city_rate cr ON cr.city = COALESCE(leg.city, pv.city)
                WHERE leg.order_id IS NULL OR leg.internal_state IN ('created', 'terminated', 'cancelled')
            )
            SELECT nf.*, (SELECT fee FROM typical_fee) AS typical_fee
            FROM not_fulfilled nf
            """;
        Stage notFulfilled = jdbc.query(stagesSql, ps -> {
            int i = soldLineParams(ps, tid, open);
            ps.setObject(i++, tid);                       // rates
            ps.setTimestamp(i++, Timestamp.from(now));
            ps.setObject(i++, tid);                       // typical fee
            ps.setTimestamp(i++, Timestamp.from(now));
            ps.setObject(i++, tid);                       // leg
            ps.setArray(i++, ps.getConnection().createArrayOf("text", PROVINCE_TO_BOSTA_CITY.keySet().toArray(new String[0])));
            ps.setArray(i, ps.getConnection().createArrayOf("text", PROVINCE_TO_BOSTA_CITY.values().toArray(new String[0])));
        }, MoneyAnalyticsService::notFulfilledStage);

        // In transit with Bosta: forward legs picked up and still moving (not turned RTO).
        Stage inTransit = inTransit(tid, now);

        // Delivered, awaiting payout (deposited, no payout yet) + delivered legs Bosta hasn't settled.
        AwaitingPayout awaiting = jdbc.query(
            "SELECT COUNT(*) FILTER (WHERE " + AWAITING_DEPOSITED + ") AS n, " +
            "       COALESCE(SUM(s.deposited_amt) FILTER (WHERE " + AWAITING_DEPOSITED + "), 0) AS deposited, " +
            "       MIN(s.next_cashout_date) FILTER (WHERE " + AWAITING_DEPOSITED +
            "                                       AND s.next_cashout_date >= ?) AS next_cashout, " +
            "       COUNT(*) FILTER (WHERE " + AWAITING_UNSETTLED + ") AS unsettled, " +
            "       COALESCE(SUM(" + SettlementSql.cod("s") + " - COALESCE(" + SettlementSql.fee("s") + ", 0)) " +
            "                FILTER (WHERE " + AWAITING_UNSETTLED + "), 0) AS unsettled_estimate " +
            "FROM shipments s" + SettlementSql.moneyFloorJoin("s") +
            "WHERE s.tenant_id = ? AND s.provider = 'bosta' AND " + SettlementSql.POST_FLOOR,
            ps -> {
                ps.setDate(1, Date.valueOf(today));
                ps.setArray(2, ps.getConnection().createArrayOf("text", overrides.shopDomains()));
                ps.setArray(3, ps.getConnection().createArrayOf("text", overrides.days()));
                ps.setObject(4, tid);
            },
            rs -> {
                rs.next();
                Date next = rs.getDate("next_cashout");
                return new AwaitingPayout(rs.getLong("n"), money(rs.getBigDecimal("deposited")),
                    next == null ? null : next.toLocalDate(), rs.getLong("unsettled"),
                    money(rs.getBigDecimal("unsettled_estimate")));
            });

        // In your bank: paid legs whose payout date falls in the period.
        InBank bank = jdbc.query(
            "SELECT COUNT(*) AS n, COALESCE(SUM(s.deposited_amt), 0) AS deposited, " +
            "       COUNT(DISTINCT s.cashout_txn_id) AS payouts, MAX(s.cashout_date) AS last_date " +
            "FROM shipments s" + SettlementSql.moneyFloorJoin("s") +
            "WHERE s.tenant_id = ? AND s.provider = 'bosta' AND s.settlement_status = 'paid' " +
            "  AND s.cashout_date >= ? AND s.cashout_date <= ? AND " + SettlementSql.POST_FLOOR,
            ps -> {
                ps.setArray(1, ps.getConnection().createArrayOf("text", overrides.shopDomains()));
                ps.setArray(2, ps.getConnection().createArrayOf("text", overrides.days()));
                ps.setObject(3, tid);
                ps.setDate(4, Date.valueOf(period.from()));
                ps.setDate(5, Date.valueOf(period.to()));
            },
            rs -> {
                rs.next();
                Date last = rs.getDate("last_date");
                return new InBank(rs.getLong("n"), money(rs.getBigDecimal("deposited")), rs.getLong("payouts"),
                    last == null ? null : last.toLocalDate());
            });

        return new Pipeline(period.range(), now, notFulfilled, inTransit, awaiting, feesToDeduct(feesToDeductRows(tid, now)),
            bank, openOrderDays);
    }

    /**
     * Not yet fulfilled (2026-11-27): a COD order is expected at its value × its city's success rate − Bosta's
     * fee (the fee since 2026-11-28); a PREPAID order (OrderFinanceService.prepaid — the deciding Bosta leg's
     * COD is 0, else a Card payment) brings no more cash, only −fee. The fee is its leg's fee, else the
     * tenant's typical fee. expected is null while no success rate is known (face value is shown then).
     */
    private static Stage notFulfilledStage(java.sql.ResultSet rs) throws SQLException {
        long n = 0, prepaid = 0, estimated = 0;
        BigDecimal value = BigDecimal.ZERO, expected = BigDecimal.ZERO, fees = BigDecimal.ZERO;
        boolean rateKnown = true;
        while (rs.next()) {
            n++;
            BigDecimal v = rs.getBigDecimal("value") == null ? BigDecimal.ZERO : rs.getBigDecimal("value");
            value = value.add(v);
            if (OrderFinanceService.prepaid(rs.getBoolean("has_leg"), rs.getBigDecimal("leg_cod"), rs.getString("payment_group"))) {
                prepaid++;
            } else {
                BigDecimal rate = rs.getBigDecimal("rate");
                if (rate == null) rateKnown = false;
                else expected = expected.add(v.multiply(rate));
            }
            // Bosta's fee comes off every order, prepaid AND COD (COD since 2026-11-28, approved — like In
            // transit's cod × rate − fee): its leg's fee, else the tenant's typical fee; none known → nothing.
            BigDecimal fee = rs.getBigDecimal("leg_fee");
            boolean settled = fee != null && rs.getBoolean("leg_settled");
            if (fee == null) fee = rs.getBigDecimal("typical_fee");
            if (!settled) estimated++;
            if (fee != null) {
                fees = fees.add(fee);
                expected = expected.subtract(fee);
            }
        }
        return new Stage(n, money(value), rateKnown && n > 0 ? money(expected) : null,
            money(fees), estimated, prepaid);
    }

    /**
     * The pipeline's in-transit stage (IN_TRANSIT_LEGS) — shared with the cash forecast. 2026-11-27:
     * expected = Σ(cod × the city's success rate − the leg's Bosta fee), the fee Bosta's settled one, else
     * the quote × 1.14, else (a leg with no quote — prod BROEK 2026-11-27: 77 of 141 in transit) the
     * tenant's typical Send fee (TYPICAL_FEE); feesEstimated counts every leg not settled. A prepaid leg
     * (cod 0) therefore counts −fee.
     */
    Stage inTransit(UUID tid, Instant now) {
        String transitSql = "WITH " + RATES + ", " + TYPICAL_FEE + """
            SELECT COUNT(*) AS n,
                   COALESCE(SUM(t.cod), 0) AS value,
                   SUM(t.cod * COALESCE(cr.rate, (SELECT rate FROM overall))
                       - COALESCE(t.fee, (SELECT fee FROM typical_fee), 0)) AS expected,
                   COALESCE(SUM(COALESCE(t.fee, (SELECT fee FROM typical_fee))), 0) AS fees,
                   COUNT(*) FILTER (WHERE NOT t.settled) AS fees_estimated,
                   COUNT(*) FILTER (WHERE t.cod = 0) AS prepaid
            FROM (""" + IN_TRANSIT_LEGS + """
            ) t
            LEFT JOIN city_rate cr ON cr.city = t.city
            """;
        return jdbc.query(transitSql, ps -> {
            ps.setObject(1, tid);                         // rates
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setObject(3, tid);                         // typical fee
            ps.setTimestamp(4, Timestamp.from(now));
            ps.setArray(5, ps.getConnection().createArrayOf("text", overrides.shopDomains()));
            ps.setArray(6, ps.getConnection().createArrayOf("text", overrides.days()));
            ps.setObject(7, tid);
        }, rs -> {
            rs.next();
            return new Stage(rs.getLong("n"), money(rs.getBigDecimal("value")), moneyOrNull(rs.getBigDecimal("expected")),
                money(rs.getBigDecimal("fees")), rs.getLong("fees_estimated"), rs.getLong("prepaid"));
        });
    }

    // ── /fees ───────────────────────────────────────────────────────────────

    /*
     * The tenant's finished Bosta legs whose terminal date is in the period, with kind / fee /
     * estimated. Parameters: override domains, override days, tenant id, then (period start, period end) × 3.
     */
    private static String finishedLegs() {
        return """
            WITH legs AS MATERIALIZED (
                SELECT s.id, s.order_id, s.tracking_number, s.internal_state, s.settlement_status,
                       s.shipping_fees, s.opening_package_fees, s.collection_fees, s.insurance_fees,
                       s.flex_ship_fees, s.promotion_discount, s.vat, s.last_failure_reason,
                       """ + SettlementSql.legKind("s") + """
                        AS kind,
                       """ + SettlementSql.fee("s") + """
                        AS fee,
                       NOT """ + SettlementSql.settled("s") + """
                        AS estimated,
                       t.terminal_at
                FROM shipments s""" + SettlementSql.moneyFloorJoin("s") + """
                CROSS JOIN LATERAL (SELECT """ + SettlementSql.terminalAt("s") + """
                     AS terminal_at) t
                WHERE s.tenant_id = ? AND s.provider = 'bosta'
                  AND s.internal_state IN """ + SettlementSql.TERMINAL_STATES + """
                  AND """ + SettlementSql.POST_FLOOR + """
                  -- = terminal_at in [start, end): delivered_at when set, else returned_at when set,
                  -- else the computed date — written so the first two branches use the
                  -- (tenant_id, delivered_at) / (tenant_id, returned_at) indexes.
                  AND ( (s.delivered_at >= ? AND s.delivered_at < ?)
                     OR (s.delivered_at IS NULL AND s.returned_at >= ? AND s.returned_at < ?)
                     OR (s.delivered_at IS NULL AND s.returned_at IS NULL
                         AND t.terminal_at >= ? AND t.terminal_at < ?) )
            )
            """;
    }

    private PreparedStatementSetter legParams(UUID tid, AnalyticsPeriod period, Object... extra) {
        return ps -> {
            int i = 1;
            ps.setArray(i++, ps.getConnection().createArrayOf("text", overrides.shopDomains()));
            ps.setArray(i++, ps.getConnection().createArrayOf("text", overrides.days()));
            ps.setObject(i++, tid);
            for (int k = 0; k < 3; k++) {                 // the three terminal-date branches
                ps.setTimestamp(i++, Timestamp.from(period.startInclusive()));
                ps.setTimestamp(i++, Timestamp.from(period.endExclusive()));
            }
            for (Object o : extra) ps.setObject(i++, o);
        };
    }

    @Transactional(readOnly = true)
    public Fees fees(AnalyticsPeriod period) {
        UUID tid = TenantContext.require();
        String sql = finishedLegs() + """
            SELECT
              COUNT(*) FILTER (WHERE kind = 'shipping')                                  AS ship_n,
              COALESCE(SUM(fee) FILTER (WHERE kind = 'shipping'), 0)                     AS ship_amt,
              COUNT(*) FILTER (WHERE kind = 'shipping' AND estimated)                    AS ship_est,
              COUNT(*) FILTER (WHERE kind = 'failed')                                    AS fail_n,
              COALESCE(SUM(fee) FILTER (WHERE kind = 'failed'), 0)                       AS fail_amt,
              COUNT(*) FILTER (WHERE kind = 'failed' AND estimated)                      AS fail_est,
              COUNT(*) FILTER (WHERE kind = 'exchange')                                  AS exch_n,
              COALESCE(SUM(fee) FILTER (WHERE kind = 'exchange'), 0)                     AS exch_amt,
              COUNT(*) FILTER (WHERE kind = 'exchange' AND estimated)                    AS exch_est,
              COUNT(*) FILTER (WHERE kind = 'return')                                    AS ret_n,
              COALESCE(SUM(fee) FILTER (WHERE kind = 'return'), 0)                       AS ret_amt,
              COUNT(*) FILTER (WHERE kind = 'return' AND estimated)                      AS ret_est,
              COUNT(*) FILTER (WHERE NOT estimated)                                      AS settled_n,
              COALESCE(SUM(shipping_fees) FILTER (WHERE NOT estimated), 0)               AS c_ship,
              COALESCE(SUM(opening_package_fees) FILTER (WHERE NOT estimated), 0)        AS c_open,
              COALESCE(SUM(collection_fees) FILTER (WHERE NOT estimated), 0)             AS c_coll,
              COALESCE(SUM(insurance_fees) FILTER (WHERE NOT estimated), 0)              AS c_ins,
              COALESCE(SUM(flex_ship_fees) FILTER (WHERE NOT estimated), 0)              AS c_flex,
              COALESCE(SUM(promotion_discount) FILTER (WHERE NOT estimated), 0)          AS c_promo,
              COALESCE(SUM(vat) FILTER (WHERE NOT estimated), 0)                         AS c_vat,
              COUNT(*) FILTER (WHERE kind = 'shipping' AND internal_state = 'delivered') AS delivered_n,
              COALESCE(SUM(fee) FILTER (WHERE kind = 'shipping' AND internal_state = 'delivered'), 0) AS delivered_fee
            FROM legs
            """;
        Map<String, Object> r = jdbc.query(sql, legParams(tid, period), rs -> {
            rs.next();
            Map<String, Object> m = new LinkedHashMap<>();
            for (int c = 1; c <= rs.getMetaData().getColumnCount(); c++) m.put(rs.getMetaData().getColumnLabel(c), rs.getObject(c));
            return m;
        });
        FeeFigure shipping = fig(r, "ship"), failed = fig(r, "fail"), exchange = fig(r, "exch"), returned = fig(r, "ret");
        FeeFigure total = new FeeFigure(shipping.legs() + failed.legs() + exchange.legs() + returned.legs(),
            shipping.amount().add(failed.amount()).add(exchange.amount()).add(returned.amount()),
            shipping.estimatedCount() + failed.estimatedCount() + exchange.estimatedCount() + returned.estimatedCount());
        FeeComponents comps = new FeeComponents(lng(r, "settled_n"), dec(r, "c_ship"), dec(r, "c_open"),
            dec(r, "c_coll"), dec(r, "c_ins"), dec(r, "c_flex"), dec(r, "c_promo").negate(), dec(r, "c_vat"));
        long delivered = lng(r, "delivered_n");

        // Payout lag (SettlementSql.medianPayoutLag — the cash forecast's definition): legs whose
        // payout date is in the period.
        Map<String, Object> lag = jdbc.query(
            "SELECT " + SettlementSql.medianPayoutLag("s") + " AS lag, COUNT(*) AS n " +
            "FROM shipments s" + SettlementSql.moneyFloorJoin("s") +
            "WHERE s.tenant_id = ? AND s.provider = 'bosta' AND " + SettlementSql.payoutLagLeg("s") +
            "  AND s.cashout_date >= ? AND s.cashout_date <= ? AND " + SettlementSql.POST_FLOOR,
            ps -> {
                ps.setArray(1, ps.getConnection().createArrayOf("text", overrides.shopDomains()));
                ps.setArray(2, ps.getConnection().createArrayOf("text", overrides.days()));
                ps.setObject(3, tid);
                ps.setDate(4, Date.valueOf(period.from()));
                ps.setDate(5, Date.valueOf(period.to()));
            },
            rs -> {
                rs.next();
                Map<String, Object> m = new java.util.HashMap<>();
                m.put("lag", rs.getObject("lag"));
                m.put("n", rs.getLong("n"));
                return m;
            });
        BigDecimal lagDays = lag.get("lag") == null ? null
            : new BigDecimal(lag.get("lag").toString()).setScale(1, RoundingMode.HALF_UP);

        return new Fees(period.range(), shipping, failed, exchange, returned, total, comps,
            delivered == 0 ? null : money(dec(r, "delivered_fee").divide(BigDecimal.valueOf(delivered), 4, RoundingMode.HALF_UP)),
            delivered,
            failed.legs() == 0 ? null : money(failed.amount().divide(BigDecimal.valueOf(failed.legs()), 4, RoundingMode.HALF_UP)),
            failed.legs(), lagDays, ((Number) lag.get("n")).longValue());
    }

    // ── /fees/extra ─────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public ExtraFees extraFees(AnalyticsPeriod period, String groupBy) {
        UUID tid = TenantContext.require();
        if ("awb".equals(groupBy)) {
            String sql = finishedLegs() + """
                SELECT l.tracking_number, COALESCE(orig.number, o.number) AS order_number, l.kind, l.fee, l.estimated,
                       l.last_failure_reason AS reason,
                       (l.terminal_at AT TIME ZONE 'Africa/Cairo')::date AS day,
                       s.city_name AS city,
                       (SELECT array_agg(DISTINCT COALESCE(v.sku, v.title) ORDER BY COALESCE(v.sku, v.title))
                          FROM order_items oi JOIN variants v ON v.id = oi.variant_id
                          WHERE oi.order_id = COALESCE(x.original_id, l.order_id)) AS skus
                FROM legs l
                JOIN shipments s ON s.id = l.id
                -- An exchange trip is shown on its original order (SettlementSql.exchangeOriginal), else its EXC- order.
                CROSS JOIN LATERAL (SELECT """ + SettlementSql.exchangeOriginal("s") + """
                     AS original_id) x
                JOIN warehouse_orders o ON o.id = l.order_id     -- a shadow's leg too (#16); shown on its original
                LEFT JOIN merchant_orders orig ON orig.id = x.original_id
                WHERE l.kind IN ('failed', 'exchange', 'return')
                ORDER BY l.terminal_at DESC, l.tracking_number
                """;
            List<ExtraByAwb> rows = jdbc.query(sql, legParams(tid, period), (rs, n) -> {
                java.sql.Array skus = rs.getArray("skus");
                List<String> list = skus == null ? List.of() : List.of((String[]) skus.getArray());
                Date day = rs.getDate("day");
                return new ExtraByAwb(rs.getString("tracking_number"), rs.getString("order_number"),
                    rs.getString("kind"), moneyOrNull(rs.getBigDecimal("fee")), rs.getBoolean("estimated"),
                    rs.getString("reason"), day == null ? null : day.toLocalDate(), rs.getString("city"), list);
            });
            BigDecimal total = rows.stream().map(x -> x.fee() == null ? BigDecimal.ZERO : x.fee())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
            long est = rows.stream().filter(ExtraByAwb::estimated).count();
            return new ExtraFees(period.range(), "awb", rows, null, money(total), est);
        }

        // By SKU: each leg's fee split over its order's lines by line value share (qty × net unit
        // price: the REST net price, else the paid price; 2026-11-28 never variants.price — a line with no
        // price has no value, so with every line unknown the fee splits evenly). An exchange trip's order is its original
        // (SettlementSql.moneyOrder), else its own EXC- order.
        String sql = finishedLegs() + """
            , extra AS (
                SELECT l.id, l.kind, l.fee, l.estimated,
                       """ + SettlementSql.moneyOrder("s") + """
                        AS order_id
                FROM legs l JOIN shipments s ON s.id = l.id
                WHERE l.kind IN ('failed', 'exchange', 'return')
            ),
            line_values AS (
                SELECT e.id AS leg_id, e.kind, e.fee, e.estimated, oi.variant_id,
                       GREATEST(COALESCE(oi.current_qty, oi.quantity), 0)
                         * GREATEST(COALESCE(oi.net_unit_price, analytics_num(oi.raw ->> 'paid_unit_price'), 0), 0) AS value
                FROM extra e
                JOIN order_items oi ON oi.order_id = e.order_id
                JOIN variants v ON v.id = oi.variant_id
            ),
            shares AS (
                SELECT lv.*, lv.value / NULLIF(SUM(lv.value) OVER (PARTITION BY lv.leg_id), 0) AS share,
                       COUNT(*) OVER (PARTITION BY lv.leg_id) AS lines_in_leg
                FROM line_values lv
            )
            SELECT sh.variant_id, v.sku, p.title AS product_title, v.title AS variant_title,
                   COUNT(DISTINCT sh.leg_id) FILTER (WHERE sh.kind = 'failed')   AS failed,
                   COUNT(DISTINCT sh.leg_id) FILTER (WHERE sh.kind = 'exchange') AS exchanges,
                   COUNT(DISTINCT sh.leg_id) FILTER (WHERE sh.kind = 'return')   AS returns,
                   COALESCE(SUM(sh.fee * COALESCE(sh.share, 1.0 / sh.lines_in_leg)), 0) AS extra_fees,
                   COUNT(DISTINCT sh.leg_id) FILTER (WHERE sh.estimated)         AS estimated
            FROM shares sh
            JOIN variants v ON v.id = sh.variant_id
            JOIN products p ON p.id = v.product_id
            GROUP BY sh.variant_id, v.sku, p.title, v.title
            ORDER BY extra_fees DESC, p.title, v.title, sh.variant_id
            """;
        long[] est = {0};
        List<ExtraBySku> rows = jdbc.query(sql, legParams(tid, period), (rs, n) -> {
            est[0] += rs.getLong("estimated");
            return new ExtraBySku(rs.getObject("variant_id", UUID.class), rs.getString("sku"),
                rs.getString("product_title"), rs.getString("variant_title"), rs.getLong("failed"),
                rs.getLong("exchanges"), rs.getLong("returns"), money(rs.getBigDecimal("extra_fees")));
        });
        BigDecimal total = jdbc.query(finishedLegs() +
            "SELECT COALESCE(SUM(fee), 0) FROM legs WHERE kind IN ('failed', 'exchange', 'return')",
            legParams(tid, period), rs -> { rs.next(); return rs.getBigDecimal(1); });
        Long legsEstimated = jdbc.query(finishedLegs() +
            "SELECT COUNT(*) FROM legs WHERE kind IN ('failed', 'exchange', 'return') AND estimated",
            legParams(tid, period), rs -> { rs.next(); return rs.getLong(1); });
        return new ExtraFees(period.range(), "sku", null, rows, money(total), legsEstimated == null ? 0 : legsEstimated);
    }

    // ── /stuck ──────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Stuck stuck() {
        UUID tid = TenantContext.require();
        Instant now = clock.instant();
        List<Integer> weekdays = SettlementSql.payoutWeekdays(jdbc, tid, now);

        String base = " FROM shipments s" + SettlementSql.moneyFloorJoin("s") +
            " WHERE s.tenant_id = ? AND s.provider = 'bosta' AND " + CancelledOrders.countsSql("fo") + " AND "
            + SettlementSql.POST_FLOOR;

        List<StuckShipment> never = jdbc.query(
            "SELECT s.tracking_number, " + LIST_ORDER_NUMBER + " AS number, s.internal_state::text AS st, " +
            "       COALESCE(s.type_code = '30', false) AS is_exchange, " +
            "       EXTRACT(DAY FROM (?::timestamptz - s.created_at))::bigint AS days, " + SettlementSql.cod("s") + " AS cod" +
            base + " AND " + SettlementSql.neverPickedUp("s", "?::timestamptz") +
            "ORDER BY s.created_at, s.tracking_number",
            ps -> stuckParams(ps, now, tid),
            (rs, n) -> new StuckShipment(rs.getString(1), rs.getString(2), "Booked, never picked up",
                rs.getLong("days"), money(rs.getBigDecimal("cod")), exchangeFlag(rs)));

        List<StuckShipment> withBosta = jdbc.query(
            "SELECT s.tracking_number, " + LIST_ORDER_NUMBER + " AS number, " +
            "       COALESCE(s.state_value, s.internal_state::text) AS st, " +
            "       COALESCE(s.type_code = '30', false) AS is_exchange, " +
            "       EXTRACT(DAY FROM (?::timestamptz - lc.last_change))::bigint AS days, " + SettlementSql.cod("s") + " AS cod" +
            " FROM shipments s" + SettlementSql.moneyFloorJoin("s") +
            " CROSS JOIN LATERAL (SELECT " + SettlementSql.lastChange("s") + " AS last_change) lc" +
            " WHERE s.tenant_id = ? AND s.provider = 'bosta' AND " + CancelledOrders.countsSql("fo") + " AND "
            + SettlementSql.POST_FLOOR +
            "  AND " + SettlementSql.stuckWithBosta("s", "lc.last_change", "?::timestamptz") +
            "ORDER BY lc.last_change, s.tracking_number",
            ps -> stuckParams(ps, now, tid),
            (rs, n) -> new StuckShipment(rs.getString(1), rs.getString(2), rs.getString("st"),
                rs.getLong("days"), money(rs.getBigDecimal("cod")), exchangeFlag(rs)));

        // Delivered, not paid — per shipment only (SettlementSql.deliveredNotPaid).
        List<NotPaidShipment> notPaid = jdbc.query(
            "SELECT s.tracking_number, " + LIST_ORDER_NUMBER + " AS number, (s.deposited_at AT TIME ZONE 'Africa/Cairo')::date AS dep_day, " +
            "       COALESCE(s.type_code = '30', false) AS is_exchange, " +
            "       s.deposited_amt, EXTRACT(DAY FROM (?::timestamptz - s.deposited_at))::bigint AS days" +
            base + " AND " + SettlementSql.deliveredNotPaid("s", "?::timestamptz", "?::int[]") +
            "ORDER BY s.deposited_at, s.tracking_number",
            ps -> {
                Timestamp t = Timestamp.from(now);
                ps.setTimestamp(1, t);
                ps.setArray(2, ps.getConnection().createArrayOf("text", overrides.shopDomains()));
                ps.setArray(3, ps.getConnection().createArrayOf("text", overrides.days()));
                ps.setObject(4, tid);
                ps.setTimestamp(5, t);
                SettlementSql.bindWeekdays(ps, 6, weekdays);
                ps.setTimestamp(7, t);
                ps.setTimestamp(8, t);
                SettlementSql.bindWeekdays(ps, 9, weekdays);
            },
            (rs, n) -> new NotPaidShipment(rs.getString(1), rs.getString(2), rs.getDate("dep_day").toLocalDate(),
                money(rs.getBigDecimal("deposited_amt")), rs.getLong("days"), exchangeFlag(rs)));

        Long unresolved = jdbc.queryForObject(
            "SELECT COUNT(*) FROM shipments s WHERE s.tenant_id = ? AND s.provider = 'bosta' AND s.settlement_status = 'unresolved' " +
            "AND NOT " + SettlementSql.zeroCycle("s"), Long.class, tid);
        return new Stuck(now, never, withBosta, notPaid, weekdays.isEmpty() ? null : weekdays.get(0), weekdays,
            unresolved == null ? 0 : unresolved);
    }

    private void stuckParams(PreparedStatement ps, Instant now, UUID tid) throws SQLException {
        Timestamp t = Timestamp.from(now);
        ps.setTimestamp(1, t);
        ps.setArray(2, ps.getConnection().createArrayOf("text", overrides.shopDomains()));
        ps.setArray(3, ps.getConnection().createArrayOf("text", overrides.days()));
        ps.setObject(4, tid);
        ps.setTimestamp(5, t);
    }

    // ── /payouts ────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Payouts payouts(AnalyticsPeriod period) {
        UUID tid = TenantContext.require();
        List<Payout> rows = jdbc.query(
            "SELECT s.cashout_txn_id, MAX(s.cashout_date) AS day, COUNT(*) AS n, " +
            "       COALESCE(SUM(s.deposited_amt), 0) AS deposited, " +
            "       COALESCE(SUM(s.cod_settled), 0) AS cod, " +
            "       COALESCE(SUM(s.bosta_fees), 0) AS fees, " +
            "       COUNT(*) FILTER (WHERE s.deposited_amt < 0) AS neg_n, " +
            "       COALESCE(SUM(s.deposited_amt) FILTER (WHERE s.deposited_amt < 0), 0) AS neg_amt " +
            "FROM shipments s WHERE s.tenant_id = ? AND s.provider = 'bosta' AND s.cashout_txn_id IS NOT NULL " +
            "  AND s.cashout_date >= ? AND s.cashout_date <= ? " +
            "GROUP BY s.cashout_txn_id ORDER BY day DESC, s.cashout_txn_id",
            (rs, n) -> new Payout(rs.getString(1), rs.getDate("day").toLocalDate(), rs.getLong("n"),
                money(rs.getBigDecimal("deposited")), money(rs.getBigDecimal("cod")), money(rs.getBigDecimal("fees")),
                rs.getLong("neg_n"), money(rs.getBigDecimal("neg_amt"))),
            tid, Date.valueOf(period.from()), Date.valueOf(period.to()));
        return new Payouts(period.range(), rows);
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    /** Binds SalesAnalyticsService.soldLines(false)'s 7 parameters; returns the next index. */
    private int soldLineParams(PreparedStatement ps, UUID tid, AnalyticsPeriod p) throws SQLException {
        ps.setTimestamp(1, Timestamp.from(p.startInclusive()));
        ps.setTimestamp(2, Timestamp.from(p.endExclusive()));
        ps.setArray(3, ps.getConnection().createArrayOf("text", overrides.shopDomains()));
        ps.setArray(4, ps.getConnection().createArrayOf("text", overrides.days()));
        ps.setObject(5, tid);
        ps.setObject(6, tid);
        ps.setObject(7, tid);
        return 8;
    }

    private static FeeFigure fig(Map<String, Object> r, String p) {
        return new FeeFigure(lng(r, p + "_n"), money(dec(r, p + "_amt")), lng(r, p + "_est"));
    }

    private static long lng(Map<String, Object> r, String k) {
        Object o = r.get(k);
        return o == null ? 0 : ((Number) o).longValue();
    }

    private static BigDecimal dec(Map<String, Object> r, String k) {
        Object o = r.get(k);
        return o == null ? BigDecimal.ZERO : new BigDecimal(o.toString());
    }

    static BigDecimal money(BigDecimal v) {
        return (v == null ? BigDecimal.ZERO : v).setScale(2, RoundingMode.HALF_UP);
    }

    static BigDecimal moneyOrNull(BigDecimal v) {
        return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
    }

}
