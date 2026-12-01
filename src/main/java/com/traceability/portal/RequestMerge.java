package com.traceability.portal;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.courier.GenericShipments;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.util.*;

/**
 * Merge exchange requests S1 (ClickUp 123ru7v3ptb, approved by Marawan 2026-12-01) — the ONE writer of a merge and the
 * ONE definition of "these requests can be approved together". Not a bean: built on the caller's JdbcTemplate so it
 * joins the caller's transaction (and works on an app_user connection under RLS).
 *
 * <p><b>Who can be merged</b> ({@link #blockedReason}): two to N requests of the same order, every one still
 * 'requested', every one an exchange of the same kind (a defect replacement never with a swap), the order not shipped
 * with another courier (Bosta only — G4b gets the badge, never the action), one pickup address (same source, city,
 * district and typed address), no request but the survivor holding the customer's encrypted refund details (never
 * re-encrypted — the key ring is rotating), at most {@link com.traceability.integrations.bosta.BostaV2Client#EXCHANGE_MAX_ITEMS}
 * items together, and a merged collect within the courier's COD limit.
 *
 * <p><b>The merge</b> ({@link #merge}): rows locked in id order; the survivor is the OLDEST request (created_at, id). The
 * survivor is updated FIRST — the others' items and photos move onto it, its frozen amounts become the merged amounts,
 * its email / note fill in only where it had none, refund fallback only if every request allowed it, a
 * {@code merged_from} event — and only then is each other request closed ({@link ReturnRequestLifecycle#closeMerged}:
 * status 'closed', close_reason 'merged', merged_into_request_id, a {@code merged_into} event). No customer is told
 * anything (Traced sends customers nothing on a close); the caller approves the survivor through the normal path.
 *
 * <p><b>Merged amounts</b> ({@link #mergedAmounts}, Marawan's decision 3): price differences are summed (the per-line
 * detail is the requests' lines, concatenated); the fee is charged ONCE — the largest of the requests' frozen fees (one
 * trip), with that request's waiver / rule snapshot; collect = max(Σ differences + fee, 0), customer owed the negative
 * side. So the customer never pays more than the sum of what they were quoted.
 */
public final class RequestMerge {

    static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final ReturnRequestLifecycle lifecycle;

    public RequestMerge(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.lifecycle = new ReturnRequestLifecycle(jdbc);
    }

    /** One request as the merge rule needs it. */
    public record Req(UUID id, String reference, UUID orderId, String type, String exchangeKind, String status,
                      Timestamp createdAt, String addressSource, String cityId, String districtId, String customKey,
                      boolean refundDetails, int items, boolean otherCourier, boolean merged) {}

    /** The merged amounts (null fields = no row: no request had frozen amounts). */
    public record Amounts(BigDecimal itemValue, BigDecimal fee, boolean feeWaived, String waiveReason, String feeSnapshot,
                          BigDecimal priceDifference, BigDecimal collect, BigDecimal customerOwed, String lines,
                          BigDecimal effectivePercent, Timestamp overriddenAt, UUID overriddenBy) {}

    static final String REQ_COLUMNS =
        "rr.id, rr.reference, rr.order_id, rr.type, rr.exchange_kind, rr.status::text AS status, rr.created_at, " +
        "COALESCE(rr.pickup_address_source, 'order') AS address_source, rr.pickup_city_id, rr.pickup_district_id, " +
        "concat_ws('|', rr.custom_first_line, rr.custom_second_line, rr.custom_building_number, rr.custom_floor, " +
        "          rr.custom_apartment) AS custom_key, " +
        "(rr.refund_details_encrypted IS NOT NULL) AS refund_details, " +
        "(SELECT COUNT(*) FROM return_request_items i WHERE i.request_id = rr.id AND i.tenant_id = rr.tenant_id " +
        "   AND i.active) AS items, " +
        GenericShipments.newestForwardIsGenericSql("rr.order_id") + " AS other_courier, " +
        "(rr.merged_into_request_id IS NOT NULL) AS merged ";

    private static Req req(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Req(rs.getObject("id", UUID.class), rs.getString("reference"), rs.getObject("order_id", UUID.class),
            rs.getString("type"), rs.getString("exchange_kind"), rs.getString("status"), rs.getTimestamp("created_at"),
            rs.getString("address_source"), rs.getString("pickup_city_id"), rs.getString("pickup_district_id"),
            rs.getString("custom_key"), rs.getBoolean("refund_details"), rs.getInt("items"),
            rs.getBoolean("other_courier"), rs.getBoolean("merged"));
    }

    /** The requests, oldest first (created_at, id) — the survivor is the first. {@code lock}: FOR UPDATE in id order. */
    List<Req> load(UUID tenantId, Collection<UUID> ids, boolean lock) {
        if (lock) {
            // Lock in id order (deadlock-free against a concurrent merge / approve of the same rows).
            jdbc.queryForList("SELECT id FROM return_requests WHERE tenant_id = ? AND id = ANY (?::uuid[]) ORDER BY id FOR UPDATE",
                tenantId, ids.stream().map(UUID::toString).toArray(String[]::new));
        }
        return jdbc.query("SELECT " + REQ_COLUMNS + "FROM return_requests rr WHERE rr.tenant_id = ? AND rr.id = ANY (?::uuid[]) " +
                "ORDER BY rr.created_at, rr.id",
            (rs, n) -> req(rs), tenantId, ids.stream().map(UUID::toString).toArray(String[]::new));
    }

    /**
     * THE rule: why these requests can't be approved together, or null when they can. {@code rs} oldest first. Amounts
     * (the COD limit) are checked by {@link #blockedReasonWithAmounts}.
     */
    public static String blockedReason(List<Req> rs) {
        if (rs.size() < 2) return RequestMergeException.TOO_FEW;
        Req first = rs.get(0);
        if (rs.stream().anyMatch(r -> !"requested".equals(r.status()) || r.merged())) return RequestMergeException.NOT_REQUESTED;
        if (rs.stream().anyMatch(r -> !Objects.equals(r.orderId(), first.orderId()))) return RequestMergeException.NOT_SAME_ORDER;
        boolean anyExchange = rs.stream().anyMatch(r -> "exchange".equals(r.type()));
        boolean anyRefund = rs.stream().anyMatch(r -> !"exchange".equals(r.type()));
        if (anyExchange && anyRefund) return RequestMergeException.MIXED_TYPES;
        if (!anyExchange) return RequestMergeException.NOT_EXCHANGE;
        if (rs.stream().anyMatch(r -> !Objects.equals(kind(r), kind(first)))) return RequestMergeException.DIFFERENT_KIND;
        if (rs.stream().anyMatch(Req::otherCourier)) return RequestMergeException.OTHER_COURIER;
        for (Req r : rs) {
            if (!Objects.equals(r.addressSource(), first.addressSource()) || !Objects.equals(r.cityId(), first.cityId())
                    || !Objects.equals(r.districtId(), first.districtId()) || !Objects.equals(r.customKey(), first.customKey())) {
                return RequestMergeException.DIFFERENT_ADDRESS;
            }
        }
        for (int i = 1; i < rs.size(); i++) if (rs.get(i).refundDetails()) return RequestMergeException.REFUND_DETAILS;
        if (rs.stream().mapToInt(Req::items).sum() > com.traceability.integrations.bosta.BostaV2Client.EXCHANGE_MAX_ITEMS) {
            return RequestMergeException.TOO_MANY_ITEMS;
        }
        return null;
    }

    private static String kind(Req r) {
        return r.exchangeKind() == null ? ReplacementRule.KIND_SWAP : r.exchangeKind();
    }

    /** {@link #blockedReason} plus the merged collect within the courier's COD limit. Caller's tenant context. */
    public String blockedReasonWithAmounts(UUID tenantId, List<Req> rs) {
        String reason = blockedReason(rs);
        if (reason != null) return reason;
        Amounts a = mergedAmounts(tenantId, rs);
        if (a != null && a.collect().compareTo(PortalAmounts.COD_LIMIT) > 0) return RequestMergeException.COD_LIMIT;
        return null;
    }

    // ── the merged amounts ───────────────────────────────────────────────────────────────────

    /** The merged amounts of {@code rs} (oldest first), or null when none of them has frozen amounts. */
    public Amounts mergedAmounts(UUID tenantId, List<Req> rs) {
        Map<UUID, Map<String, Object>> rows = new HashMap<>();
        jdbc.queryForList(
            "SELECT a.request_id, a.item_value, a.fee_amount, a.fee_waived, a.waive_reason, a.fee_rule_snapshot::text AS snapshot, " +
            "       a.price_difference, a.lines::text AS lines, a.overridden_at, a.overridden_by " +
            "FROM return_request_amounts a WHERE a.tenant_id = ? AND a.request_id = ANY (?::uuid[])",
            tenantId, rs.stream().map(r -> r.id().toString()).toArray(String[]::new))
            .forEach(m -> rows.put((UUID) m.get("request_id"), m));
        if (rows.isEmpty()) return null;

        BigDecimal value = BigDecimal.ZERO, diff = null;
        Map<String, Object> feeRow = null;
        List<Object> lines = new ArrayList<>();
        for (Req r : rs) {                                     // oldest first: a tie on the fee keeps the oldest's
            Map<String, Object> a = rows.get(r.id());
            if (a == null) continue;
            value = value.add((BigDecimal) a.get("item_value"));
            BigDecimal d = (BigDecimal) a.get("price_difference");
            if (d != null) diff = diff == null ? d : diff.add(d);
            if (feeRow == null || ((BigDecimal) a.get("fee_amount")).compareTo((BigDecimal) feeRow.get("fee_amount")) > 0) {
                feeRow = a;
            }
            try {
                lines.addAll(JSON.readValue((String) a.get("lines"), new TypeReference<List<Object>>() {}));
            } catch (Exception e) {
                throw new IllegalStateException("return_request_amounts.lines is not a JSON array", e);
            }
        }
        BigDecimal fee = (BigDecimal) feeRow.get("fee_amount");
        BigDecimal net = fee.add(diff == null ? BigDecimal.ZERO : diff);
        BigDecimal collect = net.max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        BigDecimal owed = net.negate().max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        value = value.setScale(2, RoundingMode.HALF_UP);
        BigDecimal pct = null;
        if (value.signum() > 0) {
            BigDecimal p = fee.multiply(new BigDecimal("100")).divide(value, 4, RoundingMode.HALF_UP);
            pct = p.compareTo(new BigDecimal("1000")) >= 0 ? null : p;
        }
        Map<String, Object> snapshot;
        try {
            String s = (String) feeRow.get("snapshot");
            snapshot = s == null ? new LinkedHashMap<>() : JSON.readValue(s, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            snapshot = new LinkedHashMap<>();
        }
        List<String> refs = rs.stream().map(Req::reference).toList();
        snapshot.put("mergedFrom", refs);
        return new Amounts(value, fee, Boolean.TRUE.equals(feeRow.get("fee_waived")), (String) feeRow.get("waive_reason"),
            PortalAmounts.toJson(snapshot), diff, collect, owed, PortalAmounts.toJson(lines), pct,
            (Timestamp) feeRow.get("overridden_at"), (UUID) feeRow.get("overridden_by"));
    }

    /** Writes the survivor's amounts (the survivor is still 'requested' — the V210 trigger allows nothing else). */
    void writeAmounts(UUID tenantId, UUID survivor, Amounts a, int items) {
        boolean exists = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM return_request_amounts WHERE request_id = ? AND tenant_id = ?)",
            Boolean.class, survivor, tenantId));
        if (exists) {
            jdbc.update(
                "UPDATE return_request_amounts SET item_value = ?, fee_kind = 'exchange', fee_amount = ?, fee_waived = ?, " +
                "    waive_reason = ?, fee_rule_snapshot = ?::jsonb, price_difference = ?, collect_cod = ?, customer_owed = ?, " +
                "    refund_due = NULL, lines = ?::jsonb, fee_effective_percent = ?, " +
                "    original_unit_price = CASE WHEN ? > 1 THEN NULL ELSE original_unit_price END, " +
                "    original_price_source = CASE WHEN ? > 1 THEN NULL ELSE original_price_source END, " +
                "    replacement_unit_price = CASE WHEN ? > 1 THEN NULL ELSE replacement_unit_price END, " +
                "    overridden_at = ?, overridden_by = ? " +
                "WHERE request_id = ? AND tenant_id = ?",
                a.itemValue(), a.fee(), a.feeWaived(), a.waiveReason(), a.feeSnapshot(), a.priceDifference(), a.collect(),
                a.customerOwed(), a.lines(), a.effectivePercent(), items, items, items, a.overriddenAt(), a.overriddenBy(),
                survivor, tenantId);
        } else {
            jdbc.update(
                "INSERT INTO return_request_amounts (request_id, tenant_id, currency, item_value, fee_kind, fee_amount, " +
                "    fee_rule_snapshot, fee_waived, waive_reason, collect_cod, customer_owed, refund_due, lines, " +
                "    fee_shopify_kind, fee_effective_percent, price_difference, overridden_at, overridden_by) " +
                "VALUES (?, ?, ?, ?, 'exchange', ?, ?::jsonb, ?, ?, ?, ?, NULL, ?::jsonb, 'return_shipping', ?, ?, ?, ?)",
                survivor, tenantId, PortalAmounts.CURRENCY, a.itemValue(), a.fee(), a.feeSnapshot(), a.feeWaived(),
                a.waiveReason(), a.collect(), a.customerOwed(), a.lines(), a.effectivePercent(), a.priceDifference(),
                a.overriddenAt(), a.overriddenBy());
        }
    }

    // ── the merge ───────────────────────────────────────────────────────────────────────────

    /**
     * Merges {@code ids} into the oldest of them and returns its id. Caller's transaction and tenant; refuses with a
     * coded {@link RequestMergeException} (nothing written). The caller then approves the survivor.
     */
    public UUID merge(UUID tenantId, List<UUID> ids, UUID actor) {
        Set<UUID> distinct = new LinkedHashSet<>(ids);
        if (distinct.size() < 2) throw RequestMergeException.of(RequestMergeException.TOO_FEW);
        List<Req> rs = load(tenantId, distinct, true);
        if (rs.size() != distinct.size()) {
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND, "Return request not found");
        }
        String reason = blockedReasonWithAmounts(tenantId, rs);
        if (reason != null) throw RequestMergeException.of(reason);

        Req survivor = rs.get(0);
        List<Req> others = rs.subList(1, rs.size());
        String[] otherIds = others.stream().map(r -> r.id().toString()).toArray(String[]::new);
        int totalItems = rs.stream().mapToInt(Req::items).sum();
        Amounts amounts = mergedAmounts(tenantId, rs);

        // 1. The survivor first: items, photos, amounts, contact fill-ins, fallback, event.
        jdbc.update("UPDATE return_request_items SET request_id = ? WHERE tenant_id = ? AND request_id = ANY (?::uuid[])",
            survivor.id(), tenantId, otherIds);
        jdbc.update("UPDATE return_request_photos SET request_id = ? WHERE tenant_id = ? AND request_id = ANY (?::uuid[])",
            survivor.id(), tenantId, otherIds);
        if (amounts != null) writeAmounts(tenantId, survivor.id(), amounts, totalItems);
        jdbc.update(
            "UPDATE return_requests s SET " +
            "    customer_email = COALESCE(s.customer_email, (SELECT o.customer_email FROM return_requests o " +
            "        WHERE o.tenant_id = s.tenant_id AND o.id = ANY (?::uuid[]) AND o.customer_email IS NOT NULL " +
            "        ORDER BY o.created_at, o.id LIMIT 1)), " +
            "    customer_note = COALESCE(s.customer_note, (SELECT o.customer_note FROM return_requests o " +
            "        WHERE o.tenant_id = s.tenant_id AND o.id = ANY (?::uuid[]) AND o.customer_note IS NOT NULL " +
            "        ORDER BY o.created_at, o.id LIMIT 1)), " +
            "    refund_method = COALESCE(s.refund_method, (SELECT o.refund_method FROM return_requests o " +
            "        WHERE o.tenant_id = s.tenant_id AND o.id = ANY (?::uuid[]) AND o.refund_method IS NOT NULL " +
            "        ORDER BY o.created_at, o.id LIMIT 1)), " +
            "    refund_fallback_ok = s.refund_fallback_ok AND NOT EXISTS (SELECT 1 FROM return_requests o " +
            "        WHERE o.tenant_id = s.tenant_id AND o.id = ANY (?::uuid[]) AND NOT o.refund_fallback_ok) " +
            "WHERE s.id = ? AND s.tenant_id = ? AND s.status = 'requested'",
            otherIds, otherIds, otherIds, otherIds, survivor.id(), tenantId);
        lifecycle.event(tenantId, survivor.id(), "merged_from", actor, ReturnRequestLifecycle.meta(
            "references", others.stream().map(Req::reference).toList(),
            "request_ids", others.stream().map(r -> r.id().toString()).toList(),
            "items", totalItems));

        // 2. Only then: close each other request as merged into the survivor.
        for (Req r : others) lifecycle.closeMerged(tenantId, r.id(), survivor.id(), survivor.reference(), actor);
        return survivor.id();
    }

    // ── read side: the list / drawer badge ───────────────────────────────────────────────────

    /** The "N requests on #order" facts for one requested request. */
    public record SameOrder(List<Req> requests, String blockedReason, String bookedReference) {
        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("count", requests.size());
            m.put("requestIds", requests.stream().map(r -> r.id().toString()).toList());
            m.put("references", requests.stream().map(Req::reference).toList());
            m.put("canApproveTogether", blockedReason == null);
            if (blockedReason != null) m.put("blockedReason", blockedReason);
            return m;
        }
    }

    /**
     * For each given request that is still 'requested': the order's requested (not merged) requests when there are
     * two or more (else absent), and — for an exchange — the reference of another exchange of the same order that is
     * already approved / booked ("same order — already booked"). Caller's tenant context.
     */
    public Map<UUID, SameOrder> sameOrder(UUID tenantId, Collection<UUID> requestIds) {
        if (requestIds.isEmpty()) return Map.of();
        String[] ids = requestIds.stream().map(UUID::toString).toArray(String[]::new);
        List<Req> siblings = jdbc.query(
            "SELECT " + REQ_COLUMNS + "FROM return_requests rr " +
            "WHERE rr.tenant_id = ? AND rr.status = 'requested' AND rr.merged_into_request_id IS NULL " +
            "  AND rr.order_id IN (SELECT x.order_id FROM return_requests x WHERE x.tenant_id = ? AND x.id = ANY (?::uuid[]) " +
            "                      AND x.status = 'requested') " +
            "ORDER BY rr.created_at, rr.id",
            (rs, n) -> req(rs), tenantId, tenantId, ids);
        Map<UUID, String> booked = new HashMap<>();
        jdbc.query(
            "SELECT x.id, (SELECT b.reference FROM return_requests b WHERE b.tenant_id = x.tenant_id AND b.order_id = x.order_id " +
            "               AND b.id <> x.id AND b.type = 'exchange' AND b.status::text IN ('approved', 'pickup_booked', 'received') " +
            "               ORDER BY b.created_at DESC, b.id DESC LIMIT 1) AS booked_ref " +
            "FROM return_requests x WHERE x.tenant_id = ? AND x.id = ANY (?::uuid[]) AND x.status = 'requested' " +
            "  AND x.type = 'exchange'",
            (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                if (rs.getString("booked_ref") != null) booked.put(rs.getObject("id", UUID.class), rs.getString("booked_ref"));
            }, tenantId, ids);
        Map<UUID, List<Req>> byOrder = new HashMap<>();
        for (Req r : siblings) byOrder.computeIfAbsent(r.orderId(), k -> new ArrayList<>()).add(r);
        Map<UUID, String> reasonByOrder = new HashMap<>();
        Map<UUID, SameOrder> out = new LinkedHashMap<>();
        for (UUID id : requestIds) {
            Req self = siblings.stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
            if (self == null) continue;
            List<Req> group = byOrder.getOrDefault(self.orderId(), List.of());
            String bookedRef = booked.get(id);
            if (group.size() < 2 && bookedRef == null) continue;
            String reason = group.size() < 2 ? null
                : reasonByOrder.computeIfAbsent(self.orderId(), k -> String.valueOf(blockedReasonWithAmounts(tenantId, group)));
            out.put(id, new SameOrder(group.size() < 2 ? List.of() : group,
                "null".equals(reason) ? null : reason, bookedRef));
        }
        return out;
    }
}
