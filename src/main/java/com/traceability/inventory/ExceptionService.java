package com.traceability.inventory;

import com.traceability.integrations.bosta.CourierSimulation;
import com.traceability.returncases.ReturnCaseRules;
import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Exceptions center (FR-15.3, +1 detector FR-24, +2 detectors FR-EXCHANGE, +1 detector
 * FR-13.x): aggregates 21 exception detectors into one prioritised list, sorted
 * CRITICAL→HIGH→MEDIUM→LOW then oldest-first within each severity tier.
 *
 * Aggregation: per-type queries run separately and merged in Java.
 * A single UNION would require all of them to emit identical columns,
 * and the stuck-shipment resolved_at>last_synced_at staleness check is
 * awkward to express generically. Per-type Java merge is readable,
 * independently testable, and trivially extensible.
 *
 * Resolution suppression: each detector has a NOT EXISTS sub-query against
 * exception_resolutions keyed on (exception_type, subject_key).
 * Stuck shipments use an additional resolved_at > last_synced_at guard so
 * a post-ack Bosta sync reactivates the exception.
 */
@Service
public class ExceptionService {

    private static final Map<String, Integer> SEVERITY_ORDER = Map.of(
        "CRITICAL", 0,
        "HIGH",     1,
        "MEDIUM",   2,
        "LOW",      3
    );

    private final JdbcTemplate        jdbc;
    private final Clock               clock;
    private final ShipmentLinkService shipmentLinkService;

    /**
     * "Exchange shipped in Shopify, piece still available in Traced" — ON since S3c (2026-11-07), when Traced packs
     * shadows ({@link ShopifyShadowOrders#S3C_FLAG}, default true; false is a kill switch). The reservation ends either way.
     */
    private boolean shippedInShopifyAlertEnabled = true;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShippedInShopifyAlertEnabled(
            @org.springframework.beans.factory.annotation.Value("${" + ShopifyShadowOrders.S3C_FLAG + ":true}") boolean on) {
        this.shippedInShopifyAlertEnabled = on;
    }

    /** C2 (2026-12-10): whether Main reconcile writes for the tenant's store — the transfer_stock_not_removed wording. */
    private MainReconcileService mainReconcile;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMainReconcile(@org.springframework.context.annotation.Lazy MainReconcileService mainReconcile) {
        this.mainReconcile = mainReconcile;
    }

    public ExceptionService(JdbcTemplate jdbc, Clock clock, ShipmentLinkService shipmentLinkService) {
        this.jdbc                = jdbc;
        this.clock               = clock;
        this.shipmentLinkService = shipmentLinkService;
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ExceptionService.class);

    /**
     * Incident 2026-11-21 (two outages): the shipped_without_scan query hit the 120 s server statement_timeout in
     * bursts and held every Hikari connection. It runs under its own cap — SET LOCAL statement_timeout inside a
     * savepoint of the caller's transaction (no second connection); 3 s in the hotfix, 10 s since the rewrite (it takes
     * milliseconds now) — at most once at a time per tenant, and can be switched off. On a timeout / a concurrent run
     * it contributes no rows; every other detector still answers.
     */
    public static final String SHIPPED_WITHOUT_SCAN_ENABLED = "exceptions.shipped-without-scan.enabled";
    public static final String SHIPPED_WITHOUT_SCAN_TIMEOUT_MS = "exceptions.shipped-without-scan.timeout-ms";

    private boolean shippedWithoutScanEnabled = true;
    private long    shippedWithoutScanTimeoutMs = 10000;
    private final Set<UUID> shippedWithoutScanRunning = ConcurrentHashMap.newKeySet();
    /** The query itself — a field only so a test can make it slow (ShippedWithoutScanCapTest); never reassigned in main. */
    java.util.function.Function<UUID, List<Map<String, Object>>> shippedWithoutScanQuery = this::detectShippedWithoutScan;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShippedWithoutScanEnabled(
            @org.springframework.beans.factory.annotation.Value("${" + SHIPPED_WITHOUT_SCAN_ENABLED + ":true}") boolean on) {
        this.shippedWithoutScanEnabled = on;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShippedWithoutScanTimeoutMs(
            @org.springframework.beans.factory.annotation.Value("${" + SHIPPED_WITHOUT_SCAN_TIMEOUT_MS + ":10000}") long ms) {
        if (ms <= 0) throw new IllegalArgumentException(SHIPPED_WITHOUT_SCAN_TIMEOUT_MS + " must be > 0");
        this.shippedWithoutScanTimeoutMs = ms;
    }

    private int deliveredUnfulfilledDays = 7;
    private int deliveredUnfulfilledLookbackDays = 90;

    /** delivered_not_fulfilled_in_shopify: delivered by Traced more than this many days ago (Main reconcile R2). */
    @org.springframework.beans.factory.annotation.Autowired
    public void setDeliveredUnfulfilledDays(
            @org.springframework.beans.factory.annotation.Value("${traced.main-reconcile.delivered-unfulfilled-days:7}") int d) {
        this.deliveredUnfulfilledDays = d;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void setDeliveredUnfulfilledLookbackDays(
            @org.springframework.beans.factory.annotation.Value("${traced.main-reconcile.delivered-unfulfilled-lookback-days:90}") int d) {
        this.deliveredUnfulfilledLookbackDays = d;
    }

    // ── Public API ────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> listExceptions(String typeFilter, String severityFilter,
                                               int page, int size) {
        List<Map<String, Object>> all = detectAllOpen();

        // Severity breakdown over the FULL unfiltered open set — computed before type/severity
        // filtering below so the summary tiles never zero out under an active filter.
        Map<String, Object> counts = severityCounts(all);

        // Optional filters
        if (typeFilter != null && !typeFilter.isBlank()) {
            all = all.stream()
                .filter(e -> typeFilter.equals(e.get("type")))
                .collect(java.util.stream.Collectors.toList());
        }
        if (severityFilter != null && !severityFilter.isBlank()) {
            all = all.stream()
                .filter(e -> severityFilter.equals(e.get("severity")))
                .collect(java.util.stream.Collectors.toList());
        }

        // Sort: severity asc (CRITICAL first), then occurredAt asc (oldest first)
        Instant epoch = Instant.EPOCH;
        all.sort(Comparator
            .comparingInt((Map<String, Object> e) ->
                SEVERITY_ORDER.getOrDefault((String) e.get("severity"), 99))
            .thenComparing(e -> toInstant(e.get("occurred_at"), epoch)));

        // Enrich with ageSeconds
        Instant now = clock.instant();
        all.forEach(e -> e.put("ageSeconds",
            Duration.between(toInstant(e.get("occurred_at"), now), now).getSeconds()));

        // Paginate
        int total  = all.size();
        int from   = Math.min(page * size, total);
        int to     = Math.min(from + size, total);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", total);
        result.put("page",  page);
        result.put("size",  size);
        result.put("items", all.subList(from, to));
        result.put("counts", counts);
        return result;
    }

    /** Severity tally over whatever list is passed in — callers must pass the full, unfiltered set. */
    private static Map<String, Object> severityCounts(List<Map<String, Object>> all) {
        int critical = 0, high = 0, medium = 0, low = 0;
        for (Map<String, Object> e : all) {
            String sev = (String) e.get("severity");
            if (sev == null) continue;
            switch (sev) {
                case "CRITICAL" -> critical++;
                case "HIGH"     -> high++;
                case "MEDIUM"   -> medium++;
                case "LOW"      -> low++;
                default -> { }
            }
        }
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("critical", critical);
        counts.put("high",     high);
        counts.put("medium",   medium);
        counts.put("low",      low);
        return counts;
    }

    /**
     * The single full-detect entry point: every currently-open exception across all 21
     * detectors, enriched (descriptionEn/Ar, actionUrl, etc), unsorted and unpaginated.
     * listExceptions(), countOpenExceptionsBySeverity(), and the exception-notification
     * jobs (immediate CRITICAL/HIGH sweep + daily digest) ALL call this — there is no
     * curated detector subset anywhere. A future detector added here flows to every
     * caller automatically, with zero drift risk between "the list", "the count", and
     * "what gets emailed".
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> detectAllOpen() {
        UUID tenantId = TenantContext.require();

        // Per-tenant config
        Map<String, Object> cfg = jdbc.queryForMap(
            "SELECT never_received_window_days, stuck_shipment_days, " +
            "       return_in_transit_stuck_days, return_unscanned_window_days " +
            "FROM tenants WHERE id = ?", tenantId);
        int neverReceivedDays       = ((Number) cfg.get("never_received_window_days")).intValue();
        int stuckDays               = ((Number) cfg.get("stuck_shipment_days")).intValue();
        int returnInTransitStuckDays = ((Number) cfg.get("return_in_transit_stuck_days")).intValue();
        int returnUnscannedDays      = ((Number) cfg.get("return_unscanned_window_days")).intValue();

        // Review mode S4 (V130): a simulated-courier tenant's shipments never get a Bosta update, so
        // the two shipment-progress detectors that assume one are muted for it (PROGRESS: S4 mute list).
        boolean simulated = CourierSimulation.isSimulated(jdbc, tenantId);

        // Collect all open exceptions
        List<Map<String, Object>> all = new ArrayList<>();
        all.addAll(detectLost(tenantId));
        all.addAll(detectNeverReceived(tenantId, neverReceivedDays));
        all.addAll(detectUnmatched(tenantId));
        all.addAll(detectDiscoveryFailed(tenantId));
        all.addAll(detectBostaKeyRejected(tenantId));
        all.addAll(detectFulfillmentLinkProblem(tenantId));
        all.addAll(detectBlocked(tenantId));
        if (!simulated) all.addAll(detectStuck(tenantId, stuckDays));   // muted: simulated legs never sync
        all.addAll(detectUnexpectedReturn(tenantId));
        all.addAll(detectDeliveryLimbo(tenantId));
        all.addAll(detectNdr(tenantId));
        all.addAll(detectGuidedUnpack(tenantId));
        all.addAll(detectMissingAwb(tenantId));
        // Grouped: all three "cancel vs. still-in-flight" signals live together —
        // shopify_cancel_vs_inflight (status=awaiting_pickup) is mutually exclusive with
        // the two below (status=cancelled), so none of the three can double-fire.
        all.addAll(detectShopifyCancelVsInflight(tenantId));
        if (!simulated) all.addAll(detectCancelledWithLiveShipment(tenantId));   // muted: nothing ever terminates a simulated leg
        all.addAll(detectCancelledButDelivered(tenantId));
        all.addAll(detectWaybillDeletedInBosta(tenantId));
        all.addAll(detectMissingProviderId(tenantId));
        all.addAll(detectHighAttempts(tenantId));
        all.addAll(detectShopifyEditConflict(tenantId));
        all.addAll(detectRepackNeeded(tenantId));
        all.addAll(detectReturnInTransitStuck(tenantId, returnInTransitStuckDays));
        all.addAll(detectReturnSessionMismatch(tenantId));
        all.addAll(detectReturnNeedsReview(tenantId));
        all.addAll(detectExchangeReplacementReturned(tenantId));
        all.addAll(detectExchangeNeedsMapping(tenantId));
        all.addAll(detectExchangeUnmappedState(tenantId));
        all.addAll(detectExchangeReturnRefused(tenantId));
        all.addAll(detectVoidHoldSyncFailed(tenantId));
        all.addAll(detectIncrementSyncFailed(tenantId));
        all.addAll(detectRestockedTwice(tenantId));
        all.addAll(detectReturnLegUnscanned(tenantId, returnUnscannedDays));
        all.addAll(detectReturnToReceive(tenantId));
        all.addAll(detectRequestItemToReceive(tenantId));
        all.addAll(detectPickupBookingProblem(tenantId));
        all.addAll(detectReturnLinkAmbiguous(tenantId));
        all.addAll(detectRefundPendingOverdue(tenantId));
        all.addAll(detectReturnItemsOverdue(tenantId));
        // Pick & Pack S4 — waybill mode (rules in PackListRules, shared with the page lists).
        all.addAll(detectPackSetAside(tenantId));
        all.addAll(detectPackCancelledAfterPrint(tenantId));
        // Onboarding gate (V186) — the main warehouse address didn't reach Shopify yet (job retries).
        all.addAll(detectWarehouseAddressPushFailed(tenantId));
        // Shopify rejected the token refresh (stores.status = 'needs_reauth') — nothing reaches Shopify until reconnect.
        all.addAll(detectShopifyConnectionLost(tenantId));
        // The Traced location is deactivated / deleted in Shopify (V196) — every stock update is held until it's back.
        all.addAll(detectShopifyLocationInactive(tenantId));
        // A transfer left out pieces whose arrival hadn't reached Shopify; it has since — Shopify counts them at main.
        all.addAll(detectTransferStockNotRemoved(tenantId));
        // Deleted variants Part B (V293): a variant deleted in Shopify still holding pieces — they can't sync.
        all.addAll(detectShopifyVariantDeleted(tenantId));
        // Shopify-native returns S3b — exchange shadow orders (V219): stock short for a kept-aside replacement, and a
        // replacement Shopify fulfilled while Traced still had it on the shelf.
        all.addAll(detectShopifyExchangeShort(tenantId));
        if (shippedInShopifyAlertEnabled) all.addAll(detectShopifyExchangeShippedInShopify(tenantId));
        all.addAll(detectShopifyExchangeStillWaiting(tenantId));
        // Shopify-native returns S4 (V222): an item Scan returns took in for a Shopify return whose return Shopify
        // still holds open, and one whose return Shopify then declined / cancelled.
        all.addAll(detectShopifyReturnOpenAfterIntake(tenantId));
        all.addAll(detectShopifyReturnEndedAfterIntake(tenantId));
        // Shopify-native returns S5a (V225): a Traced request's Shopify return that needs a person to check it.
        all.addAll(detectShopifyReturnSyncCheck(tenantId));
        // Shopify tracking-number edits (V200) — the decisions Traced recorded in shipment_tracking_changes.
        all.addAll(detectTrackingChanges(tenantId));
        all.addAll(detectSupersededWaybillMoving(tenantId));
        // D2 (2026-11-16): a replacing waybill left with a parcel Traced never scanned (the old one's pieces were taken apart).
        all.addAll(detectShippedWithoutScanCapped(tenantId));
        // Main reconcile R2 fix 2 (V203): Traced delivered it, Shopify still shows it unfulfilled.
        if (!simulated) all.addAll(detectDeliveredNotFulfilledInShopify(tenantId));
        // 2026-11-07: pieces still held in Traced on an order shipped outside its pack / pickup flow.
        if (!simulated) all.addAll(detectShippedOutsideTraced(tenantId));
        // 2026-12-01 (RR-3QN9QW): an ended exchange whose replacement order couldn't be cancelled (packed / shipped).
        all.addAll(detectClosedExchangeReplacementLive(tenantId));
        // Non-Bosta couriers G1 (V169) — only for a tenant switched on, or one that still has generic legs.
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT generic_courier_enabled OR EXISTS (SELECT 1 FROM shipments WHERE tenant_id = ? AND provider = 'generic') " +
                "FROM tenants WHERE id = ?", Boolean.class, tenantId, tenantId))) {
            all.addAll(detectGenericBostaConflict(tenantId));
            all.addAll(detectGenericBostaConflictAtPack(tenantId));
            all.addAll(detectGenericMultipleParcels(tenantId));
            all.addAll(detectGenericFulfillmentCancelled(tenantId));
            all.addAll(detectGenericCancelledLiveShipment(tenantId));     // G3
            all.addAll(detectGenericDeliveredWithoutPickup(tenantId));    // G3
        }

        // Enrich with descriptions and action hints
        all.forEach(this::enrich);
        return all;
    }

    /** total = critical + warning; critical = severity CRITICAL, warning = HIGH+MEDIUM+LOW collapsed. */
    public record OpenExceptionCounts(int total, int critical, int warning) {}

    /**
     * Severity-bucketed count of currently-open exceptions — backs both the shell's
     * notification-bell number (via countOpenExceptions() below, unchanged signature)
     * and the Overview dashboard's exceptions-by-severity split, and the exception
     * digest's "open totals" roll-up. Calls the SAME detectAllOpen() every other caller
     * uses, just tallying severities instead of sorting/paginating.
     * Equal in total to listExceptions(null,null,0,MAX).total.
     *
     * 4-tier severity (CRITICAL/HIGH/MEDIUM/LOW, as used by listExceptions()) collapses
     * to 2 buckets here: CRITICAL → critical, everything else → warning. This is a
     * display simplification, not a new severity taxonomy — listExceptions() and the
     * exception-notification jobs keep the full 4-tier severity untouched.
     */
    @Transactional(readOnly = true)
    public OpenExceptionCounts countOpenExceptionsBySeverity() {
        List<Map<String, Object>> all = detectAllOpen();

        int critical = 0;
        for (Map<String, Object> e : all) {
            if ("CRITICAL".equals(e.get("severity"))) critical++;
        }
        int total = all.size();
        return new OpenExceptionCounts(total, critical, total - critical);
    }

    /**
     * Count of currently-open exceptions — the shell's notification-bell number.
     * Thin delegator over countOpenExceptionsBySeverity() so the two never drift and
     * this method's `int` contract (relied on by ExceptionRlsTest) stays unchanged.
     */
    @Transactional(readOnly = true)
    public int countOpenExceptions() {
        return countOpenExceptionsBySeverity().total();
    }

    /** How an alert reaches an order, if at all. */
    public enum OrderLink {
        /** The alert's own subject names the order: the order itself, its return request, its print-batch
         *  item, its exchange row, its untracked-unit intake, its Shopify fulfillment or its restock claim. */
        DIRECT,
        /** The alert's subject is a shipment (forward or return leg); the order is that shipment's order_id. */
        VIA_SHIPMENT,
        /** Not order-scoped: a piece, variant, delivery Traced never linked, store, location or tenant. A
         *  detector may still carry an order_id it reached through a piece (lost, unexpected_return,
         *  return_in_transit_stuck) — that is never used: an order is never inferred from a piece. */
        NONE
    }

    /**
     * Orders "Needs attention" (2026-10-30): every alert type, keyed {@code type/subject_type} (one type,
     * generic_bosta_conflict, has two subjects), and how it reaches an order. The ONE classification —
     * {@link #openAttentionOrderIds()} reads it; an alert whose key is missing here counts as NONE, and
     * OrdersAttentionTest fails until every detector type in this file is classified.
     * For DIRECT and VIA_SHIPMENT the detector's {@code order_id} column is the order named above (for
     * VIA_SHIPMENT it is the shipment's own order_id — every such detector joins the order ON s.order_id).
     */
    public static final Map<String, OrderLink> ORDER_LINK = Map.ofEntries(
        Map.entry("lost/piece",                                OrderLink.NONE),
        Map.entry("never_received/piece",                      OrderLink.VIA_SHIPMENT),   // the returned forward leg's order
        Map.entry("unmatched_delivery/delivery",               OrderLink.NONE),
        Map.entry("bosta_discovery_failed/delivery",           OrderLink.NONE),
        Map.entry("fulfillment_link_problem/order",            OrderLink.DIRECT),
        Map.entry("blocked_customer/order",                    OrderLink.DIRECT),
        Map.entry("stuck_shipment/shipment",                   OrderLink.VIA_SHIPMENT),
        Map.entry("unexpected_return/piece",                   OrderLink.NONE),
        Map.entry("delivery_limbo/shipment",                   OrderLink.VIA_SHIPMENT),
        Map.entry("ndr_failed/shipment",                       OrderLink.VIA_SHIPMENT),
        Map.entry("guided_unpack/order",                       OrderLink.DIRECT),
        Map.entry("missing_awb/shipment",                      OrderLink.VIA_SHIPMENT),
        Map.entry("shopify_cancel_vs_inflight/order",          OrderLink.DIRECT),
        Map.entry("cancelled_live_shipment/order",             OrderLink.DIRECT),
        Map.entry("cancelled_but_delivered/order",             OrderLink.DIRECT),
        Map.entry("waybill_deleted_in_bosta/shipment",         OrderLink.VIA_SHIPMENT),
        Map.entry("missing_provider_id/shipment",              OrderLink.VIA_SHIPMENT),
        Map.entry("high_attempts/shipment",                    OrderLink.VIA_SHIPMENT),
        Map.entry("shopify_edit_conflict/order",               OrderLink.DIRECT),
        Map.entry("repack_needed/order",                       OrderLink.DIRECT),
        Map.entry("return_in_transit_stuck/piece",             OrderLink.NONE),
        Map.entry("return_mismatch/piece",                     OrderLink.NONE),
        Map.entry("return_needs_review/piece",                 OrderLink.NONE),           // V247: a piece in a closed session
        Map.entry("exchange_replacement_returned/piece",       OrderLink.DIRECT),         // S5: the exchange's ORIGINAL order
        Map.entry("exchange_needs_mapping/exchange",           OrderLink.NONE),           // carries no order
        Map.entry("exchange_unmapped_state/exchange",          OrderLink.DIRECT),         // exchanges.outbound_order_id
        Map.entry("void_hold_sync_failed/piece",               OrderLink.NONE),
        Map.entry("void_hold_sync_failed/transfer",            OrderLink.NONE),
        Map.entry("inventory_increment_sync_failed/tenant",    OrderLink.NONE),
        Map.entry("restocked_twice/order",                     OrderLink.DIRECT),         // the restock claims' source_order_id
        Map.entry("return_leg_unscanned/shipment",             OrderLink.VIA_SHIPMENT),
        Map.entry("return_to_receive/shipment",                OrderLink.VIA_SHIPMENT),
        Map.entry("return_to_receive/untracked_unit",          OrderLink.DIRECT),         // untracked_unit_intakes.order_id
        Map.entry("request_item_to_receive/return_request_item", OrderLink.DIRECT),       // its request's order_id
        Map.entry("pickup_booking_problem/return_request",     OrderLink.DIRECT),
        Map.entry("return_link_ambiguous/shipment",            OrderLink.VIA_SHIPMENT),
        Map.entry("refund_pending_overdue/return_request",     OrderLink.DIRECT),
        Map.entry("shopify_return_sync_check/return_request",  OrderLink.DIRECT),
        Map.entry("return_items_overdue/return_request",       OrderLink.DIRECT),
        Map.entry("pack_set_aside/order",                      OrderLink.DIRECT),
        Map.entry("pack_cancelled_after_print/shipment",       OrderLink.DIRECT),         // the print-batch item's order_id
        Map.entry("warehouse_address_push_failed/location",    OrderLink.NONE),
        Map.entry("shopify_connection_lost/store",             OrderLink.NONE),
        Map.entry("bosta_key_rejected/courier_account",        OrderLink.NONE),
        Map.entry("shopify_location_inactive/location",        OrderLink.NONE),
        Map.entry("transfer_stock_not_removed/transfer",       OrderLink.NONE),
        Map.entry("shopify_variant_deleted/variant",           OrderLink.NONE),
        Map.entry("shopify_exchange_short/variant",            OrderLink.NONE),           // per variant (shadows are never in Orders)
        Map.entry("shopify_exchange_shipped_in_shopify/order", OrderLink.DIRECT),         // order_id = the ORIGINAL order
        Map.entry("shopify_exchange_still_waiting/order",      OrderLink.DIRECT),         // order_id = the ORIGINAL order
        Map.entry("shopify_return_open_after_intake/shopify_return",  OrderLink.DIRECT),  // the Shopify return's order
        Map.entry("shopify_return_ended_after_intake/shopify_return", OrderLink.DIRECT),
        Map.entry("generic_bosta_conflict/delivery",           OrderLink.NONE),
        Map.entry("generic_bosta_conflict/order",              OrderLink.DIRECT),         // the pack scan's order
        Map.entry("generic_multiple_parcels/order",            OrderLink.DIRECT),
        Map.entry("generic_fulfillment_cancelled/order",       OrderLink.DIRECT),
        Map.entry("generic_cancelled_live_shipment/order",     OrderLink.DIRECT),
        Map.entry("generic_delivered_without_pickup/shipment", OrderLink.VIA_SHIPMENT),
        Map.entry("tracking_changed_after_custody/order",      OrderLink.DIRECT),
        Map.entry("tracking_change_needs_review/order",        OrderLink.DIRECT),
        Map.entry("tracking_changed_relabel/order",            OrderLink.DIRECT),
        Map.entry("superseded_waybill_moving/shipment",        OrderLink.VIA_SHIPMENT),
        Map.entry("shipped_without_scan/shipment",             OrderLink.VIA_SHIPMENT),
        Map.entry("delivered_not_fulfilled_in_shopify/order",  OrderLink.DIRECT),
        Map.entry("shipped_outside_traced/order",              OrderLink.DIRECT),
        Map.entry("closed_exchange_replacement_live/order",    OrderLink.DIRECT),         // order_id = the replacement order
        Map.entry("exchange_return_refused/shipment",          OrderLink.VIA_SHIPMENT));

    /**
     * Orders "Needs attention" reason groups (2026-10-30): what the merchant has to do, in display priority — an
     * order's row shows its highest-priority group, and the reason chips filter by group. Ids only; the copy
     * lives in the frontend locales, keyed by group and by alert type.
     */
    public static final List<String> REASON_GROUPS = List.of(
        "cant_ship", "no_courier_update", "delivery_failed", "cancelled_shipped", "return_to_handle", "other");

    /**
     * Every alert type that can reach an order (ORDER_LINK DIRECT / VIA_SHIPMENT) → its reason group. The ONE
     * mapping; OrdersFiltersTest fails when an order-linked type has none.
     */
    public static final Map<String, String> REASON_GROUP = Map.ofEntries(
        Map.entry("missing_awb",                      "cant_ship"),
        Map.entry("fulfillment_link_problem",         "cant_ship"),
        Map.entry("pack_set_aside",                   "cant_ship"),
        Map.entry("pack_cancelled_after_print",       "cant_ship"),
        Map.entry("guided_unpack",                    "cant_ship"),
        Map.entry("repack_needed",                    "cant_ship"),
        Map.entry("waybill_deleted_in_bosta",         "cant_ship"),
        Map.entry("missing_provider_id",              "cant_ship"),
        Map.entry("generic_bosta_conflict",           "cant_ship"),
        Map.entry("generic_multiple_parcels",         "cant_ship"),
        Map.entry("generic_fulfillment_cancelled",    "cant_ship"),
        Map.entry("tracking_change_needs_review",     "cant_ship"),
        Map.entry("tracking_changed_relabel",         "cant_ship"),
        Map.entry("stuck_shipment",                   "no_courier_update"),
        Map.entry("delivery_limbo",                   "no_courier_update"),
        Map.entry("exchange_unmapped_state",          "no_courier_update"),
        Map.entry("ndr_failed",                       "delivery_failed"),
        Map.entry("high_attempts",                    "delivery_failed"),
        Map.entry("cancelled_live_shipment",          "cancelled_shipped"),
        Map.entry("generic_cancelled_live_shipment",  "cancelled_shipped"),
        Map.entry("cancelled_but_delivered",          "cancelled_shipped"),
        Map.entry("shopify_cancel_vs_inflight",       "cancelled_shipped"),
        Map.entry("never_received",                   "return_to_handle"),
        Map.entry("return_leg_unscanned",             "return_to_handle"),
        Map.entry("return_to_receive",                "return_to_handle"),
        Map.entry("request_item_to_receive",          "return_to_handle"),
        Map.entry("return_link_ambiguous",            "return_to_handle"),
        Map.entry("pickup_booking_problem",           "return_to_handle"),
        Map.entry("refund_pending_overdue",           "return_to_handle"),
        Map.entry("shopify_return_sync_check",        "return_to_handle"),
        Map.entry("return_items_overdue",             "return_to_handle"),
        Map.entry("restocked_twice",                  "return_to_handle"),
        Map.entry("shopify_return_open_after_intake",  "return_to_handle"),
        Map.entry("shopify_return_ended_after_intake", "return_to_handle"),
        Map.entry("exchange_replacement_returned",    "return_to_handle"),
        Map.entry("exchange_return_refused",          "return_to_handle"),
        Map.entry("blocked_customer",                 "other"),
        Map.entry("shopify_edit_conflict",            "other"),
        Map.entry("generic_delivered_without_pickup", "other"),
        Map.entry("tracking_changed_after_custody",   "other"),
        Map.entry("superseded_waybill_moving",        "other"),
        Map.entry("shipped_without_scan",             "other"),
        Map.entry("delivered_not_fulfilled_in_shopify", "other"),
        Map.entry("shipped_outside_traced",           "other"),
        Map.entry("closed_exchange_replacement_live", "other"),
        Map.entry("shopify_exchange_shipped_in_shopify", "other"),
        Map.entry("shopify_exchange_still_waiting",      "other"));

    /** An alert type's reason group; "other" for a type with none (OrdersFiltersTest keeps that from happening). */
    public static String reasonGroupOf(String type) {
        return REASON_GROUP.getOrDefault(type, "other");
    }

    /**
     * Orders "Needs attention": the merchant orders with at least one open alert, each with its alert types
     * (distinct, sorted). Built from ONE {@link #detectAllOpen()} run — the same open set the bell counts —
     * through {@link #ORDER_LINK}; only ids present in merchant_orders (portal pre-connect rows never appear).
     * The Orders summary's needsAttention, the attention=true list filter and each row's attentionReasons all
     * read one call of this.
     */
    @Transactional(readOnly = true)
    public Map<UUID, List<String>> openAttentionOrderIds() {
        UUID tenantId = TenantContext.require();
        Map<UUID, SortedSet<String>> byOrder = new HashMap<>();
        for (Map<String, Object> alert : detectAllOpen()) {
            OrderLink link = ORDER_LINK.getOrDefault(alert.get("type") + "/" + alert.get("subject_type"), OrderLink.NONE);
            if (link == OrderLink.NONE || !(alert.get("order_id") instanceof UUID orderId)) continue;
            byOrder.computeIfAbsent(orderId, k -> new TreeSet<>()).add((String) alert.get("type"));
        }
        if (byOrder.isEmpty()) return Map.of();
        Set<UUID> merchant = new HashSet<>(jdbc.queryForList(
            "SELECT id FROM merchant_orders WHERE tenant_id = ? AND id = ANY(?::uuid[])",
            UUID.class, tenantId, byOrder.keySet().toArray(new UUID[0])));
        Map<UUID, List<String>> out = new HashMap<>();
        byOrder.forEach((id, types) -> { if (merchant.contains(id)) out.put(id, List.copyOf(types)); });
        return out;
    }

    /**
     * Alerts that only clear themselves: their detectors read live state and never look at
     * exception_resolutions, so Resolve would write a row that hides nothing. Each carries a
     * {@code clearsWhen} code (the screen shows what clears it instead of a Resolve button) and
     * {@link #resolve} refuses them with 409 CONDITION_ONLY. Rows written for these types before
     * this rule are left in place — harmless, nothing reads them.
     */
    public static final Map<String, String> CONDITION_ONLY = Map.ofEntries(
        Map.entry("cancelled_live_shipment", "BOSTA_LEG_ENDED"),
        Map.entry("guided_unpack",           "ORDER_UNPACKED"),
        // ClickUp 123ru7v2cc2: clears when the parcel matches the order again (unpack + repack, an edit reverted) or
        // the parcel left.
        Map.entry("repack_needed",           "ORDER_REPACKED"),
        Map.entry("exchange_needs_mapping",  "EXCHANGE_MAPPED"),
        Map.entry("exchange_unmapped_state", "BOSTA_STATE_RECOGNISED"),
        Map.entry("warehouse_address_push_failed", "WAREHOUSE_ADDRESS_PUSHED"),
        Map.entry("shopify_connection_lost",       "SHOPIFY_RECONNECTED"),
        Map.entry("bosta_key_rejected",            "BOSTA_KEY_UPDATED"),
        Map.entry("shopify_location_inactive",     "SHOPIFY_LOCATION_ACTIVE"),
        Map.entry("shopify_exchange_short",        "STOCK_COVERS_EXCHANGES"),
        // Part B: clears when no piece in custody is left on the deleted variant (moved to the live one), or the
        // variant is found in Shopify again.
        Map.entry("shopify_variant_deleted",       "VARIANT_PIECES_MOVED"),
        Map.entry("shopify_exchange_still_waiting", "EXCHANGE_EXPLAINED_OR_RELEASED"),
        Map.entry("shopify_return_open_after_intake", "SHOPIFY_RETURN_PROCESSED"),
        // S5a: cleared from the request drawer ("I checked it in Shopify" / "Try again").
        Map.entry("shopify_return_sync_check", "SHOPIFY_RETURN_SYNC_CHECKED"));

    @Transactional
    public void resolve(String exceptionType, String subjectKey, UUID resolvedBy, String note) {
        UUID tenantId = TenantContext.require();
        if (CONDITION_ONLY.containsKey(exceptionType)) throw new ConditionOnlyAlertException();
        jdbc.update(
            "INSERT INTO exception_resolutions " +
            "(tenant_id, exception_type, subject_key, resolved_by, note) " +
            "VALUES (?, ?, ?, ?, ?)",
            tenantId, exceptionType, subjectKey, resolvedBy, note);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listResolutions(int page, int size) {
        UUID tenantId = TenantContext.require();
        return jdbc.queryForList(
            "SELECT er.id, er.exception_type, er.subject_key, er.resolved_at, er.note, " +
            "       u.name AS resolved_by_name " +
            "FROM exception_resolutions er " +
            "JOIN users u ON u.id = er.resolved_by " +
            "WHERE er.tenant_id = ? " +
            "ORDER BY er.resolved_at DESC LIMIT ? OFFSET ?",
            tenantId, size, (long) page * size);
    }

    // ── Detectors ─────────────────────────────────────────────────────────────

    private List<Map<String, Object>> detectLost(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'lost' AS type, 'CRITICAL' AS severity, 'piece' AS subject_type, " +
            "       p.id AS piece_id, p.barcode, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       s.id AS shipment_id, s.tracking_number, " +
            "       COALESCE(p.last_event_at, p.created_at) AS occurred_at, " +
            "       'lost:piece:' || p.id AS subject_key " +
            "FROM pieces p " +
            "LEFT JOIN warehouse_orders o ON o.id = p.current_order_id " +
            "LEFT JOIN shipments s ON s.order_id = o.id AND s.shipment_leg = 'forward' " +
            "WHERE p.status = 'lost'::piece_status " +
            "  AND p.tenant_id = ? " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = p.tenant_id " +
            "        AND er.exception_type = 'lost' " +
            "        AND er.subject_key = 'lost:piece:' || p.id) ",
            tid);
    }

    /**
     * V98 scan-as-truth: a CRP return leg Bosta reports 'returned' (state 46) whose parcel
     * was never scanned in. Return-leg courier states no longer move pieces, so without
     * this a returned-but-unscanned parcel would be invisible.
     *
     * "Entered returned" = shipments.returned_at (stamped by BostaWebhookJob.
     * applyMappedState() when the mapped state is 'returned'), falling back to the
     * earliest 'returned' shipment_status_history row. A leg with neither (only reachable
     * via resolveReturnLegIfComplete(), i.e. after a scan) never fires.
     *
     * Does not fire when intake is complete (return_intake_completed_at set on session
     * close), nor when there is scan evidence — a return_received event for a piece of the
     * order at/after the leg's created_at — even while that session is still open. The
     * exception means "parcel never scanned", nothing else.
     */
    /**
     * Step 5: a courier-return parcel a worker marked "received" because Traced never tracked
     * its order. Stock was NOT changed — a manager must add the item in their next Receiving
     * session, or resolve this if it won't go back into stock. MEDIUM.
     * Open-ness is ShipmentLinkService.RETURN_TO_RECEIVE_OPEN_SQL (shared with
     * listCrpReturns' awaitingReceiving); subject_key = the shipment id. A resolution only
     * counts if made at/after the marking, so undo + re-mark re-opens it.
     */
    /**
     * Step 6a: an UNTRACKED return-request item marked Arrived as sellable. Traced has no piece
     * for it and never adds stock by itself — a manager adds it in their next Receiving session
     * (or resolves this if it won't go back into stock). MEDIUM; subject = the request item.
     * The key carries the arrival time, so undo (which clears the arrival) removes it and a new
     * arrival is a new exception.
     */
    /**
     * Pick &amp; Pack S4 — an order a packer set aside in a waybill session (piece missing, damaged
     * piece, waybill damaged, other) that's still not packed and not cancelled. MEDIUM (daily
     * digest, no immediate email). Auto-resolves when the order is packed or cancelled; a manager
     * can resolve it too. Subject = the set-aside event, so setting it aside again re-opens it.
     */
    private List<Map<String, Object>> detectPackSetAside(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'pack_set_aside' AS type, 'MEDIUM' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, o.customer_name, fs.tracking_number, " +
            "       ps.reason AS set_aside_reason, u.name AS set_aside_by_name, ps.created_at AS occurred_at, " +
            "       " + PackListRules.SET_ASIDE_KEY_SQL + " AS subject_key " +
            "FROM warehouse_orders o " +
            PackListRules.LATEST_PACK_OUTCOME_LATERAL +
            "LEFT JOIN pack_sessions pss ON pss.id = ps.session_id " +
            "LEFT JOIN users u ON u.id = pss.user_id " +
            "LEFT JOIN LATERAL ( " +
            "    SELECT tracking_number FROM shipments " +
            "    WHERE order_id = o.id AND tenant_id = o.tenant_id AND shipment_leg = 'forward' " +
            // UUIDv4 is not time-ordered — order by created_at, never id (see CLAUDE.md invariant)
            "    ORDER BY created_at DESC, id DESC LIMIT 1 " +
            ") fs ON true " +
            "WHERE o.tenant_id = ? AND " + PackListRules.SET_ASIDE_OPEN_SQL,
            tid);
    }

    /**
     * Pick &amp; Pack S4 — a printed waybill (in a print batch) whose order is cancelled: the paper
     * label must not be packed or handed to the courier. MEDIUM. Resolved by a manager marking
     * the waybill discarded (resolution). One per printed shipment, latest batch shown.
     */
    private List<Map<String, Object>> detectPackCancelledAfterPrint(UUID tid) {
        return jdbc.queryForList(
            "SELECT DISTINCT ON (s.id) 'pack_cancelled_after_print' AS type, 'MEDIUM' AS severity, " +
            "       'shipment' AS subject_type, o.id AS order_id, o.number AS order_number, o.customer_name, " +
            "       s.id AS shipment_id, s.tracking_number, b.batch_no, b.created_at AS printed_at, " +
            "       COALESCE(o.cancel_requested_at, o.shopify_cancel_requested_at, b.created_at) AS occurred_at, " +
            "       " + PackListRules.CANCELLED_AFTER_PRINT_KEY_SQL + " AS subject_key " +
            "FROM pack_print_batch_items bi " +
            "JOIN pack_print_batches b ON b.id = bi.batch_id AND b.tenant_id = bi.tenant_id " +
            "JOIN shipments s ON s.id = bi.shipment_id AND s.tenant_id = bi.tenant_id " +
            "JOIN warehouse_orders o ON o.id = bi.order_id AND o.tenant_id = bi.tenant_id " +
            "WHERE bi.tenant_id = ? AND " + PackListRules.CANCELLED_AFTER_PRINT_OPEN_SQL + " " +
            // latest batch per shipment (UUIDv4 is not time-ordered — created_at, id only as tie-break)
            "ORDER BY s.id, b.created_at DESC, b.id DESC",
            tid);
    }

    private List<Map<String, Object>> detectRequestItemToReceive(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'request_item_to_receive' AS type, 'MEDIUM' AS severity, 'return_request_item' AS subject_type, " +
            "       ri.id AS request_item_id, rr.id AS request_id, rr.reference, o.id AS order_id, o.number AS order_number, " +
            "       pr.title AS product_title, v.title AS variant_title, ri.arrived_at AS occurred_at, " +
            "       " + ReturnCaseRules.REQUEST_ITEM_TO_RECEIVE_KEY_SQL + " AS subject_key " +
            "FROM return_request_items ri " +
            "JOIN return_requests rr ON rr.id = ri.request_id AND rr.tenant_id = ri.tenant_id " +
            "JOIN orders o ON o.id = rr.order_id AND o.tenant_id = rr.tenant_id " +
            "JOIN variants v ON v.id = ri.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE ri.tenant_id = ? AND " + ReturnCaseRules.REQUEST_ITEM_TO_RECEIVE_OPEN_SQL,
            tid);
    }

    private List<Map<String, Object>> detectReturnToReceive(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'return_to_receive' AS type, 'MEDIUM' AS severity, 'shipment' AS subject_type, " +
            "       s.id AS shipment_id, s.tracking_number, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       s.raw #>> '{returnSpecs,packageDetails,description}' AS bosta_description, " +
            "       u.name AS marked_by_name, s.return_intake_session_id AS intake_session_id, " +
            "       s.return_intake_completed_at AS occurred_at, " +
            "       s.id::text AS subject_key, NULL::uuid AS unit_intake_id, " +
            "       NULL::text AS product_title, NULL::text AS variant_title " +
            "FROM shipments s " +
            "JOIN orders o ON o.id = s.order_id AND o.tenant_id = s.tenant_id " +
            "LEFT JOIN users u ON u.id = s.return_intake_by " +
            "WHERE s.tenant_id = ? AND " + ReturnCaseRules.RETURN_TO_RECEIVE_OPEN_SQL +
            // Issue 1 (V154): one per untracked unit marked Arrived · sellable in Scan returns.
            "UNION ALL " +
            "SELECT 'return_to_receive', 'MEDIUM', 'untracked_unit', " +
            "       s.id, s.tracking_number, o.id, o.number, NULL::text, " +
            "       mu.name, u.return_session_id, u.created_at, " +
            "       " + ReturnCaseRules.UNIT_TO_RECEIVE_KEY_SQL + ", u.id, " +
            "       COALESCE(pr.title, oi.raw->>'title'), v.title " +
            "FROM untracked_unit_intakes u " +
            "JOIN shipments s ON s.id = u.shipment_id AND s.tenant_id = u.tenant_id " +
            "JOIN orders o ON o.id = u.order_id AND o.tenant_id = u.tenant_id " +
            "JOIN order_items oi ON oi.id = u.order_item_id " +
            "LEFT JOIN variants v ON v.id = oi.variant_id " +
            "LEFT JOIN products pr ON pr.id = v.product_id " +
            "LEFT JOIN users mu ON mu.id = u.actor_user_id " +
            "WHERE u.tenant_id = ? AND " + ReturnCaseRules.UNIT_TO_RECEIVE_OPEN_SQL,
            tid, tid);
    }

    /**
     * Step 4c-3 — the Bosta return pickup for an approved return request needs a person:
     * 'failed' (not booked — fix and retry), 'failed_ambiguous' (may or may not be in Bosta —
     * check there) or 'needs_review' (booked, but Bosta's details differ). HIGH. The subject
     * key carries the attempt time, so a new failure after a retry is a new exception even if
     * the previous one was resolved.
     */
    private List<Map<String, Object>> detectPickupBookingProblem(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'pickup_booking_problem' AS type, 'HIGH' AS severity, 'return_request' AS subject_type, " +
            "       rr.id AS request_id, rr.reference, rr.booking_status, rr.bosta_tracking_number AS tracking_number, " +
            "       rr.type AS request_type, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       COALESCE(rr.booking_attempted_at, rr.decided_at) AS occurred_at, " +
            "       " + ReturnCaseRules.BOOKING_PROBLEM_KEY_SQL + " AS subject_key " +
            "FROM return_requests rr " +
            "JOIN orders o ON o.id = rr.order_id AND o.tenant_id = rr.tenant_id " +
            "WHERE rr.tenant_id = ? AND " + ReturnCaseRules.BOOKING_PROBLEM_SQL +
            "  AND " + ReturnCaseRules.notResolved("pickup_booking_problem", ReturnCaseRules.BOOKING_PROBLEM_KEY_SQL, "rr.tenant_id"),
            tid);
    }

    /**
     * Step 4d-1 — a courier-return leg (probably booked by hand in Bosta) that no request holds
     * and whose tracking number no request booked, while TWO OR MORE requests on its order are
     * candidates under {@link com.traceability.portal.ReturnRequestLifecycle#linkCandidateSql}.
     * Traced never guesses: the merchant links it (POST /return-requests/{id}/link-leg), which
     * takes the leg out of this list. MEDIUM; subject = the leg.
     */
    private List<Map<String, Object>> detectReturnLinkAmbiguous(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'return_link_ambiguous' AS type, 'MEDIUM' AS severity, 'shipment' AS subject_type, " +
            "       s.id AS shipment_id, s.tracking_number, o.id AS order_id, o.number AS order_number, " +
            "       c.refs AS candidate_references, c.first_id AS request_id, " +
            "       s.created_at AS occurred_at, " + ReturnCaseRules.LINK_AMBIGUOUS_KEY_SQL + " AS subject_key " +
            "FROM shipments s " +
            "JOIN orders o ON o.id = s.order_id AND o.tenant_id = s.tenant_id " +
            ReturnCaseRules.linkCandidatesLateral("c") +
            "WHERE s.tenant_id = ? AND " + ReturnCaseRules.LINK_AMBIGUOUS_SQL +
            "  AND " + ReturnCaseRules.notResolved("return_link_ambiguous", ReturnCaseRules.LINK_AMBIGUOUS_KEY_SQL, "s.tenant_id"),
            tid);
    }

    /**
     * Step 4d-2 — a return request waiting for its refund longer than
     * tenants.refund_pending_window_days (predicate shared with the Requests list badge:
     * ReturnRequestLifecycle.REFUND_OVERDUE_SQL). HIGH. Ends when the request leaves
     * refund_pending, or when resolved with a note.
     */
    private List<Map<String, Object>> detectRefundPendingOverdue(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'refund_pending_overdue' AS type, 'HIGH' AS severity, 'return_request' AS subject_type, " +
            "       rr.id AS request_id, rr.reference, o.id AS order_id, o.number AS order_number, " +
            "       floor(extract(epoch FROM now() - rr.refund_pending_at) / 86400)::int AS days, " +
            "       rr.refund_pending_at AS occurred_at, " +
            "       " + ReturnCaseRules.REFUND_OVERDUE_KEY_SQL + " AS subject_key " +
            "FROM return_requests rr " +
            "JOIN orders o  ON o.id = rr.order_id AND o.tenant_id = rr.tenant_id " +
            "JOIN tenants t ON t.id = rr.tenant_id " +
            "WHERE rr.tenant_id = ? AND " + ReturnCaseRules.REFUND_OVERDUE_SQL +
            "  AND " + ReturnCaseRules.notResolved("refund_pending_overdue", ReturnCaseRules.REFUND_OVERDUE_KEY_SQL, "rr.tenant_id"),
            tid);
    }

    /**
     * Step 4d-2 — an approved / courier-booked return request whose items still haven't all
     * arrived tenants.return_arrival_window_days after the booking (or the approval when no
     * courier was booked) — ReturnRequestLifecycle.ITEMS_OVERDUE_SQL. MEDIUM. Ends when the
     * items arrive, the rest is marked not coming, the request is closed, or resolved with a note.
     */
    private List<Map<String, Object>> detectReturnItemsOverdue(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'return_items_overdue' AS type, 'MEDIUM' AS severity, 'return_request' AS subject_type, " +
            "       rr.id AS request_id, rr.reference, o.id AS order_id, o.number AS order_number, " +
            "       (SELECT COUNT(*) FROM return_request_items i WHERE i.request_id = rr.id " +
            "          AND i.tenant_id = rr.tenant_id AND i.item_status = 'awaiting') AS awaiting, " +
            "       " + ReturnCaseRules.ITEMS_OVERDUE_ANCHOR_SQL + " AS occurred_at, " +
            "       " + ReturnCaseRules.ITEMS_OVERDUE_KEY_SQL + " AS subject_key " +
            "FROM return_requests rr " +
            "JOIN orders o  ON o.id = rr.order_id AND o.tenant_id = rr.tenant_id " +
            "JOIN tenants t ON t.id = rr.tenant_id " +
            "WHERE rr.tenant_id = ? AND " + ReturnCaseRules.ITEMS_OVERDUE_SQL +
            "  AND " + ReturnCaseRules.notResolved("return_items_overdue", ReturnCaseRules.ITEMS_OVERDUE_KEY_SQL, "rr.tenant_id"),
            tid);
    }

    private List<Map<String, Object>> detectReturnLegUnscanned(UUID tid, int windowDays) {
        return jdbc.queryForList(
            "SELECT 'return_leg_unscanned' AS type, 'HIGH' AS severity, 'shipment' AS subject_type, " +
            "       s.id AS shipment_id, s.tracking_number, s.provider::text AS leg_provider, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       x.entered_returned_at AS occurred_at, " +
            "       " + ReturnCaseRules.RETURN_LEG_UNSCANNED_KEY_SQL + " AS subject_key " +
            "FROM shipments s " +
            "JOIN orders o ON o.id = s.order_id AND o.tenant_id = s.tenant_id " +
            "CROSS JOIN LATERAL (SELECT " + ReturnCaseRules.RETURN_LEG_ENTERED_RETURNED_AT_SQL +
            "    AS entered_returned_at) x " +
            "WHERE s.tenant_id = ? " +
            "  AND " + ReturnCaseRules.returnLegUnscannedSql("x.entered_returned_at", "?") +
            "  AND " + ReturnCaseRules.notResolved("return_leg_unscanned", ReturnCaseRules.RETURN_LEG_UNSCANNED_KEY_SQL, "s.tenant_id"),
            tid, windowDays);
    }

    /**
     * FR-13.x — a void or hold-enter Shopify decrement that definitively failed. This is NOT
     * a loss and NOT a courier/loss-driven exception — it means the piece's Traced status
     * (voided / on_hold) and Shopify's on_hand have DIVERGED, which is a live sellable-count
     * integrity problem (Shopify may still be selling a piece Traced has already pulled from
     * the floor, or vice versa). CRITICAL for the same reason 'lost' is CRITICAL.
     *
     * Scope: only 'failed' rows — 'pending'/'applied'/'skipped' are not exceptions. 'skipped'
     * in particular is the CORRECT outcome for a void whose receiving increment never applied
     * (see PieceAdjustService.voidPiece() / ShopifyInventoryService.processVoidCorrection()) —
     * it must never surface here.
     *
     * trigger_id is the piece_id directly for void_correction, but "pieceId:holdEventId" for
     * hold_enter (see ShopifyInventoryService.processHoldEnter()) — split_part extracts the
     * piece_id for the join either way.
     *
     * No auto-repush here (deferred) — visibility + the existing generic resolve() flow only.
     * A manager fixes the divergence out-of-band (or via
     * ShopifyInventoryService.repushFailedVoidOrHold(), Phase 2's manual repush action) then
     * resolves this exception the same way as every other detector.
     */
    private List<Map<String, Object>> detectVoidHoldSyncFailed(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'void_hold_sync_failed' AS type, 'CRITICAL' AS severity, 'piece' AS subject_type, " +
            "       sia.trigger_type, sia.trigger_id, sia.error, " +
            "       p.id AS piece_id, p.barcode, p.status::text AS live_status, " +
            "       sia.created_at AS occurred_at, " +
            "       'void_hold_sync_failed:' || sia.trigger_type || ':' || sia.trigger_id AS subject_key, " +
            "       sia.status AS claim_status, sia.skip_reason " +
            "FROM shopify_inventory_adjustments sia " +
            "LEFT JOIN pieces p ON p.id = split_part(sia.trigger_id, ':', 1) " +
            "    AND p.tenant_id = sia.tenant_id " +
            "WHERE sia.tenant_id = ? " +
            // Part B: a failure on a variant deleted in Shopify raises shopify_variant_deleted instead.
            "  AND " + IncrementRecoveryRules.NOT_VARIANT_DELETED_SQL + " " +
            // exchange_dispatch, and piece claims made before piece sync (legacy): any failure.
            "  AND ((sia.trigger_type = 'exchange_dispatch' AND (sia.status IN ('failed', 'failed_ambiguous') " +
            // Part D P2: a −1 not sent because the item's level at the Traced location is inactive / missing.
            "        OR (sia.status = 'skipped' AND sia.skip_reason = '" + com.traceability.integrations.shopify.ShopifyMainLevelInactiveException.REASON + "'))) " +
            "    OR (sia.trigger_type IN ('void_correction', 'hold_enter') AND sia.status = 'failed' " +
            "        AND NOT (" + PieceShopifyRules.LIVE_SQL + ")) " +
            // Piece sync (2026-10-10, D7): no confirmed answer, definite failures with no attempts left,
            // or a skip nobody can resolve without looking at Shopify.
            "    OR (sia.trigger_type IN " + PieceShopifyRules.PIECE_TRIGGERS_SQL + " AND " + PieceShopifyRules.LIVE_SQL +
            "        AND (sia.status = 'failed_ambiguous' " +
            "          OR (sia.status = 'failed' AND sia.attempt_count >= " + PieceShopifyRules.MAX_ATTEMPTS + ") " +
            "          OR (sia.status = 'skipped' AND sia.skip_reason IN " + PieceShopifyRules.NEEDS_CHECK_SQL + ") " +
            // Part D P2: nothing sent — the item has no active level at the Traced location (a decrement / move
            // skipped; a +1 still inactive after its activation, re-sent by the sweep meanwhile).
            "          OR (sia.status = 'skipped' AND sia.skip_reason = '" + com.traceability.integrations.shopify.ShopifyMainLevelInactiveException.REASON + "') " +
            "          OR (sia.status = 'failed' AND sia.error LIKE '" + com.traceability.integrations.shopify.ShopifyMainLevelInactiveException.REASON + ":%')))) " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = sia.tenant_id " +
            "        AND er.exception_type = 'void_hold_sync_failed' " +
            "        AND er.subject_key = 'void_hold_sync_failed:' || sia.trigger_type || ':' || sia.trigger_id) " +
            // Issue 2: a transfer's send-time decrement (TransferShopifySync) that failed definitively
            // with no attempts left, or got no confirmed answer — Traced and Shopify may have diverged.
            "UNION ALL " +
            "SELECT 'void_hold_sync_failed', 'CRITICAL', 'transfer', 'transfer_out', y.transfer_id::text, y.error, " +
            "       NULL, NULL, y.status, y.created_at, " +
            // V245: a bazar top-up batch's claim has its own key (a first send's key is unchanged).
            "       'void_hold_sync_failed:transfer_out:' || y.transfer_id || COALESCE(':batch:' || y.batch_id, '') " +
            "       || CASE WHEN y.kind = 'catch_up' THEN ':catch_up:' || y.id ELSE '' END, y.status, NULL " +
            "FROM transfer_shopify_syncs y " +
            "WHERE y.tenant_id = ? " +
            "  AND (y.status = 'failed_ambiguous' OR (y.status = 'failed' AND y.attempt_count >= " + TransferShopifySync.MAX_ATTEMPTS + ") " +
            "       OR (y.status = 'skipped' AND y.reason = '" + com.traceability.integrations.shopify.ShopifyMainLevelInactiveException.REASON + "') " +
            // 2026-12-11 "send what it can": the rest was sent, but items hidden at the Traced location were left out —
            // Shopify still counts them there, so a person fixes them by hand.
            "       OR (y.status = 'pushed' AND COALESCE(y.payload->'excluded', '[]'::jsonb) @> " +
            "           '[{\"reason\": \"" + com.traceability.integrations.shopify.ShopifyMainLevelInactiveException.REASON + "\"}]'::jsonb)) " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = y.tenant_id " +
            "        AND er.exception_type = 'void_hold_sync_failed' " +
            "        AND er.subject_key = 'void_hold_sync_failed:transfer_out:' || y.transfer_id || COALESCE(':batch:' || y.batch_id, '') " +
            "            || CASE WHEN y.kind = 'catch_up' THEN ':catch_up:' || y.id ELSE '' END) " +
            // Kashier S7b: a plan hold's Shopify decrement (PlanHoldShopifySync) that got no confirmed answer, failed
            // definitively with no attempts left, or sent nothing because a level at the Traced location is inactive.
            "UNION ALL " +
            "SELECT 'void_hold_sync_failed', 'CRITICAL', 'plan_hold', 'plan_hold', y.keep_run_id::text, y.error, " +
            "       NULL, NULL, y.status, y.created_at, " +
            "       'void_hold_sync_failed:plan_hold:' || y.keep_run_id, y.status, y.reason " +
            "FROM plan_hold_shopify_syncs y " +
            "WHERE y.tenant_id = ? " +
            "  AND (y.status = 'failed_ambiguous' OR (y.status = 'failed' AND y.attempt_count >= " + PlanHoldShopifySync.MAX_ATTEMPTS + ") " +
            "       OR (y.status = 'skipped' AND y.reason = '" + com.traceability.integrations.shopify.ShopifyMainLevelInactiveException.REASON + "')) " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = y.tenant_id " +
            "        AND er.exception_type = 'void_hold_sync_failed' " +
            "        AND er.subject_key = 'void_hold_sync_failed:plan_hold:' || y.keep_run_id) " +
            // Part D P2 (2026-11-08): a stock-take write-off push / a Main reconcile Part 1 decrement that sent
            // NOTHING because an item has no active level at the Traced location (a write there would land on a
            // hidden level). A person re-activates the item at the location, then re-pushes / the next run sends.
            "UNION ALL " +
            "SELECT 'void_hold_sync_failed', 'CRITICAL', 'stock_take', 'stock_take_write_off', y.session_id::text, y.error, " +
            "       NULL, NULL, y.status, y.created_at, " +
            "       'void_hold_sync_failed:stock_take_write_off:' || y.session_id, y.status, '" + com.traceability.integrations.shopify.ShopifyMainLevelInactiveException.REASON + "' " +
            "FROM stock_take_shopify_syncs y " +
            "WHERE y.tenant_id = ? AND y.status = 'failed' AND y.error LIKE '" + com.traceability.integrations.shopify.ShopifyMainLevelInactiveException.REASON + ":%' " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = y.tenant_id " +
            "        AND er.exception_type = 'void_hold_sync_failed' " +
            "        AND er.subject_key = 'void_hold_sync_failed:stock_take_write_off:' || y.session_id) " +
            "UNION ALL " +
            "SELECT 'void_hold_sync_failed', 'CRITICAL', 'main_reconcile', 'main_reconcile_part1', c.id::text, c.error, " +
            "       NULL, NULL, c.status, c.created_at, " +
            "       'void_hold_sync_failed:main_reconcile_part1:' || c.id, c.status, '" + com.traceability.integrations.shopify.ShopifyMainLevelInactiveException.REASON + "' " +
            "FROM main_reconcile_part1_claims c " +
            "WHERE c.tenant_id = ? AND c.status = 'failed' AND c.error LIKE '" + com.traceability.integrations.shopify.ShopifyMainLevelInactiveException.REASON + ":%' " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = c.tenant_id " +
            "        AND er.exception_type = 'void_hold_sync_failed' " +
            "        AND er.subject_key = 'void_hold_sync_failed:main_reconcile_part1:' || c.id) " +
            "ORDER BY occurred_at ASC",
            tid, tid, tid, tid, tid);
    }

    /**
     * inventory_increment_sync_failed (HIGH) — at most one row per tenant per kind, predicates from
     * IncrementRecoveryRules (never re-derived here):
     *   setup   — failed live increment claims are blocked by a setup problem (missing scope / Traced
     *             location not linked / no store): names the fix and the count of blocked updates.
     *             Gone once the problem is fixed and the retries clear the failed claims.
     *   gave_up — retries exhausted, or an ambiguous send past the 20 h identical-resend window.
     *   legacy  — the backlog that failed before automatic recovery existed: never retried, not
     *             repushable; reconciled by hand and cleared only by resolving this exception.
     * subject_key carries the newest claim id, so a dismissed row returns when a NEW failure appears.
     */
    /**
     * restocked_twice (HIGH, 2026-10-08) — the late case of the restock double-count guard: Traced
     * already sent +1 for returned units of an order + variant, and Shopify then restocked the same units
     * again — a refund restock (orders/updated) or, since S1b (V212), a return's RESTOCKED disposition
     * (the returns mirror). Read-only — Traced never decrements for this; a manager lowers the quantity
     * in Shopify and resolves.
     * Per (order, variant): pushed = Traced restock claims 'applied' + units of finalized Receiving lines
     * linked to the order whose receiving claim applied (V212, minus the units the Receiving guard left to
     * Shopify); offset = 'skipped_shopify_restocked' claims + those left units; shopify =
     * ShopifyInventoryService.shopifyRestockedAtMainSql (GREATEST of refund restocks and dispositions, Main
     * only). Double-counted units = LEAST(pushed, shopify − offset) when > 0. The qty is in the subject key,
     * so a resolved row comes back only if more units get double-counted.
     */
    private List<Map<String, Object>> detectRestockedTwice(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'restocked_twice' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, v.id AS variant_id, v.sku, " +
            "       pr.title AS product_title, v.title AS variant_title, x.qty, a.occurred_at, " +
            "       'restocked_twice:' || o.id || ':' || v.id || ':' || x.qty AS subject_key " +
            "FROM (SELECT u.source_order_id, u.variant_id, SUM(u.pushed)::bigint AS pushed, SUM(u.offset_units)::bigint AS offset_units, " +
            "             MAX(u.occurred_at) AS occurred_at " +
            "      FROM (SELECT sia.source_order_id, sia.variant_id, " +
            "                   COUNT(*) FILTER (WHERE sia.status = 'applied') AS pushed, " +
            "                   COUNT(*) FILTER (WHERE sia.status = 'skipped_shopify_restocked') AS offset_units, " +
            "                   MAX(sia.applied_at) AS occurred_at " +
            "            FROM shopify_inventory_adjustments sia " +
            "            WHERE sia.tenant_id = ? AND sia.trigger_type IN ('return_inspection', 'damaged_restore_increment') " +
            "              AND sia.source_order_id IS NOT NULL " +
            "            GROUP BY sia.source_order_id, sia.variant_id " +
            // S1b (V212): returned units added through Receiving, linked to their order.
            "            UNION ALL " +
            "            SELECT rl.return_order_id, rl.variant_id, " +
            "                   COALESCE(SUM(rl.quantity - rl.shopify_restocked_units) FILTER (WHERE c.status = 'applied'), 0), " +
            "                   SUM(rl.shopify_restocked_units), MAX(c.applied_at) " +
            "            FROM receipt_lines rl " +
            "            JOIN receipts r ON r.id = rl.receipt_id AND r.tenant_id = rl.tenant_id AND r.status = 'finalized' " +
            "            JOIN locations l ON l.id = r.location_id AND l.tenant_id = r.tenant_id AND l.is_fulfillment " +
            "            LEFT JOIN shopify_inventory_adjustments c ON c.tenant_id = rl.tenant_id " +
            "                 AND c.trigger_type = 'receiving_session' AND c.trigger_id = r.id::text " +
            "                 AND c.variant_id = rl.variant_id AND c.location_id = r.location_id " +
            "            WHERE rl.tenant_id = ? AND rl.return_order_id IS NOT NULL " +
            "            GROUP BY rl.return_order_id, rl.variant_id) u " +
            "      GROUP BY u.source_order_id, u.variant_id " +
            "      HAVING SUM(u.pushed) > 0) a " +
            "JOIN warehouse_orders o   ON o.id = a.source_order_id AND o.tenant_id = ? " +
            "JOIN variants v ON v.id = a.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "CROSS JOIN LATERAL (SELECT LEAST(a.pushed, " +
            "    " + ShopifyInventoryService.shopifyRestockedAtMainSql("o") + " - a.offset_units) AS qty) x " +
            "WHERE x.qty > 0 " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = o.tenant_id AND er.exception_type = 'restocked_twice' " +
            "        AND er.subject_key = 'restocked_twice:' || o.id || ':' || v.id || ':' || x.qty) " +
            "ORDER BY a.occurred_at ASC",
            tid, tid, tid);
    }

    /**
     * shopify_exchange_short (MEDIUM, S3b, condition-only) — one per variant: the live Shopify-native exchange shadows'
     * unallocated demand that available stock can't cover (ShopifyShadowOrders.shortages — oldest approval covered
     * first, so the newest shadows are named). Clears itself when stock covers them.
     */
    private List<Map<String, Object>> detectShopifyExchangeShort(UUID tid) {
        Map<UUID, ShopifyShadowOrders.VariantShort> shorts = ShopifyShadowOrders.shortages(jdbc);
        List<Map<String, Object>> out = new ArrayList<>();
        for (ShopifyShadowOrders.VariantShort vs : shorts.values()) {
            List<Map<String, Object>> v = jdbc.queryForList(
                "SELECT 'shopify_exchange_short' AS type, 'MEDIUM' AS severity, 'variant' AS subject_type, " +
                "       v.id AS variant_id, v.sku, v.title AS variant_title, pr.title AS product_title FROM variants v " +
                "JOIN products pr ON pr.id = v.product_id WHERE v.id = ? AND v.tenant_id = ?", vs.variantId(), tid);
            if (v.isEmpty()) continue;
            Map<String, Object> m = new LinkedHashMap<>(v.get(0));
            m.put("short_by", vs.shortBy());
            m.put("shadow_numbers", String.join(", ", vs.shadows().stream()
                .map(x -> x.number() + " (" + x.shortBy() + ")").toList()));
            m.put("shadow_order_ids", vs.shadows().stream().map(ShopifyShadowOrders.ShadowShort::orderId).toList());
            m.put("subject_key", "shopify_exchange_short:" + vs.variantId());
            out.add(m);
        }
        return out;
    }

    /**
     * shopify_exchange_shipped_in_shopify (MEDIUM, S3b) — a shadow line Shopify fulfilled itself (its exchange
     * fulfillment order CLOSED) while Traced never sent the piece (no allocation on the line left custody) and an
     * available piece of the variant is still on Traced's shelf. The reservation already ended (ShopifyShadowOrders).
     * order_id = the ORIGINAL order (shadows are never in Orders); the shipped quantity is in the key.
     */
    private List<Map<String, Object>> detectShopifyExchangeShippedInShopify(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'shopify_exchange_shipped_in_shopify' AS type, 'MEDIUM' AS severity, 'order' AS subject_type, " +
            "       s.original_order_id AS order_id, oo.number AS order_number, so.number AS shadow_number, " +
            "       s.order_id AS shadow_order_id, v.id AS variant_id, v.sku, v.title AS variant_title, " +
            "       pr.title AS product_title, sl.shipped_in_shopify AS shipped, sl.updated_at AS occurred_at, " +
            "       'shopify_exchange_shipped_in_shopify:' || sl.id || ':' || sl.shipped_in_shopify AS subject_key " +
            "FROM shopify_exchange_shadow_lines sl " +
            "JOIN shopify_exchange_shadows s ON s.id = sl.shadow_id AND s.tenant_id = sl.tenant_id " +
            "JOIN warehouse_orders so ON so.id = s.order_id AND so.tenant_id = s.tenant_id " +
            "JOIN merchant_orders oo ON oo.id = s.original_order_id AND oo.tenant_id = s.tenant_id " +
            "JOIN variants v ON v.id = sl.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE sl.tenant_id = ? AND sl.shipped_in_shopify > 0 AND sl.live_quantity = 0 " +
            "  AND sl.stop_reason = 'shipped_in_shopify' " +
            // S3c: Traced scanned / packed this line itself (or shipped it) — Shopify fulfilling it is the normal end.
            "  AND NOT EXISTS (SELECT 1 FROM allocations a " +
            "                  WHERE a.order_item_id = sl.order_item_id AND a.tenant_id = sl.tenant_id " +
            "                    AND a.status IN ('active', 'packed')) " +
            "  AND EXISTS (SELECT 1 FROM pieces p WHERE p.tenant_id = sl.tenant_id AND p.variant_id = sl.variant_id " +
            "              AND p.status = 'available'::piece_status) " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = sl.tenant_id " +
            "      AND er.exception_type = 'shopify_exchange_shipped_in_shopify' " +
            "      AND er.subject_key = 'shopify_exchange_shipped_in_shopify:' || sl.id || ':' || sl.shipped_in_shopify) " +
            "ORDER BY sl.updated_at", tid);
    }

    /** S3d safety net: a live shadow held more than this many days for a reason Traced can't explain. */
    static final int STILL_WAITING_DAYS = 7;

    /**
     * shopify_exchange_still_waiting (MEDIUM, S3d, condition-only) — a live Shopify-native exchange shadow approved more
     * than {@link #STILL_WAITING_DAYS} days ago and still held for a reason Traced can't explain
     * ({@link ShopifyShadowOrders#unexplainedHoldSql} — #1009: e.g. its fulfillment order is at a location Traced can't
     * read). Clears when Shopify's state explains it again or an owner / manager releases the reservation.
     */
    private List<Map<String, Object>> detectShopifyExchangeStillWaiting(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'shopify_exchange_still_waiting' AS type, 'MEDIUM' AS severity, 'order' AS subject_type, " +
            "       s.original_order_id AS order_id, oo.number AS order_number, so.number AS shadow_number, " +
            "       s.order_id AS shadow_order_id, s.approved_at AS occurred_at, " +
            "       'shopify_exchange_still_waiting:' || s.order_id AS subject_key " +
            "FROM shopify_exchange_shadows s " +
            "JOIN warehouse_orders so ON so.id = s.order_id AND so.tenant_id = s.tenant_id " +
            "JOIN merchant_orders oo ON oo.id = s.original_order_id AND oo.tenant_id = s.tenant_id " +
            "WHERE s.tenant_id = ? AND s.state = 'live' AND s.approved_at < now() - make_interval(days => " + STILL_WAITING_DAYS + ") " +
            "  AND so.status::text IN " + ShopifyShadowOrders.LIVE_STATUSES_SQL + " " +
            "  AND " + ShopifyShadowOrders.unexplainedHoldSql("so") + " " +
            "ORDER BY s.approved_at", tid);
    }

    private int returnOpenAfterIntakeDays = 7;

    /** shopify_return_open_after_intake: the item reached Traced more than this many days ago (S4, default 7). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReturnOpenAfterIntakeDays(
            @org.springframework.beans.factory.annotation.Value("${traced.shopify-returns.open-after-intake-days:7}") int d) {
        this.returnOpenAfterIntakeDays = d;
    }

    /**
     * shopify_return_open_after_intake (LOW, S4, condition-only) — Scan returns took in an item of a Shopify return
     * more than {@link #returnOpenAfterIntakeDays} days ago and Shopify still holds the return open with that unit not
     * processed. Clears when Shopify processes the received units or closes the return (or it ends — then the MEDIUM
     * below takes over). One per return; order_id = the return's order.
     */
    private List<Map<String, Object>> detectShopifyReturnOpenAfterIntake(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'shopify_return_open_after_intake' AS type, 'LOW' AS severity, 'shopify_return' AS subject_type, " +
            "       r.order_id, mo.number AS order_number, r.name AS return_name, r.id AS shopify_return_id, " +
            "       (SELECT min(i.received_at) FROM shopify_return_intakes i WHERE i.return_id = r.id AND i.tenant_id = r.tenant_id) AS occurred_at, " +
            "       'shopify_return_open_after_intake:' || r.id AS subject_key " +
            "FROM shopify_returns r JOIN merchant_orders mo ON mo.id = r.order_id AND mo.tenant_id = r.tenant_id " +
            "WHERE r.tenant_id = ? AND r.status = 'OPEN' " +
            "  AND NOT " + com.traceability.portal.ShopifyReturnSyncRules.tracedCreatedSql("r") + " " +
            "  AND EXISTS (SELECT 1 FROM shopify_return_lines l " +
            "              WHERE l.return_id = r.id AND l.tenant_id = r.tenant_id " +
            "                AND l.processed_quantity < (SELECT COUNT(*) FROM shopify_return_intakes i " +
            "                    WHERE i.return_line_id = l.id AND i.tenant_id = l.tenant_id " +
            "                      AND i.received_at < now() - make_interval(days => ?))) " +
            "ORDER BY occurred_at", tid, returnOpenAfterIntakeDays);
    }

    /**
     * shopify_return_ended_after_intake (MEDIUM, S4) — Shopify declined or cancelled a return after Scan returns took
     * in its item (an intake exists only while the return was live, so any intake on a dead return came first). Traced
     * moves nothing: a manager decides what happens to the piece(s), then resolves. One per return.
     */
    /**
     * shopify_return_sync_check (LOW, S5a, condition-only) — a Traced request's Shopify return needs a person: the create
     * got no confirmed answer, failed every attempt, or reads differently in Shopify (or Shopify ended it); a later step
     * (process / remove / cancel / close) wasn't confirmed or was refused; or an arrival was undone after Shopify had
     * processed it ("out of step" — Traced never undoes it in Shopify). Cleared from the drawer. One per request.
     */
    private List<Map<String, Object>> detectShopifyReturnSyncCheck(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'shopify_return_sync_check' AS type, 'LOW' AS severity, 'return_request' AS subject_type, " +
            "       rr.id AS request_id, rr.reference, rr.order_id, mo.number AS order_number, rr.shopify_return_name AS return_name, " +
            // R4: a held exchange's step in Shopify needs a person (fulfil at dispatch / hold / undo).
            "       CASE WHEN EXISTS (SELECT 1 FROM shopify_exchange_holds xh WHERE xh.tenant_id = rr.tenant_id " +
            "                  AND xh.request_id = rr.id AND xh.state = 'fulfil_failed') THEN 'exchange_fulfil_failed' " +
            "            WHEN EXISTS (SELECT 1 FROM shopify_exchange_holds xh WHERE xh.tenant_id = rr.tenant_id " +
            "                  AND xh.request_id = rr.id AND xh.state = 'undo_failed') THEN 'exchange_undo_failed' " +
            "            WHEN EXISTS (SELECT 1 FROM shopify_exchange_holds xh WHERE xh.tenant_id = rr.tenant_id " +
            "                  AND xh.request_id = rr.id AND xh.state = 'hold_failed') THEN 'exchange_hold_failed' " +
            "            WHEN rr.shopify_sync_status = 'failed_ambiguous' THEN 'create_unconfirmed' " +
            "            WHEN rr.shopify_sync_status = 'failed' THEN 'create_failed' " +
            "            WHEN rr.shopify_sync_status = 'needs_review' THEN 'needs_review' " +
            "            WHEN EXISTS (SELECT 1 FROM shopify_return_actions a JOIN return_request_items i ON i.id = a.request_item_id " +
            "                  AND i.tenant_id = a.tenant_id WHERE a.tenant_id = rr.tenant_id AND a.request_id = rr.id " +
            "                  AND a.action = 'process' AND a.status = 'applied' " +
            "                  AND NOT (i.item_status = 'done' AND i.arrived_at IS NOT NULL)) THEN 'out_of_step' " +
            "            WHEN EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = rr.tenant_id " +
            "                  AND a.request_id = rr.id AND " + com.traceability.portal.ShopifyReturnSyncService.VOIDED_AFTER_RECORDED_SQL +
            "                 ) THEN 'refund_voided' " +
            "            ELSE 'step_unconfirmed' END AS check_reason, " +
            "       COALESCE(rr.shopify_sync_attempted_at, rr.decided_at) AS occurred_at, " +
            "       'shopify_return_sync_check:' || rr.id AS subject_key " +
            "FROM return_requests rr " +
            "LEFT JOIN merchant_orders mo ON mo.id = rr.order_id AND mo.tenant_id = rr.tenant_id " +
            "WHERE rr.tenant_id = ? AND rr.shopify_sync_status IS NOT NULL " +
            "  AND (rr.shopify_sync_status IN ('failed_ambiguous', 'needs_review') " +
            "       OR EXISTS (SELECT 1 FROM shopify_exchange_holds xh WHERE xh.tenant_id = rr.tenant_id " +
            "              AND xh.request_id = rr.id AND xh.state IN ('fulfil_failed', 'undo_failed', 'hold_failed')) " +
            "       OR (rr.shopify_sync_status = 'failed' AND rr.shopify_sync_attempts >= ?) " +
            "       OR EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = rr.tenant_id AND a.request_id = rr.id " +
            "              AND (a.status IN ('failed_ambiguous', 'needs_review') OR (a.status = 'failed' AND a.attempts >= ?))) " +
            "       OR EXISTS (SELECT 1 FROM shopify_return_actions a JOIN return_request_items i ON i.id = a.request_item_id " +
            "              AND i.tenant_id = a.tenant_id WHERE a.tenant_id = rr.tenant_id AND a.request_id = rr.id " +
            "              AND a.action = 'process' AND a.status = 'applied' " +
            "              AND NOT (i.item_status = 'done' AND i.arrived_at IS NOT NULL)) " +
            // R3: a refund recorded in Shopify, voided in Traced afterwards — Traced never reverses it in Shopify.
            "       OR EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = rr.tenant_id AND a.request_id = rr.id " +
            "              AND " + com.traceability.portal.ShopifyReturnSyncService.VOIDED_AFTER_RECORDED_SQL + ")) " +
            "ORDER BY occurred_at", tid, com.traceability.portal.ShopifyReturnSyncRules.MAX_ATTEMPTS,
            com.traceability.portal.ShopifyReturnSyncRules.MAX_ATTEMPTS);
    }

    private List<Map<String, Object>> detectShopifyReturnEndedAfterIntake(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'shopify_return_ended_after_intake' AS type, 'MEDIUM' AS severity, 'shopify_return' AS subject_type, " +
            "       r.order_id, mo.number AS order_number, r.name AS return_name, r.id AS shopify_return_id, r.status AS return_status, " +
            "       (SELECT string_agg(p.barcode, ', ' ORDER BY p.barcode) FROM shopify_return_intakes i " +
            "          JOIN pieces p ON p.id = i.piece_id WHERE i.return_id = r.id AND i.tenant_id = r.tenant_id) AS barcodes, " +
            "       COALESCE(r.cancelled_seen_at, r.updated_at) AS occurred_at, " +
            "       'shopify_return_ended_after_intake:' || r.id AS subject_key " +
            "FROM shopify_returns r JOIN merchant_orders mo ON mo.id = r.order_id AND mo.tenant_id = r.tenant_id " +
            "WHERE r.tenant_id = ? AND r.status IN ('DECLINED', 'CANCELED') " +
            "  AND NOT " + com.traceability.portal.ShopifyReturnSyncRules.tracedCreatedSql("r") + " " +
            "  AND EXISTS (SELECT 1 FROM shopify_return_intakes i WHERE i.return_id = r.id AND i.tenant_id = r.tenant_id) " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = r.tenant_id " +
            "      AND er.exception_type = 'shopify_return_ended_after_intake' " +
            "      AND er.subject_key = 'shopify_return_ended_after_intake:' || r.id) " +
            "ORDER BY occurred_at", tid);
    }

    private List<Map<String, Object>> detectIncrementSyncFailed(UUID tid) {
        List<Map<String, Object>> out = new ArrayList<>();
        IncrementRecoveryRules.SetupProblem problem = IncrementRecoveryRules.setupProblem(jdbc, tid);

        if (problem != null) {
            out.addAll(incrementRow(tid, "setup", IncrementRecoveryRules.FAILED_LIVE_SQL, problem.name()));
        }
        out.addAll(incrementRow(tid, "gave_up", IncrementRecoveryRules.GAVE_UP_SQL, null));
        out.addAll(incrementRow(tid, "legacy", IncrementRecoveryRules.LEGACY_SQL, null));
        out.addAll(stockTakeSeedOverlapRows(tid));
        return out;
    }

    /**
     * kind stock_take_seed_overlap — a stock-take write-off push that may already have reached Shopify
     * (failed_ambiguous, or pending and being sent) when the initial seed covered some of its variants
     * (ShopifyInventoryReconcileService.supersedeStockTakePushes records payload.seedOverlap and never
     * rewrites such a push). Shopify may count those write-offs twice; a person checks. One row per
     * push, cleared by resolving the exception.
     */
    private List<Map<String, Object>> stockTakeSeedOverlapRows(UUID tid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT 'inventory_increment_sync_failed' AS type, 'HIGH' AS severity, 'tenant' AS subject_type, " +
            "       'stock_take_seed_overlap' AS kind, NULL AS problem, 1 AS claim_count, " +
            "       COALESCE((SELECT SUM(value::int) FROM jsonb_each_text(y.payload->'seedOverlap'->'variants')), 0) AS units, " +
            "       (SELECT COUNT(*) FROM jsonb_object_keys(y.payload->'seedOverlap'->'variants')) AS variant_count, " +
            "       y.created_at AS occurred_at, y.session_id, " +
            "       'inventory_increment_sync_failed:stock_take_seed_overlap:' || y.id AS subject_key " +
            "FROM stock_take_shopify_syncs y " +
            "WHERE y.tenant_id = ? AND jsonb_exists(y.payload, 'seedOverlap') " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = y.tenant_id " +
            "      AND er.exception_type = 'inventory_increment_sync_failed' " +
            "      AND er.subject_key = 'inventory_increment_sync_failed:stock_take_seed_overlap:' || y.id)",
            tid);
        for (Map<String, Object> row : rows) {
            row.put("variants", jdbc.queryForList(
                "SELECT v.id AS variant_id, v.sku, p.title AS product_title, v.title AS variant_title, " +
                "       o.value::int AS units " +
                "FROM stock_take_shopify_syncs y, jsonb_each_text(y.payload->'seedOverlap'->'variants') o " +
                "JOIN variants v ON v.id = o.key::uuid JOIN products p ON p.id = v.product_id " +
                "WHERE y.tenant_id = ? AND y.session_id = ? ORDER BY units DESC",
                tid, row.get("session_id")));
        }
        return rows;
    }

    private List<Map<String, Object>> incrementRow(UUID tid, String kind, String predicate, String problem) {
        String keyPrefix = "inventory_increment_sync_failed:" + kind + (problem != null ? ":" + problem : "") + ":";
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT 'inventory_increment_sync_failed' AS type, 'HIGH' AS severity, 'tenant' AS subject_type, " +
            "       ? AS kind, ? AS problem, COUNT(*) AS claim_count, COALESCE(SUM(sia.delta), 0) AS units, " +
            "       COUNT(DISTINCT sia.variant_id) AS variant_count, MIN(sia.created_at) AS occurred_at, " +
            "       ? || MAX(sia.id) AS subject_key " +
            "FROM shopify_inventory_adjustments sia " +
            "WHERE sia.tenant_id = ? AND " + predicate + " " +
            "HAVING COUNT(*) > 0 " +
            "   AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = ? " +
            "       AND er.exception_type = 'inventory_increment_sync_failed' " +
            "       AND er.subject_key = ? || MAX(sia.id))",
            kind, problem, keyPrefix, tid, tid, keyPrefix);
        if (!"setup".equals(kind)) {
            for (Map<String, Object> row : rows) {
                // The variants to reconcile by hand: title, SKU and units that never reached Shopify.
                row.put("variants", jdbc.queryForList(
                    "SELECT v.id AS variant_id, v.sku, p.title AS product_title, v.title AS variant_title, " +
                    "       SUM(sia.delta) AS units, MIN(sia.created_at) AS since " +
                    "FROM shopify_inventory_adjustments sia " +
                    "JOIN variants v ON v.id = sia.variant_id JOIN products p ON p.id = v.product_id " +
                    "WHERE sia.tenant_id = ? AND " + predicate + " " +
                    "GROUP BY v.id, v.sku, p.title, v.title ORDER BY units DESC", tid));
            }
        }
        return rows;
    }

    private List<Map<String, Object>> detectNeverReceived(UUID tid, int windowDays) {
        return jdbc.queryForList(
            "SELECT 'never_received' AS type, 'HIGH' AS severity, 'piece' AS subject_type, " +
            "       p.id AS piece_id, p.barcode, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       s.tracking_number, s.returned_at AS occurred_at, " +
            "       'never_received:piece:' || p.id AS subject_key " +
            "FROM shipments s " +
            "JOIN warehouse_orders o ON o.id = s.order_id AND o.tenant_id = ? " +
            "JOIN order_items oi ON oi.order_id = o.id " +
            "JOIN allocations a  ON a.order_item_id = oi.id " +
            "                    AND a.status IN ('packed','active') " +
            "JOIN pieces p ON p.id = a.piece_id AND p.tenant_id = ? " +
            "WHERE s.shipment_leg = 'forward' " +
            "  AND s.internal_state = 'returned' " +
            "  AND s.returned_at IS NOT NULL " +
            "  AND s.returned_at < now() - (interval '1 day' * ?) " +
            "  AND s.tenant_id = ? " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM piece_events pe " +
            "      WHERE pe.piece_id = p.id AND pe.event_type = 'return_received' " +
            "        AND pe.tenant_id = ?) " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = p.tenant_id " +
            "        AND er.exception_type = 'never_received' " +
            "        AND er.subject_key = 'never_received:piece:' || p.id) ",
            tid, tid, windowDays, tid, tid);
    }

    /**
     * Deliberately NOT filtered by bosta_order_type. Single-item EXCHANGE deliveries are
     * intercepted at ingest (BostaWebhookJob step 6.5) and never reach
     * unlinked_bosta_deliveries at all going forward; the 4 fleet-confirmed rows from
     * before that reroute existed are marked resolved=true by the V74 backfill, so this
     * query already excludes them via WHERE resolved = false. A bosta_order_type =
     * 'EXCHANGE' row CAN still land here going forward — that's the intentional
     * multi-item-anomaly fallback (see ExchangeIngestService javadoc) — and it must keep
     * surfacing as a real exception ("do not auto-handle"), so it is not filtered out.
     */
    private List<Map<String, Object>> detectUnmatched(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'unmatched_delivery' AS type, 'MEDIUM' AS severity, 'delivery' AS subject_type, " +
            "       u.id AS unlinked_id, u.tracking_number, u.business_reference, " +
            "       u.bosta_state_code, u.first_seen_at AS occurred_at, " +
            // 2026-11-05: ACTIVE_FORWARD_LEG rows read "two Bosta waybills" once the instant check found the old one live.
            "       u.match_reason, u.relink_outcome, " +
            "       'unmatched:' || u.id AS subject_key " +
            "FROM unlinked_bosta_deliveries u " +
            "WHERE u.tenant_id = ? AND u.resolved = false " +
            // V169: a delivery Traced refused to link over a generic leg is generic_bosta_conflict (HIGH) instead.
            "  AND u.match_reason IS DISTINCT FROM '" + ShipmentLinkService.REASON_GENERIC_CONFLICT + "' " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = u.tenant_id " +
            "        AND er.exception_type = 'unmatched_delivery' " +
            "        AND er.subject_key = 'unmatched:' || u.id) ",
            tid);
    }

    /**
     * V128 — a Bosta delivery the discovery poll could not fetch after
     * bosta.poll.discovery-max-item-failures attempts (BostaDiscoveryPollJob retry list).
     * Clears by itself once the tracking number reaches Traced some other way (a shipment or
     * an unlinked row), or when resolved.
     */
    private List<Map<String, Object>> detectDiscoveryFailed(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'bosta_discovery_failed' AS type, 'HIGH' AS severity, 'delivery' AS subject_type, " +
            "       f.tracking_number, f.attempts, f.last_error, f.escalated_at AS occurred_at, " +
            "       f.retries_stopped_at, " +
            "       'discovery_failed:' || f.id AS subject_key " +
            "FROM bosta_discovery_failures f " +
            "WHERE f.tenant_id = ? AND f.escalated_at IS NOT NULL " +
            "  AND NOT EXISTS (SELECT 1 FROM shipments s " +
            "                  WHERE s.tenant_id = f.tenant_id AND s.tracking_number = f.tracking_number " +
            "                    AND s.provider = 'bosta') " +
            "  AND NOT EXISTS (SELECT 1 FROM unlinked_bosta_deliveries u " +
            "                  WHERE u.tenant_id = f.tenant_id AND u.tracking_number = f.tracking_number) " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = f.tenant_id " +
            "        AND er.exception_type = 'bosta_discovery_failed' " +
            "        AND er.subject_key = 'discovery_failed:' || f.id) ",
            tid);
    }

    /**
     * V131 — a Bosta tracking number on an order's Shopify fulfillment that Traced will not link by
     * itself (BostaFulfillmentLinkService): 'conflict' (reference / Shopify id point elsewhere or are
     * both missing, not a forward type, number already on another order) or 'gave_up' (not found in
     * Bosta for 24 h). Clears once the order has a shipment with that number, or when resolved.
     */
    private List<Map<String, Object>> detectFulfillmentLinkProblem(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'fulfillment_link_problem' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, t.tracking_number, t.link_status, " +
            "       t.link_reason, t.link_checked_at AS occurred_at, " +
            "       'fulfillment_link:' || t.id AS subject_key " +
            "FROM order_fulfillment_tracking t JOIN merchant_orders o ON o.id = t.order_id AND o.tenant_id = t.tenant_id " +
            "WHERE t.tenant_id = ? AND t.link_status IN ('conflict', 'gave_up') " +
            // V202 D2: a number Traced is waiting on because the order's old Bosta waybill is still live has its own
            // MEDIUM alert (tracking_change_needs_review) while that leg is live — not this HIGH one too.
            "  AND NOT EXISTS (SELECT 1 FROM shipment_tracking_changes c JOIN shipments ol ON ol.id = c.shipment_id " +
            "                  WHERE c.tenant_id = t.tenant_id AND c.order_id = t.order_id AND c.reason = 'old_delivery_live' " +
            "                    AND c.new_tracking_number = t.tracking_number " +
            "                    AND ol.internal_state NOT IN ('terminated', 'cancelled')) " +
            "  AND NOT EXISTS (SELECT 1 FROM shipments s WHERE s.tenant_id = t.tenant_id " +
            "                    AND s.order_id = t.order_id AND s.tracking_number = t.tracking_number " +
            "                    AND s.provider = 'bosta') " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = t.tenant_id " +
            "        AND er.exception_type = 'fulfillment_link_problem' " +
            "        AND er.subject_key = 'fulfillment_link:' || t.id) ",
            tid);
    }

    // ── Non-Bosta couriers G1 (V169) ──────────────────────────────────────────

    /**
     * HIGH — a Bosta delivery that belongs to an order already shipped with another carrier past 'created'
     * (GenericShipments.yieldToBosta → BLOCKED): Traced did not link it and never guesses. The delivery
     * sits in unlinked_bosta_deliveries with match_reason GENERIC_CONFLICT. Clears when that row is
     * resolved (manual link after the generic leg is dealt with) or when this exception is resolved.
     */
    private List<Map<String, Object>> detectGenericBostaConflict(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'generic_bosta_conflict' AS type, 'HIGH' AS severity, 'delivery' AS subject_type, " +
            "       u.id AS unlinked_id, u.tracking_number, u.business_reference, " +
            "       u.first_seen_at AS occurred_at, " +
            "       'generic_bosta_conflict:' || u.id AS subject_key " +
            "FROM unlinked_bosta_deliveries u " +
            "WHERE u.tenant_id = ? AND u.resolved = false " +
            "  AND u.match_reason = '" + ShipmentLinkService.REASON_GENERIC_CONFLICT + "' " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = u.tenant_id " +
            "        AND er.exception_type = 'generic_bosta_conflict' " +
            "        AND er.subject_key = 'generic_bosta_conflict:' || u.id) ",
            tid);
    }

    /**
     * HIGH — G2 (V171): at pack, a packer scanned a Bosta AWB on an order whose generic shipment is past 'created'.
     * The link was refused (409); GenericConflictRecorder kept the scan in generic_conflict_scans. One alert per
     * (order, Bosta AWB), dated by the latest such scan; shown while the generic shipment is still live, until
     * resolved (a later scan of the same AWB after the resolution raises it again).
     */
    private List<Map<String, Object>> detectGenericBostaConflictAtPack(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'generic_bosta_conflict' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       'pack_scan' AS source, c.order_id, o.number AS order_number, c.tracking_number, " +
            "       s.carrier_name, max(c.created_at) AS occurred_at, " +
            "       'generic_bosta_conflict:scan:' || c.order_id || ':' || c.tracking_number AS subject_key " +
            "FROM generic_conflict_scans c " +
            "JOIN warehouse_orders o ON o.id = c.order_id AND o.tenant_id = c.tenant_id " +
            "JOIN shipments s ON s.id = c.shipment_id AND s.tenant_id = c.tenant_id " +
            "WHERE c.tenant_id = ? AND s.internal_state NOT IN ('terminated', 'cancelled') " +
            "GROUP BY c.order_id, o.number, c.tracking_number, s.carrier_name, c.tenant_id " +
            "HAVING NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = c.tenant_id " +
            "        AND er.exception_type = 'generic_bosta_conflict' " +
            "        AND er.subject_key = 'generic_bosta_conflict:scan:' || c.order_id || ':' || c.tracking_number " +
            "        AND er.resolved_at >= max(c.created_at)) ",
            tid);
    }

    /**
     * MEDIUM — the order already has a generic forward leg and Shopify shows another live, non-Bosta
     * fulfillment parcel with a different tracking number. G1 records one parcel per order (V104); the
     * extra parcel isn't tracked. A resolution holds until a newer extra parcel appears.
     */
    private List<Map<String, Object>> detectGenericMultipleParcels(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'generic_multiple_parcels' AS type, 'MEDIUM' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, s.tracking_number, s.carrier_name, " +
            "       x.extra_parcels, x.last_seen AS occurred_at, " +
            "       'generic_multiple_parcels:order:' || o.id AS subject_key " +
            "FROM shipments s " +
            "JOIN merchant_orders o ON o.id = s.order_id AND o.tenant_id = s.tenant_id " +
            "JOIN LATERAL ( " +
            "    SELECT count(*) AS extra_parcels, max(ft.first_seen_at) AS last_seen " +
            "    FROM order_fulfillment_tracking ft " +
            "    WHERE ft.order_id = s.order_id AND ft.tenant_id = s.tenant_id " +
            "      AND ft.carrier_class <> 'bosta' " +
            "      AND lower(coalesce(ft.fulfillment_status, '')) <> 'cancelled' " +
            "      AND ft.removed_at IS NULL " +   // V200: a number Shopify replaced is no extra parcel …
            "      AND ft.tracking_number IS DISTINCT FROM s.tracking_number " +
            // S3d: a Shopify-native exchange's parcel is its shadow order's leg, not an extra parcel of the original
            "      AND NOT EXISTS (SELECT 1 FROM shipments sx_s JOIN shopify_exchange_shadows sx ON sx.order_id = sx_s.order_id " +
            "                        AND sx.tenant_id = sx_s.tenant_id " +
            "                      WHERE sx.original_order_id = ft.order_id AND sx.tenant_id = ft.tenant_id " +
            "                        AND (sx_s.tracking_number = ft.tracking_number " +
            "                             OR sx_s.shopify_fulfillment_id = ft.shopify_fulfillment_id)) " +
            "      AND NOT " + ShopifyShadowOrders.exchangeFulfillmentSql("ft") + " " +
            // R4: the fulfillment Traced created for a Traced exchange line — the replacement's own parcel
            "      AND NOT " + com.traceability.portal.ShopifyExchangeHoldRules.tracedExchangeFulfillmentSql("ft") + " " +
            // … nor a replacement Traced refused to follow (that has its own tracking-change alert)
            "      AND NOT EXISTS (SELECT 1 FROM shipment_tracking_changes c WHERE c.shipment_id = s.id " +
            "                        AND c.tenant_id = s.tenant_id AND c.outcome = 'refused' " +
            "                        AND ft.tracking_number = ANY (string_to_array(c.new_tracking_number, ', '))) " +
            ") x ON x.extra_parcels > 0 " +
            "WHERE s.tenant_id = ? AND s.provider = 'generic' AND s.shipment_leg = 'forward' " +
            "  AND s.internal_state NOT IN ('terminated', 'cancelled') " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'generic_multiple_parcels' " +
            "        AND er.subject_key = 'generic_multiple_parcels:order:' || o.id " +
            "        AND er.resolved_at > x.last_seen) ",
            tid);
    }

    /**
     * Shopify tracking-number edits (V200) — one alert per shipment, from its LATEST shipment_tracking_changes row:
     * <ul>
     *   <li>HIGH tracking_changed_after_custody — refused because the order left custody ('frozen') or the parcel
     *       is in an open pickup session;</li>
     *   <li>MEDIUM tracking_change_needs_review — refused 'ambiguous' (more than one new number / fulfillment) or
     *       'key_taken' (the new number is another shipment's);</li>
     *   <li>MEDIUM tracking_changed_relabel — applied while the parcel carried the old number (packed / printed /
     *       claimed).</li>
     * </ul>
     * A refusal clears itself once Shopify shows the leg's own number again (a live tracking row for it) or the
     * leg's number changed since; the relabel alert once the order left custody (OrderLineFreeze), or the reason is
     * gone (unpacked / reprinted with the new number / no longer claimed), or the leg's number changed again.
     * Resolving one hides that decision only — a newer decision raises again.
     */
    private List<Map<String, Object>> detectTrackingChanges(UUID tid) {
        String latest =
            "WITH c AS (SELECT DISTINCT ON (c.shipment_id) c.* FROM shipment_tracking_changes c WHERE c.tenant_id = ? " +
            "      AND c.outcome IN ('applied', 'refused') AND c.kind <> 'cosmetic' " +
            "      ORDER BY c.shipment_id, c.created_at DESC, c.id DESC) ";
        String cols =
            "       'order' AS subject_type, o.id AS order_id, o.number AS order_number, s.id AS shipment_id, " +
            "       c.old_tracking_number, c.new_tracking_number, c.reason, array_to_string(c.relabel, ',') AS relabel, " +
            "       s.carrier_name, c.created_at AS occurred_at, 'tracking_change:' || c.id AS subject_key " +
            // s = the leg that carries the order now: the new leg of an unpacked cancel-and-refulfill, else the same leg
            "FROM c JOIN shipments s ON s.id = coalesce(c.new_shipment_id, c.shipment_id) AND s.tenant_id = c.tenant_id " +
            "JOIN warehouse_orders o ON o.id = c.order_id AND o.tenant_id = c.tenant_id ";
        // A refusal stands while the leg still has its old number and Shopify no longer shows that number live.
        String refusedStands =
            "c.outcome = 'refused' AND s.tracking_number = c.old_tracking_number " +
            // the old delivery ended (Bosta) → the 'old_delivery_live' refusal no longer stands
            "AND NOT (c.reason = 'old_delivery_live' AND s.internal_state IN ('terminated', 'cancelled')) " +
            "AND NOT EXISTS (SELECT 1 FROM order_fulfillment_tracking ft WHERE ft.tenant_id = c.tenant_id " +
            "      AND ft.order_id = c.order_id AND ft.tracking_number = c.old_tracking_number AND ft.removed_at IS NULL " +
            "      AND lower(coalesce(ft.fulfillment_status, '')) <> 'cancelled') ";
        String notResolved =
            "AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = c.tenant_id " +
            "      AND er.exception_type IN ('tracking_changed_after_custody', 'tracking_change_needs_review', " +
            "                                'tracking_changed_relabel') " +
            "      AND er.subject_key = 'tracking_change:' || c.id) ";
        return jdbc.queryForList(latest +
            "SELECT 'tracking_changed_after_custody' AS type, 'HIGH' AS severity, " + cols +
            "WHERE " + refusedStands + "AND c.reason IN ('frozen', 'pickup_session') " + notResolved +
            "UNION ALL " +
            "SELECT 'tracking_change_needs_review' AS type, 'MEDIUM' AS severity, " + cols +
            "WHERE " + refusedStands + "AND c.reason IN ('ambiguous', 'key_taken', 'old_delivery_live') " + notResolved +
            "UNION ALL " +
            "SELECT 'tracking_changed_relabel' AS type, 'MEDIUM' AS severity, " + cols +
            "WHERE c.outcome = 'applied' AND cardinality(c.relabel) > 0 AND s.tracking_number = c.new_tracking_number " +
            "  AND NOT " + OrderLineFreeze.frozenSql("o.id", "o.tenant_id") + " " +
            "  AND (('packed' = ANY (c.relabel) AND (o.status IN ('packed', 'awaiting_pickup') " +
            "          OR EXISTS (SELECT 1 FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id " +
            "                     WHERE oi.order_id = o.id AND oi.tenant_id = o.tenant_id AND a.status = 'packed'))) " +
            "    OR ('printed' = ANY (c.relabel) AND NOT EXISTS (SELECT 1 FROM pack_print_batch_items bi " +
            "          WHERE bi.shipment_id = s.id AND bi.tenant_id = s.tenant_id AND bi.tracking_number = c.new_tracking_number)) " +
            "    OR ('claimed' = ANY (c.relabel) AND o.locked_by IS NOT NULL)) " + notResolved,
            tid);
    }

    /**
     * HIGH — D2 (approved 2026-11-16, BRK-47954-EG): Traced packed this order onto a waybill (piece events on the OLD
     * leg), that waybill died before it moved (deleted in Bosta / ended or replaced without moving — OrderReopen.legDeadSql)
     * and the parcel was taken apart; the REPLACING waybill then moved past Bosta state 10 with no piece Traced ever
     * scanned onto it and none held for the order. The courier has a parcel Traced never scanned — check stock.
     * Condition-only; clears when a piece is scanned onto the new waybill, the order is cancelled, or it is resolved.
     * Never adjusts stock.
     */
    List<Map<String, Object>> detectShippedWithoutScanCapped(UUID tid) {
        if (!shippedWithoutScanEnabled) return List.of();
        if (!shippedWithoutScanRunning.add(tid)) {
            log.info("shipped_without_scan skipped for tenant {}: another run is in progress", tid);
            return List.of();
        }
        try {
            // Every real caller is detectAllOpen() through the @Transactional proxy; without a transaction there is
            // no savepoint (and no tenant under RLS) — keep the old plain query for that case.
            if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
                return shippedWithoutScanQuery.apply(tid);
            }
            // Runs inside the caller's (read-only) transaction: the savepoint scopes the SET LOCAL to this one query
            // and lets the transaction carry on after a cancelled statement. Rolled back on success too (it only read).
            jdbc.execute("SAVEPOINT shipped_without_scan");
            try {
                jdbc.execute("SET LOCAL statement_timeout = " + shippedWithoutScanTimeoutMs);
                return shippedWithoutScanQuery.apply(tid);
            } catch (org.springframework.dao.DataAccessException e) {
                if (!isQueryCanceled(e)) throw e;
                log.warn("shipped_without_scan timed out after {} ms for tenant {} — no rows this run",
                        shippedWithoutScanTimeoutMs, tid);
                return List.of();
            } finally {
                jdbc.execute("ROLLBACK TO SAVEPOINT shipped_without_scan");
                jdbc.execute("RELEASE SAVEPOINT shipped_without_scan");
            }
        } finally {
            shippedWithoutScanRunning.remove(tid);
        }
    }

    /** Postgres 57014 query_canceled — what statement_timeout raises, whatever Spring translated it to. */
    static boolean isQueryCanceled(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException sql && "57014".equals(sql.getSQLState())) return true;
            if (t.getCause() == t) break;
        }
        return false;
    }

    private List<Map<String, Object>> detectShippedWithoutScan(UUID tid) {
        return jdbc.queryForList(SHIPPED_WITHOUT_SCAN_SQL, tid);
    }

    /**
     * The D2 rule, per (old leg {@code s}, replacing leg {@code n}, n's order {@code o}) — unchanged since 2026-11-16
     * (BROEK deleted-waybill behaviour included: OrderReopen.legDeadSql). One boolean SQL expression.
     */
    static final String SHIPPED_WITHOUT_SCAN_RULE =
        "o.status::text <> 'cancelled' " +
        "AND " + OrderLineFreeze.newestForwardLegSql("n") + " " +
        "AND " + OrderReopen.legDeadSql("s") + " " +
        "AND EXISTS (SELECT 1 FROM piece_events pe_o WHERE pe_o.shipment_id = s.id AND pe_o.order_id = s.order_id) " +
        "AND (coalesce(n.provider_state, 0) > 10 OR " + OrderLineFreeze.legMovedSql("n") + ") " +
        "AND NOT EXISTS (SELECT 1 FROM piece_events pe_n WHERE pe_n.shipment_id = n.id) " +
        "AND " + OrderReopen.noPieceHeldSql("o") + " " +
        "AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = n.tenant_id " +
        "      AND er.exception_type = 'shipped_without_scan' AND er.subject_key = 'shipped_without_scan:' || n.id)";

    /**
     * Incident 2026-11-21 rewrite (same rows as the 2026-11-16 query — ShippedWithoutScanQueryTest). The old shape let
     * the planner pull every EXISTS up into a join and start from all of the tenant's Bosta legs (n): with a generic
     * prepared plan (average-tenant estimates) prod paired ~1,900 legs with ~1,800 piece-event groups and ran a
     * status-history subplan per pair — 39 s to the 120 s timeout. Now: the driving set is the tenant's superseded
     * legs (a handful) joined by primary key, and the rule is evaluated in the SELECT list of a MATERIALIZED CTE —
     * select-list subqueries stay per-row subplans (never pulled up), so they run only for those few pairs, and
     * short-circuit left to right. Measured on a prod-sized copy: 8.6–10 s (prod's plan) → ≤ 5 ms.
     */
    public static final String SHIPPED_WITHOUT_SCAN_SQL =
        "WITH c AS MATERIALIZED ( " +
        "  SELECT s.tracking_number AS old_tracking_number, s.superseded_at, n.id AS n_id, n.order_id, " +
        "         n.tracking_number, n.provider_state, o.number AS order_number, " +
        "         (" + SHIPPED_WITHOUT_SCAN_RULE + ") AS hit " +
        "  FROM shipments s " +
        "  JOIN shipments n ON n.id = s.superseded_by_shipment_id AND n.tenant_id = s.tenant_id " +
        "  JOIN merchant_orders o ON o.id = n.order_id AND o.tenant_id = n.tenant_id " +
        "  WHERE s.tenant_id = ? AND s.superseded_by_shipment_id IS NOT NULL " +
        "    AND n.provider = 'bosta' AND n.shipment_leg = 'forward') " +
        "SELECT DISTINCT ON (c.n_id) 'shipped_without_scan' AS type, 'HIGH' AS severity, 'shipment' AS subject_type, " +
        "       c.order_id, c.order_number, c.n_id AS shipment_id, c.tracking_number, c.old_tracking_number, " +
        "       c.provider_state, c.superseded_at AS occurred_at, 'shipped_without_scan:' || c.n_id AS subject_key " +
        "FROM c WHERE c.hit " +
        "ORDER BY c.n_id, c.superseded_at DESC";

    /**
     * HIGH — V202: a Bosta leg replaced by a Shopify tracking edit, whose OLD delivery is moving in Bosta anyway
     * (the fence saw with_courier … exception): the courier may have the parcel under the old waybill. Clears when
     * Bosta shows the old delivery ended (terminated / cancelled), its deletion is confirmed, or it is resolved.
     */
    private List<Map<String, Object>> detectSupersededWaybillMoving(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'superseded_waybill_moving' AS type, 'HIGH' AS severity, 'shipment' AS subject_type, " +
            "       s.order_id, o.number AS order_number, s.id AS shipment_id, s.tracking_number AS old_tracking_number, " +
            "       n.tracking_number AS new_tracking_number, s.superseded_last_state, s.superseded_moved_at AS occurred_at, " +
            "       'superseded_waybill_moving:' || s.id AS subject_key " +
            "FROM shipments s JOIN warehouse_orders o ON o.id = s.order_id AND o.tenant_id = s.tenant_id " +
            "LEFT JOIN shipments n ON n.id = s.superseded_by_shipment_id " +
            "WHERE s.tenant_id = ? AND s.superseded_at IS NOT NULL AND s.superseded_moved_at IS NOT NULL " +
            "  AND coalesce(s.superseded_last_state, '') NOT IN ('terminated', 'cancelled') " +
            "  AND s.provider_deleted_at IS NULL " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'superseded_waybill_moving' AND er.subject_key = 'superseded_waybill_moving:' || s.id) ",
            tid);
    }

    /**
     * MEDIUM — Shopify cancelled the fulfillment a generic leg came from, but the leg was already past
     * 'created' (something packed), so Traced did not cancel it (GenericShipments). Clears when the leg
     * ends or the exception is resolved.
     */
    private List<Map<String, Object>> detectGenericFulfillmentCancelled(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'generic_fulfillment_cancelled' AS type, 'MEDIUM' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, s.id AS shipment_id, s.tracking_number, " +
            "       s.carrier_name, s.internal_state::text AS shipment_state, " +
            "       (SELECT max(ft.last_seen_at) FROM order_fulfillment_tracking ft " +
            "         WHERE ft.order_id = s.order_id AND ft.tenant_id = s.tenant_id " +
            "           AND ft.shopify_fulfillment_id = s.shopify_fulfillment_id) AS occurred_at, " +
            "       'generic_fulfillment_cancelled:shipment:' || s.id AS subject_key " +
            "FROM shipments s " +
            "JOIN merchant_orders o ON o.id = s.order_id AND o.tenant_id = s.tenant_id " +
            "WHERE s.tenant_id = ? AND s.provider = 'generic' AND s.shipment_leg = 'forward' " +
            "  AND s.internal_state NOT IN ('terminated', 'cancelled') " +
            "  AND s.shopify_fulfillment_id IS NOT NULL " +
            "  AND EXISTS (SELECT 1 FROM order_fulfillment_tracking ft " +
            "              WHERE ft.order_id = s.order_id AND ft.tenant_id = s.tenant_id " +
            "                AND ft.shopify_fulfillment_id = s.shopify_fulfillment_id " +
            "                AND lower(coalesce(ft.fulfillment_status, '')) = 'cancelled') " +
            "  AND NOT EXISTS (SELECT 1 FROM order_fulfillment_tracking ft " +
            "                  WHERE ft.order_id = s.order_id AND ft.tenant_id = s.tenant_id " +
            "                    AND ft.shopify_fulfillment_id = s.shopify_fulfillment_id " +
            "                    AND lower(coalesce(ft.fulfillment_status, '')) <> 'cancelled') " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'generic_fulfillment_cancelled' " +
            "        AND er.subject_key = 'generic_fulfillment_cancelled:shipment:' || s.id) ",
            tid);
    }

    private List<Map<String, Object>> detectBlocked(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'blocked_customer' AS type, 'LOW' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       o.customer_name, o.hold_reason, o.created_at AS occurred_at, " +
            "       'blocked:' || o.id AS subject_key " +
            "FROM merchant_orders o " +
            "WHERE o.tenant_id = ? AND o.on_hold = true " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = o.tenant_id " +
            "        AND er.exception_type = 'blocked_customer' " +
            "        AND er.subject_key = 'blocked:' || o.id) ",
            tid);
    }

    private List<Map<String, Object>> detectStuck(UUID tid, int stuckDays) {
        return jdbc.queryForList(
            "SELECT 'stuck_shipment' AS type, 'HIGH' AS severity, 'shipment' AS subject_type, " +
            "       s.id AS shipment_id, s.tracking_number, " +
            "       s.internal_state::text AS shipment_state, " +
            "       s.number_of_attempts, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       COALESCE(s.last_synced_at, s.created_at) AS occurred_at, " +
            "       'stuck:shipment:' || s.id AS subject_key " +
            "FROM shipments s " +
            "JOIN warehouse_orders o ON o.id = s.order_id AND o.tenant_id = ? " +
            "WHERE s.shipment_leg = 'forward' " +
            // V169: a generic (non-Bosta courier) leg gets no courier updates in G1 — never "stuck".
            "  AND s.provider <> 'generic' " +
            // Slice 4: a leg confirmed deleted in Bosta gets no courier updates — never "stuck".
            "  AND s.provider_deleted_at IS NULL " +
            "  AND s.internal_state NOT IN (" +
            "      'delivered'::shipment_internal_state," +
            "      'returned'::shipment_internal_state," +
            "      'lost'::shipment_internal_state," +
            "      'terminated'::shipment_internal_state," +
            "      'cancelled'::shipment_internal_state) " +
            "  AND COALESCE(s.last_synced_at, s.created_at) < now() - (interval '1 day' * ?) " +
            "  AND s.tenant_id = ? " +
            // A resolved_at newer than last_synced_at means the operator ack'd the
            // latest known state — suppress.  If Bosta syncs AFTER the ack,
            // resolved_at < new last_synced_at and the NOT EXISTS finds no valid row.
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'stuck_shipment' " +
            "        AND er.subject_key = 'stuck:shipment:' || s.id " +
            "        AND er.resolved_at > COALESCE(s.last_synced_at, s.created_at)) ",
            tid, stuckDays, tid);
    }

    private List<Map<String, Object>> detectUnexpectedReturn(UUID tid) {
        List<Map<String, Object>> candidates = jdbc.queryForList(
            "SELECT 'unexpected_return' AS type, 'HIGH' AS severity, 'piece' AS subject_type, " +
            "       p.id AS piece_id, p.barcode, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       pe.occurred_at, " +
            "       'unexpected_return:' || p.id AS subject_key, " +
            "       pe.shipment_id AS expected_back_shipment_id, p.variant_id AS expected_back_variant_id " +
            "FROM pieces p " +
            "JOIN piece_events pe ON pe.piece_id = p.id " +
            "    AND pe.event_type = 'return_received' " +
            "    AND pe.from_status IN ('with_courier'::piece_status, 'awaiting_pickup'::piece_status) " +
            "LEFT JOIN orders o ON o.id = p.current_order_id " +
            "WHERE p.tenant_id = ? " +
            "  AND p.status = 'return_pending_inspection'::piece_status " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = p.tenant_id " +
            "        AND er.exception_type = 'unexpected_return' " +
            "        AND er.subject_key = 'unexpected_return:' || p.id) ",
            tid);
        // Suppress candidates the courier is bringing back — same predicate
        // ReturnSessionService.scanPiece() uses (ShipmentLinkService.isExpectedBack, on the
        // forward shipment the scan's return_received event carries), so "expected" can never
        // drift between the two call sites.
        return candidates.stream()
            .filter(row -> !shipmentLinkService.isExpectedBack(
                (UUID) row.remove("expected_back_shipment_id"), (UUID) row.get("order_id"), tid,
                (String) row.get("piece_id"), (UUID) row.remove("expected_back_variant_id")))
            .collect(java.util.stream.Collectors.toList());
    }

    private List<Map<String, Object>> detectDeliveryLimbo(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'delivery_limbo' AS type, 'HIGH' AS severity, 'shipment' AS subject_type, " +
            "       s.id AS shipment_id, s.tracking_number, " +
            "       s.number_of_attempts, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       COALESCE(s.last_synced_at, s.created_at) AS occurred_at, " +
            "       'delivery_limbo:shipment:' || s.id AS subject_key " +
            "FROM shipments s " +
            "JOIN orders o ON o.id = s.order_id AND o.tenant_id = ? " +
            "WHERE s.provider_state = 103 " +
            "  AND s.tenant_id = ? " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'delivery_limbo' " +
            "        AND er.subject_key = 'delivery_limbo:shipment:' || s.id) ",
            tid, tid);
    }

    private List<Map<String, Object>> detectNdr(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'ndr_failed' AS type, " +
            "       CASE WHEN nc.severity = 'critical' THEN 'CRITICAL' ELSE 'MEDIUM' END AS severity, " +
            "       'shipment' AS subject_type, " +
            "       s.id AS shipment_id, s.tracking_number, " +
            "       s.number_of_attempts, " +
            "       CASE WHEN COALESCE(s.raw->>'exceptionCode', s.raw->'state'->>'lastExceptionCode') IS NOT NULL " +
            "            THEN (COALESCE(s.raw->>'exceptionCode', s.raw->'state'->>'lastExceptionCode'))::integer END AS ndr_code, " +
            "       nc.description AS ndr_description, " +
            "       nc.category AS ndr_category, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       COALESCE(s.last_synced_at, s.created_at) AS occurred_at, " +
            "       'ndr:shipment:' || s.id AS subject_key " +
            "FROM shipments s " +
            "JOIN orders o ON o.id = s.order_id AND o.tenant_id = ? " +
            "LEFT JOIN ndr_codes nc " +
            "    ON nc.code = CASE WHEN COALESCE(s.raw->>'exceptionCode', s.raw->'state'->>'lastExceptionCode') IS NOT NULL " +
            "                      THEN (COALESCE(s.raw->>'exceptionCode', s.raw->'state'->>'lastExceptionCode'))::integer END " +
            "WHERE s.provider_state = 47 " +
            "  AND s.internal_state = 'exception'::shipment_internal_state " +
            "  AND s.tenant_id = ? " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'ndr_failed' " +
            "        AND er.subject_key = 'ndr:shipment:' || s.id) ",
            tid, tid);
    }

    /** When a guided_unpack alert started (alias o): the cancel, else the waybill's deletion, else the order. */
    public static final String GUIDED_UNPACK_AT_SQL =
        "COALESCE(o.cancel_requested_at, o.shopify_cancel_requested_at, " +
        "  (SELECT max(s_ga.provider_deleted_at) FROM shipments s_ga WHERE s_ga.order_id = o.id AND s_ga.tenant_id = o.tenant_id " +
        "     AND s_ga.shipment_leg = 'forward'), o.created_at)";

    private List<Map<String, Object>> detectGuidedUnpack(UUID tid) {
        return jdbc.queryForList(
            // ClickUp 123ru7v3m7g (approved 2026-11-30): every packed order still here that can't go to the courier —
            // cancelled (any cancel, incl. the pre-fix stuck 'cancelled' ones) or its waybill deleted in Bosta —
            // PackedOrderService.NEEDS_UNPACK_SQL, the same rows the packed list badges. Clears once unpacked.
            "SELECT 'guided_unpack' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       (" + PackedOrderService.ORDER_CANCELLED_SQL + ") AS order_cancelled, " +
            "       " + GUIDED_UNPACK_AT_SQL + " AS occurred_at, " +
            "       'guided_unpack:order:' || o.id AS subject_key " +
            "FROM warehouse_orders o " +
            "WHERE o.tenant_id = ? " +
            "  AND " + PackedOrderService.NEEDS_UNPACK_SQL,
            tid);
    }

    /**
     * Shopify cancelled an order Traced could not cancel (the webhook's 409 stamps shopify_cancel_requested_at) — decided
     * from the order's NEWEST LIVE forward waybill, as the displayed status is (OrderStatusDeriver, LIVE_FORWARD_LEG_SQL),
     * never from the stored status (it stays 'awaiting_pickup' after the parcel left — fix 2026-11-04). Alias
     * {@code fl} ({@link #NEWEST_LIVE_FORWARD_LATERAL}), columns id, tracking_number, state, last_synced_at.
     */
    public static final String NEWEST_LIVE_FORWARD_LATERAL =
        "JOIN LATERAL ( " +
        "    SELECT id, tracking_number, internal_state::text AS state, last_synced_at FROM shipments " +
        "    WHERE order_id = o.id AND tenant_id = o.tenant_id AND shipment_leg = 'forward' " +
        com.traceability.fulfillment.OrderStatusDeriver.LIVE_FORWARD_LEG_SQL +
        // UUIDv4 is not time-ordered — order by created_at, never id.
        "    ORDER BY created_at DESC, id DESC LIMIT 1) fl ON true ";

    /** Shopify cancel, not cancelled in Traced, newest live waybill not delivered / returning / returned → HIGH
     *  shopify_cancel_vs_inflight (pre-pickup, with the courier, exception, …). No live forward waybill → nothing. */
    public static final String SHOPIFY_CANCEL_IN_FLIGHT_SQL =
        "(o.shopify_cancel_requested_at IS NOT NULL AND o.status <> 'cancelled'::order_status " +
        " AND fl.state NOT IN ('delivered', 'returning', 'returned'))";

    /** Shopify cancel, not cancelled in Traced, newest live waybill delivered → cancelled_but_delivered. */
    public static final String SHOPIFY_CANCEL_DELIVERED_SQL =
        "(o.shopify_cancel_requested_at IS NOT NULL AND o.status <> 'cancelled'::order_status AND fl.state = 'delivered')";

    private List<Map<String, Object>> detectShopifyCancelVsInflight(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'shopify_cancel_vs_inflight' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       fl.tracking_number, " +
            "       o.shopify_cancel_requested_at AS occurred_at, " +
            "       'shopify_cancel_vs_inflight:order:' || o.id AS subject_key " +
            "FROM merchant_orders o " + NEWEST_LIVE_FORWARD_LATERAL +
            "WHERE o.tenant_id = ? AND " + SHOPIFY_CANCEL_IN_FLIGHT_SQL +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = o.tenant_id " +
            "        AND er.exception_type = 'shopify_cancel_vs_inflight' " +
            "        AND er.subject_key = 'shopify_cancel_vs_inflight:order:' || o.id) ",
            tid);
    }

    /**
     * B1 — order.status='cancelled' but the latest FORWARD shipment (by created_at DESC,
     * id DESC as tiebreak — UUIDv4 is not time-ordered, never order by id alone) is still
     * non-terminal: created/with_courier/returning/exception. The AWB is still live at
     * Bosta and the courier can still collect it even though the order is dead in Traced
     * (and/or Shopify) — Shopify cancel ≠ Bosta cancel.
     *
     * Self-resolving like detectGuidedUnpack — no exception_resolutions row: the exception
     * disappears the moment the shipment syncs into a terminal state, or Traced confirms it was
     * deleted in Bosta ({@code provider_deleted_at}, slice 4). Condition-only: Resolve answers 409.
     *
     * status='cancelled' alone doesn't say which cancel path fired — cancel_requested_at
     * (Traced-side cancelOrder()) vs shopify_cancel_requested_at (Shopify-side webhook).
     * The risk (AWB still live) is identical either way, so occurred_at is a path-agnostic
     * COALESCE and the message never assumes one path over the other.
     *
     * Mutually exclusive with detectShopifyCancelVsInflight on order.status ('cancelled'
     * here vs 'awaiting_pickup' there) — cannot double-fire for the same order.
     */
    private List<Map<String, Object>> detectCancelledWithLiveShipment(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'cancelled_live_shipment' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       s.id AS shipment_id, s.tracking_number, " +
            "       s.internal_state::text AS shipment_state, " +
            "       COALESCE(o.cancel_requested_at, o.shopify_cancel_requested_at, " +
            "                s.last_synced_at, o.created_at) AS occurred_at, " +
            "       'cancelled_live_shipment:order:' || o.id AS subject_key, " +
            // ClickUp 123ru7v3m7g: unpacked already (nothing packed here, an 'unpacked' event on the order) → the
            // only thing left is the waybill in Bosta.
            "       (NOT (" + PackedOrderService.IN_WAREHOUSE_SQL + ") AND EXISTS (SELECT 1 FROM piece_events e_up " +
            "         WHERE e_up.order_id = o.id AND e_up.tenant_id = o.tenant_id AND e_up.event_type = 'unpacked')) AS unpacked " +
            "FROM warehouse_orders o " +
            "JOIN LATERAL ( " +
            "    SELECT id, tracking_number, internal_state, last_synced_at, provider_deleted_at, provider " +
            "    FROM shipments " +
            "    WHERE order_id = o.id AND tenant_id = o.tenant_id AND shipment_leg = 'forward' " +
            // UUIDv4 is not time-ordered — order by created_at, never id.
            "    ORDER BY created_at DESC, id DESC " +
            "    LIMIT 1 " +
            ") s ON true " +
            "WHERE o.tenant_id = ? " +
            "  AND o.status = 'cancelled'::order_status " +
            "  AND s.internal_state NOT IN ( " +
            "      'delivered'::shipment_internal_state, " +
            "      'returned'::shipment_internal_state, " +
            "      'lost'::shipment_internal_state, " +
            "      'terminated'::shipment_internal_state, " +
            "      'cancelled'::shipment_internal_state) " +
            // Confirmed deleted in Bosta (BostaDeletionService — not merely suspected): nothing left to cancel.
            "  AND s.provider_deleted_at IS NULL " +
            // Non-Bosta couriers G3: "cancel the AWB in Bosta" is only for a Bosta leg — a generic one has its
            // own alert (detectGenericCancelledLiveShipment). Every Bosta row is selected exactly as before.
            "  AND s.provider = 'bosta' ",
            tid);
    }

    /**
     * HIGH — Non-Bosta couriers G3: a cancelled order whose newest forward leg is another courier's and still out
     * (created with a waybill, or with the courier). Traced can't cancel it anywhere — the merchant tells the
     * carrier. Hidden once resolved, or once the leg ends (delivered / returned / cancelled).
     */
    private List<Map<String, Object>> detectGenericCancelledLiveShipment(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'generic_cancelled_live_shipment' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, s.id AS shipment_id, s.tracking_number, " +
            "       s.carrier_name, s.internal_state::text AS shipment_state, " +
            "       COALESCE(o.cancel_requested_at, o.shopify_cancel_requested_at, s.last_synced_at, o.created_at) AS occurred_at, " +
            "       'generic_cancelled_live_shipment:order:' || o.id AS subject_key " +
            "FROM warehouse_orders o " +
            "JOIN LATERAL (SELECT id, tracking_number, internal_state, last_synced_at, provider, carrier_name " +
            "              FROM shipments WHERE order_id = o.id AND tenant_id = o.tenant_id AND shipment_leg = 'forward' " +
            "              ORDER BY created_at DESC, id DESC LIMIT 1) s ON true " +
            "WHERE o.tenant_id = ? AND o.status = 'cancelled'::order_status AND s.provider = 'generic' " +
            "  AND s.internal_state IN ('created', 'with_courier') " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = o.tenant_id " +
            "        AND er.exception_type = 'generic_cancelled_live_shipment' " +
            "        AND er.subject_key = 'generic_cancelled_live_shipment:order:' || o.id) ",
            tid);
    }

    /**
     * LOW — Onboarding gate (V186): the main warehouse address saved in Traced has not reached the Traced
     * Main Warehouse location in Shopify. Read from feature A's record only (V184 shopify_address_*): the
     * last write-mode outcome of the fill rule is failed / not_linked / missing_scope (MainLocationAddressPushJob
     * retries). Condition-only: clears once the fill rule records filled / has_address. Never blocks anything.
     */
    private List<Map<String, Object>> detectWarehouseAddressPushFailed(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'warehouse_address_push_failed' AS type, 'LOW' AS severity, 'location' AS subject_type, " +
            "       l.id AS location_id, l.name AS location_name, l.shopify_address_checked_at AS occurred_at, " +
            "       l.shopify_address_outcome AS reason, " +
            "       'warehouse_address_push_failed:' || l.id AS subject_key " +
            "FROM locations l WHERE l.tenant_id = ? AND l.is_fulfillment AND l.address_province_code IS NOT NULL " +
            "  AND l.shopify_address_dry_run = false " +
            "  AND l.shopify_address_outcome IN ('failed', 'not_linked', 'missing_scope')",
            tid);
    }

    /**
     * HIGH — Shopify rejected the store's token refresh (401 / invalid_grant), so ShopifyTokenProvider marked it
     * needs_reauth: every Shopify call (stock sync, imports) stops until the merchant reconnects. Clears by itself
     * on reconnect (status back to 'connected'). One alert per loss: the subject key carries the expiry of the last
     * token that worked — a reconnect always writes a new one, so a later loss is a new subject and the immediate
     * email (at most once per subject) goes out again. occurred_at ≈ that expiry, when the refresh was due.
     */
    /**
     * HIGH, condition-only (V229, 2026-11-15) — Bosta refuses the tenant's API key (BostaKeyHealth's known-bad rule): its
     * Bosta webhooks are stored but not fetched and polling is paused. ONE per tenant (the subject carries the time the
     * key went bad, so a later bad key is a new alert); clears when a new key is saved or Bosta accepts the key again.
     */
    private List<Map<String, Object>> detectBostaKeyRejected(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'bosta_key_rejected' AS type, 'HIGH' AS severity, 'courier_account' AS subject_type, " +
            "       ca.key_auth_bad_at AS occurred_at, " +
            "       'bosta_key_rejected:' || ca.id || ':' || floor(extract(epoch FROM ca.key_auth_bad_at))::bigint AS subject_key " +
            "FROM courier_accounts ca WHERE ca.tenant_id = ? AND ca.provider = 'bosta' AND ca.status = 'active' " +
            "  AND " + com.traceability.integrations.bosta.BostaKeyHealth.knownBadSql("ca"),
            tid);
    }

    private List<Map<String, Object>> detectShopifyConnectionLost(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'shopify_connection_lost' AS type, 'HIGH' AS severity, 'store' AS subject_type, " +
            "       s.id AS store_id, s.shop_domain, s.access_token_expires_at AS occurred_at, " +
            "       'shopify_connection_lost:' || s.id || ':' || " +
            "       COALESCE(floor(extract(epoch FROM s.access_token_expires_at))::bigint::text, '0') AS subject_key " +
            "FROM stores s WHERE s.tenant_id = ? AND s.status = 'needs_reauth'",
            tid);
    }

    /**
     * HIGH — the Traced location is deactivated ('inactive') or deleted in Shopify (locations.shopify_location_state,
     * V196 — set by a failed write that names it, or by the periodic check). Every stock update is held until it is
     * active again; clears by itself then (the check sets it back). One alert per episode: the subject key carries the
     * state and when it was recorded, so a later episode is a new subject (and a new immediate email).
     */
    /**
     * MEDIUM — Main reconcile R2 fix 2 (V203): Traced delivered the order's pieces more than
     * delivered-unfulfilled-days ago and Shopify still shows those lines unfulfilled (so Shopify still counts them
     * as committed stock). One alert per order (subject = the order); clears by itself once Shopify fulfills it or it
     * is cancelled; hidden once resolved. Only for a tenant with a connected Shopify store. The rule is
     * {@link MainReconcileRules#DELIVERED_NOT_FULFILLED_SQL} — never re-derive it.
     */
    /**
     * MEDIUM — pieces still reserved / packed / awaiting pickup in Traced on an order that left without Traced's pack /
     * pickup flow (Shopify fulfilled it more than shipped-outside-traced-days ago, its newest forward leg moved and is
     * with the courier or delivered). One alert per order; condition-only (clears once the pieces move — the order's
     * "Shipped outside Traced" action, a release, a cancel); hidden once resolved. The rule is
     * {@link ShippedOutsideTraced#STUCK_PIECES_SQL} — never re-derive it.
     */
    private List<Map<String, Object>> detectShippedOutsideTraced(UUID tid) {
        return new ArrayList<>(new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc).queryForList(
            "SELECT 'shipped_outside_traced' AS type, 'MEDIUM' AS severity, 'order' AS subject_type, " +
            "       s.order_id, s.order_number, min(s.since) AS occurred_at, count(*)::int AS pieces, " +
            "       'shipped_outside_traced:' || s.order_id AS subject_key " +
            "FROM (" + ShippedOutsideTraced.STUCK_PIECES_SQL + ") s " +
            "WHERE NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = :t " +
            "        AND er.exception_type = 'shipped_outside_traced' " +
            "        AND er.subject_key = 'shipped_outside_traced:' || s.order_id) " +
            "GROUP BY s.order_id, s.order_number ORDER BY min(s.since), s.order_id",
            new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("t", tid)
                .addValue("order", null).addValue("days", shippedOutsideDays)));
    }

    /**
     * HIGH — an exchange request ended (closed / rejected / cancelled) while its replacement order is still live: the
     * close couldn't cancel it because the replacement was already packed or handed over
     * (com.traceability.portal.ExchangeReplacementClose — the one rule). One alert per replacement order; condition-only:
     * clears once the order is cancelled (the drawer's "Cancel replacement order" after unpacking), delivered or
     * returned; hidden once resolved.
     */
    private List<Map<String, Object>> detectClosedExchangeReplacementLive(UUID tid) {
        return new ArrayList<>(jdbc.queryForList(
            "SELECT 'closed_exchange_replacement_live' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, rr.id AS request_id, rr.reference, o.status::text AS order_status, " +
            "       COALESCE(rr.closed_at, rr.decided_at, rr.created_at) AS occurred_at, " +
            "       'closed_exchange_replacement_live:' || o.id AS subject_key " +
            "FROM return_requests rr " +
            "JOIN merchant_orders o ON o.tenant_id = rr.tenant_id AND o.external_id LIKE 'internal:exchange:%' " +
            "     AND o.status::text NOT IN ('cancelled', 'delivered', 'returned') " +
            "     AND (o.id IN (SELECT e.outbound_order_id FROM exchanges e WHERE e.tenant_id = rr.tenant_id " +
            "                   AND e.return_request_id = rr.id) OR o.id = rr.replacement_order_id) " +
            "     AND NOT " + com.traceability.portal.ExchangeReplacementClose.leftWarehouseSql("o.id") + " " +
            "WHERE rr.tenant_id = ? AND " + com.traceability.portal.ExchangeReplacementClose.ENDED_WITH_LIVE_REPLACEMENT_SQL +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = rr.tenant_id " +
            "        AND er.exception_type = 'closed_exchange_replacement_live' " +
            "        AND er.subject_key = 'closed_exchange_replacement_live:' || o.id) " +
            "ORDER BY occurred_at, o.id", tid));
    }

    private int shippedOutsideDays = 7;

    /** shipped_outside_traced: Shopify fulfilled the order at least this many days ago. */
    @org.springframework.beans.factory.annotation.Autowired
    public void setShippedOutsideDays(
            @org.springframework.beans.factory.annotation.Value("${traced.shipped-outside-traced.days:7}") int d) {
        this.shippedOutsideDays = d;
    }

    private List<Map<String, Object>> detectDeliveredNotFulfilledInShopify(UUID tid) {
        boolean hasStore = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM stores WHERE tenant_id = ? AND status <> 'disconnected')", Boolean.class, tid));
        if (!hasStore) return List.of();
        List<Map<String, Object>> rows = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc).queryForList(
            "SELECT 'delivered_not_fulfilled_in_shopify' AS type, 'MEDIUM' AS severity, 'order' AS subject_type, " +
            "       d.order_id, d.order_number, d.delivered_at AS occurred_at, d.pieces, " +
            "       'delivered_not_fulfilled_in_shopify:' || d.order_id AS subject_key " +
            "FROM (" + MainReconcileRules.DELIVERED_NOT_FULFILLED_SQL + ") d " +
            "WHERE NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = :t " +
            "        AND er.exception_type = 'delivered_not_fulfilled_in_shopify' " +
            "        AND er.subject_key = 'delivered_not_fulfilled_in_shopify:' || d.order_id)",
            new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("t", tid)
                .addValue("days", deliveredUnfulfilledDays).addValue("lookbackDays", deliveredUnfulfilledLookbackDays));
        return new ArrayList<>(rows);
    }

    /**
     * MEDIUM, condition-only — deleted variants Part B (V293): a variant confirmed deleted in Shopify
     * (catalog.VariantDeletion) with pieces in custody. Their stock can't reach Shopify (its failed claims are
     * failure_class 'variant_deleted' and raise nothing else); the fix is to move them to the live variant
     * (POST /variants/{id}/remap). One per variant; clears when no piece in custody is left on it or the mark clears.
     */
    private List<Map<String, Object>> detectShopifyVariantDeleted(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'shopify_variant_deleted' AS type, 'MEDIUM' AS severity, 'variant' AS subject_type, " +
            "       v.id AS variant_id, v.sku, p.title AS product_title, v.title AS variant_title, " +
            "       (SELECT count(*) FROM pieces dp WHERE dp.variant_id = v.id AND dp.tenant_id = v.tenant_id " +
            "          AND dp.status::text IN " + com.traceability.catalog.VariantDeletion.CUSTODY_STATUSES_SQL + ") AS piece_count, " +
            "       (SELECT count(*) FROM shopify_inventory_adjustments sia WHERE sia.tenant_id = v.tenant_id " +
            "          AND sia.variant_id = v.id AND sia.status = 'failed' AND sia.failure_class = 'variant_deleted') AS failed_updates, " +
            "       v.shopify_deleted_at AS occurred_at, 'shopify_variant_deleted:' || v.id AS subject_key " +
            "FROM variants v JOIN products p ON p.id = v.product_id AND p.tenant_id = v.tenant_id " +
            "WHERE v.tenant_id = ? AND " + com.traceability.catalog.VariantDeletion.deletedSql("v") +
            "  AND " + com.traceability.catalog.VariantDeletion.hasCustodySql("v") + " " +
            "ORDER BY v.shopify_deleted_at, v.id",
            tid);
    }

    private List<Map<String, Object>> detectShopifyLocationInactive(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'shopify_location_inactive' AS type, 'HIGH' AS severity, 'location' AS subject_type, " +
            "       l.id AS location_id, l.name AS location_name, l.shopify_location_state AS location_state, " +
            "       l.shopify_location_state_at AS occurred_at, " +
            "       'shopify_location_inactive:' || l.id || ':' || l.shopify_location_state || ':' || " +
            "       COALESCE(floor(extract(epoch FROM l.shopify_location_state_at))::bigint::text, '0') AS subject_key " +
            "FROM locations l WHERE l.tenant_id = ? AND l.is_fulfillment = true AND l.shopify_sync_status = 'linked' " +
            "  AND l.shopify_location_state <> 'active'",
            tid);
    }

    /**
     * HIGH — drift fix (2026-10-30): a transfer that left the main warehouse left pieces out of its Shopify decrement
     * because their arrival had not reached Shopify (payload.excluded, arrival_unconfirmed / arrival_not_counted). That
     * arrival has applied since, and the pieces are still away from the main warehouse — so Shopify counts them there.
     * Transfers are never re-sent automatically: this names the transfer and the pieces for a person to correct in
     * Shopify, then resolve. One alert per transfer.
     */
    private List<Map<String, Object>> detectTransferStockNotRemoved(UUID tid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT 'transfer_stock_not_removed' AS type, 'HIGH' AS severity, 'transfer' AS subject_type, " +
            "       y.transfer_id, dl.name AS destination_name, " +
            "       string_agg(pc.barcode, ', ' ORDER BY pc.barcode) AS barcodes, COUNT(*) AS piece_count, " +
            "       MIN(y.created_at) AS occurred_at, 'transfer_stock_not_removed:' || y.transfer_id AS subject_key " +
            "FROM transfer_shopify_syncs y " +
            "JOIN transfers t ON t.id = y.transfer_id AND t.tenant_id = y.tenant_id " +
            "JOIN locations dl ON dl.id = t.destination_location_id " +
            "CROSS JOIN LATERAL jsonb_array_elements(COALESCE(y.payload->'excluded', '[]'::jsonb)) x " +
            "JOIN pieces pc ON pc.id = x->>'piece_id' AND pc.tenant_id = y.tenant_id " +
            "WHERE y.tenant_id = ? AND y.kind = 'send' AND x->>'reason' IN " + ArrivalRevisit.REVISIT_REASONS_SQL +
            "  AND pc.current_location_id IS DISTINCT FROM y.location_id " +
            // V296: a departure catch-up took (or is taking) the piece out of Shopify's count — nothing to correct.
            "  AND NOT EXISTS (SELECT 1 FROM transfer_shopify_syncs y WHERE y.tenant_id = pc.tenant_id " +
            "        AND y.transfer_id = t.id AND " + TransferShopifySync.CATCH_UP_LIVE_SQL + " AND jsonb_exists(y.piece_ids, pc.id)) " +
            "  AND pc.status::text NOT IN ('voided') " +
            "  AND EXISTS (SELECT 1 FROM shopify_inventory_adjustments r WHERE r.tenant_id = pc.tenant_id " +
            "        AND r.trigger_type = 'receiving_session' AND r.status = 'applied' AND r.location_id = y.location_id " +
            "        AND r.trigger_id = pc.receipt_id::text AND r.variant_id = pc.variant_id) " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = y.tenant_id " +
            "        AND er.exception_type = 'transfer_stock_not_removed' " +
            "        AND er.subject_key = 'transfer_stock_not_removed:' || y.transfer_id) " +
            "GROUP BY y.transfer_id, dl.name",
            tid);
        if (rows.isEmpty()) return rows;
        // 2026-12-10 (C2): where Main reconcile WRITES for the store, it counts these pieces at Main (their departure
        // never left Shopify) — a hand change in Shopify would be put back by the next run. The wording follows.
        boolean reconcileWrites = mainReconcile != null && mainReconcile.writesFor(tid);
        for (Map<String, Object> r : rows) r.put("reconcile_writes", reconcileWrites);
        return rows;
    }

    /**
     * LOW — Non-Bosta couriers G3: Shopify reported a generic parcel delivered that Traced never scanned out at
     * Pickups. Two cases, one alert type (subject = the shipment):
     *   inferred   — the order was packed: Traced recorded the handover as INFERRED (history source
     *                inferred_handover) and delivered it. Hidden once resolved.
     *   not_packed — the order isn't packed in Traced: nothing moved (held). Clears by itself once it is packed
     *                and the next Shopify update delivers it, or once resolved.
     */
    private List<Map<String, Object>> detectGenericDeliveredWithoutPickup(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'generic_delivered_without_pickup' AS type, 'LOW' AS severity, 'shipment' AS subject_type, " +
            "       x.reason, s.order_id, o.number AS order_number, s.id AS shipment_id, s.tracking_number, " +
            "       s.carrier_name, x.occurred_at, 'generic_delivered_without_pickup:' || s.id AS subject_key " +
            "FROM shipments s " +
            "JOIN warehouse_orders o ON o.id = s.order_id AND o.tenant_id = s.tenant_id " +
            "JOIN LATERAL ( " +
            "    SELECT 'inferred' AS reason, h.occurred_at FROM shipment_status_history h " +
            "    WHERE h.shipment_id = s.id AND h.source = 'inferred_handover' " +
            "    UNION ALL " +
            "    SELECT 'not_packed', max(t.last_seen_at) FROM order_fulfillment_tracking t " +
            "    WHERE s.internal_state = 'created' AND t.tenant_id = s.tenant_id AND t.order_id = s.order_id " +
            "      AND t.shopify_fulfillment_id = s.shopify_fulfillment_id AND t.shipment_status = 'delivered' " +
            "    HAVING count(*) > 0 " +
            "    ORDER BY 2 DESC LIMIT 1) x ON true " +
            "WHERE s.tenant_id = ? AND s.provider = 'generic' AND s.shipment_leg = 'forward' " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'generic_delivered_without_pickup' " +
            "        AND er.subject_key = 'generic_delivered_without_pickup:' || s.id) ",
            tid);
    }

    /**
     * B1 — order.status='cancelled' but the latest FORWARD shipment already reached
     * 'delivered' — the courier delivered it despite the cancellation. Distinct code from
     * {@link #detectCancelledWithLiveShipment} because the remediation is different
     * (reconcile COD / arrange a return, not "cancel the AWB before it's collected").
     * Delivered is terminal, so it never clears by itself: hidden once resolved
     * (exception_resolutions on its subject key), like the other resolution-based types.
     */
    private List<Map<String, Object>> detectCancelledButDelivered(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'cancelled_but_delivered' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       s.id AS shipment_id, s.tracking_number, " +
            "       COALESCE(o.cancel_requested_at, o.shopify_cancel_requested_at, " +
            "                s.last_synced_at, o.created_at) AS occurred_at, " +
            "       'cancelled_but_delivered:order:' || o.id AS subject_key " +
            "FROM merchant_orders o " +
            "JOIN LATERAL ( " +
            "    SELECT id, tracking_number, internal_state, last_synced_at " +
            "    FROM shipments " +
            "    WHERE order_id = o.id AND tenant_id = o.tenant_id AND shipment_leg = 'forward' " +
            // UUIDv4 is not time-ordered — order by created_at, never id.
            "    ORDER BY created_at DESC, id DESC " +
            "    LIMIT 1 " +
            ") s ON true " +
            "WHERE o.tenant_id = ? " +
            "  AND o.status = 'cancelled'::order_status " +
            "  AND s.internal_state = 'delivered'::shipment_internal_state " +
            // Resolved by a manager (COD settled / return arranged) → hidden, like the other
            // resolution-based types. Never clears by itself: delivered is terminal.
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = o.tenant_id " +
            "        AND er.exception_type = 'cancelled_but_delivered' " +
            "        AND er.subject_key = 'cancelled_but_delivered:order:' || o.id) " +
            // 2026-11-04: Shopify cancelled it, Traced couldn't (still not 'cancelled' here), and the newest live
            // waybill was delivered anyway — the same alert, decided from the waybill (SHOPIFY_CANCEL_DELIVERED_SQL).
            // Disjoint from the arm above (status <> 'cancelled'), so one row per order.
            "UNION ALL " +
            "SELECT 'cancelled_but_delivered' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       fl.id AS shipment_id, fl.tracking_number, " +
            "       COALESCE(o.shopify_cancel_requested_at, fl.last_synced_at, o.created_at) AS occurred_at, " +
            "       'cancelled_but_delivered:order:' || o.id AS subject_key " +
            "FROM merchant_orders o " + NEWEST_LIVE_FORWARD_LATERAL +
            "WHERE o.tenant_id = ? AND " + SHOPIFY_CANCEL_DELIVERED_SQL +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = o.tenant_id " +
            "        AND er.exception_type = 'cancelled_but_delivered' " +
            "        AND er.subject_key = 'cancelled_but_delivered:order:' || o.id) ",
            tid, tid);
    }

    private List<Map<String, Object>> detectMissingAwb(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'missing_awb' AS type, 'MEDIUM' AS severity, 'shipment' AS subject_type, " +
            "       s.id AS shipment_id, s.tracking_number, " +
            "       s.awb_print_failed_reason AS failed_reason, " +
            "       s.awb_print_failed_at AS occurred_at, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       'missing_awb:shipment:' || s.id AS subject_key " +
            "FROM shipments s " +
            "JOIN orders o ON o.id = s.order_id AND o.tenant_id = ? " +
            "WHERE s.awb_print_failed_reason IS NOT NULL " +
            "  AND s.tenant_id = ? " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'missing_awb' " +
            "        AND er.subject_key = 'missing_awb:shipment:' || s.id " +
            "        AND er.resolved_at > COALESCE(s.awb_print_failed_at, s.created_at)) ",
            tid, tid);
    }

    private List<Map<String, Object>> detectHighAttempts(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'high_attempts' AS type, 'MEDIUM' AS severity, 'shipment' AS subject_type, " +
            "       s.id AS shipment_id, s.tracking_number, " +
            "       s.number_of_attempts, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       COALESCE(s.last_synced_at, s.created_at) AS occurred_at, " +
            "       'high_attempts:shipment:' || s.id AS subject_key " +
            "FROM shipments s " +
            "JOIN orders o ON o.id = s.order_id AND o.tenant_id = ? " +
            "WHERE s.number_of_attempts >= 2 " +
            "  AND s.internal_state NOT IN ( " +
            "      'delivered'::shipment_internal_state," +
            "      'returned'::shipment_internal_state," +
            "      'lost'::shipment_internal_state," +
            "      'terminated'::shipment_internal_state," +
            "      'cancelled'::shipment_internal_state) " +
            "  AND s.tenant_id = ? " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'high_attempts' " +
            "        AND er.subject_key = 'high_attempts:shipment:' || s.id) ",
            tid, tid);
    }

    private List<Map<String, Object>> detectShopifyEditConflict(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'shopify_edit_conflict' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       o.status::text AS order_status, " +
            "       o.shopify_edit_conflict_diff::text AS diff_json, " +
            "       o.shopify_edit_conflict_at AS occurred_at, " +
            "       'shopify_edit_conflict:order:' || o.id AS subject_key, " +
            // Unpack-order S4: packed and still in the warehouse → the alert offers Pick & Pack's unpack.
            "       (" + PackedOrderService.IN_WAREHOUSE_SQL + ") AS unpackable " +
            "FROM merchant_orders o " +
            "WHERE o.tenant_id = ? " +
            "  AND o.shopify_edit_conflict_at IS NOT NULL " +
            // ClickUp 123ru7v2cc2 (approved 2026-12-01): only while the order isn't packed yet. The columns stay as
            // history; the alert clears once the order left custody (frozen) or its pieces are packed here — then the
            // parcel either matches the order (nothing to do) or repack_needed says so (no double alert).
            "  AND NOT " + OrderLineFreeze.frozenSql("o.id", "o.tenant_id") + " " +
            "  AND NOT " + PackedOrderService.PACKED_HERE_SQL + " " +
            // A cancelled order has nothing left to ship — the edit no longer matters (BRK-48400-EG).
            "  AND NOT " + PackedOrderService.ORDER_CANCELLED_SQL + " " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = o.tenant_id " +
            "        AND er.exception_type = 'shopify_edit_conflict' " +
            "        AND er.subject_key = 'shopify_edit_conflict:order:' || o.id) ",
            tid);
    }

    /**
     * ClickUp 123ru7v2cc2 (approved 2026-12-01) — HIGH repack_needed: a packed order still here whose parcel no longer
     * matches the order (PackedOrderService.REPACK_NEEDED_SQL, read through RepackNeeded). Condition-only. The subject
     * key carries the needed-contents signature: one mismatch is emailed once (exception_notifications dedups on it),
     * a later edit that changes what the order needs is a new alert.
     */
    private List<Map<String, Object>> detectRepackNeeded(UUID tid) {
        List<RepackNeeded.Order> orders = RepackNeeded.list(jdbc, tid);
        if (orders.isEmpty()) return new ArrayList<>();
        Map<UUID, RepackNeeded.Order> byId = new LinkedHashMap<>();
        orders.forEach(o -> byId.put(o.orderId(), o));
        List<Map<String, Object>> out = jdbc.queryForList(
            "SELECT 'repack_needed' AS type, 'HIGH' AS severity, 'order' AS subject_type, " +
            "       o.id AS order_id, o.number AS order_number, o.status::text AS order_status " +
            "FROM merchant_orders o WHERE o.tenant_id = ? AND o.id = ANY(?::uuid[])",
            tid, byId.keySet().toArray(new UUID[0]));
        for (Map<String, Object> m : out) {
            RepackNeeded.Order o = byId.get((UUID) m.get("order_id"));
            m.put("occurred_at", o.since() == null ? null : java.sql.Timestamp.from(o.since()));
            m.put("subject_key", "repack_needed:order:" + o.orderId() + ":" + o.signature());
            if (o.change() != null) m.put("repackChange", o.change());
        }
        return out;
    }

    /**
     * 15th detector: piece stuck in return_in_transit with no warehouse intake scan.
     *
     * Fires when a piece has been at return_in_transit for more than
     * return_in_transit_stuck_days without receiving a return_received event.
     *
     * Does NOT deduplicate with detectStuck (subject=shipment, type=stuck_shipment)
     * or detectNeverReceived (fires only after shipment reaches 'returned' state).
     * These are different subjects and exception types — co-firing is correct.
     */
    private List<Map<String, Object>> detectReturnInTransitStuck(UUID tid, int stuckDays) {
        return jdbc.queryForList(
            "SELECT 'return_in_transit_stuck' AS type, 'HIGH' AS severity, 'piece' AS subject_type, " +
            "       p.id AS piece_id, p.barcode, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       s.tracking_number, " +
            "       p.last_event_at AS occurred_at, " +
            "       'return_in_transit_stuck:piece:' || p.id AS subject_key " +
            "FROM pieces p " +
            "JOIN allocations a  ON a.piece_id      = p.id " +
            "                    AND a.status        IN ('active','packed') " +
            "JOIN order_items oi ON oi.id            = a.order_item_id " +
            "JOIN orders o       ON o.id             = oi.order_id " +
            "JOIN shipments s    ON s.order_id       = o.id AND s.shipment_leg = 'forward' " +
            "WHERE p.tenant_id  = ? " +
            "  AND s.tenant_id  = ? " +
            "  AND " + ReturnCaseRules.returnInTransitStuckSql("?", "?") +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id      = p.tenant_id " +
            "        AND er.exception_type = 'return_in_transit_stuck' " +
            "        AND er.subject_key    = 'return_in_transit_stuck:piece:' || p.id " +
            "        AND er.resolved_at    > now() - interval '7 days') ",
            tid, tid, stuckDays, tid);
    }

    /**
     * FR-24: a piece scanned into a return session that resolved to 'mismatch' —
     * either a legal-scan piece the operator flagged as "not the real piece", or an
     * ours-but-illegal-state piece (never eligible for restock/damage) explicitly
     * resolved via the mismatch release valve. Derived from return_session_items,
     * same NOT EXISTS/exception_resolutions suppression pattern as every other
     * detector — no separate persistence for this exception type.
     */
    /**
     * V247 (Q2, approved 2026-11-27): an unexpected piece (illegal-state scan — not at return_pending_inspection) was
     * still undecided when its return session closed; close() marked it 'needs_review'. One alert per item, condition
     * only: it clears when a manager settles the item — links it to the untracked unit it is, or marks it "Not the real
     * piece" (the disposition leaves 'needs_review') — or resolves the alert ("nothing to do", exception_resolutions).
     */
    private List<Map<String, Object>> detectReturnNeedsReview(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'return_needs_review' AS type, 'MEDIUM' AS severity, 'piece' AS subject_type, " +
            "       p.id AS piece_id, p.barcode, COALESCE(p.short_code, p.barcode) AS piece_code, " +
            "       pr.title AS product_title, v.title AS variant_title, p.status::text AS piece_status, " +
            "       rsi.session_id, rsi.disposition_at AS occurred_at, " +
            "       'return_needs_review:item:' || rsi.id AS subject_key " +
            "FROM return_session_items rsi " +
            "JOIN pieces p ON p.id = rsi.piece_id AND p.tenant_id = rsi.tenant_id " +
            "JOIN variants v ON v.id = p.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE rsi.tenant_id = ? AND rsi.disposition = 'needs_review' " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = rsi.tenant_id " +
            "        AND er.exception_type = 'return_needs_review' " +
            "        AND er.subject_key = 'return_needs_review:item:' || rsi.id) ",
            tid);
    }

    /**
     * Defect replacement S5 (approved 2026-11-28): the replacement of a live exchange was DELIVERED and its piece came
     * back in Scan returns — the customer didn't get it (a courier swap). Read from the scan's return_received piece
     * event ({@code metadata.outgoing_exchange.delivered}, ReturnGradingHints — decided once, at the scan), one alert
     * per scan, condition-only: it clears when the exchange is no longer live (its request refunded / exchanged /
     * closed, or a dashboard exchange settled) or a manager resolves it (exception_resolutions). order_id = the
     * exchange's ORIGINAL order (the request's order, else the exchanges row's matched order).
     */
    private List<Map<String, Object>> detectExchangeReplacementReturned(UUID tid) {
        String ox = "pe.metadata->'" + ReturnGradingHints.META_KEY + "'";
        return jdbc.queryForList(
            "SELECT 'exchange_replacement_returned' AS type, 'MEDIUM' AS severity, 'piece' AS subject_type, " +
            "       p.id AS piece_id, COALESCE(p.short_code, p.barcode) AS piece_code, " +
            "       pr.title AS product_title, v.title AS variant_title, " +
            "       rr.id AS request_id, rr.reference, COALESCE(rr.order_id, x.matched_order_id) AS order_id, " +
            "       (SELECT mo.number FROM merchant_orders mo WHERE mo.tenant_id = pe.tenant_id " +
            "          AND mo.id = COALESCE(rr.order_id, x.matched_order_id)) AS order_number, " +
            "       (SELECT mo.number FROM merchant_orders mo WHERE mo.tenant_id = pe.tenant_id " +
            "          AND mo.id = (" + ox + "->>'order_id')::uuid) AS replacement_number, " +
            "       pe.occurred_at, 'exchange_replacement_returned:event:' || pe.id AS subject_key " +
            "FROM piece_events pe " +
            "JOIN pieces p ON p.id = pe.piece_id AND p.tenant_id = pe.tenant_id " +
            "JOIN variants v ON v.id = p.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "LEFT JOIN return_requests rr ON rr.id = (" + ox + "->>'request_id')::uuid AND rr.tenant_id = pe.tenant_id " +
            "LEFT JOIN exchanges x ON x.id = (" + ox + "->>'exchange_id')::uuid AND x.tenant_id = pe.tenant_id " +
            "WHERE pe.tenant_id = ? AND pe.event_type = 'return_received' " +
            "  AND (pe.metadata->'" + ReturnGradingHints.META_KEY + "') IS NOT NULL AND (" + ox + "->>'delivered')::boolean " +
            "  AND ((rr.id IS NOT NULL AND " + ReturnGradingHints.REQUEST_LIVE_SQL + ") " +
            "    OR (rr.id IS NULL AND x.id IS NOT NULL AND " + ReturnGradingHints.EXCHANGE_LIVE_SQL + ")) " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = pe.tenant_id " +
            "        AND er.exception_type = 'exchange_replacement_returned' " +
            "        AND er.subject_key = 'exchange_replacement_returned:event:' || pe.id) ",
            tid);
    }

    private List<Map<String, Object>> detectReturnSessionMismatch(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'return_mismatch' AS type, 'MEDIUM' AS severity, 'piece' AS subject_type, " +
            "       p.id AS piece_id, p.barcode, " +
            "       rsi.session_id, " +
            "       rsi.disposition_at AS occurred_at, " +
            "       'return_mismatch:item:' || rsi.id AS subject_key " +
            "FROM return_session_items rsi " +
            "JOIN pieces p ON p.id = rsi.piece_id AND p.tenant_id = ? " +
            "WHERE rsi.tenant_id = ? " +
            "  AND rsi.disposition = 'mismatch' " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = rsi.tenant_id " +
            "        AND er.exception_type = 'return_mismatch' " +
            "        AND er.subject_key = 'return_mismatch:item:' || rsi.id) ",
            tid, tid);
    }

    /**
     * FR-EXCHANGE Phase 1: a Bosta-direct exchange upserted at ingest (§ExchangeIngestService)
     * that still needs its outbound/inbound descriptions mapped to catalog variants before
     * it can enter Fulfill/Returns. No exception_resolutions row is written by the mapping
     * step — mapping flips exchanges.status away from 'needs_mapping', which removes the row
     * from this query directly, so no separate resolution/suppression bookkeeping is needed
     * (same self-resolving pattern as detectGuidedUnpack).
     */
    private List<Map<String, Object>> detectExchangeNeedsMapping(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'exchange_needs_mapping' AS type, 'MEDIUM' AS severity, 'exchange' AS subject_type, " +
            "       e.id AS exchange_id, e.tracking_number, " +
            "       e.outbound_description, e.inbound_description, " +
            "       e.created_at AS occurred_at, " +
            "       'exchange_needs_mapping:' || e.id AS subject_key " +
            "FROM exchanges e " +
            // Step 5c: a row Traced booked from a return request is mapped by the booking itself.
            "WHERE e.tenant_id = ? AND " + ReturnCaseRules.EXCHANGE_NEEDS_MAPPING_SQL,
            tid);
    }

    /**
     * FR-EXCHANGE Phase 3/4: the exchange's forward shipment (created at pack) has
     * reported a {@code state.value} the interpreter doesn't recognize yet
     * (ExchangeStateInterpreter FAIL-SAFE DEFAULT — see its javadoc). No transition was
     * applied; {@code raw} was still refreshed on every webhook, so this reads the
     * latest-known value straight off the shipment row rather than a separately stored
     * flag. Self-resolving (same pattern as detectExchangeNeedsMapping): once a future
     * pass adds the value to the interpreter's vocabulary and a later webhook re-reports
     * it (or the same value is re-fetched), the next webhook applies a real transition and
     * this query stops matching — no exception_resolutions bookkeeping needed.
     */
    /** ExchangeStateInterpreter.KNOWN_FORWARD_LEG_STATES as a SQL list — never a copy of the values. */
    private static final String KNOWN_EXCHANGE_STATES_SQL =
        com.traceability.integrations.bosta.ExchangeStateInterpreter.KNOWN_FORWARD_LEG_STATES.stream()
            .sorted().map(v -> "'" + v.replace("'", "''") + "'")
            .collect(java.util.stream.Collectors.joining(", "));

    /**
     * D4 (2026-12-02) — HIGH: Bosta is holding an exchange's returned item. A Bosta exchange (type 30) forward leg whose
     * most recent completed timeline step is "on_hold" (ExchangeStateInterpreter.onHoldSql — the one reading of it):
     * after the doorstep swap the merchant refused the item the courier brought back (Bosta's state.exception: "Business
     * refused to receive the shipment"), so Bosta keeps it. Delivered or not, the leg itself doesn't move (D3 / the
     * interpreter); this is the only signal. One alert per shipment (subject_key per shipment — the immediate email is
     * sent once through exception_notifications); clears when Bosta's timeline moves past on_hold; a manager can
     * resolve it (keyed on the shipment). Carries Bosta's latest exception reason.
     */
    private List<Map<String, Object>> detectExchangeReturnRefused(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'exchange_return_refused' AS type, 'HIGH' AS severity, 'shipment' AS subject_type, " +
            "       s.id AS shipment_id, s.tracking_number, s.order_id, o.number AS order_number, " +
            "       s.internal_state::text AS leg_state, " +
            "       s.raw #>> '{state,exception,-1,reason}' AS bosta_reason, " +
            "       s.last_synced_at AS occurred_at, " +
            "       'exchange_return_refused:' || s.id AS subject_key " +
            "FROM shipments s " +
            "LEFT JOIN merchant_orders o ON o.id = s.order_id AND o.tenant_id = s.tenant_id " +
            "WHERE s.tenant_id = ? AND s.provider = 'bosta' AND s.shipment_leg = 'forward' " +
            "  AND s.raw #>> '{type,code}' = '" + com.traceability.integrations.bosta.ExchangeDeliveredLeg.EXCHANGE_TYPE_CODE + "' " +
            "  AND " + com.traceability.integrations.bosta.ExchangeStateInterpreter.onHoldSql("s.raw") + " " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'exchange_return_refused' " +
            "        AND er.subject_key = 'exchange_return_refused:' || s.id) " +
            "ORDER BY s.last_synced_at, s.id", tid);
    }

    private List<Map<String, Object>> detectExchangeUnmappedState(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'exchange_unmapped_state' AS type, 'MEDIUM' AS severity, 'exchange' AS subject_type, " +
            "       e.id AS exchange_id, e.tracking_number, e.outbound_order_id AS order_id, " +
            "       s.raw #>> '{state,value}' AS unmapped_state_value, " +
            "       s.last_synced_at AS occurred_at, " +
            "       'exchange_unmapped_state:' || e.id AS subject_key " +
            "FROM exchanges e " +
            "JOIN shipments s ON s.order_id = e.outbound_order_id AND s.shipment_leg = 'forward' " +
            "WHERE e.tenant_id = ? AND s.tenant_id = ? " +
            "  AND s.raw #>> '{state,value}' IS NOT NULL " +
            "  AND lower(trim(s.raw #>> '{state,value}')) NOT IN (" + KNOWN_EXCHANGE_STATES_SQL + ") " +
            // S3b: a leg only advanced at commit (no Bosta update since) — its state came from the interpreter.
            "  AND NOT " + ExchangeLegAdvancer.advancedAtCommitOnlySql("s"),
            tid, tid);
    }

    /**
     * Deleted-in-Bosta slice 4 — a forward leg confirmed deleted in Bosta while pieces of its order are
     * awaiting_pickup or with_courier: BostaDeletionService kept its state (recovery is slice 6). HIGH,
     * CRITICAL once a piece is with_courier; lists the pieces. Clears when no such piece is left; a manager
     * can resolve it (keyed on the shipment).
     */
    private List<Map<String, Object>> detectWaybillDeletedInBosta(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'waybill_deleted_in_bosta' AS type, " +
            "       CASE WHEN bool_or(p.status = 'with_courier') THEN 'CRITICAL' ELSE 'HIGH' END AS severity, " +
            "       'shipment' AS subject_type, s.id AS shipment_id, s.tracking_number, " +
            "       o.id AS order_id, o.number AS order_number, s.provider_deleted_at AS occurred_at, " +
            "       string_agg(COALESCE(p.short_code, p.barcode) || ' (' || p.status::text || ')', ', ' " +
            "                  ORDER BY COALESCE(p.short_code, p.barcode)) AS pieces, " +
            "       'waybill_deleted_in_bosta:shipment:' || s.id AS subject_key " +
            "FROM shipments s " +
            "JOIN warehouse_orders o ON o.id = s.order_id AND o.tenant_id = s.tenant_id " +
            "JOIN order_items oi ON oi.order_id = o.id " +
            "JOIN allocations a ON a.order_item_id = oi.id AND a.status <> 'released' " +
            "JOIN pieces p ON p.id = a.piece_id AND p.status IN ('awaiting_pickup', 'with_courier') " +
            "WHERE s.tenant_id = ? AND s.provider = 'bosta' AND s.shipment_leg = 'forward' " +
            "  AND s.provider_deleted_at IS NOT NULL " +
            "  AND NOT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'waybill_deleted_in_bosta' " +
            "        AND er.subject_key = 'waybill_deleted_in_bosta:shipment:' || s.id) " +
            "GROUP BY s.id, s.tracking_number, o.id, o.number, s.provider_deleted_at " +
            // A cancelled order whose pieces are still in the warehouse is never "book a new waybill" (ClickUp
            // 123ru7v3m7g): guided_unpack says unpack it. A piece already with the courier still raises it.
            "HAVING bool_or(p.status = 'with_courier') OR NOT bool_or(" + PackedOrderService.ORDER_CANCELLED_SQL + ")",
            tid);
    }

    private List<Map<String, Object>> detectMissingProviderId(UUID tid) {
        return jdbc.queryForList(
            "SELECT 'missing_provider_id' AS type, 'MEDIUM' AS severity, 'shipment' AS subject_type, " +
            "       s.id AS shipment_id, s.tracking_number, " +
            "       o.id AS order_id, o.number AS order_number, " +
            "       s.created_at AS occurred_at, " +
            "       'missing_provider_id:shipment:' || s.id AS subject_key " +
            "FROM shipments s " +
            "JOIN orders o ON o.id = s.order_id " +
            "WHERE s.tenant_id = ? " +
            "  AND s.provider_id_fetch_failed = true " +
            "  AND s.provider_delivery_id IS NULL " +
            "  AND s.internal_state NOT IN ( " +
            "      'delivered'::shipment_internal_state, " +
            "      'returned'::shipment_internal_state, " +
            "      'lost'::shipment_internal_state, " +
            "      'terminated'::shipment_internal_state, " +
            "      'cancelled'::shipment_internal_state) " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM exception_resolutions er " +
            "      WHERE er.tenant_id = s.tenant_id " +
            "        AND er.exception_type = 'missing_provider_id' " +
            "        AND er.subject_key = 'missing_provider_id:shipment:' || s.id) ",
            tid);
    }

    // ── Enrichment ────────────────────────────────────────────────────────────

    private void enrich(Map<String, Object> item) {
        String type = (String) item.get("type");
        String clearsWhen = CONDITION_ONLY.get(type);
        if (clearsWhen != null) item.put("clearsWhen", clearsWhen);
        switch (type) {
            case "lost" -> {
                String b = str(item, "barcode");
                item.put("descriptionEn", "Piece " + b + " is marked as lost by the courier");
                item.put("descriptionAr", "القطعة " + b + " مُسجَّلة كمفقودة لدى شركة الشحن");
                item.put("suggestedAction", "confirm_write_off");
                item.put("actionUrl", ordersUrl(item));
            }
            case "void_hold_sync_failed" -> {
                if ("plan_hold".equals(item.get("trigger_type"))) {
                    // Kashier S7b: a plan hold's main-warehouse decrease didn't confirm / was refused / wasn't sent.
                    boolean ambiguous = "failed_ambiguous".equals(item.get("live_status"));
                    item.put("descriptionEn", ambiguous
                        ? "Shopify didn't confirm the stock decrease for pieces held by your plan — check the main warehouse quantities in Shopify; it won't be sent again"
                        : "The stock decrease for pieces held by your plan didn't reach Shopify — Traced and Shopify inventory have diverged");
                    item.put("descriptionAr", ambiguous
                        ? "لم يؤكد Shopify خفض المخزون للقطع المحجوزة بسبب باقتك — راجع كميات المستودع الرئيسي في Shopify؛ لن يُعاد الإرسال"
                        : "لم يصل خفض المخزون للقطع المحجوزة بسبب باقتك إلى Shopify — اختلف مخزون Traced عن Shopify");
                    item.put("suggestedAction", "verify_shopify_inventory");
                    item.put("actionUrl", "/settings?tab=billing");
                    return;
                }
                if ("transfer_out".equals(item.get("trigger_type"))) {
                    // Issue 2: a transfer's main-warehouse decrement didn't confirm.
                    boolean ambiguous = "failed_ambiguous".equals(item.get("live_status"));
                    item.put("descriptionEn", ambiguous
                        ? "Shopify didn't confirm the stock decrease for a transfer — check the main warehouse quantities in Shopify before doing anything"
                        : "Shopify refused the stock decrease for a transfer — Traced and Shopify inventory have diverged");
                    item.put("descriptionAr", ambiguous
                        ? "لم يؤكد Shopify خفض المخزون لعملية نقل — راجع كميات المستودع الرئيسي في Shopify قبل أي إجراء"
                        : "رفض Shopify خفض المخزون لعملية نقل — اختلف مخزون Traced عن Shopify");
                    item.put("suggestedAction", "verify_shopify_inventory");
                    item.put("actionUrl", "/transfers/" + item.get("trigger_id"));
                    return;
                }
                String b = str(item, "barcode");
                String triggerType = str(item, "trigger_type");
                String claimStatus = str(item, "claim_status");
                if ("failed_ambiguous".equals(claimStatus) || "skipped".equals(claimStatus)) {
                    // Piece sync (2026-10-10): nobody can tell what Shopify holds — never re-sent.
                    boolean skipped = "skipped".equals(claimStatus);
                    item.put("descriptionEn", skipped
                        ? "Traced can't tell whether Shopify still counts piece " + b
                            + " — check its quantity in Shopify; nothing was sent"
                        : "Shopify didn't confirm the stock update for piece " + b
                            + " — check its quantity in Shopify before doing anything; it won't be sent again");
                    item.put("descriptionAr", skipped
                        ? "لا يستطيع Traced التأكد مما إذا كان Shopify ما زال يحتسب القطعة " + b
                            + " — راجع كميتها في Shopify؛ لم يُرسل شيء"
                        : "لم يؤكد Shopify تحديث المخزون للقطعة " + b
                            + " — راجع كميتها في Shopify قبل أي إجراء؛ لن يُعاد الإرسال");
                    item.put("suggestedAction", "verify_shopify_inventory");
                    item.put("actionUrl", b != null ? "/lookup?q=" + b : "/lookup");
                    return;
                }
                String label = "hold_enter".equals(triggerType) || "hold_exit".equals(triggerType) ? "hold"
                    : "exchange_dispatch".equals(triggerType) ? "exchange replacement"
                    : "damage_move".equals(triggerType) || "damage_restore".equals(triggerType)
                        || "damaged_restore_increment".equals(triggerType) ? "damage"
                    : "piece_write_off".equals(triggerType) || "piece_write_off_return".equals(triggerType) ? "adjustment"
                    : "piece_sold".equals(triggerType) || "piece_sold_return".equals(triggerType) ? "sale"
                    : "void";
                String labelAr = "hold_enter".equals(triggerType) || "hold_exit".equals(triggerType) ? "التعليق"
                    : "exchange_dispatch".equals(triggerType) ? "خصم قطعة الاستبدال"
                    : "damage_move".equals(triggerType) || "damage_restore".equals(triggerType)
                        || "damaged_restore_increment".equals(triggerType) ? "التلف"
                    : "piece_write_off".equals(triggerType) || "piece_write_off_return".equals(triggerType) ? "التعديل"
                    : "piece_sold".equals(triggerType) || "piece_sold_return".equals(triggerType) ? "البيع"
                    : "الإلغاء";
                item.put("descriptionEn", "Shopify " + label + " sync failed for piece " + b
                    + " — Traced and Shopify inventory have diverged");
                item.put("descriptionAr", "فشلت مزامنة " + labelAr
                    + " مع Shopify للقطعة " + b + " — تعارض بين مخزون Traced ومخزون Shopify");
                item.put("suggestedAction", "manual_repush");
                item.put("actionUrl", b != null ? "/lookup?q=" + b : "/lookup");
            }
            case "inventory_increment_sync_failed" -> {
                String kind = str(item, "kind");
                long units = ((Number) item.get("units")).longValue();
                long variants = ((Number) item.get("variant_count")).longValue();
                long claims = ((Number) item.get("claim_count")).longValue();
                String since = item.get("occurred_at") != null
                    ? item.get("occurred_at").toString().substring(0, 10) : "";
                if ("setup".equals(kind)) {
                    IncrementRecoveryRules.SetupProblem problem =
                        IncrementRecoveryRules.SetupProblem.valueOf(str(item, "problem"));
                    item.put("descriptionEn", problem.fixEn + " — " + claims + " stock update(s) (" + units
                        + " units) are waiting to reach Shopify");
                    item.put("descriptionAr", problem.fixAr + " — " + claims + " تحديث مخزون (" + units
                        + " وحدة) بانتظار الوصول إلى Shopify");
                    item.put("suggestedAction", problem == IncrementRecoveryRules.SetupProblem.LOCATION_NOT_LINKED
                        ? "link_shopify_location" : "reconnect_shopify");
                    item.put("actionUrl", problem == IncrementRecoveryRules.SetupProblem.LOCATION_NOT_LINKED
                        ? "/settings?tab=locations" : "/settings?tab=connections");
                } else if ("gave_up".equals(kind)) {
                    item.put("descriptionEn", units + " units across " + variants
                        + " variants could not be sent to Shopify after retrying — check these variants in Shopify");
                    item.put("descriptionAr", "تعذّر إرسال " + units + " وحدة عبر " + variants
                        + " متغيرات إلى Shopify بعد إعادة المحاولة — راجع هذه المتغيرات في Shopify");
                    item.put("suggestedAction", "manual_repush");
                    item.put("actionUrl", "/inventory?tab=ledger");
                } else if ("stock_take_seed_overlap".equals(kind)) {
                    item.put("descriptionEn", "A stock-take write-off of " + units + " units across " + variants
                        + " variants may already have reached Shopify when the warehouse was linked and the stock "
                        + "seed ran — Shopify may count those write-offs twice. Check these variants in Shopify.");
                    item.put("descriptionAr", "قد يكون شطب الجرد لـ " + units + " وحدة عبر " + variants
                        + " متغيرات قد وصل إلى Shopify عند ربط المستودع وتشغيل المزامنة الأولية للمخزون — قد يُحتسب "
                        + "الشطب مرتين في Shopify. راجع هذه المتغيرات في Shopify.");
                    item.put("suggestedAction", "manual_reconcile");
                    item.put("actionUrl", "/stock-take/" + item.get("session_id") + "/review");
                } else {
                    item.put("descriptionEn", units + " units across " + variants
                        + " variants received in Traced never reached Shopify (since " + since + "). "
                        + "Reconcile manually — do not replay; the seed pushes current stock.");
                    item.put("descriptionAr", units + " وحدة عبر " + variants
                        + " متغيرات استُلمت في Traced ولم تصل إلى Shopify (منذ " + since + "). "
                        + "سوِّها يدويًا — لا تُعِد إرسالها؛ الإعداد الأولي يرسل المخزون الحالي.");
                    item.put("suggestedAction", "manual_reconcile");
                    item.put("actionUrl", "/inventory?tab=ledger");
                }
            }
            case "never_received" -> {
                String b = str(item, "barcode");
                item.put("descriptionEn", "Piece " + b + " from a returned shipment was never scanned back in");
                item.put("descriptionAr", "القطعة " + b + " من شحنة مرتجعة لم يتم استلامها في المستودع");
                item.put("suggestedAction", "intake_or_write_off");
                item.put("actionUrl", "/returns");
            }
            case "unmatched_delivery" -> {
                String t = str(item, "tracking_number");
                String r = str(item, "business_reference");
                if (ShipmentLinkService.REASON_ACTIVE_FORWARD_LEG.equals(item.get("match_reason"))) {
                    if (com.traceability.integrations.bosta.ActiveForwardLegCheckJob.OLD_DELIVERY_LIVE.equals(item.get("relink_outcome"))) {
                        item.put("descriptionEn", "Order " + r + " has two Bosta waybills: its linked waybill is still live in Bosta,"
                            + " and the new one " + t + " isn't linked. Cancel the one that isn't shipping in Bosta");
                        item.put("descriptionAr", "الطلب " + r + " له بوليصتان في بوسطة: البوليصة المربوطة ما زالت قائمة في بوسطة،"
                            + " والجديدة " + t + " غير مربوطة. ألغِ في بوسطة البوليصة التي لن تُشحن");
                    } else {
                        item.put("descriptionEn", "Bosta delivery " + t + " belongs to order " + r
                            + ", which already has another Bosta waybill — not linked");
                        item.put("descriptionAr", "شحنة بوسطة " + t + " تخص الطلب " + r
                            + "، وله بوليصة بوسطة أخرى بالفعل — لم تُربط");
                    }
                    item.put("suggestedAction", "check_in_bosta");
                    item.put("actionUrl", "/shipments/unlinked");
                    break;
                }
                item.put("descriptionEn", "Bosta delivery " + t + " could not be matched to an order");
                item.put("descriptionAr", "شحنة بوسطة " + t + " لم يتم ربطها بطلب");
                item.put("suggestedAction", "manual_link");
                item.put("actionUrl", "/shipments/unlinked");
            }
            case "bosta_discovery_failed" -> {
                String t = str(item, "tracking_number");
                item.put("descriptionEn", "Bosta delivery " + t
                    + " could not be fetched from Bosta after repeated tries — it has not reached Traced");
                item.put("descriptionAr", "تعذّر جلب شحنة بوسطة " + t
                    + " من بوسطة بعد عدة محاولات — لم تصل إلى Traced");
                item.put("suggestedAction", "check_in_bosta");
                item.put("actionUrl", "/shipments/unlinked");
            }
            case "fulfillment_link_problem" -> {
                String n = str(item, "order_number");
                String t = str(item, "tracking_number");
                String r = str(item, "link_reason");
                boolean gaveUp = "gave_up".equals(str(item, "link_status"));
                item.put("descriptionEn", "Order " + n + ": Shopify says it shipped with Bosta " + t
                    + (gaveUp ? ", but Bosta can't find that delivery" : ", but Traced won't link it: " + r));
                item.put("descriptionAr", "الطلب " + n + ": شوبيفاي يقول إنه شُحن مع بوسطة " + t
                    + (gaveUp ? "، لكن بوسطة لا تجد هذه الشحنة" : "، لكن Traced لن يربطها: " + r));
                item.put("suggestedAction", "check_in_bosta");
                item.put("actionUrl", ordersUrl(item));
            }
            case "generic_bosta_conflict" -> {
                String t = str(item, "tracking_number");
                if ("pack_scan".equals(item.get("source"))) {
                    String n = str(item, "order_number");
                    String c = str(item, "carrier_name");
                    item.put("descriptionEn", "Order " + n + " is packed for " + (c != null ? c : "another carrier")
                        + ", but Bosta waybill " + t + " was scanned on it — Traced didn't link it. Check which carrier"
                        + " really has the parcel");
                    item.put("descriptionAr", "الطلب " + n + " مغلّف لـ " + (c != null ? c : "شركة شحن أخرى")
                        + "، لكن مُسحت عليه بوليصة بوسطة " + t + " — لم يربطها Traced. تأكد أي شركة لديها الطرد فعلًا");
                    item.put("suggestedAction", "check_carrier");
                    item.put("actionUrl", ordersUrl(item));
                    break;
                }
                String r = str(item, "business_reference");
                item.put("descriptionEn", "Bosta delivery " + t + " (" + r + ") belongs to an order already shipped with another"
                    + " carrier — Traced didn't link it. Check which carrier really has the parcel");
                item.put("descriptionAr", "شحنة بوسطة " + t + " (" + r + ") تخص طلبًا شُحن بالفعل مع شركة شحن أخرى"
                    + " — لم يربطها Traced. تأكد أي شركة لديها الطرد فعلًا");
                item.put("suggestedAction", "check_carrier");
                item.put("actionUrl", "/shipments/unlinked");
            }
            case "generic_multiple_parcels" -> {
                String n = str(item, "order_number");
                String c = str(item, "carrier_name");
                item.put("descriptionEn", "Order " + n + " has more than one parcel in Shopify"
                    + (c != null ? " (" + c + ")" : "") + " — Traced tracks only the first one");
                item.put("descriptionAr", "الطلب " + n + " له أكثر من طرد في شوبيفاي"
                    + (c != null ? " (" + c + ")" : "") + " — Traced يتابع الطرد الأول فقط");
                item.put("suggestedAction", "review_order");
                item.put("actionUrl", ordersUrl(item));
            }
            case "tracking_changed_after_custody" -> {
                String n = str(item, "order_number"), was = str(item, "old_tracking_number"), now = str(item, "new_tracking_number");
                boolean pickup = "pickup_session".equals(str(item, "reason"));
                item.put("descriptionEn", "Order " + n + ": the tracking number was changed in Shopify (" + was + " → " + now + ") "
                    + (pickup ? "while the parcel is in an open pickup session" : "after the parcel left the warehouse")
                    + " — Traced kept " + was);
                item.put("descriptionAr", "الطلب " + n + ": تغيّر رقم التتبع في شوبيفاي (" + was + " ← " + now + ") "
                    + (pickup ? "والطرد في جلسة استلام مفتوحة" : "بعد خروج الطرد من المخزن")
                    + " — أبقى Traced الرقم " + was);
                item.put("suggestedAction", "review_order");
                item.put("actionUrl", ordersUrl(item));
            }
            case "tracking_change_needs_review" -> {
                String n = str(item, "order_number"), was = str(item, "old_tracking_number"), now = str(item, "new_tracking_number");
                String why = str(item, "reason");
                boolean taken = "key_taken".equals(why), live = "old_delivery_live".equals(why);
                item.put("descriptionEn", "Order " + n + ": Shopify shows a different " + (live ? "waybill" : "tracking number")
                    + " (" + now + ") — "
                    + (taken ? "it is already another shipment's"
                       : live ? "the old waybill " + was + " is still live in Bosta. Cancel it in Bosta and Traced switches"
                       : "more than one new number, Traced didn't guess")
                    + "; Traced kept " + was);
                item.put("descriptionAr", "الطلب " + n + ": شوبيفاي يعرض " + (live ? "بوليصة مختلفة" : "رقم تتبع مختلفاً")
                    + " (" + now + ") — "
                    + (taken ? "هذا الرقم لشحنة أخرى"
                       : live ? "البوليصة القديمة " + was + " ما زالت فعّالة في Bosta. ألغِها في Bosta وسيبدّل Traced"
                       : "أكثر من رقم جديد، ولم يخمّن Traced")
                    + "؛ أبقى Traced الرقم " + was);
                item.put("suggestedAction", "review_order");
                item.put("actionUrl", ordersUrl(item));
            }
            case "shipped_without_scan" -> {
                String n = str(item, "order_number"), tn = str(item, "tracking_number"), was = str(item, "old_tracking_number");
                item.put("descriptionEn", "Order " + n + ": waybill " + tn + " left with items Traced never scanned"
                    + " (it replaced " + was + ", whose parcel was taken apart) — check stock");
                item.put("descriptionAr", "الطلب " + n + ": البوليصة " + tn + " خرجت بقطع لم يمسحها Traced"
                    + " (حلّت محل " + was + " التي فُكّ طردها) — راجع المخزون");
                item.put("suggestedAction", "review_order");
                item.put("actionUrl", ordersUrl(item));
            }
            case "superseded_waybill_moving" -> {
                String n = str(item, "order_number"), was = str(item, "old_tracking_number"), now = str(item, "new_tracking_number");
                item.put("descriptionEn", "Order " + n + ": the old Bosta waybill " + was + " is moving at Bosta ("
                    + str(item, "superseded_last_state") + ") although Shopify replaced it with " + now
                    + " — check which parcel the courier has");
                item.put("descriptionAr", "الطلب " + n + ": بوليصة Bosta القديمة " + was + " تتحرك في Bosta ("
                    + str(item, "superseded_last_state") + ") رغم أن شوبيفاي استبدلها بـ " + now
                    + " — تحقّق من الطرد الذي مع المندوب");
                item.put("suggestedAction", "review_order");
                item.put("actionUrl", ordersUrl(item));
            }
            case "tracking_changed_relabel" -> {
                String n = str(item, "order_number"), was = str(item, "old_tracking_number"), now = str(item, "new_tracking_number");
                item.put("descriptionEn", "Order " + n + ": the tracking number changed in Shopify (" + was + " → " + now
                    + ") — the parcel still carries the old waybill. Put the new waybill on it");
                item.put("descriptionAr", "الطلب " + n + ": تغيّر رقم التتبع في شوبيفاي (" + was + " ← " + now
                    + ") — الطرد ما زال يحمل البوليصة القديمة. ضع البوليصة الجديدة عليه");
                item.put("suggestedAction", "review_order");
                item.put("actionUrl", ordersUrl(item));
            }
            case "generic_fulfillment_cancelled" -> {
                String n = str(item, "order_number");
                String c = str(item, "carrier_name");
                item.put("descriptionEn", "Order " + n + ": the " + (c != null ? c : "carrier")
                    + " fulfillment was cancelled in Shopify after the order was packed — Traced kept its shipment");
                item.put("descriptionAr", "الطلب " + n + ": أُلغي تنفيذ " + (c != null ? c : "شركة الشحن")
                    + " في شوبيفاي بعد تغليف الطلب — أبقى Traced الشحنة");
                item.put("suggestedAction", "review_order");
                item.put("actionUrl", ordersUrl(item));
            }
            case "blocked_customer" -> {
                String n = str(item, "order_number");
                String r = str(item, "hold_reason");
                String suffix = (r != null && !r.isBlank()) ? ": " + r : "";
                item.put("descriptionEn", "Order " + n + " is on hold" + suffix);
                item.put("descriptionAr", "الطلب " + n + " معلَّق" + suffix);
                item.put("suggestedAction", "review_and_release");
                item.put("actionUrl", ordersUrl(item));
                // FR-7.8a: resolution actions — release hold or cancel
                item.put("releaseUrl", "/api/v1/orders/" + str(item, "order_id") + "/release-hold");
                item.put("cancelUrl",  "/api/v1/orders/" + str(item, "order_id") + "/cancel");
            }
            case "stuck_shipment" -> {
                String t = str(item, "tracking_number");
                String st = str(item, "shipment_state");
                item.put("descriptionEn", "Shipment " + t + " stuck in '" + st + "' — no courier update");
                item.put("descriptionAr", "الشحنة " + t + " متوقفة في حالة '" + st + "' بدون تحديث");
                item.put("suggestedAction", "contact_courier");
                item.put("actionUrl", ordersUrl(item));
            }
            case "unexpected_return" -> {
                String b = str(item, "barcode");
                item.put("descriptionEn", "Piece " + b + " was physically returned with no prior RTO state from courier");
                item.put("descriptionAr", "القطعة " + b + " أُرجعت فعلياً دون حالة إرجاع من شركة الشحن");
                item.put("suggestedAction", "inspect_and_resolve");
                item.put("actionUrl", "/returns");
            }
            case "delivery_limbo" -> {
                String t = str(item, "tracking_number");
                Object att = item.get("number_of_attempts");
                item.put("descriptionEn", "Return delivery " + t + " failed " + att + "× — awaiting action at Bosta hub");
                item.put("descriptionAr", "فشل إرجاع الشحنة " + t + " " + att + " مرات — في انتظار الإجراء");
                item.put("suggestedAction", "retry_or_cancel_return");
                item.put("actionUrl", ordersUrl(item));
            }
            case "ndr_failed" -> {
                String t = str(item, "tracking_number");
                String d = str(item, "ndr_description");
                String desc = (d != null && !d.isBlank()) ? ": " + d : "";
                item.put("descriptionEn", "Failed delivery attempt for " + t + desc);
                item.put("descriptionAr", "فشل محاولة توصيل " + t + desc);
                item.put("suggestedAction", "contact_customer");
                item.put("actionUrl", ordersUrl(item));
            }
            case "guided_unpack" -> {
                String n = str(item, "order_number");
                Object oid = item.get("order_id");
                if (Boolean.FALSE.equals(item.remove("order_cancelled"))) {
                    // Not cancelled: its waybill was deleted in Bosta while the parcel is still packed here.
                    item.put("descriptionEn", "Waybill of order " + n + " was deleted in Bosta — the parcel is packed here. " +
                        "Unpack it so it can be packed again on its next waybill.");
                    item.put("descriptionAr", "بوليصة الطلب " + n + " حُذفت في بوسطة — الطرد مغلّف هنا. " +
                        "فُكّه ليُغلَّف مرة أخرى على بوليصته الجديدة.");
                    item.put("actionUrl", ordersUrl(item));
                } else {
                    item.put("descriptionEn", "Order " + n + " cancelled — pieces are packed and must be physically unpacked");
                    item.put("descriptionAr", "الطلب " + n + " ملغى — القطع معبَّأة وتحتاج إلى فك التعبئة يدوياً");
                    item.put("actionUrl", oid != null ? "/fulfill/" + oid : "/fulfill");
                }
                item.put("suggestedAction", "unpack_pieces");
                // The whole-order Unpack on "Packed, not picked up" (owner / manager) — the row with its badge.
                if (oid != null) item.put("unpackUrl", "/fulfill?tab=packed&order=" + oid + "&unpack=1");
            }
            case "missing_awb" -> {
                String t = str(item, "tracking_number");
                String r = str(item, "failed_reason");
                item.put("descriptionEn", "AWB could not be printed for shipment " + t + ": " + r);
                item.put("descriptionAr", "تعذّر طباعة بوليصة الشحن للشحنة " + t + ": " + r);
                item.put("suggestedAction", "retry_awb_print");
                item.put("actionUrl", "/shipments/" + item.get("shipment_id"));
            }
            case "missing_provider_id" -> {
                String t = str(item, "tracking_number");
                String n = str(item, "order_number");
                item.put("descriptionEn",
                    "Bosta internal ID could not be fetched for shipment " + t + " (order " + n + ") — delivery cancellation unavailable");
                item.put("descriptionAr",
                    "تعذّر جلب المعرّف الداخلي من بوسطة للشحنة " + t + " (الطلب " + n + ") — إلغاء التوصيل غير متاح");
                item.put("suggestedAction", "retry_provider_id_fetch");
                item.put("actionUrl", "/shipments/" + item.get("shipment_id"));
            }
            case "high_attempts" -> {
                String t = str(item, "tracking_number");
                Object att = item.get("number_of_attempts");
                item.put("descriptionEn",
                    "Shipment " + t + " has had " + att + " delivery attempt(s) — customer may be unreachable");
                item.put("descriptionAr",
                    "تمّت " + att + " محاولات توصيل للشحنة " + t + " — قد يتعذّر الوصول للعميل");
                item.put("suggestedAction", "contact_customer");
                item.put("actionUrl", ordersUrl(item));
            }
            case "shopify_cancel_vs_inflight" -> {
                String n = str(item, "order_number");
                String t = str(item, "tracking_number");
                String shipSuffix = (t != null) ? " (AWB: " + t + ")" : "";
                item.put("descriptionEn",
                    "Shopify cancelled order " + n + shipSuffix +
                    " but the parcel is still in-flight with the courier");
                item.put("descriptionAr",
                    "أُلغي الطلب " + n + shipSuffix +
                    " في شوبيفاي ولكن الشحنة لا تزال مع مندوب التوصيل");
                item.put("suggestedAction",
                    "Shopify cancelled but parcel is in-flight — convert to self-pickup, " +
                    "cancel via guided flow, or let it RTO.");
                item.put("actionUrl", ordersUrl(item));
            }
            case "cancelled_live_shipment" -> {
                String t = str(item, "tracking_number");
                if (Boolean.TRUE.equals(item.remove("unpacked"))) {
                    item.put("descriptionEn", "Cancel waybill " + t + " in Bosta");
                    item.put("descriptionAr", "ألغِ البوليصة " + t + " في بوسطة");
                    item.put("suggestedAction", "cancel_awb_at_bosta");
                    item.put("actionUrl", ordersUrl(item));
                    break;
                }
                item.put("descriptionEn",
                    "This order is cancelled but its Bosta shipment (" + t + ") is still " +
                    "active. Cancel the AWB in Bosta so the courier doesn't collect it.");
                item.put("descriptionAr",
                    "هذا الطلب ملغي ولكن شحنة بوسطة الخاصة به (" + t + ") ما زالت نشطة. " +
                    "ألغِ بوليصة الشحن في بوسطة حتى لا يقوم المندوب باستلامها.");
                item.put("suggestedAction", "cancel_awb_at_bosta");
                item.put("actionUrl", ordersUrl(item));
                // item-28 / §6.1: wire terminateDelivery() one-click resolve here when the
                // Bosta cancel endpoint ships.
            }
            case "waybill_deleted_in_bosta" -> {
                String t = str(item, "tracking_number");
                String pcs = str(item, "pieces");
                item.put("descriptionEn", "Waybill " + t + " was deleted in Bosta, but its pieces already left the shelf: "
                    + pcs + ". Find the parcel and book a new waybill.");
                item.put("descriptionAr", "البوليصة " + t + " حُذفت في Bosta، لكن قطعها خرجت من الرف بالفعل: "
                    + pcs + ". ابحث عن الطرد واحجز بوليصة جديدة.");
                item.put("suggestedAction", "recover_parcel_rebook");
                item.put("actionUrl", ordersUrl(item));
            }
            case "generic_cancelled_live_shipment" -> {
                String n = str(item, "order_number");
                String t = str(item, "tracking_number");
                String c = str(item, "carrier_name");
                boolean out = "with_courier".equals(item.get("shipment_state"));
                item.put("descriptionEn", "Order " + n + " is cancelled, but its " + (c != null ? c : "courier") + " parcel (" + t
                    + ") " + (out ? "is still with the courier. Ask them to bring it back." : "still has a live waybill. Make sure the courier doesn't collect it."));
                item.put("descriptionAr", "الطلب " + n + " ملغي، لكن طرده مع " + (c != null ? c : "شركة الشحن") + " (" + t + ") "
                    + (out ? "ما زال مع المندوب. اطلب منهم إرجاعه." : "ما زالت بوليصته نشطة. تأكد ألا يستلمه المندوب."));
                item.put("suggestedAction", "contact_carrier");
                item.put("actionUrl", ordersUrl(item));
            }
            case "generic_delivered_without_pickup" -> {
                String n = str(item, "order_number");
                String c = str(item, "carrier_name");
                String carrier = c != null ? c : "the courier";
                if ("not_packed".equals(item.get("reason"))) {
                    item.put("descriptionEn", "Shopify says order " + n + " was delivered by " + carrier
                        + ", but it isn't packed in Traced — nothing was moved. Pack it, or check the fulfillment in Shopify");
                    item.put("descriptionAr", "شوبيفاي يقول إن الطلب " + n + " وُصّل مع " + (c != null ? c : "شركة الشحن")
                        + "، لكنه غير مغلّف في Traced — لم يتغير شيء. غلّفه أو راجع الشحنة في شوبيفاي");
                } else {
                    item.put("descriptionEn", "Order " + n + " was delivered by " + carrier
                        + " without a pickup scan — Traced recorded the handover as inferred. Scan parcels out at Pickups next time");
                    item.put("descriptionAr", "الطلب " + n + " وُصّل مع " + (c != null ? c : "شركة الشحن")
                        + " دون مسح عند التسليم — سجّل Traced التسليم كاستنتاج. امسح الطرود في صفحة الاستلام المرة القادمة");
                }
                item.put("suggestedAction", "scan_at_pickups");
                item.put("actionUrl", ordersUrl(item));
            }
            case "cancelled_but_delivered" -> {
                String t = str(item, "tracking_number");
                String shipSuffix = (t != null && !t.isBlank()) ? " (" + t + ")" : "";
                item.put("descriptionEn",
                    "This order was cancelled but the courier already delivered it" +
                    shipSuffix + ". Reconcile COD / arrange a return.");
                item.put("descriptionAr",
                    "تم إلغاء هذا الطلب ولكن المندوب قام بالفعل بتوصيله" + shipSuffix +
                    ". يجب تسوية الدفع عند الاستلام أو ترتيب عملية استرجاع.");
                item.put("suggestedAction", "reconcile_cod_or_arrange_return");
                item.put("actionUrl", ordersUrl(item));
            }
            case "return_in_transit_stuck" -> {
                String b = str(item, "barcode");
                String t = str(item, "tracking_number");
                String shipSuffix = (t != null && !t.isBlank()) ? " (AWB: " + t + ")" : "";
                item.put("descriptionEn",
                    "Piece " + b + shipSuffix +
                    " arrived back per Bosta but was never scanned into the warehouse");
                item.put("descriptionAr",
                    "القطعة " + b + shipSuffix +
                    " أُرجعت وفق بوسطة ولكنها لم تُمسح عند الاستلام في المستودع");
                item.put("suggestedAction", "intake_piece");
                item.put("actionUrl", "/returns");
            }
            case "shopify_edit_conflict" -> {
                String n      = str(item, "order_number");
                String status = str(item, "order_status");
                String diff   = str(item, "diff_json");
                item.put("descriptionEn",
                    "Shopify edited order " + n + " (" + status + ") after it entered the fulfillment flow — " +
                    "line items changed");
                item.put("descriptionAr",
                    "تعديل Shopify على الطلب " + n + " (" + status + ") بعد دخوله مسار التنفيذ — " +
                    "تغيّرت بنود الطلب");
                item.put("suggestedAction", "review_order");
                item.put("actionUrl", ordersUrl(item));
                if (diff != null) item.put("diffJson", diff);
                // Unpack-order S4: the order is packed and still here — offer the unpack (owner / manager).
                if (Boolean.TRUE.equals(item.remove("unpackable"))) {
                    item.put("unpackUrl", "/fulfill?tab=packed&order=" + item.get("order_id") + "&unpack=1");
                }
            }
            case "repack_needed" -> {
                String n = str(item, "order_number");
                Object oid = item.get("order_id");
                RepackNeeded.Change c = (RepackNeeded.Change) item.get("repackChange");
                item.put("descriptionEn", "Order " + n + " was changed in Shopify after packing — unpack and repack it" +
                    (c != null ? ". " + c.textEn() : ""));
                item.put("descriptionAr", "الطلب " + n + " تغيّر في شوبيفاي بعد التغليف — فُكّه وأعد تغليفه" +
                    (c != null ? ". " + c.textAr() : ""));
                item.put("suggestedAction", "repack_order");
                item.put("actionUrl", ordersUrl(item));
                if (oid != null) item.put("unpackUrl", "/fulfill?tab=packed&order=" + oid + "&unpack=1");
            }
            case "return_mismatch" -> {
                String b = str(item, "barcode");
                item.put("descriptionEn", "Piece " + b + " scanned into a return session didn't match its expected disposition");
                item.put("descriptionAr", "القطعة " + b + " الممسوحة في جلسة إرجاع لم تطابق حالتها المتوقعة");
                item.put("suggestedAction", "inspect_and_resolve");
                item.put("actionUrl", "/returns");
            }
            case "return_needs_review" -> {
                String code = str(item, "piece_code");
                Object vt = item.get("variant_title");
                String product = str(item, "product_title") + (vt != null ? " / " + vt : "");
                String session = String.valueOf(item.get("session_id"));
                String shortSession = session.length() >= 8 ? session.substring(0, 8).toUpperCase() : session;
                item.put("descriptionEn", "Piece " + code + " (" + product + ") was scanned in return session " + shortSession +
                    " but wasn't expected back, and the session closed without a decision. Link it to the item it is, " +
                    "mark it not the real piece, or resolve this if there's nothing to do.");
                item.put("descriptionAr", "القطعة " + code + " (" + product + ") مُسحت في جلسة المرتجعات " + shortSession +
                    " دون أن تكون متوقعة، وأُغلقت الجلسة دون قرار. اربطها بالعنصر الذي تمثّله، أو سجّلها ليست القطعة الصحيحة، " +
                    "أو عالِج هذا التنبيه إذا لم يكن هناك ما يُفعل.");
                item.put("suggestedAction", "inspect_and_resolve");
                item.put("actionUrl", "/returns?session=" + session + "&piece=" + str(item, "piece_id"));
            }
            case "exchange_replacement_returned" -> {
                String code = str(item, "piece_code");
                Object vt = item.get("variant_title");
                String product = str(item, "product_title") + (vt != null ? " / " + vt : "");
                String n = str(item, "order_number");
                Object ref = item.get("reference");
                item.put("descriptionEn", "Customer didn't get the replacement — rebook or refund. The new piece " + code +
                    " (" + product + ") sent for order " + n + (ref != null ? " (request " + ref + ")" : "") +
                    " came back in Scan returns.");
                item.put("descriptionAr", "لم يستلم العميل البديل — أعِد الحجز أو استرد المبلغ. القطعة الجديدة " + code +
                    " (" + product + ") المرسلة للطلب " + n + (ref != null ? " (الطلب " + ref + ")" : "") +
                    " عادت في مسح المرتجعات.");
                item.put("suggestedAction", "rebook_or_refund");
                item.put("actionUrl", item.get("request_id") != null
                    ? "/exchanges?tab=requests&request=" + item.get("request_id")
                    : ordersUrl(item));
            }
            case "return_leg_unscanned" -> {
                String t = str(item, "tracking_number");
                String n = str(item, "order_number");
                // 2026-11-09: "per Bosta" only for a Bosta leg — any other courier's leg reads neutrally. The
                // provider is read for this wording only and never leaves the detector.
                boolean bosta = "bosta".equals(item.remove("leg_provider"));
                item.put("descriptionEn", bosta
                    ? "Return " + t + " for order " + n + " is back per Bosta but was never scanned in"
                    : "Return " + t + " for order " + n + " is back per the courier but was never scanned in");
                item.put("descriptionAr", bosta
                    ? "المرتجع " + t + " للطلب " + n + " عاد وفق بوسطة ولكن لم يتم مسحه عند الاستلام"
                    : "المرتجع " + t + " للطلب " + n + " عاد وفق شركة الشحن ولكن لم يتم مسحه عند الاستلام");
                item.put("suggestedAction", "intake_return");
                item.put("actionUrl", "/returns");
            }
            case "return_to_receive" -> {
                String t = str(item, "tracking_number");
                String n = str(item, "order_number");
                if (item.get("unit_intake_id") != null) {
                    // Issue 1: one untracked unit marked Arrived · sellable in Scan returns.
                    Object vt = item.get("variant_title");
                    String product = str(item, "product_title") + (vt != null ? " / " + vt : "");
                    item.put("descriptionEn",
                        "Return " + t + " for order " + n + ": " + product + " came back sellable, but Traced never " +
                        "tracked this order. Add it in your next Receiving session, or resolve this if it won't go back into stock.");
                    item.put("descriptionAr",
                        "المرتجع " + t + " للطلب " + n + ": عاد " + product + " صالحًا للبيع، لكن Traced لم يتتبّع هذا الطلب. " +
                        "أضفه في جلسة الاستلام القادمة، أو عالِج هذا التنبيه إذا لن يعود إلى المخزون.");
                    item.put("suggestedAction", "add_in_receiving");
                    item.put("actionUrl", "/receiving");
                    // S1b: Receiving links the line to this return (the Shopify restock guard needs the order).
                    item.put("returnSource", "untracked_unit:" + item.get("unit_intake_id"));
                    // Link from a closed session (2026-11-28): a label scanned in a closed session may BE this unit (already
                    // in stock) — "Already in stock as a scanned label →" opens that session's summary at the row.
                    // Present only when there is one (every other alert keeps its keys).
                    List<Map<String, Object>> label = jdbc.queryForList(UntrackedUnitLinks.SCANNED_LABEL_FOR_UNIT_SQL,
                        item.get("unit_intake_id"));
                    if (!label.isEmpty()) {
                        item.put("labelUrl", "/returns?session=" + label.get(0).get("session_id")
                            + "&piece=" + label.get(0).get("piece_id"));
                    }
                    return;
                }
                item.put("descriptionEn",
                    "Return " + t + " for order " + n + " arrived, but Traced never tracked this order. " +
                    "Add the item in your next Receiving session, or resolve this if it won't go back into stock.");
                item.put("descriptionAr",
                    "وصل المرتجع " + t + " للطلب " + n + "، لكن Traced لم يتتبّع هذا الطلب. " +
                    "أضف القطعة في جلسة الاستلام القادمة، أو عالِج هذا التنبيه إذا لن تعود إلى المخزون.");
                item.put("suggestedAction", "add_in_receiving");
                item.put("actionUrl", "/receiving");
                item.put("returnSource", "shipment:" + item.get("shipment_id"));
            }
            case "restocked_twice" -> {
                String n = str(item, "order_number");
                Object vt = item.get("variant_title");
                String product = str(item, "product_title") + (vt != null ? " / " + vt : "");
                String qty = str(item, "qty");
                item.put("descriptionEn", "Restocked twice — Shopify restock after Traced restock: order " + n +
                    ", " + product + ", " + qty + " unit(s). Traced already added these returned units to Shopify, and the " +
                    "Shopify refund or return restocked them again. Lower this item's quantity in Shopify by " + qty + ", then resolve.");
                item.put("descriptionAr", "أُعيد للمخزون مرتين — Shopify أعاد التخزين بعد Traced: الطلب " + n +
                    "، " + product + "، " + qty + " قطعة. أضاف Traced هذه القطع المرتجعة إلى Shopify، ثم أعادها استرداد أو مرتجع في Shopify " +
                    "إلى المخزون مرة أخرى. خفّض كمية هذا المنتج في Shopify بمقدار " + qty + "، ثم أغلق التنبيه.");
                item.put("suggestedAction", "lower_shopify_quantity");
                item.put("actionUrl", ordersUrl(item));
            }
            case "request_item_to_receive" -> {
                String ref = str(item, "reference");
                String n = str(item, "order_number");
                Object vt = item.get("variant_title");
                String product = str(item, "product_title") + (vt != null ? " / " + vt : "");
                item.put("descriptionEn", "Return request " + ref + " for order " + n + ": " + product +
                    " came back sellable, but Traced never tracked it. Add it in your next Receiving session.");
                item.put("descriptionAr", "طلب الإرجاع " + ref + " للطلب " + n + ": عاد " + product +
                    " صالحًا للبيع، لكن Traced لم يتتبّعه. أضفه في جلسة الاستلام القادمة.");
                item.put("suggestedAction", "add_in_receiving");
                item.put("actionUrl", "/receiving");
                item.put("returnSource", "request_item:" + item.get("request_item_id"));
            }
            case "pickup_booking_problem" -> {
                String ref = str(item, "reference");
                String n = str(item, "order_number");
                Object t = item.get("tracking_number");
                String tEn = t != null ? " (tracking " + t + ")" : "";
                String tAr = t != null ? " (رقم التتبع " + t + ")" : "";
                // Step 5c: an exchange request's Bosta trip is an exchange, not a return pickup.
                boolean exchange = "exchange".equals(item.get("request_type"));
                if (exchange) {
                    switch (String.valueOf(item.get("booking_status"))) {
                        case "failed_ambiguous" -> {
                            item.put("descriptionEn", "Exchange request " + ref + " for order " + n +
                                ": the Bosta exchange may or may not have been booked — check in Bosta before retrying");
                            item.put("descriptionAr", "طلب الاستبدال " + ref + " للطلب " + n +
                                ": ربما تم حجز استبدال بوسطة وربما لا — تحقّق في بوسطة قبل إعادة المحاولة");
                            item.put("suggestedAction", "check_in_bosta");
                        }
                        case "needs_review" -> {
                            item.put("descriptionEn", "Exchange request " + ref + " for order " + n + tEn +
                                ": the Bosta exchange was booked but its details differ from the request — review it in Bosta");
                            item.put("descriptionAr", "طلب الاستبدال " + ref + " للطلب " + n + tAr +
                                ": تم حجز استبدال بوسطة لكن تفاصيله تختلف عن الطلب — راجعه في بوسطة");
                            item.put("suggestedAction", "review_in_bosta");
                        }
                        default -> {
                            item.put("descriptionEn", "Exchange request " + ref + " for order " + n +
                                ": the Bosta exchange couldn't be booked — fix the reason and retry");
                            item.put("descriptionAr", "طلب الاستبدال " + ref + " للطلب " + n +
                                ": تعذّر حجز استبدال بوسطة — عالِج السبب وأعد المحاولة");
                            item.put("suggestedAction", "retry_booking");
                        }
                    }
                    item.put("actionUrl", "/exchanges?tab=requests&request=" + item.get("request_id"));
                    break;
                }
                switch (String.valueOf(item.get("booking_status"))) {
                    case "failed_ambiguous" -> {
                        item.put("descriptionEn", "Return request " + ref + " for order " + n +
                            ": the Bosta pickup may or may not have been booked — check in Bosta before retrying");
                        item.put("descriptionAr", "طلب الإرجاع " + ref + " للطلب " + n +
                            ": ربما تم حجز استلام بوسطة وربما لا — تحقّق في بوسطة قبل إعادة المحاولة");
                        item.put("suggestedAction", "check_in_bosta");
                    }
                    case "needs_review" -> {
                        item.put("descriptionEn", "Return request " + ref + " for order " + n + tEn +
                            ": the Bosta pickup was booked but its details differ from the request — review it in Bosta");
                        item.put("descriptionAr", "طلب الإرجاع " + ref + " للطلب " + n + tAr +
                            ": تم حجز استلام بوسطة لكن تفاصيله تختلف عن الطلب — راجعه في بوسطة");
                        item.put("suggestedAction", "review_in_bosta");
                    }
                    default -> {
                        item.put("descriptionEn", "Return request " + ref + " for order " + n +
                            ": the Bosta pickup couldn't be booked — fix the reason and retry");
                        item.put("descriptionAr", "طلب الإرجاع " + ref + " للطلب " + n +
                            ": تعذّر حجز استلام بوسطة — عالِج السبب وأعد المحاولة");
                        item.put("suggestedAction", "retry_booking");
                    }
                }
                item.put("actionUrl", "/exchanges?tab=requests&request=" + item.get("request_id"));
            }
            case "shopify_return_sync_check" -> {
                String ref = str(item, "reference");
                String why = str(item, "check_reason");
                String en = switch (why) {
                    case "create_unconfirmed" -> "Traced asked Shopify to create the return but got no clear answer — it may or may not be in Shopify.";
                    case "create_failed" -> "Shopify refused to create the return several times.";
                    case "needs_review" -> "The return in Shopify doesn't match the request, or was ended in Shopify.";
                    case "out_of_step" -> "An item's arrival was undone after Shopify had already recorded it as returned.";
                    case "refund_voided" -> "This refund was voided in Traced but is still recorded in Shopify — fix it in Shopify.";
                    case "exchange_fulfil_failed" -> "The exchange item left with the courier, but Traced couldn't mark it fulfilled in Shopify — fulfil it in Shopify.";
                    case "exchange_undo_failed" -> "The request ended, but Traced couldn't release the exchange item Shopify is holding — cancel it in Shopify.";
                    case "exchange_hold_failed" -> "Traced couldn't put the exchange item aside in Shopify — check the order in Shopify.";
                    default -> "A step on the Shopify return wasn't confirmed by Shopify.";
                };
                String ar = switch (why) {
                    case "create_unconfirmed" -> "طلب Traced من شوبيفاي إنشاء المرتجع ولم يصله رد واضح — قد يكون موجوداً في شوبيفاي أو لا.";
                    case "create_failed" -> "رفض شوبيفاي إنشاء المرتجع عدة مرات.";
                    case "needs_review" -> "المرتجع في شوبيفاي لا يطابق الطلب، أو تم إنهاؤه في شوبيفاي.";
                    case "out_of_step" -> "تم التراجع عن وصول قطعة بعد أن سجّلها شوبيفاي كمرتجعة.";
                    case "refund_voided" -> "تم إلغاء هذا الاسترداد في Traced لكنه ما زال مسجلاً في شوبيفاي — صحّحه في شوبيفاي.";
                    case "exchange_fulfil_failed" -> "خرجت قطعة الاستبدال مع شركة الشحن، لكن تعذّر على Traced تسجيلها كمُنفّذة في شوبيفاي — نفّذها في شوبيفاي.";
                    case "exchange_undo_failed" -> "انتهى الطلب، لكن تعذّر على Traced إلغاء حجز قطعة الاستبدال في شوبيفاي — ألغِها في شوبيفاي.";
                    case "exchange_hold_failed" -> "تعذّر على Traced حجز قطعة الاستبدال في شوبيفاي — راجِع الطلب في شوبيفاي.";
                    default -> "لم يؤكد شوبيفاي خطوة على المرتجع.";
                };
                item.put("descriptionEn", "Check the Shopify return for request " + ref + ". " + en
                    + " Open the order in Shopify, fix it there if needed, then mark it checked in the request.");
                item.put("descriptionAr", "راجِع مرتجع شوبيفاي للطلب " + ref + ". " + ar
                    + " افتح الطلب في شوبيفاي وأصلحه هناك إن لزم، ثم علّمه كمراجَع في الطلب.");
                item.put("suggestedAction", "check_in_shopify");
                item.put("actionUrl", "/exchanges?tab=requests&request=" + item.get("request_id"));
            }
            case "refund_pending_overdue" -> {
                String ref = str(item, "reference");
                String n = str(item, "order_number");
                Object days = item.get("days");
                item.put("descriptionEn", "Return request " + ref + " for order " + n +
                    " has been waiting for its refund for " + days + " days");
                item.put("descriptionAr", "طلب الإرجاع " + ref + " للطلب " + n +
                    " بانتظار الاسترداد منذ " + days + " يوم");
                item.put("suggestedAction", "record_refund");
                item.put("actionUrl", "/exchanges?tab=requests&request=" + item.get("request_id"));
            }
            case "bosta_key_rejected" -> {
                item.put("descriptionEn", "Bosta is refusing your connected Bosta API key — Traced can't read your "
                    + "Bosta deliveries. Paste a new API key in Settings › Connections; updates resume right away.");
                item.put("descriptionAr", "بوسطة ترفض مفتاح API المربوط — لا يستطيع Traced قراءة شحناتك على بوسطة. "
                    + "الصق مفتاح API جديدًا من الإعدادات › الاتصالات؛ تُستأنف التحديثات فورًا.");
                item.put("suggestedAction", "reconnect_bosta");
                item.put("actionUrl", "/settings?tab=connections");
            }
            case "shopify_connection_lost" -> {
                String shop = str(item, "shop_domain");
                item.put("descriptionEn", "Shopify connection lost — reconnect to keep stock in sync. Shopify stopped "
                    + "accepting Traced's access to " + shop + "; stock updates wait and are sent once you reconnect.");
                item.put("descriptionAr", "انقطع الاتصال بشوبيفاي — أعد الربط للحفاظ على تزامن المخزون. توقف شوبيفاي عن "
                    + "قبول وصول Traced إلى " + shop + "؛ تحديثات المخزون تنتظر وتُرسل بعد إعادة الربط.");
                item.put("suggestedAction", "reconnect_shopify");
                item.put("actionUrl", "/settings?tab=connections");
            }
            case "shopify_variant_deleted" -> {
                String name = item.get("product_title") + " · " + item.get("variant_title");
                Object n = item.get("piece_count");
                item.put("descriptionEn", name + " was deleted in Shopify — " + n + " piece(s) can't sync. "
                    + "Move them to the live variant.");
                item.put("descriptionAr", "تم حذف " + name + " في شوبيفاي — " + n + " قطعة لا يمكن مزامنتها. "
                    + "انقلها إلى النوع الموجود.");
                item.put("suggestedAction", "remap_variant");
                item.put("actionUrl", "/inventory?remap=" + item.get("variant_id"));
            }
            case "shopify_location_inactive" -> {
                boolean deleted = "deleted".equals(item.get("location_state"));
                item.put("descriptionEn", deleted
                    ? "Your Traced location in Shopify was deleted — stock updates are on hold. Reconnect Shopify "
                        + "in Settings › Connections, or contact Traced support to recreate the location."
                    : "Your Traced location in Shopify is deactivated — reactivate it to keep stock in sync. Stock "
                        + "updates wait and are sent once it is active again.");
                item.put("descriptionAr", deleted
                    ? "تم حذف موقع Traced في شوبيفاي — تحديثات المخزون متوقفة. أعد ربط شوبيفاي من الإعدادات › "
                        + "الاتصالات، أو تواصل مع دعم Traced لإعادة إنشاء الموقع."
                    : "موقع Traced في شوبيفاي غير مُفعَّل — أعد تفعيله للحفاظ على تزامن المخزون. تحديثات المخزون "
                        + "تنتظر وتُرسل بمجرد تفعيله من جديد.");
                item.put("suggestedAction", deleted ? "recreate_shopify_location" : "reactivate_shopify_location");
                item.put("actionUrl", "/settings?tab=connections");
            }
            case "closed_exchange_replacement_live" -> {
                String n = str(item, "order_number");
                String ref = str(item, "reference");
                item.put("descriptionEn", "Exchange " + ref + " was closed, but its replacement order " + n
                    + " was already packed or handed to the courier, so Traced didn't cancel it. Unpack it (or get it back "
                    + "from the courier), then open the request and choose \"Cancel replacement order\".");
                item.put("descriptionAr", "تم إغلاق الاستبدال " + ref + "، لكن طلب البديل " + n
                    + " كان قد تم تغليفه أو تسليمه لشركة الشحن، لذلك لم يلغه Traced. فك تغليفه (أو استرجعه من شركة الشحن)، "
                    + "ثم افتح الطلب واختر \"إلغاء طلب البديل\".");
                item.put("suggestedAction", "cancel_replacement_order");
                item.put("actionUrl", "/exchanges?tab=requests&request=" + item.get("request_id"));
            }
            case "shipped_outside_traced" -> {
                String n = str(item, "order_number");
                Object k = item.get("pieces");
                item.put("descriptionEn", "Order " + n + " shipped outside Traced: Shopify fulfilled it more than "
                    + shippedOutsideDays + " days ago and the courier has it, but " + k
                    + " piece(s) are still held in Traced, so they're missing from your stock and the returns portal. "
                    + "Open the order and choose \"Shipped outside Traced\".");
                item.put("descriptionAr", "تم شحن الطلب " + n + " خارج Traced: نفّذه شوبيفاي منذ أكثر من "
                    + shippedOutsideDays + " أيام وهو مع شركة الشحن، لكن " + k
                    + " قطعة ما زالت محجوزة في Traced، لذلك لا تظهر في مخزونك ولا في بوابة المرتجعات. "
                    + "افتح الطلب واختر \"تم الشحن خارج Traced\".");
                item.put("suggestedAction", "shipped_outside_traced");
                item.put("actionUrl", "/orders/" + item.get("order_id"));
            }
            case "delivered_not_fulfilled_in_shopify" -> {
                String n = str(item, "order_number");
                item.put("descriptionEn", "Order " + n + " was delivered more than " + deliveredUnfulfilledDays
                    + " days ago but is still unfulfilled in Shopify, so Shopify still counts its stock as committed. "
                    + "Mark it fulfilled in Shopify (or cancel it if it didn't go through).");
                item.put("descriptionAr", "تم توصيل الطلب " + n + " منذ أكثر من " + deliveredUnfulfilledDays
                    + " أيام لكنه ما زال غير منفّذ في شوبيفاي، لذلك ما زال شوبيفاي يحتسب مخزونه كمحجوز. "
                    + "علّمه كمنفّذ في شوبيفاي (أو ألغِه إن لم يتم).");
                item.put("suggestedAction", "fulfill_in_shopify");
                item.put("actionUrl", "/orders/" + item.get("order_id"));
            }
            case "shopify_exchange_short" -> {
                String product = str(item, "product_title") + (item.get("variant_title") != null ? " / " + item.get("variant_title") : "");
                String n = str(item, "short_by");
                String numbers = str(item, "shadow_numbers");
                item.put("descriptionEn", "Short by " + n + " — " + product + ": not enough stock for the exchange(s) made in "
                    + "Shopify that Traced is keeping aside (" + numbers + "; oldest are covered first). Receive more, or "
                    + "the newest exchange waits.");
                item.put("descriptionAr", "ناقص " + n + " — " + product + ": لا يوجد مخزون كافٍ للاستبدالات التي تمت في "
                    + "شوبيفاي ويحتفظ بها Traced جانباً (" + numbers + "؛ الأقدم أولاً). استلم المزيد، وإلا ينتظر أحدث استبدال.");
                item.put("suggestedAction", "receive_stock");
                item.put("actionUrl", "/receiving");
            }
            case "shopify_exchange_shipped_in_shopify" -> {
                String product = str(item, "product_title") + (item.get("variant_title") != null ? " / " + item.get("variant_title") : "");
                String n = str(item, "shipped");
                String shadow = str(item, "shadow_number");
                item.put("descriptionEn", "Exchange shipped in Shopify, piece still available in Traced — " + shadow + ", "
                    + product + ", " + n + " unit(s). Shopify fulfilled the exchange without Traced, so Traced stopped keeping "
                    + "it aside. If the piece really left, adjust it in Lookup; then resolve.");
                item.put("descriptionAr", "تم شحن الاستبدال في شوبيفاي والقطعة ما زالت متاحة في Traced — " + shadow + "، "
                    + product + "، " + n + " قطعة. نفّذ شوبيفاي الاستبدال بدون Traced، فتوقف Traced عن حجزها. إن خرجت القطعة "
                    + "فعلاً، عدّلها من البحث، ثم أغلق التنبيه.");
                item.put("suggestedAction", "check_piece_in_lookup");
                item.put("actionUrl", "/orders/" + item.get("order_id"));
            }
            case "shopify_return_open_after_intake" -> {
                String name = str(item, "return_name");
                item.put("descriptionEn", "Received in Traced, return still open in Shopify — " + name + ". The item came "
                    + "back through Scan returns more than " + returnOpenAfterIntakeDays + " days ago, but the return is "
                    + "still open in Shopify. Process it in Shopify (refund / restock) or close it there.");
                item.put("descriptionAr", "استُلم في Traced والمرتجع ما زال مفتوحاً في شوبيفاي — " + name + ". عادت القطعة "
                    + "عبر مسح المرتجعات منذ أكثر من " + returnOpenAfterIntakeDays + " أيام، لكن المرتجع ما زال مفتوحاً في "
                    + "شوبيفاي. عالجه في شوبيفاي (استرداد / إعادة للمخزون) أو أغلقه هناك.");
                item.put("suggestedAction", "process_in_shopify");
                item.put("actionUrl", "/orders/" + item.get("order_id"));
            }
            case "shopify_return_ended_after_intake" -> {
                String name = str(item, "return_name");
                boolean declined = "DECLINED".equals(item.get("return_status"));
                String barcodes = str(item, "barcodes");
                item.put("descriptionEn", "Return " + name + " was " + (declined ? "declined" : "cancelled") + " in Shopify "
                    + "after its item arrived in Traced (" + barcodes + "). Traced didn't move anything — decide what "
                    + "happens to the piece (keep it, send it back to the customer), then resolve.");
                item.put("descriptionAr", "تم " + (declined ? "رفض" : "إلغاء") + " المرتجع " + name + " في شوبيفاي بعد "
                    + "وصول القطعة إلى Traced (" + barcodes + "). لم يحرّك Traced أي شيء — قرّر ماذا تفعل بالقطعة "
                    + "(الاحتفاظ بها أو إعادتها للعميل)، ثم أغلق التنبيه.");
                item.put("suggestedAction", "manager_decides_piece");
                item.put("actionUrl", "/orders/" + item.get("order_id"));
            }
            case "shopify_exchange_still_waiting" -> {
                String shadow = str(item, "shadow_number");
                item.put("descriptionEn", "Exchange " + shadow + " still waiting — check in Shopify. Traced has kept its "
                    + "replacement aside for more than " + STILL_WAITING_DAYS + " days but can't see why Shopify hasn't "
                    + "released it (its fulfillment order may be at a location Traced can't read). If the exchange won't "
                    + "go out from your warehouse, release the reservation.");
                item.put("descriptionAr", "الاستبدال " + shadow + " ما زال في الانتظار — راجع شوبيفاي. يحتفظ Traced "
                    + "بالقطعة البديلة جانباً منذ أكثر من " + STILL_WAITING_DAYS + " أيام لكنه لا يرى سبب عدم الإفراج عنها في "
                    + "شوبيفاي (قد يكون طلب التنفيذ في موقع لا يستطيع Traced قراءته). إن لم يُشحن الاستبدال من مستودعك، فألغِ الحجز.");
                item.put("suggestedAction", "release_reservation");
                item.put("actionUrl", "/fulfill");
            }
            case "transfer_stock_not_removed" -> {
                String dest = str(item, "destination_name");
                String barcodes = str(item, "barcodes");
                Object n = item.get("piece_count");
                if (Boolean.TRUE.equals(item.get("reconcile_writes"))) {
                    // Main reconcile writes for this store: a hand change in Shopify would be undone — never ask for one.
                    item.put("descriptionEn", "Transfer to " + dest + ": Shopify still counts " + n + " piece(s) at the main "
                        + "warehouse that are away (" + barcodes + ") — their arrival reached Shopify after the transfer was "
                        + "sent. Don't change Shopify by hand: Traced keeps your main warehouse in Shopify in step and would "
                        + "add them back. This settles when the pieces return — resolve it, or contact support.");
                    item.put("descriptionAr", "النقل إلى " + dest + ": لا يزال شوبيفاي يحتسب " + n + " قطعة في المستودع الرئيسي "
                        + "وهي خارجه (" + barcodes + ") — وصل استلامها إلى شوبيفاي بعد إرسال النقل. لا تعدّل شوبيفاي يدوياً: "
                        + "يحافظ Traced على تطابق مستودعك الرئيسي في شوبيفاي وسيعيد إضافتها. يُسوّى هذا عند عودة القطع — "
                        + "أغلق التنبيه، أو تواصل مع الدعم.");
                    item.put("suggestedAction", "settles_on_return");
                } else {
                    item.put("descriptionEn", "Transfer to " + dest + ": Shopify still counts " + n + " piece(s) at the main "
                        + "warehouse that are away (" + barcodes + ") — their arrival reached Shopify after the transfer was "
                        + "sent. Lower them in Shopify by hand, then resolve.");
                    item.put("descriptionAr", "النقل إلى " + dest + ": لا يزال شوبيفاي يحتسب " + n + " قطعة في المستودع الرئيسي "
                        + "وهي خارجه (" + barcodes + ") — وصل استلامها إلى شوبيفاي بعد إرسال النقل. اخفضها يدوياً في "
                        + "شوبيفاي ثم أغلق التنبيه.");
                    item.put("suggestedAction", "verify_shopify_inventory");
                }
                item.put("actionUrl", "/transfers/" + item.get("transfer_id"));
            }
            case "warehouse_address_push_failed" -> {
                item.put("descriptionEn", "Traced couldn't add your warehouse address to the \"Traced Main Warehouse\" "
                    + "location in Shopify yet. It keeps trying — nothing to do unless this stays.");
                item.put("descriptionAr", "لم يتمكن Traced بعد من إضافة عنوان مخزنك إلى موقع \"Traced Main Warehouse\" "
                    + "في شوبيفاي. سيستمر في المحاولة — لا داعي لأي إجراء إلا إذا استمر هذا التنبيه.");
                item.put("suggestedAction", "check_warehouse_address");
                item.put("actionUrl", "/onboarding");
            }
            case "pack_set_aside" -> {
                String n = str(item, "order_number");
                String reason = str(item, "set_aside_reason");
                String by = str(item, "set_aside_by_name");
                item.put("descriptionEn", "Order " + n + " was set aside while packing (" + setAsideReasonEn(reason) + ")"
                    + (by != null ? " by " + by : "") + ". Sort it out, then it can be packed again.");
                item.put("descriptionAr", "تم وضع الطلب " + n + " جانباً أثناء التغليف (" + setAsideReasonAr(reason) + ")"
                    + (by != null ? " بواسطة " + by : "") + ". عالج المشكلة ثم يمكن تغليفه مرة أخرى.");
                item.put("suggestedAction", "check_set_aside");
                item.put("actionUrl", "/fulfill");
            }
            case "pack_cancelled_after_print" -> {
                String n = str(item, "order_number");
                String t = str(item, "tracking_number");
                Object batch = item.get("batch_no");
                item.put("descriptionEn", "Order " + n + " was cancelled after its waybill " + t + " was printed (batch #"
                    + batch + "). Find the printed waybill and throw it away, then mark it discarded.");
                item.put("descriptionAr", "أُلغي الطلب " + n + " بعد طباعة بوليصته " + t + " (الدفعة رقم "
                    + batch + "). ابحث عن البوليصة المطبوعة وتخلّص منها، ثم سجّلها كمُتلَفة.");
                item.put("suggestedAction", "discard_waybill");
                item.put("actionUrl", "/fulfill");
            }
            case "return_items_overdue" -> {
                String ref = str(item, "reference");
                String n = str(item, "order_number");
                Object awaiting = item.get("awaiting");
                item.put("descriptionEn", "Return request " + ref + " for order " + n + ": " + awaiting +
                    (Integer.valueOf(1).equals(toInt(awaiting)) ? " item hasn't" : " items haven't") + " come back yet");
                item.put("descriptionAr", "طلب الإرجاع " + ref + " للطلب " + n + ": لم يصل بعد " + awaiting +
                    (Integer.valueOf(1).equals(toInt(awaiting)) ? " منتج" : " منتجات"));
                item.put("suggestedAction", "check_return");
                item.put("actionUrl", "/exchanges?tab=requests&request=" + item.get("request_id"));
            }
            case "return_link_ambiguous" -> {
                String t = str(item, "tracking_number");
                String n = str(item, "order_number");
                String refs = str(item, "candidate_references");
                item.put("descriptionEn", "Return " + t + " for order " + n +
                    " could belong to more than one return request (" + refs + ") — choose which one it is");
                item.put("descriptionAr", "المرتجع " + t + " للطلب " + n +
                    " قد يخص أكثر من طلب إرجاع (" + refs + ") — اختر الطلب الصحيح");
                item.put("suggestedAction", "link_return_request");
                item.put("actionUrl", "/exchanges?tab=requests&request=" + item.get("request_id")
                    + "&parcel=" + item.get("shipment_id"));
            }
            case "exchange_needs_mapping" -> {
                String t = str(item, "tracking_number");
                item.put("descriptionEn", "Exchange " + t + " needs its outbound/inbound items mapped to catalog variants");
                item.put("descriptionAr", "الاستبدال " + t + " يحتاج إلى ربط الأصناف الصادرة والواردة بمتغيرات الكتالوج");
                item.put("suggestedAction", "map_exchange");
                item.put("actionUrl", "/exchanges/" + item.get("exchange_id"));
            }
            case "exchange_return_refused" -> {
                String t = str(item, "tracking_number");
                String r = str(item, "bosta_reason");
                String reasonEn = r == null || r.isBlank() ? "" : " Bosta's note: \"" + r + "\".";
                String reasonAr = r == null || r.isBlank() ? "" : " ملاحظة بوسطة: \"" + r + "\".";
                item.put("descriptionEn", "Bosta is holding the returned item of exchange " + t
                    + ": the business refused to receive it." + reasonEn
                    + " Check the item with Bosta and tell them whether to deliver it to you.");
                item.put("descriptionAr", "بوسطة تحتجز المنتج المرتجع من الاستبدال " + t
                    + ": رفض النشاط التجاري استلامه." + reasonAr
                    + " راجع المنتج مع بوسطة وأخبرهم إن كانوا سيسلمونه لك.");
                item.put("suggestedAction", "check_exchange_in_bosta");
                Object oid = item.get("order_id");
                item.put("actionUrl", oid != null ? "/orders/" + oid : "/exceptions");
            }
            case "exchange_unmapped_state" -> {
                String t = str(item, "tracking_number");
                String v = str(item, "unmapped_state_value");
                item.put("descriptionEn", "Exchange " + t + " reported an unrecognized courier state ('" + v + "') — no update was applied");
                item.put("descriptionAr", "الاستبدال " + t + " أبلغ عن حالة غير معروفة من شركة الشحن ('" + v + "') — لم يتم تطبيق أي تحديث");
                item.put("suggestedAction", "review_exchange_state");
                Object oid = item.get("order_id");
                item.put("actionUrl", oid != null ? "/fulfill/" + oid : "/exceptions");
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static Instant toInstant(Object val, Instant fallback) {
        if (val instanceof Timestamp ts) return ts.toInstant();
        if (val instanceof Instant i)    return i;
        return fallback;
    }

    private static Integer toInt(Object v) {
        return v instanceof Number n ? n.intValue() : null;
    }

    private static String setAsideReasonEn(String r) {
        if (r == null) return "no reason";
        return switch (r) {
            case "piece_missing"   -> "piece missing on the shelf";
            case "damaged_piece"   -> "damaged piece";
            case "waybill_damaged" -> "waybill damaged or unreadable";
            default                -> "other";
        };
    }

    private static String setAsideReasonAr(String r) {
        if (r == null) return "بدون سبب";
        return switch (r) {
            case "piece_missing"   -> "القطعة غير موجودة على الرف";
            case "damaged_piece"   -> "قطعة تالفة";
            case "waybill_damaged" -> "البوليصة تالفة أو غير مقروءة";
            default                -> "أخرى";
        };
    }

    private static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v != null ? v.toString() : null;
    }

    private static String ordersUrl(Map<String, Object> item) {
        Object oid = item.get("order_id");
        return oid != null ? "/orders/" + oid : "/orders";
    }
}
