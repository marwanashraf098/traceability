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
 * "Archive location" — the "they're gone" confirm (2026-12-12, approved by Marawan, Allshades › Lokaminia), with the
 * WHOLE app running as app_user (RLS on). PR #24's guard stays: pieces moved to a location for good (transferred_out)
 * block its archive with the Bring back hint — unless the owner / manager confirms they're gone
 * ({@code transferredOutGone: true}), and only when nothing else is there and no transfer is open. The pieces keep
 * their status and history.
 * <p>
 * Revert check: without the confirm (guard as before) → g1 red (409); g3 / g4 / g5 stay green either way.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocationArchiveGoneHttpAppUserTest {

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

    // ── confirmed gone → archives, nothing about the pieces changes ─────────────

    @Test
    void g1_onlyTransferredOutAndLost_confirmedGone_archives_piecesUntouched_audited() {
        T t = tenant();
        List<String> moved = piecesAt(t, 8, "transferred_out", t.shop());
        piecesAt(t, 5, "lost", t.shop());

        ResponseEntity<String> res = archive(t, t.shop(), true);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(res).path("archived").asBoolean()).isTrue();
        assertThat(pg.queryForObject("SELECT archived_at IS NOT NULL FROM locations WHERE id = ?", Boolean.class,
            t.shop())).isTrue();
        // No piece data changes: still transferred_out there, no event written.
        assertThat(pg.queryForObject("SELECT count(*) FROM pieces WHERE id = ANY(?) AND status = 'transferred_out' "
            + "AND current_location_id = ?", Integer.class, moved.toArray(new String[0]), t.shop())).isEqualTo(8);
        assertThat(pg.queryForObject("SELECT count(*) FROM piece_events WHERE tenant_id = ?", Integer.class, t.tenant()))
            .isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? "
            + "AND action = 'location_archived_transferred_out_gone' AND target_id = ?", Integer.class,
            t.tenant(), t.shop().toString())).isEqualTo(1);
    }

    @Test
    void g2_notConfirmed_stillBlocks_withBringBack_andOffersTheConfirm() {
        T t = tenant();
        piecesAt(t, 8, "transferred_out", t.shop());
        piecesAt(t, 5, "lost", t.shop());

        ResponseEntity<String> res = archive(t, t.shop(), false);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode b = json(res);
        assertThat(b.path("code").asText()).isEqualTo("LOCATION_NOT_EMPTY");
        assertThat(b.path("details").path("transferredOut").asInt()).isEqualTo(8);
        assertThat(b.path("details").path("canConfirmGone").asBoolean()).isTrue();
        assertThat(b.path("message_en").asText()).contains("Bring back");
        assertNotArchived(t.shop());
        // No body at all (an older frontend) is the same refusal.
        assertThat(send(HttpMethod.POST, "/api/v1/locations/" + t.shop() + "/archive", owner(t), null)
            .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertNotArchived(t.shop());
    }

    // ── anything in custody or in motion still blocks, confirmed or not ─────────

    @Test
    void g3_inCustodyPiecesBesideTransferredOut_confirmed_stillBlocks() {
        for (String status : List.of("available", "reserved", "damaged", "on_hold", "out_on_transfer", "plan_held",
                "return_pending_inspection")) {
            T t = tenant();
            piecesAt(t, 3, "transferred_out", t.shop());
            piecesAt(t, 1, status, t.shop());

            ResponseEntity<String> res = archive(t, t.shop(), true);
            assertThat(res.getStatusCode()).as(status + ": " + res.getBody()).isEqualTo(HttpStatus.CONFLICT);
            JsonNode b = json(res);
            assertThat(b.path("details").path("pieces").asInt()).as(status).isEqualTo(4);
            assertThat(b.path("details").has("canConfirmGone")).as(status).isFalse();
            assertNotArchived(t.shop());
        }
    }

    @Test
    void g4_openTransfer_confirmed_stillBlocks() {
        T t = tenant();
        piecesAt(t, 3, "transferred_out", t.shop());
        create(t, "{\"destinationLocationId\":\"" + t.shop()
            + "\",\"transferType\":\"showroom\",\"transferMode\":\"round_trip\"}");

        ResponseEntity<String> res = archive(t, t.shop(), true);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(res).path("details").path("openTransfers").asInt()).isEqualTo(1);
        assertThat(json(res).path("details").has("canConfirmGone")).isFalse();
        assertNotArchived(t.shop());
    }

    @Test
    void g5_anotherTenant_confirmedGone_notFound() {
        T a = tenant();
        T b = tenant();
        piecesAt(b, 2, "transferred_out", b.shop());
        assertThat(archive(a, b.shop(), true).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertNotArchived(b.shop());
    }

    ResponseEntity<String> archive(T t, UUID location, boolean gone) {
        return send(HttpMethod.POST, "/api/v1/locations/" + location + "/archive", owner(t),
            gone ? "{\"transferredOutGone\":true}" : "{}");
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
