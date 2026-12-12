package com.traceability.integrations.shopify;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.inventory.FulfillService;
import com.traceability.inventory.ShopifyCatalogActivationService;
import com.traceability.privacy.CustomerDataRequestService;
import com.traceability.privacy.CustomerRedaction;
import com.traceability.privacy.CustomerSubject;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.annotations.Job;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * Async processor for Shopify webhook events.
 *
 * Reads event rows from shopify_webhook_events, routes by topic, and marks
 * processed_at on completion. TenantContext is set from the event's tenant_id
 * (the ThreadLocal is not propagated across JobRunr workers).
 *
 * Invariants (from CLAUDE.md):
 *   #4 — persist raw, ack fast, process async, idempotent (handled by controller + UNIQUE constraint).
 *   #2 — piece_events is INSERT-only: redaction handlers MUST NOT touch piece_events.
 *   #8 — no silent drops: unmapped/unknown topics raise an exception, never silently skip.
 *
 * Retry and ordering (2026-10-04, V136):
 *   - an event already processed is a no-op (the sweeper / a JobRunr retry / the re-process may run it again);
 *   - ordering safety, before applying orders/create, orders/updated, products/create, products/update:
 *     if a LATER event for the same order / product has been processed, or Traced's stored copy is
 *     strictly newer (raw.updated_at), the event is marked superseded (processed_at + superseded_at) and
 *     NOT applied — an old payload never overwrites newer data;
 *   - a transient DB failure (no connection — anywhere, the event's first read included) is recorded like any
 *     other failure (process_error "transient DB failure: …", retry_count + 1, next_retry_at on the backoff), so
 *     ShopifyWebhookRetrySweeper re-enqueues it (incident 2026-11-21: a job that died on a full pool left its
 *     event with no error and no next_retry_at, and nothing picked it up). Only when even that record can't be
 *     written is it rethrown, for JobRunr's own retries — and the sweeper's no-error path (3 min) is the backstop;
 *   - any other failure is stored (process_error) with retry_count + 1 and next_retry_at on a backoff
 *     (1, 5, 15, 60, 240 min) for ShopifyWebhookRetrySweeper — after shopify.webhook.retry.max-attempts the
 *     error stays and next_retry_at is cleared.
 */
@Component
public class ShopifyWebhookProcessorJob {

    private static final Logger log = LoggerFactory.getLogger(ShopifyWebhookProcessorJob.class);

    private static final String LOAD_EVENT = """
            SELECT swe.tenant_id, swe.topic, swe.shop_domain, swe.payload_raw::text, swe.received_at,
                   swe.processed_at, swe.retry_count
            FROM shopify_webhook_events swe
            WHERE swe.id = ?
            """;

    private static final String MARK_PROCESSED =
        "UPDATE shopify_webhook_events SET processed_at = now(), process_error = NULL, next_retry_at = NULL WHERE id = ?";

    private static final String MARK_SUPERSEDED =
        "UPDATE shopify_webhook_events SET processed_at = now(), superseded_at = now(), process_error = NULL, " +
        "next_retry_at = NULL WHERE id = ?";

    /** Failure: the error, one more attempt counted, and the next sweeper attempt (NULL once out of attempts). */
    private static final String MARK_ERROR =
        "UPDATE shopify_webhook_events SET process_error = ?, retry_count = retry_count + 1, " +
        "  next_retry_at = CASE WHEN retry_count + 1 >= ? THEN NULL " +
        "                       ELSE now() + (? * INTERVAL '1 minute') END " +
        "WHERE id = ?";

    /** Backoff in minutes after the n-th failure (n = retry_count before this failure). */
    static final int[] RETRY_BACKOFF_MINUTES = {1, 5, 15, 60, 240};

    /** Topics whose handler upserts the resource from the payload — the ones ordering safety covers. */
    static final java.util.Set<String> ORDER_UPSERT_TOPICS = java.util.Set.of("orders/create", "orders/updated");
    static final java.util.Set<String> PRODUCT_UPSERT_TOPICS = java.util.Set.of("products/create", "products/update");

    /**
     * app/uninstalled (V266). Not the owner's pause (ShopifyDisconnectService writes 'user_pause'): an uninstall is undone
     * by the merchant reinstalling from the App Store — the embedded app's token exchange relinks an 'app_uninstalled'
     * OAuth row (App Store requirements 2.3.1 / 2.3.4). It overrides an earlier pause (the uninstall is the newer fact),
     * but never an uninstall event that HAPPENED before the row's last relink: that is a late delivery of the uninstall the
     * reinstall already answered (Shopify retries a failed delivery for up to 48 h), so it changes nothing.
     * "Happened" = the event time (V266): Shopify's X-Shopify-Triggered-At when captured, else when it arrived — never
     * later than its arrival: LEAST(COALESCE(triggered_at, received_at), received_at). A Shopify retry of an old uninstall
     * keeps its old Triggered-At but gets a new received_at. Same expression in SHOP_REINSTALLED_SINCE_UNINSTALL.
     */
    private static final String DISCONNECT_STORE_UNINSTALLED = """
            UPDATE stores
               SET status = 'disconnected', disconnect_reason = 'app_uninstalled', disconnected_at = now()
             WHERE shop_domain = ? AND tenant_id = ?
               AND (reconnected_at IS NULL
                    OR reconnected_at < (SELECT LEAST(COALESCE(triggered_at, received_at), received_at)
                                          FROM shopify_webhook_events WHERE id = ?))
            """;

    /** A late app/uninstalled (it happened — Triggered-At, else received_at — before the store's last relink): marked superseded, never applied. */
    static final String UNINSTALL_BEFORE_RELINK_REASON =
        "stale app/uninstalled: happened before the store was relinked (reinstall) — store left connected";

    /**
     * shop/redact for a shop that reinstalled: the store row is live again and was relinked after the uninstall this
     * redact answers (the latest app/uninstalled received before it), or no such uninstall is stored at all. Shopify's
     * docs don't say whether a reinstall within 48 h cancels the shop/redact, so it is checked here.
     */
    private static final String SHOP_REINSTALLED_SINCE_UNINSTALL = """
            SELECT EXISTS (
              SELECT 1 FROM stores s
              WHERE s.tenant_id = ? AND s.shop_domain = ?
                AND s.status <> 'disconnected'
                AND s.reconnected_at IS NOT NULL
                AND s.reconnected_at > COALESCE(
                      (SELECT max(LEAST(COALESCE(u.triggered_at, u.received_at), u.received_at))
                         FROM shopify_webhook_events u
                        WHERE u.tenant_id = s.tenant_id AND u.shop_domain = s.shop_domain
                          AND u.topic = 'app/uninstalled'
                          AND LEAST(COALESCE(u.triggered_at, u.received_at), u.received_at)
                              <= (SELECT LEAST(COALESCE(triggered_at, received_at), received_at)
                                    FROM shopify_webhook_events WHERE id = ?)),
                      '-infinity'::timestamptz))
            """;

    static final String SHOP_REDACT_AFTER_REINSTALL_REASON =
        "shop/redact skipped: the shop reinstalled Traced after the uninstall this redact answers — no data erased";

    private ShopifyReinstallAlerter reinstallAlerter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReinstallAlerter(ShopifyReinstallAlerter alerter) { this.reinstallAlerter = alerter; }

    // GDPR (customers/redact, shop/redact, customers/data_request): the SQL lives in the privacy package —
    // CustomerRedaction (every store of customer PII, V143) and CustomerDataRequestService.

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ShopifySyncService syncService;
    private final FulfillService fulfillService;
    private final ShopifyCatalogActivationService activationService;
    private final TransactionTemplate tx;
    private final FulfillmentTrackingCapture fulfillmentTracking;
    private final CustomerDataRequestService dataRequests;
    private int maxAttempts = 5;

    @org.springframework.beans.factory.annotation.Autowired
    public void setMaxAttempts(@org.springframework.beans.factory.annotation.Value("${shopify.webhook.retry.max-attempts:5}") int maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public ShopifyWebhookProcessorJob(JdbcTemplate jdbc,
                                       ObjectMapper mapper,
                                       ShopifySyncService syncService,
                                       FulfillService fulfillService,
                                       ShopifyCatalogActivationService activationService,
                                       PlatformTransactionManager txm,
                                       FulfillmentTrackingCapture fulfillmentTracking,
                                       CustomerDataRequestService dataRequests,
                                       com.traceability.analytics.AnalyticsInventoryWebhookHandler inventoryReads) {
        this.jdbc           = jdbc;
        this.mapper         = mapper;
        this.syncService    = syncService;
        this.fulfillService = fulfillService;
        this.activationService = activationService;
        this.tx             = new TransactionTemplate(txm);
        this.fulfillmentTracking = fulfillmentTracking;
        this.dataRequests   = dataRequests;
        this.inventoryReads = inventoryReads;
    }

    static final java.util.Set<String> MAIN_RECONCILE_TOPICS =
        java.util.Set.of("orders/updated", "orders/cancelled", "inventory_levels/update");

    private com.traceability.inventory.MainReconcileQueue mainReconcileQueue;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMainReconcileQueue(com.traceability.inventory.MainReconcileQueue q) { this.mainReconcileQueue = q; }

    // Shopify-native returns S1 (V206): returns / fulfillment-order signals, app/scopes_update, and the exchange-line
    // link after an order upsert. Data only — nothing here changes an order, a quantity or Shopify.
    private ShopifyReturnsWebhooks returnsWebhooks;
    private ShopifyScopesUpdateHandler scopesUpdate;
    private ShopifyReturnsStore returnsStore;

    @org.springframework.beans.factory.annotation.Autowired
    public void setShopifyReturns(ShopifyReturnsWebhooks returnsWebhooks, ShopifyScopesUpdateHandler scopesUpdate,
                                  ShopifyReturnsStore returnsStore) {
        this.returnsWebhooks = returnsWebhooks;
        this.scopesUpdate = scopesUpdate;
        this.returnsStore = returnsStore;
    }

    /** Deleted variants, Part B: products/update and products/delete name candidates; a nodes(ids:) read decides. */
    private com.traceability.catalog.VariantDeletion variantDeletion;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setVariantDeletion(com.traceability.catalog.VariantDeletion variantDeletion) { this.variantDeletion = variantDeletion; }

    /** S3b: shadow orders are reconciled after the order-side exchange-line link. */
    private com.traceability.inventory.ShopifyShadowOrders shadows;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShadows(com.traceability.inventory.ShopifyShadowOrders shadows) { this.shadows = shadows; }

    /** Analytics slice 10: inventory_items/update + inventory_levels/update refresh READ columns only. */
    private final com.traceability.analytics.AnalyticsInventoryWebhookHandler inventoryReads;

    @Job(name = "Shopify webhook processor — event %0", retries = 3)
    public void process(UUID eventId, UUID tenantId) {
        try {
            processOnce(eventId, tenantId);
        } catch (RuntimeException e) {
            if (!isTransientDbFailure(e)) throw e;
            if (recordTransientFailure(eventId, tenantId, e)) {
                log.warn("Webhook processor: no DB connection for event {} — recorded for the retry sweeper: {}",
                    eventId, e.toString());
                return;
            }
            log.warn("Webhook processor: no DB connection for event {} and the failure could not be recorded — "
                + "JobRunr will retry: {}", eventId, e.toString());
            throw e;
        }
    }

    /**
     * Records a transient failure exactly like any other (MARK_ERROR: one more attempt, next_retry_at on the backoff)
     * so the retry sweeper owns the retry. Only while the event is still unprocessed. False when the record itself
     * could not be written (still no connection).
     */
    boolean recordTransientFailure(UUID eventId, UUID tenantId, Throwable cause) {
        String msg = "transient DB failure: " + cause.getClass().getSimpleName()
            + (cause.getMessage() != null ? " — " + cause.getMessage() : "");
        String stored = msg.length() > 2000 ? msg.substring(0, 2000) : msg;
        try {
            TenantContext.runAs(tenantId, (Runnable) () -> tx.execute(s -> {
                Integer done = jdbc.query("SELECT retry_count FROM shopify_webhook_events WHERE id = ? AND processed_at IS NULL",
                    rs -> rs.next() ? rs.getInt(1) : null, eventId);
                if (done == null) return null;   // gone, or processed meanwhile — nothing to retry
                int backoff = RETRY_BACKOFF_MINUTES[Math.min(done, RETRY_BACKOFF_MINUTES.length - 1)];
                jdbc.update(MARK_ERROR, stored, maxAttempts, backoff, eventId);
                return null;
            }));
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void processOnce(UUID eventId, UUID tenantId) {
        // tenantId is passed from the controller (which resolved it) so the GUC is set
        // before the first SELECT. Without it, shopify_webhook_events RLS returns no rows.
        TenantContext.runAs(tenantId, (Runnable) () -> {
            Object[] row = tx.execute(s ->
                jdbc.query(LOAD_EVENT, rs -> {
                    if (!rs.next()) return null;
                    return new Object[]{
                        rs.getString("topic"),
                        rs.getString("shop_domain"),
                        rs.getString("payload_raw"),
                        rs.getTimestamp("received_at"),
                        rs.getTimestamp("processed_at")
                    };
                }, eventId));

            if (row == null) {
                log.warn("Webhook event {} not found for tenant {} — may have been deleted", eventId, tenantId);
                return;
            }

            String topic      = (String) row[0];
            String shopDomain = (String) row[1];
            String payloadStr = (String) row[2];
            java.sql.Timestamp receivedAt = (java.sql.Timestamp) row[3];
            if (row[4] != null) {
                log.debug("Webhook event {} already processed — nothing to do", eventId);
                return;
            }

            try {
                JsonNode payload = mapper.readTree(payloadStr);
                String superseded = supersededReason(tenantId, eventId, topic, payload, receivedAt);
                if (superseded != null) {
                    tx.execute(s -> { jdbc.update(MARK_SUPERSEDED, eventId); return null; });
                    log.info("Webhook event {} ({} shop={}) superseded — not applied: {}", eventId, topic, shopDomain, superseded);
                    return;
                }
                String stale = dispatch(tenantId, eventId, topic, shopDomain, payload);
                if (stale != null) {
                    // Lost the race to a newer event for the same order (checked under the row lock): processed,
                    // superseded, never failed and never retried.
                    tx.execute(s -> { jdbc.update(MARK_SUPERSEDED, eventId); return null; });
                    log.info("Webhook event {} ({} shop={}) superseded — not applied: {}", eventId, topic, shopDomain, stale);
                    return;
                }
                tx.execute(s -> { jdbc.update(MARK_PROCESSED, eventId); return null; });
            } catch (Exception e) {
                if (isTransientDbFailure(e)) {
                    // No connection: process() records it for the retry sweeper (or, if it can't, rethrows for JobRunr).
                    throw e instanceof RuntimeException re ? re : new IllegalStateException(e);
                }
                log.error("Webhook processor failed: eventId={} topic={} shop={}", eventId, topic, shopDomain, e);
                String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                String stored = errMsg.length() > 2000 ? errMsg.substring(0, 2000) : errMsg;
                tx.execute(s -> {
                    Integer done = jdbc.queryForObject("SELECT retry_count FROM shopify_webhook_events WHERE id = ?",
                        Integer.class, eventId);
                    int n = done == null ? 0 : done;
                    int backoff = RETRY_BACKOFF_MINUTES[Math.min(n, RETRY_BACKOFF_MINUTES.length - 1)];
                    jdbc.update(MARK_ERROR, stored, maxAttempts, backoff, eventId);
                    return null;
                });
            }
        });
    }

    /**
     * Ordering safety: why this order / product event must not be applied, or null. Only for the upsert
     * topics. "Later" is received_at; "newer" is a strictly greater updated_at in Traced's stored raw.
     */
    String supersededReason(UUID tenantId, UUID eventId, String topic, JsonNode payload, java.sql.Timestamp receivedAt) {
        boolean order = ORDER_UPSERT_TOPICS.contains(topic);
        boolean product = PRODUCT_UPSERT_TOPICS.contains(topic);
        if (!order && !product) return null;
        String gid = payload.path("admin_graphql_api_id").asText(null);
        if (gid == null || gid.isBlank()) return null;
        java.util.Set<String> family = order ? ORDER_UPSERT_TOPICS : PRODUCT_UPSERT_TOPICS;
        String later = tx.execute(s -> jdbc.query(
            "SELECT topic || ' received ' || received_at FROM shopify_webhook_events " +
            "WHERE tenant_id = ? AND id <> ? AND topic = ANY(?) AND payload_raw->>'admin_graphql_api_id' = ? " +
            "  AND received_at > ? AND processed_at IS NOT NULL AND process_error IS NULL AND superseded_at IS NULL " +
            "ORDER BY received_at DESC LIMIT 1",
            rs -> rs.next() ? rs.getString(1) : null,
            tenantId, eventId, family.toArray(new String[0]), gid, receivedAt));
        if (later != null) return "a later event for " + gid + " was already applied (" + later + ")";
        String updatedAt = payload.path("updated_at").asText(null);
        if (updatedAt == null || updatedAt.isBlank()) return null;
        String table = order ? "orders" : "products";
        try {
            Boolean newer = tx.execute(s -> jdbc.query(
                "SELECT (raw->>'updated_at')::timestamptz > ?::timestamptz FROM " + table +
                " WHERE tenant_id = ? AND external_id = ? AND raw->>'updated_at' IS NOT NULL",
                rs -> rs.next() ? rs.getBoolean(1) : null, updatedAt, tenantId, gid));
            if (Boolean.TRUE.equals(newer)) return "Traced already holds a newer " + gid + " (stored updated_at > " + updatedAt + ")";
        } catch (org.springframework.dao.DataAccessException e) {
            log.debug("Ordering check: unreadable updated_at for {} — applying: {}", gid, e.getMessage());
        }
        return null;
    }

    /** No DB connection (pool exhausted / DB unreachable) anywhere in the cause chain. */
    static boolean isTransientDbFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLTransientConnectionException
                || t instanceof org.springframework.jdbc.CannotGetJdbcConnectionException
                || t instanceof org.springframework.transaction.CannotCreateTransactionException) return true;
            if (t.getCause() == t) break;
        }
        return false;
    }

    // ---- dispatch -------------------------------------------------------

    /** Reason the stale order payload was not applied (UPSERT_ORDER_WEBHOOK's freshness rule). */
    static final String STALE_REASON = "stale, superseded: Traced already holds a newer copy of the order (checked under the row lock)";

    /** @return null when applied; {@link #STALE_REASON} when an order upsert found a newer stored copy. */
    private String dispatch(UUID tenantId, UUID eventId, String topic, String shopDomain, JsonNode payload) {
        ShopifySyncService.OrderIngest ingest = null;
        switch (topic) {
            case "orders/create"  -> ingest = handleOrderUpsert(tenantId, shopDomain, payload);
            case "orders/updated" -> ingest = handleOrderUpdated(tenantId, shopDomain, payload);
            case "orders/cancelled"                 -> handleOrderCancelled(tenantId, shopDomain, payload);
            case "products/create", "products/update" -> handleProductUpsert(tenantId, shopDomain, payload);
            case "products/delete"                  -> handleProductDelete(tenantId, shopDomain, payload);
            case "app/uninstalled"                  -> { return handleAppUninstalled(tenantId, eventId, shopDomain); }
            case "customers/data_request"           -> handleDataRequest(tenantId, eventId, shopDomain, payload);
            case "customers/redact"                 -> handleCustomersRedact(tenantId, shopDomain, payload);
            case "shop/redact"                      -> { return handleShopRedact(tenantId, eventId, shopDomain); }
            case "inventory_levels/update"          -> inventoryReads.onInventoryLevelUpdate(payload);
            case "inventory_items/update"           -> inventoryReads.onInventoryItemUpdate(payload);
            case "app/scopes_update"                -> scopesUpdate.handle(tenantId, shopDomain, payload);
            case "returns/request", "returns/approve", "returns/decline", "returns/cancel", "returns/close",
                 "returns/reopen", "returns/process", "returns/update", "reverse_fulfillment_orders/dispose",
                 "fulfillment_orders/placed_on_hold", "fulfillment_orders/hold_released", "fulfillment_orders/cancelled",
                 "fulfillment_orders/order_routing_complete", "fulfillment_orders/split", "fulfillment_orders/merged",
                 "fulfillment_orders/moved"
                                                    -> returnsWebhooks.handle(tenantId, shopDomain, topic, payload);
            default -> {
                // Invariant #8: never a silent drop — log as exception so ops can see it.
                log.error("Unhandled Shopify webhook topic={} shop={} — this topic has no registered handler",
                    topic, shopDomain);
            }
        }
        // S1 follow-up: orders/updated also fires when the order is fulfilled — re-fetch its mirrored fulfillment
        // orders that aren't final (none mirrored → no Shopify call). Runs for a stale payload too: the fetch reads
        // Shopify's current state, never the payload. Never throws.
        if ("orders/updated".equals(topic)) {
            refreshFulfillmentOrders(tenantId, shopDomain, payload.path("admin_graphql_api_id").asText(""));
        }
        // A stale order payload: nothing after the upsert runs for this event (no tracking capture, no queue).
        if (ingest == ShopifySyncService.OrderIngest.STALE) return STALE_REASON;
        // Shopify-native returns S1: an order line that came from a stored exchange line is marked (the
        // orders/updated-first side of the race; a return upsert does the other side). Never fails the event.
        if (ingest == ShopifySyncService.OrderIngest.APPLIED) linkExchangeLines(tenantId, shopDomain, payload);
        // Main reconcile (V201, report-only): queue the variants this event names. Never throws.
        if (mainReconcileQueue != null && MAIN_RECONCILE_TOPICS.contains(topic)) {
            mainReconcileQueue.onWebhook(tenantId, topic, payload);
        }
        return null;
    }

    private void refreshFulfillmentOrders(UUID tenantId, String shopDomain, String orderGid) {
        if (returnsWebhooks != null) returnsWebhooks.refreshOpenFulfillmentOrders(tenantId, shopDomain, orderGid);
    }

    private void linkExchangeLines(UUID tenantId, String shopDomain, JsonNode payload) {
        String gid = payload.path("admin_graphql_api_id").asText("");
        if (gid.isEmpty() || returnsStore == null) return;
        try {
            UUID storeId = syncService.resolveStore(tenantId, shopDomain);
            if (storeId != null) {
                returnsStore.linkExchangeLinesForOrderGid(storeId, gid);
                // S3b: the original's state changed (left custody, new exchange line) — reconcile its shadows.
                if (shadows != null) shadows.reconcileForOrderGidQuietly(storeId, gid);
            }
        } catch (RuntimeException e) {
            log.warn("Exchange-line link after the order upsert failed for {} — the next return sync re-links: {}", gid, e.toString());
        }
    }

    // ---- topic handlers -------------------------------------------------

    private ShopifySyncService.OrderIngest handleOrderUpsert(UUID tenantId, String shopDomain, JsonNode payload) {
        UUID storeId = syncService.resolveStore(tenantId, shopDomain);
        if (storeId == null) {
            log.warn("orders webhook: store not found or disconnected shop={} tenant={}", shopDomain, tenantId);
            return ShopifySyncService.OrderIngest.SKIPPED;
        }
        return syncService.ingestOrderWebhook(storeId, tenantId, payload);
    }

    /**
     * FR-3.6: orders/updated — detect line-item edits and route by order status.
     *
     * ONE transaction (2026-11-04): the edit decision runs inside the order upsert, right after
     * UPSERT_ORDER locked the row and OrderLineFreeze was decided under that lock
     * (ShopifySyncService.LockedOrderStep) — before the line upserts, so the diff is against the
     * pre-edit local order_items, on Shopify's CURRENT line quantities
     * (ShopifySyncService.restLineQuantity). A new order (first seen here) is never diffed. An order
     * that has left Traced custody (frozen) is never diffed — its quantities are kept, nothing is
     * released, nothing is raised. Otherwise routing is FulfillService.handleShopifyLineItemEdit
     * (joins this transaction), on the order's status read under the lock:
     *   packed / self_pickup_pending / awaiting_pickup (PAST_PACKING_STATUSES) → no touch; exception.
     *   any other status with an active allocation (being picked) → release allocations for
     *     removed / reduced lines; exception.
     *   any other status with no active allocation → line items updated, no exception.
     * A stale payload (a newer copy is stored) changes nothing — no diff, no release, no capture.
     */
    private ShopifySyncService.OrderIngest handleOrderUpdated(UUID tenantId, String shopDomain, JsonNode payload) {
        UUID storeId = syncService.resolveStore(tenantId, shopDomain);
        if (storeId == null) {
            log.warn("orders/updated: store not found or disconnected shop={} tenant={}", shopDomain, tenantId);
            return ShopifySyncService.OrderIngest.SKIPPED;
        }

        String externalId = payload.path("admin_graphql_api_id").asText(null);
        if (externalId == null || externalId.isBlank()) {
            log.warn("orders/updated missing admin_graphql_api_id shop={}", shopDomain);
            return syncService.ingestOrderWebhook(storeId, tenantId, payload);
        }

        ShopifySyncService.OrderIngest ingest = syncService.ingestOrderWebhook(storeId, tenantId, payload,
            (orderId, inserted, frozen) -> {
                // Not known locally before this event (treated as a create), or left Traced custody: no diff.
                if (inserted || frozen) return;
                // Pre-edit order status, read under the lock.
                String orderStatus = jdbc.queryForObject(
                    "SELECT o.status::text FROM orders o WHERE o.id = ? AND o.tenant_id = ?",
                    String.class, orderId, tenantId);
                applyLineEdit(tenantId, orderId, orderStatus, payload);
            });
        if (ingest == ShopifySyncService.OrderIngest.APPLIED) captureFulfillmentTracking(storeId, externalId, payload);
        return ingest;
    }

    /** FR-3.6's diff + routing, inside the upsert transaction (the order row is locked; lines not yet upserted). */
    private void applyLineEdit(UUID tenantId, UUID orderId, String orderStatus, JsonNode payload) {
        // Pre-edit local order_items: externalId → qty
        Map<String, Integer> localQty = jdbc.query(
            "SELECT external_id, quantity FROM order_items " +
            "WHERE order_id = ? AND tenant_id = ? AND external_id IS NOT NULL",
            rs -> {
                Map<String, Integer> m = new LinkedHashMap<>();
                while (rs.next()) m.put(rs.getString("external_id"), rs.getInt("quantity"));
                return m;
            },
            orderId, tenantId);

        // Build incoming line-item map: externalId → qty
        Map<String, Integer> incomingQty = new LinkedHashMap<>();
        for (JsonNode line : payload.path("line_items")) {
            String lineGid = line.has("admin_graphql_api_id")
                ? line.path("admin_graphql_api_id").asText()
                : "gid://shopify/LineItem/" + line.path("id").asLong();
            // R4: the exchange line of a return Traced created is the replacement's, never an edit of this order
            // (stored at quantity 0 by the ingest, so it reads 0 on both sides).
            if (com.traceability.portal.ShopifyExchangeHoldRules.isTracedExchangeLine(jdbc, tenantId, lineGid)) {
                incomingQty.put(lineGid, 0);
                continue;
            }
            // Shopify's CURRENT quantity — an edit keeps a removed line with current_quantity 0 and its
            // original quantity unchanged, so reading quantity never saw a removal (2026-10-21).
            incomingQty.put(lineGid, ShopifySyncService.restLineQuantity(line));
        }

        LineDiff diff = computeLineDiff(localQty != null ? localQty : Map.of(), incomingQty);
        if (diff.isEmpty()) return;
        fulfillService.handleShopifyLineItemEdit(
            orderId, orderStatus, serializeDiff(diff), diff.removed(), diff.releaseCountByExternalId());
    }

    /**
     * V129 — store the fulfillments' tracking numbers (store only; nothing reads them yet).
     * A failure here never fails the order update itself, which has already been applied.
     */
    private void captureFulfillmentTracking(UUID storeId, String externalId, JsonNode payload) {
        try {
            fulfillmentTracking.capture(storeId, externalId, payload);
        } catch (RuntimeException e) {
            log.warn("orders/updated: fulfillment tracking capture failed for {} — {}", externalId, e.toString());
        }
    }

    // ── Line-item diff helpers ────────────────────────────────────────────────

    record LineDiff(
        List<String>         removed,
        Map<String, int[]>   reduced,    // externalId → [oldQty, newQty]
        List<String>         added,
        Map<String, int[]>   increased   // externalId → [oldQty, newQty]
    ) {
        boolean isEmpty() {
            return removed.isEmpty() && reduced.isEmpty() && added.isEmpty() && increased.isEmpty();
        }
        /** Returns map: externalId → count to release (old - new) for reduced-qty items. */
        Map<String, Integer> releaseCountByExternalId() {
            Map<String, Integer> m = new LinkedHashMap<>();
            for (Map.Entry<String, int[]> e : reduced.entrySet()) {
                m.put(e.getKey(), e.getValue()[0] - e.getValue()[1]);
            }
            return m;
        }
    }

    private LineDiff computeLineDiff(Map<String, Integer> local, Map<String, Integer> incoming) {
        List<String>         removed   = new ArrayList<>();
        Map<String, int[]>   reduced   = new LinkedHashMap<>();
        List<String>         added     = new ArrayList<>();
        Map<String, int[]>   increased = new LinkedHashMap<>();

        for (Map.Entry<String, Integer> e : local.entrySet()) {
            String extId  = e.getKey();
            int    oldQty = e.getValue();
            if (!incoming.containsKey(extId)) {
                removed.add(extId);
            } else {
                int newQty = incoming.get(extId);
                if (newQty < oldQty) reduced.put(extId, new int[]{oldQty, newQty});
                if (newQty > oldQty) increased.put(extId, new int[]{oldQty, newQty});
            }
        }
        for (String extId : incoming.keySet()) {
            if (!local.containsKey(extId)) added.add(extId);
        }
        return new LineDiff(removed, reduced, added, increased);
    }

    private String serializeDiff(LineDiff diff) {
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("removed",   diff.removed());
            m.put("reduced",   diff.reduced());
            m.put("added",     diff.added());
            m.put("increased", diff.increased());
            return mapper.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }

    private void handleOrderCancelled(UUID tenantId, String shopDomain, JsonNode payload) {
        String externalId = payload.path("admin_graphql_api_id").asText(null);
        if (externalId == null || externalId.isBlank()) {
            log.warn("orders/cancelled webhook missing admin_graphql_api_id shop={}", shopDomain);
            return;
        }

        UUID orderId = tx.execute(s ->
            jdbc.query(
                "SELECT o.id FROM orders o " +
                "JOIN stores st ON st.id = o.store_id " +
                "WHERE o.external_id = ? AND o.tenant_id = ? AND st.shop_domain = ?",
                rs -> rs.next() ? rs.getObject("id", UUID.class) : null,
                externalId, tenantId, shopDomain));

        if (orderId == null) {
            log.debug("orders/cancelled: order not found externalId={} shop={}", externalId, shopDomain);
            return;
        }

        try {
            // FR-3.5: wire cancel-release here — delegates to the same FulfillService path
            // as the manual cancel endpoint (pre-pack auto-release / post-pack guided unpack).
            FulfillService.CancelResult result = fulfillService.cancelOrder(orderId, null);
            log.info("Shopify cancel webhook: orderId={} status={} remainingPacked={}",
                orderId, result.status(), result.remainingPacked());
        } catch (ResponseStatusException e) {
            if (e.getStatusCode().value() == 409) {
                // Order is with courier (awaiting_pickup / with_courier / returning) —
                // cannot auto-cancel. Stamp the signal so the exceptions center surfaces it
                // as shopify_cancel_vs_inflight for the operator to resolve manually.
                final UUID oid = orderId;
                tx.execute(s -> {
                    jdbc.update(
                        "UPDATE orders " +
                        "SET shopify_cancel_requested_at = COALESCE(shopify_cancel_requested_at, now()) " +
                        "WHERE id = ? AND tenant_id = ?",
                        oid, tenantId);
                    return null;
                });
                log.warn("Shopify cancel for in-flight order {} ({}): flagged for manual resolution",
                    orderId, e.getReason());
            } else {
                // Terminal/already-cancelled — benign idempotency path.
                log.debug("orders/cancelled for already-terminal orderId={}: {}", orderId, e.getMessage());
            }
        }

        // FR-9.11: Remove from pickup manifest unconditionally — idempotent no-op if not on
        // any manifest. For awaiting_pickup orders (which 409 out of cancelOrder() above),
        // this is the only path that actually cleans the pickup_shipments row.
        // Order status is intentionally NOT changed here — the operator resolves via the
        // shopify_cancel_vs_inflight exception.
        fulfillService.removeFromPickupManifest(orderId);
    }

    private void handleProductUpsert(UUID tenantId, String shopDomain, JsonNode payload) {
        UUID storeId = syncService.resolveStore(tenantId, shopDomain);
        if (storeId == null) {
            log.warn("products webhook: store not found or disconnected shop={} tenant={}", shopDomain, tenantId);
            return;
        }
        List<UUID> newVariants = syncService.ingestProductWebhook(storeId, tenantId, payload);
        checkDeletedVariants(tenantId, storeId, payload);
        // A variant added in Shopify after connect is activated at the Traced location right away
        // when its product is ACTIVE (the same policy as the connect import) — after the upsert has
        // committed; a failure is logged and never fails the product upsert. A draft / archived
        // product's new variants are activated lazily, before their first increment
        // (ShopifyInventoryService.applyIncrementAdjustment).
        boolean productActive = "active".equals(payload.path("status").asText("active").toLowerCase());
        if (!newVariants.isEmpty() && productActive) {
            try {
                ShopifyCatalogActivationService.ActivationOutcome outcome = activationService.activateVariants(newVariants);
                if (outcome.failed() > 0) {
                    log.warn("products webhook: activation failed for {} of {} new variant(s) shop={}: {}",
                        outcome.failed(), outcome.total(), shopDomain, outcome.failures());
                }
            } catch (Exception e) {
                log.warn("products webhook: could not activate {} new variant(s) at the Traced location shop={}: {}",
                    newVariants.size(), shopDomain, e.getMessage());
            }
        }
    }

    /**
     * Deleted variants, Part B (products/update, products/create): the product's variants Traced holds that the payload
     * no longer lists — and marked ones it lists again — are read with nodes(ids:); null = deleted (marked), present =
     * live (a mark cleared). A REST payload alone never marks anything. Never fails the event.
     */
    private void checkDeletedVariants(UUID tenantId, UUID storeId, JsonNode payload) {
        if (variantDeletion == null) return;
        String productGid = payload.path("admin_graphql_api_id").asText("");
        if (productGid.isEmpty() || !payload.path("variants").isArray()) return;
        try {
            List<String> gids = new java.util.ArrayList<>();
            for (JsonNode v : payload.path("variants")) {
                String g = v.path("admin_graphql_api_id").asText(null);
                gids.add(g != null ? g : "gid://shopify/ProductVariant/" + v.path("id").asLong());
            }
            List<UUID> candidates = variantDeletion.webhookCandidates(tenantId, storeId, productGid, gids);
            if (!candidates.isEmpty()) {
                variantDeletion.check(tenantId, storeId, candidates, com.traceability.catalog.VariantDeletion.Source.WEBHOOK, true);
            }
        } catch (RuntimeException e) {
            log.warn("products webhook: deleted-variant check failed product={}: {}", productGid, e.getClass().getSimpleName());
        }
    }

    /**
     * products/delete (Part B, approved): every variant of the product is a candidate; nodes(ids:) decides. The product
     * and variant rows stay (pieces and history point at them). Payload: {"id": <numeric product id>}.
     */
    private void handleProductDelete(UUID tenantId, String shopDomain, JsonNode payload) {
        UUID storeId = syncService.resolveStore(tenantId, shopDomain);
        long id = payload.path("id").asLong(0);
        if (storeId == null || id <= 0 || variantDeletion == null) {
            log.warn("products/delete: nothing to check shop={} storeFound={} id={}", shopDomain, storeId != null, id);
            return;
        }
        String productGid = "gid://shopify/Product/" + id;
        List<UUID> candidates = variantDeletion.productCandidates(tenantId, storeId, productGid);
        if (candidates.isEmpty()) return;
        com.traceability.catalog.VariantDeletion.Outcome out = variantDeletion.check(
            tenantId, storeId, candidates, com.traceability.catalog.VariantDeletion.Source.PRODUCTS_DELETE, true);
        if (out.error() != null) throw new IllegalStateException("products/delete: deleted-variant check not done (" + out.error() + ")");
    }

    /**
     * @return null when applied; {@link #UNINSTALL_BEFORE_RELINK_REASON} when the store was relinked after it arrived.
     * Kashier S7a: billing's uninstall hook runs ONLY on the applied path (never for a skipped / superseded late
     * uninstall), after the disconnect commits, with the connection type read BEFORE the disconnect (only the OAuth app
     * cancels; a row that was already disconnected passes null → no change).
     */
    private String handleAppUninstalled(UUID tenantId, UUID eventId, String shopDomain) {
        Object[] outcome = tx.execute(s -> {
            List<String> types = jdbc.queryForList("SELECT connection_type FROM stores WHERE shop_domain = ? "
                    + "AND tenant_id = ? AND status <> 'disconnected'", String.class, shopDomain, tenantId);
            int n = jdbc.update(DISCONNECT_STORE_UNINSTALLED, shopDomain, tenantId, eventId);
            Integer rows = n > 0 ? 1 : jdbc.queryForObject(
                "SELECT count(*)::int FROM stores WHERE shop_domain = ? AND tenant_id = ?", Integer.class, shopDomain, tenantId);
            return new Object[]{n, rows, types.isEmpty() ? null : types.get(0)};
        });
        if ((int) outcome[0] == 0 && (int) outcome[1] > 0) {
            log.info("app/uninstalled: skipped shop={} tenant={} event={} — {}", shopDomain, tenantId, eventId,
                UNINSTALL_BEFORE_RELINK_REASON);
            return UNINSTALL_BEFORE_RELINK_REASON;
        }
        log.info("app/uninstalled: store disconnected (app_uninstalled) shop={} tenant={}", shopDomain, tenantId);
        if ((int) outcome[0] > 0 && billingLifecycle != null) {
            billingLifecycle.onShopUninstalled(tenantId, shopDomain, (String) outcome[2]);
        }
        return null;
    }

    /** Kashier S7a — billing's uninstall hook (OAuth app → cancel at period end). Optional: hand-built jobs have none. */
    private com.traceability.billing.plan.BillingLifecycle billingLifecycle;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setBillingLifecycle(com.traceability.billing.plan.BillingLifecycle billingLifecycle) {
        this.billingLifecycle = billingLifecycle;
    }

    /**
     * customers/data_request (GDPR build A): records the request (one per event — a re-process is a no-op),
     * then emails the tenant's owners that it's ready to download in Settings → Privacy. The email holds
     * no customer data; the export is built at download time.
     */
    private void handleDataRequest(UUID tenantId, UUID eventId, String shopDomain, JsonNode payload) {
        CustomerDataRequestService.Recorded r = dataRequests.record(tenantId, eventId, shopDomain, payload);
        log.info("GDPR data_request recorded: shop={} tenant={} request={} new={}", shopDomain, tenantId, r.id(), r.created());
        dataRequests.notifyOwners(tenantId, r.id());
    }

    private void handleCustomersRedact(UUID tenantId, String shopDomain, JsonNode payload) {
        // A1: orders are scoped to orders_to_redact — Shopify deliberately excludes recent/in-flight
        // orders from this list. Broad customer-match would blank address on active orders.
        // piece_events is INSERT-only and holds NO customer PII — must not be touched.
        List<String> gids = CustomerSubject.gidsOf(payload.path("orders_to_redact"));
        if (gids.isEmpty()) {
            log.info("customers/redact: orders_to_redact is empty — no orders to redact shop={} tenant={}",
                shopDomain, tenantId);
        }
        String customerId = payload.path("customer").path("id").asText(null);
        String phone = payload.path("customer").path("phone").asText(null);
        CustomerRedaction.Result r = tx.execute(s ->
            new CustomerRedaction(jdbc).redactCustomer(tenantId, gids, customerId, phone));
        log.info("customers/redact: shop={} tenant={} gids={} — orders={} requests={} shipments={} exchanges={} " +
                 "unlinked={} webhookEvents={} dataRequests={} blocklist={}", shopDomain, tenantId, gids.size(), r.orders(),
            r.returnRequests(), r.shipments(), r.exchanges(), r.unlinked(), r.webhookEvents(), r.dataRequests(), r.blocklist());
    }

    /** @return null when the erasure ran; {@link #SHOP_REDACT_AFTER_REINSTALL_REASON} when skipped for a reinstalled shop. */
    private String handleShopRedact(UUID tenantId, UUID eventId, String shopDomain) {
        // Sent ~48h after app/uninstalled: erase ALL customer PII for this tenant — unless the shop came back (V266):
        // a merchant who reinstalled is a live customer again, and the erasure would wipe the PII of their open orders.
        // Skipped, logged and sent to the operators (they decide; the event stays on record as superseded).
        Boolean reinstalled = tx.execute(s -> jdbc.queryForObject(SHOP_REINSTALLED_SINCE_UNINSTALL, Boolean.class,
            tenantId, shopDomain, eventId));
        if (Boolean.TRUE.equals(reinstalled)) {
            log.warn("shop/redact: SKIPPED shop={} tenant={} event={} — {}", shopDomain, tenantId, eventId,
                SHOP_REDACT_AFTER_REINSTALL_REASON);
            if (reinstallAlerter != null) {
                reinstallAlerter.alert("Traced: shop/redact skipped for a reinstalled shop (" + shopDomain + ")",
                    "<p>Shopify sent <b>shop/redact</b> for <b>" + shopDomain + "</b> (tenant " + tenantId + ", webhook event "
                    + eventId + "), but the shop reinstalled Traced after the uninstall this redact answers, and the "
                    + "store is connected again. No data was erased.</p><p>If the merchant has really left, erase it by "
                    + "hand (the event is marked superseded in shopify_webhook_events).</p>");
            }
            return SHOP_REDACT_AFTER_REINSTALL_REASON;
        }
        // piece_events is INSERT-only and holds NO customer PII — must not be touched.
        CustomerRedaction.Result r = tx.execute(s -> new CustomerRedaction(jdbc).redactShop(tenantId));
        log.info("shop/redact: erased all customer PII for tenant={} shop={} — orders={} requests={} shipments={} " +
                 "exchanges={} unlinked={} webhookEvents={} dataRequests={}", tenantId, shopDomain, r.orders(),
            r.returnRequests(), r.shipments(), r.exchanges(), r.unlinked(), r.webhookEvents(), r.dataRequests());
        return null;
    }
}
