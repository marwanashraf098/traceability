package com.traceability.admin;

import com.traceability.FlywayTestSupport;
import com.traceability.TestPostgres;
import com.traceability.admin.search.IdentifierDetector;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Super admin A2a — hatch #18 (V269): {@code admin_resolve(kind, value)} and {@code admin_tenant_list()}.
 *
 *   g1 EXECUTE is held by traced_admin only — never PUBLIC, app_user, anon or authenticated; the owner is BYPASSRLS.
 *   g2 app_user calling either function is refused (42501).
 *   r1 the hatch returns ids and non-PII labels only: no fixture phone, name, address or email in any column, for any
 *      kind (searching BY phone / email included).
 *   r2 cross-tenant: the same AWB in two tenants returns both (+ a same-tenant positive control: only one tenant has
 *      the Bosta shipment).
 *   r3 every identifier type is found from what an admin types, through IdentifierDetector (realistic fixtures: a bare
 *      numeric Bosta AWB, a hub-prefixed one, P- / PC- piece codes, a label code, a phone typed with Arabic-Indic
 *      digits, #-prefixed and bare order numbers, a Shopify numeric id, an RR- reference, an email, a shop domain, a
 *      merchant name, a record id).
 *   r4 a kind the hatch doesn't know, an empty or over-long value → nothing; a malformed uuid → nothing (no error).
 *   r5 admin_tenant_list returns id, name, created_at, status only.
 *   e1 EXPLAIN (auto_explain, nested statements, seq scan off): no indexed path seq-scans orders, shipments, pieces,
 *      return_requests, label_codes, unlinked_bosta_deliveries, exchanges or users, and every scan of them has an
 *      Index Cond (a full index scan with only a Filter fails too); each V270–V278 index is the one its path uses.
 *
 * Revert checks (2026-12-04), each red then restored: GRANT EXECUTE ... TO PUBLIC added to V269 → g1 red;
 * {@code customer_phone} appended to the order branch's match_label → r1 red; the order_number branch narrowed to
 * {@code number = p_value} (no #-strip) → r3 red; V271's index expression changed to (number) → e1 red (no index condition on orders); V277 on (kind) instead of
 * (code) → e1 red (label_codes_tenant_id_code_key's non-leading column was used instead).
 */
@Testcontainers
class AdminSearchHatchTest {

    static final UUID ALPHA = UUID.fromString("a1a1a1a1-0000-4000-8000-000000000001");
    static final UUID BETA = UUID.fromString("b2b2b2b2-0000-4000-8000-000000000002");
    static final String PHONE_TYPED = "+20 101 234 5612";
    static final String NAME = "Ahmed Mohamed";
    static final String ADDRESS = "12 Tahrir Street";
    static final String CUSTOMER_EMAIL = "ahmed.customer@example.com";
    static final String USER_EMAIL = "owner.alpha@example.com";
    static final String ADMIN_PW = "adminpw-hatch-0123456789";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static JdbcTemplate pg;
    static JdbcTemplate admin;
    static UUID alphaOrder, betaOrder, alphaShipment, alphaPiece, alphaRequest, alphaUser;

    @BeforeAll
    static void migrate() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("CREATE ROLE anon NOLOGIN");
        pg.execute("CREATE ROLE authenticated NOLOGIN");
        pg.execute("CREATE ROLE app_user LOGIN PASSWORD 'apppw'");
        Flyway flyway = FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load();
        flyway.migrate();
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + ADMIN_PW + "'");
        admin = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "traced_admin", ADMIN_PW));
        fixtures();
    }

    static void fixtures() {
        pg.update("INSERT INTO tenants (id, name) VALUES (?, 'Alpha Co'), (?, 'Beta Ltd')", ALPHA, BETA);
        UUID alphaStore = UUID.randomUUID(), betaStore = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, shop_domain) VALUES (?, ?, 'alpha-store.myshopify.com'), "
                + "(?, ?, 'beta-store.myshopify.com')", alphaStore, ALPHA, betaStore, BETA);
        alphaUser = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, phone, role) VALUES (?, ?, 'Sara Owner', ?, '01099998888', 'owner')",
                alphaUser, ALPHA, USER_EMAIL);
        alphaOrder = UUID.randomUUID();
        betaOrder = UUID.randomUUID();
        pg.update("""
                INSERT INTO orders (id, tenant_id, store_id, external_id, shopify_order_gid, number, customer_name,
                                    customer_phone, address)
                VALUES (?, ?, ?, 'gid://shopify/Order/5551234567890', 'gid://shopify/Order/5551234567890', '#1043',
                        ?, ?, jsonb_build_object('firstLine', ?::text))""",
                alphaOrder, ALPHA, alphaStore, NAME, PHONE_TYPED, ADDRESS);
        pg.update("""
                INSERT INTO orders (id, tenant_id, store_id, external_id, number, customer_name, customer_phone)
                VALUES (?, ?, ?, 'gid://shopify/Order/7770000000001', '1043', 'Mona Ali', '01155554444')""",
                betaOrder, BETA, betaStore);
        // Filler so the planner sees real selectivity (with two rows that both match, a full scan is "right").
        pg.update("""
                INSERT INTO orders (tenant_id, store_id, external_id, number, customer_phone)
                SELECT ?, ?, 'gid://shopify/Order/' || (900000 + g), '#' || (5000 + g), '0100' || lpad(g::text, 7, '0')
                  FROM generate_series(1, 400) g""", ALPHA, alphaStore);
        pg.update("""
                INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, shipment_leg, internal_state)
                SELECT o.tenant_id, o.id, 'bosta', '9' || lpad(row_number() OVER ()::text, 9, '0'), 'forward', 'delivered'
                  FROM orders o WHERE o.number LIKE '#5%'""");
        pg.update("""
                INSERT INTO return_requests (tenant_id, order_id, reference, customer_email)
                SELECT o.tenant_id, o.id, 'RR-' || translate(lpad(row_number() OVER ()::text, 6, '0'), '0123456789', 'ABCDEFGHJK'),
                       'filler' || row_number() OVER () || '@example.org'
                  FROM orders o WHERE o.number LIKE '#5%'""");
        alphaShipment = UUID.randomUUID();
        pg.update("""
                INSERT INTO shipments (id, tenant_id, order_id, provider, tracking_number, shipment_leg, internal_state)
                VALUES (?, ?, ?, 'bosta', '445040939', 'forward', 'with_courier')""", alphaShipment, ALPHA, alphaOrder);
        // The same AWB on Beta: a delivery Beta's account saw but never linked (and on Alpha, resolved).
        pg.update("""
                INSERT INTO unlinked_bosta_deliveries (tenant_id, tracking_number, bosta_state_code, bosta_order_type)
                VALUES (?, '445040939', 24, 'SEND')""", BETA);
        // Generic courier AWB, same key on both tenants.
        pg.update("""
                INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, tracking_key, carrier_name,
                                       shipment_leg, internal_state, source)
                VALUES (?, ?, 'generic', 'AR-998877', 'AR998877', 'Aramex', 'return', 'created', 'merchant_entered'),
                       (?, ?, 'generic', 'AR-998877', 'AR998877', 'Aramex', 'return', 'created', 'merchant_entered')""",
                ALPHA, alphaOrder, BETA, betaOrder);
        pg.update("INSERT INTO exchanges (tenant_id, tracking_number, raw) VALUES (?, '6612340987', '{}'::jsonb)", BETA);
        alphaRequest = UUID.randomUUID();
        pg.update("""
                INSERT INTO return_requests (id, tenant_id, order_id, reference, customer_email, bosta_tracking_number)
                VALUES (?, ?, ?, 'RR-AB2CD3', ?, '7788990011')""", alphaRequest, ALPHA, alphaOrder, CUSTOMER_EMAIL);
        UUID product = UUID.randomUUID(), variant = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, 'p1', 'Linen Shirt')",
                product, ALPHA, alphaStore);
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title) VALUES (?, ?, ?, 'v1', 'M / Blue')",
                variant, ALPHA, product);
        pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code) VALUES "
                + "('01HZX8K9Q2M3N4P5R6S7T8V9W0', ?, ?, 'PC-01HZX8K9Q2M3N4P5R6S7T8V9W0', 'P000123')", ALPHA, variant);
        UUID batch = UUID.randomUUID();
        pg.update("INSERT INTO label_code_batches (id, tenant_id, kind, count, idempotency_key, created_by) "
                + "VALUES (?, ?, 'tag', 1, 'k1', ?)", batch, ALPHA, alphaUser);
        pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode) VALUES "
                + "('01HZX8K9Q2M3N4P5R6S7T8V9W1', ?, ?, 'PC-01HZX8K9Q2M3N4P5R6S7T8V9W1')", ALPHA, variant);
        // A printed tag label bound to that piece: the code on the tag finds the piece.
        pg.update("INSERT INTO label_codes (tenant_id, code, kind, batch_id, issued_by, variant_id, status, piece_id, bound_at) "
                + "VALUES (?, 'P000999', 'tag', ?, ?, ?, 'bound', '01HZX8K9Q2M3N4P5R6S7T8V9W1', now())",
                ALPHA, batch, alphaUser, variant);
        UUID fillerBatch = UUID.randomUUID();
        pg.update("INSERT INTO label_code_batches (id, tenant_id, kind, count, idempotency_key, created_by) "
                + "VALUES (?, ?, 'tag', 400, 'k2', ?)", fillerBatch, ALPHA, alphaUser);
        pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode) "
                + "SELECT 'FILLER' || lpad(g::text, 20, '0'), ?, ?, 'PC-FILLER' || g FROM generate_series(1, 400) g",
                ALPHA, variant);
        // Bound, like most labels in production.
        pg.update("INSERT INTO label_codes (tenant_id, code, kind, batch_id, issued_by, variant_id, status, piece_id, bound_at) "
                + "SELECT ?, 'P' || (1000000 + g), 'tag', ?, ?, ?, 'bound', 'FILLER' || lpad(g::text, 20, '0'), now() "
                + "FROM generate_series(1, 400) g", ALPHA, fillerBatch, alphaUser, variant);
    }

    record Row(UUID tenantId, String tenantName, String entityType, String entityId, String label) {}

    static List<Row> resolve(String kind, String value) {
        return admin.query("SELECT * FROM admin_resolve(?, ?)",
                (rs, n) -> new Row(rs.getObject("tenant_id", UUID.class), rs.getString("tenant_name"),
                        rs.getString("entity_type"), rs.getString("entity_id"), rs.getString("match_label")),
                kind, value);
    }

    /** What the panel does: every interpretation of the typed text. */
    static List<Row> typed(String q) {
        List<Row> all = new ArrayList<>();
        for (var i : IdentifierDetector.detect(q)) all.addAll(resolve(i.kind().wire, i.value()));
        return all;
    }

    @Test
    void g1_executeTracedAdminOnly_ownerBypassRls() {
        for (String fn : List.of("admin_resolve(text,text)", "admin_tenant_list()")) {
            assertThat(pg.queryForObject("SELECT has_function_privilege('traced_admin', ?, 'EXECUTE')", Boolean.class, fn))
                    .as(fn).isTrue();
            for (String role : List.of("app_user", "anon", "authenticated")) {
                assertThat(pg.queryForObject("SELECT has_function_privilege(?, ?, 'EXECUTE')", Boolean.class, role, fn))
                        .as(role + " " + fn).isFalse();
            }
            Map<String, Object> f = pg.queryForMap("""
                    SELECT p.prosecdef, r.rolbypassrls OR r.rolsuper AS bypass,
                           coalesce(array_to_string(p.proacl, ','), '') AS acl
                      FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner WHERE p.oid = ?::regprocedure""", fn);
            assertThat(f.get("prosecdef")).as(fn + " SECURITY DEFINER").isEqualTo(true);
            assertThat(f.get("bypass")).as(fn + " owner BYPASSRLS").isEqualTo(true);
            // No PUBLIC entry ("=X/…") in the ACL.
            assertThat((String) f.get("acl")).as(fn + " acl").doesNotContain(",=X").doesNotStartWith("=X");
            List<String> grantees = pg.queryForList("""
                    SELECT DISTINCT a.grantee::regrole::text FROM pg_proc p, aclexplode(p.proacl) a
                     WHERE p.oid = ?::regprocedure AND a.privilege_type = 'EXECUTE' AND a.grantee <> p.proowner""",
                    String.class, fn);
            assertThat(grantees).as(fn + " grantees").containsExactly("traced_admin");
        }
    }

    @Test
    void g2_appUserRefused() throws SQLException {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_user", "apppw");
             Statement s = c.createStatement()) {
            assertThatThrownBy(() -> s.executeQuery("SELECT * FROM admin_resolve('order_number', '1043')"))
                    .isInstanceOf(SQLException.class).hasFieldOrPropertyWithValue("SQLState", "42501");
            assertThatThrownBy(() -> s.executeQuery("SELECT * FROM admin_tenant_list()"))
                    .isInstanceOf(SQLException.class).hasFieldOrPropertyWithValue("SQLState", "42501");
        }
    }

    @Test
    void r1_idsAndLabelsOnly_noPii() {
        List<Row> all = new ArrayList<>();
        for (String q : List.of(PHONE_TYPED, "01155554444", CUSTOMER_EMAIL, USER_EMAIL, "#1043", "445040939",
                "AR-998877", "6612340987", "7788990011", "RR-AB2CD3", "P000123", "P000999", "Alpha", "Beta",
                "alpha-store.myshopify.com", "5551234567890", alphaOrder.toString(), alphaUser.toString(),
                alphaRequest.toString(), ALPHA.toString())) {
            all.addAll(typed(q));
        }
        assertThat(all).hasSizeGreaterThan(15);
        List<String> forbidden = List.of("Ahmed", "Mohamed", "Mona", "Ali", "Sara", "5612", "2345612", "01012345612",
                "1155554444", "99998888", "Tahrir", "ahmed.customer", "example.com", "owner.alpha");
        for (Row r : all) {
            for (String v : new String[]{r.tenantName(), r.entityType(), r.entityId(), r.label()}) {
                for (String f : forbidden) assertThat(v).as(r + " carries " + f).doesNotContainIgnoringCase(f);
            }
        }
        // The result shape is exactly five columns.
        List<String> cols = admin.query("SELECT * FROM admin_resolve('order_number', '1043') LIMIT 0",
                (ResultSet rs) -> {
                    List<String> out = new ArrayList<>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) out.add(rs.getMetaData().getColumnName(i));
                    return out;
                });
        assertThat(cols).containsExactly("tenant_id", "tenant_name", "entity_type", "entity_id", "match_label");
    }

    @Test
    void r2_sameAwbInTwoTenants_bothReturned_andPositiveControl() {
        List<Row> rows = typed("445040939");
        assertThat(rows).extracting(Row::tenantId).contains(ALPHA, BETA);
        assertThat(rows).filteredOn(r -> r.entityType().equals("shipment"))
                .extracting(Row::tenantId, Row::entityId).containsExactly(org.assertj.core.groups.Tuple.tuple(ALPHA, alphaShipment.toString()));
        assertThat(rows).filteredOn(r -> r.entityType().equals("unlinked_delivery")).extracting(Row::tenantId)
                .containsExactly(BETA);
        List<Row> generic = typed("AR-998877");
        assertThat(generic).filteredOn(r -> r.entityType().equals("shipment")).extracting(Row::tenantId)
                .containsExactlyInAnyOrder(ALPHA, BETA);
        assertThat(generic.get(0).label()).contains("AR-998877").contains("Aramex");
        // Same-tenant positive control: an AWB only Beta has.
        assertThat(typed("6612340987")).extracting(Row::tenantId, Row::entityType)
                .contains(org.assertj.core.groups.Tuple.tuple(BETA, "exchange"))
                .noneMatch(t -> ALPHA.equals(t.toArray()[0]));
    }

    @Test
    void r3_everyIdentifierType() {
        assertThat(typed("445040939")).extracting(Row::entityType).contains("shipment");
        assertThat(typed("D-07-445040939")).extracting(Row::entityId).contains(alphaShipment.toString());
        assertThat(typed("BOSTA_445040939")).extracting(Row::entityId).contains(alphaShipment.toString());
        assertThat(typed("٤٤٥٠٤٠٩٣٩")).extracting(Row::entityId).contains(alphaShipment.toString());
        assertThat(typed("7788990011")).extracting(Row::entityType, Row::entityId)
                .contains(org.assertj.core.groups.Tuple.tuple("return_request", alphaRequest.toString()));
        assertThat(typed("ar998877")).extracting(Row::entityType).contains("shipment");
        // Order number: #-prefixed and bare find both stores' "#1043" and "1043".
        for (String q : List.of("#1043", "1043")) {
            assertThat(typed(q)).filteredOn(r -> r.entityType().equals("order")).extracting(Row::entityId)
                    .as(q).contains(alphaOrder.toString(), betaOrder.toString());
        }
        assertThat(typed("5551234567890")).filteredOn(r -> r.entityType().equals("order")).extracting(Row::entityId)
                .containsExactly(alphaOrder.toString());
        assertThat(typed("gid://shopify/Order/5551234567890")).extracting(Row::entityId).containsExactly(alphaOrder.toString());
        assertThat(typed("P000123")).extracting(Row::entityType, Row::entityId)
                .contains(org.assertj.core.groups.Tuple.tuple("piece", "01HZX8K9Q2M3N4P5R6S7T8V9W0"));
        assertThat(typed("ح000123")).extracting(Row::entityId).contains("01HZX8K9Q2M3N4P5R6S7T8V9W0");
        assertThat(typed("pc-01hzx8k9q2m3n4p5r6s7t8v9w0")).extracting(Row::entityId).contains("01HZX8K9Q2M3N4P5R6S7T8V9W0");
        assertThat(typed("P000999")).extracting(Row::entityType, Row::entityId)
                .contains(org.assertj.core.groups.Tuple.tuple("piece", "01HZX8K9Q2M3N4P5R6S7T8V9W1"));
        // Phone: every typed form, Arabic-Indic digits included → the V19 canonical.
        for (String q : List.of(PHONE_TYPED, "01012345612", "٠١٠١٢٣٤٥٦١٢", "00201012345612", "010-1234-5612")) {
            assertThat(typed(q)).as(q).extracting(Row::entityType, Row::entityId)
                    .contains(org.assertj.core.groups.Tuple.tuple("order", alphaOrder.toString()));
        }
        assertThat(typed("Ahmed.Customer@Example.com")).extracting(Row::entityType, Row::entityId)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("return_request", alphaRequest.toString()));
        assertThat(typed("OWNER.ALPHA@example.com")).extracting(Row::entityType, Row::entityId)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("user", alphaUser.toString()));
        assertThat(typed("rr-ab2cd3")).extracting(Row::entityId).containsExactly(alphaRequest.toString());
        assertThat(typed("https://Alpha-Store.myshopify.com/admin")).extracting(Row::entityType, Row::tenantId)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("tenant", ALPHA));
        assertThat(typed("alpha co")).extracting(Row::entityType, Row::tenantId)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("tenant", ALPHA));
        assertThat(typed(alphaShipment.toString())).extracting(Row::entityType).containsExactly("shipment");
        assertThat(typed(ALPHA.toString())).extracting(Row::entityType).containsExactly("tenant");
    }

    @Test
    void r4_unknownKindEmptyLongMalformed_nothing() {
        assertThat(resolve("nonsense", "1043")).isEmpty();
        assertThat(resolve("order_number", "")).isEmpty();
        assertThat(resolve("order_number", "1".repeat(201))).isEmpty();
        assertThat(resolve("uuid", "not-a-uuid")).isEmpty();
        assertThat(resolve("order_number", null)).isEmpty();
        // The detector escapes LIKE wildcards; an escaped % matches only a literal %.
        assertThat(resolve("tenant_name", "\\%")).isEmpty();
        assertThat(typed("%")).isEmpty();
    }

    @Test
    void r5_tenantList() {
        List<Map<String, Object>> rows = admin.queryForList("SELECT * FROM admin_tenant_list()");
        assertThat(rows).extracting(r -> r.get("name")).contains("Alpha Co", "Beta Ltd");
        assertThat(rows.get(0).keySet()).containsExactly("id", "name", "created_at", "status");
    }

    static final java.util.regex.Pattern SCAN = java.util.regex.Pattern.compile(
            "(Index Scan|Index Only Scan|Bitmap Heap Scan)( using \\S+)? on (\\w+)");

    static final Map<String, List<String>> EXPECTED_INDEX = Map.of(
            "bosta_awb:445040939", List.of("ux_shipments_bosta_tracking_number", "admin_unlinked_bosta_tracking_idx",
                    "admin_exchanges_tracking_idx"),
            "generic_awb:AR998877", List.of("admin_shipments_generic_tracking_key_idx"),
            "order_number:1043", List.of("admin_orders_number_idx"),
            "shopify_order:gid://shopify/Order/5551234567890", List.of("admin_orders_external_id_idx"),
            "piece:P000999", List.of("admin_label_codes_code_idx"),
            "email:" + CUSTOMER_EMAIL, List.of("admin_return_requests_customer_email_idx", "admin_users_lower_email_idx"),
            "rr:RR-AB2CD3", List.of("admin_return_requests_reference_idx"));

    @Test
    void e1_everyIndexedPathUsesAnIndex() throws SQLException {
        List<String[]> calls = List.of(
                new String[]{"bosta_awb", "445040939"}, new String[]{"generic_awb", "AR998877"},
                new String[]{"order_number", "1043"}, new String[]{"shopify_order", "gid://shopify/Order/5551234567890"},
                new String[]{"piece", "P000123"}, new String[]{"piece", "PC-01HZX8K9Q2M3N4P5R6S7T8V9W0"},
                new String[]{"piece", "P000999"},
                new String[]{"phone", "01012345612"}, new String[]{"email", CUSTOMER_EMAIL},
                new String[]{"rr", "RR-AB2CD3"}, new String[]{"uuid", alphaOrder.toString()},
                new String[]{"shop_domain", "alpha-store.myshopify.com"});
        List<String> watched = List.of("orders", "shipments", "pieces", "return_requests", "label_codes",
                "unlinked_bosta_deliveries", "exchanges", "users");
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             Statement s = c.createStatement()) {
            s.execute("LOAD 'auto_explain'");
            s.execute("SET auto_explain.log_min_duration = 0");
            s.execute("SET auto_explain.log_nested_statements = on");
            s.execute("SET client_min_messages = log");
            s.execute("SET enable_seqscan = off");
            s.execute("ANALYZE");
            for (String[] call : calls) {
                String plans;
                try (Statement q = c.createStatement()) {
                    q.executeQuery("SELECT count(*) FROM admin_resolve('" + call[0] + "', '" + call[1].replace("'", "''") + "')")
                            .close();
                    StringBuilder b = new StringBuilder();
                    for (SQLWarning w = q.getWarnings(); w != null; w = w.getNextWarning()) b.append(w.getMessage()).append('\n');
                    plans = b.toString();
                }
                assertThat(plans).as(call[0] + " plans were captured").contains("plan:");
                // Each A2a index really serves its path (an Index Cond on a non-leading column of another index is
                // a full index scan and would pass the generic check below).
                for (String idx : EXPECTED_INDEX.getOrDefault(call[0] + ":" + call[1], List.of())) {
                    assertThat(plans.contains("using " + idx + " ") || plans.contains("Bitmap Index Scan on " + idx + " "))
                            .as(call[0] + " uses " + idx + "\n" + plans).isTrue();
                }
                for (String t : watched) {
                    assertThat(plans).as(call[0] + " seq-scans " + t + "\n" + plans).doesNotContain("Seq Scan on " + t + " ");
                }
                // With seq scan off a full index scan with only a Filter would also pass the line above: every scan of
                // a watched table must be driven by an index condition.
                String[] lines = plans.split("\n");
                for (int i = 0; i < lines.length; i++) {
                    var m = SCAN.matcher(lines[i]);
                    if (!m.find() || !watched.contains(m.group(3))) continue;
                    boolean cond = false;
                    for (int j = i + 1; j < lines.length && j <= i + 4 && !lines[j].contains("->"); j++) {
                        if (lines[j].contains("Index Cond:") || lines[j].contains("Recheck Cond:")) cond = true;
                    }
                    assertThat(cond).as(call[0] + ": " + lines[i].strip() + " has no index condition\n" + plans).isTrue();
                }
            }
        }
    }
}
