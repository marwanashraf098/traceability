package com.traceability;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs all Flyway migrations against a real PostgreSQL container and
 * verifies structural guarantees: RLS policies on every tenant-scoped
 * table and INSERT-only enforcement on piece_events.
 */
@Testcontainers
// A migration that hangs (e.g. CREATE INDEX CONCURRENTLY under Flyway's transactional lock) fails here instead of
// hanging the suite. SEPARATE_THREAD: a JDBC call blocked on a lock ignores the interrupt SAME_THREAD sends.
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MigrationSmokeTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    /** Every tenant-scoped table must have the tenant_isolation policy. */
    private static final List<String> TENANT_SCOPED_TABLES = List.of(
            "tenants", "users", "stores", "courier_accounts",
            "locations", "products", "variants", "receipts",
            "pieces", "piece_events", "orders", "order_items",
            "allocations", "shipments", "pickups",
            "pickup_shipments", "webhook_events", "refresh_tokens",
            "unlinked_bosta_deliveries",
            "receipt_lines", "label_reprints",
            "exception_resolutions",
            "shopify_webhook_events",
            "shipment_status_history",
            "shopify_inventory_adjustments",
            "piece_counters",
            "stock_take_sessions",
            "stock_take_scope_variants",
            "stock_take_expected",
            "stock_take_scans",
            "stock_take_shopify_syncs",
            "return_sessions",
            "return_session_items",
            "return_session_shipments",
            "return_requests",
            "return_request_items",
            "return_request_events",
            "return_refunds",
            "portal_lookup_attempts",
            "exchanges",
            "order_notes",
            "tenant_ad_attribution",
            "untracked_unit_intakes",
            "transfer_shopify_syncs",
            "portal_assets",
            "return_request_photos",
            "label_code_batches",
            "label_codes",
            "tag_sessions",
            "stock_take_untagged_counts",
            "shopify_returns",
            "shopify_return_lines",
            "shopify_exchange_lines",
            "shopify_fulfillment_orders",
            "shopify_rfo_dispositions",
            "portal_fee_rules",
            "portal_fee_area_overrides",
            "return_request_amounts",
            "user_ui_state",
            "paid_plans_announcement_state",
            "bazar_events",
            "bazar_event_prices",
            "bazar_sale_counters",
            "bazar_sales",
            "bazar_payments",
            "bazar_day_closes",
            "bazar_receipts",
            "bazar_event_sellers",
            "bazar_seller_invites",
            "bazar_event_product_numbers",
            "billing_customers",
            "billing_payment_methods",
            "billing_subscriptions",
            "billing_periods",
            "billing_charge_attempts",
            "billing_events",
            "billing_trial_claims", "billing_webhook_events"
    );

    @Test
    void migrationsSucceedAndStructuralGuaranteesHold() throws Exception {
        // 1. Run migrations
        Flyway flyway = FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(),
                        POSTGRES.getUsername(),
                        POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load();

        MigrateResult result = flyway.migrate();
        assertThat(result.success)
                .as("Flyway migrations must succeed")
                .isTrue();
        assertThat(result.migrationsExecuted)
                .as("all migrations V1–V283 must execute (V38 was never used; V281 is held by an unmerged branch — 281 files)")
                .isEqualTo(281);

        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword())) {

            // 2. Every tenant-scoped table must have the RLS policy
            String policySql = """
                    SELECT COUNT(*) FROM pg_policies
                    WHERE schemaname = 'public'
                      AND policyname  = 'tenant_isolation'
                      AND tablename   = ?
                    """;
            for (String table : TENANT_SCOPED_TABLES) {
                try (PreparedStatement ps = conn.prepareStatement(policySql)) {
                    ps.setString(1, table);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        assertThat(rs.getInt(1))
                                .as("RLS policy 'tenant_isolation' missing on table: " + table)
                                .isGreaterThan(0);
                    }
                }
            }

            // 3. RLS must be enabled (not just defined) on piece_events
            String rlsEnabledSql = """
                    SELECT relrowsecurity FROM pg_class
                    WHERE relname = 'piece_events'
                      AND relnamespace = 'public'::regnamespace
                    """;
            try (PreparedStatement ps = conn.prepareStatement(rlsEnabledSql);
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getBoolean("relrowsecurity"))
                        .as("RLS must be enabled on piece_events")
                        .isTrue();
            }

            // 4. app_user must NOT have UPDATE on piece_events
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT has_table_privilege('app_user', 'piece_events', 'UPDATE')");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getBoolean(1))
                        .as("app_user must NOT have UPDATE on piece_events")
                        .isFalse();
            }

            // 5. app_user must NOT have DELETE on piece_events
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT has_table_privilege('app_user', 'piece_events', 'DELETE')");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getBoolean(1))
                        .as("app_user must NOT have DELETE on piece_events")
                        .isFalse();
            }

            // 6. app_user MUST have INSERT on piece_events
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT has_table_privilege('app_user', 'piece_events', 'INSERT')");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getBoolean(1))
                        .as("app_user must have INSERT on piece_events")
                        .isTrue();
            }

            // 7. Seed data: Bosta state mapping rows present.
            // V74 deletes the 41:EXCHANGE row (FR-EXCHANGE Phase 1) — it wrongly mapped the
            // exchange's outbound leg to 'returning'; type.code=30 deliveries now bypass this
            // table entirely (BostaWebhookJob step 6.5, ahead of stateMapper.map()). 27→26.
            // V122 adds 20:RETURN TO ORIGIN and 41:RETURN TO ORIGIN → 'returning'. 26→28.
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM bosta_state_mappings");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getInt(1))
                        .as("bosta_state_mappings must be seeded")
                        .isEqualTo(28);
            }

            // 8. Seed data: all 22 NDR code rows present (11 forward + 11 return)
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM ndr_codes");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getInt(1))
                        .as("ndr_codes must be seeded")
                        .isEqualTo(26);
            }

            // 9. Critical NDR codes (26-30) must be marked critical
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM ndr_codes WHERE code BETWEEN 26 AND 30 AND severity = 'critical'");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getInt(1))
                        .as("NDR codes 26–30 must have severity=critical")
                        .isEqualTo(5);
            }

            // 10. Two Bosta webhook rows with NULL external_event_id must both insert.
            // A UNIQUE NULLS NOT DISTINCT constraint would block the second row; the
            // partial unique index (WHERE external_event_id IS NOT NULL) must not.
            conn.prepareStatement("""
                    INSERT INTO webhook_events (source, topic, payload)
                    VALUES ('bosta', 'state_change', '{"test":1}'),
                           ('bosta', 'state_change', '{"test":2}')
                    """).execute();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM webhook_events WHERE source = 'bosta' AND external_event_id IS NULL");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getInt(1))
                        .as("Two Bosta webhook rows with NULL external_event_id must both be stored")
                        .isEqualTo(2);
            }

            // 11. pieces.id column must be type text (ULID), not uuid.
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT data_type FROM information_schema.columns " +
                    "WHERE table_schema = 'public' AND table_name = 'pieces' AND column_name = 'id'");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getString("data_type"))
                        .as("pieces.id must be text (app-generated ULID), not uuid")
                        .isEqualTo("text");
            }

            // 12. auth_lookup_user returns a seeded user without app.current_tenant GUC set.
            // SECURITY DEFINER lets the function read across tenants regardless of GUC state.
            conn.prepareStatement("""
                    INSERT INTO tenants (id, name) VALUES
                        ('aaaaaaaa-0000-0000-0000-000000000001', 'SmokeTestTenant')
                    """).execute();
            conn.prepareStatement("""
                    INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES
                        ('bbbbbbbb-0000-0000-0000-000000000001',
                         'aaaaaaaa-0000-0000-0000-000000000001',
                         'Smoke User', 'smoke@test.local', '$2a$hash', 'owner')
                    """).execute();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT user_id::text FROM auth_lookup_user('smoke@test.local')");
                 ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next())
                        .as("auth_lookup_user must return a row for a seeded active user")
                        .isTrue();
                assertThat(rs.getString("user_id"))
                        .as("auth_lookup_user must return the correct user_id")
                        .isEqualTo("bbbbbbbb-0000-0000-0000-000000000001");
            }
        }
    }

    /**
     * V59 backfill must set is_fulfillment=true for exactly the is_default=true
     * rows that existed before the migration ran, and leave others false.
     * Uses its own container (rather than the shared POSTGRES) so pre-existing
     * data can be seeded at V58 before V59's backfill fires.
     */
    @Test
    void v59Backfill_setsIsFulfillmentForDefaultLocationsOnly() throws Exception {
        try (PostgreSQLContainer<?> pg = TestPostgres.newContainer()
                .withDatabaseName("traceability_backfill_test")
                .withUsername("postgres")
                .withPassword("postgres")) {
            pg.start();

            FlywayTestSupport.configure()
                    .dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
                    .locations("classpath:db/migration")
                    .target(org.flywaydb.core.api.MigrationVersion.fromVersion("58"))
                    .load()
                    .migrate();

            UUID tenantId      = UUID.randomUUID();
            UUID defaultLocId  = UUID.randomUUID();
            UUID otherLocId    = UUID.randomUUID();

            try (Connection conn = DriverManager.getConnection(
                    pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO tenants (id, name) VALUES (?, 'BackfillTestTenant')")) {
                    ps.setObject(1, tenantId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO locations (id, tenant_id, name, type, is_default) " +
                        "VALUES (?, ?, 'Main Warehouse', 'warehouse', true)")) {
                    ps.setObject(1, defaultLocId);
                    ps.setObject(2, tenantId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO locations (id, tenant_id, name, type, is_default) " +
                        "VALUES (?, ?, 'Showroom', 'showroom', false)")) {
                    ps.setObject(1, otherLocId);
                    ps.setObject(2, tenantId);
                    ps.executeUpdate();
                }
            }

            MigrateResult result = FlywayTestSupport.configure()
                    .dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();
            assertThat(result.success).as("remaining migrations through V59 must succeed").isTrue();

            try (Connection conn = DriverManager.getConnection(
                    pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT is_fulfillment FROM locations WHERE id = ?")) {
                    ps.setObject(1, defaultLocId);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        assertThat(rs.getBoolean(1))
                                .as("is_default=true location must be backfilled to is_fulfillment=true")
                                .isTrue();
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT is_fulfillment FROM locations WHERE id = ?")) {
                    ps.setObject(1, otherLocId);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        assertThat(rs.getBoolean(1))
                                .as("is_default=false location must NOT be backfilled")
                                .isFalse();
                    }
                }
            }
        }
    }
}
