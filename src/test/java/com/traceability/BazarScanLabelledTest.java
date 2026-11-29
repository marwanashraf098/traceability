package com.traceability;

import com.traceability.identity.model.AccessTokenResponse;
import com.traceability.inventory.UlidGenerator;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-11-29 (ClickUp 123ru7v3ayb) — a TAP never sells or gives a LABELLED piece. {@code pickPiece(..., true)} on every
 * tap path (quick tap, cart lines at Complete, the exchange's new piece) picks a piece without a label only; when only
 * labelled ones of the size are left → 409 BAZAR_SCAN_LABELLED (details variant_id) and NOTHING is written. Cart
 * preview marks such a tapped line the same way. Scanned pieces are unaffected.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@org.springframework.context.annotation.Import(KeepAvailableForTests.class) // U1d: Keep stays available
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BazarScanLabelledTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static { POSTGRES.start(); }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate     jdbc;
    @Autowired PasswordEncoder  passwordEncoder;

    UUID tenant, otherTenant, main, storeId, ownerId;
    String owner, manager, worker, ownerOther;
    int seq = 0, pieceSeq = 0;

    @BeforeAll
    void setup() {
        tenant = UUID.randomUUID();
        otherTenant = UUID.randomUUID();
        main = UUID.randomUUID();
        storeId = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, bazar_enabled) VALUES (?, 'ScanLabelled On', true)", tenant);
        jdbc.update("INSERT INTO tenants (id, name, bazar_enabled) VALUES (?, 'ScanLabelled Other', true)", otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
            "VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true)", main, tenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
            "VALUES (?, ?, 'Other Main', 'warehouse', true, true)", UUID.randomUUID(), otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
            "VALUES (?, ?, 'shopify', 'scanlabelled.myshopify.com', 'disconnected')", storeId, tenant);
        ownerId = UUID.randomUUID();
        owner = login(user(ownerId, tenant, "owner"));
        manager = login(user(UUID.randomUUID(), tenant, "manager"));
        worker = login(user(UUID.randomUUID(), tenant, "worker"));
        ownerOther = login(user(UUID.randomUUID(), otherTenant, "owner"));
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private UUID variant(String productTitle, String title, String price) {
        return variant(productTitle, title, price, "{}", "{}");
    }

    private UUID variant(String productTitle, String title, String price, String productRaw, String variantRaw) {
        UUID product = UUID.randomUUID();
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status, raw) " +
            "VALUES (?, ?, ?, ?, ?, 'active', ?::jsonb)", product, tenant, storeId, "P-" + product, productTitle, productRaw);
        return variantOf(product, title, price, variantRaw);
    }

    private UUID variantOf(UUID product, String title, String price, String variantRaw) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, price, raw) " +
            "VALUES (?, ?, ?, ?, ?, ?::numeric, ?::jsonb)", id, tenant, product, "V-" + id, title, price, variantRaw);
        return id;
    }

    private UUID productOf(UUID variant) {
        return jdbc.queryForObject("SELECT product_id FROM variants WHERE id = ?", UUID.class, variant);
    }

    /** A piece available at Main, received {@code minutesAgo}; untagged → no short code. Returns its id. */
    private String piece(UUID variant, boolean tagged, int minutesAgo) {
        String id = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, created_at) " +
            "VALUES (?, ?, ?, ?, ?, 'available', ?, now() - (? * interval '1 minute'))", id, tenant, variant, "PC-" + id,
            tagged ? String.format("U%07d", 7300000 + ++pieceSeq) : null, main, minutesAgo);
        return id;
    }

    private String code(String pieceId) {
        return jdbc.queryForObject("SELECT short_code FROM pieces WHERE id = ?", String.class, pieceId);
    }

    private String user(UUID id, UUID t, String role) {
        String email = role + "-" + UUID.randomUUID() + "@scanlabelled.test";
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) VALUES (?, ?, ?, ?, ?, ?::user_role, true)",
            id, t, "U1b " + role, email, passwordEncoder.encode("pass123"), role);
        return email;
    }

    private String login(String email) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<AccessTokenResponse> r = rest.postForEntity(base() + "/api/v1/auth/login",
            new HttpEntity<>(Map.of("email", email, "password", "pass123"), h), AccessTokenResponse.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody().accessToken();
    }

    private String base() { return "http://localhost:" + port; }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> call(String token, HttpMethod m, String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(base() + path, m, new HttpEntity<>(body, h), Map.class);
    }

    private ResponseEntity<byte[]> bytes(String token, String path) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        return rest.exchange(base() + path, HttpMethod.GET, new HttpEntity<>(h), byte[].class);
    }

    private static String crid() { return "c-" + UUID.randomUUID(); }

    private String ev(String path) { return "/api/v1/bazar-events/" + path; }

    @SuppressWarnings("rawtypes")
    private String draft(Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("name", "U1b Bazar " + (++seq), "startsOn", "2026-12-01",
            "endsOn", "2026-12-02", "sellerRoles", List.of("owner", "worker")));
        if (!extra.containsKey("locationId")) body.put("locationName", "U1b Hall " + seq);
        body.putAll(extra);
        ResponseEntity<Map> created = call(owner, HttpMethod.POST, "/api/v1/bazar-events", body);
        assertThat(created.getStatusCode()).as(String.valueOf(created.getBody())).isEqualTo(HttpStatus.CREATED);
        return (String) created.getBody().get("id");
    }

    private String draft() { return draft(Map.of()); }

    @SuppressWarnings("rawtypes")
    private void scanOut(String e, String pieceId) {
        ResponseEntity<Map> r = call(owner, HttpMethod.POST, ev(e + "/scan-out"), Map.of("barcode", code(pieceId)));
        assertThat(r.getBody().get("success")).as(String.valueOf(r.getBody())).isEqualTo(true);
    }

    private void sendAndStart(String e) {
        assertThat(call(owner, HttpMethod.POST, ev(e + "/mark-sent"), Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(call(owner, HttpMethod.POST, ev(e + "/start"), Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @SuppressWarnings("rawtypes")
    private Map sell(String e, String pieceId) {
        ResponseEntity<Map> r = call(owner, HttpMethod.POST, ev(e + "/sell"),
            Map.of("code", code(pieceId), "client_request_id", crid(), "method", "cash"));
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    @SuppressWarnings("rawtypes")
    private Map tap(String e, UUID variant) {
        ResponseEntity<Map> r = call(owner, HttpMethod.POST, ev(e + "/sell"),
            Map.of("variant_id", variant.toString(), "client_request_id", crid(), "method", "cash"));
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    @SuppressWarnings("rawtypes")
    private static Object detail(ResponseEntity<Map> r, String key) {
        return ((Map) r.getBody().get("details")).get(key);
    }

    private UUID transferOf(String e) {
        return jdbc.queryForObject("SELECT transfer_id FROM bazar_events WHERE id = ?::uuid", UUID.class, e);
    }

    private UUID locationOf(String e) {
        return jdbc.queryForObject("SELECT location_id FROM bazar_events WHERE id = ?::uuid", UUID.class, e);
    }


    // ── fixtures for this class ──────────────────────────────────────────────

    /** A live bazar holding {@code labelled} labelled + {@code unlabelled} unlabelled pieces of {@code v}, plus one
     *  labelled piece of each variant in {@code others}. Returns the event id; the pieces are in {@code made}. */
    private String live(UUID v, int labelled, int unlabelled, List<String> made, UUID... others) {
        String e = draft();
        for (int i = 0; i < labelled; i++) { String p = piece(v, true, 60 - i); made.add(p); scanOut(e, p); }
        for (int i = 0; i < unlabelled; i++) made.add(piece(v, false, 30 - i));
        if (unlabelled > 0) {
            assertThat(call(owner, HttpMethod.POST, ev(e + "/scan-out-by-count"), Map.of("variant_id", v.toString(),
                "quantity", unlabelled, "client_request_id", crid())).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        for (UUID o : others) { String p = piece(o, true, 90); made.add(p); scanOut(e, p); }
        sendAndStart(e);
        return e;
    }

    private boolean labelled(String pieceId) {
        return jdbc.queryForObject("SELECT short_code IS NOT NULL FROM pieces WHERE id = ?", Boolean.class, pieceId);
    }

    /** Everything a sale / exchange / cart writes, for this event and tenant. */
    private List<Long> written(String e) {
        UUID tr = transferOf(e);
        return List.of(
            jdbc.queryForObject("SELECT count(*) FROM bazar_sales WHERE event_id = ?::uuid", Long.class, e),
            jdbc.queryForObject("SELECT count(*) FROM bazar_payments WHERE event_id = ?::uuid", Long.class, e),
            jdbc.queryForObject("SELECT count(*) FROM bazar_receipts WHERE event_id = ?::uuid", Long.class, e),
            jdbc.queryForObject("SELECT count(*) FROM piece_events WHERE tenant_id = ?", Long.class, tenant),
            jdbc.queryForObject("SELECT count(*) FROM transfer_pieces WHERE transfer_id = ? AND outcome IS NOT NULL", Long.class, tr),
            jdbc.queryForObject("SELECT coalesce(sum(qty_sold), 0) FROM transfer_lines WHERE transfer_id = ?", Long.class, tr),
            jdbc.queryForObject("SELECT count(*) FROM pieces p JOIN transfer_pieces tp ON tp.piece_id = p.id " +
                "WHERE tp.transfer_id = ? AND p.status = 'out_on_transfer'", Long.class, tr));
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> tapSell(String e, UUID v) {
        return call(owner, HttpMethod.POST, ev(e + "/sell"),
            Map.of("variant_id", v.toString(), "client_request_id", crid(), "method", "cash"));
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> complete(String e, List<Map<String, Object>> lines) {
        return call(owner, HttpMethod.POST, ev(e + "/cart/complete"),
            Map.of("lines", lines, "discount", 0, "method", "cash", "client_request_id", crid()));
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> exchange(String e, String oldPiece, Map<String, Object> next) {
        Map<String, Object> body = new HashMap<>(Map.of("old_code", code(oldPiece), "condition", "good", "method", "cash",
            "client_request_id", crid()));
        body.putAll(next);
        return call(owner, HttpMethod.POST, ev(e + "/exchange"), body);
    }

    private static Map<String, Object> tapLine(UUID v) { return Map.of("variant_id", v.toString()); }

    @SuppressWarnings("rawtypes")
    private void assertScanLabelled(ResponseEntity<Map> r, UUID v) {
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("code")).isEqualTo("BAZAR_SCAN_LABELLED");
        assertThat(detail(r, "variant_id")).isEqualTo(v.toString());
        assertThat(detail(r, "product_title")).isNotNull();
        assertThat((String) r.getBody().get("message_en")).contains("scan the piece in the customer's hand");
    }

    // ── e: exchange tap, only labelled left ──────────────────────────────────

    @Test
    @SuppressWarnings("rawtypes")
    void e1_exchangeTap_onlyLabelledLeft_409_nothingWritten() {
        UUID v = variant("Exch shirt", "M", "500"), old = variant("Exch cardigan", "S", "400");
        List<String> made = new ArrayList<>();
        String e = live(v, 2, 0, made, old);
        String oldPiece = made.get(2);
        sell(e, oldPiece);
        List<Long> before = written(e);

        ResponseEntity<Map> r = exchange(e, oldPiece, Map.of("new_variant_id", v.toString()));
        assertScanLabelled(r, v);
        assertThat(written(e)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT status FROM bazar_sales WHERE piece_id = ?", String.class, oldPiece))
            .as("the old sale is not taken back").isEqualTo("active");
    }

    // ── f: mixed → the unlabelled piece, on all three paths ──────────────────

    @Test
    @SuppressWarnings("rawtypes")
    void f1_mixed_quickTap_picksTheUnlabelledPiece() {
        UUID v = variant("Mixed quick", "M", "500");
        List<String> made = new ArrayList<>();
        String e = live(v, 2, 1, made);
        assertThat(labelled((String) tap(e, v).get("piece_id"))).isFalse();
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void f2_mixed_cartTap_picksTheUnlabelledPiece() {
        UUID v = variant("Mixed cart", "M", "500");
        List<String> made = new ArrayList<>();
        String e = live(v, 2, 1, made);
        ResponseEntity<Map> r = complete(e, List.of(tapLine(v)));
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        String picked = jdbc.queryForObject("SELECT piece_id FROM bazar_sales WHERE event_id = ?::uuid", String.class, e);
        assertThat(labelled(picked)).isFalse();
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void f3_mixed_exchangeTap_picksTheUnlabelledPiece() {
        UUID v = variant("Mixed exch", "M", "500"), old = variant("Mixed old", "S", "400");
        List<String> made = new ArrayList<>();
        String e = live(v, 2, 1, made, old);
        String oldPiece = made.get(3);
        sell(e, oldPiece);
        ResponseEntity<Map> r = exchange(e, oldPiece, Map.of("new_variant_id", v.toString()));
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        String picked = (String) ((Map<String, Object>) r.getBody().get("new_sale")).get("piece_id");
        assertThat(picked).isEqualTo(made.get(2));
        assertThat(labelled(picked)).isFalse();
    }

    // ── g: quick tap and cart, only labelled left → 409, nothing written ─────

    @Test
    @SuppressWarnings("rawtypes")
    void g1_quickTap_onlyLabelledLeft_409_nothingWritten() {
        UUID v = variant("Labelled quick", "M", "500");
        List<String> made = new ArrayList<>();
        String e = live(v, 2, 0, made);
        List<Long> before = written(e);
        assertScanLabelled(tapSell(e, v), v);
        assertThat(written(e)).isEqualTo(before);
    }

    @Test
    @SuppressWarnings("rawtypes")
    void g2_cartTap_onlyLabelledLeft_409_onItsLine_nothingWritten() {
        UUID v = variant("Labelled cart", "M", "500");
        List<String> made = new ArrayList<>();
        String e = live(v, 2, 0, made);
        List<Long> before = written(e);
        ResponseEntity<Map> r = complete(e, List.of(tapLine(v)));
        assertScanLabelled(r, v);
        assertThat(detail(r, "line_index")).isEqualTo(0);
        assertThat(written(e)).isEqualTo(before);
    }

    @Test
    @SuppressWarnings("rawtypes")
    void g3_cart_goodScannedLine_plusRefusedTap_nothingWrittenForEither() {
        UUID v = variant("Labelled cart2", "M", "500"), x = variant("Good scarf", "One", "300");
        List<String> made = new ArrayList<>();
        String e = live(v, 1, 0, made, x);
        String good = made.get(1);
        List<Long> before = written(e);
        ResponseEntity<Map> r = complete(e, List.of(Map.of("code", code(good)), tapLine(v)));
        assertScanLabelled(r, v);
        assertThat(detail(r, "line_index")).isEqualTo(1);
        assertThat(written(e)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, good))
            .as("the good line's piece is not sold either").isEqualTo("out_on_transfer");
        // …and the same cart without the refused line goes through (the refusal was that line only).
        assertThat(complete(e, List.of(Map.of("code", code(good)))).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void g4_cartPreview_marksATapBeyondTheUnlabelledPieces_nothingWritten() {
        UUID v = variant("Preview shirt", "M", "500");
        List<String> made = new ArrayList<>();
        String e = live(v, 2, 1, made);
        List<Long> before = written(e);
        ResponseEntity<Map> r = call(owner, HttpMethod.POST, ev(e + "/cart/preview"),
            Map.of("lines", List.of(tapLine(v), tapLine(v))));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> lines = (List<Map<String, Object>>) r.getBody().get("lines");
        assertThat(lines.get(0).get("error")).as("one piece without a label: the first tap is fine").isNull();
        assertThat(((Map<String, Object>) lines.get(1).get("error")).get("code")).isEqualTo("BAZAR_SCAN_LABELLED");
        assertThat(r.getBody().get("ok")).isEqualTo(false);
        assertThat(written(e)).isEqualTo(before);
    }

    @Test
    @SuppressWarnings("rawtypes")
    void g5_noneLeftAtAll_isStillSoldOut() {
        UUID v = variant("Gone shirt", "M", "500");
        List<String> made = new ArrayList<>();
        String e = live(v, 1, 0, made);
        sell(e, made.get(0));
        ResponseEntity<Map> r = tapSell(e, v);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("code")).isEqualTo("BAZAR_SOLD_OUT");
    }

    // ── h: scanned pieces are unaffected ─────────────────────────────────────

    @Test
    @SuppressWarnings("rawtypes")
    void h1_scannedSale_ofALabelledPiece_stillWorks() {
        UUID v = variant("Scan shirt", "M", "500");
        List<String> made = new ArrayList<>();
        String e = live(v, 2, 0, made);
        assertThat(sell(e, made.get(1)).get("piece_id")).isEqualTo(made.get(1));
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void h2_scannedExchange_ofALabelledNewPiece_stillWorks() {
        UUID v = variant("Scan exch", "M", "500"), old = variant("Scan old", "S", "400");
        List<String> made = new ArrayList<>();
        String e = live(v, 2, 0, made, old);
        String oldPiece = made.get(2);
        sell(e, oldPiece);
        ResponseEntity<Map> r = exchange(e, oldPiece, Map.of("new_code", code(made.get(1))));
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(((Map<String, Object>) r.getBody().get("new_sale")).get("piece_id")).isEqualTo(made.get(1));
    }

    @Test
    @SuppressWarnings("rawtypes")
    void h3_scannedCartLine_ofALabelledPiece_stillWorks() {
        UUID v = variant("Scan cart", "M", "500");
        List<String> made = new ArrayList<>();
        String e = live(v, 2, 0, made);
        assertThat(complete(e, List.of(Map.of("code", code(made.get(0))))).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
