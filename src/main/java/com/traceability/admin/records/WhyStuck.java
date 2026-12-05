package com.traceability.admin.records;

import com.traceability.integrations.bosta.BostaKeyHealth;
import com.traceability.inventory.FulfillService;
import com.traceability.inventory.IncrementRecoveryRules;
import com.traceability.inventory.RepackNeeded;
import com.traceability.inventory.ShippedOutsideTraced;
import com.traceability.inventory.ShopifyShadowOrders;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Super admin A2b — "why is this stuck": one plain-English line (+ every other finding on expand), built ONLY from rules
 * that already exist, asked in this order, the first finding being the line:
 * <ol>
 *   <li>(a) open alerts — {@code ExceptionService.detectAllOpen()} rows for this order / shipment (their descriptionEn,
 *       clearsWhen);</li>
 *   <li>(b) Shopify stock updates — {@link IncrementRecoveryRules#holdReason}, else {@link IncrementRecoveryRules#setupProblem}
 *       (context only: a setup gap blocks no order by itself);</li>
 *   <li>(c) a Shopify-exchange shadow's pick state — {@link ShopifyShadowOrders#pickState};</li>
 *   <li>(d) {@link ShippedOutsideTraced#offer}, {@link RepackNeeded#needsRepack}, the pick-flow refusal
 *       ({@link FulfillService#pickRefusal} — scan() / complete()'s own guards), {@link FulfillService#isPhysicallyWithCourier};</li>
 *   <li>(e) the Bosta key — {@link BostaKeyHealth#knownBadSql};</li>
 *   <li>(f) return bookings — {@code return_requests.booking_status}.</li>
 * </ol>
 * Findings marked {@code blocking: false} (a setup gap, "already with the courier") are context: shown on expand,
 * never the line. Nothing blocking → "Nothing blocking found". Every finding names its rule. Reads only, under the caller's tenant and
 * transaction. No customer data goes into a line (alert descriptions are the merchant-facing copy).
 */
final class WhyStuck {

    static final String NOTHING = "Nothing blocking found";

    /** {@code blocking} false = context only (shown on expand, never the line). */
    record Finding(String rule, String line, String detail, boolean blocking) {
        Finding(String rule, String line, String detail) {
            this(rule, line, detail, true);
        }

        Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rule", rule);
            m.put("line", line);
            if (detail != null) m.put("detail", detail);
            m.put("blocking", blocking);
            return m;
        }
    }

    private WhyStuck() {}

    /**
     * @param alerts the open alerts already narrowed to this record (projected rows of detectAllOpen)
     * @param orderId the order to ask the order rules about, or null (an AWB nothing links to an order)
     */
    static Map<String, Object> explain(JdbcTemplate jdbc, FulfillService fulfill, UUID tenantId,
                                       List<Map<String, Object>> alerts, UUID orderId) {
        List<Finding> f = new ArrayList<>();

        // (a) open alerts
        for (Map<String, Object> a : alerts) {
            String desc = a.get("descriptionEn") != null ? (String) a.get("descriptionEn") : "Open alert: " + a.get("type");
            String clears = (String) a.get("clearsWhen");
            f.add(new Finding("alert:" + a.get("type"), desc, clears == null ? null : "Clears when: " + clears));
        }

        // (b) Shopify stock updates (tenant-wide)
        IncrementRecoveryRules.SetupProblem hold = IncrementRecoveryRules.holdReason(jdbc, tenantId);
        if (hold != null) {
            f.add(new Finding("IncrementRecoveryRules.holdReason:" + hold.name(),
                    "Shopify stock updates are on hold — " + hold.fixEn, null));
        } else {
            IncrementRecoveryRules.SetupProblem setup = IncrementRecoveryRules.setupProblem(jdbc, tenantId);
            if (setup != null) {
                // Context: a setup gap (no store / location not linked yet) blocks no order by itself.
                f.add(new Finding("IncrementRecoveryRules.setupProblem:" + setup.name(),
                        "Shopify stock updates can't be sent — " + setup.fixEn, null, false));
            }
        }

        if (orderId != null) {
            // (c) Shopify-exchange shadow
            ShopifyShadowOrders.PickState shadow = ShopifyShadowOrders.pickState(jdbc, tenantId, orderId);
            if (shadow == ShopifyShadowOrders.PickState.HELD) {
                f.add(new Finding("ShopifyShadowOrders.pickState:HELD",
                        "Shopify exchange waiting for release in Shopify — it can't be packed until Shopify releases it", null));
            } else if (shadow == ShopifyShadowOrders.PickState.ENDED) {
                f.add(new Finding("ShopifyShadowOrders.pickState:ENDED",
                        "Shopify exchange ended in Shopify — nothing left to pack", null));
            }

            // (d) order-flow rules
            Map<String, Object> outside = ShippedOutsideTraced.offer(jdbc, tenantId, orderId);
            if (outside != null) {
                f.add(new Finding("ShippedOutsideTraced.offer",
                        "Shopify shows it fulfilled but " + outside.get("pieces")
                                + " piece(s) are still held in Traced — \"Shipped outside Traced\" applies", null));
            }
            if (RepackNeeded.needsRepack(jdbc, tenantId, orderId)) {
                RepackNeeded.Change c = RepackNeeded.changes(jdbc, tenantId, List.of(orderId)).get(orderId);
                f.add(new Finding("RepackNeeded.needsRepack",
                        "The packed box no longer matches the order — unpack and repack", c == null ? null : c.textEn()));
            }
            FulfillService.PickRefusal refusal = fulfill.pickRefusal(orderId, tenantId);
            if (refusal != null && !"ALREADY_SHIPPED".equals(refusal.code())) {
                f.add(new Finding("FulfillService.pickRefusal:" + refusal.code(), refusal.messageEn(), null));
            }
            if (fulfill.isPhysicallyWithCourier(orderId, tenantId)) {
                // Context, not a blocker: true for every order that shipped normally.
                f.add(new Finding("FulfillService.isPhysicallyWithCourier",
                        "Already with the courier — pick / pack / hold / cancel are closed in Traced", null, false));
            }
        }

        // (e) Bosta key
        Boolean bad = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM courier_accounts ca WHERE ca.tenant_id = ? "
                + "AND ca.provider = 'bosta' AND ca.status = 'active' AND " + BostaKeyHealth.knownBadSql("ca") + ")",
                Boolean.class, tenantId);
        if (Boolean.TRUE.equals(bad)) {
            f.add(new Finding("BostaKeyHealth.knownBadSql",
                    "Bosta refuses this merchant's API key — Bosta updates and webhooks are paused until a new key is saved", null));
        }

        // (f) return bookings
        if (orderId != null) {
            List<Map<String, Object>> bookings = jdbc.queryForList("""
                    SELECT reference, booking_status FROM return_requests
                     WHERE order_id = ? AND tenant_id = ?
                       AND booking_status IN ('pending', 'failed', 'failed_ambiguous', 'needs_review')
                     ORDER BY created_at""", orderId, tenantId);
            for (Map<String, Object> b : bookings) {
                f.add(new Finding("return_requests.booking_status:" + b.get("booking_status"),
                        "Return " + b.get("reference") + " pickup booking is " + bookingWords((String) b.get("booking_status")),
                        null));
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        Finding first = f.stream().filter(Finding::blocking).findFirst().orElse(null);
        out.put("line", first == null ? NOTHING : first.line());
        out.put("rule", first == null ? null : first.rule());
        out.put("findings", f.stream().map(Finding::json).toList());
        return out;
    }

    private static String bookingWords(String s) {
        return switch (s) {
            case "pending" -> "being sent to Bosta";
            case "failed" -> "failed (safe to retry)";
            case "failed_ambiguous" -> "unconfirmed — check Bosta before retrying";
            case "needs_review" -> "booked but differs from the request — needs review";
            default -> s;
        };
    }
}
