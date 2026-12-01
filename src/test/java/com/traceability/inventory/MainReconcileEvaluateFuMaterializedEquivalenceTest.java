package com.traceability.inventory;

import com.traceability.FlywayTestSupport;
import com.traceability.TestPostgres;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DB perf follow-ups (2026-12-01, ClickUp 123ru7v3m73): EVALUATE_SQL's {@code fu} CTE became {@code AS MATERIALIZED}.
 * This runs the statement before (plain {@code fu AS (}) and after on a small synthetic copy shaped like the perf repro
 * (scripts/dev/db-perf-repro/gen.sql: an order-heavy, a many-variant and a small tenant), as app_user under RLS with the
 * tenant GUC and {@code plan_cache_mode = force_custom_plan}, for random variant sets per tenant, and asserts identical
 * rows. The fixture makes {@code fulfilled_unpicked} non-zero and exercises every term it subtracts (refund restocks at
 * Main, pieces that left on the order, custody allocations on the line).
 */
@Testcontainers
class MainReconcileEvaluateFuMaterializedEquivalenceTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static final String NEW_SQL = MainReconcileRules.EVALUATE_SQL;
    static final String OLD_SQL = NEW_SQL.replace("fu AS MATERIALIZED (", "fu AS (");

    /** idx, tag, variants, orders, loose pieces. */
    static final Object[][] SHAPES = {
        {1, "orderheavy", 40, 900, 60},
        {2, "manyvariants", 600, 150, 80},
        {3, "small", 12, 60, 30},
    };

    static JdbcTemplate jdbc;

    @BeforeAll
    static void setUp() {
        FlywayTestSupport.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
            .locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        SingleConnectionDataSource one = new SingleConnectionDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres", true);
        try {
            JdbcTemplate s = new JdbcTemplate(one);
            s.execute("SET session_replication_role = replica");   // bulk shape only: skip FK + trigger checks
            s.execute("SELECT setseed(0.20261201)");
            seed(s);
            s.execute("SET session_replication_role = origin");
            s.execute("ANALYZE");
        } finally {
            one.destroy();
        }
    }

    static void seed(JdbcTemplate s) {
        s.execute("CREATE TEMP TABLE tp (idx int PRIMARY KEY, tag text, n_var int, n_ord int, n_pcs int)");
        for (Object[] r : SHAPES) s.update("INSERT INTO tp VALUES (?, ?, ?, ?, ?)", r);
        s.execute("CREATE TEMP TABLE tt AS SELECT tp.*, md5('tenant' || idx)::uuid AS tenant_id, md5('store' || idx)::uuid AS store_id, " +
            "md5('main' || idx)::uuid AS main_id, md5('other' || idx)::uuid AS other_id, (90000 + idx)::text AS main_num FROM tp");
        s.execute("INSERT INTO tenants (id, name) SELECT tenant_id, 'Synthetic ' || tag FROM tt");
        s.execute("INSERT INTO stores (id, tenant_id, shop_domain) SELECT store_id, tenant_id, 'synthetic-' || tag || '.myshopify.com' FROM tt");
        s.execute("INSERT INTO locations (id, tenant_id, name, is_fulfillment, is_default, shopify_location_id) " +
            "SELECT main_id, tenant_id, 'Traced Main', true, true, 'gid://shopify/Location/' || main_num FROM tt");
        s.execute("INSERT INTO locations (id, tenant_id, name, is_fulfillment, shopify_location_id) " +
            "SELECT other_id, tenant_id, 'Shop', false, 'gid://shopify/Location/' || (80000 + idx) FROM tt");
        s.execute("CREATE TEMP TABLE tprod AS SELECT tt.idx, tt.tenant_id, tt.store_id, g AS pn, md5('prod' || tt.idx || ':' || g)::uuid AS id " +
            "FROM tt, generate_series(1, GREATEST(1, tt.n_var / 3)) g");
        s.execute("INSERT INTO products (id, tenant_id, store_id, external_id, title) " +
            "SELECT id, tenant_id, store_id, 'gid://shopify/Product/' || (idx * 1000000 + pn), 'Product ' || pn FROM tprod");
        s.execute("CREATE TEMP TABLE tvar AS SELECT tt.idx, tt.tenant_id, vn, (tt.idx::bigint * 1000000 + vn) AS num, " +
            "md5('var' || tt.idx || ':' || vn)::uuid AS id, md5('prod' || tt.idx || ':' || (1 + (vn - 1) % GREATEST(1, tt.n_var / 3)))::uuid AS product_id " +
            "FROM tt, generate_series(1, tt.n_var) vn");
        s.execute("INSERT INTO variants (id, tenant_id, product_id, external_id, sku, title, price, shopify_inventory_item_id) " +
            "SELECT id, tenant_id, product_id, 'gid://shopify/ProductVariant/' || num, 'SKU-' || num, 'Variant ' || vn, 250, " +
            "'gid://shopify/InventoryItem/' || (num + 500000000) FROM tvar");

        // Orders: mostly awaiting pick (new / confirmed / picking), the rest packed / shipped / cancelled.
        s.execute("CREATE TEMP TABLE tord AS SELECT tt.idx, tt.tenant_id, tt.store_id, tt.main_num, tt.main_id, tt.n_var, g AS on_, " +
            "md5('ord' || tt.idx || ':' || g)::uuid AS id, (tt.idx::bigint * 10000000 + g) AS num, x.r, x.rf, " +
            "CASE WHEN x.r < 0.60 THEN 'new' WHEN x.r < 0.70 THEN 'confirmed' WHEN x.r < 0.75 THEN 'picking' " +
            "     WHEN x.r < 0.85 THEN 'awaiting_pickup' WHEN x.r < 0.93 THEN 'cancelled' ELSE 'delivered' END AS status, " +
            "1 + (random() < 0.45)::int + (random() < 0.2)::int AS n_lines " +
            "FROM tt, generate_series(1, tt.n_ord) g, LATERAL (SELECT random() + 0 * g AS r, random() + 0 * g AS rf) x");
        s.execute("CREATE TEMP TABLE tline AS SELECT o.idx, o.tenant_id, o.id AS order_id, o.num AS onum, l AS ln, " +
            "md5('oi' || o.id || ':' || l)::uuid AS id, (o.num * 10 + l) AS li_num, " +
            "1 + floor(power(random(), 2.5) * o.n_var)::int AS vn, 1 + (random() < 0.3)::int + (random() < 0.1)::int AS qty " +
            "FROM tord o, generate_series(1, o.n_lines) l");
        s.execute("ALTER TABLE tline ADD COLUMN vnum bigint, ADD COLUMN variant_id uuid");
        s.execute("UPDATE tline l SET vnum = v.num, variant_id = v.id FROM tvar v WHERE v.idx = l.idx AND v.vn = l.vn");
        // Fulfillments: 55 % of non-cancelled orders; 70 % of those at Main; some cancelled / errored; ~1 in 8 fulfilled
        // orders carries a refund restock line (at Main or elsewhere) for its first line.
        s.execute("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, placed_at, created_at, raw) " +
            "SELECT o.id, o.tenant_id, o.store_id, 'gid://shopify/Order/' || o.num, '#' || o.on_, o.status::order_status, " +
            "       now() - (random() * 60) * interval '1 day', now() - (random() * 60) * interval '1 day', " +
            "       jsonb_build_object('id', o.num, " +
            "         'cancelled_at', CASE WHEN o.status = 'cancelled' THEN now()::text END, " +
            "         'line_items', li.items, " +
            "         'fulfillments', CASE WHEN o.rf < 0.55 AND o.status <> 'cancelled' THEN jsonb_build_array(jsonb_build_object(" +
            "             'id', o.num * 3, 'created_at', now()::text, " +
            "             'status', CASE WHEN o.rf < 0.04 THEN 'cancelled' WHEN o.rf < 0.06 THEN 'error' ELSE 'success' END, " +
            "             'location_id', CASE WHEN o.rf < 0.385 THEN o.main_num::bigint ELSE 80000 + o.idx END, " +
            "             'line_items', li.items)) ELSE '[]'::jsonb END, " +
            "         'refunds', CASE WHEN o.rf < 0.55 AND o.r * 8 - floor(o.r * 8) < 0.125 THEN jsonb_build_array(jsonb_build_object(" +
            "             'refund_line_items', jsonb_build_array(jsonb_build_object('restock_type', 'return', 'quantity', 1, " +
            "                 'location_id', CASE WHEN o.rf < 0.3 THEN o.main_num::bigint ELSE 80000 + o.idx END, " +
            "                 'line_item', jsonb_build_object('variant_id', li.first_vnum))))) ELSE '[]'::jsonb END) " +
            "FROM tord o JOIN LATERAL (SELECT jsonb_agg(jsonb_build_object('id', l.li_num, 'admin_graphql_api_id', 'gid://shopify/LineItem/' || l.li_num, " +
            "    'variant_id', l.vnum, 'quantity', l.qty, 'current_quantity', l.qty) ORDER BY l.ln) AS items, " +
            "    (array_agg(l.vnum ORDER BY l.ln))[1] AS first_vnum FROM tline l WHERE l.order_id = o.id) li ON true");
        s.execute("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, external_id, raw) " +
            "SELECT l.id, l.tenant_id, l.order_id, l.variant_id, l.qty, 'gid://shopify/LineItem/' || l.li_num, " +
            "jsonb_build_object('quantity', l.qty, 'current_quantity', l.qty) FROM tline l");
        // A forward leg for shipped orders and for a quarter of the awaiting ones (some only a pre-pickup waybill).
        s.execute("INSERT INTO shipments (id, tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, created_at) " +
            "SELECT md5('sh' || o.id)::uuid, o.tenant_id, o.id, 'bosta', (1000000000 + o.num % 900000000)::text || o.idx, " +
            "  (CASE WHEN o.status IN ('delivered') THEN 'delivered' WHEN o.status = 'awaiting_pickup' THEN 'created' " +
            "        WHEN o.rf > 0.9 THEN 'with_courier' ELSE 'created' END)::shipment_internal_state, 'forward', now() - interval '1 day' " +
            "FROM tord o WHERE o.status IN ('awaiting_pickup', 'delivered') OR (o.status IN ('new', 'confirmed') AND (o.r * 100)::int % 4 = 0)");

        // Pieces on lines of awaiting-pick orders: reserved with an active allocation (custody on the line), or already
        // left on the order (with_courier, its event naming the order); plus loose stock at Main.
        s.execute("CREATE TEMP TABLE tpc AS " +
            "SELECT l.idx, l.tenant_id, l.variant_id, l.order_id, l.id AS oi_id, " +
            "       CASE WHEN x.k < 0.35 THEN 'reserved' ELSE 'with_courier' END AS status, 'P' || substr(md5(random()::text), 1, 14) AS pid " +
            "FROM tline l JOIN tord o ON o.id = l.order_id, LATERAL (SELECT random() + 0 * l.li_num AS k) x " +
            "WHERE o.status IN ('new', 'confirmed', 'picking') AND x.k < 0.55 " +
            "UNION ALL " +
            "SELECT tt.idx, tt.tenant_id, md5('var' || tt.idx || ':' || (1 + floor(random() * tt.n_var)::int))::uuid, NULL, NULL, " +
            "       CASE WHEN random() < 0.9 THEN 'available' ELSE 'damaged' END, 'P' || substr(md5(random()::text), 1, 14) " +
            "FROM tt, generate_series(1, tt.n_pcs) g");
        s.execute("INSERT INTO pieces (id, tenant_id, variant_id, barcode, status, current_location_id, current_order_id, created_at) " +
            "SELECT p.pid, p.tenant_id, p.variant_id, p.pid, p.status::piece_status, " +
            "  CASE WHEN p.status = 'with_courier' THEN NULL ELSE tt.main_id END, p.order_id, now() - interval '30 days' " +
            "FROM tpc p JOIN tt ON tt.idx = p.idx");
        s.execute("INSERT INTO piece_events (tenant_id, piece_id, event_type, from_status, to_status, order_id, occurred_at) " +
            "SELECT p.tenant_id, p.pid, 'handed_to_courier', 'awaiting_pickup', 'with_courier', p.order_id, now() - interval '1 day' " +
            "FROM tpc p WHERE p.status = 'with_courier'");
        s.execute("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) " +
            "SELECT p.tenant_id, p.oi_id, p.pid, " +
            "  (CASE WHEN p.status = 'reserved' THEN (CASE WHEN random() < 0.85 THEN 'active' ELSE 'released' END) ELSE 'packed' END)::allocation_status " +
            "FROM tpc p WHERE p.oi_id IS NOT NULL");
    }

    static UUID tenant(int idx) { return md5Uuid("tenant" + idx); }
    static UUID main(int idx) { return md5Uuid("main" + idx); }
    static UUID variant(int idx, int vn) { return md5Uuid("var" + idx + ":" + vn); }

    static UUID md5Uuid(String s) {
        return jdbc.queryForObject("SELECT md5(?)::uuid", UUID.class, s);
    }

    /** Runs sql as app_user under RLS, tenant GUC set, custom plans — the app's shape. Rows sorted by variant. */
    static List<Map<String, Object>> run(String sql, int idx, List<UUID> ids, boolean settle) {
        DriverManagerDataSource ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        JdbcTemplate app = new JdbcTemplate(ds);
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(app);
        UUID t = tenant(idx);
        return new TransactionTemplate(new DataSourceTransactionManager(ds)).execute(st -> {
            app.execute("SET LOCAL ROLE app_user");
            app.execute("SET LOCAL plan_cache_mode = force_custom_plan");
            app.queryForObject("SELECT set_config('app.current_tenant', ?, true)", String.class, t.toString());
            List<Map<String, Object>> rows = new ArrayList<>(named.queryForList(sql, new MapSqlParameterSource("t", t)
                .addValue("main", main(idx)).addValue("mainGid", "gid://shopify/Location/" + (90000 + idx))
                .addValue("mainNum", String.valueOf(90000 + idx)).addValue("ids", MainReconcileService.uuidArray(ids))
                .addValue("cancelWindowMinutes", 30).addValue("settle", settle).addValue("holdMinutes", 60)));
            rows.sort((a, b) -> a.get("variant_id").toString().compareTo(b.get("variant_id").toString()));
            return rows;
        });
    }

    static int num(Map<String, Object> r, String k) {
        Object v = r.get(k);
        return v == null ? 0 : v instanceof BigDecimal d ? d.intValue() : ((Number) v).intValue();
    }

    @Test
    void oldStatementIsTheOnlyDifference() {
        assertThat(OLD_SQL).isNotEqualTo(NEW_SQL);
        assertThat(OLD_SQL.replace("fu AS (", "fu AS MATERIALIZED (")).isEqualTo(NEW_SQL);
        assertThat(NEW_SQL.split("fu AS MATERIALIZED \\(", -1)).as("exactly one fu CTE").hasSize(2);
    }

    @Test
    void randomVariantSets_perTenantShape_identicalRows() {
        Random rnd = new Random(20261201L);
        for (Object[] shape : SHAPES) {
            int idx = (int) shape[0], nVar = (int) shape[2];
            List<Integer> all = new ArrayList<>();
            for (int v = 1; v <= nVar; v++) all.add(v);
            int nonZeroFu = 0;
            List<List<UUID>> sets = new ArrayList<>();
            for (int size : new int[] {1, 7, 25, 200, nVar}) {
                for (int k = 0; k < 2; k++) {
                    Collections.shuffle(all, rnd);
                    List<UUID> ids = new ArrayList<>();
                    for (int v : all.subList(0, Math.min(size, nVar))) ids.add(variant(idx, v));
                    sets.add(ids);
                }
            }
            // a set with another tenant's variants mixed in (never match: v filters the tenant)
            List<UUID> mixed = new ArrayList<>(sets.get(2));
            mixed.add(variant(idx == 1 ? 2 : 1, 1));
            sets.add(mixed);

            for (List<UUID> ids : sets) {
                for (boolean settle : new boolean[] {true, false}) {
                    List<Map<String, Object>> before = run(OLD_SQL, idx, ids, settle);
                    List<Map<String, Object>> after = run(NEW_SQL, idx, ids, settle);
                    assertThat(after).as("tenant %s, %d ids, settle %s", shape[1], ids.size(), settle)
                        .containsExactlyElementsOf(before);
                    assertThat(before).hasSize(new java.util.HashSet<>(ids).size() - (ids == mixed ? 1 : 0));
                    nonZeroFu += (int) before.stream().filter(r -> num(r, "fulfilled_unpicked") > 0).count();
                }
            }
            assertThat(nonZeroFu).as("tenant %s: the fixture reaches fulfilled_unpicked", shape[1]).isPositive();
        }
    }

    @Test
    void fixture_exercisesEverySubtractedTerm() {
        // Some awaiting-pick, Main-fulfilled line has (a) a custody allocation, (b) a piece that left on the order,
        // (c) a refund restock at Main — so a wrong fu would show.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM allocations a JOIN pieces p ON p.id = a.piece_id " +
            "WHERE a.status = 'active' AND p.status = 'reserved'", Integer.class)).isPositive();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM piece_events WHERE to_status = 'with_courier' AND order_id IS NOT NULL",
            Integer.class)).isPositive();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders o, jsonb_array_elements(o.raw->'refunds') r, " +
            "jsonb_array_elements(r->'refund_line_items') rli WHERE rli->>'location_id' = (90000 + " +
            "(SELECT t.idx FROM (VALUES (1), (2), (3)) t(idx) WHERE md5('tenant' || t.idx)::uuid = o.tenant_id))::text",
            Integer.class)).isPositive();
    }
}
