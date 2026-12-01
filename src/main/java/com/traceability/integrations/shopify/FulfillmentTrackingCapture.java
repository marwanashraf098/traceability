package com.traceability.integrations.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.courier.GenericShipments;
import com.traceability.integrations.bosta.BostaFulfillmentLinkService;
import com.traceability.inventory.TrackingNumberNormalizer;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Captures the tracking numbers in a Shopify orders/updated REST payload's fulfillments[]
 * into order_fulfillment_tracking (V129). The capture itself makes no Bosta call and changes no
 * status; since 2026-10-03 it enqueues BostaFulfillmentLinkService jobs for new Bosta rows.
 *
 * Called from ShopifyWebhookProcessorJob.handleOrderUpdated after the order upsert — the
 * GraphQL import / reconcile path never calls it. Idempotent: one row per
 * (tenant, order, tracking number), upserted; a fulfillment Shopify cancels updates its row's
 * fulfillment_status to 'cancelled' and the row is never deleted.
 */
@Component
public class FulfillmentTrackingCapture {

    private static final Logger log = LoggerFactory.getLogger(FulfillmentTrackingCapture.class);

    /**
     * Non-Bosta carriers named explicitly (case-insensitive, trimmed). "Other" is NOT here — Jumi's Bosta says
     * "Other". Must equal the SQL other_known_carriers() (V169) — GenericCarrierListParityTest.
     */
    static final Set<String> OTHER_KNOWN_CARRIERS = Set.of(
        "wijha", "mylerz", "j&t", "j&t express", "jt express", "aramex", "r2s",
        "smsa", "smsa express", "shipblu", "turuq", "qp express");

    private final JdbcTemplate jdbc;
    private final BostaFulfillmentLinkService linkService;

    public FulfillmentTrackingCapture(JdbcTemplate jdbc, BostaFulfillmentLinkService linkService) {
        this.jdbc = jdbc;
        this.linkService = linkService;
    }

    /** Non-Bosta couriers G3: applies Shopify's 'delivered' to generic legs. Absent when built by hand. */
    private com.traceability.courier.GenericLegTransitions genericLegs;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setGenericLegs(com.traceability.courier.GenericLegTransitions genericLegs) {
        this.genericLegs = genericLegs;
    }

    /** S1 (123ru7v34j5): the one-shot Bosta check of a leg whose Shopify fulfillment was cancelled. Absent when built
     *  by hand (no check). */
    private com.traceability.integrations.bosta.CancelledFulfillmentLegCheckJob cancelCheck;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCancelCheck(com.traceability.integrations.bosta.CancelledFulfillmentLegCheckJob cancelCheck) {
        this.cancelCheck = cancelCheck;
    }

    /**
     * Upserts the payload's tracking rows, then (2026-10-03) enqueues a Bosta link job — after
     * commit, deterministic id — for every 'bosta' row of the order that isn't cancelled, has never
     * been attempted (link_status NULL) and whose number isn't already a forward shipment of the
     * order. Wijha / 'unknown' rows never trigger anything.
     *
     * @return the number of (order, tracking number) rows upserted.
     */
    @Transactional
    public int capture(UUID storeId, String orderExternalId, JsonNode payload) {
        UUID tenantId = TenantContext.require();
        UUID orderId = orderId(tenantId, storeId, orderExternalId);
        if (orderId == null) return 0;
        // Non-Bosta couriers G1 (V169): everything generic is behind the per-tenant flag (default off).
        boolean generic = GenericShipments.enabled(jdbc, tenantId);
        Set<String> cancelledBefore = cancelledBosta(tenantId, orderId);
        int rows = upsert(tenantId, orderId, payload, generic);
        checkNewlyCancelled(tenantId, orderId, cancelledBefore);
        if (generic) {
            GenericShipments.onFulfillments(jdbc, tenantId, orderId, payload,
                FulfillmentTrackingCapture::carrierClass, f -> List.copyOf(trackingNumbers(f)));
            applyShopifyDelivered(tenantId, orderId);
        }
        // V139: the order's carrier, from these fulfillments (also a cancelled one flipping it back).
        com.traceability.fulfillment.OrderCarrier.recompute(jdbc, tenantId, orderId);
        if (rows == 0) return 0;
        List<String> toLink = jdbc.queryForList(
            "SELECT t.tracking_number FROM order_fulfillment_tracking t " +
            "WHERE t.tenant_id = ? AND t.order_id = ? AND t.carrier_class = 'bosta' " +
            "  AND coalesce(t.fulfillment_status, '') <> 'cancelled' AND t.link_status IS NULL " +
            "  AND t.removed_at IS NULL " +   // V200: a number Shopify replaced is never linked
            "  AND NOT EXISTS (SELECT 1 FROM shipments s WHERE s.tenant_id = t.tenant_id " +
            "                    AND s.order_id = t.order_id AND s.tracking_number = t.tracking_number " +
            "                    AND s.provider = 'bosta' AND s.shipment_leg = 'forward')",
            String.class, tenantId, orderId);
        for (String tn : toLink) linkService.enqueueAfterCommit(tenantId, orderId, tn);
        return rows;
    }

    /** The order's Bosta tracking numbers whose fulfillment is already 'cancelled' (before this payload). */
    private Set<String> cancelledBosta(UUID tenantId, UUID orderId) {
        return new LinkedHashSet<>(jdbc.queryForList(
            "SELECT tracking_number FROM order_fulfillment_tracking WHERE tenant_id = ? AND order_id = ? " +
            "  AND carrier_class = 'bosta' AND lower(coalesce(fulfillment_status, '')) = 'cancelled'",
            String.class, tenantId, orderId));
    }

    /**
     * S1 (ClickUp 123ru7v34j5): a Bosta fulfillment that TURNED cancelled with this payload, whose number is a live
     * Bosta forward leg of the order (CancelledFulfillmentLegCheckJob.CANDIDATE_LEG_SQL) → one read-only Bosta check,
     * enqueued after commit. A row already cancelled before (a replayed webhook) never enqueues again.
     */
    private void checkNewlyCancelled(UUID tenantId, UUID orderId, Set<String> cancelledBefore) {
        if (cancelCheck == null) return;
        List<Map<String, Object>> legs = jdbc.queryForList(
            "SELECT s.id AS shipment_id, t.tracking_number, t.shopify_fulfillment_id FROM order_fulfillment_tracking t " +
            "JOIN shipments s ON s.tenant_id = t.tenant_id AND s.order_id = t.order_id AND s.tracking_number = t.tracking_number " +
            "WHERE t.tenant_id = ? AND t.order_id = ? AND t.carrier_class = 'bosta' " +
            "  AND lower(coalesce(t.fulfillment_status, '')) = 'cancelled' " +
            "  AND " + com.traceability.integrations.bosta.CancelledFulfillmentLegCheckJob.CANDIDATE_LEG_SQL,
            tenantId, orderId);
        for (Map<String, Object> l : legs) {
            if (cancelledBefore.contains((String) l.get("tracking_number"))) continue;
            cancelCheck.enqueueAfterCommit(tenantId, (UUID) l.get("shipment_id"), (String) l.get("shopify_fulfillment_id"));
        }
    }

    /**
     * Upsert only — no link job. Used by the catch-up, which runs the link decision itself.
     * @return the order id, or null when the order isn't in Traced
     */
    @Transactional
    public UUID upsertOnly(UUID storeId, String orderExternalId, JsonNode payload) {
        UUID tenantId = TenantContext.require();
        UUID orderId = orderId(tenantId, storeId, orderExternalId);
        if (orderId != null) {
            upsert(tenantId, orderId, payload, false);
            com.traceability.fulfillment.OrderCarrier.recompute(jdbc, tenantId, orderId);
        }
        return orderId;
    }

    /**
     * G3 — Shopify's fulfillment shipment_status (stored above, switched-on tenants only) → the order's generic
     * leg. Only 'delivered' moves anything (GenericLegTransitions.deliver, source 'shopify'); in_transit /
     * out_for_delivery / attempted_delivery / failure stay stored on order_fulfillment_tracking and are shown on
     * the order. A leg already delivered / returned is never touched (monotonic). Bosta legs never match.
     */
    private void applyShopifyDelivered(UUID tenantId, UUID orderId) {
        if (genericLegs == null) return;
        List<UUID> legs = jdbc.queryForList(
            // S3d: also the legs of the order's Shopify-native exchange shadows — their fulfillment (and its
            // shipment_status) is stored on this, the ORIGINAL, order.
            "SELECT s.id FROM shipments s " +
            "JOIN order_fulfillment_tracking t ON t.tenant_id = s.tenant_id AND t.order_id = ? " +
            "                                  AND t.shopify_fulfillment_id = s.shopify_fulfillment_id " +
            "WHERE s.tenant_id = ? AND (s.order_id = ? OR s.order_id IN (SELECT sx.order_id FROM shopify_exchange_shadows sx " +
            "                                 WHERE sx.tenant_id = ? AND sx.original_order_id = ?)) " +
            "  AND s.provider = 'generic' AND s.shipment_leg = 'forward' " +
            "  AND s.internal_state IN ('created', 'with_courier') " +
            "  AND t.shipment_status = 'delivered' AND coalesce(t.fulfillment_status, '') <> 'cancelled'",
            UUID.class, orderId, tenantId, orderId, tenantId, orderId);
        for (UUID leg : legs) {
            genericLegs.deliver(tenantId, leg, com.traceability.courier.GenericLegTransitions.SOURCE_SHOPIFY, null);
        }
    }

    private UUID orderId(UUID tenantId, UUID storeId, String orderExternalId) {
        List<UUID> ids = jdbc.queryForList(
            "SELECT id FROM orders WHERE tenant_id = ? AND store_id = ? AND external_id = ?",
            UUID.class, tenantId, storeId, orderExternalId);
        return ids.isEmpty() ? null : ids.get(0);   // null: not ingested (e.g. before the FR-18 cutoff)
    }

    /**
     * @param captureShipmentStatus V169: also store the fulfillment's Shopify shipment_status — only for a
     *     tenant switched on for generic couriers (stored only, nothing reads it in G1); NULL otherwise.
     */
    private int upsert(UUID tenantId, UUID orderId, JsonNode payload, boolean captureShipmentStatus) {
        JsonNode fulfillments = payload.path("fulfillments");
        if (!fulfillments.isArray() || fulfillments.isEmpty()) return 0;

        // tracking number → the fulfillment that carries it; a live fulfillment wins over a
        // cancelled one carrying the same number.
        Map<String, JsonNode> byTracking = new LinkedHashMap<>();
        for (JsonNode f : fulfillments) {
            for (String tn : trackingNumbers(f)) {
                JsonNode prev = byTracking.get(tn);
                if (prev == null || (isCancelled(prev) && !isCancelled(f))) byTracking.put(tn, f);
            }
        }

        int rows = 0;
        for (Map.Entry<String, JsonNode> e : byTracking.entrySet()) {
            JsonNode f = e.getValue();
            String company = text(f, "tracking_company");
            String url     = firstUrl(f);
            if (captureShipmentStatus) {
                rows += jdbc.update(
                    "INSERT INTO order_fulfillment_tracking " +
                    "    (tenant_id, order_id, tracking_number, carrier_raw, tracking_url, carrier_class, " +
                    "     shopify_fulfillment_id, fulfillment_status, shipment_status, fulfillment_updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz) " +
                    "ON CONFLICT (tenant_id, order_id, tracking_number) DO UPDATE SET " +
                    "    carrier_raw            = EXCLUDED.carrier_raw, " +
                    "    tracking_url           = EXCLUDED.tracking_url, " +
                    "    carrier_class          = EXCLUDED.carrier_class, " +
                    "    shopify_fulfillment_id = EXCLUDED.shopify_fulfillment_id, " +
                    "    fulfillment_status     = EXCLUDED.fulfillment_status, " +
                    "    shipment_status        = EXCLUDED.shipment_status, " +
                    UPSERT_TAIL,
                    tenantId, orderId, e.getKey(), company, url, carrierClass(company, url),
                    text(f, "id"), text(f, "status"), text(f, "shipment_status"), text(f, "updated_at"));
                continue;
            }
            rows += jdbc.update(
                "INSERT INTO order_fulfillment_tracking " +
                "    (tenant_id, order_id, tracking_number, carrier_raw, tracking_url, carrier_class, " +
                "     shopify_fulfillment_id, fulfillment_status, fulfillment_updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz) " +
                "ON CONFLICT (tenant_id, order_id, tracking_number) DO UPDATE SET " +
                "    carrier_raw            = EXCLUDED.carrier_raw, " +
                "    tracking_url           = EXCLUDED.tracking_url, " +
                "    carrier_class          = EXCLUDED.carrier_class, " +
                "    shopify_fulfillment_id = EXCLUDED.shopify_fulfillment_id, " +
                "    fulfillment_status     = EXCLUDED.fulfillment_status, " +
                UPSERT_TAIL,
                tenantId, orderId, e.getKey(), company, url, carrierClass(company, url),
                text(f, "id"), text(f, "status"), text(f, "updated_at"));
        }
        int removed = markRemoved(tenantId, orderId, fulfillments);
        log.debug("Fulfillment tracking: order {} — {} tracking row(s) upserted, {} removed", orderId, rows, removed);
        return rows;
    }

    /**
     * V200 — the end of both upserts: the number is on its fulfillment again (removed_at cleared), and the
     * fulfillment's Shopify updated_at is kept. A payload whose updated_at for the SAME fulfillment is older than
     * the one that last wrote the row changes nothing — a stale payload never rewrites or revives a number. With no
     * updated_at on either side, or another fulfillment, the row is written as before V200.
     */
    private static final String UPSERT_TAIL =
        "    removed_at             = NULL, " +
        "    fulfillment_updated_at = coalesce(EXCLUDED.fulfillment_updated_at, order_fulfillment_tracking.fulfillment_updated_at), " +
        "    last_seen_at           = now() " +
        // Null-safe on purpose: with an updated_at missing on either side the row is written (a bare comparison would
        // make the WHERE NULL and skip every pre-V200 row).
        "WHERE NOT coalesce(EXCLUDED.shopify_fulfillment_id IS NOT DISTINCT FROM order_fulfillment_tracking.shopify_fulfillment_id " +
        "                   AND EXCLUDED.fulfillment_updated_at < order_fulfillment_tracking.fulfillment_updated_at, false)";

    /**
     * V200 — a number that left its still-live fulfillment (Shopify replaced tracking_numbers[] — an edit — or
     * blanked it) gets removed_at; it is never deleted. Only rows of a fulfillment this payload carries as live, only
     * when the payload is at least as new as the row (fulfillment updated_at), and never a cancelled fulfillment's
     * rows (they keep fulfillment_status 'cancelled', as before). Nothing happens for a fulfillment whose numbers
     * didn't change. A number that comes back is cleared by the upsert itself.
     */
    private int markRemoved(UUID tenantId, UUID orderId, JsonNode fulfillments) {
        int removed = 0;
        for (JsonNode f : fulfillments) {
            String fid = text(f, "id");
            if (fid == null || isCancelled(f)) continue;
            String[] numbers = trackingNumbers(f).toArray(new String[0]);
            removed += jdbc.update(
                // The removing payload's updated_at is kept, so an older payload can't bring the number back.
                "UPDATE order_fulfillment_tracking SET removed_at = now(), " +
                "    fulfillment_updated_at = coalesce(?::timestamptz, fulfillment_updated_at) " +
                "WHERE tenant_id = ? AND order_id = ? AND shopify_fulfillment_id = ? " +
                "  AND removed_at IS NULL AND lower(coalesce(fulfillment_status, '')) <> 'cancelled' " +
                "  AND tracking_number <> ALL (?) " +
                "  AND (fulfillment_updated_at IS NULL OR ?::timestamptz IS NULL OR fulfillment_updated_at <= ?::timestamptz)",
                text(f, "updated_at"), tenantId, orderId, fid, numbers, text(f, "updated_at"), text(f, "updated_at"));
        }
        return removed;
    }

    public static String carrierClass(String company, String url) {
        String c = company == null ? "" : company.trim().toLowerCase(Locale.ROOT);
        String u = url == null ? "" : url.toLowerCase(Locale.ROOT);
        if (c.contains("bosta") || u.contains("bosta")) return "bosta";
        if (OTHER_KNOWN_CARRIERS.contains(c)) return "other_known";
        return "unknown";
    }

    /**
     * Tracking numbers from tracking_numbers[] and tracking_number, de-duplicated. Bosta numbers
     * are normalized (TrackingNumberNormalizer); every other carrier's are kept as sent, with
     * whitespace removed only ("WJ-12345" stays "WJ-12345").
     */
    static Set<String> trackingNumbers(JsonNode f) {
        boolean bosta = "bosta".equals(carrierClass(text(f, "tracking_company"), firstUrl(f)));
        Set<String> out = new LinkedHashSet<>();
        for (JsonNode n : f.path("tracking_numbers")) add(out, n.asText(null), bosta);
        add(out, text(f, "tracking_number"), bosta);
        return out;
    }

    /**
     * A Bosta tracking number in its bare form: TrackingNumberNormalizer (hub prefix stripped,
     * digits only); a value it can't reduce to digits keeps its non-space characters.
     */
    public static String bareTrackingNumber(String raw) {
        if (raw == null) return null;
        String n = TrackingNumberNormalizer.normalize(raw.replaceAll("\\s+", ""));
        if (n != null) return n;
        return withoutWhitespace(raw);
    }

    private static String withoutWhitespace(String raw) {
        if (raw == null) return null;
        String s = raw.replaceAll("\\s+", "");
        return s.isEmpty() ? null : s;
    }

    private static void add(Set<String> out, String raw, boolean bosta) {
        String b = bosta ? bareTrackingNumber(raw) : withoutWhitespace(raw);
        if (b != null) out.add(b);
    }

    private static boolean isCancelled(JsonNode f) {
        return "cancelled".equalsIgnoreCase(text(f, "status"));
    }

    private static String firstUrl(JsonNode f) {
        String u = text(f, "tracking_url");
        if (u != null) return u;
        for (JsonNode n : f.path("tracking_urls")) {
            String v = n.asText(null);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        if (v.isMissingNode() || v.isNull()) return null;
        String s = v.asText();
        return s.isBlank() ? null : s;
    }
}
