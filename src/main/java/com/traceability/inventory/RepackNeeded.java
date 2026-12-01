package com.traceability.inventory;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * "Repack needed" (ClickUp 123ru7v2cc2, approved 2026-12-01) — a packed order still in the warehouse whose parcel no
 * longer matches the order after a Shopify edit. The rule is {@link PackedOrderService#REPACK_NEEDED_SQL}; this class
 * reads it for one tenant (the alert, the Pick &amp; Pack banner), for one order (the worker unpack gate, the pickup
 * refusals) and spells out the change by product name. Not a bean: every caller passes its own JdbcTemplate, so it
 * joins the caller's transaction and runs under the caller's RLS tenant. Read-only.
 *
 * Set-based reads start from the tenant's packed pieces ({@link PackedOrderService#PACKED_ORDER_IDS_SQL}) and run
 * UNPREPARED (pgjdbc prepareThreshold 0, like OrderLineFreeze's single-order readers), so a generic plan cached under a
 * small tenant is never reused for a big one (incidents 2026-11-21 / 11-25).
 */
public final class RepackNeeded {

    private RepackNeeded() {}

    /** One variant on one side of the change. {@code name} = "product - variant" (ProductDisplayName). */
    public record Item(UUID variantId, String name, int quantity) {}

    /**
     * What differs, by variant: what the parcel has and what the order needs now, only for the variants whose counts
     * differ (a variant with nothing on a side is left out of that side). Text: "Box has: A ×1 · Order now: B ×1".
     */
    public record Change(List<Item> boxHas, List<Item> orderNow, String textEn, String textAr) {}

    /**
     * A repack-needed order. {@code signature} = a hash of the order's tracked needed contents — the alert's subject
     * key carries it, so one mismatch is emailed once and a later edit that changes what is needed is a new alert.
     */
    public record Order(UUID orderId, String orderNumber, String status, Instant since,
                        @JsonIgnore String signature, Change change) {}

    /** The Pick &amp; Pack banner: how many, and which. */
    public record Summary(int count, List<Order> orders) {}

    /** Every repack-needed order of the tenant, oldest edit first. Caller's connection / tenant. */
    public static List<Order> list(JdbcTemplate jdbc, UUID tenantId) {
        String sql =
            "SELECT o.id, o.number, o.status::text AS status, " +
            "       COALESCE(o.shopify_edit_conflict_at, o.created_at) AS since " +
            "FROM merchant_orders o " +
            "WHERE o.tenant_id = ? AND o.id IN (" + PackedOrderService.PACKED_ORDER_IDS_SQL + ") " +
            "  AND " + PackedOrderService.REPACK_NEEDED_SQL + " " +
            "ORDER BY since, o.number";
        List<Object[]> rows = jdbc.query(con -> {
            PreparedStatement ps = OrderLineFreeze.unprepared(con, sql);
            ps.setObject(1, tenantId);
            ps.setObject(2, tenantId);
            return ps;
        }, (rs, i) -> new Object[]{
            rs.getObject("id", UUID.class), rs.getString("number"), rs.getString("status"), rs.getTimestamp("since")});
        if (rows.isEmpty()) return List.of();
        List<UUID> ids = rows.stream().map(r -> (UUID) r[0]).toList();
        Map<UUID, Contents> contents = contents(jdbc, tenantId, ids);
        List<Order> out = new ArrayList<>();
        for (Object[] r : rows) {
            UUID id = (UUID) r[0];
            Contents c = contents.getOrDefault(id, Contents.EMPTY);
            Timestamp since = (Timestamp) r[3];
            out.add(new Order(id, (String) r[1], (String) r[2], since == null ? null : since.toInstant(),
                c.signature(), c.change()));
        }
        return out;
    }

    /**
     * True when this one order needs a repack right now. The freeze part goes through OrderLineFreeze's single-order
     * reader (never a tenant-wide plan); the rest is checked for this order id only.
     */
    public static boolean needsRepack(JdbcTemplate jdbc, UUID tenantId, UUID orderId) {
        if (OrderLineFreeze.isFrozen(jdbc, orderId, tenantId)) return false;
        String sql = "SELECT EXISTS (SELECT 1 FROM merchant_orders o WHERE o.id = ? AND o.tenant_id = ? AND " +
                     PackedOrderService.REPACK_NEEDED_UNFROZEN_SQL + ")";
        Boolean b = jdbc.query(con -> {
            PreparedStatement ps = OrderLineFreeze.unprepared(con, sql);
            ps.setObject(1, orderId);
            ps.setObject(2, tenantId);
            return ps;
        }, rs -> rs.next() ? rs.getBoolean(1) : Boolean.FALSE);
        return Boolean.TRUE.equals(b);
    }

    /** The change of each given order (only orders with a difference appear). */
    public static Map<UUID, Change> changes(JdbcTemplate jdbc, UUID tenantId, Collection<UUID> orderIds) {
        Map<UUID, Change> out = new LinkedHashMap<>();
        contents(jdbc, tenantId, orderIds).forEach((id, c) -> { if (c.change() != null) out.put(id, c.change()); });
        return out;
    }

    // ── internals ──────────────────────────────────────────────────────────────

    private record Contents(String signature, Change change) {
        static final Contents EMPTY = new Contents(null, null);
    }

    private record Row(UUID orderId, UUID variantId, long need, long box, String name) {}

    private static Map<UUID, Contents> contents(JdbcTemplate jdbc, UUID tenantId, Collection<UUID> orderIds) {
        if (orderIds.isEmpty()) return Map.of();
        String sql =
            "SELECT c.order_id, c.variant_id, sum(c.need) AS need, sum(c.box) AS box, " +
            "       pr.title AS product_title, v.title AS variant_title " +
            "FROM (" + PackedOrderService.contentsRowsSql("ANY(?::uuid[])", "?") + ") c " +
            "LEFT JOIN variants v ON v.id = c.variant_id " +
            "LEFT JOIN products pr ON pr.id = v.product_id " +
            "GROUP BY c.order_id, c.variant_id, pr.title, v.title " +
            "ORDER BY pr.title NULLS LAST, v.title NULLS LAST, c.variant_id";
        UUID[] ids = orderIds.toArray(new UUID[0]);
        List<Row> rows = jdbc.query(con -> {
            PreparedStatement ps = OrderLineFreeze.unprepared(con, sql);
            java.sql.Array arr = con.createArrayOf("uuid", ids);
            ps.setArray(1, arr);       // needed lines: order ids
            ps.setObject(2, tenantId); //               tenant
            ps.setArray(3, arr);       // packed pieces: order ids
            ps.setObject(4, tenantId); //                tenant
            return ps;
        }, (rs, i) -> new Row(rs.getObject("order_id", UUID.class), rs.getObject("variant_id", UUID.class),
            rs.getLong("need"), rs.getLong("box"),
            ProductDisplayName.compose(rs.getString("product_title"), rs.getString("variant_title"))));

        Map<UUID, List<Row>> byOrder = rows.stream()
            .collect(Collectors.groupingBy(Row::orderId, LinkedHashMap::new, Collectors.toList()));
        Map<UUID, Contents> out = new LinkedHashMap<>();
        byOrder.forEach((id, list) -> {
            List<Item> box = new ArrayList<>();
            List<Item> now = new ArrayList<>();
            StringBuilder sig = new StringBuilder();
            list.stream().filter(r -> r.need() > 0)
                .map(r -> r.variantId() + ":" + r.need()).sorted().forEach(x -> sig.append(x).append(';'));
            for (Row r : list) {
                if (r.need() == r.box()) continue;
                if (r.box() > 0) box.add(new Item(r.variantId(), r.name(), (int) r.box()));
                if (r.need() > 0) now.add(new Item(r.variantId(), r.name(), (int) r.need()));
            }
            Change change = box.isEmpty() && now.isEmpty() ? null
                : new Change(box, now, text(box, now, true), text(box, now, false));
            out.put(id, new Contents(sha(sig.toString()), change));
        });
        return out;
    }

    static String text(List<Item> box, List<Item> now, boolean english) {
        String nothing = english ? "nothing" : "لا شيء";
        String b = box.isEmpty() ? nothing : box.stream().map(i -> i.name() + " ×" + i.quantity()).collect(Collectors.joining(", "));
        String n = now.isEmpty() ? nothing : now.stream().map(i -> i.name() + " ×" + i.quantity()).collect(Collectors.joining(", "));
        return english ? "Box has: " + b + " · Order now: " + n
                       : "في الصندوق: " + b + " · الطلب الآن: " + n;
    }

    private static String sha(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
