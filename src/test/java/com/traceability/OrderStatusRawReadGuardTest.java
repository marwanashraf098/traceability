package com.traceability;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Order status follows the waybill (ClickUp 123ru7v3w2k, approved 2026-12-06, option (a)): orders.status is the
 * WAREHOUSE PIPELINE field only (new → packed → awaiting_pickup, plus cancelled and self-pickup) — courier progress is
 * never written to it, so anything a merchant or admin sees reads OrderStatusDeriver or the newest live forward leg,
 * never the raw column. Styled like {@link OrderStatusBackwardWriteGuardTest}: a SOURCE-TEXT SCAN of src/main/java
 * (string concatenations joined first) that finds every raw READ of the column and fails unless its file + member
 * (method / constant) is in {@link #ALLOWED} with a reason. A stale allowlist entry (no read left there) fails too.
 *
 * <p>A read is {@code o.status} / {@code orders.status} / {@code merchant_orders.status} / {@code warehouse_orders.status}
 * (alias {@code o} = an orders alias by convention, see PackListRules), or a {@code SELECT … status … FROM
 * [merchant_|warehouse_]orders} on one statement line. A comparison with {@code 'cancelled'} alone is NOT a hit:
 * cancelled is the merchant's decision, accurate in the column. Known limits (like the backward-write guard): an
 * unaliased {@code status} in a WHERE / an UPDATE's own WHERE, another alias name, a read built at runtime, a stored
 * procedure or a migration is not seen.
 */
class OrderStatusRawReadGuardTest {

    private static final Path SRC_MAIN = Paths.get("src/main/java");

    /** A string concatenation ("…" + "…", comment lines between allowed) — joined so a statement reads as one. */
    private static final Pattern CONCAT = Pattern.compile("\"\\s*\\+\\s*(?://[^\\n]*\\n\\s*)*\"");

    static final Pattern ALIAS_READ = Pattern.compile(
        "(?<![\\w.])(?:o|orders|merchant_orders|warehouse_orders)\\.status\\b"
        + "(?!\\s*(?:::\\s*\\w+\\s*)?(?:=|<>|!=)\\s*'cancelled')");
    static final Pattern SELECT_READ = Pattern.compile(
        "(?is)\\bSELECT\\b(?:(?!\\bFROM\\b)[^;\"])*?(?<![\\w.])status\\b(?:(?!\\bFROM\\b)[^;\"])*?"
        + "\\bFROM\\s+(?:merchant_|warehouse_)?orders\\b");

    /** A class-level member declaration (4-space indent): a method, a field / constant, a nested type. */
    private static final Pattern MEMBER = Pattern.compile(
        "^    (?=[\\w@<])(?:@\\w+(?:\\([^)]*\\))?\\s+)*"
        + "(?:(?:public|private|protected|static|final|synchronized|abstract|default)\\s+)*"
        + "(?:<[^>]+>\\s+)?[\\w.]+(?:<[^=()]*>)?(?:\\[\\])*\\s+(\\w+)\\s*[(=]");
    private static final Pattern NESTED_TYPE = Pattern.compile(
        "^    (?:(?:public|private|protected|static|final)\\s+)*(?:record|class|enum|interface)\\s+(\\w+)");

    /** "path under src/main/java::member" → why this raw read is a pipeline gate (or not merchant-visible). */
    static final Map<String, String> ALLOWED = new LinkedHashMap<>();
    static {
        // ── the deriver's own inputs: status goes into OrderStatusDeriver.derive, never shown raw ──
        allow("com/traceability/fulfillment/OrderController.java::list", "feeds OrderStatusDeriver.derive (chip + facets)");
        allow("com/traceability/fulfillment/OrderController.java::funnel", "feeds OrderStatusDeriver.derive / isPrePack (New vs Picking split)");
        allow("com/traceability/fulfillment/OrderController.java::summary", "feeds OrderStatusDeriver.derive for the donut buckets");
        allow("com/traceability/fulfillment/OrderDetailService.java::detail", "feeds OrderStatusDeriver.derive (drawer header)");
        allow("com/traceability/fulfillment/OrderDetailService.java::adminOrderSql", "admin twin of the detail SQL — feeds the deriver; 'Stored status' is labelled as such");
        allow("com/traceability/fulfillment/OrderDetailService.java::shippingBadge", "OrderShippingBadge: cancelled, and done-without-shipment only when no live leg exists");
        allow("com/traceability/embedded/EmbeddedController.java::ordersFunnel", "embedded funnel — feeds OrderStatusDeriver.derive");
        allow("com/traceability/embedded/EmbeddedController.java::ordersList", "embedded list — feeds OrderStatusDeriver.derive, only derived keys returned");
        allow("com/traceability/overview/OverviewService.java::lateToPack", "feeds OrderStatusDeriver.isPrePack (late-to-pack count)");
        allow("com/traceability/fulfillment/OrderListFilters.java::SHIPPING_TABS", "raw status only for orders with NO forward leg (self-pickup / shipped-outside), where it is accurate");

        // ── pick & pack pipeline gates (the column's own job) ──
        allow("com/traceability/inventory/FulfillService.java::PICKABLE_SHIPMENT_GATE", "PICKABLE_ORDERS_FILTER — pipeline gate paired with the newest leg 'created' (do not touch)");
        allow("com/traceability/inventory/FulfillService.java::SHADOW_PICKABLE_GATE", "released Shopify-exchange shadow at 'confirmed' — pipeline gate with the leg check");
        allow("com/traceability/inventory/FulfillService.java::getAwaitingWaybillCount", "pipeline statuses + no forward leg + not fulfilled in Shopify / other carrier");
        allow("com/traceability/inventory/FulfillService.java::getQueue", "queue rows, already limited to pickable statuses by the gate");
        allow("com/traceability/inventory/FulfillService.java::getOrder", "pick screen order card (worker), pickable orders only");
        allow("com/traceability/inventory/FulfillService.java::getWaitingForRelease", "held shadow orders, 'confirmed' pipeline status");
        allow("com/traceability/inventory/FulfillService.java::requirePickableStatus", "pick write gate (scan / complete), with ALREADY_SHIPPED checked first");
        allow("com/traceability/inventory/FulfillService.java::isUnpickableLookupReplacement", "Lookup exchange replacement outside the pickable statuses — pipeline gate");
        allow("com/traceability/inventory/FulfillService.java::cancelOrder", "cancel flow: idempotency / message on the pipeline status, after the with-courier check");
        allow("com/traceability/inventory/FulfillService.java::convertToSelfPickup", "self-pickup conversion: pipeline status gate + audit previous_status");
        allow("com/traceability/inventory/FulfillService.java::setSelfPickup", "self-pickup toggle allowed only pre-pack — pipeline gate");
        allow("com/traceability/inventory/FulfillService.java::handover", "self-pickup handover requires self_pickup_pending — pipeline gate");
        allow("com/traceability/inventory/FulfillService.java::unpackOrder", "unpack: packed / awaiting_pickup / self_pickup_pending → new — pipeline gate");
        allow("com/traceability/inventory/FulfillService.java::updateCod", "409 message for a pipeline-frozen order, after the with-courier check (COD_FROZEN_WITH_COURIER)");
        allow("com/traceability/inventory/PackListRules.java::NOT_YET_PACKED_SQL", "'not packed in Traced' pipeline gate — merchant readers pair it with the waybill / freeze check");
        allow("com/traceability/inventory/PackSessionStore.java::view", "waybill pack session: today's printed orders still packable — pipeline gate");
        allow("com/traceability/inventory/PackCompleter.java::completeAndLink", "pack completion: pipeline status before the AWB link");
        allow("com/traceability/inventory/PackedOrderService.java::IN_WAREHOUSE_SQL", "packed and still here (paired with shippedPastCreated) — unpack list gate");
        allow("com/traceability/inventory/PackedOrderService.java::NEEDS_UNPACK_SQL", "cancel-pending packed order needs unpacking — pipeline gate");
        allow("com/traceability/inventory/PackedOrderService.java::list", "Packed orders list rows, already limited to IN_WAREHOUSE_SQL");
        allow("com/traceability/inventory/OrderReopen.java::reopen", "dead waybill + parcel taken apart: packed / awaiting_pickup → new — pipeline gate");
        allow("com/traceability/inventory/RepackNeeded.java::list", "repack needed: packed and still here — pipeline status in the alert payload, not rendered");
        allow("com/traceability/labels/PackLabelService.java::PACKABLE", "piece-label printing for pickable orders — pipeline gate");

        // ── waybill linking / pickups ──
        allow("com/traceability/inventory/ShipmentLinkService.java::linkByAwbScan", "AWB link: packed → awaiting_pickup transition reads the pipeline status");
        allow("com/traceability/inventory/ShipmentLinkService.java::linkAtMapTime", "exchange map-time link: pipeline status of the replacement order");
        allow("com/traceability/inventory/ShipmentLinkService.java::linkShadowLeg", "shadow leg link: shadow pipeline statuses only");
        allow("com/traceability/inventory/WaybillResolver.java::resolve", "waybill scan: pipeline status, decided together with the leg's moved state");
        allow("com/traceability/inventory/WaybillResolver.java::resolveGeneric", "generic waybill scan: same as resolve");
        allow("com/traceability/integrations/bosta/BostaPickupService.java::AWAITING_PICKUP_SQL", "schedule pickup: awaiting_pickup AND prePickupWaybillSql — pipeline + waybill");
        allow("com/traceability/integrations/bosta/BostaRelink.java::attempt", "relink: pipeline status gate on a Bosta re-link");
        allow("com/traceability/integrations/bosta/BostaOrderReconcileJob.java::reconcileTenant", "link candidates (internal job): with a no-live-shipment check");
        allow("com/traceability/courier/GenericCatchUp.java::ROWS_SQL", "generic leg catch-up (internal job): orders not packed yet");
        allow("com/traceability/courier/TrackingChanges.java::relabelReasons", "relabel reason 'packed' — pipeline status or a packed allocation");

        // ── alerts (pipeline gates or payload fields that are not rendered) ──
        allow("com/traceability/inventory/ExceptionService.java::detectTrackingChanges", "relabel alert: packed pipeline status, guarded by NOT frozenSql");
        allow("com/traceability/inventory/ExceptionService.java::detectRepackNeeded", "alert payload order_status — not rendered");
        allow("com/traceability/inventory/ExceptionService.java::detectShopifyEditConflict", "alert payload order_status — not rendered");
        allow("com/traceability/inventory/ExceptionService.java::detectClosedExchangeReplacementLive", "alert payload order_status — not rendered (leftWarehouseSql decides)");

        // ── Shopify-side / stock rules (internal) ──
        allow("com/traceability/integrations/shopify/ShopifyWebhookProcessorJob.java::handleOrderUpdated", "line edits: pipeline status after the frozen short-circuit");
        allow("com/traceability/inventory/MainReconcileRules.java::feCtes", "FE candidate prefilter — decided by piece custody + leg movement");
        allow("com/traceability/inventory/ShopifyShadowOrders.java::releaseManually", "shadow release: shadow pipeline status");
        allow("com/traceability/inventory/ShopifyShadowOrders.java::shortages", "shadow live statuses (LIVE_STATUSES_SQL) — pipeline gate");
        allow("com/traceability/inventory/VariantStockService.java::SHADOW_COMMITTED_SQL", "shadow committed demand while live — pipeline gate");

        // ── exchanges / returns / Lookup ──
        allow("com/traceability/portal/ExchangeReplacementClose.java::LIVE_REPLACEMENT_ORDERS_SQL", "internal replacement order not ended — pipeline + leftWarehouseSql");
        allow("com/traceability/portal/ExchangeReplacementClose.java::ENDED_WITH_LIVE_REPLACEMENT_SQL", "same rule as LIVE_REPLACEMENT_ORDERS_SQL, for the alert");
        allow("com/traceability/portal/LookupExchangeService.java::cancel", "cancel exchange: replacement order pipeline status (never left — checked from history)");
        allow("com/traceability/portal/LookupExchangeService.java::drawerBlock", "Lookup exchange drawer offer: replacement pipeline status");
        allow("com/traceability/portal/ReturnRequestService.java::exchangeProgress", "exchange progress 'packed' = pipeline status OR the leg left (shipmentState fallback)");
        allow("com/traceability/inventory/LookupService.java::lookupPiece", "Lookup payload order_status — not rendered (Lookup badges piece / leg state)");
        allow("com/traceability/inventory/LookupService.java::lookupTracking", "Lookup payload order_status — not rendered");
    }

    private static void allow(String key, String reason) {
        if (ALLOWED.put(key, reason) != null) throw new IllegalStateException("duplicate allowlist entry " + key);
    }

    @Test
    void everyRawStatusRead_isAnAllowlistedPipelineGate() throws IOException {
        Set<String> hits = scanAll();
        Set<String> unlisted = new TreeSet<>(hits);
        unlisted.removeAll(ALLOWED.keySet());
        assertThat(unlisted)
            .as("raw orders.status reads outside the allowlist — read OrderStatusDeriver / the newest live forward leg "
              + "(OrderLineFreeze.newestLiveForwardLegMovedSql), or add a pipeline-gate entry with a reason")
            .isEmpty();
    }

    @Test
    void noStaleAllowlistEntry() throws IOException {
        Set<String> stale = new TreeSet<>(ALLOWED.keySet());
        stale.removeAll(scanAll());
        assertThat(stale).as("allowlist entries with no raw read left — remove them").isEmpty();
        assertThat(ALLOWED.values()).allSatisfy(r -> assertThat(r).isNotBlank());
    }

    @Test
    void theFixedReadersStayOffTheList() throws IOException {
        // L5: the admin "Last orders" table shows the derived key; the list endpoint lost its raw ?status= filter.
        assertThat(ALLOWED).doesNotContainKey("com/traceability/admin/records/AdminRecordReads.java::merchant");
        String list = join(Files.readString(SRC_MAIN.resolve("com/traceability/fulfillment/OrderController.java")));
        assertThat(list).doesNotContain("o.status = ?::order_status");
        assertThat(list).doesNotContain("@RequestParam(required = false) String status");
    }

    @Test
    void theScanFindsReads_andIgnoresCancelledOnlyAndOtherTables() {
        assertThat(hit("\"SELECT 1 FROM warehouse_orders o \" +\n   // c\n   \"WHERE o.status IN ('new')\"")).isTrue();
        assertThat(hit("\"SELECT status FROM merchant_orders WHERE id = ?\"")).isTrue();
        assertThat(hit("\"SELECT o.status::text AS s FROM orders o\"")).isTrue();
        assertThat(hit("\"WHERE o.status <> 'cancelled'::order_status\"")).isFalse();
        assertThat(hit("\"WHERE o.status::text <> 'cancelled'\"")).isFalse();
        assertThat(hit("\"WHERE o.status = 'cancelled'\"")).isFalse();
        assertThat(hit("\"WHERE p.status = 'available' AND s.status = 'x' AND rr.status = 'approved'\"")).isFalse();
        assertThat(hit("\"SELECT status FROM pieces WHERE id = ?\"")).isFalse();
    }

    private static boolean hit(String src) {
        String l = join(src);
        return ALIAS_READ.matcher(l).find() || SELECT_READ.matcher(l).find();
    }

    /** Every read as "path::member". */
    private static Set<String> scanAll() throws IOException {
        List<Path> files;
        try (Stream<Path> s = Files.walk(SRC_MAIN)) {
            files = s.filter(f -> f.toString().endsWith(".java")).toList();
        }
        Set<String> hits = new TreeSet<>();
        for (Path f : files) {
            String name = SRC_MAIN.relativize(f).toString().replace('\\', '/');
            String member = "<class>";
            boolean inTextBlock = false;
            for (String line : join(Files.readString(f)).split("\n", -1)) {
                String t = line.strip();
                if (!inTextBlock && !t.startsWith("return ")) {
                    Matcher m = NESTED_TYPE.matcher(line);
                    if (m.lookingAt()) member = m.group(1);
                    else {
                        Matcher d = MEMBER.matcher(line);
                        if (d.lookingAt()) member = d.group(1);
                    }
                }
                if (countTextBlockQuotes(line) % 2 == 1) inTextBlock = !inTextBlock;
                if (t.startsWith("*") || t.startsWith("/*") || t.startsWith("//")) continue;
                if (ALIAS_READ.matcher(line).find() || SELECT_READ.matcher(line).find()) hits.add(name + "::" + member);
            }
        }
        return hits;
    }

    private static int countTextBlockQuotes(String line) {
        int n = 0;
        for (int i = line.indexOf("\"\"\""); i >= 0; i = line.indexOf("\"\"\"", i + 3)) n++;
        return n;
    }

    static String join(String source) {
        return CONCAT.matcher(source).replaceAll("");
    }
}
