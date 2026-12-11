package com.traceability.inventory;

import com.traceability.labels.FactoryReceivingService;
import com.traceability.labels.FlexibleLabeling;
import com.traceability.labels.LabelCodeException;
import com.traceability.labels.UntaggedException;

import com.traceability.tenancy.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

@Service
public class ReceivingService {

    private final JdbcTemplate           jdbc;
    private final InventoryLedger        ledger;
    private final ShopifyInventoryService shopifyInventory;
    /** Flexible labeling slice 6b — factory-labeled sessions (null: no factory mode, e.g. tests' hand-built service). */
    private final FactoryReceivingService factoryReceiving;

    public ReceivingService(JdbcTemplate jdbc, InventoryLedger ledger,
                            ShopifyInventoryService shopifyInventory) {
        this(jdbc, ledger, shopifyInventory, null);
    }

    @Autowired
    public ReceivingService(JdbcTemplate jdbc, InventoryLedger ledger,
                            ShopifyInventoryService shopifyInventory, FactoryReceivingService factoryReceiving) {
        this.jdbc             = jdbc;
        this.ledger           = ledger;
        this.shopifyInventory = shopifyInventory;
        this.factoryReceiving = factoryReceiving;
    }

    /** Kashier S6b — the piece-limit check at finalize. Optional: a hand-built service (tests) has none → no check. */
    private com.traceability.billing.entitlements.EntitlementGuard entitlementGuard;

    @Autowired(required = false)
    void setEntitlementGuard(com.traceability.billing.entitlements.EntitlementGuard entitlementGuard) {
        this.entitlementGuard = entitlementGuard;
    }

    // ── Create ──────────────────────────────────────────────────────────────

    @Transactional
    public UUID createSession(UUID actorUserId, UUID locationId,
                              String reference, String supplierName, String note) {
        return createSession(actorUserId, locationId, reference, supplierName, note, MODE_PRINT_STICK);
    }

    /** Today's flow: a label printed for every piece at receiving. The default. */
    public static final String MODE_PRINT_STICK = "print_stick";
    /** Flexible labeling slice 2: no labels now — the pieces go in untagged (short_code NULL). */
    public static final String MODE_COUNT_ONLY  = "count_only";
    /** Flexible labeling slice 6b: the pieces arrived wearing a factory run's labels — scanned in, never picked. */
    public static final String MODE_FACTORY     = "factory";

    /**
     * {@code mode} null → print_stick. count_only only for a tenant with flexible labeling, and only
     * into the main warehouse (the fulfillment location — where packing labels untagged pieces).
     */
    @Transactional
    public UUID createSession(UUID actorUserId, UUID locationId,
                              String reference, String supplierName, String note, String mode) {
        return createSession(actorUserId, locationId, reference, supplierName, note, mode, null);
    }

    /**
     * {@code labelRunId}: factory mode only (and required there) — an OPEN factory run of this tenant. A factory
     * session receives into the main warehouse only; its supplier / reference default to the run's factory and
     * reference.
     */
    @Transactional
    public UUID createSession(UUID actorUserId, UUID locationId,
                              String reference, String supplierName, String note, String mode, UUID labelRunId) {
        UUID tenantId = TenantContext.require();
        String m = mode == null ? MODE_PRINT_STICK : mode;
        if (!MODE_PRINT_STICK.equals(m) && !MODE_COUNT_ONLY.equals(m) && !MODE_FACTORY.equals(m)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown receiving mode");
        }
        if (!MODE_FACTORY.equals(m) && labelRunId != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only a factory-labeled session names a factory run");
        }
        if (MODE_COUNT_ONLY.equals(m)) {
            if (!FlexibleLabeling.enabled(jdbc, tenantId)) throw UntaggedException.countOnlyUnavailable();
            if (!isMainWarehouse(locationId, tenantId)) throw UntaggedException.countOnlyMainWarehouse();
        }
        if (MODE_FACTORY.equals(m)) {
            if (factoryReceiving == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            if (labelRunId == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A factory-labeled session needs a factory run");
            }
            Map<String, Object> run = factoryReceiving.requireOpenRun(tenantId, labelRunId);
            if (!isMainWarehouse(locationId, tenantId)) throw LabelCodeException.factoryMainWarehouseOnly();
            if (supplierName == null || supplierName.isBlank()) supplierName = (String) run.get("factory_name");
            if (reference == null || reference.isBlank()) reference = (String) run.get("reference");
        }
        // Kashier S6b — an archived location holds no counted pieces and never receives any.
        if (locationId != null && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM locations WHERE id = ? AND tenant_id = ? AND archived_at IS NOT NULL)",
                Boolean.class, locationId, tenantId))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "This location is archived");
        }
        UUID id = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO receipts (id, tenant_id, reference, supplier_name, received_by, location_id, note, status, mode, label_run_id) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, 'open', ?, ?)",
            id, tenantId, reference, supplierName, actorUserId, locationId, note, m, labelRunId);
        return id;
    }

    private boolean isMainWarehouse(UUID locationId, UUID tenantId) {
        if (locationId == null) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM locations WHERE id = ? AND tenant_id = ? AND is_fulfillment)",
            Boolean.class, locationId, tenantId));
    }

    // ── Lines ────────────────────────────────────────────────────────────────

    @Transactional
    public UUID addLine(UUID sessionId, UUID variantId, int quantity) {
        return addLine(sessionId, variantId, quantity, null);
    }

    /**
     * S1b (V212): a line may name the return it brings back ({@code returnSource} = 'shipment:&lt;id&gt;' |
     * 'untracked_unit:&lt;id&gt;' | 'request_item:&lt;id&gt;', from a Return To Receive / request item alert). The
     * variant must be one the return can bring back; a unit-level source is one unit, linked once.
     */
    @Transactional
    public UUID addLine(UUID sessionId, UUID variantId, int quantity, String returnSource) {
        UUID tenantId = TenantContext.require();
        requireOpenWithLines(sessionId, tenantId);
        // Part B: never onto a variant deleted in Shopify (its stock could never sync).
        com.traceability.catalog.VariantDeletion.requireNotDeleted(jdbc, tenantId, List.of(variantId));
        UUID orderId = null;
        if (returnSource != null && !returnSource.isBlank()) {
            ReturnSource src = resolveReturnSource(tenantId, returnSource);
            if (src.variants().stream().noneMatch(v -> v.equals(variantId))) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "This item isn't part of the return");
            }
            if (src.unitLevel()) {
                if (quantity != 1) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "A returned unit is received one at a time");
                Boolean taken = jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM receipt_lines rl JOIN receipts r ON r.id = rl.receipt_id " +
                    "  AND r.tenant_id = rl.tenant_id WHERE rl.tenant_id = ? AND rl.return_source = ? " +
                    "  AND r.status IN ('open', 'finalized'))", Boolean.class, tenantId, src.key());
                if (Boolean.TRUE.equals(taken)) throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This returned unit is already in a Receiving session");
            }
            returnSource = src.key();
            orderId = src.orderId();
        } else {
            returnSource = null;
        }
        UUID id = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO receipt_lines (id, tenant_id, receipt_id, variant_id, quantity, return_order_id, return_source) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?)",
            id, tenantId, sessionId, variantId, quantity, orderId, returnSource);
        return id;
    }

    /**
     * Kashier S6b — the line warning (never a refusal: the finalize decides): {code, limit, counted, adding, remaining,
     * refusing} when this open receipt's units (lines bringing back a return left out) would pass the piece limit,
     * else null.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> pieceLimitWarning(UUID sessionId) {
        if (entitlementGuard == null) return null;
        UUID tenantId = TenantContext.require();
        Integer adding = jdbc.queryForObject(
            "SELECT COALESCE(SUM(quantity), 0)::int FROM receipt_lines " +
            "WHERE receipt_id = ? AND tenant_id = ? AND return_order_id IS NULL", Integer.class, sessionId, tenantId);
        return entitlementGuard.pieceWarning(tenantId, adding == null ? 0 : adding);
    }

    /** What a Return To Receive alert brings back: its order and the variant(s) the line may be. */
    public record ReturnSource(String key, UUID orderId, String orderNumber, List<UUID> variants, boolean unitLevel) {}

    /**
     * The ONE resolution of a return source key, for addLine and the Receiving screen's banner. 404 when it isn't this
     * tenant's (RLS + explicit tenant). shipment = a return leg / returned-to-sender parcel (any line of its order);
     * untracked_unit = one unit marked Arrived · sellable (V154); request_item = one untracked request item marked
     * Arrived sellable (Step 6a).
     */
    public ReturnSource resolveReturnSource(UUID tenantId, String key) {
        String[] kv = key == null ? new String[0] : key.split(":", 2);
        UUID id;
        try { id = kv.length == 2 ? UUID.fromString(kv[1]) : null; } catch (IllegalArgumentException e) { id = null; }
        if (id == null) throw notFound("return");
        String norm = kv[0] + ":" + id;
        List<Map<String, Object>> rows = switch (kv[0]) {
            case "shipment" -> jdbc.queryForList(
                "SELECT s.order_id, oi.variant_id FROM shipments s " +
                "JOIN order_items oi ON oi.order_id = s.order_id AND oi.tenant_id = s.tenant_id " +
                "WHERE s.id = ? AND s.tenant_id = ? AND oi.variant_id IS NOT NULL", id, tenantId);
            case "untracked_unit" -> jdbc.queryForList(
                "SELECT u.order_id, oi.variant_id FROM untracked_unit_intakes u " +
                "JOIN order_items oi ON oi.id = u.order_item_id AND oi.tenant_id = u.tenant_id " +
                "WHERE u.id = ? AND u.tenant_id = ? AND oi.variant_id IS NOT NULL", id, tenantId);
            case "request_item" -> jdbc.queryForList(
                "SELECT rr.order_id, ri.variant_id FROM return_request_items ri " +
                "JOIN return_requests rr ON rr.id = ri.request_id AND rr.tenant_id = ri.tenant_id " +
                "WHERE ri.id = ? AND ri.tenant_id = ? AND ri.variant_id IS NOT NULL", id, tenantId);
            default -> List.of();
        };
        if (rows.isEmpty()) throw notFound("return");
        UUID orderId = (UUID) rows.get(0).get("order_id");
        List<UUID> variants = rows.stream().map(r -> (UUID) r.get("variant_id")).distinct().toList();
        String number = jdbc.query("SELECT number FROM orders WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? rs.getString(1) : null, orderId, tenantId);
        return new ReturnSource(norm, orderId, number, variants, !"shipment".equals(kv[0]));
    }

    /**
     * The Receiving screen's return banner: the order, and per variant the product, how many units Shopify already
     * restocked at Main for the order and how many of those Traced hasn't counted yet — the units that will NOT be
     * added to Shopify again at finalize (shown as a warning before the manager receives them).
     */
    @Transactional(readOnly = true)
    public Map<String, Object> returnSourcePreview(String key) {
        UUID tenantId = TenantContext.require();
        ReturnSource src = resolveReturnSource(tenantId, key);
        // S3c: a shadow order's restocks are counted on its ORIGINAL order (ShopifyShadowOrders.restockOrderId).
        UUID countOrderId = ShopifyShadowOrders.restockOrderId(jdbc, tenantId, src.orderId());
        List<Map<String, Object>> items = new ArrayList<>();
        for (UUID variantId : src.variants()) {
            Map<String, Object> row = jdbc.queryForMap(
                "SELECT v.id AS variant_id, v.title AS variant_title, v.sku, p.title AS product_title, " +
                "       COALESCE((SELECT " + ShopifyInventoryService.shopifyRestockedAtMainSql("o") + " " +
                "                 FROM orders o WHERE o.id = ? AND o.tenant_id = ?), 0) AS shopify_restocked, " +
                "       " + ShopifyInventoryService.TRACED_COUNTED_SQL + " AS traced_counted " +
                "FROM variants v JOIN products p ON p.id = v.product_id WHERE v.id = ? AND v.tenant_id = ?",
                countOrderId, tenantId,
                tenantId, countOrderId, variantId, "", tenantId, countOrderId, variantId, null,
                variantId, tenantId);
            long restocked = ((Number) row.get("shopify_restocked")).longValue();
            long counted = ((Number) row.get("traced_counted")).longValue();
            Map<String, Object> item = new LinkedHashMap<>(row);
            item.remove("traced_counted");
            item.put("alreadyInShopify", Math.max(0, restocked - counted));
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", src.key());
        out.put("orderId", src.orderId());
        out.put("orderNumber", src.orderNumber());
        out.put("unitLevel", src.unitLevel());
        out.put("items", items);
        return out;
    }

    @Transactional
    public void updateLine(UUID sessionId, UUID lineId, int quantity) {
        UUID tenantId = TenantContext.require();
        requireOpenWithLines(sessionId, tenantId);
        // S1b: a line bringing back ONE returned unit stays one unit (remove it instead).
        int rows = jdbc.update(
            "UPDATE receipt_lines SET quantity = ? " +
            "WHERE id = ? AND receipt_id = ? AND tenant_id = ? " +
            "  AND (? = 1 OR return_source IS NULL OR return_source LIKE 'shipment:%')",
            quantity, lineId, sessionId, tenantId, quantity);
        if (rows == 0) {
            Boolean exists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM receipt_lines " +
                "WHERE id = ? AND receipt_id = ? AND tenant_id = ?)", Boolean.class, lineId, sessionId, tenantId);
            if (Boolean.TRUE.equals(exists)) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "A returned unit is received one at a time");
            throw notFound("line");
        }
    }

    @Transactional
    public void deleteLine(UUID sessionId, UUID lineId) {
        UUID tenantId = TenantContext.require();
        requireOpenWithLines(sessionId, tenantId);
        jdbc.update(
            "DELETE FROM receipt_lines WHERE id = ? AND receipt_id = ? AND tenant_id = ?",
            lineId, sessionId, tenantId);
    }

    // ── Delete ───────────────────────────────────────────────────────────────

    /**
     * Deletes an OPEN receiving session and its lines. Rejects anything not
     * status='open' (a finalized session has generated pieces — real inventory
     * and custody — and must never be deletable). kind='inbound' is checked
     * explicitly here — as of FR-24 this is no longer the only kind-filtered
     * query: requireOpen() and getSession() below are also scoped to
     * kind='inbound' so no receipts row can be reached across the shared
     * table/id space with `returns`-kind rows, in either direction.
     */
    @Transactional
    public void deleteSession(UUID sessionId) {
        UUID tenantId = TenantContext.require();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT status, mode FROM receipts WHERE id = ? AND tenant_id = ? AND kind = 'inbound' FOR UPDATE",
            sessionId, tenantId);
        if (rows.isEmpty()) throw notFound("session");
        if (!"open".equals(rows.get(0).get("status"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Session is already finalized and cannot be deleted");
        }
        // Factory receiving (slice 6b): a staged scan is a record — undo them first; undone ones go with the session.
        if (MODE_FACTORY.equals(rows.get(0).get("mode")) && factoryReceiving != null) {
            int live = factoryReceiving.liveScans(tenantId, sessionId);
            if (live > 0) throw LabelCodeException.undoScansFirst(live);
        }
        jdbc.update("DELETE FROM receipt_lines WHERE receipt_id = ? AND tenant_id = ?",
            sessionId, tenantId);
        jdbc.update("DELETE FROM receipts WHERE id = ? AND tenant_id = ? AND kind = 'inbound'",
            sessionId, tenantId);
    }

    // ── Finalize ─────────────────────────────────────────────────────────────

    /**
     * Finalizes a receiving session: generates one ULID piece per unit across all
     * lines, then delegates to InventoryLedger.batchReceive() which inserts all
     * pieces and received events in two SQL round-trips inside one ACID transaction.
     *
     * All-or-nothing: if any INSERT fails (barcode uniqueness, FK) the entire
     * transaction rolls back and no partial session is committed.
     *
     * @return number of pieces created
     */
    @Transactional
    public int finalize(UUID sessionId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        // Factory receiving (slice 6b) has its own finalize — dispatched BEFORE any lock here, because it locks the
        // run first and then the receipt (the order every factory path uses).
        if (factoryReceiving != null && MODE_FACTORY.equals(modeOf(sessionId, tenantId))) {
            return factoryReceiving.finalize(sessionId, actorUserId);
        }
        // Locked, not just read: two finalizes of one session at the same moment both saw 'open' and both
        // created the session's pieces. The second now waits here, then sees 'finalized' and gets the 409.
        requireOpen(sessionId, tenantId, true);

        // Fetch location_id for this session (needed per-piece).
        UUID locationId = jdbc.queryForObject(
            "SELECT location_id FROM receipts WHERE id = ? AND tenant_id = ?",
            UUID.class, sessionId, tenantId);
        boolean countOnly = MODE_COUNT_ONLY.equals(jdbc.queryForObject(
            "SELECT mode FROM receipts WHERE id = ? AND tenant_id = ?", String.class, sessionId, tenantId));
        if (locationId == null) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Session has no location set");
        }

        // Fetch lines: variantId × quantity.
        List<Map<String, Object>> lines = jdbc.queryForList(
            "SELECT id, variant_id, quantity, return_order_id FROM receipt_lines WHERE receipt_id = ? AND tenant_id = ? " +
            "ORDER BY created_at, id",
            sessionId, tenantId);

        if (lines.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Session has no lines — add items before finalizing");
        }
        // Part B: a line onto a variant deleted in Shopify since it was added — the receipt stays open.
        com.traceability.catalog.VariantDeletion.requireNotDeleted(jdbc, tenantId,
            lines.stream().map(l -> (UUID) l.get("variant_id")).toList());

        // Kashier S6b — the piece limit, before any piece is created: the tenant's piece-limit lock (held to commit, so
        // two finalizes count one after the other) + the live count. Past the limit → 409 PIECE_LIMIT_REACHED and the
        // receipt stays open. A line bringing back a return (return_source) is never counted as adding — returns may
        // push a tenant over its limit.
        if (entitlementGuard != null) {
            int adding = 0;
            for (Map<String, Object> line : lines) {
                if (line.get("return_order_id") == null) adding += (Integer) line.get("quantity");
            }
            entitlementGuard.checkPieces(tenantId,
                com.traceability.billing.entitlements.EntitlementGuard.RECEIVING_FINALIZE, adding);
        }

        // Build one ReceiveSpec per unit.
        List<InventoryLedger.ReceiveSpec> specs = new ArrayList<>();
        for (Map<String, Object> line : lines) {
            UUID variantId = (UUID) line.get("variant_id");
            int  qty       = (Integer) line.get("quantity");
            for (int i = 0; i < qty; i++) {
                specs.add(new InventoryLedger.ReceiveSpec(
                    UlidGenerator.generate(),
                    tenantId,
                    variantId,
                    sessionId,
                    locationId));
            }
        }

        // Count-only: the flag and the main warehouse are re-checked (either may have changed since
        // the session opened) — then the same pieces and events, with no short codes claimed.
        if (countOnly) {
            if (!FlexibleLabeling.enabled(jdbc, tenantId)) throw UntaggedException.countOnlyUnavailable();
            if (!isMainWarehouse(locationId, tenantId)) throw UntaggedException.countOnlyMainWarehouse();
        }

        // Two-INSERT atomic commit — all pieces + events or nothing.
        ledger.batchReceive(specs, actorUserId, !countOnly);

        // S1b (V212): a line that brings back a return — units Shopify already restocked at Main for that order are
        // not sent again. Decided BEFORE the receipt is marked finalized (the count reads finalized receipts only), in
        // line order, so two lines of one receipt never both claim the same restocked unit.
        Map<UUID, Integer> shopifyRestocked = new java.util.LinkedHashMap<>();
        Map<String, Integer> decidedHere = new HashMap<>();
        if (shopifyInventory != null) {
            for (Map<String, Object> line : lines) {
                UUID orderId = (UUID) line.get("return_order_id");
                if (orderId == null) continue;
                UUID variantId = (UUID) line.get("variant_id");
                int qty = (Integer) line.get("quantity");
                String k = orderId + ":" + variantId;
                int skip = shopifyInventory.receivingShopifyRestockedUnits(orderId, variantId, locationId, qty,
                    decidedHere.getOrDefault(k, 0));
                decidedHere.merge(k, qty, Integer::sum);
                if (skip > 0) {
                    jdbc.update("UPDATE receipt_lines SET shopify_restocked_units = ? WHERE id = ? AND tenant_id = ?",
                        skip, line.get("id"), tenantId);
                    shopifyRestocked.merge(variantId, skip, Integer::sum);
                }
            }
        }

        // Mark session finalized — conditional on 'open', so a finalize that got past the check some other way
        // rolls back (pieces included) instead of finalizing twice.
        int finalized = jdbc.update(
            "UPDATE receipts SET status = 'finalized', finalized_at = now() " +
            "WHERE id = ? AND tenant_id = ? AND status = 'open'",
            sessionId, tenantId);
        if (finalized != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Session is already finalized and cannot be modified");
        }

        // Build variant→qty delta map and kick off async Shopify shadow sync (Trigger 1).
        // Fired AFTER this transaction commits (a rolled-back finalize never reaches Shopify, and
        // the claim is never created before its pieces are visible — the seed's cutoff relies on
        // that). Runs on a new thread; TenantContext.runAs() is the outer wrapper inside
        // onReceivingSessionClose — ThreadLocal does not propagate.
        Map<UUID, Integer> variantDeltaMap = new java.util.LinkedHashMap<>();
        for (Map<String, Object> line : lines) {
            UUID variantId = (UUID) line.get("variant_id");
            int  qty       = (Integer) line.get("quantity");
            variantDeltaMap.merge(variantId, qty, Integer::sum);
        }
        // Shopify-restocked returned units leave the +N; a variant left with nothing to send is recorded as such.
        for (Map.Entry<UUID, Integer> e : shopifyRestocked.entrySet()) {
            int left = variantDeltaMap.getOrDefault(e.getKey(), 0) - e.getValue();
            if (left > 0) {
                variantDeltaMap.put(e.getKey(), left);
            } else {
                variantDeltaMap.remove(e.getKey());
                if (isMainWarehouse(locationId, tenantId)) {
                    shopifyInventory.recordReceivingShopifyRestocked(sessionId, locationId, e.getKey(), e.getValue());
                }
            }
        }
        if (shopifyInventory != null && !variantDeltaMap.isEmpty()) {
            ShopifyInventoryService.afterCommit(() ->
                shopifyInventory.onReceivingSessionClose(tenantId, sessionId, locationId, variantDeltaMap));
        }

        return specs.size();
    }

    // ── Queries ───────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> getSession(UUID sessionId) {
        UUID tenantId = TenantContext.require();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT r.id, r.status, r.mode, r.reference, r.supplier_name, r.note, r.label_run_id, " +
            "       r.location_id, l.name AS location_name, " +
            "       r.received_by, r.created_at, r.finalized_at, " +
            "       (SELECT COUNT(*) FROM pieces p WHERE p.receipt_id = r.id) AS piece_count " +
            "FROM receipts r " +
            "LEFT JOIN locations l ON l.id = r.location_id " +
            "WHERE r.id = ? AND r.tenant_id = ? AND r.kind = 'inbound'",
            sessionId, tenantId);
        if (rows.isEmpty()) throw notFound("session");
        Map<String, Object> session = new LinkedHashMap<>(rows.get(0));
        session.put("lines", getLines(sessionId, tenantId));
        if (MODE_COUNT_ONLY.equals(session.get("mode")) && "finalized".equals(session.get("status"))) {
            session.put("shopify", shopifySync(sessionId, tenantId));
        }
        if (MODE_FACTORY.equals(session.get("mode")) && factoryReceiving != null) {
            session.put("factory", factoryReceiving.progress(tenantId, sessionId, (UUID) session.get("label_run_id")));
        }
        // 123ru7v2cc0: a stock take open at this session's location — the pieces received now join it (StockTakeDrift),
        // so the screen warns before finalize (non-blocking). Present only while the session isn't finalized and a take
        // is open there.
        if (!"finalized".equals(session.get("status")) && session.get("location_id") != null) {
            jdbc.query(
                "SELECT s.id, s.opened_at, l.name AS location_name FROM stock_take_sessions s " +
                "LEFT JOIN locations l ON l.id = s.location_id AND l.tenant_id = s.tenant_id " +
                "WHERE s.tenant_id = ? AND s.location_id = ? AND s.status = 'open' " +
                "ORDER BY s.opened_at DESC, s.id DESC LIMIT 1",
                rs -> {
                    Map<String, Object> take = new LinkedHashMap<>();
                    take.put("sessionId", rs.getObject("id", UUID.class));
                    take.put("openedAt", rs.getObject("opened_at", java.time.OffsetDateTime.class));
                    take.put("locationName", rs.getString("location_name"));
                    session.put("activeStockTake", take);
                },
                tenantId, session.get("location_id"));
        }
        return session;
    }

    /**
     * The count-only finished screen's "Shopify" line: units of this session's receiving claims
     * (trigger receiving_session, keyed by the session) per outcome. No claim rows yet → pending,
     * the after-commit sync hasn't written them.
     */
    private Map<String, Object> shopifySync(UUID sessionId, UUID tenantId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("applied", 0); out.put("pending", 0); out.put("failed", 0); out.put("skipped", 0);
        jdbc.query(
            "SELECT CASE WHEN status IN ('applied', 'superseded_by_seed') THEN 'applied' " +
            "            WHEN status IN ('shadow', 'pending') THEN 'pending' " +
            "            WHEN status = 'failed' THEN 'failed' ELSE 'skipped' END AS outcome, " +
            "       SUM(delta)::int AS units " +
            "FROM shopify_inventory_adjustments " +
            "WHERE tenant_id = ? AND trigger_type = 'receiving_session' AND trigger_id = ? " +
            "  AND status <> 'skipped_shopify_restocked' " +
            "GROUP BY 1",
            rs -> { out.put(rs.getString("outcome"), rs.getInt("units")); },
            tenantId, sessionId.toString());
        // S1b: returned units Shopify had already restocked — not sent again (per line, partial or whole variant).
        out.put("shopifyRestocked", jdbc.queryForObject(
            "SELECT COALESCE(SUM(shopify_restocked_units), 0)::int FROM receipt_lines WHERE receipt_id = ? AND tenant_id = ?",
            Integer.class, sessionId, tenantId));
        return out;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listSessions() {
        UUID tenantId = TenantContext.require();
        return jdbc.queryForList(
            "SELECT r.id, r.status, r.mode, r.reference, r.supplier_name, r.created_at, r.finalized_at, r.label_run_id, " +
            "       l.name AS location_name, " +
            // An open factory session has no lines yet: its units are its live scans.
            "       CASE WHEN r.mode = 'factory' AND r.status = 'open' " +
            "            THEN (SELECT count(*) FROM receipt_factory_scans s WHERE s.receipt_id = r.id AND s.undone_at IS NULL) " +
            "            ELSE COALESCE((SELECT SUM(rl.quantity) FROM receipt_lines rl WHERE rl.receipt_id = r.id), 0) END AS line_units, " +
            "       (SELECT COUNT(*) FROM pieces p WHERE p.receipt_id = r.id) AS piece_count " +
            "FROM receipts r " +
            "LEFT JOIN locations l ON l.id = r.location_id " +
            "WHERE r.tenant_id = ? AND r.kind = 'inbound' " +
            "ORDER BY r.created_at DESC",
            tenantId);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> getSessionPieces(UUID sessionId) {
        UUID tenantId = TenantContext.require();
        return jdbc.queryForList(
            "SELECT p.id, p.barcode, p.short_code, p.status, v.title AS variant_title, pr.title AS product_title " +
            "FROM pieces p " +
            "JOIN variants v  ON v.id  = p.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE p.receipt_id = ? AND p.tenant_id = ? " +
            "ORDER BY p.created_at",
            sessionId, tenantId);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> searchVariants(String query) {
        UUID tenantId = TenantContext.require();
        String pattern = "%" + query.toLowerCase() + "%";
        return jdbc.queryForList(
            "SELECT v.id, v.title, v.sku, p.title AS product_title " +
            "FROM variants v " +
            "JOIN products p ON p.id = v.product_id " +
            "WHERE v.tenant_id = ? AND p.status = 'active' " +
            "  AND NOT " + com.traceability.catalog.VariantDeletion.hiddenSql("v") + " " +
            "  AND (LOWER(v.sku) LIKE ? OR LOWER(v.title) LIKE ? OR LOWER(p.title) LIKE ?) " +
            "ORDER BY v.sku NULLS LAST, v.title " +
            "LIMIT 20",
            tenantId, pattern, pattern, pattern);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private List<Map<String, Object>> getLines(UUID sessionId, UUID tenantId) {
        return jdbc.queryForList(
            "SELECT rl.id, rl.variant_id, v.title AS variant_title, v.sku, " +
            "       p.title AS product_title, rl.quantity, rl.return_source, rl.shopify_restocked_units, " +
            "       (SELECT o.number FROM orders o WHERE o.id = rl.return_order_id AND o.tenant_id = rl.tenant_id) " +
            "         AS return_order_number, " +
            "       (SELECT COUNT(*) FROM pieces pc " +
            "        WHERE pc.receipt_id = rl.receipt_id " +
            "          AND pc.variant_id = rl.variant_id " +
            "          AND pc.tenant_id  = rl.tenant_id) AS piece_count " +
            "FROM receipt_lines rl " +
            "JOIN variants v ON v.id = rl.variant_id " +
            "JOIN products p ON p.id = v.product_id " +
            "WHERE rl.receipt_id = ? AND rl.tenant_id = ? " +
            "ORDER BY rl.created_at",
            sessionId, tenantId);
    }

    private void requireOpen(UUID sessionId, UUID tenantId) {
        requireOpen(sessionId, tenantId, false);
    }

    /** Open, and not a factory session — factory receiving takes scans, never lines. */
    private void requireOpenWithLines(UUID sessionId, UUID tenantId) {
        requireOpen(sessionId, tenantId, false);
        if (MODE_FACTORY.equals(modeOf(sessionId, tenantId))) throw LabelCodeException.factorySessionNoLines();
    }

    private String modeOf(UUID sessionId, UUID tenantId) {
        List<String> mode = jdbc.queryForList(
            "SELECT mode FROM receipts WHERE id = ? AND tenant_id = ? AND kind = 'inbound'", String.class, sessionId, tenantId);
        return mode.isEmpty() ? null : mode.get(0);
    }

    private void requireOpen(UUID sessionId, UUID tenantId, boolean forUpdate) {
        List<String> rows = jdbc.queryForList(
            "SELECT status FROM receipts WHERE id = ? AND tenant_id = ? AND kind = 'inbound'" +
            (forUpdate ? " FOR UPDATE" : ""),
            String.class, sessionId, tenantId);
        if (rows.isEmpty()) throw notFound("session");
        if (!"open".equals(rows.get(0))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Session is already finalized and cannot be modified");
        }
    }

    private ResponseStatusException notFound(String what) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Receiving " + what + " not found");
    }
}
