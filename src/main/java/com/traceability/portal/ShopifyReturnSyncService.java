package com.traceability.portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.traceability.integrations.shopify.ReturnsWriteResponse;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyReturnsAccessDeniedException;
import com.traceability.integrations.shopify.ShopifyReturnsGateway;
import com.traceability.integrations.shopify.ShopifyReturnsWriteGateway;
import com.traceability.integrations.shopify.ShopifyExchangeHoldGateway;
import com.traceability.integrations.shopify.ShopifyStoreDisconnectedException;
import com.traceability.integrations.shopify.ShopifyStoreNeedsReauthException;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Shopify-native returns S5a (approved 2026-11-07) — a REFUND request made on Traced's portal is also created as a
 * Return in Shopify, so Shopify's order page, reports and customer history stay right. The ONE writer of
 * {@code return_requests.shopify_sync_*} and {@code shopify_return_actions} (V225), and the ONE caller of
 * {@link ShopifyReturnsWriteGateway}'s writes.
 *
 * <p>State-driven: {@link #sync} reads what Traced knows and does the next Shopify step, so a missed trigger is
 * caught by the sweep. Map of Traced → Shopify:
 * <ul>
 *   <li>approved (decided at/after the tenant's switch-on time) → {@code returnCreate} (OPEN), lines from the live
 *       {@code returnableFulfillments} (oldest fulfillment first), no fee, no exchange line, no notification; every
 *       line note carries the marker "Traced RR-…" and the Traced reason label (never the customer's text).</li>
 *   <li>an item graded / marked arrived (done with arrived_at) → {@code returnProcess} for that unit, NOT_RESTOCKED
 *       (first without a location, then at the Traced Main location if Shopify refuses — unconfirmed which it
 *       needs); Traced restocks through its own +1 as today, Shopify never restocks. No refund.</li>
 *   <li>refunded / closed: nothing processed → {@code returnCancel}; else units that never came back →
 *       {@code removeFromReturn}, then {@code returnClose} (tolerates Shopify having closed it itself).</li>
 *   <li>an arrival undone after Shopify processed it → only the LOW {@code shopify_return_sync_check} alert.</li>
 * </ul>
 * Not synced (recorded, quiet, no retry): pre-connect orders, orders not in Shopify, store not connected, write_returns
 * not approved, a line Shopify can't return.
 *
 * <p>S5b (option A, approved 2026-11-08): an EXCHANGE request (portal or Lookup) is synced the same way, as a return
 * of the item coming back only — never an exchange line ({@link ShopifyReturnSyncRules#exchangeNote} carries the
 * replacement's name, the collect amount and "don't refund in Shopify"). 'exchanged' ends it like refunded (close),
 * exchange_failed / a Lookup cancel before anything came back cancels it. The replacement's stock leaves through
 * Step 5a's −1 only; the Traced-created return is never Shopify-native (no shadow, no expected-back line).
 *
 * <p>Safety (the Bosta booking pattern): claim-before-call (a committed conditional UPDATE / INSERT), ONE attempt per
 * call, no transaction open during a Shopify call, every DB touch in {@code TenantContext.runAs}. DEFINITE failure
 * (nothing applied) → retried up to {@link ShopifyReturnSyncRules#MAX_ATTEMPTS}; AMBIGUOUS → never re-sent: a create
 * is settled by reading the order's returns for the marker, a process / close by re-reading the return, a cancel /
 * remove failure goes to needs_review (no retry).
 */
@Service
public class ShopifyReturnSyncService {

    private static final Logger log = LoggerFactory.getLogger(ShopifyReturnSyncService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ShopifyReturnsWriteGateway writes;
    private final ShopifyReturnsGateway reads;
    private final ShopifyTokenProvider tokens;
    private final ShopifyReturnSyncRollout rollout;
    /** R4 — null in the pre-R4 constructor (tests): no request is held then. */
    private final ShopifyExchangeHoldService holds;
    private final ShopifyExchangeHoldGateway holdWrites;

    public ShopifyReturnSyncService(JdbcTemplate jdbc, PlatformTransactionManager txm, ShopifyReturnsWriteGateway writes,
                                    ShopifyReturnsGateway reads, ShopifyTokenProvider tokens,
                                    ShopifyReturnSyncRollout rollout) {
        this(jdbc, txm, writes, reads, tokens, rollout, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ShopifyReturnSyncService(JdbcTemplate jdbc, PlatformTransactionManager txm, ShopifyReturnsWriteGateway writes,
                                    ShopifyReturnsGateway reads, ShopifyTokenProvider tokens,
                                    ShopifyReturnSyncRollout rollout, ShopifyExchangeHoldService holds,
                                    ShopifyExchangeHoldGateway holdWrites) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.writes = writes;
        this.reads = reads;
        this.tokens = tokens;
        this.rollout = rollout;
        this.holds = holds;
        this.holdWrites = holdWrites;
    }

    // ── context ────────────────────────────────────────────────────────────────────────────────

    record Ctx(UUID tenantId, UUID requestId, String reference, String status, String type, UUID orderId,
               Instant createdAt, Instant decidedAt, boolean enabled, Instant since,
               String syncStatus, int attempts, Instant attemptedAt, Instant verifiedAt, String returnGid,
               String syncLines, String orderGid, UUID storeId, String shopDomain, String storeStatus, String scopes,
               boolean merged, boolean hold, Instant holdReleasedAt, boolean holdOn) {
        /** Before R4 (no hold): every caller that doesn't know the hold columns. */
        Ctx(UUID tenantId, UUID requestId, String reference, String status, String type, UUID orderId,
            Instant createdAt, Instant decidedAt, boolean enabled, Instant since,
            String syncStatus, int attempts, Instant attemptedAt, Instant verifiedAt, String returnGid,
            String syncLines, String orderGid, UUID storeId, String shopDomain, String storeStatus, String scopes,
            boolean merged) {
            this(tenantId, requestId, reference, status, type, orderId, createdAt, decidedAt, enabled, since, syncStatus,
                attempts, attemptedAt, verifiedAt, returnGid, syncLines, orderGid, storeId, shopDomain, storeStatus,
                scopes, merged, false, null, false);
        }
    }

    record Item(UUID id, String itemStatus, boolean graded, String lineGid, String reason) {}

    record Action(String action, String unitKey, String status, int attempts, Instant attemptedAt) {
        boolean finalForProcess() {
            return Set.of("applied", "skipped", "resolved").contains(status);
        }
        boolean retryable() {
            return "failed".equals(status) && attempts < ShopifyReturnSyncRules.MAX_ATTEMPTS;
        }
    }

    private Ctx load(UUID tenantId, UUID requestId) {
        List<Ctx> rows = jdbc.query(
            "SELECT rr.reference, rr.status::text AS status, rr.type, rr.order_id, rr.created_at, rr.decided_at, " +
            "       t.shopify_returns_sync_enabled, t.shopify_returns_sync_since, " +
            "       rr.shopify_sync_status, rr.shopify_sync_attempts, rr.shopify_sync_attempted_at, " +
            "       rr.shopify_sync_verified_at, rr.shopify_return_gid, rr.shopify_sync_lines::text AS sync_lines, " +
            "       mo.external_id AS order_gid, mo.store_id, st.shop_domain, st.status::text AS store_status, " +
            "       st.access_token_scopes, (rr.merged_into_request_id IS NOT NULL) AS merged, " +
            "       rr.shopify_exchange_hold, rr.shopify_hold_released_at, " +
            "       (t.shopify_exchange_hold_enabled AND t.shopify_exchange_hold_since IS NOT NULL) AS hold_on " +
            "FROM return_requests rr JOIN tenants t ON t.id = rr.tenant_id " +
            "LEFT JOIN merchant_orders mo ON mo.id = rr.order_id AND mo.tenant_id = rr.tenant_id " +
            "LEFT JOIN stores st ON st.id = mo.store_id AND st.tenant_id = rr.tenant_id " +
            "WHERE rr.id = ? AND rr.tenant_id = ?",
            (rs, i) -> new Ctx(tenantId, requestId, rs.getString("reference"), rs.getString("status"), rs.getString("type"),
                rs.getObject("order_id", UUID.class), instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("decided_at")), rs.getBoolean("shopify_returns_sync_enabled"),
                instant(rs.getTimestamp("shopify_returns_sync_since")), rs.getString("shopify_sync_status"),
                rs.getInt("shopify_sync_attempts"), instant(rs.getTimestamp("shopify_sync_attempted_at")),
                instant(rs.getTimestamp("shopify_sync_verified_at")), rs.getString("shopify_return_gid"),
                rs.getString("sync_lines"), rs.getString("order_gid"), rs.getObject("store_id", UUID.class),
                rs.getString("shop_domain"), rs.getString("store_status"), rs.getString("access_token_scopes"),
                rs.getBoolean("merged"), rs.getBoolean("shopify_exchange_hold"),
                instant(rs.getTimestamp("shopify_hold_released_at")), rs.getBoolean("hold_on")),
            requestId, tenantId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** R4: the request still has a hold row Shopify holds a unit for (end blocker exchange_fo_open). */
    private boolean openHold(Ctx c) {
        return Boolean.TRUE.equals(inTenant(c.tenantId(),
            () -> ShopifyExchangeHoldRules.hasOpenHold(jdbc, c.tenantId(), c.requestId())));
    }

    private List<Item> items(UUID tenantId, UUID requestId) {
        return jdbc.query(
            "SELECT i.id, i.item_status, (i.item_status = 'done' AND i.arrived_at IS NOT NULL) AS graded, i.reason_code, " +
            "       COALESCE(oiu.external_id, (SELECT oi.external_id FROM allocations a " +
            "           JOIN order_items oi ON oi.id = a.order_item_id AND oi.tenant_id = a.tenant_id " +
            "           WHERE a.piece_id = i.piece_id AND a.tenant_id = i.tenant_id AND oi.order_id = rr.order_id " +
            "           ORDER BY a.allocated_at DESC LIMIT 1)) AS line_gid " +
            "FROM return_request_items i JOIN return_requests rr ON rr.id = i.request_id AND rr.tenant_id = i.tenant_id " +
            "LEFT JOIN order_items oiu ON oiu.id = i.order_item_id AND oiu.tenant_id = i.tenant_id " +
            "WHERE i.request_id = ? AND i.tenant_id = ? ORDER BY i.created_at, i.id",
            (rs, n) -> new Item(rs.getObject("id", UUID.class), rs.getString("item_status"), rs.getBoolean("graded"),
                rs.getString("line_gid"), rs.getString("reason_code")),
            requestId, tenantId);
    }

    private Map<String, Action> actions(UUID tenantId, UUID requestId) {
        Map<String, Action> out = new LinkedHashMap<>();
        jdbc.query("SELECT action, unit_key, status, attempts, attempted_at FROM shopify_return_actions " +
                "WHERE tenant_id = ? AND request_id = ? ORDER BY created_at, id",
            rs -> {
                Action a = new Action(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                    instant(rs.getTimestamp(5)));
                out.put(a.action() + ":" + a.unitKey(), a);
            }, tenantId, requestId);
        return out;
    }

    /** R3 — one return_refunds 'refund' row of the request, and whether a 'void' row cancels it. */
    record RefundRow(UUID id, java.math.BigDecimal amount, String currency, boolean voided) {}

    static final String REFUND_ROWS_SQL =
        "SELECT r.id, r.amount, r.currency, EXISTS (SELECT 1 FROM return_refunds v WHERE v.voids_refund_id = r.id " +
        "    AND v.tenant_id = r.tenant_id AND v.kind = 'void') AS voided " +
        "FROM return_refunds r WHERE r.request_id = ? AND r.tenant_id = ? AND r.kind = 'refund' ORDER BY r.created_at, r.id";

    static List<RefundRow> refundRows(JdbcTemplate jdbc, UUID tenantId, UUID requestId) {
        return jdbc.query(REFUND_ROWS_SQL, (rs, i) -> new RefundRow(rs.getObject("id", UUID.class),
            rs.getBigDecimal("amount"), rs.getString("currency"), rs.getBoolean("voided")), requestId, tenantId);
    }

    /** An unconfirmed refund record is re-read for its marker for this long after the send; then a person checks. */
    static final int REFUND_READBACK_HOURS = 24;

    /** R3 — the end rule's view of the request's refunds (rows not voided), or null while no refund is due. */
    static List<ShopifyReturnSyncRules.RefundClaim> refundClaims(String type, String status, List<RefundRow> rows,
                                                                 Map<String, Action> actions) {
        if (!ShopifyReturnSyncRules.refundDue(type, status)) return null;
        List<ShopifyReturnSyncRules.RefundClaim> out = new ArrayList<>();
        for (RefundRow r : rows) {
            if (r.voided()) continue;
            Action a = actions.get("refund:" + r.id());
            out.add(a == null ? new ShopifyReturnSyncRules.RefundClaim(null, 0)
                : new ShopifyReturnSyncRules.RefundClaim(a.status(), a.attempts()));
        }
        return out;
    }

    /** R3 — something for {@link #recordRefunds} to do now: a row to send, or an unconfirmed one still to be read back. */
    private static boolean refundWork(Ctx c, List<RefundRow> rows, Map<String, Action> actions) {
        if (!ShopifyReturnSyncRules.refundDue(c.type(), c.status())) return false;
        for (RefundRow r : rows) {
            if (r.voided()) continue;
            Action a = actions.get("refund:" + r.id());
            if (a == null || a.retryable()) return true;
            if ("failed_ambiguous".equals(a.status()) && a.attemptedAt() != null
                    && a.attemptedAt().isAfter(Instant.now().minusSeconds(REFUND_READBACK_HOURS * 3600L))) return true;
        }
        return false;
    }

    /** SQL twin of {@link #refundWork} for the return_requests row aliased {@code rr} (the sweep). */
    static String refundWorkSql(String rr) {
        return "(((" + rr + ".type = 'refund' AND " + rr + ".status::text = 'refunded') OR (" + rr + ".type = 'exchange' AND " +
            rr + ".status::text = 'exchanged')) AND EXISTS (SELECT 1 FROM return_refunds f WHERE f.tenant_id = " + rr +
            ".tenant_id AND f.request_id = " + rr + ".id AND f.kind = 'refund' " +
            "  AND NOT EXISTS (SELECT 1 FROM return_refunds v WHERE v.voids_refund_id = f.id AND v.tenant_id = f.tenant_id " +
            "                  AND v.kind = 'void') " +
            "  AND NOT EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = f.tenant_id " +
            "                  AND a.request_id = " + rr + ".id AND a.action = 'refund' AND a.unit_key = f.id::text " +
            "                  AND NOT (a.status = 'failed' AND a.attempts < " + ShopifyReturnSyncRules.MAX_ATTEMPTS + ") " +
            "                  AND NOT (a.status = 'failed_ambiguous' AND a.attempted_at > now() - interval '" +
            REFUND_READBACK_HOURS + " hours'))))";
    }

    /** Is this request one the feature applies to at all (listed, switched on, decided after switch-on, a refund)? */
    static boolean applies(Ctx c) {
        if (c != null && holdBeforeDecision(c)) return true;
        return c != null && c.enabled() && c.since() != null && c.decidedAt() != null
            && !c.decidedAt().isBefore(c.since()) && ShopifyReturnSyncRules.SYNCED_TYPES.contains(c.type())
            && !Set.of("requested", "rejected", "cancelled").contains(c.status())
            // Merge exchange requests (2026-12-01): a request merged into another one never had a Shopify return — its
            // items now belong to the survivor, which is synced on its own approval.
            && !c.merged();
    }

    /**
     * R4 — a held exchange is synced from SUBMIT (its return + the exchange line are created while it is still
     * 'requested'), as long as Traced hasn't released the hold (auto-release) and it was made after switch-on.
     */
    static boolean holdBeforeDecision(Ctx c) {
        return c.hold() && c.holdReleasedAt() == null && "requested".equals(c.status()) && !c.merged()
            && "exchange".equals(c.type()) && c.enabled() && c.since() != null && c.createdAt() != null
            && !c.createdAt().isBefore(c.since());
    }

    /**
     * R4 — the held exchange ended before its replacement left: closed (exchange_failed, rest_not_coming, …),
     * rejected, cancelled, merged into another request, or released by Traced (auto-release while waiting for
     * approval; a merge / an added item, which hold again with a fresh return once this one is ended). Its exchange
     * units are undone in Shopify, then the return is cancelled / closed.
     */
    static boolean holdEnded(Ctx c) {
        return c.hold() && (Set.of("closed", "rejected", "cancelled").contains(c.status()) || c.merged()
            || c.holdReleasedAt() != null);
    }

    static String holdEndReason(Ctx c) {
        if (c.merged()) return "merged";
        if (c.holdReleasedAt() != null && !Set.of("closed", "rejected", "cancelled").contains(c.status())) return "released";
        return c.status();
    }

    /**
     * R2 gap 3 — a request whose Shopify return Traced already created (it has a return GID), or may have created (a
     * create in flight / unconfirmed), is followed to its end whatever the switch or the rollout list says. Nothing
     * here ever creates a new return.
     */
    static boolean followsExisting(Ctx c) {
        // R4: a held request merged into another one is still followed — its hold is undone and its return ended.
        return c != null && (!c.merged() || c.hold()) && ShopifyReturnSyncRules.SYNCED_TYPES.contains(c.type())
            && (c.returnGid() != null || "pending".equals(c.syncStatus()) || "failed_ambiguous".equals(c.syncStatus()));
    }

    /**
     * R2 gap 1 — a request a person cleared (needs_review / resolved) with a Shopify return goes back to 'created', so
     * later gradings and its end flow through the normal sync. The person's check stands for the read-back (stamped
     * verified when it wasn't): a re-armed request is not bounced straight back by the same mismatch. Anything Shopify
     * still disagrees with later (return gone, ended in Shopify) lands it in needs_review again.
     */
    private boolean rearm(Ctx c, String from, UUID actor) {
        int n = inTenant(c.tenantId(), () -> jdbc.update(
            "UPDATE return_requests SET shopify_sync_status = 'created', shopify_sync_reason = NULL, " +
            "    shopify_sync_verified_at = COALESCE(shopify_sync_verified_at, now()) " +
            "WHERE id = ? AND tenant_id = ? AND shopify_sync_status = ? AND shopify_return_gid IS NOT NULL",
            c.requestId(), c.tenantId(), from));
        if (n == 1) {
            inTenant(c.tenantId(), () -> {
                new ReturnRequestLifecycle(jdbc).event(c.tenantId(), c.requestId(), "shopify_sync_rearmed", actor,
                    eventMeta("from_status", from));
                return null;
            });
            log.info("Shopify return sync: re-armed tenant={} request={} from={}", c.tenantId(), c.requestId(), from);
        }
        return n == 1;
    }

    // ── entry point ────────────────────────────────────────────────────────────────────────────

    /** The next Shopify step for one request (no-op when nothing is due). Must be called with no transaction open. */
    public void sync(UUID tenantId, UUID requestId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("ShopifyReturnSyncService.sync must not run inside a transaction");
        }
        Ctx c = inTenant(tenantId, () -> load(tenantId, requestId));
        if (c == null) return;
        // R2 gap 3: creating needs the tenant listed AND the feature applying; a return Traced already created (or may
        // have created) is followed to its end even after the switch went off or the tenant left the list.
        boolean mayCreate = rollout.listed(tenantId) && applies(c);
        if (!mayCreate && !followsExisting(c)) return;
        String s = c.syncStatus();
        if ("resolved".equals(s) && c.returnGid() != null) {
            if (!rearm(c, "resolved", null)) return;
            c = inTenant(tenantId, () -> load(tenantId, requestId));
            if (c == null) return;
            s = c.syncStatus();
        }
        if (s == null || ("failed".equals(s) && c.attempts() < ShopifyReturnSyncRules.MAX_ATTEMPTS)) {
            if (mayCreate) create(c);
            // R4: a held exchange takes its next steps (process → move → hold) in the same run as its create.
            if (mayCreate && c.hold() && holds != null) {
                Ctx again = inTenant(tenantId, () -> load(tenantId, requestId));
                if (again != null && "created".equals(again.syncStatus()) && again.hold()) {
                    if (again.verifiedAt() == null) verify(again);
                    again = inTenant(tenantId, () -> load(tenantId, requestId));
                    if (again != null && "created".equals(again.syncStatus()) && again.hold()) holdStep(again);
                }
            }
        } else if ("pending".equals(s)) {
            markStuckPending(tenantId, requestId);
        } else if ("failed_ambiguous".equals(s)) {
            resolveAmbiguousCreate(c);
        } else if ("created".equals(s)) {
            if (c.verifiedAt() == null) verify(c);
            Ctx again = inTenant(tenantId, () -> load(tenantId, requestId));
            boolean fresh = false;
            if (again != null && "created".equals(again.syncStatus()) && again.hold() && holds != null) {
                fresh = holdStep(again);
                again = inTenant(tenantId, () -> load(tenantId, requestId));
            }
            if (again != null && "created".equals(again.syncStatus())) act(again);
            // R4d: the act above may just have ended a released hold's return — its fresh cycle can start now.
            if (!fresh && holds != null && again != null && again.hold() && again.holdReleasedAt() != null) {
                Ctx ended = inTenant(tenantId, () -> load(tenantId, requestId));
                if (ended != null && "created".equals(ended.syncStatus())) fresh = freshCycle(ended);
            }
            // R4: a fresh cycle started (re-approval after a release, merge, add item) — create it in this run.
            if (fresh && !reentered.get()) {
                reentered.set(true);
                try {
                    sync(tenantId, requestId);
                } finally {
                    reentered.set(false);
                }
            }
        }
    }

    // ── create ─────────────────────────────────────────────────────────────────────────────────

    private void create(Ctx c) {
        UUID t = c.tenantId();
        List<Item> items = inTenant(t, () -> items(t, c.requestId()));
        List<Item> coming = items.stream().filter(i -> !"not_coming".equals(i.itemStatus())).toList();
        // Ended with nothing back and nothing that would hold its end: no Shopify return is needed at all.
        if (ShopifyReturnSyncRules.TERMINAL.contains(c.status()) && items.stream().noneMatch(Item::graded)
                && ShopifyReturnSyncRules.endBlockers(c, items, null, null, openHold(c)).isEmpty()) {
            skip(c, "request_ended");
            return;
        }
        if (c.orderGid() == null) { skip(c, "pre_connect_order"); return; }
        if (!c.orderGid().startsWith("gid://shopify/Order/")) { skip(c, "not_a_shopify_order"); return; }
        if (c.storeId() == null || !"connected".equals(c.storeStatus())) { skip(c, "store_not_connected"); return; }
        if (!ShopifyGateway.isScopeGranted("write_returns", c.scopes())) { skip(c, "no_permission"); return; }
        if (coming.isEmpty()) { skip(c, "nothing_to_return"); return; }
        Map<String, Integer> wanted = new LinkedHashMap<>();
        Map<String, Set<String>> reasons = new HashMap<>();
        for (Item i : coming) {
            if (i.lineGid() == null || !i.lineGid().startsWith("gid://shopify/LineItem/")) {
                skip(c, "line_not_in_shopify");
                return;
            }
            wanted.merge(i.lineGid(), 1, Integer::sum);
            reasons.computeIfAbsent(i.lineGid(), k -> new LinkedHashSet<>())
                .add(ShopifyReturnSyncRules.REASON_LABELS.getOrDefault(i.reason(), "Other"));
        }

        String token = token(c);
        if (token == null) return;

        ShopifyReturnsWriteGateway.Returnables returnables;
        try {
            returnables = writes.returnableFulfillments(c.shopDomain(), token, c.orderGid());
        } catch (ShopifyReturnsAccessDeniedException e) {
            skip(c, "no_permission");
            return;
        } catch (RuntimeException e) {
            log.warn("Shopify return sync: returnable read failed tenant={} request={} cause={}", t, c.requestId(),
                e.getClass().getSimpleName());
            inTenant(t, () -> jdbc.update(
                "UPDATE return_requests SET shopify_sync_status = 'failed', shopify_sync_attempts = shopify_sync_attempts + 1, " +
                "    shopify_sync_attempted_at = now(), shopify_sync_error = ? " +
                "WHERE id = ? AND tenant_id = ? AND (shopify_sync_status IS NULL OR " +
                "      (shopify_sync_status = 'failed' AND shopify_sync_attempts < ?))",
                "returnable read failed (" + e.getClass().getSimpleName() + ")", c.requestId(), t,
                ShopifyReturnSyncRules.MAX_ATTEMPTS));
            return;
        }
        if (returnables.truncated()) { skip(c, "too_many_lines"); return; }
        int returnableTotal = returnables.lines().stream().mapToInt(ShopifyReturnsWriteGateway.Returnable::quantity).sum();
        String reasonId = fallbackReturnReason(c, token);
        // 2026-12-01: a multi-item exchange gets one note per Shopify line (its own replacements); one item: as before.
        Map<String, String> exchangeNotes = "exchange".equals(c.type()) ? inTenant(t, () -> exchangeNotes(c, coming)) : null;

        // Allocate each wanted LineItem's units over its returnable fulfillment line items, oldest fulfillment first.
        List<ShopifyReturnsWriteGateway.CreateLine> lines = new ArrayList<>();
        ArrayNode sent = MAPPER.createArrayNode();
        String marker = ShopifyReturnSyncRules.marker(c.reference());
        for (Map.Entry<String, Integer> w : wanted.entrySet()) {
            int left = w.getValue();
            String note = exchangeNotes != null ? exchangeNotes.get(w.getKey())
                : marker + " · " + String.join(", ", reasons.get(w.getKey()));
            for (ShopifyReturnsWriteGateway.Returnable r : returnables.lines()) {
                if (left == 0) break;
                if (!r.lineItemGid().equals(w.getKey())) continue;
                int q = Math.min(left, r.quantity());
                lines.add(new ShopifyReturnsWriteGateway.CreateLine(r.fulfillmentLineItemGid(), q, note, reasonId));
                sent.addObject().put("lineItemGid", w.getKey()).put("fulfillmentLineItemGid", r.fulfillmentLineItemGid())
                    .put("quantity", q);
                left -= q;
            }
            if (left > 0) {
                skip(c, returnableTotal == 0 ? "not_fulfilled_in_shopify" : "not_returnable_in_shopify");
                return;
            }
        }

        // R4: a held exchange's return carries the replacement as its exchange line (priced by Traced's rule).
        ShopifyExchangeHoldService.Plan holdPlan = null;
        if (c.hold() && c.holdReleasedAt() == null && holds != null) {
            if (!holdStillApplies(c)) {
                dropHold(c, "not_held");
            } else {
                Map<UUID, String> returnedLineOf = new HashMap<>();
                for (Item i : coming) returnedLineOf.put(i.id(), i.lineGid());
                try {
                    holdPlan = holds.plan(t, c.requestId(), c.reference(), c.shopDomain(), token, returnedLineOf);
                } catch (RuntimeException e) {
                    log.warn("Shopify return sync: exchange plan failed tenant={} request={} cause={}", t, c.requestId(),
                        e.getClass().getSimpleName());
                    String why = e instanceof ShopifyExchangeHoldService.PlanUnavailable ? e.getMessage()
                        : e.getClass().getSimpleName();
                    inTenant(t, () -> jdbc.update(
                        "UPDATE return_requests SET shopify_sync_status = 'failed', shopify_sync_attempts = shopify_sync_attempts + 1, " +
                        "    shopify_sync_attempted_at = now(), shopify_sync_error = ? " +
                        "WHERE id = ? AND tenant_id = ? AND (shopify_sync_status IS NULL OR " +
                        "      (shopify_sync_status = 'failed' AND shopify_sync_attempts < ?))",
                        "exchange plan failed (" + why + ")", c.requestId(), t, ShopifyReturnSyncRules.MAX_ATTEMPTS));
                    return;
                }
            }
        }
        ShopifyExchangeHoldService.Plan plan = holdPlan;

        // Claim before call — committed before Shopify is called; only one sender wins.
        Integer claimed = inTenant(t, () -> jdbc.update(
            "UPDATE return_requests SET shopify_sync_status = 'pending', shopify_sync_attempts = shopify_sync_attempts + 1, " +
            "    shopify_sync_attempted_at = now(), shopify_sync_error = NULL, shopify_sync_reason = NULL, " +
            "    shopify_sync_lines = ?::jsonb " +
            "WHERE id = ? AND tenant_id = ? AND (shopify_sync_status IS NULL OR " +
            "      (shopify_sync_status = 'failed' AND shopify_sync_attempts < ?))",
            sent.toString(), c.requestId(), t, ShopifyReturnSyncRules.MAX_ATTEMPTS));
        if (claimed == null || claimed != 1) return;

        ReturnsWriteResponse r;
        try {
            r = plan != null
                ? holdWrites.returnCreateWithExchange(c.shopDomain(), token, c.orderGid(), c.createdAt(), lines, plan.lines())
                : writes.returnCreate(c.shopDomain(), token, c.orderGid(), c.createdAt(), lines);
        } catch (IllegalArgumentException e) {
            r = new ReturnsWriteResponse(ReturnsWriteResponse.Kind.DEFINITE, null, null, "refused before sending", List.of());
        } catch (RuntimeException e) {
            r = new ReturnsWriteResponse(ReturnsWriteResponse.Kind.AMBIGUOUS, null, null,
                "unexpected (" + e.getClass().getSimpleName() + ")", List.of());
        }
        ReturnsWriteResponse res = r;
        if (res.ok()) {
            String gid = res.payload().path("return").path("id").asText("");
            String name = res.payload().path("return").path("name").asText(null);
            if (gid.isEmpty()) {
                finishCreate(c, "failed_ambiguous", null, null, "no return id in the answer");
                return;
            }
            finishCreate(c, "created", gid, name, null);
            inTenant(t, () -> {
                new ReturnRequestLifecycle(jdbc).event(t, c.requestId(), "shopify_return_created", null,
                    eventMeta("return_name", name));
                return null;
            });
            if (plan != null) holds.recordCycle(t, c.requestId(), gid, plan, res.payload());
            Ctx now = inTenant(t, () -> load(t, c.requestId()));
            if (now != null) verify(now);
        } else if (res.denied()) {
            finishCreate(c, "skipped", null, null, null, "no_permission");
        } else if (res.definite()) {
            finishCreate(c, "failed", null, null, res.reason());
        } else {
            finishCreate(c, "failed_ambiguous", null, null, res.reason());
        }
    }

    // ── R4: the hold steps ─────────────────────────────────────────────────────────────────────

    /** The R4 switch is still on and the token still has the three write scopes. */
    private static boolean holdStillApplies(Ctx c) {
        return c.holdOn() && "exchange".equals(c.type()) && ShopifyExchangeHoldService.scopesGranted(c.scopes());
    }

    /** The request was marked held at submit but can't be held now: it syncs exactly as before R4 (return only). */
    private void dropHold(Ctx c, String reason) {
        inTenant(c.tenantId(), () -> {
            int n = jdbc.update("UPDATE return_requests SET shopify_exchange_hold = false WHERE id = ? AND tenant_id = ? " +
                "AND shopify_exchange_hold AND NOT EXISTS (SELECT 1 FROM shopify_exchange_holds h WHERE h.tenant_id = ? " +
                "AND h.request_id = ?)", c.requestId(), c.tenantId(), c.tenantId(), c.requestId());
            if (n == 1) {
                new ReturnRequestLifecycle(jdbc).event(c.tenantId(), c.requestId(), "shopify_exchange_not_held", null,
                    eventMeta("reason", reason));
                // R4e: a replacement already sent while the hold was still planned owes its Step 5a −1 after all.
                com.traceability.inventory.ShopifyInventoryService.reopenExchangeLineSkips(jdbc, c.tenantId(), c.requestId());
            }
            return null;
        });
    }

    /** Guards the one in-run re-entry of {@link #sync} after {@link #freshCycle} started a new cycle. */
    private static final ThreadLocal<Boolean> reentered = ThreadLocal.withInitial(() -> false);

    /**
     * After the return exists: adopt the cycle when the create's answer was lost (settled by the marker read), then
     * either undo the hold (the request ended before dispatch) or take the cycle's next steps (process → read back →
     * move → hold). A price Shopify shows differently from Traced's → needs_review; the hold is kept. True when a fresh
     * cycle was started (the caller creates the new return in the same run).
     */
    private boolean holdStep(Ctx c) {
        UUID t = c.tenantId();
        boolean hasCycle = Boolean.TRUE.equals(inTenant(t, () -> jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM shopify_exchange_holds WHERE tenant_id = ? AND request_id = ? AND return_gid = ?)",
            Boolean.class, t, c.requestId(), c.returnGid())));
        if (!hasCycle) {
            if (holdEnded(c)) return freshCycle(c);   // nothing of ours in Shopify to undo — the normal end follows
            Map<UUID, String> returnedLineOf = new HashMap<>();
            for (Item i : inTenant(t, () -> items(t, c.requestId()))) returnedLineOf.put(i.id(), i.lineGid());
            if (!holds.adopt(t, c.requestId(), c.returnGid(), returnedLineOf)) return false;
        }
        if (holdEnded(c) && holds.undoable(t, c.requestId())) {
            holds.undo(t, c.requestId(), holdEndReason(c));
            return false;
        }
        if (holds.replacementLeft(t, c.requestId())) {   // R4c: dispatched — fulfil the exchange line in Shopify
            // R4e: a Lookup exchange can leave in the same transaction that created it — its exchange line is
            // processed (and moved to Main) first, so there is a fulfillment order to fulfil.
            if (holds.awaitingProcess(t, c.requestId()) && holds.advance(t, c.requestId())) review(c, "exchange_price_mismatch");
            holds.fulfil(t, c.requestId());
            return false;
        }
        if (holdEnded(c)) return freshCycle(c);
        if (holds.advance(t, c.requestId())) review(c, "exchange_price_mismatch");
        return false;
    }

    /**
     * R4d — a released hold whose request still wants one (re-approval after an auto-release, merge, add item: a
     * {@code shopify_exchange_rehold_wanted} event after the release) starts a FRESH Shopify return once the old one is
     * fully settled: every hold row undone, the return ended (cancel / close recorded) and no S5 step left unsettled.
     * The old cycle's process / remove / cancel / close rows become {@code retired} (read by nothing), the request's
     * sync columns are cleared and the release is lifted — the next pass creates the return with every line of the
     * request, then process → move → hold. Nothing is sent here. True when the fresh cycle started.
     */
    private boolean freshCycle(Ctx c) {
        UUID t = c.tenantId();
        if (c.holdReleasedAt() == null || c.merged() || c.returnGid() == null) return false;
        if (!Set.of("requested", "approved", "pickup_booked", "received").contains(c.status())) return false;
        if (!holdStillApplies(c)) return false;
        return Boolean.TRUE.equals(inTenant(t, () -> {
            boolean wanted = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM return_request_events e WHERE e.tenant_id = ? AND e.request_id = ? " +
                "  AND e.event_type = 'shopify_exchange_rehold_wanted' AND e.occurred_at >= ?)",
                Boolean.class, t, c.requestId(), java.sql.Timestamp.from(c.holdReleasedAt())));
            if (!wanted) return false;
            boolean settled = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT NOT EXISTS (SELECT 1 FROM shopify_exchange_holds h WHERE h.tenant_id = ? AND h.request_id = ? " +
                "         AND h.state NOT IN ('undone')) " +
                "   AND EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = ? AND a.request_id = ? " +
                "         AND a.action IN ('cancel', 'close') AND a.status IN ('applied', 'skipped', 'resolved')) " +
                "   AND NOT EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = ? AND a.request_id = ? " +
                "         AND a.action <> 'refund' AND a.status NOT IN ('applied', 'skipped', 'resolved'))",
                Boolean.class, t, c.requestId(), t, c.requestId(), t, c.requestId()));
            if (!settled) return false;
            String old = c.returnGid().substring(c.returnGid().lastIndexOf('/') + 1);
            jdbc.update("UPDATE shopify_return_actions SET action = 'retired', unit_key = action || ':' || unit_key || '@' || ? " +
                "WHERE tenant_id = ? AND request_id = ? AND action IN ('process', 'remove', 'cancel', 'close')",
                old, t, c.requestId());
            int n = jdbc.update("UPDATE return_requests SET shopify_sync_status = NULL, shopify_sync_reason = NULL, " +
                "    shopify_sync_error = NULL, shopify_sync_attempts = 0, shopify_sync_attempted_at = NULL, " +
                "    shopify_sync_verified_at = NULL, shopify_return_gid = NULL, shopify_return_name = NULL, " +
                "    shopify_sync_lines = NULL, shopify_hold_released_at = NULL " +
                "WHERE id = ? AND tenant_id = ? AND shopify_return_gid = ? AND shopify_hold_released_at IS NOT NULL",
                c.requestId(), t, c.returnGid());
            if (n != 1) throw new IllegalStateException("fresh cycle: request changed meanwhile");
            new ReturnRequestLifecycle(jdbc).event(t, c.requestId(), "shopify_exchange_new_cycle", null,
                eventMeta("old_return_gid", c.returnGid()));
            return true;
        }));
    }

    private void finishCreate(Ctx c, String status, String gid, String name, String error) {
        finishCreate(c, status, gid, name, error, null);
    }

    private void finishCreate(Ctx c, String status, String gid, String name, String error, String reason) {
        try {
            inTenant(c.tenantId(), () -> jdbc.update(
                "UPDATE return_requests SET shopify_sync_status = ?, shopify_return_gid = ?, shopify_return_name = ?, " +
                "    shopify_sync_error = ?, shopify_sync_reason = ? " +
                "WHERE id = ? AND tenant_id = ? AND shopify_sync_status = 'pending'",
                status, gid, name, error, reason, c.requestId(), c.tenantId()));
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // Another request already holds this Shopify return (should never happen) — never guess: a person checks.
            inTenant(c.tenantId(), () -> jdbc.update(
                "UPDATE return_requests SET shopify_sync_status = 'failed_ambiguous', " +
                "    shopify_sync_error = 'Shopify answered with a return another request holds' " +
                "WHERE id = ? AND tenant_id = ? AND shopify_sync_status = 'pending'", c.requestId(), c.tenantId()));
        }
    }

    /** Recorded, quiet, never retried by itself ("Not synced: <reason>"). Only from not-attempted / failed. */
    private void skip(Ctx c, String reason) {
        inTenant(c.tenantId(), () -> jdbc.update(
            "UPDATE return_requests SET shopify_sync_status = 'skipped', shopify_sync_reason = ?, shopify_sync_error = NULL " +
            "WHERE id = ? AND tenant_id = ? AND (shopify_sync_status IS NULL OR shopify_sync_status = 'failed')",
            reason, c.requestId(), c.tenantId()));
    }

    /**
     * S5b — the exchange's line notes, by Shopify line: the replacement (product / variant), the frozen collect, the
     * warning. One item (every request before 2026-12-01): exactly the old single note. Several items (merged / multi-
     * item request): each line names its own replacements ("A / M, B / L × 2"); the money part rides on the FIRST line
     * only (it is the request's one amount, not per line), the marker and the warning on every line.
     */
    private Map<String, String> exchangeNotes(Ctx c, List<Item> coming) {
        Map<String, Object> money = jdbc.queryForList(
            "SELECT rr.booking_status, rr.exchange_kind, " + ExchangeCod.FROZEN_SQL + " AS collect, " +
            "       (SELECT a.customer_owed FROM return_request_amounts a WHERE a.request_id = rr.id " +
            "          AND a.tenant_id = rr.tenant_id AND a.fee_kind = 'exchange') AS owed " +
            "FROM return_requests rr WHERE rr.id = ? AND rr.tenant_id = ?", c.requestId(), c.tenantId())
            .stream().findFirst().orElse(Map.of());
        Map<UUID, String> labelByItem = new HashMap<>();
        jdbc.query(
            "SELECT i.id, p.title AS product, v.title AS variant FROM return_request_items i " +
            "LEFT JOIN variants v ON v.id = i.replacement_variant_id AND v.tenant_id = i.tenant_id " +
            "LEFT JOIN products p ON p.id = v.product_id AND p.tenant_id = i.tenant_id " +
            "WHERE i.request_id = ? AND i.tenant_id = ? AND i.replacement_variant_id IS NOT NULL",
            (org.springframework.jdbc.core.RowCallbackHandler) rs -> labelByItem.put(rs.getObject("id", UUID.class),
                label(rs.getString("product"), rs.getString("variant"))),
            c.requestId(), c.tenantId());
        boolean manual = "manual".equals(money.get("booking_status"));
        boolean replacement = ReplacementRule.KIND_REPLACEMENT.equals(money.get("exchange_kind"));
        java.math.BigDecimal collect = (java.math.BigDecimal) money.get("collect");
        java.math.BigDecimal owed = (java.math.BigDecimal) money.get("owed");
        Map<String, List<String>> byLine = new LinkedHashMap<>();
        for (Item i : coming) {
            if (i.lineGid() == null) continue;
            byLine.computeIfAbsent(i.lineGid(), k -> new ArrayList<>()).add(labelByItem.get(i.id()));
        }
        Map<String, String> out = new LinkedHashMap<>();
        boolean single = coming.size() == 1;
        boolean first = true;
        for (Map.Entry<String, List<String>> e : byLine.entrySet()) {
            String label = single ? e.getValue().get(0) : grouped(e.getValue());
            out.put(e.getKey(), ShopifyReturnSyncRules.exchangeNote(c.reference(), label,
                first ? collect : null, first ? owed : null, manual, replacement));
            first = false;
        }
        return out;
    }

    private static String label(String product, String variant) {
        return product == null ? variant
            : (variant == null || variant.isBlank() || "Default Title".equals(variant)) ? product : product + " / " + variant;
    }

    /** "a, b × 2" — equal labels counted, first-seen order. */
    private static String grouped(List<String> labels) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String l : labels) counts.merge(String.valueOf(l), 1, Integer::sum);
        List<String> out = new ArrayList<>();
        counts.forEach((l, n) -> out.add(n > 1 ? l + " \u00d7 " + n : l));
        return String.join(", ", out);
    }

    private void markStuckPending(UUID tenantId, UUID requestId) {
        inTenant(tenantId, () -> jdbc.update(
            "UPDATE return_requests SET shopify_sync_status = 'failed_ambiguous', " +
            "    shopify_sync_error = 'no answer recorded (pending too long)' " +
            "WHERE id = ? AND tenant_id = ? AND shopify_sync_status = 'pending' " +
            "  AND shopify_sync_attempted_at < now() - make_interval(mins => ?)",
            requestId, tenantId, ShopifyReturnSyncRules.STUCK_PENDING_MINUTES));
    }

    /** An unconfirmed create: read the order's returns for this request's marker (a read — never a re-send). */
    private void resolveAmbiguousCreate(Ctx c) {
        if (c.orderGid() == null || c.shopDomain() == null) return;
        String token = token(c);
        if (token == null) return;
        JsonNode order;
        try {
            order = writes.orderReturnNotes(c.shopDomain(), token, c.orderGid());
        } catch (RuntimeException e) {
            log.warn("Shopify return sync: marker read failed tenant={} request={} cause={}", c.tenantId(), c.requestId(),
                e.getClass().getSimpleName());
            return;
        }
        String marker = ShopifyReturnSyncRules.marker(c.reference());
        List<JsonNode> found = new ArrayList<>();
        // R4d: a return an earlier cycle of this request created and ended is never this create's return.
        Set<String> retired = new HashSet<>(inTenant(c.tenantId(), () -> jdbc.queryForList(
            "SELECT metadata->>'old_return_gid' FROM return_request_events WHERE tenant_id = ? AND request_id = ? " +
            "AND event_type = 'shopify_exchange_new_cycle'", String.class, c.tenantId(), c.requestId())));
        for (JsonNode ret : order.path("returns").path("nodes")) {
            if (retired.contains(ret.path("id").asText())) continue;
            for (JsonNode l : ret.path("returnLineItems").path("nodes")) {
                if (l.path("returnReasonNote").asText("").contains(marker)) { found.add(ret); break; }
            }
        }
        UUID t = c.tenantId();
        if (found.size() == 1) {
            String gid = found.get(0).path("id").asText();
            String name = found.get(0).path("name").asText(null);
            int n = inTenant(t, () -> jdbc.update(
                "UPDATE return_requests SET shopify_sync_status = 'created', shopify_return_gid = ?, shopify_return_name = ?, " +
                "    shopify_sync_error = NULL WHERE id = ? AND tenant_id = ? AND shopify_sync_status = 'failed_ambiguous'",
                gid, name, c.requestId(), t));
            if (n == 1) {
                inTenant(t, () -> {
                    new ReturnRequestLifecycle(jdbc).event(t, c.requestId(), "shopify_return_found", null,
                        eventMeta("return_name", name));
                    return null;
                });
            }
        } else if (found.size() > 1) {
            inTenant(t, () -> jdbc.update(
                "UPDATE return_requests SET shopify_sync_status = 'needs_review', shopify_sync_reason = 'several_returns_found' " +
                "WHERE id = ? AND tenant_id = ? AND shopify_sync_status = 'failed_ambiguous'", c.requestId(), t));
        }
    }

    // ── read-back ──────────────────────────────────────────────────────────────────────────────

    private void verify(Ctx c) {
        String token = token(c);
        if (token == null) return;
        JsonNode ret;
        try {
            ret = reads.fetchReturn(c.shopDomain(), token, c.returnGid());
        } catch (RuntimeException e) {
            log.warn("Shopify return sync: read-back failed tenant={} request={} cause={}", c.tenantId(), c.requestId(),
                e.getClass().getSimpleName());
            return;
        }
        UUID t = c.tenantId();
        if (ret == null) {
            review(c, "not_found_in_shopify");
            return;
        }
        Map<String, Integer> expected = new HashMap<>();
        try {
            for (JsonNode s : MAPPER.readTree(c.syncLines() == null ? "[]" : c.syncLines())) {
                expected.merge(s.path("fulfillmentLineItemGid").asText(), s.path("quantity").asInt(), Integer::sum);
            }
        } catch (Exception e) {
            review(c, "readback_mismatch");
            return;
        }
        Map<String, Integer> actual = new HashMap<>();
        String marker = ShopifyReturnSyncRules.marker(c.reference());
        boolean markerOk = true;
        for (JsonNode l : ret.path("returnLineItems").path("nodes")) {
            actual.merge(l.path("fulfillmentLineItem").path("id").asText(""), l.path("quantity").asInt(), Integer::sum);
            if (!l.path("returnReasonNote").asText("").contains(marker)) markerOk = false;
        }
        boolean orderOk = c.orderGid() != null && c.orderGid().equals(ret.path("order").path("id").asText());
        if (markerOk && orderOk && expected.equals(actual)) {
            inTenant(t, () -> jdbc.update(
                "UPDATE return_requests SET shopify_sync_verified_at = now() WHERE id = ? AND tenant_id = ? " +
                "AND shopify_sync_status = 'created'", c.requestId(), t));
        } else {
            review(c, "readback_mismatch");
        }
    }

    private void review(Ctx c, String reason) {
        inTenant(c.tenantId(), () -> jdbc.update(
            "UPDATE return_requests SET shopify_sync_status = 'needs_review', shopify_sync_reason = ? " +
            "WHERE id = ? AND tenant_id = ? AND shopify_sync_status = 'created'", reason, c.requestId(), c.tenantId()));
        log.info("Shopify return sync: needs review tenant={} request={} reason={}", c.tenantId(), c.requestId(), reason);
    }

    // ── later actions on the created return ────────────────────────────────────────────────────

    /** A Shopify return line as read: units, processed units, the line item / fulfillment line item it returns. */
    static final class RLine {
        final String id, fli, lineItem;
        final int quantity;
        int processed;
        RLine(String id, String fli, String lineItem, int quantity, int processed) {
            this.id = id; this.fli = fli; this.lineItem = lineItem; this.quantity = quantity; this.processed = processed;
        }
        int unprocessed() { return Math.max(0, quantity - processed); }
    }

    static final class RfoLine {
        final String id, fli;
        int remaining;
        RfoLine(String id, String fli, int remaining) { this.id = id; this.fli = fli; this.remaining = remaining; }
    }

    private void act(Ctx c) {
        UUID t = c.tenantId();
        List<Item> items = inTenant(t, () -> items(t, c.requestId()));
        Map<String, Action> done = inTenant(t, () -> actions(t, c.requestId()));
        boolean terminal = ShopifyReturnSyncRules.TERMINAL.contains(c.status()) || holdEnded(c);
        // R4: a released hold — the items are still awaited in Traced, but this Shopify return ends now (a later
        // approval, a merge or an added item holds again with a fresh return); nothing graded holds the end.
        List<Item> blockItems = c.hold() && c.holdReleasedAt() != null && !c.merged()
            && items.stream().noneMatch(Item::graded) ? List.of() : null;
        List<Item> toProcess = new ArrayList<>();
        for (Item i : items) {
            if (!i.graded()) continue;
            Action a = done.get("process:" + i.id());
            if (a == null || a.retryable()) toProcess.add(i);
        }
        boolean ended = done.values().stream().anyMatch(a ->
            ("close".equals(a.action()) || "cancel".equals(a.action()))
                && (Set.of("applied", "skipped", "resolved", "failed_ambiguous", "needs_review").contains(a.status())
                    || ("failed".equals(a.status()) && a.attempts() >= ShopifyReturnSyncRules.MAX_ATTEMPTS)));
        // R3: the refund record is due even when the return already ended (Shopify closes a fully processed return
        // by itself, so the close is usually recorded "already closed" before the refund exists) — never skip it here.
        List<RefundRow> refunds = inTenant(t, () -> refundRows(jdbc, t, c.requestId()));
        boolean refundWork = refundWork(c, refunds, done);
        if (toProcess.isEmpty() && !refundWork && (!terminal || ended)) return;
        // Process always comes before close / cancel, whichever Traced event came first: while an item is still
        // awaited or came back ungraded, the return's end is PENDING (no Shopify read, no call) — the grading's
        // sync processes it, then ends it. In Traced's own flow 'exchanged' / refunded / closed leave no such item;
        // this guards any out-of-order arrival of the end before the grading.
        // The checks that need no Shopify read (ret = null) — while one blocks and nothing is to process, no call.
        if (toProcess.isEmpty() && !refundWork
                && !ShopifyReturnSyncRules.endBlockers(c, blockItems != null ? blockItems : items, null,
                    refundClaims(c.type(), c.status(), refunds, done),
                    openHold(c)).isEmpty()) {
            return;
        }

        String token = token(c);
        if (token == null) return;
        JsonNode ret;
        try {
            ret = reads.fetchReturn(c.shopDomain(), token, c.returnGid());
        } catch (RuntimeException e) {
            log.warn("Shopify return sync: return read failed tenant={} request={} cause={}", t, c.requestId(),
                e.getClass().getSimpleName());
            return;
        }
        if (ret == null) { review(c, "not_found_in_shopify"); return; }
        String status = ret.path("status").asText("");
        boolean weCancelled = done.containsKey("cancel:return") && "applied".equals(done.get("cancel:return").status());
        if (("CANCELED".equals(status) || "DECLINED".equals(status)) && !weCancelled) {
            review(c, "ended_in_shopify");
            return;
        }
        List<RLine> lines = new ArrayList<>();
        for (JsonNode l : ret.path("returnLineItems").path("nodes")) {
            lines.add(new RLine(l.path("id").asText(), l.path("fulfillmentLineItem").path("id").asText(""),
                l.path("fulfillmentLineItem").path("lineItem").path("id").asText(""),
                l.path("quantity").asInt(), l.path("processedQuantity").asInt()));
        }
        List<RfoLine> rfo = new ArrayList<>();
        for (JsonNode o : ret.path("reverseFulfillmentOrders").path("nodes")) {
            for (JsonNode li : o.path("lineItems").path("nodes")) {
                int disposed = 0;
                for (JsonNode d : li.path("dispositions")) disposed += d.path("quantity").asInt();
                rfo.add(new RfoLine(li.path("id").asText(), li.path("fulfillmentLineItem").path("id").asText(""),
                    Math.max(0, li.path("totalQuantity").asInt() - disposed)));
            }
        }
        String mainGid = inTenant(t, () -> jdbc.query(
            "SELECT shopify_location_id FROM locations WHERE tenant_id = ? AND is_fulfillment " +
            "AND shopify_location_id IS NOT NULL LIMIT 1", rs -> rs.next() ? rs.getString(1) : null, t));

        for (Item i : toProcess) processUnit(c, token, i, status, lines, rfo, mainGid);

        // R3: process first, then record the refund (refund requests at 'refunded', owed exchanges at 'exchanged').
        if (refundWork) recordRefunds(c, token, items);

        // After the read: every end blocker, including the ones that need Shopify's answer (R4 plugs in there).
        Map<String, Action> now = inTenant(t, () -> actions(t, c.requestId()));
        List<RefundRow> refundsNow = inTenant(t, () -> refundRows(jdbc, t, c.requestId()));
        if (!terminal || !ShopifyReturnSyncRules.endBlockers(c, blockItems != null ? blockItems : items, ret,
                refundClaims(c.type(), c.status(), refundsNow, now), openHold(c)).isEmpty()) return;
        // Every graded unit must be settled before the return is ended in Shopify.
        for (Item i : items) {
            if (!i.graded()) continue;
            Action a = now.get("process:" + i.id());
            if (a == null || !a.finalForProcess()) return;
        }
        if (now.containsKey("cancel:return") || now.containsKey("close:return")) {
            Action end = now.containsKey("cancel:return") ? now.get("cancel:return") : now.get("close:return");
            if (!end.retryable()) return;
        }
        boolean processedAny = lines.stream().anyMatch(l -> l.processed > 0);
        if (!processedAny) {
            endReturn(c, token, "cancel", status);
            return;
        }
        for (RLine l : lines) {
            if (l.unprocessed() > 0) removeUnits(c, token, l);
        }
        endReturn(c, token, "close", status);
    }

    private void processUnit(Ctx c, String token, Item i, String shopifyStatus, List<RLine> lines, List<RfoLine> rfo,
                             String mainGid) {
        UUID t = c.tenantId();
        String key = i.id().toString();
        if ("CLOSED".equals(shopifyStatus)) {
            recordWithoutCall(c, "process", key, i.id(), "skipped", "return_closed_in_shopify");
            return;
        }
        RLine line = null;
        for (RLine l : lines) {
            if (l.lineItem.equals(i.lineGid()) && l.unprocessed() > 0) { line = l; break; }
        }
        if (line == null) {
            boolean anyLine = lines.stream().anyMatch(l -> l.lineItem.equals(i.lineGid()));
            recordWithoutCall(c, "process", key, i.id(), "skipped",
                anyLine ? "already_processed_in_shopify" : "not_in_shopify_return");
            return;
        }
        if (!claimAction(c, "process", key, i.id())) return;
        RfoLine rl = null;
        for (RfoLine r : rfo) {
            if (r.fli.equals(line.fli) && r.remaining > 0) { rl = r; break; }
        }
        String rfoId = rl == null ? null : rl.id;
        // Unconfirmed in 2026-04 whether NOT_RESTOCKED needs a location: first without one; a DEFINITE refusal (nothing
        // applied) → once more at the Traced Main location. The reason records which shape Shopify took.
        String lineGid = line.id;
        ReturnsWriteResponse r = call(() -> writes.returnProcessNotRestocked(c.shopDomain(), token, c.returnGid(),
            lineGid, rfoId, 1, null));
        String shape = "not_restocked";
        if (r.definite() && mainGid != null) {
            r = call(() -> writes.returnProcessNotRestocked(c.shopDomain(), token, c.returnGid(), lineGid, rfoId, 1, mainGid));
            shape = "not_restocked_at_main";
        }
        if (r.ok()) {
            line.processed++;
            if (rl != null) rl.remaining--;
            finishAction(c, "process", key, "applied", shape, null);
        } else if (r.denied()) {
            finishAction(c, "process", key, "skipped", "no_permission", null);
        } else if (r.definite()) {
            finishAction(c, "process", key, "failed", null, r.reason());
        } else {
            Integer processedNow = processedOf(c, token, line.id);
            if (processedNow != null && processedNow > line.processed) {
                line.processed++;
                if (rl != null) rl.remaining--;
                finishAction(c, "process", key, "applied", "confirmed_by_readback", r.reason());
            } else {
                finishAction(c, "process", key, "failed_ambiguous", null, r.reason());
            }
        }
    }

    // ── R3: the refund record ──────────────────────────────────────────────────────────────────

    /**
     * R3 (approved 2026-12-07) — ONE refundCreate per return_refunds row that isn't voided, a RECORD of money the
     * merchant paid outside Shopify (no lines, no restock, no shipping, notify false; @idempotent key
     * traced-refund-&lt;row id&gt;). Runs after every graded unit's process is settled. Before every send the order's
     * payments are read fresh: only an order paid entirely through manual gateways (COD / manual) is recorded
     * ({@link ShopifyReturnSyncRules#refundPlan}); anything else is skipped quietly ("Record it yourself"). Claim before
     * call; ONE attempt; DEFINITE → retried (≤ 5); AMBIGUOUS → never re-sent: settled by reading the order's refunds for
     * the row's marker, else a person checks. No transaction is open during a Shopify call.
     */
    private void recordRefunds(Ctx c, String token, List<Item> items) {
        UUID t = c.tenantId();
        Map<String, Action> acts = inTenant(t, () -> actions(t, c.requestId()));
        for (Item i : items) {
            if (!i.graded()) continue;
            Action a = acts.get("process:" + i.id());
            if (a == null || !a.finalForProcess()) return;      // process first — the refund waits for it
        }
        List<RefundRow> rows = inTenant(t, () -> refundRows(jdbc, t, c.requestId()));
        List<RefundRow> toSend = new ArrayList<>();
        List<RefundRow> toSettle = new ArrayList<>();
        for (RefundRow r : rows) {
            if (r.voided()) continue;
            Action a = acts.get("refund:" + r.id());
            if (a == null || a.retryable()) toSend.add(r);
            else if ("failed_ambiguous".equals(a.status())) toSettle.add(r);
        }
        if (toSend.isEmpty() && toSettle.isEmpty()) return;
        if (c.orderGid() == null || !c.orderGid().startsWith("gid://shopify/Order/")) {
            for (RefundRow r : toSend) recordRefundWithoutCall(c, r, "skipped", "not_a_shopify_order");
            return;
        }
        if (!ShopifyGateway.isScopeGranted("write_orders", c.scopes())) {
            for (RefundRow r : toSend) recordRefundWithoutCall(c, r, "skipped", "no_permission");
            return;
        }
        ShopifyReturnsWriteGateway.PaymentState ps;
        try {
            ps = writes.orderPaymentState(c.shopDomain(), token, c.orderGid());
        } catch (ShopifyReturnsAccessDeniedException e) {
            for (RefundRow r : toSend) recordRefundWithoutCall(c, r, "skipped", "no_permission");
            return;
        } catch (RuntimeException e) {
            log.warn("Shopify return sync: payment read failed tenant={} request={} cause={}", t, c.requestId(),
                e.getClass().getSimpleName());
            return;                                             // later; no attempt spent
        }
        for (RefundRow r : toSettle) {
            String found = refundWithMarker(ps, c, r);
            if (found != null) settleRefund(c, r, "failed_ambiguous", "applied", "confirmed_by_readback", found);
        }
        Map<String, java.math.BigDecimal> sentNow = new HashMap<>();
        for (RefundRow r : toSend) {
            String already = refundWithMarker(ps, c, r);
            if (already != null) {                              // Shopify already holds it (an earlier answer was lost)
                recordRefundWithoutCall(c, r, "applied", "found_in_shopify");
                inTenant(t, () -> jdbc.update("UPDATE shopify_return_actions SET shopify_refund_gid = ? WHERE tenant_id = ? " +
                    "AND request_id = ? AND action = 'refund' AND unit_key = ?", already, t, c.requestId(), r.id().toString()));
                continue;
            }
            ShopifyReturnSyncRules.RefundPlan plan = ShopifyReturnSyncRules.refundPlan(ps.transactions(), sentNow, r.amount());
            if (!plan.send()) {
                recordRefundWithoutCall(c, r, "skipped", plan.skipReason());
                continue;
            }
            if (!claimRefund(c, r)) continue;
            String note = ShopifyReturnSyncRules.refundNote(c.reference(), r.id());
            ReturnsWriteResponse res = call(() -> writes.refundCreateRecord(c.shopDomain(), token, c.orderGid(),
                plan.parentGid(), plan.gateway(), r.amount(), note, ShopifyReturnSyncRules.refundKey(r.id())));
            if (res.ok()) {
                String gid = res.payload() == null ? null : res.payload().path("refund").path("id").asText(null);
                settleRefund(c, r, "pending", "applied", null, gid);
                sentNow.merge(plan.parentGid(), r.amount(), java.math.BigDecimal::add);
            } else if (res.denied()) {
                finishAction(c, "refund", r.id().toString(), "skipped", "no_permission", null);
            } else if (res.definite()) {
                finishAction(c, "refund", r.id().toString(), "failed", null, res.reason());
            } else {
                String found = null;
                try {
                    found = refundWithMarker(writes.orderPaymentState(c.shopDomain(), token, c.orderGid()), c, r);
                } catch (RuntimeException e) {
                    log.warn("Shopify return sync: refund read-back failed tenant={} request={} cause={}", t,
                        c.requestId(), e.getClass().getSimpleName());
                }
                if (found != null) {
                    settleRefund(c, r, "pending", "applied", "confirmed_by_readback", found);
                    sentNow.merge(plan.parentGid(), r.amount(), java.math.BigDecimal::add);
                } else {
                    finishAction(c, "refund", r.id().toString(), "failed_ambiguous", null, res.reason());
                }
            }
        }
    }

    /** The id of the order's refund carrying this row's note marker, or null. */
    private static String refundWithMarker(ShopifyReturnsWriteGateway.PaymentState ps, Ctx c, RefundRow r) {
        if (ps == null) return null;
        String marker = ShopifyReturnSyncRules.refundMarker(r.id());
        for (ShopifyReturnsWriteGateway.OrderRefund o : ps.refunds()) {
            String n = o.note() == null ? "" : o.note();
            if (n.contains(c.reference()) && n.contains(marker)) return o.id();
        }
        return null;
    }

    /** Claim-before-call for one refund row: a new row, or a definitely failed one within its attempts. */
    private boolean claimRefund(Ctx c, RefundRow r) {
        List<UUID> id = inTenant(c.tenantId(), () -> jdbc.queryForList(
            "INSERT INTO shopify_return_actions (tenant_id, request_id, action, unit_key, return_refund_id, amount, status, " +
            "    attempts, attempted_at) VALUES (?, ?, 'refund', ?, ?, ?, 'pending', 1, now()) " +
            "ON CONFLICT (tenant_id, request_id, action, unit_key) DO UPDATE SET status = 'pending', " +
            "    attempts = shopify_return_actions.attempts + 1, attempted_at = now(), error = NULL, updated_at = now() " +
            "WHERE shopify_return_actions.status = 'failed' AND shopify_return_actions.attempts < ? " +
            "RETURNING id",
            UUID.class, c.tenantId(), c.requestId(), r.id().toString(), r.id(), r.amount(), ShopifyReturnSyncRules.MAX_ATTEMPTS));
        return !id.isEmpty();
    }

    /** A refund row decided without a call (skipped / found in Shopify). Only a new row or a definitely failed one. */
    private void recordRefundWithoutCall(Ctx c, RefundRow r, String status, String reason) {
        inTenant(c.tenantId(), () -> jdbc.update(
            "INSERT INTO shopify_return_actions (tenant_id, request_id, action, unit_key, return_refund_id, amount, status, " +
            "    reason, done_at) VALUES (?, ?, 'refund', ?, ?, ?, ?, ?, now()) " +
            "ON CONFLICT (tenant_id, request_id, action, unit_key) DO UPDATE SET status = EXCLUDED.status, " +
            "    reason = EXCLUDED.reason, done_at = now(), updated_at = now() " +
            "WHERE shopify_return_actions.status = 'failed'",
            c.tenantId(), c.requestId(), r.id().toString(), r.id(), r.amount(), status, reason));
    }

    private void settleRefund(Ctx c, RefundRow r, String from, String status, String reason, String gid) {
        inTenant(c.tenantId(), () -> jdbc.update(
            "UPDATE shopify_return_actions SET status = ?, reason = ?, shopify_refund_gid = ?, error = NULL, " +
            "    updated_at = now(), done_at = now() " +
            "WHERE tenant_id = ? AND request_id = ? AND action = 'refund' AND unit_key = ? AND status = ?",
            status, reason, gid, c.tenantId(), c.requestId(), r.id().toString(), from));
        if ("applied".equals(status)) {
            inTenant(c.tenantId(), () -> {
                Map<String, Object> m = new HashMap<>();
                m.put("refund_id", r.id().toString());
                m.put("amount", r.amount().toPlainString());
                m.put("currency", r.currency());
                new ReturnRequestLifecycle(jdbc).event(c.tenantId(), c.requestId(), "shopify_refund_recorded", null, m);
                return null;
            });
        }
    }

    private void removeUnits(Ctx c, String token, RLine l) {
        if (!claimAction(c, "remove", l.id, null)) return;
        ReturnsWriteResponse r = call(() -> writes.removeFromReturn(c.shopDomain(), token, c.returnGid(), l.id,
            l.unprocessed()));
        if (r.ok()) {
            finishAction(c, "remove", l.id, "applied", null, null);
        } else if (r.denied()) {
            finishAction(c, "remove", l.id, "skipped", "no_permission", null);
        } else {
            // Unconfirmed in 2026-04 whether a partly processed return accepts this — a person checks, no retry.
            finishAction(c, "remove", l.id, "needs_review", r.definite() ? "refused_by_shopify" : "no_confirmed_answer",
                r.reason());
        }
    }

    /** cancel (nothing came back) or close. Tolerates Shopify having ended / closed it already. */
    private void endReturn(Ctx c, String token, String action, String shopifyStatus) {
        String wantStatus = "cancel".equals(action) ? "CANCELED" : "CLOSED";
        if (wantStatus.equals(shopifyStatus)) {
            recordWithoutCall(c, action, "return", null, "applied", "already_" + ("cancel".equals(action) ? "cancelled" : "closed"));
            return;
        }
        if (!claimAction(c, action, "return", null)) return;
        ReturnsWriteResponse r = call(() -> "cancel".equals(action)
            ? writes.returnCancel(c.shopDomain(), token, c.returnGid())
            : writes.returnClose(c.shopDomain(), token, c.returnGid()));
        if (r.ok()) {
            finishAction(c, action, "return", "applied", null, null);
            return;
        }
        if (r.denied()) {
            finishAction(c, action, "return", "skipped", "no_permission", null);
            return;
        }
        String statusNow = statusOf(c, token);
        if (wantStatus.equals(statusNow)) {
            finishAction(c, action, "return", "applied", "confirmed_by_readback", r.reason());
        } else if ("cancel".equals(action)) {
            finishAction(c, action, "return", "needs_review", r.definite() ? "refused_by_shopify" : "no_confirmed_answer",
                r.reason());
        } else if (r.definite()) {
            finishAction(c, action, "return", "failed", null, r.reason());
        } else {
            finishAction(c, action, "return", "failed_ambiguous", null, r.reason());
        }
    }

    private Integer processedOf(Ctx c, String token, String returnLineGid) {
        try {
            JsonNode ret = reads.fetchReturn(c.shopDomain(), token, c.returnGid());
            if (ret == null) return null;
            for (JsonNode l : ret.path("returnLineItems").path("nodes")) {
                if (returnLineGid.equals(l.path("id").asText())) return l.path("processedQuantity").asInt();
            }
        } catch (RuntimeException e) {
            log.warn("Shopify return sync: read after an unconfirmed write failed cause={}", e.getClass().getSimpleName());
        }
        return null;
    }

    private String statusOf(Ctx c, String token) {
        try {
            JsonNode ret = reads.fetchReturn(c.shopDomain(), token, c.returnGid());
            return ret == null ? null : ret.path("status").asText(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private ReturnsWriteResponse call(Supplier<ReturnsWriteResponse> s) {
        try {
            return s.get();
        } catch (IllegalArgumentException e) {
            return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.DEFINITE, null, null, "refused before sending", List.of());
        } catch (RuntimeException e) {
            return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.AMBIGUOUS, null, null,
                "unexpected (" + e.getClass().getSimpleName() + ")", List.of());
        }
    }

    /** Claim-before-call for one action: a new row, or a definitely failed one within its attempts. */
    private boolean claimAction(Ctx c, String action, String key, UUID itemId) {
        List<UUID> id = inTenant(c.tenantId(), () -> jdbc.queryForList(
            "INSERT INTO shopify_return_actions (tenant_id, request_id, action, unit_key, request_item_id, status, " +
            "    attempts, attempted_at) VALUES (?, ?, ?, ?, ?, 'pending', 1, now()) " +
            "ON CONFLICT (tenant_id, request_id, action, unit_key) DO UPDATE SET status = 'pending', " +
            "    attempts = shopify_return_actions.attempts + 1, attempted_at = now(), error = NULL, updated_at = now() " +
            "WHERE shopify_return_actions.status = 'failed' AND shopify_return_actions.attempts < ? " +
            "RETURNING id",
            UUID.class, c.tenantId(), c.requestId(), action, key, itemId, ShopifyReturnSyncRules.MAX_ATTEMPTS));
        return !id.isEmpty();
    }

    private void finishAction(Ctx c, String action, String key, String status, String reason, String error) {
        inTenant(c.tenantId(), () -> jdbc.update(
            "UPDATE shopify_return_actions SET status = ?, reason = ?, error = ?, updated_at = now(), " +
            "    done_at = CASE WHEN ? IN ('applied', 'skipped') THEN now() END " +
            "WHERE tenant_id = ? AND request_id = ? AND action = ? AND unit_key = ? AND status = 'pending'",
            status, reason, error, status, c.tenantId(), c.requestId(), action, key));
    }

    private void recordWithoutCall(Ctx c, String action, String key, UUID itemId, String status, String reason) {
        inTenant(c.tenantId(), () -> jdbc.update(
            "INSERT INTO shopify_return_actions (tenant_id, request_id, action, unit_key, request_item_id, status, reason, " +
            "    done_at) VALUES (?, ?, ?, ?, ?, ?, ?, now()) " +
            "ON CONFLICT (tenant_id, request_id, action, unit_key) DO UPDATE SET status = EXCLUDED.status, " +
            "    reason = EXCLUDED.reason, done_at = now(), updated_at = now() " +
            "WHERE shopify_return_actions.status = 'failed'",
            c.tenantId(), c.requestId(), action, key, itemId, status, reason));
    }

    // ── sweep ──────────────────────────────────────────────────────────────────────────────────

    /** Requests of one tenant with something due (cheap DB reads; Shopify is only called by {@link #sync}). */
    public int sweepTenant(UUID tenantId) {
        boolean listed = rollout.listed(tenantId);
        List<UUID> due = new ArrayList<>(inTenant(tenantId, () -> {
            jdbc.update(
                "UPDATE shopify_return_actions SET status = 'failed_ambiguous', error = 'no answer recorded (pending too long)', " +
                "    updated_at = now() WHERE tenant_id = ? AND status = 'pending' " +
                "  AND attempted_at < now() - make_interval(mins => ?)", tenantId, ShopifyReturnSyncRules.STUCK_PENDING_MINUTES);
            return jdbc.queryForList(
                "SELECT rr.id FROM return_requests rr JOIN tenants t ON t.id = rr.tenant_id " +
                "WHERE rr.tenant_id = ? AND rr.type IN " + ShopifyReturnSyncRules.SYNCED_TYPES_SQL +
                "  AND rr.merged_into_request_id IS NULL " +
                // To create: listed + switched on + decided after switch-on + still to try.
                "  AND ((? AND t.shopify_returns_sync_enabled AND t.shopify_returns_sync_since IS NOT NULL " +
                "        AND rr.decided_at >= t.shopify_returns_sync_since " +
                "        AND rr.status::text NOT IN ('requested', 'rejected', 'cancelled') " +
                "        AND (rr.shopify_sync_status IS NULL " +
                "             OR (rr.shopify_sync_status = 'failed' AND rr.shopify_sync_attempts < ?))) " +
                // R4: a held exchange is created from submit (still 'requested'), while Traced hasn't released it.
                "       OR (? AND t.shopify_returns_sync_enabled AND t.shopify_returns_sync_since IS NOT NULL " +
                "        AND rr.shopify_exchange_hold AND rr.shopify_hold_released_at IS NULL " +
                "        AND rr.status::text = 'requested' AND rr.merged_into_request_id IS NULL " +
                "        AND rr.created_at >= t.shopify_returns_sync_since " +
                "        AND (rr.shopify_sync_status IS NULL " +
                "             OR (rr.shopify_sync_status = 'failed' AND rr.shopify_sync_attempts < ?))) " +
                // R2 gap 3 — returns Traced created (or may have): followed whatever the switch / list says.
                "       OR rr.shopify_sync_status IN ('pending', 'failed_ambiguous') " +
                "       OR (rr.shopify_sync_status = 'resolved' AND rr.shopify_return_gid IS NOT NULL) " +
                "       OR (rr.shopify_sync_status = 'created' AND NOT EXISTS (SELECT 1 FROM shopify_return_actions a " +
                "            WHERE a.tenant_id = rr.tenant_id AND a.request_id = rr.id AND a.action IN ('close', 'cancel') " +
                "              AND a.status IN ('applied', 'skipped', 'resolved'))) " +
                // R3 — a refund still to record (Shopify usually closed the return by itself already).
                "       OR (rr.shopify_sync_status = 'created' AND " + refundWorkSql("rr") + ")) " +
                // R2 gap 4 — a request whose end waits for a person goes last, so it can't starve newer ones.
                "ORDER BY EXISTS (SELECT 1 FROM shopify_return_actions sa WHERE sa.tenant_id = rr.tenant_id " +
                "           AND sa.request_id = rr.id AND " + ShopifyReturnSyncRules.endStuckSql("sa") + "), " +
                "         rr.decided_at, rr.id LIMIT 50",
                UUID.class, tenantId, listed, ShopifyReturnSyncRules.MAX_ATTEMPTS, listed, ShopifyReturnSyncRules.MAX_ATTEMPTS);
        }));
        // R4: held requests the selection above leaves out — merged into another request (their hold is undone and
        // their return ended), and released holds waiting for their fresh cycle (re-approval, merge, add item).
        List<UUID> held = inTenant(tenantId, () -> jdbc.queryForList(
            "SELECT rr.id FROM return_requests rr WHERE rr.tenant_id = ? AND rr.shopify_exchange_hold " +
            "  AND rr.shopify_return_gid IS NOT NULL AND rr.shopify_sync_status = 'created' AND ( " +
            "    (rr.merged_into_request_id IS NOT NULL AND (" +
            "        EXISTS (SELECT 1 FROM shopify_exchange_holds h WHERE h.tenant_id = rr.tenant_id AND h.request_id = rr.id " +
            "                AND h.state IN " + ShopifyExchangeHoldRules.OPEN_STATES_SQL + ") " +
            "     OR NOT EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = rr.tenant_id AND a.request_id = rr.id " +
            "                AND a.action IN ('close', 'cancel') AND a.status IN ('applied', 'skipped', 'resolved')))) " +
            "    OR (rr.merged_into_request_id IS NULL AND rr.shopify_hold_released_at IS NOT NULL " +
            "        AND rr.status::text IN ('requested', 'approved', 'pickup_booked', 'received') " +
            "        AND EXISTS (SELECT 1 FROM return_request_events e WHERE e.tenant_id = rr.tenant_id AND e.request_id = rr.id " +
            "                AND e.event_type = 'shopify_exchange_rehold_wanted' AND e.occurred_at >= rr.shopify_hold_released_at))) " +
            "ORDER BY rr.created_at, rr.id LIMIT 50", UUID.class, tenantId));
        for (UUID id : held) if (!due.contains(id)) due.add(id);
        int n = 0;
        for (UUID id : due) {
            try {
                sync(tenantId, id);
                n++;
            } catch (RuntimeException e) {
                log.warn("Shopify return sync failed tenant={} request={} cause={}", tenantId, id, e.getClass().getSimpleName());
            }
        }
        return n;
    }

    // ── merchant actions (drawer) ──────────────────────────────────────────────────────────────

    /**
     * "Try again" — a person starts a FRESH cycle: failed (also after the 5 automatic attempts) → attempts 0, the stored
     * error cleared, back through the normal claim; failed_ambiguous → the merchant checked Shopify and it isn't there
     * (same reset); skipped → re-evaluated (e.g. after approving Shopify's new permission); not attempted yet → just
     * run. The caller enqueues the sync right away. Audited (who, from which state / attempts). Every refusal is a
     * {@link ShopifyReturnSyncException} the drawer shows as is — never a silent no-op.
     */
    public Map<String, Object> retry(UUID tenantId, UUID requestId, UUID actor) {
        Ctx c = inTenant(tenantId, () -> load(tenantId, requestId));
        if (c == null) throw new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.NOT_FOUND);
        // R2 gap 2: a created return whose close / cancel waits for a person — Try again ends it (switch on or off).
        if ("created".equals(c.syncStatus()) && c.returnGid() != null
                && inTenant(tenantId, () -> stuckEnds(tenantId, requestId)).size() > 0) {
            return retryEnd(c, actor);
        }
        if (!c.enabled() || c.since() == null) throw ShopifyReturnSyncException.switchedOff();
        if (!applies(c)) throw ShopifyReturnSyncException.notApplicable();
        String from = c.syncStatus();
        if ("pending".equals(from)) throw ShopifyReturnSyncException.inProgress();
        if (from != null && !Set.of("failed", "failed_ambiguous", "skipped").contains(from)) {
            throw ShopifyReturnSyncException.alreadyInShopify();
        }
        int n = inTenant(tenantId, () -> from == null ? 1 : jdbc.update(
            "UPDATE return_requests SET shopify_sync_status = CASE WHEN shopify_sync_status = 'skipped' THEN NULL " +
            "        ELSE 'failed' END, shopify_sync_attempts = 0, shopify_sync_reason = NULL, shopify_sync_error = NULL " +
            "WHERE id = ? AND tenant_id = ? AND shopify_sync_status = ?", requestId, tenantId, from));
        if (n != 1) throw ShopifyReturnSyncException.changedMeanwhile();
        Map<String, Object> meta = new HashMap<>();
        meta.put("from_status", from == null ? "not_attempted" : from);
        meta.put("from_attempts", c.attempts());
        inTenant(tenantId, () -> {
            new ReturnRequestLifecycle(jdbc).event(tenantId, requestId, "shopify_sync_retry", actor, meta);
            if (audit != null) audit.record(actor, "shopify_return_sync_retry", "return_request", requestId.toString(), meta);
            return null;
        });
        log.info("Shopify return sync: manual retry tenant={} request={} from={} attempts={}", tenantId, requestId,
            meta.get("from_status"), c.attempts());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "queued");
        out.put("fromStatus", meta.get("from_status"));
        return out;
    }

    /** The request's close / cancel action rows that wait for a person ({@link ShopifyReturnSyncRules#endStuck}). */
    private List<Action> stuckEnds(UUID tenantId, UUID requestId) {
        return actions(tenantId, requestId).values().stream()
            .filter(a -> ("close".equals(a.action()) || "cancel".equals(a.action()))
                && ShopifyReturnSyncRules.endStuck(a.status(), a.attempts()))
            .toList();
    }

    /**
     * R2 gap 2 — "Try again" on a stuck close / cancel (unconfirmed, refused, or out of automatic attempts). Reads the
     * return from Shopify FIRST (no transaction open, never a write here): already CLOSED / CANCELED → only recorded
     * ('applied', found_closed / found_cancelled_in_shopify), nothing is sent; still open → the stuck action starts a
     * fresh cycle (failed, attempts 0) and the caller enqueues the sync, whose normal claim sends it once. Audited.
     * Refusals are coded 409s (never a silent no-op).
     */
    Map<String, Object> retryEnd(Ctx c, UUID actor) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("retryEnd must not run inside a transaction (it reads Shopify)");
        }
        UUID t = c.tenantId();
        List<Action> stuck = inTenant(t, () -> stuckEnds(t, c.requestId()));
        if (stuck.isEmpty()) throw ShopifyReturnSyncException.changedMeanwhile();
        String token = token(c);
        if (token == null) throw ShopifyReturnSyncException.shopifyUnreachable();
        JsonNode ret;
        try {
            ret = reads.fetchReturn(c.shopDomain(), token, c.returnGid());
        } catch (RuntimeException e) {
            log.warn("Shopify return sync: end retry read failed tenant={} request={} cause={}", t, c.requestId(),
                e.getClass().getSimpleName());
            throw ShopifyReturnSyncException.shopifyUnreachable();
        }
        if (ret == null) throw ShopifyReturnSyncException.returnNotFound();
        String shopifyStatus = ret.path("status").asText("");
        boolean ended = "CLOSED".equals(shopifyStatus) || "CANCELED".equals(shopifyStatus);
        String stuckSql = "WHERE tenant_id = ? AND request_id = ? AND action IN ('close', 'cancel') AND status IN " +
            "('failed_ambiguous', 'needs_review', 'failed') AND (status <> 'failed' OR attempts >= " +
            ShopifyReturnSyncRules.MAX_ATTEMPTS + ")";
        int n = inTenant(t, () -> ended
            ? jdbc.update("UPDATE shopify_return_actions SET status = 'applied', reason = ?, done_at = now(), " +
                "updated_at = now() " + stuckSql,
                "CLOSED".equals(shopifyStatus) ? "found_closed_in_shopify" : "found_cancelled_in_shopify", t, c.requestId())
            : jdbc.update("UPDATE shopify_return_actions SET status = 'failed', attempts = 0, error = NULL, reason = NULL, " +
                "updated_at = now() " + stuckSql, t, c.requestId()));
        if (n == 0) throw ShopifyReturnSyncException.changedMeanwhile();
        Map<String, Object> meta = new HashMap<>();
        meta.put("from_status", stuck.get(0).status());
        meta.put("action", stuck.get(0).action());
        meta.put("shopify_status", shopifyStatus);
        String event = ended ? "shopify_sync_end_found" : "shopify_sync_end_retry";
        inTenant(t, () -> {
            new ReturnRequestLifecycle(jdbc).event(t, c.requestId(), event, actor, meta);
            if (audit != null) audit.record(actor, "shopify_return_sync_end_retry", "return_request",
                c.requestId().toString(), meta);
            return null;
        });
        log.info("Shopify return sync: end retry tenant={} request={} action={} from={} shopify={}", t, c.requestId(),
            meta.get("action"), meta.get("from_status"), shopifyStatus);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", ended ? "already_ended" : "queued");
        out.put("fromStatus", meta.get("from_status"));
        if (ended) out.put("shopifyStatus", shopifyStatus);
        return out;
    }

    /** True when the request holds a Shopify return Traced created (R2 gap 3: its drawer actions stay reachable). */
    public boolean hasShopifyReturn(UUID tenantId, UUID requestId) {
        return Boolean.TRUE.equals(inTenant(tenantId, () -> jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM return_requests WHERE id = ? AND tenant_id = ? AND shopify_return_gid IS NOT NULL)",
            Boolean.class, requestId, tenantId)));
    }

    private com.traceability.account.AuditService audit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAudit(com.traceability.account.AuditService audit) {
        this.audit = audit;
    }

    /**
     * "I checked it in Shopify": a request needing review, and every action waiting for a person (unconfirmed,
     * refused, out of step after an undo) → resolved. 409 when nothing waits.
     */
    public void markChecked(UUID tenantId, UUID requestId, UUID actor) {
        int n = inTenant(tenantId, () -> {
            // R2 gap 1: with a Shopify return, back to 'created' (later gradings and the end still flow; the person's
            // check stands for the read-back). Without one (e.g. several returns found) → resolved, as before.
            int rearmed = jdbc.update(
                "UPDATE return_requests SET shopify_sync_status = 'created', shopify_sync_reason = NULL, " +
                "    shopify_sync_verified_at = COALESCE(shopify_sync_verified_at, now()) " +
                "WHERE id = ? AND tenant_id = ? AND shopify_sync_status = 'needs_review' AND shopify_return_gid IS NOT NULL",
                requestId, tenantId);
            if (rearmed == 1) {
                new ReturnRequestLifecycle(jdbc).event(tenantId, requestId, "shopify_sync_rearmed", actor,
                    eventMeta("from_status", "needs_review"));
            }
            int a = rearmed + jdbc.update(
                "UPDATE return_requests SET shopify_sync_status = 'resolved' WHERE id = ? AND tenant_id = ? " +
                "AND shopify_sync_status = 'needs_review'", requestId, tenantId);
            int b = jdbc.update(
                "UPDATE shopify_return_actions a SET status = 'resolved', updated_at = now() " +
                "WHERE a.tenant_id = ? AND a.request_id = ? AND (a.status IN ('failed_ambiguous', 'needs_review') " +
                "   OR (a.status = 'failed' AND a.attempts >= ?) " +
                "   OR (a.action = 'process' AND a.status = 'applied' AND EXISTS (SELECT 1 FROM return_request_items i " +
                "        WHERE i.id = a.request_item_id AND i.tenant_id = a.tenant_id " +
                "          AND NOT (i.item_status = 'done' AND i.arrived_at IS NOT NULL))))",
                tenantId, requestId, ShopifyReturnSyncRules.MAX_ATTEMPTS);
            // R3: a refund recorded in Shopify and voided in Traced afterwards — the person fixed it in Shopify.
            int c = jdbc.update(
                "UPDATE shopify_return_actions a SET reason = 'voided_checked', updated_at = now() " +
                "WHERE a.tenant_id = ? AND a.request_id = ? AND " + VOIDED_AFTER_RECORDED_SQL, tenantId, requestId);
            return a + b + c;
        });
        if (n == 0) throw new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.CONFLICT, "Nothing waits for a check on this request.");
        inTenant(tenantId, () -> {
            new ReturnRequestLifecycle(jdbc).event(tenantId, requestId, "shopify_sync_checked", actor, null);
            return null;
        });
    }

    /**
     * R3 — a refund Traced recorded in Shopify whose return_refunds row was voided afterwards (an owed exchange can still
     * be voided once 'exchanged'): Traced never reverses a refund in Shopify — the LOW shopify_return_sync_check alert
     * (reason refund_voided) asks a person to fix it there; "I checked it in Shopify" clears it. For an action row {@code a}.
     */
    public static final String VOIDED_AFTER_RECORDED_SQL =
        "(a.action = 'refund' AND a.status = 'applied' AND a.reason IS DISTINCT FROM 'voided_checked' " +
        " AND EXISTS (SELECT 1 FROM return_refunds v WHERE v.voids_refund_id = a.return_refund_id " +
        "             AND v.tenant_id = a.tenant_id AND v.kind = 'void'))";

    /** R3 — "I recorded it in Shopify": every refund row left to a person (skipped / unconfirmed) → resolved. */
    public void markRefundRecorded(UUID tenantId, UUID requestId, UUID actor) {
        int n = inTenant(tenantId, () -> jdbc.update(
            "UPDATE shopify_return_actions a SET status = 'resolved', reason = 'recorded_by_person', updated_at = now(), " +
            "    done_at = now() " +
            "WHERE a.tenant_id = ? AND a.request_id = ? AND a.action = 'refund' " +
            "  AND (a.status IN ('skipped', 'failed_ambiguous', 'needs_review') OR (a.status = 'failed' AND a.attempts >= ?)) " +
            "  AND NOT EXISTS (SELECT 1 FROM return_refunds v WHERE v.voids_refund_id = a.return_refund_id " +
            "                  AND v.tenant_id = a.tenant_id AND v.kind = 'void')",
            tenantId, requestId, ShopifyReturnSyncRules.MAX_ATTEMPTS));
        if (n == 0) throw new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.CONFLICT, "No refund waits to be recorded in Shopify on this request.");
        Map<String, Object> meta = new HashMap<>();
        meta.put("refunds", n);
        inTenant(tenantId, () -> {
            new ReturnRequestLifecycle(jdbc).event(tenantId, requestId, "shopify_refund_marked_recorded", actor, meta);
            if (audit != null) audit.record(actor, "shopify_refund_recorded_by_person", "return_request",
                requestId.toString(), meta);
            return null;
        });
        log.info("Shopify return sync: refund marked recorded by a person tenant={} request={} rows={}", tenantId, requestId, n);
    }

    private static Map<String, Action> refundActions(JdbcTemplate jdbc, UUID tenantId, UUID requestId) {
        Map<String, Action> out = new LinkedHashMap<>();
        jdbc.query("SELECT action, unit_key, status, attempts, attempted_at, reason FROM shopify_return_actions " +
                "WHERE tenant_id = ? AND request_id = ? AND action = 'refund'",
            (org.springframework.jdbc.core.RowCallbackHandler) rs -> out.put("refund:" + rs.getString(2),
                new Action(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), instant(rs.getTimestamp(5)))),
            tenantId, requestId);
        return out;
    }

    /**
     * R3 — the drawer's refund rows (not voided): state recorded | waiting | record_yourself_payment |
     * record_yourself_permission | unconfirmed. A row a person marked recorded, or one not yet due, isn't shown.
     */
    static List<Map<String, Object>> refundStates(JdbcTemplate jdbc, UUID tenantId, UUID requestId, String type,
                                                  String status) {
        Map<String, String> reasons = new HashMap<>();
        jdbc.query("SELECT unit_key, reason FROM shopify_return_actions WHERE tenant_id = ? AND request_id = ? " +
                "AND action = 'refund'", (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                reasons.put(rs.getString(1), rs.getString(2)), tenantId, requestId);
        Map<String, Action> acts = refundActions(jdbc, tenantId, requestId);
        boolean due = ShopifyReturnSyncRules.refundDue(type, status);
        List<Map<String, Object>> out = new ArrayList<>();
        for (RefundRow row : refundRows(jdbc, tenantId, requestId)) {
            if (row.voided()) continue;
            Action a = acts.get("refund:" + row.id());
            String st = a == null ? null : a.status();
            String state;
            if (st == null || "pending".equals(st) || ("failed".equals(st) && a.attempts() < ShopifyReturnSyncRules.MAX_ATTEMPTS)) {
                if (!due) continue;
                state = "waiting";
            } else if ("applied".equals(st)) {
                state = "recorded";
            } else if ("skipped".equals(st)) {
                state = "no_permission".equals(reasons.get(row.id().toString()))
                    ? "record_yourself_permission" : "record_yourself_payment";
            } else if ("resolved".equals(st)) {
                continue;
            } else {
                state = "unconfirmed";
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", row.id().toString());
            m.put("amount", row.amount().toPlainString());
            m.put("currency", row.currency());
            m.put("state", state);
            out.add(m);
        }
        return out;
    }

    // ── detail block (drawer) ──────────────────────────────────────────────────────────────────

    /**
     * The drawer's "Shopify" state, or null (key absent) when the feature doesn't apply: tenant not listed, switch off
     * with nothing ever synced, a request decided before switch-on. Built on the caller's JdbcTemplate / transaction.
     */
    public static Map<String, Object> detailBlock(JdbcTemplate jdbc, UUID tenantId, UUID requestId, boolean listed) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT rr.status::text AS status, rr.type, rr.decided_at, rr.shopify_sync_status, rr.shopify_sync_reason, " +
            "       rr.shopify_sync_attempts, rr.shopify_return_name, rr.shopify_return_gid, " +
            "       t.shopify_returns_sync_enabled AS enabled, t.shopify_returns_sync_since AS since, " +
            "       st.shop_domain, mo.external_id AS order_gid, " +
            "       EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = rr.tenant_id AND a.request_id = rr.id " +
            "               AND a.action <> 'refund' " +
            "               AND (a.status IN ('failed_ambiguous', 'needs_review') OR (a.status = 'failed' AND a.attempts >= ?))) " +
            "         AS actions_need_check, " +
            "       EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = rr.tenant_id AND a.request_id = rr.id " +
            "               AND " + VOIDED_AFTER_RECORDED_SQL + ") AS refund_voided, " +
            "       EXISTS (SELECT 1 FROM shopify_return_actions a JOIN return_request_items i ON i.id = a.request_item_id " +
            "               AND i.tenant_id = a.tenant_id WHERE a.tenant_id = rr.tenant_id AND a.request_id = rr.id " +
            "               AND a.action = 'process' AND a.status = 'applied' " +
            "               AND NOT (i.item_status = 'done' AND i.arrived_at IS NOT NULL)) AS out_of_step, " +
            "       EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = rr.tenant_id AND a.request_id = rr.id " +
            "               AND a.action IN ('close', 'cancel') AND a.status IN ('applied', 'skipped', 'resolved')) AS ended, " +
            "       EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = rr.tenant_id AND a.request_id = rr.id " +
            "               AND " + ShopifyReturnSyncRules.endStuckSql("a") + ") AS end_stuck " +
            "FROM return_requests rr JOIN tenants t ON t.id = rr.tenant_id " +
            "LEFT JOIN merchant_orders mo ON mo.id = rr.order_id AND mo.tenant_id = rr.tenant_id " +
            "LEFT JOIN stores st ON st.id = mo.store_id AND st.tenant_id = rr.tenant_id " +
            "WHERE rr.id = ? AND rr.tenant_id = ?", ShopifyReturnSyncRules.MAX_ATTEMPTS, requestId, tenantId);
        if (rows.isEmpty()) return null;
        Map<String, Object> r = rows.get(0);
        // R2 gap 3: an unlisted tenant sees the block only for a return Traced already created (to follow it to its end).
        if (!listed && r.get("shopify_return_gid") == null) return null;
        String sync = (String) r.get("shopify_sync_status");
        boolean enabled = Boolean.TRUE.equals(r.get("enabled"));
        Timestamp since = (Timestamp) r.get("since");
        Timestamp decided = (Timestamp) r.get("decided_at");
        Map<String, Object> out = new LinkedHashMap<>();
        if (sync == null) {
            if (!enabled || since == null) return null;
            if (decided != null && decided.before(since)) return null;
            String status = (String) r.get("status");
            if (Set.of("rejected", "cancelled").contains(status)) return null;
            if (!ShopifyReturnSyncRules.SYNCED_TYPES.contains((String) r.get("type"))) return null;
            out.put("status", "waiting");
            out.put("reason", "requested".equals(status) ? "awaiting_approval" : null);
        } else {
            boolean exhausted = "failed".equals(sync)
                && ((Number) r.get("shopify_sync_attempts")).intValue() >= ShopifyReturnSyncRules.MAX_ATTEMPTS;
            out.put("status", sync);
            out.put("reason", r.get("shopify_sync_reason"));
            out.put("attemptsExhausted", exhausted);
            out.put("returnName", r.get("shopify_return_name"));
            out.put("adminUrl", adminUrl((String) r.get("shop_domain"), (String) r.get("order_gid")));
            boolean needCheck = Boolean.TRUE.equals(r.get("actions_need_check"));
            boolean outOfStep = Boolean.TRUE.equals(r.get("out_of_step"));
            out.put("actionsNeedCheck", needCheck);
            out.put("outOfStep", outOfStep);
            out.put("canRetry", Set.of("failed", "failed_ambiguous", "skipped").contains(sync));
            boolean refundVoided = Boolean.TRUE.equals(r.get("refund_voided"));
            if (refundVoided) out.put("refundVoidedAfterRecorded", true);
            out.put("canMarkChecked", "needs_review".equals(sync) || needCheck || outOfStep || refundVoided);
            if ("created".equals(sync) && !Boolean.TRUE.equals(r.get("ended"))) {
                // R2: why the return isn't closed / cancelled in Shopify yet (present only while something blocks it).
                List<Item> items = jdbc.query(
                    "SELECT id, item_status FROM return_request_items WHERE request_id = ? AND tenant_id = ?",
                    (rs, i) -> new Item(rs.getObject("id", UUID.class), rs.getString("item_status"), false, null, null),
                    requestId, tenantId);
                Map<String, Action> refundActs = refundActions(jdbc, tenantId, requestId);
                List<String> blockers = ShopifyReturnSyncRules.endBlockers(null, items, null,
                    refundClaims((String) r.get("type"), (String) r.get("status"), refundRows(jdbc, tenantId, requestId), refundActs),
                    ShopifyExchangeHoldRules.hasOpenHold(jdbc, tenantId, requestId));
                if (!blockers.isEmpty()) out.put("endBlockers", blockers);
                if (Boolean.TRUE.equals(r.get("end_stuck"))) out.put("canRetryEnd", true);
            }
            // R3: each refund row's record in Shopify (present only while the request has one to show).
            if (r.get("shopify_return_gid") != null) {
                List<Map<String, Object>> refunds = refundStates(jdbc, tenantId, requestId, (String) r.get("type"),
                    (String) r.get("status"));
                if (!refunds.isEmpty()) {
                    out.put("refunds", refunds);
                    if (refunds.stream().anyMatch(x -> !"recorded".equals(x.get("state")) && !"waiting".equals(x.get("state")))) {
                        out.put("canMarkRefundRecorded", true);
                    }
                }
            }
            // R4: the exchange item Traced put aside in Shopify — its steps (present only when the request has a cycle).
            Map<String, Object> hold = ShopifyExchangeHoldRules.drawer(jdbc, tenantId, requestId);
            if (hold != null) out.put("exchangeHold", hold);
        }
        return out;
    }

    /** The order's page in Shopify admin (its returns are shown there), or null. */
    static String adminUrl(String shopDomain, String orderGid) {
        if (shopDomain == null || orderGid == null || !orderGid.startsWith("gid://shopify/Order/")) return null;
        String handle = shopDomain.endsWith(".myshopify.com")
            ? shopDomain.substring(0, shopDomain.length() - ".myshopify.com".length()) : null;
        String id = orderGid.substring("gid://shopify/Order/".length());
        if (handle == null || !handle.matches("[a-z0-9][a-z0-9-]*") || !id.matches("[0-9]+")) return null;
        return "https://admin.shopify.com/store/" + handle + "/orders/" + id;
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────

    /**
     * The shop's catch-all return reason ("other", else "unknown") for every line of the return we create; null (the
     * line goes without one, as before) when the shop has none or the read fails — a failed read never blocks or
     * spends an attempt. Read before the claim, no transaction open.
     */
    private String fallbackReturnReason(Ctx c, String token) {
        try {
            return reads.fetchFallbackReturnReasonId(c.shopDomain(), token);
        } catch (RuntimeException e) {
            log.warn("Shopify return sync: return reason read failed tenant={} request={} cause={}", c.tenantId(),
                c.requestId(), e.getClass().getSimpleName());
            return null;
        }
    }

    private String token(Ctx c) {
        try {
            return TenantContext.runAs(c.tenantId(), () -> tokens.getValidToken(c.storeId()));
        } catch (ShopifyStoreNeedsReauthException | ShopifyStoreDisconnectedException e) {
            log.info("Shopify return sync: store {} has no usable token ({}) — later", c.storeId(), e.getClass().getSimpleName());
            return null;
        } catch (RuntimeException e) {
            log.warn("Shopify return sync: token read failed tenant={} cause={}", c.tenantId(), e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Whether the request is the tenant's — read inside {@link #inTenant} so RLS sees the tenant. A bare JdbcTemplate
     * read outside a transaction runs with app.current_tenant unset (TenantAwareConnection sets it only when a
     * transaction starts), so on app_user it saw no row and every drawer action answered 404 in prod (2026-11-09,
     * RR-ZMCAUG).
     */
    public boolean ownedBy(UUID tenantId, UUID requestId) {
        return Boolean.TRUE.equals(inTenant(tenantId, () -> jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM return_requests WHERE id = ? AND tenant_id = ?)",
            Boolean.class, requestId, tenantId)));
    }

    private <T> T inTenant(UUID tenantId, Supplier<T> body) {
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> body.get()));
    }

    private static Map<String, Object> eventMeta(String k, Object v) {
        Map<String, Object> m = new HashMap<>();
        if (v != null) m.put(k, v);
        return m;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
