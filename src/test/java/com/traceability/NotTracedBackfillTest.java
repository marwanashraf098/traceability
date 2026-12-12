package com.traceability;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Queue-gating-not-traced spec — V57 migration backfill.
 *
 * Runs Flyway twice against the same container: first up to V56 (pre-feature schema) to seed
 * the stuck population directly, then to the latest version so only V57 executes and its
 * backfill UPDATE runs against real, pre-existing rows — not the empty schema every other
 * migration test starts from.
 *
 * Fixture shape mirrors the confirmed production population (Jumi, 58 orders): status='new',
 * on_hold=false, zero allocations, forward-leg shipment already 'delivered'. A sibling
 * "traced" order — same status, same terminal shipment state, but WITH a packed allocation —
 * proves the zero-allocation guard, not just the shipment-state check, gates the backfill.
 */
@Testcontainers
class NotTracedBackfillTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    @Test
    void backfill_tagsStuckPopulation_leavesTracedOrderUntouched() throws Exception {
        // 1. Migrate up to V56 only — schema as it existed before this feature.
        Flyway toV56 = FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .target("56")
                .load();
        MigrateResult r1 = toV56.migrate();
        assertThat(r1.success).as("migration to V56 must succeed").isTrue();

        UUID tenantId      = UUID.randomUUID();
        UUID storeId       = UUID.randomUUID();
        UUID productId     = UUID.randomUUID();
        UUID variantId     = UUID.randomUUID();
        UUID stuckOrderId  = UUID.randomUUID();
        UUID tracedOrderId = UUID.randomUUID();
        UUID tracedItemId  = UUID.randomUUID();
        String tracedPieceId = "BFTRACEDPIECE001";

        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {

            exec(conn, "INSERT INTO tenants (id, name) VALUES (?, 'BackfillTenant')", tenantId);
            exec(conn, "INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                       "VALUES (?, ?, 'shopify', 'backfill.myshopify.com', 'disconnected')",
                       storeId, tenantId);
            exec(conn, "INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                       "VALUES (?, ?, ?, 'BF-PROD', 'BF Product', 'active')",
                       productId, tenantId, storeId);
            exec(conn, "INSERT INTO variants (id, tenant_id, product_id, external_id, title) " +
                       "VALUES (?, ?, ?, 'BF-VAR', 'BF Variant')",
                       variantId, tenantId, productId);

            // Stuck order: status='new', zero allocations, forward shipment already 'delivered'.
            exec(conn, "INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, on_hold, placed_at) " +
                       "VALUES (?, ?, ?, 'EXT-BF-STUCK', '#BF-STUCK', 'new'::order_status, false, now())",
                       stuckOrderId, tenantId, storeId);
            exec(conn, "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg) " +
                       "VALUES (?, ?, 'bosta', 'BF-TN-STUCK', 'delivered'::shipment_internal_state, 'forward')",
                       tenantId, stuckOrderId);

            // Traced order: same status + same terminal shipment state, but HAS a packed
            // allocation — must be left untouched by the backfill.
            exec(conn, "INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, on_hold, placed_at) " +
                       "VALUES (?, ?, ?, 'EXT-BF-TRACED', '#BF-TRACED', 'new'::order_status, false, now())",
                       tracedOrderId, tenantId, storeId);
            exec(conn, "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg) " +
                       "VALUES (?, ?, 'bosta', 'BF-TN-TRACED', 'delivered'::shipment_internal_state, 'forward')",
                       tenantId, tracedOrderId);
            exec(conn, "INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) " +
                       "VALUES (?, ?, ?, ?, 1)",
                       tracedItemId, tenantId, tracedOrderId, variantId);
            exec(conn, "INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) " +
                       "VALUES (?, ?, ?, ?, 'BF900001', 'packed'::piece_status)",
                       tracedPieceId, tenantId, variantId, "PC-" + tracedPieceId);
            exec(conn, "INSERT INTO allocations (id, tenant_id, order_item_id, piece_id, status) " +
                       "VALUES (gen_random_uuid(), ?, ?, ?, 'packed'::allocation_status)",
                       tenantId, tracedItemId, tracedPieceId);
        }

        // 2. Apply the rest of the migrations — V57 (this test's subject) and whatever
        //    has landed since (V58, an unrelated allocations backfill that only touches
        //    'available' pieces; V59, a locations.is_fulfillment column add + backfill;
        //    V60, a CHECK constraint widen on shopify_inventory_adjustments; V61, a
        //    one-fulfillment-location-per-tenant unique index; V62, the FR-21 stock-take
        //    tables; V63, a CHECK constraint fix on stock_take_shopify_syncs.status; V64,
        //    the FR-22 transfers tables; V65, the out_on_transfer/sold piece_status enum
        //    additions; V66, transfer_pieces.created_at; V67, a locations delivery-
        //    profile-activation status column; and V68, the id-DESC sweep's corrective
        //    not_traced backfill — V68's own effect is exercised separately in
        //    V68NotTracedRecencyFixTest, so its presence here doesn't affect this test's
        //    assertions beyond the count; V69, a nullable products.image_url column add
        //    (metadata only, no data touched by this test); V70/V71/V72, the Overview
        //    dashboard's three additive columns (variants.unit_cost, tenants.low_stock_
        //    threshold, tenants.onboarding_dismissed_at — all metadata-only, no data
        //    touched by this test); V73, the FR-24 returns-session tables (new tables,
        //    no existing data touched); and V74, the FR-EXCHANGE Phase 1 exchanges table +
        //    dead-seed-row delete + one-time backfill (the backfill UPDATE only touches
        //    unlinked_bosta_deliveries rows with bosta_order_type='EXCHANGE', none of which
        //    exist in this test's fixtures — no interaction with the stuck/traced orders here);
        //    and V75/V76/V77, three index-only Overview-trends migrations (orders(tenant_id,
        //    placed_at), shipments(tenant_id, created_at), shipment_status_history(tenant_id,
        //    internal_state, occurred_at) — no policy change, no data touched); V78,
        //    the Phase A inventory-backend index-only migration (pieces(tenant_id,
        //    current_location_id, status) — no policy change, no data touched); V79,
        //    two more index-only migrations on shopify_inventory_adjustments (tenant_id,
        //    created_at) and (tenant_id, variant_id) — no policy change, no data touched);
        //    V80, the FR-13.x piece_status enum additions (voided, on_hold — statements-
        //    only, no data touched, same executeInTransaction-safe pattern as V65); V81,
        //    pieces.condition (new column, DEFAULT 'good' backfills every existing row
        //    metadata-only, no interaction with the stuck/traced orders here); V82,
        //    the shopify_inventory_adjustments trigger_type/status CHECK widen for FR-13.x
        //    void/hold (constraint-only, no data touched); V83, tenants.
        //    onboarding_manual_steps jsonb column add (metadata-only, no data touched);
        //    V90, transfers.source_location_id (new nullable column, no data touched,
        //    no interaction with the stuck/traced orders here); V91, a nullable
        //    shopify_oauth_state.host column + consume_shopify_oauth_state() signature
        //    change (OAuth install-flow only, no interaction with the stuck/traced
        //    orders here); V92, the new order_notes table (new table, no existing
        //    data touched, no interaction with the stuck/traced orders here); V93,
        //    tenants.is_demo (new column, DEFAULT false backfills every existing row
        //    metadata-only) + the new demo_leads table (no existing data touched, no
        //    interaction with the stuck/traced orders here); and V94, the
        //    check_demo_rate_limit() DEFINER function (function-only, no data touched,
        //    no interaction with the stuck/traced orders here); and V95, exchanges.
        //    matched_order_id/match_method/matched_at (new nullable columns) + a widened
        //    status CHECK (strict superset of the old allowed values — no existing row
        //    can violate it) + a new partial index (no data touched, no interaction with
        //    the stuck/traced orders here); and V97, exchanges.auto_matched (new NOT
        //    NULL DEFAULT false column, metadata-only backfill, no interaction with the
        //    stuck/traced orders here); and V98, shipments.return_intake_completed_at
        //    (nullable) + tenants.return_unscanned_window_days (NOT NULL DEFAULT 3) + a
        //    backfill UPDATE touching only shipment_leg='return' rows, none of which
        //    exist in this test's fixtures — no interaction with the stuck/traced orders;
        //    and V99, a data-only address correction touching only orders with a type-25
        //    return leg, none of which exist in this test's fixtures; and V100, the returns
        //    portal foundation (new tables/columns, a forward-leg delivered_at backfill that
        //    only sets the new column, a new index and a DEFINER function — no status,
        //    not_traced_at or allocation data touched); and V101, shipments return-intake
        //    outcome/by/session columns + a backfill touching only already-stamped return legs;
        //    and V102, return_requests reference/customer_note (no rows in these fixtures); and V103,
        //    tenants portal branding columns (nullable, no backfill).
        Flyway toLatest = FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load();
        MigrateResult r2 = toLatest.migrate();
        assertThat(r2.success).as("migrations after V56 must succeed").isTrue();
        assertThat(r2.migrationsExecuted).as("V57 + V58 + V59 + V60 + V61 + V62 + V63 + V64 + V65 + V66 + V67 + V68 + V69 + V70 + V71 + V72 + V73 + V74 + V75 + V76 + V77 + V78 + V79 + V80 + V81 + V82 + V83 + V84 + V85 + V86 + V87 + V88 + V89 + V90 + V91 + V92 + V93 + V94 + V95 + V96 + V97 + V98 + V99 + V100 + V101 + V102 + V103 + V104 + V105 + V106 + V107 + V108 + V109 + V110 + V111 + V112 + V113 + V114 + V115 + V116 + V117 + V118 + V119 + V120 + V121 + V122 + V123 + V124 + V125 + V126 + V127 + V128 + V129 + V130 + V131 + V132 + V133 + V134 + V135 + V136 + V137 + V138 + V139 + V140 + V141 + V142 + V143 + V144 + V145 + V146 + V147 + V148 + V149 + V150 + V151 + V152 + V153 + V154 + V155 + V156 + V157 + V158 + V159 + V160 + V161 + V162 + V163 + V164 + V165 + V166 + V167 + V168 + V169 + V170 + V171 + V172 + V173 + V174 + V175 + V176 + V177 + V178 + V179 + V180 + V181 + V182 + V183 + V184 + V185 + V186 + V187 + V188 + V189 + V190 + V191 + V192 + V193 + V194 + V195 + V196 + V197 + V198 + V199 + V200 + V201 + V202 + V203 + V204 + V205 + V206 + V207 + V208 + V209 + V210 + V211 + V212 + V213 + V214 + V215 + V216 + V217 + V218 + V219 + V220 + V221 + V222 + V223 + V224 + V225 + V226 + V227 + V228 + V229 + V230 + V231 + V232 + V233 + V234 + V235 + V236 + V237 + V238 + V239 + V240 + V241 + V242 + V243 + V244 + V245 + V246 + V247 + V248 + V249 + V250 + V251 + V252 + V253 + V254 + V255 + V256 + V257 + V258 + V259 + V260 + V261 + V262 + V263 + V264 + V265 + V266 + V267 + V268 + V269 + V270 + V271 + V272 + V273 + V274 + V275 + V276 + V277 + V278 + V279 + V280 + V281 + V282 + V283 + V284 + V285 + V286 + V287 + V288 + V289 + V290 + V291 + V292 + V293 + V295 + V296 pending after V56 (V294 not in this branch)").isEqualTo(239);

        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            assertThat(notTracedAt(conn, stuckOrderId))
                    .as("stuck order (zero allocations, terminal forward shipment) must be tagged")
                    .isNotNull();
            assertThat(notTracedAt(conn, tracedOrderId))
                    .as("traced order (has a packed allocation) must be left untouched")
                    .isNull();
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static void exec(Connection conn, String sql, Object... params) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.execute();
        }
    }

    private static Timestamp notTracedAt(Connection conn, UUID orderId) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT not_traced_at FROM orders WHERE id = ?")) {
            ps.setObject(1, orderId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getTimestamp("not_traced_at");
            }
        }
    }
}
