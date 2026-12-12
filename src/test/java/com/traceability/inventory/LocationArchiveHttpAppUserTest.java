package com.traceability.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Archive location" guard (fix 2026-12-12, prod Allshades / Lokaminia) with the WHOLE app running as app_user (RLS on):
 * the guard counts the pieces physically at the location ({@link LocationOccupancy}) — never the plan-limit set — and
 * open transfers to OR from it.
 * <p>
 * Revert checks (run 2026-12-12): guard back on {@code PlanUsage.countedPieceSql} → a1 (lost / destroyed block), a2
 * (transferred_out not counted), a3 (the lost pieces counted too) and a5 (plan_held not counted) red; the open-transfer
 * check back on the destination only → a7 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocationArchiveHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", () -> "app_user");
        r.add("spring.datasource.password", () -> "testpw");
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add("traced.billing.enabled", () -> "false");
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;

    record T(UUID tenant, UUID owner, UUID main, UUID variant, UUID shop) {}

    @BeforeAll
    void setup() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    // ── written off / gone → archives ───────────────────────────────────────────

    @Test
    void a1_onlyLostDestroyedSoldVoidedDelivered_archives() {
        T t = tenant();
        for (String s : List.of("lost", "destroyed", "sold", "voided", "delivered")) piecesAt(t, 2, s, t.shop());

        ResponseEntity<String> res = archive(t, t.shop());
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(res).path("archived").asBoolean()).isTrue();
        assertThat(pg.queryForObject("SELECT archived_at IS NOT NULL FROM locations WHERE id = ?", Boolean.class,
            t.shop())).isTrue();
        // Nothing about the pieces changed.
        assertThat(pg.queryForObject("SELECT count(*) FROM pieces WHERE current_location_id = ?", Integer.class,
            t.shop())).isEqualTo(10);
    }

    // ── physically there → 409 ──────────────────────────────────────────────────

    @Test
    void a2_transferredOutAfterAClosedRelocateOut_blocks_countMatches_bringBackHint() {
        T t = tenant();
        List<String> moved = piecesAt(t, 3, "available", t.main());
        piecesAt(t, 4, "lost", t.shop());   // written off there: never counted

        UUID transfer = create(t, "{\"destinationLocationId\":\"" + t.shop()
            + "\",\"transferType\":\"other\",\"transferMode\":\"relocate_out\"}");
        for (String p : moved) {
            ResponseEntity<String> scan = send(HttpMethod.POST, "/api/v1/transfers/" + transfer + "/scan-out", owner(t),
                "{\"barcode\":\"" + barcode(p) + "\"}");
            assertThat(scan.getStatusCode().is2xxSuccessful()).as(scan.getBody()).isTrue();
        }
        ResponseEntity<String> close = send(HttpMethod.POST, "/api/v1/transfers/" + transfer + "/close-one-way",
            owner(t), null);
        assertThat(close.getStatusCode().is2xxSuccessful()).as(close.getBody()).isTrue();
        assertThat(pg.queryForObject("SELECT count(*) FROM pieces WHERE current_location_id = ? "
            + "AND status = 'transferred_out'", Integer.class, t.shop())).isEqualTo(3);

        ResponseEntity<String> res = archive(t, t.shop());
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode b = json(res);
        assertThat(b.path("code").asText()).isEqualTo("LOCATION_NOT_EMPTY");
        assertThat(b.path("details").path("pieces").asInt()).isEqualTo(3);
        assertThat(b.path("details").path("transferredOut").asInt()).isEqualTo(3);
        assertThat(b.path("details").path("openTransfers").asInt()).isZero();
        assertThat(b.path("message_en").asText()).contains("still has 3 pieces").contains("Bring back");
        assertThat(b.path("message_ar").asText()).contains("3").contains("إرجاع للمخزن الرئيسي");
        assertNotArchived(t.shop());
    }

    @Test
    void a3_available_blocks_noBringBackHint() {
        T t = tenant();
        piecesAt(t, 1, "available", t.shop());
        piecesAt(t, 5, "lost", t.shop());

        ResponseEntity<String> res = archive(t, t.shop());
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode b = json(res);
        assertThat(b.path("code").asText()).isEqualTo("LOCATION_NOT_EMPTY");
        assertThat(b.path("details").path("pieces").asInt()).isEqualTo(1);
        assertThat(b.path("details").has("transferredOut")).isFalse();
        assertThat(b.path("message_en").asText()).contains("still has 1 piece.").doesNotContain("Bring back");
        assertNotArchived(t.shop());
    }

    @Test
    void a4_damaged_blocks() {
        T t = tenant();
        piecesAt(t, 2, "damaged", t.shop());
        ResponseEntity<String> res = archive(t, t.shop());
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(res).path("details").path("pieces").asInt()).isEqualTo(2);
        assertNotArchived(t.shop());
    }

    @Test
    void a5_planHeld_blocks() {
        T t = tenant();
        piecesAt(t, 1, "plan_held", t.shop());
        ResponseEntity<String> res = archive(t, t.shop());
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(res).path("details").path("pieces").asInt()).isEqualTo(1);
        assertNotArchived(t.shop());
    }

    // ── open transfers ──────────────────────────────────────────────────────────

    @Test
    void a6_openTransferTo_blocks() {
        T t = tenant();
        create(t, "{\"destinationLocationId\":\"" + t.shop()
            + "\",\"transferType\":\"showroom\",\"transferMode\":\"round_trip\"}");
        ResponseEntity<String> res = archive(t, t.shop());
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode b = json(res);
        assertThat(b.path("code").asText()).isEqualTo("LOCATION_NOT_EMPTY");
        assertThat(b.path("details").path("pieces").asInt()).isZero();
        assertThat(b.path("details").path("openTransfers").asInt()).isEqualTo(1);
        assertThat(b.path("message_en").asText()).contains("to or from this location");
        assertNotArchived(t.shop());
    }

    @Test
    void a7_openRelocateReturnFrom_blocks() {
        T t = tenant();
        create(t, "{\"destinationLocationId\":\"" + t.main() + "\",\"sourceLocationId\":\"" + t.shop()
            + "\",\"transferType\":\"other\",\"transferMode\":\"relocate_return\"}");
        ResponseEntity<String> res = archive(t, t.shop());
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(res).path("details").path("pieces").asInt()).isZero();
        assertThat(json(res).path("details").path("openTransfers").asInt()).isEqualTo(1);
        assertNotArchived(t.shop());
    }

    // ── kept ────────────────────────────────────────────────────────────────────

    @Test
    void a8_mainWarehouseAndDefault_refused() {
        T t = tenant();
        ResponseEntity<String> main = archive(t, t.main());
        assertThat(main.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(main).path("code").asText()).isEqualTo("LOCATION_CANNOT_BE_ARCHIVED");

        UUID def = UUID.randomUUID();
        pg.update("UPDATE locations SET is_default = false WHERE id = ?", t.main());
        pg.update("INSERT INTO locations (id, tenant_id, name, is_default) VALUES (?, ?, 'Front shop', true)",
            def, t.tenant());
        ResponseEntity<String> d = archive(t, def);
        assertThat(d.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(d).path("code").asText()).isEqualTo("LOCATION_CANNOT_BE_ARCHIVED");
        assertNotArchived(t.main());
        assertNotArchived(def);
    }

    @Test
    void a9_anotherTenantsPieces_neverCounted() {
        T a = tenant();
        T b = tenant();
        piecesAt(b, 3, "available", b.shop());
        ResponseEntity<String> res = archive(a, a.shop());
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(archive(a, b.shop()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertNotArchived(b.shop());
    }

    // ── fixtures ────────────────────────────────────────────────────────────────

    T tenant() {
        UUID tenant = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Arch " + tenant.toString().substring(0, 6));
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, "owner-" + owner + "@test.local");
        UUID main = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name, is_default, is_fulfillment) "
            + "VALUES (?, ?, 'Main Warehouse', true, true)", main, tenant);
        UUID shop = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, 'Lokaminia')", shop, tenant);
        UUID store = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_encrypted, "
            + "access_token_expires_at) VALUES (?, ?, 'shopify', ?, 'connected', 'completed', 'enc', now() + interval '1000 hours')",
            store, tenant, "arch-" + tenant.toString().substring(0, 8) + ".myshopify.com");
        UUID product = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, 'Tee')",
            product, tenant, store, "gid://shopify/Product/" + product);
        UUID variant = UUID.randomUUID();
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'M', ?)",
            variant, tenant, product, "gid://shopify/ProductVariant/" + variant, "SKU-" + variant.toString().substring(0, 8));
        return new T(tenant, owner, main, variant, shop);
    }

    List<String> piecesAt(T t, int n, String status, UUID location) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) ids.add(UUID.randomUUID().toString().replace("-", "").substring(0, 26).toUpperCase());
        pg.update("""
            INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, last_event_at)
            SELECT x, ?, ?, 'ARC-' || x, 'Q' || substr(md5(x), 1, 9), ?::piece_status, ?, now()
              FROM unnest(?::text[]) AS x
            """, t.tenant(), t.variant(), status, location, ids.toArray(new String[0]));
        return ids;
    }

    String barcode(String pieceId) {
        return pg.queryForObject("SELECT barcode FROM pieces WHERE id = ?", String.class, pieceId);
    }

    UUID create(T t, String body) {
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/transfers", owner(t), body);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(json(res).path("id").asText());
    }

    ResponseEntity<String> archive(T t, UUID location) {
        return send(HttpMethod.POST, "/api/v1/locations/" + location + "/archive", owner(t), null);
    }

    void assertNotArchived(UUID location) {
        assertThat(pg.queryForObject("SELECT archived_at IS NULL FROM locations WHERE id = ?", Boolean.class, location))
            .isTrue();
    }

    String owner(T t) {
        return jwt.issueAccessToken(t.owner(), t.tenant(), "owner");
    }

    ResponseEntity<String> send(HttpMethod method, String path, String bearer, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) h.setBearerAuth(bearer);
        return rest.exchange("http://localhost:" + port + path, method, new HttpEntity<>(body, h), String.class);
    }

    static JsonNode json(ResponseEntity<String> res) {
        try {
            return M.readTree(res.getBody() == null ? "{}" : res.getBody());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
