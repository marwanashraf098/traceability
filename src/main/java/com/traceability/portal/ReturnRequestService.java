package com.traceability.portal;

import com.traceability.courier.GenericLegTransitions;
import com.traceability.courier.GenericPortalReturns;
import com.traceability.courier.GenericReturnException;
import com.traceability.courier.GenericShipments;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

/**
 * Returns portal Step 4b — the merchant's side of customer return requests: list, detail,
 * approve, reject. Tenant-scoped by TenantContext (request filter) + RLS, with explicit
 * tenant_id filters as defence in depth. No pieces move here; a rejected request only
 * deactivates its items so those pieces are returnable again.
 *
 * Step 4d-1: after approval the lifecycle (leg linking, rest-not-coming, close, request
 * history) is {@link ReturnRequestLifecycle}'s; this service only exposes it.
 */
@Service
public class ReturnRequestService {

    static final int REASON_MAX = 300;
    private static final Set<String> STATUSES = Set.of(
        "requested", "approved", "rejected", "pickup_booked", "received", "refund_pending", "refunded", "cancelled",
        "closed", "exchanged");

    private final JdbcTemplate           jdbc;
    private final PickupAreaService      pickupAreas;
    private final PickupBookingScheduler bookingScheduler;
    private final ReturnRequestLifecycle requests;

    /** Without a scheduler (tests on an app_user connection): approving never enqueues a booking. */
    public ReturnRequestService(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ReturnRequestService(JdbcTemplate jdbc, PickupBookingScheduler bookingScheduler) {
        this.jdbc             = jdbc;
        // Same JdbcTemplate (not injected), so an app_user-constructed instance reads on it too.
        this.pickupAreas      = new PickupAreaService(jdbc);
        this.bookingScheduler = bookingScheduler;
        this.requests         = new ReturnRequestLifecycle(jdbc);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> list(String status, int page, int size) {
        UUID tenantId = TenantContext.require();
        if (status != null && !status.isBlank() && !STATUSES.contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown status");
        }
        String statusFilter = status == null || status.isBlank() ? null : status;
        List<Map<String, Object>> rows = jdbc.query(
            "SELECT rr.id, rr.reference, o.number AS order_number, o.customer_name, rr.status::text AS status, " +
            "       rr.created_at, rr.booking_status, rr.type, rr.exchange_kind, " +
            "       (SELECT COUNT(*) FROM return_request_items i WHERE i.request_id = rr.id) AS item_count, " +
            "       (SELECT array_agg(DISTINCT i.reason_code ORDER BY i.reason_code) " +
            "          FROM return_request_items i WHERE i.request_id = rr.id) AS reason_codes, " +
            // Step 4d-2 (R6): partly received, refunded total, close reason, overdue refund, unexpected item.
            "       (SELECT COUNT(*) FROM return_request_items i WHERE i.request_id = rr.id " +
            "          AND i.item_status IN ('arrived', 'done')) AS arrived_count, " +
            "       (SELECT COUNT(*) FROM return_request_items i WHERE i.request_id = rr.id " +
            "          AND i.item_status = 'awaiting') AS awaiting_count, " +
            "       rr.close_reason, " +
            "       COALESCE(NULLIF(o.raw->>'currency', ''), 'EGP') AS currency, " +
            "       (SELECT COALESCE(SUM(r.amount), 0) FROM return_refunds r WHERE r.request_id = rr.id AND r.kind = 'refund' " +
            "          AND NOT EXISTS (SELECT 1 FROM return_refunds v WHERE v.voids_refund_id = r.id AND v.kind = 'void')) AS refund_total, " +
            "       CASE WHEN " + ReturnRequestLifecycle.REFUND_OVERDUE_SQL +
            "             AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = rr.tenant_id " +
            "                 AND er.exception_type = 'refund_pending_overdue' " +
            "                 AND er.subject_key = " + ReturnRequestLifecycle.REFUND_OVERDUE_KEY_SQL + ") " +
            "            THEN floor(extract(epoch FROM now() - rr.refund_pending_at) / 86400)::int END AS refund_overdue_days, " +
            "       (rr.status::text IN ('approved', 'pickup_booked', 'received', 'refund_pending') AND EXISTS (" +
            "          SELECT 1 FROM return_request_events e WHERE e.request_id = rr.id " +
            "            AND e.event_type = 'unexpected_item_received')) AS unexpected_item " +
            "FROM return_requests rr JOIN orders o ON o.id = rr.order_id AND o.tenant_id = rr.tenant_id " +
            "JOIN tenants t ON t.id = rr.tenant_id " +
            "WHERE rr.tenant_id = ? AND (?::text IS NULL OR rr.status::text = ?) " +
            "ORDER BY rr.created_at DESC, rr.id DESC LIMIT ? OFFSET ?",
            (rs, i) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getObject("id", UUID.class).toString());
                row.put("reference", rs.getString("reference"));
                row.put("orderNumber", rs.getString("order_number"));
                row.put("customerName", rs.getString("customer_name"));
                row.put("itemCount", rs.getInt("item_count"));
                java.sql.Array codes = rs.getArray("reason_codes");
                row.put("reasonCodes", codes == null ? List.of() : Arrays.asList((String[]) codes.getArray()));
                row.put("status", rs.getString("status"));
                row.put("type", rs.getString("type"));
                // V248: a defect replacement (the same item again) — key present only then.
                if (ReplacementRule.KIND_REPLACEMENT.equals(rs.getString("exchange_kind"))) row.put("exchangeKind", ReplacementRule.KIND_REPLACEMENT);
                row.put("bookingStatus", rs.getString("booking_status"));
                row.put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
                row.put("arrivedCount", rs.getInt("arrived_count"));
                row.put("awaitingCount", rs.getInt("awaiting_count"));
                row.put("closeReason", rs.getString("close_reason"));
                row.put("currency", rs.getString("currency"));
                row.put("refundTotal", rs.getBigDecimal("refund_total").setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
                row.put("refundOverdueDays", rs.getObject("refund_overdue_days"));
                row.put("unexpectedItem", rs.getBoolean("unexpected_item"));
                return row;
            },
            tenantId, statusFilter, statusFilter, size, page * size);
        Integer total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM return_requests rr WHERE rr.tenant_id = ? AND (?::text IS NULL OR rr.status::text = ?)",
            Integer.class, tenantId, statusFilter, statusFilter);
        // Non-Bosta couriers G4a: a request the merchant books with their own courier carries its carrier
        // (the "Book with <carrier>" chip) — the key exists only on those rows.
        List<String> manualIds = rows.stream().filter(r -> MANUAL.equals(r.get("bookingStatus")))
            .map(r -> (String) r.get("id")).toList();
        if (!manualIds.isEmpty()) {
            Map<String, String> carriers = new HashMap<>();
            jdbc.query("SELECT id::text, manual_carrier_name FROM return_requests WHERE tenant_id = ? AND id = ANY (?::uuid[])",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> carriers.put(rs.getString(1), rs.getString(2)),
                tenantId, manualIds.toArray(new String[0]));
            for (Map<String, Object> r : rows) {
                if (MANUAL.equals(r.get("bookingStatus"))) r.put("manualCarrierName", carriers.get((String) r.get("id")));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", rows);
        result.put("total", total);
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> detail(UUID id) {
        UUID tenantId = TenantContext.require();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT rr.id, rr.reference, rr.order_id, o.number AS order_number, o.customer_name, " +
            "       rr.type, rr.exchange_kind, rr.status::text AS status, rr.customer_email, rr.customer_note, rr.created_at, " +
            "       rr.decided_at, rr.decided_by, u.name AS decided_by_name, rr.rejection_reason, rr.return_shipment_id, " +
            "       o.customer_phone, " +
            // Build B: the Bosta address first; Shopify's city only when the order has no address at all.
            "       COALESCE(o.address->>'city', CASE WHEN o.address IS NULL THEN o.shopify_address->>'city' END) AS address_city, " +
            "       o.address->>'zone' AS address_zone, " +
            "       rr.pickup_city_id, rr.pickup_city_name, rr.pickup_district_id, rr.pickup_district_name, " +
            "       rr.pickup_district_name_ar, rr.booking_status, rr.booking_error, rr.booking_failure_reason, rr.bosta_tracking_number, " +
            "       rr.booking_attempted_at, rr.booking_verified_at, " +
            "       rr.received_at, rr.refund_pending_at, rr.closed_at, rr.closed_by, cu.name AS closed_by_name, " +
            "       rr.close_reason, rr.close_note, rr.link_source, rr.refunded_at, ru.name AS refunded_by_name, " +
            "       rr.refund_fallback_ok, rr.pickup_address_source, rr.custom_first_line, rr.custom_second_line, " +
            "       rr.custom_building_number, rr.custom_floor, rr.custom_apartment, rr.pii_redacted_at, " +
            "       rr.refund_method, rr.refund_details_hint, rr.refund_details_purged_at, " +
            "       (rr.refund_details_encrypted IS NOT NULL) AS refund_details_held, " +
            "       (SELECT s.tracking_number FROM shipments s WHERE s.id = rr.return_shipment_id " +
            "          AND s.tenant_id = rr.tenant_id) AS return_tracking_number, " +
            // P4b: a portal pre-connect order's delivery time is its original Bosta delivery (V163).
            "       CASE WHEN o.origin = 'portal_pre_connect' THEN o.portal_delivered_at ELSE " +
            "       (SELECT s.delivered_at FROM shipments s " +
            "         WHERE s.order_id = rr.order_id AND s.tenant_id = rr.tenant_id " +
            "           AND s.shipment_leg = 'forward' AND s.delivered_at IS NOT NULL " +
            "         ORDER BY s.delivered_at DESC, s.id DESC LIMIT 1) END AS delivered_at, " +
            "       (o.origin = 'portal_pre_connect') AS ordered_before_traced " +
            "FROM return_requests rr " +
            "JOIN orders o ON o.id = rr.order_id AND o.tenant_id = rr.tenant_id " +
            "LEFT JOIN users u ON u.id = rr.decided_by " +
            "LEFT JOIN users cu ON cu.id = rr.closed_by " +
            "LEFT JOIN users ru ON ru.id = rr.refunded_by " +
            "WHERE rr.id = ? AND rr.tenant_id = ?",
            id, tenantId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Return request not found");
        Map<String, Object> r = rows.get(0);

        List<Map<String, Object>> items = jdbc.queryForList(
            "SELECT i.id, i.piece_id AS \"pieceId\", p.short_code AS \"shortCode\", i.variant_id AS \"variantId\", " +
            "       pr.title AS \"productTitle\", v.title AS \"variantTitle\", pr.image_url AS \"imageUrl\", " +
            "       i.reason_code AS \"reasonCode\", i.active, i.item_status AS \"itemStatus\", " +
            "       i.arrived_at AS \"arrivedAt\", i.done_at AS \"doneAt\", " +
            // Step 6a: an untracked item binds a unit of an order line instead of a piece.
            "       (i.piece_id IS NOT NULL) AS \"tracked\", i.order_item_id AS \"orderItemId\", " +
            "       i.unit_no AS \"unitNo\", i.arrived_condition AS \"arrivedCondition\", " +
            // Step 5b: the variant an exchange sends out instead.
            "       i.replacement_variant_id AS \"replacementVariantId\", rv.title AS \"replacementVariantTitle\", " +
            // 2026-11-13: a replacement from ANOTHER product (F3 / Lookup) — its own product, image and SKU (nulls
            // for a same-product swap, whose keys are then dropped below so its detail is unchanged).
            "       CASE WHEN rv.product_id <> v.product_id THEN rpr.title END AS \"replacementProductTitle\", " +
            "       CASE WHEN rv.product_id <> v.product_id THEN rpr.image_url END AS \"replacementImageUrl\", " +
            "       CASE WHEN rv.product_id <> v.product_id THEN rv.sku END AS \"replacementSku\", " +
            // Step 4d-2: the inspection outcome of the scan attributed to this item (latest).
            "       (SELECT si.disposition FROM return_session_items si WHERE si.request_item_id = i.id " +
            "          AND si.tenant_id = i.tenant_id ORDER BY si.scanned_at DESC, si.id DESC LIMIT 1) AS \"disposition\", " +
            "       (SELECT si.damage_reason FROM return_session_items si WHERE si.request_item_id = i.id " +
            "          AND si.tenant_id = i.tenant_id ORDER BY si.scanned_at DESC, si.id DESC LIMIT 1) AS \"damageReason\", " +
            // Q2: the item's piece was received through a scan on a paired phone (its return_received
            // event — attributed to this item — carries {"via":"phone"}).
            "       EXISTS (SELECT 1 FROM piece_events pe WHERE pe.tenant_id = i.tenant_id " +
            "          AND pe.event_type = 'return_received' AND pe.metadata->>'request_item_id' = i.id::text " +
            "          AND pe.metadata->>'via' = 'phone') AS \"viaPhone\" " +
            "FROM return_request_items i " +
            "LEFT JOIN pieces p ON p.id = i.piece_id " +
            "JOIN variants v  ON v.id = i.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "LEFT JOIN variants rv ON rv.id = i.replacement_variant_id AND rv.tenant_id = i.tenant_id " +
            "LEFT JOIN products rpr ON rpr.id = rv.product_id AND rpr.tenant_id = rv.tenant_id " +
            "WHERE i.request_id = ? AND i.tenant_id = ? " +
            "ORDER BY pr.title, v.title, COALESCE(p.created_at, i.created_at), i.unit_no NULLS FIRST, i.id",
            id, tenantId);

        // The replacement's own product keys exist only when it is another product (a same-product swap's
        // detail stays exactly as before); its image / SKU only when Traced has one.
        for (Map<String, Object> it : items) {
            if (it.get("replacementProductTitle") == null) {
                it.remove("replacementProductTitle");
                it.remove("replacementImageUrl");
                it.remove("replacementSku");
            } else {
                if (it.get("replacementImageUrl") == null) it.remove("replacementImageUrl");
                if (it.get("replacementSku") == null || it.get("replacementSku").toString().isBlank()) it.remove("replacementSku");
            }
        }

        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", r.get("id").toString());
        d.put("reference", r.get("reference"));
        d.put("orderId", r.get("order_id").toString());
        d.put("orderNumber", r.get("order_number"));
        d.put("customerName", r.get("customer_name"));
        d.put("type", r.get("type"));
        // V248: a defect replacement (the same item again) — key present only then.
        if (ReplacementRule.KIND_REPLACEMENT.equals(r.get("exchange_kind"))) d.put("exchangeKind", ReplacementRule.KIND_REPLACEMENT);
        d.put("status", r.get("status"));
        d.put("email", r.get("customer_email"));
        d.put("note", r.get("customer_note"));
        // GDPR: email, note and a typed pickup address were cleared after a privacy request.
        d.put("piiRedacted", r.get("pii_redacted_at") != null);
        // Step 4e-A (M2): phone, delivery date and pickup area for the merchant's drawer.
        d.put("customerPhone", r.get("customer_phone"));
        d.put("deliveredAt", r.get("delivered_at"));
        // P4b: fetched by the portal for a purchase made before the store connected — not in the
        // Orders list by design, so the drawer shows a badge instead of anything order-page-like.
        d.put("orderedBeforeTraced", Boolean.TRUE.equals(r.get("ordered_before_traced")));
        d.put("pickupCity", r.get("address_city"));
        d.put("pickupZone", r.get("address_zone"));
        // Step 4c-2: the pickup area snapshot (null when none was chosen — the drawer then
        // falls back to pickupCity / pickupZone from the order address above).
        d.put("pickupCityId", r.get("pickup_city_id"));
        d.put("pickupCityName", r.get("pickup_city_name"));
        d.put("pickupDistrictId", r.get("pickup_district_id"));
        d.put("pickupDistrictName", r.get("pickup_district_name"));
        d.put("pickupDistrictNameAr", r.get("pickup_district_name_ar"));
        // V117: 'order' (the delivery address) or 'custom' (the customer typed a different pickup
        // address — shown in full to the merchant; null fields once redacted).
        d.put("pickupAddressSource", r.get("pickup_address_source"));
        if ("custom".equals(r.get("pickup_address_source"))) {
            Map<String, Object> custom = new LinkedHashMap<>();
            custom.put("firstLine", r.get("custom_first_line"));
            custom.put("secondLine", r.get("custom_second_line"));
            custom.put("buildingNumber", r.get("custom_building_number"));
            custom.put("floor", r.get("custom_floor"));
            custom.put("apartment", r.get("custom_apartment"));
            custom.put("redacted", r.get("pii_redacted_at") != null);
            d.put("customAddress", custom);
        }
        // Step 4c-3: the Bosta return pickup booking.
        d.put("bookingStatus", r.get("booking_status"));
        d.put("bookingError", r.get("booking_error"));
        // 2026-11-07: present only when the last booking failed for a reason the drawer acts on (district_required).
        if (r.get("booking_failure_reason") != null) d.put("bookingFailureReason", r.get("booking_failure_reason"));
        d.put("bostaTrackingNumber", r.get("bosta_tracking_number"));
        d.put("bookingAttemptedAt", r.get("booking_attempted_at"));
        d.put("bookingVerifiedAt", r.get("booking_verified_at"));
        // Non-Bosta couriers G4a: the order went out with another courier — the merchant books the return with
        // them (booking 'manual'). The key exists only for such a request; a Bosta request's detail is unchanged.
        Map<String, Object> other = otherCourier(tenantId, id, (UUID) r.get("order_id"), (String) r.get("booking_status"));
        if (other != null) d.put("otherCourier", other);
        d.put("createdAt", r.get("created_at"));
        d.put("decidedAt", r.get("decided_at"));
        d.put("decidedBy", r.get("decided_by"));
        d.put("decidedByName", r.get("decided_by_name"));
        d.put("rejectionReason", r.get("rejection_reason"));
        d.put("returnShipmentId", r.get("return_shipment_id"));
        // Step 4d-1: lifecycle, close outcome, how the return leg was linked, history.
        d.put("linkSource", r.get("link_source"));
        d.put("receivedAt", r.get("received_at"));
        d.put("refundPendingAt", r.get("refund_pending_at"));
        d.put("closedAt", r.get("closed_at"));
        d.put("closedBy", r.get("closed_by"));
        d.put("closedByName", r.get("closed_by_name"));
        d.put("closeReason", r.get("close_reason"));
        d.put("closeNote", r.get("close_note"));
        // Merge exchange requests (2026-12-01) — keys present only when they apply (every other detail unchanged):
        // the request this one was merged into; the order's other requested requests (Approve together); another
        // exchange of the order already approved / booked.
        Map<String, Object> mergedInto = jdbc.queryForList(
            "SELECT m.id::text AS id, m.reference FROM return_requests rr JOIN return_requests m " +
            "  ON m.id = rr.merged_into_request_id AND m.tenant_id = rr.tenant_id WHERE rr.id = ? AND rr.tenant_id = ?",
            id, tenantId).stream().findFirst().orElse(null);
        if (mergedInto != null) d.put("mergedInto", mergedInto);
        List<String> mergedFrom = jdbc.queryForList(
            "SELECT reference FROM return_requests WHERE tenant_id = ? AND merged_into_request_id = ? ORDER BY created_at, id",
            String.class, tenantId, id);
        if (!mergedFrom.isEmpty()) d.put("mergedFrom", mergedFrom);
        RequestMerge.SameOrder same = new RequestMerge(jdbc).sameOrder(tenantId, List.of(id)).get(id);
        if (same != null && same.requests().size() >= 2) d.put("sameOrderRequests", same.toJson());
        if (same != null && same.bookedReference() != null) d.put("sameOrderBooked", same.bookedReference());
        // 2026-12-01 — an ENDED exchange (keys present only then): its replacement order still live (the close couldn't
        // cancel it — packed / shipped), and the Bosta waybill the merchant must cancel IN BOSTA (Traced never does).
        if ("exchange".equals(r.get("type")) && List.of("closed", "rejected", "cancelled").contains((String) r.get("status"))) {
            Map<String, Object> live = jdbc.queryForList(
                "SELECT o.id::text AS \"orderId\", o.number FROM merchant_orders o WHERE o.id IN (" +
                ExchangeReplacementClose.LIVE_REPLACEMENT_ORDERS_SQL.replace(" ORDER BY o.created_at, o.id", "") + ") AND NOT " + ExchangeReplacementClose.leftWarehouseSql("o.id") +
                " ORDER BY o.created_at, o.id LIMIT 1",
                tenantId, tenantId, id, tenantId, id).stream().findFirst().orElse(null);
            if (live != null) d.put("replacementToCancel", live);
            if (r.get("bosta_tracking_number") != null && !"merged".equals(r.get("close_reason"))
                    && !Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM shipments s WHERE s.tenant_id = ? AND s.tracking_number = ? " +
                        "  AND s.internal_state::text IN ('delivered', 'returned', 'terminated', 'cancelled'))",
                        Boolean.class, tenantId, r.get("bosta_tracking_number")))) {
                d.put("bostaWaybillToCancel", r.get("bosta_tracking_number"));
            }
        }
        // Step 5b: live stock of each replacement at render time (VariantStockService). R4 fix 1: plus the units this
        // request holds itself (held from submit) — the same add-back the approve re-check makes, so a held request is
        // never shown sold out (Approve hidden) for its own commitment.
        if (items.stream().anyMatch(it -> it.get("replacementVariantId") != null)) {
            com.traceability.inventory.VariantStockService stockService = new com.traceability.inventory.VariantStockService(jdbc);
            Map<UUID, com.traceability.inventory.VariantStockService.VariantStock> stock = stockService.computeAll();
            Map<UUID, Long> own = com.traceability.inventory.VariantStockService.heldByRequest(jdbc, tenantId, id);
            for (Map<String, Object> it : items) {
                Object rv = it.get("replacementVariantId");
                if (rv == null) continue;
                long available = stockService.forVariant(stock, (UUID) rv).available() + own.getOrDefault((UUID) rv, 0L);
                it.put("replacementAvailable", available);
                it.put("replacementInStock", available > 0);
            }
        }
        d.put("refundFallbackOk", Boolean.TRUE.equals(r.get("refund_fallback_ok")));
        // Returns portal fees F2: the frozen fee breakdown — present only when the request has amounts (a fee rule
        // was on at submit); absent otherwise, so every other request's detail is unchanged.
        new RequestAmounts(jdbc).forDetail(tenantId, id, (String) r.get("status")).ifPresent(am -> d.put("amounts", am));
        // P2: the customer's refund choice — method + hint + flags ONLY; the details themselves come
        // from GET /return-requests/{id}/refund-details.
        d.put("refundMethod", r.get("refund_method"));
        d.put("refundHint", r.get("refund_details_hint"));
        d.put("refundDetailsAvailable", Boolean.TRUE.equals(r.get("refund_details_held")));
        d.put("refundDetailsPurgedAt", r.get("refund_details_purged_at"));
        // P3: each item's photos — ids + dimensions only (bytes: GET …/photos/{photoId}); when they
        // were all removed (90-day retention / privacy request), when and why.
        Map<Object, List<Map<String, Object>>> photosByItem = new HashMap<>();
        for (Map<String, Object> p : new ReturnPhotos(jdbc).forRequest(tenantId, id)) {
            photosByItem.computeIfAbsent(p.get("item_id"), k -> new ArrayList<>()).add(p);
        }
        for (Map<String, Object> it : items) {
            List<Map<String, Object>> ps = photosByItem.getOrDefault(it.get("id"), List.of());
            List<Map<String, Object>> shown = new ArrayList<>();
            Map<String, Object> removed = null;
            for (Map<String, Object> p : ps) {
                if (Boolean.TRUE.equals(p.get("available"))) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", p.get("id").toString());
                    m.put("width", p.get("width"));
                    m.put("height", p.get("height"));
                    shown.add(m);
                } else if (p.get("redacted_at") != null) {
                    removed = new LinkedHashMap<>();
                    removed.put("at", p.get("redacted_at"));
                    removed.put("reason", p.get("redaction_reason"));
                }
            }
            it.put("photos", shown);
            it.put("photosRemoved", shown.isEmpty() ? removed : null);
        }
        d.put("items", items);
        d.put("events", requests.events(tenantId, id));
        // Step 4d-2: the same history newest first (R2 timeline), refunds, parcel, unexpected items.
        List<Map<String, Object>> history = new ArrayList<>(requests.events(tenantId, id));
        Collections.reverse(history);
        d.put("history", history);
        d.put("refunds", requests.refunds(tenantId, id));
        d.put("refundTotal", requests.refundTotal(tenantId, id).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
        d.put("currency", jdbc.queryForObject(
            "SELECT COALESCE(NULLIF(o.raw->>'currency', ''), 'EGP') FROM orders o WHERE o.id = ? AND o.tenant_id = ?",
            String.class, r.get("order_id"), tenantId));
        d.put("refundedAt", r.get("refunded_at"));
        d.put("refundedByName", r.get("refunded_by_name"));
        d.put("returnTrackingNumber", r.get("return_tracking_number"));
        d.put("unexpectedItems", jdbc.queryForList(
            "SELECT DISTINCT ON (p.id) p.id AS \"pieceId\", p.short_code AS \"shortCode\", pr.title AS \"productTitle\", " +
            "       v.title AS \"variantTitle\" " +
            "FROM return_request_events e " +
            "JOIN pieces p    ON p.id = e.metadata->>'piece_id' AND p.tenant_id = e.tenant_id " +
            "JOIN variants v  ON v.id = p.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE e.request_id = ? AND e.tenant_id = ? AND e.event_type = 'unexpected_item_received' " +
            "ORDER BY p.id, e.occurred_at", id, tenantId));
        // Defect replacement S5 (D2): the replacement's piece came back after it was delivered — the drawer's note.
        // Present only when it happened (every other request's keys are unchanged).
        List<Map<String, Object>> outgoingBack = jdbc.queryForList(
            "SELECT DISTINCT ON (p.id) p.id AS \"pieceId\", p.short_code AS \"shortCode\", pr.title AS \"productTitle\", " +
            "       v.title AS \"variantTitle\", e.occurred_at AS \"at\" " +
            "FROM return_request_events e " +
            "JOIN pieces p    ON p.id = e.metadata->>'piece_id' AND p.tenant_id = e.tenant_id " +
            "JOIN variants v  ON v.id = p.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE e.request_id = ? AND e.tenant_id = ? AND e.event_type = 'outgoing_piece_returned' " +
            "ORDER BY p.id, e.occurred_at", id, tenantId);
        if (!outgoingBack.isEmpty()) d.put("replacementCameBack", outgoingBack);
        d.put("linkableParcels", linkableParcels(tenantId, r));
        if ("exchange".equals(r.get("type"))) {
            d.put("exchange", exchangeProgress(tenantId, id));
            // Step 5c: "Book now" — approved, never booked, and approved before "Allow exchanges"
            // was (last) switched on, so the sweeper won't book it by itself.
            d.put("bookNowAvailable", Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT rr.status = 'approved' AND rr.booking_status IS NULL " +
                "   AND (t.portal_exchanges_since IS NULL OR rr.decided_at < t.portal_exchanges_since) " +
                "FROM return_requests rr JOIN tenants t ON t.id = rr.tenant_id WHERE rr.id = ? AND rr.tenant_id = ?",
                Boolean.class, id, tenantId)));
        }
        // Shopify-native returns S5a: present only for a listed tenant with the feature applying to this request.
        Map<String, Object> shopifySyncBlock = ShopifyReturnSyncService.detailBlock(jdbc, tenantId, id,
            shopifySyncRollout != null && shopifySyncRollout.listed(tenantId));
        if (shopifySyncBlock != null) d.put("shopifySync", shopifySyncBlock);
        return d;
    }

    /**
     * Step 5c (X5) — what the drawer derives the exchange's progress from: the Traced exchange
     * booked for this request (its internal replacement order and that order's forward leg).
     * Null until the exchange exists. Read-only; the stages themselves are derived in the UI.
     */
    private Map<String, Object> exchangeProgress(UUID tenantId, UUID requestId) {
        Map<String, Object> bosta = jdbc.queryForList(
            "SELECT e.tracking_number AS \"trackingNumber\", e.status AS \"exchangeStatus\", " +
            "       o.id AS \"orderId\", o.number AS \"orderNumber\", o.status::text AS \"orderStatus\", " +
            "       s.internal_state::text AS \"shipmentState\", s.delivered_at AS \"deliveredAt\", " +
            "       (SELECT MIN(h.occurred_at) FROM shipment_status_history h WHERE h.shipment_id = s.id " +
            "          AND h.internal_state = 'with_courier') AS \"withCourierAt\" " +
            "FROM exchanges e " +
            "LEFT JOIN orders o ON o.id = e.outbound_order_id AND o.tenant_id = e.tenant_id " +
            "LEFT JOIN LATERAL (SELECT id, internal_state, delivered_at FROM shipments " +
            "    WHERE order_id = o.id AND tenant_id = e.tenant_id AND shipment_leg = 'forward' " +
            "    ORDER BY created_at DESC, id DESC LIMIT 1) s ON true " +
            "WHERE e.tenant_id = ? AND e.return_request_id = ?", tenantId, requestId)
            .stream().findFirst().orElse(null);
        if (bosta != null) return bosta;
        // G4b: a generic exchange has no exchanges row — the same shape from the request's replacement order
        // (trackingNumber = its outbound waybill once entered; exchangeStatus null). Null until the replacement exists.
        return jdbc.queryForList(
            "SELECT s.tracking_number AS \"trackingNumber\", NULL::text AS \"exchangeStatus\", " +
            "       o.id AS \"orderId\", o.number AS \"orderNumber\", o.status::text AS \"orderStatus\", " +
            "       s.internal_state::text AS \"shipmentState\", s.delivered_at AS \"deliveredAt\", " +
            "       (SELECT MIN(h.occurred_at) FROM shipment_status_history h WHERE h.shipment_id = s.id " +
            "          AND h.internal_state = 'with_courier') AS \"withCourierAt\" " +
            "FROM return_requests rr " +
            "JOIN merchant_orders o ON o.id = rr.replacement_order_id AND o.tenant_id = rr.tenant_id " +
            "LEFT JOIN LATERAL (SELECT id, tracking_number, internal_state, delivered_at FROM shipments " +
            "    WHERE order_id = o.id AND tenant_id = rr.tenant_id AND shipment_leg = 'forward' " +
            "    ORDER BY created_at DESC, id DESC LIMIT 1) s ON true " +
            "WHERE rr.tenant_id = ? AND rr.id = ?", tenantId, requestId)
            .stream().findFirst().orElse(null);
    }

    /**
     * requested → approved. Anything else → 409 (unknown id → 404). Step 4c-3: when the tenant
     * books Bosta pickups, the booking job is enqueued only AFTER this transaction commits —
     * a rollback means no job.
     */
    @Transactional
    public void approve(UUID id, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        // Step 5b: an exchange is approved only while its replacement is in stock (re-checked
        // here, never trusted from the drawer). It books no Bosta pickup in this step.
        String type = jdbc.query("SELECT type FROM return_requests WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? rs.getString(1) : null, id, tenantId);
        if ("exchange".equals(type)) {
            approveExchange(id, tenantId, actorUserId);
            return;
        }
        int updated = jdbc.update(
            "UPDATE return_requests SET status = 'approved', decided_at = now(), decided_by = ? " +
            "WHERE id = ? AND tenant_id = ? AND status = 'requested'",
            actorUserId, id, tenantId);
        if (updated != 1) throw notRequested(id, tenantId);
        requests.event(tenantId, id, "approved", actorUserId, null);
        nudgeShopify(tenantId, id);
        // Non-Bosta couriers G4a: shipped with another courier → the merchant books it ('manual'); no job, ever.
        UUID orderId = jdbc.queryForObject("SELECT order_id FROM return_requests WHERE id = ? AND tenant_id = ?",
            UUID.class, id, tenantId);
        if (GenericPortalReturns.routeGeneric(jdbc, tenantId, orderId)) {
            markManual(jdbc, tenantId, id, orderId);
            return;
        }
        if (bookingScheduler != null && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT portal_pickup_booking FROM tenants WHERE id = ?", Boolean.class, tenantId))) {
            bookingScheduler.enqueueAfterCommit(id, tenantId);
        }
    }

    /**
     * Merge exchange requests S1 (2026-12-01) — approves {@code id} together with {@code requestIds} (the same order's
     * requested exchanges): RequestMerge folds them into the OLDEST (survivor updated first, the others closed as
     * 'merged'), then the survivor is approved through the normal exchange approval (stock re-checked for every unit;
     * one booking job after commit). One transaction: an out-of-stock replacement undoes the merge too.
     */
    @Transactional
    public Map<String, Object> approveTogether(UUID id, List<UUID> requestIds, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        List<UUID> ids = new java.util.ArrayList<>();
        ids.add(id);
        if (requestIds != null) for (UUID r : requestIds) if (r != null && !ids.contains(r)) ids.add(r);
        RequestMerge merge = new RequestMerge(jdbc);
        UUID survivor = merge.merge(tenantId, ids, actorUserId);
        // R4d: the survivor's held return (if it has one) is undone and a fresh return with every merged line is held.
        com.traceability.portal.ShopifyExchangeHoldService.holdAgain(jdbc, tenantId, survivor, "merge");
        approveExchange(survivor, tenantId, actorUserId);
        // R4: each merged request's own Shopify return (a held exchange) is undone and ended.
        for (UUID merged : jdbc.queryForList("SELECT id FROM return_requests WHERE tenant_id = ? AND merged_into_request_id = ?",
                UUID.class, tenantId, survivor)) {
            nudgeShopify(tenantId, merged);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requestId", survivor.toString());
        out.put("reference", jdbc.queryForObject("SELECT reference FROM return_requests WHERE id = ? AND tenant_id = ?",
            String.class, survivor, tenantId));
        out.put("mergedReferences", jdbc.queryForList(
            "SELECT reference FROM return_requests WHERE tenant_id = ? AND merged_into_request_id = ? ORDER BY created_at, id",
            String.class, tenantId, survivor));
        return out;
    }

    /** The confirm dialog of "Approve together": the order's requested requests, the merged amounts, or why not. */
    @Transactional(readOnly = true)
    public Map<String, Object> approveTogetherPreview(UUID id) {
        UUID tenantId = TenantContext.require();
        RequestMerge merge = new RequestMerge(jdbc);
        RequestMerge.SameOrder same = merge.sameOrder(tenantId, List.of(id)).get(id);
        if (same == null || same.requests().size() < 2) {
            Boolean exists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM return_requests WHERE id = ? AND tenant_id = ?)",
                Boolean.class, id, tenantId);
            if (!Boolean.TRUE.equals(exists)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Return request not found");
            throw RequestMergeException.of(RequestMergeException.TOO_FEW);
        }
        Map<String, Object> out = new LinkedHashMap<>(same.toJson());
        List<Map<String, Object>> reqs = new java.util.ArrayList<>();
        for (RequestMerge.Req r : same.requests()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id().toString());
            m.put("reference", r.reference());
            m.put("type", r.type());
            m.put("items", r.items());
            m.put("createdAt", r.createdAt().toInstant().toString());
            reqs.add(m);
        }
        out.put("requests", reqs);
        out.put("survivorReference", same.requests().get(0).reference());
        RequestMerge.Amounts a = same.blockedReason() == null || RequestMergeException.COD_LIMIT.equals(same.blockedReason())
            ? merge.mergedAmounts(tenantId, same.requests()) : null;
        if (a != null) {
            Map<String, Object> am = new LinkedHashMap<>();
            am.put("currency", PortalAmounts.CURRENCY);
            am.put("fee", PortalAmounts.plain(a.fee()));
            am.put("priceDifference", PortalAmounts.plain(a.priceDifference()));
            am.put("collect", PortalAmounts.plain(a.collect()));
            am.put("customerOwed", PortalAmounts.plain(a.customerOwed()));
            out.put("amounts", am);
        }
        return out;
    }

    /**
     * 2026-12-01 — an ENDED exchange whose replacement order was still live (it had been packed when the request closed —
     * alert closed_exchange_replacement_live): cancel it now, once it was unpacked. The one step
     * (ExchangeReplacementClose); still packed / handed over → 409 REPLACEMENT_LEFT, nothing changes.
     */
    @Transactional
    public void cancelReplacement(UUID id, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        String status = jdbc.query("SELECT status::text FROM return_requests WHERE id = ? AND tenant_id = ? FOR UPDATE",
            rs -> rs.next() ? rs.getString(1) : null, id, tenantId);
        if (status == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Return request not found");
        if (!List.of("closed", "rejected", "cancelled").contains(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only an ended request's replacement can be cancelled here.");
        }
        ExchangeReplacementClose.Result r = ExchangeReplacementClose.onRequestEnded(jdbc, tenantId, id, actorUserId);
        if (r.left() > 0) throw LookupExchangeException.replacementLeft();
    }

    public static final String REPLACEMENT_OUT_OF_STOCK = "REPLACEMENT_OUT_OF_STOCK";
    public static final String REPLACEMENT_NOT_ACTIVE = "REPLACEMENT_NOT_ACTIVE";

    private void approveExchange(UUID id, UUID tenantId, UUID actorUserId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT rr.status::text AS status, i.replacement_variant_id FROM return_requests rr " +
            "JOIN return_request_items i ON i.request_id = rr.id AND i.tenant_id = rr.tenant_id " +
            "WHERE rr.id = ? AND rr.tenant_id = ? FOR UPDATE OF rr", id, tenantId);
        if (rows.isEmpty() || !"requested".equals(rows.get(0).get("status"))) throw notRequested(id, tenantId);
        // Non-Bosta couriers G4b: an order shipped with another courier is exchanged with that courier (never a Bosta
        // type 30) — only while the store accepts returns for other couriers (G4a's switch), like the portal itself.
        UUID orderId = jdbc.queryForObject("SELECT order_id FROM return_requests WHERE id = ? AND tenant_id = ?",
            UUID.class, id, tenantId);
        boolean genericOrder = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT " + GenericShipments.newestForwardIsGenericSql("?"), Boolean.class, orderId));
        if (genericOrder && !GenericPortalReturns.routeGeneric(jdbc, tenantId, orderId)) {
            throw GenericReturnException.exchangeSwitchOff();
        }
        // 2026-12-01: every item's replacement (one before merge-exchange S1 / S2).
        List<UUID> replacements = new java.util.ArrayList<>();
        for (Map<String, Object> row : rows) replacements.add((UUID) row.get("replacement_variant_id"));
        // The product may have been archived / set to draft in Shopify since the customer asked.
        for (UUID replacement : replacements) {
            if (replacement != null && !replacementProductActive(replacement, tenantId)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, REPLACEMENT_NOT_ACTIVE
                    + ": the replacement's product is no longer active in Shopify, so it can't be sent.");
            }
        }
        com.traceability.portal.ShopifyExchangeHoldService.lockVariants(jdbc, tenantId, replacements);
        if (!replacementsInStock(jdbc, replacements, tenantId, id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                REPLACEMENT_OUT_OF_STOCK + ": the replacement is out of stock.");
        }
        jdbc.update(
            "UPDATE return_requests SET status = 'approved', decided_at = now(), decided_by = ? " +
            "WHERE id = ? AND tenant_id = ? AND status = 'requested'", actorUserId, id, tenantId);
        requests.event(tenantId, id, "approved", actorUserId, ReturnRequestLifecycle.meta("type", "exchange"));
        // R4d: approved after Traced released the hold (auto-release) — stock was just re-checked, so the exchange is
        // held again in Shopify with a fresh return once the released one is ended.
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT shopify_exchange_hold AND shopify_hold_released_at IS NOT NULL " +
                "FROM return_requests WHERE id = ? AND tenant_id = ?", Boolean.class, id, tenantId))) {
            com.traceability.portal.ShopifyExchangeHoldService.holdAgain(jdbc, tenantId, id, "approved_after_release");
        }
        nudgeShopify(tenantId, id);   // S5b: the item coming back becomes a Shopify return (return only, no exchange line)
        // G4b: the replacement order now (internal:exchange:rr:<id>, named by replacement_order_id), booking 'manual'
        // — the merchant books the exchange with their courier; nothing is enqueued.
        if (genericOrder) {
            com.traceability.courier.GenericExchanges.attachGenericForRequest(jdbc, tenantId, id);
            markManual(jdbc, tenantId, id, orderId);
            return;
        }
        // Step 5c: book the Bosta exchange only AFTER this approval commits (a rollback → no job),
        // when the tenant books pickups and allows exchanges.
        if (bookingScheduler != null && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT portal_pickup_booking AND portal_exchanges_enabled FROM tenants WHERE id = ?", Boolean.class, tenantId))) {
            bookingScheduler.enqueueAfterCommit(id, tenantId);
        }
    }

    /**
     * Merge exchange requests (2026-12-01) — every replacement is in stock for as many units as are sent of it
     * (VariantStockService, the one stock derivation). False for an empty list or any null replacement. One item:
     * exactly the old check (available &gt; 0).
     */
    public static boolean replacementsInStock(JdbcTemplate jdbc, List<UUID> replacements) {
        return replacementsInStock(jdbc, replacements, null, null);
    }

    /**
     * R4 — the same check for a request that may already hold its replacements (committed from submit): its own held
     * units are added back, so a held request is never refused for the stock it holds itself.
     */
    public static boolean replacementsInStock(JdbcTemplate jdbc, List<UUID> replacements, UUID tenantId, UUID ownRequestId) {
        if (replacements == null || replacements.isEmpty() || replacements.contains(null)) return false;
        Map<UUID, Long> own = tenantId == null ? Map.of()
            : com.traceability.inventory.VariantStockService.heldByRequest(jdbc, tenantId, ownRequestId);
        Map<UUID, Integer> needed = new java.util.LinkedHashMap<>();
        for (UUID r : replacements) needed.merge(r, 1, Integer::sum);
        com.traceability.inventory.VariantStockService stock = new com.traceability.inventory.VariantStockService(jdbc);
        Map<UUID, com.traceability.inventory.VariantStockService.VariantStock> all = stock.computeAll();
        for (Map.Entry<UUID, Integer> e : needed.entrySet()) {
            if (stock.forVariant(all, e.getKey()).available() + own.getOrDefault(e.getKey(), 0L) < e.getValue()) return false;
        }
        return true;
    }

    /** True when the replacement variant's product is 'active' (draft / archived / unlisted aren't). */
    static boolean replacementProductActive(JdbcTemplate jdbc, UUID variantId, UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM variants v JOIN products p ON p.id = v.product_id AND p.tenant_id = v.tenant_id " +
            "               WHERE v.id = ? AND v.tenant_id = ? AND p.status = 'active')",
            Boolean.class, variantId, tenantId));
    }

    private boolean replacementProductActive(UUID variantId, UUID tenantId) {
        return replacementProductActive(jdbc, variantId, tenantId);
    }

    /**
     * Step 5b (X6) — the replacement sold out and the customer agreed to a refund instead:
     * the exchange becomes a refund (replacement cleared), then is approved like any refund.
     * Only a requested exchange with refund_fallback_ok. Events for both steps.
     */
    @Transactional
    public void switchToRefundAndApprove(UUID id, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        Map<String, Object> rr = jdbc.queryForList(
            "SELECT status::text AS status, type, refund_fallback_ok FROM return_requests " +
            "WHERE id = ? AND tenant_id = ? FOR UPDATE", id, tenantId).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Return request not found"));
        if (!"requested".equals(rr.get("status")) || !"exchange".equals(rr.get("type"))
                || !Boolean.TRUE.equals(rr.get("refund_fallback_ok"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Only a requested exchange whose customer agreed to a refund can be switched.");
        }
        // V248: a replacement switched to a refund is a plain refund (the CHECK: only an exchange is a replacement).
        jdbc.update("UPDATE return_requests SET type = 'refund', exchange_kind = 'swap' WHERE id = ? AND tenant_id = ?", id, tenantId);
        jdbc.update("UPDATE return_request_items SET replacement_variant_id = NULL WHERE request_id = ? AND tenant_id = ?",
            id, tenantId);
        requests.event(tenantId, id, "switched_to_refund", actorUserId, null);
        // F3: frozen exchange amounts are recalculated as a refund (still 'requested' — before the approval below).
        new RequestAmounts(jdbc).recalculateAsRefund(tenantId, id, actorUserId);
        approve(id, actorUserId);
    }

    /**
     * requested → rejected with a reason (required, ≤ 300). Deactivates the request's items in
     * the same transaction, so those pieces are returnable again (lookup counts them).
     */
    @Transactional
    public void reject(UUID id, String reason, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        String r = reason == null ? null : reason.trim();
        if (r == null || r.isEmpty() || r.length() > REASON_MAX) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "A rejection reason is required (at most " + REASON_MAX + " characters).");
        }
        int updated = jdbc.update(
            "UPDATE return_requests SET status = 'rejected', decided_at = now(), decided_by = ?, rejection_reason = ? " +
            "WHERE id = ? AND tenant_id = ? AND status = 'requested'",
            actorUserId, r, id, tenantId);
        if (updated != 1) throw notRequested(id, tenantId);
        // 4d-1: items → not_coming (active false — V108 keeps the two in step).
        requests.releaseAllOnReject(tenantId, id);
        requests.event(tenantId, id, "rejected", actorUserId, ReturnRequestLifecycle.meta("reason", r));
        nudgeShopify(tenantId, id);   // R4: a held exchange is undone in Shopify (refundCreate CANCEL, then returnCancel)
    }

    // ── Step 4d-1: lifecycle actions (owner / manager) ───────────────────────

    // ── Non-Bosta couriers G4a: the merchant books the return with their own courier ────────────

    /** booking_status for a request on an order shipped with another courier (V177). */
    public static final String MANUAL = "manual";

    /**
     * An approved request on a generic order (routeGeneric): booking 'manual', the carrier defaulting to the
     * one the order went out with. Only from no booking yet; nothing is enqueued — every Bosta path skips
     * 'manual' (sweeper / Book now want NULL, retry 'failed', confirm / not-booked 'failed_ambiguous').
     */
    static void markManual(JdbcTemplate jdbc, UUID tenantId, UUID requestId, UUID orderId) {
        jdbc.update(
            "UPDATE return_requests SET booking_status = 'manual', " +
            "    manual_carrier_name = COALESCE(manual_carrier_name, ?) " +
            "WHERE id = ? AND tenant_id = ? AND booking_status IS NULL",
            GenericPortalReturns.forwardCarrier(jdbc, tenantId, orderId), requestId, tenantId);
    }

    /** The drawer's otherCourier block, or null for a request on a Bosta order. */
    private Map<String, Object> otherCourier(UUID tenantId, UUID requestId, UUID orderId, String bookingStatus) {
        if (!MANUAL.equals(bookingStatus) && !Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT " + GenericShipments.newestForwardIsGenericSql("?"), Boolean.class, orderId))) {
            return null;
        }
        Map<String, Object> row = jdbc.queryForMap(
            "SELECT rr.manual_carrier_name, o.customer_name, o.customer_phone, o.pii_redacted_at, " +
            "       o.address->>'firstLine' AS a_first, o.address->>'city' AS a_city, o.address->>'zone' AS a_zone, " +
            "       o.shopify_address->>'address1' AS s_first, o.shopify_address->>'address2' AS s_second, " +
            "       o.shopify_address->>'city' AS s_city, o.shopify_address->>'province' AS s_province " +
            "FROM return_requests rr JOIN merchant_orders o ON o.id = rr.order_id AND o.tenant_id = rr.tenant_id " +
            "WHERE rr.id = ? AND rr.tenant_id = ?", requestId, tenantId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("forwardCarrierName", GenericPortalReturns.forwardCarrier(jdbc, tenantId, orderId));
        m.put("carrierName", row.get("manual_carrier_name"));
        // Where the courier collects: the customer and the address the order was delivered to (Bosta's address
        // first, as everywhere; else Shopify's shipping address). Owner / manager screen only.
        Map<String, Object> pickup = new LinkedHashMap<>();
        boolean redacted = row.get("pii_redacted_at") != null;
        pickup.put("name", redacted ? null : row.get("customer_name"));
        pickup.put("phone", redacted ? null : row.get("customer_phone"));
        boolean bosta = row.get("a_first") != null || row.get("a_city") != null;
        List<String> lines = new ArrayList<>();
        for (Object v : bosta ? List.of(nz(row.get("a_first")), nz(row.get("a_zone")), nz(row.get("a_city")))
                              : List.of(nz(row.get("s_first")), nz(row.get("s_second")), nz(row.get("s_city")), nz(row.get("s_province")))) {
            if (!redacted && !((String) v).isBlank()) lines.add((String) v);
        }
        pickup.put("addressLines", lines);
        m.put("pickup", pickup);
        // G4b: a generic exchange — the replacement the merchant ships (its outbound waybill once entered).
        Map<String, Object> rep = jdbc.queryForList(
            "SELECT o.id AS \"orderId\", o.number AS \"orderNumber\", s.tracking_number AS \"outboundTrackingNumber\", " +
            "       s.internal_state::text AS \"outboundState\" " +
            "FROM return_requests rr JOIN merchant_orders o ON o.id = rr.replacement_order_id AND o.tenant_id = rr.tenant_id " +
            "LEFT JOIN LATERAL (SELECT tracking_number, internal_state FROM shipments WHERE order_id = o.id " +
            "    AND tenant_id = rr.tenant_id AND shipment_leg = 'forward' ORDER BY created_at DESC, id DESC LIMIT 1) s ON true " +
            "WHERE rr.id = ? AND rr.tenant_id = ?", requestId, tenantId).stream().findFirst().orElse(null);
        if (rep != null) {
            // C2: a Lookup exchange — its reserved piece, whether it left, and whether it can still be cancelled.
            // The key exists only for an origin 'lookup' request; every other drawer is unchanged.
            Map<String, Object> lookup = LookupExchangeService.drawerBlock(jdbc, tenantId, requestId);
            if (lookup != null) {
                rep = new LinkedHashMap<>(rep);
                rep.put("lookupExchange", lookup);
            }
            m.put("replacement", rep);
        }
        return m;
    }

    private static String nz(Object v) { return v == null ? "" : v.toString(); }

    public record ManualCourierResult(String outcome, String carrierName, String trackingNumber, UUID returnShipmentId,
                                      String outboundTrackingNumber) {}

    /**
     * POST /return-requests/{id}/manual-courier {carrier, trackingNumber?, outboundTrackingNumber?} — owner / manager.
     * Only a request whose booking is 'manual'. The carrier defaults to the order's own.
     *
     * Refund (G4a): only while approved and holding no return leg. With a tracking number: the ONE generic-leg
     * writer creates the return leg (source 'portal_request'), the request holds it (return_shipment_id,
     * link_source 'merchant_entered'), events leg_linked + pickup_booked, status pickup_booked. Without one: the
     * carrier is recorded, the request stays approved.
     *
     * Exchange (G4b): while approved or pickup_booked. outboundTrackingNumber (required to ship, once) → the
     * replacement's generic forward leg (source 'merchant_entered') → the replacement becomes pickable; status
     * pickup_booked. trackingNumber (optional, once) → the old item's return leg as for a refund; it must differ
     * from the replacement's outbound waybill (SAME_AS_OUTBOUND). Both may come in one call (all or nothing).
     *
     * Never writes bosta_tracking_number. A number equal to the order's own waybill, or one another shipment holds
     * → 409, nothing changed.
     */
    @Transactional
    public ManualCourierResult manualCourier(UUID id, String carrierRaw, String trackingRaw, String outboundRaw,
                                             UUID actorUserId, GenericLegTransitions legs) {
        UUID tenantId = TenantContext.require();
        Map<String, Object> rr = jdbc.queryForList(
            "SELECT status::text AS status, booking_status, order_id, return_shipment_id, manual_carrier_name, type, " +
            "       replacement_order_id, origin " +
            "FROM return_requests WHERE id = ? AND tenant_id = ? FOR UPDATE", id, tenantId)
            .stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Return request not found"));
        if (!MANUAL.equals(rr.get("booking_status"))) {
            throw GenericReturnException.notManual();
        }
        boolean exchange = "exchange".equals(rr.get("type"));
        String outbound = outboundRaw == null || outboundRaw.isBlank() ? null : outboundRaw.strip();
        if (outbound != null && !exchange) throw GenericReturnException.notAnExchange();
        String status = (String) rr.get("status");
        // C2 (approved 2026-10-28): a LOOKUP exchange whose old item already came back ('exchanged') can still get
        // the replacement's outbound waybill while the replacement hasn't left — only that, nothing else. Portal
        // requests are unchanged.
        boolean lookup = LookupExchangeService.ORIGIN_LOOKUP.equals(rr.get("origin"));
        boolean lateOutbound = lookup && exchange && "exchanged".equals(status) && outbound != null
            && (trackingRaw == null || trackingRaw.isBlank());
        if (exchange ? !("approved".equals(status) || "pickup_booked".equals(status) || lateOutbound)
                     : (!"approved".equals(status) || rr.get("return_shipment_id") != null)) {
            throw GenericReturnException.alreadyBooked();
        }
        UUID orderId = (UUID) rr.get("order_id");
        String carrier = carrierRaw == null || carrierRaw.isBlank() ? null : carrierRaw.strip();
        if (carrier == null) carrier = (String) rr.get("manual_carrier_name");
        if (carrier == null) carrier = GenericPortalReturns.forwardCarrier(jdbc, tenantId, orderId);
        if (carrier == null || carrier.length() > 80) {
            throw GenericReturnException.carrierRequired();
        }
        String tracking = trackingRaw == null || trackingRaw.isBlank() ? null : trackingRaw.strip();
        if ((tracking != null && tracking.length() > 100) || (outbound != null && outbound.length() > 100)) {
            throw GenericReturnException.trackingInvalid();
        }
        if (tracking == null && outbound == null) {
            jdbc.update("UPDATE return_requests SET manual_carrier_name = ? WHERE id = ? AND tenant_id = ?", carrier, id, tenantId);
            requests.event(tenantId, id, "courier_chosen", actorUserId, ReturnRequestLifecycle.meta("carrier", carrier));
            return new ManualCourierResult("CARRIER_SET", carrier, null, null, null);
        }
        if (exchange && tracking != null && rr.get("return_shipment_id") != null) throw GenericReturnException.alreadyBooked();

        // G4b: the old item's return waybill must never be the replacement's outbound one (entered now or before).
        UUID replacementOrder = (UUID) rr.get("replacement_order_id");
        if (exchange && tracking != null) {
            String returnKey = com.traceability.courier.GenericTrackingKey.of(tracking);
            String outboundKey = outbound != null ? com.traceability.courier.GenericTrackingKey.of(outbound)
                : replacementOrder == null ? null : jdbc.queryForList(
                    "SELECT tracking_key FROM shipments WHERE tenant_id = ? AND order_id = ? AND provider = 'generic' " +
                    "  AND shipment_leg = 'forward' AND internal_state NOT IN ('terminated', 'cancelled') " +
                    "ORDER BY created_at DESC, id DESC LIMIT 1", String.class, tenantId, replacementOrder)
                    .stream().findFirst().orElse(null);
            if (returnKey != null && returnKey.equals(outboundKey)) throw GenericReturnException.sameAsOutbound();
        }

        String outboundTn = null;
        if (outbound != null) {
            if (replacementOrder == null) throw GenericReturnException.notAnExchange();
            GenericLegTransitions.ForwardLeg fwd = legs.createReplacementForwardLeg(tenantId, replacementOrder, carrier, outbound);
            switch (fwd.outcome()) {
                case NO_KEY -> throw GenericReturnException.trackingInvalid();
                case ALREADY_HAS_LEG -> throw GenericReturnException.outboundAlreadySet();
                case KEY_TAKEN -> throw GenericReturnException.trackingTaken();
                case CREATED -> { }
            }
            outboundTn = fwd.trackingNumber();
            jdbc.update("UPDATE return_requests SET manual_carrier_name = ?, " +
                "    status = CASE WHEN status = 'approved' THEN 'pickup_booked'::return_request_status ELSE status END " +
                "WHERE id = ? AND tenant_id = ?", carrier, id, tenantId);
            requests.event(tenantId, id, "replacement_booked", actorUserId, ReturnRequestLifecycle.meta("source", "merchant_entered",
                "shipment_id", fwd.shipmentId().toString(), "tracking_number", outboundTn, "carrier", carrier));
            if (!lateOutbound) {
                requests.event(tenantId, id, "pickup_booked", actorUserId, ReturnRequestLifecycle.meta("source", "merchant_entered",
                    "tracking_number", outboundTn, "carrier", carrier));
            }
            // C2: a Lookup exchange's replacement is in the merchant's hand — with the courier now (one transaction:
            // a replacement that isn't reserved any more rolls the waybill back).
            if (lookup) {
                List<String> left = legs.dispatchLookupReplacement(tenantId, fwd.shipmentId(), actorUserId);
                if (left.isEmpty()) throw LookupExchangeException.replacementNotReserved();
                requests.event(tenantId, id, "replacement_dispatched", actorUserId, ReturnRequestLifecycle.meta(
                    "source", "lookup", "shipment_id", fwd.shipmentId().toString(), "pieces", left.size()));
            }
        }

        if (tracking == null) {
            return new ManualCourierResult("OUTBOUND_CREATED", carrier, null, null, outboundTn);
        }
        GenericLegTransitions.ReturnLeg leg = legs.createPortalReturnLeg(tenantId, orderId, carrier, tracking);
        switch (leg.outcome()) {
            case NO_KEY -> throw GenericReturnException.trackingInvalid();
            case SAME_AS_FORWARD -> throw GenericReturnException.sameAsOrderWaybill();
            case KEY_TAKEN -> throw GenericReturnException.trackingTaken();
            case CREATED -> { }
        }
        if (exchange) {
            jdbc.update("UPDATE return_requests SET manual_carrier_name = ?, return_shipment_id = ?, link_source = 'merchant_entered' " +
                "WHERE id = ? AND tenant_id = ? AND return_shipment_id IS NULL", carrier, leg.shipmentId(), id, tenantId);
            requests.event(tenantId, id, "leg_linked", actorUserId, ReturnRequestLifecycle.meta("source", "merchant_entered",
                "shipment_id", leg.shipmentId().toString(), "tracking_number", leg.trackingNumber(), "carrier", carrier));
            return new ManualCourierResult(outboundTn != null ? "LEGS_CREATED" : "LEG_CREATED", carrier,
                leg.trackingNumber(), leg.shipmentId(), outboundTn);
        }
        jdbc.update(
            "UPDATE return_requests SET manual_carrier_name = ?, return_shipment_id = ?, link_source = 'merchant_entered', " +
            "    status = 'pickup_booked' WHERE id = ? AND tenant_id = ? AND status = 'approved' AND return_shipment_id IS NULL",
            carrier, leg.shipmentId(), id, tenantId);
        requests.event(tenantId, id, "leg_linked", actorUserId, ReturnRequestLifecycle.meta("source", "merchant_entered",
            "shipment_id", leg.shipmentId().toString(), "tracking_number", leg.trackingNumber(), "carrier", carrier));
        requests.event(tenantId, id, "pickup_booked", actorUserId, ReturnRequestLifecycle.meta("source", "merchant_entered",
            "tracking_number", leg.trackingNumber(), "carrier", carrier));
        return new ManualCourierResult("LEG_CREATED", carrier, leg.trackingNumber(), leg.shipmentId(), null);
    }

    /** POST /return-requests/{id}/link-leg {shipmentId}. */
    @Transactional
    public void linkLeg(UUID id, UUID shipmentId, UUID actorUserId) {
        requests.linkLegByMerchant(TenantContext.require(), id, shipmentId, actorUserId);
    }

    /** POST /return-requests/{id}/rest-not-coming. */
    @Transactional
    public void restNotComing(UUID id, UUID actorUserId) {
        requests.restNotComing(TenantContext.require(), id, actorUserId);
        nudgeShopify(TenantContext.require(), id);
    }

    /**
     * Step 4d-2 (R5): courier-return legs of this request's order that no request holds, each
     * with the open requests on the order that could take it — only while this request is open
     * and holds no leg itself. Empty otherwise.
     */
    private List<Map<String, Object>> linkableParcels(UUID tenantId, Map<String, Object> r) {
        if (r.get("return_shipment_id") != null
                || !ReturnRequestLifecycle.OPEN_STATUSES.contains((String) r.get("status"))) {
            return List.of();
        }
        UUID orderId = (UUID) r.get("order_id");
        List<Map<String, Object>> legs = jdbc.queryForList(
            "SELECT s.id AS \"shipmentId\", s.tracking_number AS \"trackingNumber\", " +
            "       (s.raw #>> '{returnSpecs,packageDetails,itemsCount}')::int AS \"itemsCount\", " +
            "       s.raw #>> '{returnSpecs,packageDetails,description}' AS \"description\", " +
            "       s.raw #>> '{returnSpecs,packageDetails,descriptionAr}' AS \"descriptionAr\" " +
            "FROM shipments s WHERE s.tenant_id = ? AND s.order_id = ? AND s.shipment_leg = 'return' " +
            "  AND s.internal_state NOT IN ('terminated', 'cancelled') " +
            "  AND NOT EXISTS (SELECT 1 FROM return_requests h WHERE h.tenant_id = s.tenant_id AND h.return_shipment_id = s.id) " +
            "ORDER BY s.created_at DESC, s.id DESC", tenantId, orderId);
        if (legs.isEmpty()) return legs;
        List<Map<String, Object>> candidates = jdbc.queryForList(
            "SELECT rr.id::text AS \"id\", rr.reference AS \"reference\", rr.decided_at AS \"decidedAt\", " +
            "       (SELECT COUNT(*) FROM return_request_items i WHERE i.request_id = rr.id " +
            "          AND i.item_status <> 'not_coming') AS \"itemCount\", " +
            "       (SELECT string_agg(pr.title || COALESCE(' · ' || v.title, ''), ', ' ORDER BY pr.title, v.title) " +
            "          FROM return_request_items i JOIN variants v ON v.id = i.variant_id " +
            "          JOIN products pr ON pr.id = v.product_id " +
            "         WHERE i.request_id = rr.id AND i.item_status <> 'not_coming') AS \"itemSummary\" " +
            "FROM return_requests rr WHERE rr.tenant_id = ? AND rr.order_id = ? " +
            "  AND rr.status::text IN ('approved', 'pickup_booked', 'received') AND rr.return_shipment_id IS NULL " +
            "ORDER BY rr.created_at, rr.id", tenantId, orderId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> leg : legs) {
            Map<String, Object> m = new LinkedHashMap<>(leg);
            m.put("shipmentId", leg.get("shipmentId").toString());
            m.put("candidates", candidates);
            out.add(m);
        }
        return out;
    }

    // ── Step 6a: untracked items — "Arrived" from the drawer (owner / manager) ──

    /** POST /return-requests/{id}/items/{itemId}/arrived {condition}. */
    @Transactional
    public void itemArrived(UUID id, UUID itemId, String condition, UUID actorUserId) {
        requests.arrivedUntracked(TenantContext.require(), id, itemId, condition, actorUserId, null);
        nudgeShopify(TenantContext.require(), id);
    }

    /** POST /return-requests/{id}/items/{itemId}/arrived/undo. */
    @Transactional
    public void undoItemArrived(UUID id, UUID itemId, UUID actorUserId) {
        requests.undoArrivedUntracked(TenantContext.require(), id, itemId, actorUserId, null);
        nudgeShopify(TenantContext.require(), id);
    }

    // ── Step 4d-2: refunds (owner / manager) ─────────────────────────────────

    /** POST /return-requests/{id}/refunds. Returns the new refund's id. */
    @Transactional
    public UUID recordRefund(UUID id, String method, java.math.BigDecimal amount, java.time.LocalDate refundedOn,
                             String reference, String note, UUID actorUserId) {
        UUID refundId = requests.recordRefund(TenantContext.require(), id, method, amount, refundedOn, reference, note, actorUserId);
        nudgeShopify(TenantContext.require(), id);   // R3: an owed exchange already 'exchanged' records it in Shopify now
        return refundId;
    }

    /** POST /return-requests/{id}/refunds/{refundId}/void. */
    @Transactional
    public void voidRefund(UUID id, UUID refundId, String note, UUID actorUserId) {
        requests.voidRefund(TenantContext.require(), id, refundId, note, actorUserId);
        nudgeShopify(TenantContext.require(), id);   // R3: a voided row is never sent; the end may go ahead now
    }

    /** POST /return-requests/{id}/mark-refunded. */
    @Transactional
    public void markRefunded(UUID id, UUID actorUserId) {
        requests.markRefunded(TenantContext.require(), id, actorUserId);
        nudgeShopify(TenantContext.require(), id);
    }

    /**
     * Returns portal fees F2 — PUT /return-requests/{id}/amounts {waived | fee}: owner / manager override or waiver
     * of the frozen fee, before approval only. Recorded as an amounts_overridden request event.
     */
    @Transactional
    public void overrideAmounts(UUID id, Boolean waived, java.math.BigDecimal fee, UUID actorUserId) {
        new RequestAmounts(jdbc).override(TenantContext.require(), id, waived, fee, actorUserId);
    }

    /** POST /return-requests/{id}/close {reason, note}. */
    @Transactional
    public void close(UUID id, String reason, String note, UUID actorUserId) {
        requests.close(TenantContext.require(), id, reason, note, actorUserId);
        nudgeShopify(TenantContext.require(), id);
    }

    // ── Step 4c-2: pickup area ───────────────────────────────────────────────

    private static final Set<String> AREA_EDITABLE = Set.of("requested", "approved");
    /** Step 4c-3: once a pickup is booked (or being booked) the area is Bosta's, not ours to change. */
    private static final Set<String> AREA_LOCKED_BOOKING = Set.of("pending", "booked", "needs_review");

    private RefundDetailsCipher refundCipher;
    private final com.fasterxml.jackson.databind.ObjectMapper refundMapper = new com.fasterxml.jackson.databind.ObjectMapper();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRefundDetailsCipher(RefundDetailsCipher refundCipher) {
        this.refundCipher = refundCipher;
    }

    // ── Shopify-native returns S5a: the request's Shopify return ─────────────────────────────

    private ShopifyReturnSyncScheduler shopifySync;
    private ShopifyReturnSyncRollout shopifySyncRollout;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShopifyReturnSync(ShopifyReturnSyncScheduler shopifySync, ShopifyReturnSyncRollout shopifySyncRollout) {
        this.shopifySync = shopifySync;
        this.shopifySyncRollout = shopifySyncRollout;
    }

    /** After this transaction commits: the request's next Shopify step (listed tenants only; otherwise nothing). */
    private void nudgeShopify(UUID tenantId, UUID id) {
        if (shopifySync != null) shopifySync.nudge(tenantId, id);
    }

    /**
     * P2 — GET /return-requests/{id}/refund-details: the customer's decrypted refund details.
     * 404 when the request isn't this tenant's or holds none (cash, not asked); 410 once purged
     * (30 days after the request ended, or a privacy request). Never logged.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> refundDetails(UUID id) {
        UUID tenantId = TenantContext.require();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT refund_method, refund_details_encrypted, refund_details_purged_at FROM return_requests " +
            "WHERE id = ? AND tenant_id = ?", id, tenantId);
        if (rows.isEmpty() || rows.get(0).get("refund_method") == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No refund details");
        }
        Map<String, Object> r = rows.get(0);
        String encrypted = (String) r.get("refund_details_encrypted");
        if (encrypted == null) {
            throw new ResponseStatusException(r.get("refund_details_purged_at") != null ? HttpStatus.GONE : HttpStatus.NOT_FOUND,
                "No refund details");
        }
        if (refundCipher == null) throw new IllegalStateException("RefundDetailsCipher not wired");
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> details = refundMapper.readValue(refundCipher.decrypt(tenantId, id, encrypted), LinkedHashMap.class);
            return details;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Unreadable refund details");   // no content in the message
        }
    }


    /**
     * GET /return-requests/{id}/pickup-areas — the pickup-available districts of the request's
     * city (its snapshot city, else the city the order was delivered to). Empty districts when
     * the city is unknown or has none. Does not depend on the tenant's booking switch.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> pickupAreas(UUID id) {
        UUID tenantId = TenantContext.require();
        Map<String, Object> rr = requireRequest(id, tenantId);
        Optional<PickupAreaService.CityAreas> areas = cityAreas(tenantId, rr);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cityId", areas.map(PickupAreaService.CityAreas::cityId).orElse(null));
        body.put("cityName", areas.map(PickupAreaService.CityAreas::cityName).orElse(null));
        body.put("cityNameAr", areas.map(PickupAreaService.CityAreas::cityNameAr).orElse(null));
        body.put("districts", areas.map(a -> a.districts().stream().map(PickupAreaService.District::toJson).toList())
            .orElse(List.of()));
        body.put("selectedDistrictId", rr.get("pickup_district_id"));
        body.put("editable", AREA_EDITABLE.contains((String) rr.get("status"))
            && !areaLockedByBooking(rr));
        return body;
    }

    /**
     * PUT /return-requests/{id}/pickup-area — while requested or approved only (409 otherwise);
     * the district must be pickup-available in the request's city (400 otherwise). Stores the
     * same snapshot fields the portal submission does.
     */
    @Transactional
    public void setPickupArea(UUID id, String districtId) {
        UUID tenantId = TenantContext.require();
        Map<String, Object> rr = requireRequest(id, tenantId);
        if (!AREA_EDITABLE.contains((String) rr.get("status"))
                || areaLockedByBooking(rr)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "The pickup area can only be changed while the request is awaiting a decision or approved.");
        }
        if (districtId == null || districtId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "districtId is required");
        }
        PickupAreaService.CityAreas areas = cityAreas(tenantId, rr).orElseThrow(() ->
            new ResponseStatusException(HttpStatus.BAD_REQUEST, "No pickup areas are available for this order's city."));
        PickupAreaService.District d = areas.find(districtId.trim()).orElseThrow(() ->
            new ResponseStatusException(HttpStatus.BAD_REQUEST, "That area isn't available for pickup in this city."));
        int updated = jdbc.update(
            "UPDATE return_requests SET pickup_city_id = ?, pickup_city_name = ?, pickup_district_id = ?, " +
            "    pickup_district_name = ?, pickup_district_name_ar = ? " +
            "WHERE id = ? AND tenant_id = ? AND status IN ('requested', 'approved') " +
            "  AND (booking_status IS NULL OR booking_status IN ('failed', 'failed_ambiguous'))",
            areas.cityId(), areas.cityName(), d.id(), d.name(), d.nameAr(), id, tenantId);
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "The pickup area can only be changed while the request is awaiting a decision or approved.");
        }
    }

    private static boolean areaLockedByBooking(Map<String, Object> rr) {
        Object b = rr.get("booking_status");   // Set.of().contains(null) would throw
        return b != null && AREA_LOCKED_BOOKING.contains((String) b);
    }

    private Map<String, Object> requireRequest(UUID id, UUID tenantId) {
        return jdbc.queryForList(
            "SELECT id, order_id, status::text AS status, pickup_city_id, pickup_district_id, booking_status, type " +
            "FROM return_requests WHERE id = ? AND tenant_id = ?", id, tenantId)
            .stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Return request not found"));
    }

    private Optional<PickupAreaService.CityAreas> cityAreas(UUID tenantId, Map<String, Object> rr) {
        String snapshotCity = (String) rr.get("pickup_city_id");
        Optional<PickupAreaService.CityAreas> areas = snapshotCity != null
            ? pickupAreas.forCity(snapshotCity, null)
            : pickupAreas.forOrder(tenantId, (UUID) rr.get("order_id"));
        if (!"exchange".equals(rr.get("type"))) return areas;
        // Step 5c (EX.6): an exchange courier delivers AND collects — only districts that allow both.
        return areas.map(a -> {
            List<String> both = pickupAreas.exchangeDistrictIds(a.cityId());
            return new PickupAreaService.CityAreas(a.cityId(), a.cityName(), a.cityNameAr(),
                a.districts().stream().filter(d -> both.contains(d.id())).toList(), a.forwardDistrictId());
        });
    }

    private ResponseStatusException notRequested(UUID id, UUID tenantId) {
        Boolean exists = jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM return_requests WHERE id = ? AND tenant_id = ?)",
            Boolean.class, id, tenantId);
        return Boolean.TRUE.equals(exists)
            ? new ResponseStatusException(HttpStatus.CONFLICT, "Only a request awaiting a decision can be approved or rejected.")
            : new ResponseStatusException(HttpStatus.NOT_FOUND, "Return request not found");
    }

    /** Lazy v0 for the delivery-city lookup (2026-10-04) — forwarded to this service's PickupAreaService. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRawRefresher(com.traceability.integrations.bosta.ShipmentRawRefresher rawRefresher) {
        pickupAreas.setRawRefresher(rawRefresher);
    }
}
