package com.traceability.portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.integrations.shopify.ReturnsWriteResponse;
import com.traceability.integrations.shopify.ShopifyExchangeHoldGateway;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyStoreDisconnectedException;
import com.traceability.integrations.shopify.ShopifyStoreNeedsReauthException;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.VariantStockService;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/**
 * Returns → Shopify R4 (V287, approved 2026-12-08) — a Traced exchange's replacement as the EXCHANGE LINE of the
 * return Traced creates in Shopify, put aside at the Traced Main location from submit until Traced ships it. The ONE
 * writer of {@code shopify_exchange_holds}; every Shopify write goes through {@link ShopifyExchangeHoldGateway}.
 *
 * <p>The create itself is ShopifyReturnSyncService's (same claim, same read-back): it asks {@link #plan} for the
 * exchange lines (price rule: discount = variant price − (Shopify's paid price of the returned line + Traced's frozen
 * price difference); negative → no discount, {@code unmatched}; never a fee), sends them with the returned lines, and
 * hands the answer to {@link #recordCycle}. Then {@link #advance} — on every sync of the request — takes each hold
 * cycle step by step: process the exchange lines → read back (order line, price, fulfillment order) → move the FO to
 * the Traced Main location (only Main; only when Traced's own stock check passes) → hold it (OTHER, traced-exchange).
 * {@link #undo} cancels the exchange line (refundCreate restockType CANCEL) on every end before dispatch.
 *
 * <p>Every write: a {@code shopify_return_actions} claim first, ONE attempt, no transaction open during the call; an
 * unclear answer is NEVER re-sent — settled at once by reading Shopify, else needs_review (the hold row states it);
 * a definite failure is retried by later syncs up to {@link ShopifyReturnSyncRules#MAX_ATTEMPTS}.
 */
@Service
public class ShopifyExchangeHoldService {

    private static final Logger log = LoggerFactory.getLogger(ShopifyExchangeHoldService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The three write scopes R4 needs on the store's token. */
    public static final List<String> REQUIRED_SCOPES =
        List.of("write_returns", "write_orders", "write_merchant_managed_fulfillment_orders");

    /** Two prices closer than this are the same (Shopify rounds a percent; an amount is exact). */
    static final BigDecimal PRICE_TOLERANCE = new BigDecimal("0.01");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ShopifyExchangeHoldGateway gw;
    private final ShopifyTokenProvider tokens;

    public ShopifyExchangeHoldService(JdbcTemplate jdbc, PlatformTransactionManager txm, ShopifyExchangeHoldGateway gw,
                                      ShopifyTokenProvider tokens) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.gw = gw;
        this.tokens = tokens;
    }

    // ── the decision ────────────────────────────────────────────────────────────────────────────

    /**
     * Does a NEW exchange request on {@code orderId} get a hold? Decided once, when the request is made, on the
     * caller's connection / transaction: the tenant's R4 switch on (with its since), "Create returns in Shopify" on,
     * the tenant listed for it ({@code listed}), and the order's connected store's token holds all three write scopes.
     */
    public static boolean decide(JdbcTemplate jdbc, UUID tenantId, UUID orderId, boolean listed) {
        if (!listed || orderId == null) return false;
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT t.shopify_exchange_hold_enabled AND t.shopify_exchange_hold_since IS NOT NULL " +
            "         AND t.shopify_returns_sync_enabled AND t.shopify_returns_sync_since IS NOT NULL AS on, " +
            "       st.access_token_scopes, st.status::text AS store_status, o.external_id " +
            "FROM tenants t JOIN merchant_orders o ON o.tenant_id = t.id AND o.id = ? " +
            "LEFT JOIN stores st ON st.id = o.store_id AND st.tenant_id = t.id WHERE t.id = ?", orderId, tenantId);
        if (rows.isEmpty()) return false;
        Map<String, Object> r = rows.get(0);
        if (!Boolean.TRUE.equals(r.get("on")) || !"connected".equals(r.get("store_status"))) return false;
        String ext = (String) r.get("external_id");
        if (ext == null || !ext.startsWith("gid://shopify/Order/")) return false;
        return scopesGranted((String) r.get("access_token_scopes"));
    }

    public static boolean scopesGranted(String scopes) {
        return REQUIRED_SCOPES.stream().allMatch(s -> ShopifyGateway.isScopeGranted(s, scopes));
    }

    /**
     * Serialises the stock decision for these replacement variants (one transaction-scoped advisory lock per tenant +
     * variant, taken in a fixed order): first come, first served between two submits / approvals of the last unit.
     */
    public static void lockVariants(JdbcTemplate jdbc, UUID tenantId, Collection<UUID> variants) {
        new TreeSet<>(variants.stream().filter(Objects::nonNull).map(UUID::toString).toList()).forEach(v ->
            jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(? || ':exchange-hold:' || ?, 0))",
                Object.class, tenantId.toString(), v));
    }

    // ── the plan (before the create's claim) ───────────────────────────────────────────────────

    /** One replacement unit of the cycle being created. */
    /**
     * R4d — Traced releases the request's hold now (auto-release after N days without approval): its units are undone
     * in Shopify and its return ended by the next sync. Runs in the caller's transaction; true when it changed
     * anything (the caller nudges the sync after commit). Never sends anything.
     */
    public static boolean release(JdbcTemplate jdbc, UUID tenantId, UUID requestId, String reason) {
        int n = jdbc.update("UPDATE return_requests SET shopify_hold_released_at = now() WHERE id = ? AND tenant_id = ? " +
            "AND shopify_exchange_hold AND shopify_hold_released_at IS NULL", requestId, tenantId);
        if (n == 1) {
            new ReturnRequestLifecycle(jdbc).event(tenantId, requestId, "shopify_exchange_released_by_traced", null,
                ReturnRequestLifecycle.meta("reason", reason));
        }
        return n == 1;
    }

    /**
     * R4d — the request's lines changed (merge, add item) or it was approved after an auto-release: when it already
     * has a cycle in Shopify, that cycle is released and a FRESH return with every line is held again once the old one
     * is ended (ShopifyReturnSyncService#freshCycle). A request with no cycle yet needs nothing — its create reads the
     * lines when it runs. Runs in the caller's transaction; true when the caller should nudge the sync after commit.
     */
    public static boolean holdAgain(JdbcTemplate jdbc, UUID tenantId, UUID requestId, String reason) {
        Boolean held = jdbc.queryForObject(
            "SELECT shopify_exchange_hold AND EXISTS (SELECT 1 FROM shopify_exchange_holds h WHERE h.tenant_id = rr.tenant_id " +
            "  AND h.request_id = rr.id) FROM return_requests rr WHERE rr.id = ? AND rr.tenant_id = ?",
            Boolean.class, requestId, tenantId);
        if (!Boolean.TRUE.equals(held)) {
            // Released before Traced created anything in Shopify: the hold simply resumes — the create reads every line.
            int n = jdbc.update("UPDATE return_requests SET shopify_hold_released_at = NULL WHERE id = ? AND tenant_id = ? " +
                "AND shopify_exchange_hold AND shopify_hold_released_at IS NOT NULL AND shopify_return_gid IS NULL",
                requestId, tenantId);
            if (n == 1) new ReturnRequestLifecycle(jdbc).event(tenantId, requestId, "shopify_exchange_rehold_wanted", null,
                ReturnRequestLifecycle.meta("reason", reason));
            return n == 1;
        }
        jdbc.update("UPDATE return_requests SET shopify_hold_released_at = COALESCE(shopify_hold_released_at, now()) " +
            "WHERE id = ? AND tenant_id = ?", requestId, tenantId);
        new ReturnRequestLifecycle(jdbc).event(tenantId, requestId, "shopify_exchange_rehold_wanted", null,
            ReturnRequestLifecycle.meta("reason", reason));
        return true;
    }

    public record Unit(UUID itemId, UUID variantId, String variantGid, BigDecimal variantPrice,
                       BigDecimal expected, BigDecimal discount, String priceStatus) {}

    public record Plan(List<ShopifyExchangeHoldGateway.ExchangeLineIn> lines, List<Unit> units) {}

    /** Thrown when the plan can't be made now (a price can't be read) — the create is retried later. */
    public static class PlanUnavailable extends RuntimeException {
        PlanUnavailable(String m) { super(m); }
    }

    /**
     * The exchange lines of the request's still-coming items (one unit each). {@code returnedLineOf}: item id → the
     * Shopify LineItem gid of the item coming back. Reads Shopify (prices) — never inside a transaction.
     */
    public Plan plan(UUID tenantId, UUID requestId, String reference, String shopDomain, String token,
                     Map<UUID, String> returnedLineOf) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("plan reads Shopify — never inside a transaction");
        }
        record Row(UUID item, UUID variant, String variantGid) {}
        List<Row> rows = inTenant(tenantId, () -> jdbc.query(
            "SELECT i.id, i.replacement_variant_id, v.external_id FROM return_request_items i " +
            "JOIN variants v ON v.id = i.replacement_variant_id AND v.tenant_id = i.tenant_id " +
            "WHERE i.request_id = ? AND i.tenant_id = ? AND i.item_status <> 'not_coming' " +
            "ORDER BY i.created_at, i.id",
            (rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)),
            requestId, tenantId));
        if (rows.isEmpty()) throw new PlanUnavailable("no replacement");
        for (Row r : rows) {
            if (r.variantGid() == null || !r.variantGid().startsWith("gid://shopify/ProductVariant/")) {
                throw new PlanUnavailable("replacement not in Shopify");
            }
        }
        Map<String, BigDecimal> diffs = inTenant(tenantId, () -> priceDifferences(tenantId, requestId));
        Set<String> ids = new LinkedHashSet<>();
        for (Row r : rows) {
            ids.add(r.variantGid());
            String returned = returnedLineOf.get(r.item());
            if (returned != null) ids.add(returned);
        }
        Map<String, BigDecimal> prices = gw.prices(shopDomain, token, new ArrayList<>(ids));
        List<Unit> units = new ArrayList<>();
        List<ShopifyExchangeHoldGateway.ExchangeLineIn> lines = new ArrayList<>();
        for (Row r : rows) {
            BigDecimal variantPrice = prices.get(r.variantGid());
            if (variantPrice == null) throw new PlanUnavailable("replacement price unreadable");
            String returned = returnedLineOf.get(r.item());
            BigDecimal paid = returned == null ? null : prices.get(returned);
            Unit u = price(r.item(), r.variant(), r.variantGid(), variantPrice, paid,
                diffs.getOrDefault(r.item().toString(), diffs.get("*")));
            units.add(u);
            lines.add(new ShopifyExchangeHoldGateway.ExchangeLineIn(u.variantGid(), 1, u.discount(),
                ShopifyReturnSyncRules.marker(reference) + " exchange price", "EGP"));
        }
        return new Plan(List.copyOf(lines), List.copyOf(units));
    }

    /**
     * THE price rule (approved 2026-12-08): target = Shopify's paid price of the returned line + Traced's frozen price
     * difference (0 when none); discount = variant price − target. Negative → no discount, {@code unmatched} (Shopify
     * then asks the customer for more than Traced does; the drawer says so). An unknown paid price → no discount,
     * unmatched. Never a fee.
     */
    static Unit price(UUID item, UUID variant, String variantGid, BigDecimal variantPrice, BigDecimal paid,
                      BigDecimal frozenDifference) {
        if (paid == null) {
            return new Unit(item, variant, variantGid, variantPrice, variantPrice, null, "unmatched");
        }
        BigDecimal target = paid.add(frozenDifference == null ? BigDecimal.ZERO : frozenDifference)
            .setScale(2, RoundingMode.HALF_UP);
        BigDecimal discount = variantPrice.subtract(target).setScale(2, RoundingMode.HALF_UP);
        if (discount.signum() < 0) {
            return new Unit(item, variant, variantGid, variantPrice, variantPrice, null, "unmatched");
        }
        return new Unit(item, variant, variantGid, variantPrice, target, discount.signum() == 0 ? null : discount,
            "matched");
    }

    /** item id (or "*" for a one-line request's row-level difference) → Traced's frozen price difference. */
    private Map<String, BigDecimal> priceDifferences(UUID tenantId, UUID requestId) {
        Map<String, BigDecimal> out = new HashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT price_difference, lines::text AS lines FROM return_request_amounts WHERE request_id = ? AND tenant_id = ?",
            requestId, tenantId);
        if (rows.isEmpty()) return out;
        Object row = rows.get(0).get("price_difference");
        if (row != null) out.put("*", (BigDecimal) row);
        try {
            for (JsonNode l : MAPPER.readTree((String) rows.get(0).get("lines"))) {
                String key = l.path("key").asText("");
                String d = l.path("priceDifference").asText(null);
                if (!key.isEmpty() && d != null && !"null".equals(d)) out.put(key, new BigDecimal(d));
            }
        } catch (Exception ignored) {
            // an unreadable breakdown falls back to the row-level difference
        }
        return out;
    }

    // ── the cycle (after the create answered) ──────────────────────────────────────────────────

    /**
     * Records the new cycle's hold rows (state 'created'): the create's exchange lines matched to the plan's units by
     * variant, in order. A unit Shopify didn't echo keeps a null exchange line (the read-back fills it).
     */
    public void recordCycle(UUID tenantId, UUID requestId, String returnGid, Plan plan, JsonNode createPayload) {
        Map<String, Deque<String>> byVariant = new HashMap<>();
        for (JsonNode x : createPayload.path("return").path("exchangeLineItems").path("nodes")) {
            byVariant.computeIfAbsent(x.path("variant").path("id").asText(""), k -> new ArrayDeque<>())
                .add(x.path("id").asText());
        }
        inTenant(tenantId, () -> {
            Integer cycle = jdbc.queryForObject(
                "SELECT COALESCE(MAX(cycle), 0) + 1 FROM shopify_exchange_holds WHERE tenant_id = ? AND request_id = ?",
                Integer.class, tenantId, requestId);
            for (Unit u : plan.units()) {
                Deque<String> q = byVariant.get(u.variantGid());
                String xl = q == null ? null : q.poll();
                jdbc.update(
                    "INSERT INTO shopify_exchange_holds (tenant_id, request_id, item_id, cycle, variant_id, return_gid, " +
                    "    exchange_line_gid, expected_unit_price, applied_discount, price_status) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    tenantId, requestId, u.itemId(), cycle, u.variantId(), returnGid, xl, u.expected(), u.discount(),
                    "unmatched".equals(u.priceStatus()) ? "unmatched" : null);
            }
            new ReturnRequestLifecycle(jdbc).event(tenantId, requestId, "shopify_exchange_created", null,
                ReturnRequestLifecycle.meta("units", plan.units().size(), "cycle", cycle));
            return null;
        });
    }

    /**
     * The create's answer was lost and the return was found by its marker: records the cycle from Shopify's own view
     * of the return (the same plan, so the same expected prices). False when it can't be done now (retried next sync).
     */
    public boolean adopt(UUID tenantId, UUID requestId, String returnGid, Map<UUID, String> returnedLineOf) {
        noTx();
        Ctx c = inTenant(tenantId, () -> ctx(tenantId, requestId));
        if (c == null) return false;
        String token = token(c);
        if (token == null) return false;
        JsonNode state = read(c, token, returnGid);
        if (state == null) return false;
        Plan plan;
        try {
            plan = plan(tenantId, requestId, c.reference(), c.shopDomain(), token, returnedLineOf);
        } catch (RuntimeException e) {
            log.warn("Shopify exchange hold: adopt plan failed tenant={} request={} cause={}", tenantId, requestId,
                e.getClass().getSimpleName());
            return false;
        }
        com.fasterxml.jackson.databind.node.ObjectNode wrapped = MAPPER.createObjectNode();
        wrapped.set("return", state);
        recordCycle(tenantId, requestId, returnGid, plan, wrapped);
        return true;
    }

    // ── advance: process → read back → move → hold ─────────────────────────────────────────────

    record Hold(UUID id, UUID itemId, int cycle, UUID variantId, String returnGid, String exchangeLineGid,
                String orderLineGid, String foGid, String foLocationGid, String holdGid, String state,
                BigDecimal expected, String priceStatus, String fulfillmentGid) {}

    record Ctx(UUID tenantId, UUID requestId, String reference, String status, String orderGid, UUID storeId,
               String shopDomain, String mainGid) {}

    private Ctx ctx(UUID tenantId, UUID requestId) {
        List<Ctx> rows = jdbc.query(
            "SELECT rr.reference, rr.status::text AS status, mo.external_id, mo.store_id, st.shop_domain, " +
            "       (SELECT l.shopify_location_id FROM locations l WHERE l.tenant_id = rr.tenant_id AND l.is_fulfillment " +
            "          AND l.shopify_location_id IS NOT NULL LIMIT 1) AS main_gid " +
            "FROM return_requests rr JOIN merchant_orders mo ON mo.id = rr.order_id AND mo.tenant_id = rr.tenant_id " +
            "LEFT JOIN stores st ON st.id = mo.store_id AND st.tenant_id = rr.tenant_id " +
            "WHERE rr.id = ? AND rr.tenant_id = ?",
            (rs, n) -> new Ctx(tenantId, requestId, rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getObject(4, UUID.class), rs.getString(5), rs.getString(6)),
            requestId, tenantId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The current (latest) cycle's rows. */
    List<Hold> holds(UUID tenantId, UUID requestId) {
        return jdbc.query(
            "SELECT id, item_id, cycle, variant_id, return_gid, exchange_line_gid, order_line_gid, fo_gid, fo_location_gid, " +
            "       hold_gid, state, expected_unit_price, price_status, fulfillment_gid " +
            "FROM shopify_exchange_holds WHERE tenant_id = ? AND request_id = ? " +
            "  AND cycle = (SELECT MAX(cycle) FROM shopify_exchange_holds WHERE tenant_id = ? AND request_id = ?) " +
            "ORDER BY created_at, id",
            (rs, n) -> new Hold(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3),
                rs.getObject(4, UUID.class), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                rs.getString(9), rs.getString(10), rs.getString(11), rs.getBigDecimal(12), rs.getString(13),
                rs.getString(14)),
            tenantId, requestId, tenantId, requestId);
    }

    /**
     * The next steps of the current cycle while its rows are 'created' (never past a step that isn't confirmed).
     * Returns true when the price read back differs from what Traced asked for (the caller marks needs_review — the
     * hold is kept). Must run with no transaction open.
     */
    public boolean advance(UUID tenantId, UUID requestId) {
        noTx();
        Ctx c = inTenant(tenantId, () -> ctx(tenantId, requestId));
        if (c == null) return false;
        List<Hold> rows = inTenant(tenantId, () -> holds(tenantId, requestId));
        if (rows.stream().noneMatch(h -> "created".equals(h.state()))) return false;
        String token = token(c);
        if (token == null) return false;
        String returnGid = rows.get(0).returnGid();

        // 1. process the exchange lines (they become order lines + a fulfillment order, AWAITING_PAYMENT)
        String xKey = "x:" + returnGid;
        String xStatus = actionStatus(c, "exchange_process", xKey);
        if (!"applied".equals(xStatus) && !"resolved".equals(xStatus)) {
            Map<String, Integer> lines = new LinkedHashMap<>();
            JsonNode state = null;
            for (Hold h : rows) {
                if (h.exchangeLineGid() == null) {
                    state = state != null ? state : read(c, token, returnGid);
                    if (state == null) return false;
                    fillExchangeLines(c, rows, state);
                    rows = inTenant(tenantId, () -> holds(tenantId, requestId));
                    break;
                }
            }
            for (Hold h : rows) if (h.exchangeLineGid() != null) lines.merge(h.exchangeLineGid(), 1, Integer::sum);
            if (lines.isEmpty()) return false;
            if (!claim(c, "exchange_process", xKey)) return false;
            ReturnsWriteResponse r = call(() -> gw.returnProcessExchange(c.shopDomain(), token, returnGid, lines));
            if (!settle(c, "exchange_process", xKey, r, () -> {
                    JsonNode s = read(c, token, returnGid);
                    return s != null && allProcessed(s);
                }, rows, "process_failed")) {
                return false;
            }
        }

        // 2. read back: the order line each exchange line became, its price, its fulfillment order
        JsonNode state = read(c, token, returnGid);
        if (state == null) return false;
        fillExchangeLines(c, rows, state);
        rows = inTenant(tenantId, () -> holds(tenantId, requestId));
        boolean mismatch = readBack(c, rows, state);
        rows = inTenant(tenantId, () -> holds(tenantId, requestId));
        if (rows.stream().anyMatch(h -> "created".equals(h.state()) && h.foGid() == null)) return mismatch;  // FO not there yet

        // 3. move each FO to the Traced Main location (only there; only with Traced's own stock check passed)
        Map<String, List<Hold>> byFo = new LinkedHashMap<>();
        for (Hold h : rows) if ("created".equals(h.state())) byFo.computeIfAbsent(h.foGid(), k -> new ArrayList<>()).add(h);
        for (Map.Entry<String, List<Hold>> e : byFo.entrySet()) {
            String fo = e.getKey();
            List<Hold> hs = e.getValue();
            if (c.mainGid() != null && !c.mainGid().equals(hs.get(0).foLocationGid())) {
                if (!inTenant(tenantId, () -> stockAllows(tenantId, hs))) {
                    markRows(c, hs, null, "not_moved_out_of_stock");
                } else {
                    String key = "fo:" + fo;
                    String st = actionStatus(c, "fo_move", key);
                    if (!"applied".equals(st)) {
                        if (!claim(c, "fo_move", key)) continue;
                        ReturnsWriteResponse r = call(() -> gw.fulfillmentOrderMove(c.shopDomain(), token, fo, c.mainGid()));
                        String moved = r.ok() ? r.payload().path("movedFulfillmentOrder").path("id").asText("") : "";
                        if (!settle(c, "fo_move", key, r, () -> {
                                JsonNode s = read(c, token, returnGid);
                                return s != null && foAt(s, hs, c.mainGid()) != null;
                            }, hs, "move_failed")) {
                            continue;
                        }
                        String newFo = !moved.isEmpty() ? moved : fo;
                        inTenant(tenantId, () -> jdbc.update(
                            "UPDATE shopify_exchange_holds SET fo_gid = ?, fo_location_gid = ?, updated_at = now() " +
                            "WHERE tenant_id = ? AND id = ANY(?::uuid[])", newFo, c.mainGid(), tenantId, ids(hs)));
                    }
                }
            }
        }
        rows = inTenant(tenantId, () -> holds(tenantId, requestId));

        // 4. hold each FO (ours: OTHER, traced-exchange) — unless it already carries our hold
        byFo.clear();
        for (Hold h : rows) if ("created".equals(h.state())) byFo.computeIfAbsent(h.foGid(), k -> new ArrayList<>()).add(h);
        JsonNode now = byFo.isEmpty() ? null : read(c, token, returnGid);
        for (Map.Entry<String, List<Hold>> e : byFo.entrySet()) {
            String fo = e.getKey();
            List<Hold> hs = e.getValue();
            String existing = now == null ? null : ourHold(now, fo);
            if (existing != null) {
                markHeld(c, hs, existing);
                continue;
            }
            String key = "fo:" + fo;
            if (!claim(c, "fo_hold", key)) continue;
            ReturnsWriteResponse r = call(() -> gw.fulfillmentOrderHold(c.shopDomain(), token, fo,
                ShopifyReturnSyncRules.marker(c.reference()) + " · exchange item kept aside until Traced ships it"));
            String holdId = r.ok() ? r.payload().path("fulfillmentHold").path("id").asText("") : "";
            String[] found = {holdId};
            if (!settle(c, "fo_hold", key, r, () -> {
                    JsonNode s = read(c, token, returnGid);
                    found[0] = s == null ? null : ourHold(s, fo);
                    return found[0] != null;
                }, hs, "hold_failed")) {
                continue;
            }
            markHeld(c, hs, found[0] == null || found[0].isEmpty() ? null : found[0]);
        }
        return mismatch;
    }

    private void fillExchangeLines(Ctx c, List<Hold> rows, JsonNode state) {
        Map<String, Deque<String>> byVariant = new HashMap<>();
        Set<String> known = new HashSet<>();
        for (Hold h : rows) if (h.exchangeLineGid() != null) known.add(h.exchangeLineGid());
        for (JsonNode x : state.path("exchangeLineItems").path("nodes")) {
            if (known.contains(x.path("id").asText())) continue;
            byVariant.computeIfAbsent(x.path("variant").path("id").asText(""), k -> new ArrayDeque<>()).add(x.path("id").asText());
        }
        inTenant(c.tenantId(), () -> {
            for (Hold h : rows) {
                if (h.exchangeLineGid() != null) continue;
                String gid = jdbc.queryForObject("SELECT external_id FROM variants WHERE id = ? AND tenant_id = ?",
                    String.class, h.variantId(), c.tenantId());
                Deque<String> q = byVariant.get(gid);
                String xl = q == null ? null : q.poll();
                if (xl != null) {
                    jdbc.update("UPDATE shopify_exchange_holds SET exchange_line_gid = ?, updated_at = now() " +
                        "WHERE id = ? AND tenant_id = ?", xl, h.id(), c.tenantId());
                }
            }
            return null;
        });
    }

    /** Fills order line / price / FO per row; true when a price differs from what Traced asked for. */
    private boolean readBack(Ctx c, List<Hold> rows, JsonNode state) {
        boolean[] mismatch = {false};
        inTenant(c.tenantId(), () -> {
            for (Hold h : rows) {
                if (!"created".equals(h.state()) || h.exchangeLineGid() == null) continue;
                JsonNode x = exchangeLine(state, h.exchangeLineGid());
                if (x == null) continue;
                JsonNode li = x.path("lineItems").path(0);
                String lineGid = li.path("id").asText(null);
                if (lineGid == null) continue;
                String priceStatus = h.priceStatus();
                if (priceStatus == null || "matched".equals(priceStatus)) {
                    String amount = li.path("discountedUnitPriceAfterAllDiscountsSet").path("shopMoney").path("amount").asText(null);
                    BigDecimal actual = amount == null ? null : new BigDecimal(amount);
                    boolean same = actual != null && h.expected() != null
                        && actual.subtract(h.expected()).abs().compareTo(PRICE_TOLERANCE) <= 0;
                    priceStatus = same ? "matched" : "mismatch";
                    if (!same) mismatch[0] = true;
                }
                String[] fo = foOfLine(state, lineGid);
                jdbc.update(
                    "UPDATE shopify_exchange_holds SET order_line_gid = ?, price_status = ?, " +
                    "    fo_gid = COALESCE(?, fo_gid), fo_line_gid = COALESCE(?, fo_line_gid), " +
                    "    fo_location_gid = COALESCE(?, fo_location_gid), updated_at = now() " +
                    "WHERE id = ? AND tenant_id = ?",
                    lineGid, priceStatus, fo[0], fo[1], fo[2], h.id(), c.tenantId());
                // The ingest may have stored the line before Traced knew it — it is the replacement's, never the order's.
                jdbc.update("UPDATE order_items SET quantity = 0 WHERE tenant_id = ? AND external_id = ? AND quantity <> 0",
                    c.tenantId(), lineGid);
            }
            return null;
        });
        return mismatch[0];
    }

    /** Traced's own stock check before a move: the replacement isn't over-committed (this request counted). */
    private boolean stockAllows(UUID tenantId, List<Hold> hs) {
        VariantStockService stock = new VariantStockService(jdbc);
        Map<UUID, VariantStockService.VariantStock> all = stock.computeAll();
        for (Hold h : hs) {
            if (stock.forVariant(all, h.variantId()).available() < 0) return false;
        }
        return true;
    }

    private void markHeld(Ctx c, List<Hold> hs, String holdGid) {
        inTenant(c.tenantId(), () -> {
            jdbc.update("UPDATE shopify_exchange_holds SET state = 'held', hold_gid = COALESCE(?, hold_gid), " +
                "    held_at = now(), state_reason = NULL, updated_at = now() " +
                "WHERE tenant_id = ? AND id = ANY(?::uuid[]) AND state = 'created'", holdGid, c.tenantId(), ids(hs));
            new ReturnRequestLifecycle(jdbc).event(c.tenantId(), c.requestId(), "shopify_exchange_held", null,
                ReturnRequestLifecycle.meta("units", hs.size()));
            return null;
        });
    }

    /** {@code state} null = keep the state, only record why (a step skipped / waiting). */
    private void markRows(Ctx c, List<Hold> hs, String state, String reason) {
        inTenant(c.tenantId(), () -> jdbc.update(
            "UPDATE shopify_exchange_holds SET state = COALESCE(?, state), state_reason = ?, updated_at = now() " +
            "WHERE tenant_id = ? AND id = ANY(?::uuid[])", state, reason, c.tenantId(), ids(hs)));
    }

    // ── dispatch: release ours + AWAITING_PAYMENT → fulfillmentCreate ──────────────────────────

    /** The request's replacement ORDER (G4b / Lookup: replacement_order_id; Bosta: its exchanges row's outbound order). */
    static final String REPLACEMENT_ORDER_SQL =
        "COALESCE(rr.replacement_order_id, (SELECT x.outbound_order_id FROM exchanges x WHERE x.tenant_id = rr.tenant_id " +
        "          AND x.return_request_id = rr.id AND x.outbound_order_id IS NOT NULL ORDER BY x.created_at DESC LIMIT 1))";

    /**
     * The replacement LEFT Traced custody: its forward leg moved past 'created', or one of its pieces is with the
     * courier / delivered. The fulfilment at dispatch hangs on this (every dispatch path: pickup, Bosta webhook,
     * inferred handover, Lookup — the Step 5a signal nudges the sync, the sweep catches a missed one).
     */
    /** The latest cycle still has a line Shopify hasn't processed into an order line (state 'created'). */
    public boolean awaitingProcess(UUID tenantId, UUID requestId) {
        return inTenant(tenantId, () -> holds(tenantId, requestId)).stream().anyMatch(h -> "created".equals(h.state()));
    }

    public boolean replacementLeft(UUID tenantId, UUID requestId) {
        return Boolean.TRUE.equals(inTenant(tenantId, () -> jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM return_requests rr " +
            "  CROSS JOIN LATERAL (SELECT " + REPLACEMENT_ORDER_SQL + " AS oid) ro " +
            "  WHERE rr.id = ? AND rr.tenant_id = ? AND ro.oid IS NOT NULL AND ( " +
            "    EXISTS (SELECT 1 FROM shipments s JOIN shipment_status_history h ON h.shipment_id = s.id " +
            "            WHERE s.tenant_id = rr.tenant_id AND s.order_id = ro.oid AND s.shipment_leg = 'forward' " +
            "              AND h.internal_state <> 'created') " +
            "    OR EXISTS (SELECT 1 FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id AND oi.tenant_id = a.tenant_id " +
            "               JOIN pieces p ON p.id = a.piece_id AND p.tenant_id = a.tenant_id " +
            "               WHERE a.tenant_id = rr.tenant_id AND oi.order_id = ro.oid AND a.status IN ('active', 'packed', 'released') " +
            "                 AND p.status::text IN ('with_courier', 'delivered'))))",
            Boolean.class, requestId, tenantId)));
    }

    /** [tracking number, company] of the replacement's newest live forward leg; null when none yet. */
    private String[] trackingOf(UUID tenantId, UUID requestId) {
        List<String[]> rows = jdbc.query(
            "SELECT s.tracking_number, CASE WHEN s.provider = 'bosta' THEN 'Bosta' " +
            "                               ELSE COALESCE(s.carrier_name, rr.manual_carrier_name) END " +
            "FROM return_requests rr CROSS JOIN LATERAL (SELECT " + REPLACEMENT_ORDER_SQL + " AS oid) ro " +
            "JOIN shipments s ON s.tenant_id = rr.tenant_id AND s.order_id = ro.oid AND s.shipment_leg = 'forward' " +
            "WHERE rr.id = ? AND rr.tenant_id = ? AND s.tracking_number IS NOT NULL " +
            "  AND s.internal_state::text NOT IN ('cancelled', 'terminated') " +
            "ORDER BY s.created_at DESC, s.id DESC LIMIT 1",
            (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, requestId, tenantId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * The replacement left: for each fulfillment order of the cycle, release Traced's own hold (traced-exchange) and an
     * AWAITING_PAYMENT hold — NEVER any other — then fulfillmentCreate with the replacement's tracking number
     * (notifyCustomer false). This is the eleventh named stock write: it takes the unit out of Shopify at Main (Step 5a
     * is skipped for these pieces). A hold Traced may not release, a refusal after every attempt or an unconfirmed
     * answer → 'fulfil_failed' (LOW alert + the drawer's "Fulfil this in Shopify"); never a Step 5a fallback — Main
     * reconcile counts the unit until Shopify fulfils it. A unit a person fulfilled in Shopify → 'fulfilled_in_shopify'.
     */
    public void fulfil(UUID tenantId, UUID requestId) {
        noTx();
        Ctx c = inTenant(tenantId, () -> ctx(tenantId, requestId));
        if (c == null) return;
        List<Hold> rows = inTenant(tenantId, () -> holds(tenantId, requestId));
        if (rows.stream().noneMatch(h -> Set.of("created", "held", "hold_failed", "fulfil_failed").contains(h.state()))) return;
        String token = token(c);
        if (token == null) return;
        String returnGid = rows.get(0).returnGid();
        JsonNode state = read(c, token, returnGid);
        if (state == null) return;
        fillExchangeLines(c, rows, state);
        rows = inTenant(tenantId, () -> holds(tenantId, requestId));
        readBack(c, rows, state);
        rows = inTenant(tenantId, () -> holds(tenantId, requestId));
        String[] tracking = inTenant(tenantId, () -> trackingOf(tenantId, requestId));

        Map<String, List<Hold>> byFo = new LinkedHashMap<>();
        for (Hold h : rows) {
            if (!Set.of("created", "held", "hold_failed", "fulfil_failed").contains(h.state())) continue;
            if (h.orderLineGid() == null) continue;   // the line isn't there yet — later
            String[] fo = foOfLine(state, h.orderLineGid());
            if (fo[0] == null) {
                // No open fulfillment order carries the line any more: a person fulfilled it in Shopify.
                JsonNode li = lineItem(state, h.orderLineGid());
                if (li != null && li.path("currentQuantity").asInt(1) > 0) markFulfilledInShopify(c, h);
                continue;
            }
            byFo.computeIfAbsent(fo[0], k -> new ArrayList<>()).add(h);
        }
        if (tracking == null || tracking[0] == null) {
            if (!byFo.isEmpty()) markRows(c, byFo.values().stream().flatMap(List::stream).toList(), null, "waiting_for_tracking");
            return;
        }
        for (Map.Entry<String, List<Hold>> e : byFo.entrySet()) {
            String fo = e.getKey();
            List<Hold> hs = e.getValue();
            List<String> releasable = new ArrayList<>();
            boolean foreign = false;
            for (JsonNode f : state.path("order").path("fulfillmentOrders").path("nodes")) {
                if (!fo.equals(f.path("id").asText())) continue;
                for (JsonNode h : f.path("fulfillmentHolds")) {
                    if (releasable(h)) releasable.add(h.path("id").asText());
                    else foreign = true;
                }
            }
            if (foreign) {
                markRows(c, hs, "fulfil_failed", "other_hold");
                continue;
            }
            String key = "fo:" + fo;
            if (!releasable.isEmpty()) {
                if (!claim(c, "fo_release", key)) continue;
                ReturnsWriteResponse r = call(() -> gw.fulfillmentOrderReleaseHold(c.shopDomain(), token, fo, releasable));
                if (!settle(c, "fo_release", key, r, () -> {
                        JsonNode s2 = read(c, token, returnGid);
                        return s2 != null && holdsOn(s2, fo).stream().noneMatch(releasable::contains);
                    }, hs, "fulfil_failed")) {
                    continue;
                }
                inTenant(tenantId, () -> {
                    new ReturnRequestLifecycle(jdbc).event(tenantId, requestId, "shopify_exchange_released", null,
                        ReturnRequestLifecycle.meta("holds", releasable.size()));
                    return null;
                });
            }
            if (!claim(c, "fulfil", key)) continue;
            ReturnsWriteResponse r = call(() -> gw.fulfillmentCreate(c.shopDomain(), token, fo, tracking[1], tracking[0]));
            String fulfillment = r.ok() ? r.payload().path("fulfillment").path("id").asText("") : "";
            if (!settle(c, "fulfil", key, r, () -> {
                    JsonNode s2 = read(c, token, returnGid);
                    if (s2 == null) return false;
                    for (Hold h : hs) if (foOfLine(s2, h.orderLineGid())[0] != null) return false;
                    return true;
                }, hs, "fulfil_failed")) {
                continue;
            }
            markFulfilled(c, hs, fulfillment.isEmpty() ? null : fulfillment, tracking[0]);
        }
    }

    /** Traced's own hold, or Shopify's AWAITING_PAYMENT hold — the only holds Traced ever releases. */
    static boolean releasable(JsonNode hold) {
        return ShopifyExchangeHoldGateway.HOLD_HANDLE.equals(hold.path("handle").asText())
            || "AWAITING_PAYMENT".equals(hold.path("reason").asText());
    }

    static List<String> holdsOn(JsonNode state, String foGid) {
        List<String> out = new ArrayList<>();
        for (JsonNode fo : state.path("order").path("fulfillmentOrders").path("nodes")) {
            if (!foGid.equals(fo.path("id").asText())) continue;
            for (JsonNode h : fo.path("fulfillmentHolds")) out.add(h.path("id").asText());
        }
        return out;
    }

    private void markFulfilled(Ctx c, List<Hold> hs, String fulfillmentGid, String tracking) {
        inTenant(c.tenantId(), () -> {
            jdbc.update("UPDATE shopify_exchange_holds SET state = 'fulfilled', fulfillment_gid = ?, tracking_number = ?, " +
                "    fulfilled_at = now(), state_reason = NULL, updated_at = now() " +
                "WHERE tenant_id = ? AND id = ANY(?::uuid[])", fulfillmentGid, tracking, c.tenantId(), ids(hs));
            new ReturnRequestLifecycle(jdbc).event(c.tenantId(), c.requestId(), "shopify_exchange_fulfilled", null,
                ReturnRequestLifecycle.meta("units", hs.size()));
            return null;
        });
    }

    private void markFulfilledInShopify(Ctx c, Hold h) {
        inTenant(c.tenantId(), () -> jdbc.update(
            "UPDATE shopify_exchange_holds SET state = 'fulfilled_in_shopify', fulfilled_at = now(), updated_at = now() " +
            "WHERE id = ? AND tenant_id = ? AND state NOT IN ('fulfilled', 'fulfilled_in_shopify', 'undone')",
            h.id(), c.tenantId()));
    }

    // ── undo: refundCreate CANCEL of the exchange line ─────────────────────────────────────────

    /**
     * Cancels the current cycle's exchange units Shopify still holds for Traced (every end before dispatch, a merge,
     * an add-item, the auto-release): refundCreate restockType CANCEL at the FO's location, @idempotent, no
     * transaction, notify false. A unit never processed has no order line — nothing to cancel, it ends with the return.
     * Returns true once every row of the cycle is settled (undone / fulfilled); the caller then ends the return.
     */
    public boolean undo(UUID tenantId, UUID requestId, String why) {
        noTx();
        Ctx c = inTenant(tenantId, () -> ctx(tenantId, requestId));
        if (c == null) return true;
        List<Hold> rows = inTenant(tenantId, () -> holds(tenantId, requestId));
        List<Hold> open = rows.stream().filter(h -> Set.of("created", "held", "hold_failed").contains(h.state())).toList();
        if (open.isEmpty()) return rows.stream().allMatch(h -> ShopifyExchangeHoldRules.SETTLED_STATES.contains(h.state()));
        String token = token(c);
        if (token == null) return false;
        JsonNode state = read(c, token, open.get(0).returnGid());
        if (state != null) {
            fillExchangeLines(c, rows, state);
            readBack(c, rows, state);
            rows = inTenant(tenantId, () -> holds(tenantId, requestId));
            open = rows.stream().filter(h -> Set.of("created", "held", "hold_failed").contains(h.state())).toList();
        }
        for (Hold h : open) {
            if (h.orderLineGid() == null) {
                // Never processed (or Shopify never made the order line): the return's cancel takes the exchange line away.
                if (state != null && exchangeLine(state, h.exchangeLineGid()) != null
                        && exchangeLine(state, h.exchangeLineGid()).path("processedQuantity").asInt(0) > 0) {
                    continue;   // processed but the line isn't readable yet — later
                }
                markUndone(c, h, why);
                continue;
            }
            JsonNode x = state == null ? null : lineItem(state, h.orderLineGid());
            if (x != null && x.path("currentQuantity").asInt(1) == 0) {   // already cancelled (a person, or a lost answer)
                markUndone(c, h, why);
                continue;
            }
            String key = "h:" + h.id();
            if (!claim(c, "exchange_undo", key)) continue;
            String location = h.foLocationGid();
            ReturnsWriteResponse r = call(() -> gw.exchangeLineCancel(c.shopDomain(), token, c.orderGid(),
                h.orderLineGid(), 1, location,
                ShopifyReturnSyncRules.marker(c.reference()) + " · exchange item released (" + why + ")",
                "traced-exchange-undo-" + h.id()));
            if (settle(c, "exchange_undo", key, r, () -> {
                    JsonNode s = read(c, token, h.returnGid());
                    JsonNode li = s == null ? null : lineItem(s, h.orderLineGid());
                    return li != null && li.path("currentQuantity").asInt(1) == 0;
                }, List.of(h), "undo_failed")) {
                markUndone(c, h, why);
            }
        }
        List<Hold> after = inTenant(tenantId, () -> holds(tenantId, requestId));
        return after.stream().allMatch(h -> ShopifyExchangeHoldRules.SETTLED_STATES.contains(h.state()));
    }

    private void markUndone(Ctx c, Hold h, String why) {
        inTenant(c.tenantId(), () -> {
            int n = jdbc.update("UPDATE shopify_exchange_holds SET state = 'undone', state_reason = ?, undone_at = now(), " +
                "    updated_at = now() WHERE id = ? AND tenant_id = ? AND state <> 'undone'", why, h.id(), c.tenantId());
            if (n == 1) {
                new ReturnRequestLifecycle(jdbc).event(c.tenantId(), c.requestId(), "shopify_exchange_undone", null,
                    ReturnRequestLifecycle.meta("reason", why));
            }
            return null;
        });
    }

    /** The request has a cycle whose units Shopify still holds and Traced may undo (no unit fulfilled / failing to). */
    public boolean undoable(UUID tenantId, UUID requestId) {
        return Boolean.TRUE.equals(inTenant(tenantId, () -> {
            List<Hold> rows = holds(tenantId, requestId);
            return !rows.isEmpty() && rows.stream().anyMatch(h -> Set.of("created", "held", "hold_failed").contains(h.state()))
                && rows.stream().noneMatch(h -> Set.of("fulfilled", "fulfil_failed", "fulfilled_in_shopify").contains(h.state()));
        }));
    }

    // ── Shopify reads ────────────────────────────────────────────────────────────────────────────

    private JsonNode read(Ctx c, String token, String returnGid) {
        try {
            JsonNode r = gw.exchangeState(c.shopDomain(), token, returnGid);
            return r == null || r.isMissingNode() || r.isNull() ? null : r;
        } catch (RuntimeException e) {
            log.warn("Shopify exchange hold: read failed tenant={} request={} cause={}", c.tenantId(), c.requestId(),
                e.getClass().getSimpleName());
            return null;
        }
    }

    static JsonNode exchangeLine(JsonNode state, String gid) {
        if (gid == null) return null;
        for (JsonNode x : state.path("exchangeLineItems").path("nodes")) if (gid.equals(x.path("id").asText())) return x;
        return null;
    }

    static JsonNode lineItem(JsonNode state, String lineGid) {
        for (JsonNode x : state.path("exchangeLineItems").path("nodes")) {
            for (JsonNode li : x.path("lineItems")) if (lineGid.equals(li.path("id").asText())) return li;
        }
        return null;
    }

    static boolean allProcessed(JsonNode state) {
        JsonNode nodes = state.path("exchangeLineItems").path("nodes");
        if (!nodes.isArray() || nodes.isEmpty()) return false;
        for (JsonNode x : nodes) if (x.path("processedQuantity").asInt(0) < x.path("quantity").asInt(1)) return false;
        return true;
    }

    /** The open fulfillment order carrying {@code lineGid}: [fo id, fo line id, location id] (nulls when none). */
    static String[] foOfLine(JsonNode state, String lineGid) {
        for (JsonNode fo : state.path("order").path("fulfillmentOrders").path("nodes")) {
            String status = fo.path("status").asText("");
            if (Set.of("CLOSED", "CANCELLED", "INCOMPLETE").contains(status)) continue;
            for (JsonNode l : fo.path("lineItems").path("nodes")) {
                if (lineGid.equals(l.path("lineItem").path("id").asText()) && l.path("remainingQuantity").asInt(0) > 0) {
                    return new String[]{fo.path("id").asText(), l.path("id").asText(null),
                        fo.path("assignedLocation").path("location").path("id").asText(null)};
                }
            }
        }
        return new String[]{null, null, null};
    }

    /** The FO holding these rows' lines when it sits at {@code locationGid}; else null. */
    static String foAt(JsonNode state, List<Hold> hs, String locationGid) {
        for (Hold h : hs) {
            if (h.orderLineGid() == null) return null;
            String[] fo = foOfLine(state, h.orderLineGid());
            if (fo[0] == null || !locationGid.equals(fo[2])) return null;
        }
        return "yes";
    }

    /** The id of Traced's hold (handle traced-exchange) on the FO, else null. */
    static String ourHold(JsonNode state, String foGid) {
        for (JsonNode fo : state.path("order").path("fulfillmentOrders").path("nodes")) {
            if (!foGid.equals(fo.path("id").asText())) continue;
            for (JsonNode h : fo.path("fulfillmentHolds")) {
                if (ShopifyExchangeHoldGateway.HOLD_HANDLE.equals(h.path("handle").asText())) return h.path("id").asText();
            }
        }
        return null;
    }

    // ── claims ───────────────────────────────────────────────────────────────────────────────────

    private String actionStatus(Ctx c, String action, String key) {
        List<String> s = inTenant(c.tenantId(), () -> jdbc.queryForList(
            "SELECT status FROM shopify_return_actions WHERE tenant_id = ? AND request_id = ? AND action = ? AND unit_key = ?",
            String.class, c.tenantId(), c.requestId(), action, key));
        return s.isEmpty() ? null : s.get(0);
    }

    /** Claim before call: a new row, or a definitely-failed one with attempts left. Committed before Shopify is called. */
    private boolean claim(Ctx c, String action, String key) {
        List<UUID> id = inTenant(c.tenantId(), () -> jdbc.queryForList(
            "INSERT INTO shopify_return_actions (tenant_id, request_id, action, unit_key, status, attempts, attempted_at) " +
            "VALUES (?, ?, ?, ?, 'pending', 1, now()) " +
            "ON CONFLICT (tenant_id, request_id, action, unit_key) DO UPDATE SET status = 'pending', " +
            "    attempts = shopify_return_actions.attempts + 1, attempted_at = now(), error = NULL, updated_at = now() " +
            "WHERE shopify_return_actions.status = 'failed' AND shopify_return_actions.attempts < ? " +
            "RETURNING id",
            UUID.class, c.tenantId(), c.requestId(), action, key, ShopifyReturnSyncRules.MAX_ATTEMPTS));
        return !id.isEmpty();
    }

    private void finish(Ctx c, String action, String key, String status, String reason, String error) {
        inTenant(c.tenantId(), () -> jdbc.update(
            "UPDATE shopify_return_actions SET status = ?, reason = ?, error = ?, updated_at = now(), " +
            "    done_at = CASE WHEN ? IN ('applied', 'skipped') THEN now() END " +
            "WHERE tenant_id = ? AND request_id = ? AND action = ? AND unit_key = ? AND status = 'pending'",
            status, reason, error, status, c.tenantId(), c.requestId(), action, key));
    }

    /**
     * The one outcome rule of every R4 write. OK → applied (true). AMBIGUOUS → never re-sent: {@code confirmed} reads
     * Shopify now — true → applied (true), else needs_review and the rows {@code failState}. DEFINITE → failed (a later
     * sync retries it while attempts are left; the last one marks the rows {@code failState}). ACCESS_DENIED → skipped,
     * rows {@code failState} 'no_permission'.
     */
    private boolean settle(Ctx c, String action, String key, ReturnsWriteResponse r, Supplier<Boolean> confirmed,
                           List<Hold> rows, String failState) {
        String state = failState.startsWith("undo") ? "undo_failed" : failState.startsWith("fulfil") ? "fulfil_failed"
            : "hold_failed";
        if (r.ok()) {
            finish(c, action, key, "applied", null, null);
            return true;
        }
        if (r.denied()) {
            finish(c, action, key, "skipped", "no_permission", null);
            markRows(c, rows, state, "no_permission");
            return false;
        }
        if (r.definite()) {
            finish(c, action, key, "failed", null, r.reason());
            Integer attempts = inTenant(c.tenantId(), () -> jdbc.queryForObject(
                "SELECT attempts FROM shopify_return_actions WHERE tenant_id = ? AND request_id = ? AND action = ? AND unit_key = ?",
                Integer.class, c.tenantId(), c.requestId(), action, key));
            if (attempts != null && attempts >= ShopifyReturnSyncRules.MAX_ATTEMPTS) markRows(c, rows, state, failState);
            return false;
        }
        Boolean ok;
        try {
            ok = confirmed.get();
        } catch (RuntimeException e) {
            ok = null;
        }
        if (Boolean.TRUE.equals(ok)) {
            finish(c, action, key, "applied", "confirmed_by_read", r.reason());
            return true;
        }
        finish(c, action, key, "needs_review", "unconfirmed", r.reason());
        markRows(c, rows, state, failState + "_unconfirmed");
        return false;
    }

    private static ReturnsWriteResponse call(Supplier<ReturnsWriteResponse> body) {
        try {
            return body.get();
        } catch (IllegalArgumentException e) {
            return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.DEFINITE, null, null, "refused before sending", List.of());
        } catch (RuntimeException e) {
            return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.AMBIGUOUS, null, null,
                "unexpected (" + e.getClass().getSimpleName() + ")", List.of());
        }
    }

    // ── plumbing ─────────────────────────────────────────────────────────────────────────────────

    private String token(Ctx c) {
        if (c.storeId() == null || c.shopDomain() == null) return null;
        try {
            return TenantContext.runAs(c.tenantId(), () -> tokens.getValidToken(c.storeId()));
        } catch (ShopifyStoreNeedsReauthException | ShopifyStoreDisconnectedException e) {
            return null;
        } catch (RuntimeException e) {
            log.warn("Shopify exchange hold: token read failed tenant={} cause={}", c.tenantId(), e.getClass().getSimpleName());
            return null;
        }
    }

    static String ids(List<Hold> hs) {
        return "{" + String.join(",", hs.stream().map(h -> h.id().toString()).toList()) + "}";
    }

    private static void noTx() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("ShopifyExchangeHoldService calls Shopify — never inside a transaction");
        }
    }

    private <T> T inTenant(UUID tenantId, Supplier<T> body) {
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> body.get()));
    }

    static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }
}
