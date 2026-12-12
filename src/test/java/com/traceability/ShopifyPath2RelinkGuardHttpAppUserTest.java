package com.traceability;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyImportJob;
import com.traceability.notifications.EmailGateway;
import com.traceability.security.EncryptionService;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Shopify requirement 2.2.2, PR 1 / S2: a Shopify-first OAuth (Path-2 — the state has no tenant) for a shop Traced
 * already knows writes the stored token only where the embedded token exchange would relink too. Runs the whole app
 * as app_user, so the guard's store read must hold the owner's tenant context and a transaction.
 *
 *   g1  live OAuth row → relinked (token written, import queued), sent to the app             (positive control)
 *   g2  uninstalled OAuth row, account not bound elsewhere → relinked                        (positive control)
 *   g3  paused by the owner (Disconnect) → no write, sent to Connections
 *   g4  disconnected with no reason (pre-V266 / seeded) → no write
 *   g5  custom_app_cc row (connected) → no write — upgrades only through Settings
 *   g6  uninstalled row, real account that also has another shop → no write
 *   g7  review (simulated-courier) account: an old disconnected store does NOT bind it → relinked (g8's control)
 *   g8  review account with another LIVE store → no write
 *   p1  cold install (unknown shop, no host): the pending-link code is only in the URL fragment — never in a query
 *       string, a redirect's query, or any log line — and the stored row holds only its hash
 *   p2  the embedded rollback (state with host) parks nothing and keeps returning into the Shopify admin
 *
 * Revert checks: before S2 every Path-2 callback for a known shop wrote the token (g3–g6, g8 red); without the
 * runAs + transaction around the guard's read the row is invisible as app_user → "no store row" → g1, g2, g7 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyPath2RelinkGuardHttpAppUserTest {

    static final String APP_URL = "https://app.path2.test";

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
        r.add("shopify.app-url",            () -> APP_URL);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
    }

    @LocalServerPort int port;
    @Autowired EncryptionService encryption;
    @Value("${shopify.client-secret}") String clientSecret;

    @MockBean ShopifyGateway shopifyGateway;
    @MockBean EmailGateway emailGateway;
    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyImportJob importJob;

    /** Fixtures and assertions only (postgres); the app never uses it. */
    JdbcTemplate pg;
    RestTemplate rest;
    static final AtomicLong IDS = new AtomicLong(72_000_000L);

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        rest = new RestTemplate(new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()));
        rest.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override public boolean hasError(ClientHttpResponse response) { return false; }
        });
    }

    @BeforeEach
    void resetMocks() {
        reset(shopifyGateway, jobScheduler);
    }

    // ── relinked ───────────────────────────────────────────────────────────────────────────────

    @Test
    void g1_liveOauthRow_relinks_opensTheApp() {
        String shop = shop("g1");
        UUID store = store(tenant("g1", false), shop, "connected", "oauth", null, "old-g1");
        ResponseEntity<Void> r = callback(shop, null);
        assertThat(r.getHeaders().getFirst("Location")).isEqualTo(APP_URL + "/");
        assertThat(token(store)).isEqualTo("new-" + shop);
        verify(jobScheduler, atLeastOnce()).enqueue(any(org.jobrunr.jobs.lambdas.JobLambda.class));
    }

    @Test
    void g2_uninstalledOauthRow_notBoundElsewhere_relinks() {
        String shop = shop("g2");
        UUID store = store(tenant("g2", false), shop, "disconnected", "oauth", "app_uninstalled", null);
        ResponseEntity<Void> r = callback(shop, null);
        assertThat(r.getHeaders().getFirst("Location")).isEqualTo(APP_URL + "/");
        assertThat(status(store)).isEqualTo("connected");
        assertThat(token(store)).isEqualTo("new-" + shop);
    }

    // ── not relinked ───────────────────────────────────────────────────────────────────────────

    @Test
    void g3_pausedByOwner_noWrite_sentToConnections() {
        String shop = shop("g3");
        UUID store = store(tenant("g3", false), shop, "disconnected", "oauth", "user_pause", "old-g3");
        String before = snapshot(store);
        ResponseEntity<Void> r = callback(shop, null);
        assertThat(r.getHeaders().getFirst("Location")).isEqualTo(APP_URL + "/settings?tab=connections");
        assertThat(snapshot(store)).isEqualTo(before);
        verifyNoInteractions(jobScheduler);
    }

    @Test
    void g4_disconnectedNoReason_noWrite() {
        String shop = shop("g4");
        UUID store = store(tenant("g4", false), shop, "disconnected", "oauth", null, "old-g4");
        String before = snapshot(store);
        ResponseEntity<Void> r = callback(shop, null);
        assertThat(r.getHeaders().getFirst("Location")).isEqualTo(APP_URL + "/settings?tab=connections");
        assertThat(snapshot(store)).isEqualTo(before);
    }

    @Test
    void g5_customAppRow_noWrite_upgradesOnlyThroughSettings() {
        String shop = shop("g5");
        UUID store = store(tenant("g5", false), shop, "connected", "custom_app_cc", null, "old-g5");
        String before = snapshot(store);
        ResponseEntity<Void> r = callback(shop, null);
        assertThat(r.getHeaders().getFirst("Location")).isEqualTo(APP_URL + "/settings?tab=connections");
        assertThat(snapshot(store)).as("connection_type, tokens and status untouched").isEqualTo(before);
        verifyNoInteractions(jobScheduler);
    }

    @Test
    void g6_uninstalled_realAccountBoundToAnotherShop_noWrite() {
        UUID tenant = tenant("g6", false);
        String shop = shop("g6");
        UUID store = store(tenant, shop, "disconnected", "oauth", "app_uninstalled", null);
        store(tenant, shop("g6-other"), "disconnected", "oauth", "user_pause", null); // binds a real account
        String before = snapshot(store);
        ResponseEntity<Void> r = callback(shop, null);
        assertThat(r.getHeaders().getFirst("Location")).isEqualTo(APP_URL + "/settings?tab=connections");
        assertThat(snapshot(store)).isEqualTo(before);
    }

    @Test
    void g7_reviewAccount_oldDisconnectedStore_doesNotBind_relinks() {
        UUID tenant = tenant("g7", true);
        String shop = shop("g7");
        UUID store = store(tenant, shop, "disconnected", "oauth", "app_uninstalled", null);
        store(tenant, shop("g7-old"), "disconnected", "oauth", "user_pause", null); // a past review round
        ResponseEntity<Void> r = callback(shop, null);
        assertThat(r.getHeaders().getFirst("Location")).isEqualTo(APP_URL + "/");
        assertThat(status(store)).isEqualTo("connected");
    }

    @Test
    void g8_reviewAccount_withAnotherLiveStore_noWrite() {
        UUID tenant = tenant("g8", true);
        String shop = shop("g8");
        UUID store = store(tenant, shop, "disconnected", "oauth", "app_uninstalled", null);
        store(tenant, shop("g8-live"), "connected", "oauth", null, "live-g8");
        String before = snapshot(store);
        ResponseEntity<Void> r = callback(shop, null);
        assertThat(r.getHeaders().getFirst("Location")).isEqualTo(APP_URL + "/settings?tab=connections");
        assertThat(snapshot(store)).isEqualTo(before);
    }

    // ── cold install: the pending-link code stays out of logs and queries ─────────────────────────

    @Test
    void p1_coldInstall_pendingLinkCode_onlyInTheFragment_neverLogged() {
        String shop = shop("p1");
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        logs.start();
        root.addAppender(logs);
        ResponseEntity<Void> r;
        try {
            r = callback(shop, null);
        } finally {
            root.detachAppender(logs);
        }
        String location = r.getHeaders().getFirst("Location");
        assertThat(location).startsWith(APP_URL + "/connect/shopify#link=");
        String code = location.substring(location.indexOf("#link=") + "#link=".length());
        assertThat(code).hasSizeGreaterThanOrEqualTo(40);
        assertThat(location.substring(0, location.indexOf('#'))).as("no query string").doesNotContain("?");

        assertThat(logs.list).isNotEmpty();
        for (ILoggingEvent e : logs.list) {
            assertThat(e.getFormattedMessage()).as("log line").doesNotContain(code);
            if (e.getThrowableProxy() != null) {
                assertThat(e.getThrowableProxy().getMessage()).doesNotContain(code);
            }
        }
        assertThat(pg.queryForObject(
            "SELECT COUNT(*) FROM shopify_pending_links WHERE shop_domain = ? " +
            "AND nonce_hash = encode(sha256(convert_to(?, 'UTF8')), 'hex')", Integer.class, shop, code))
            .as("stored by hash").isEqualTo(1);
        assertThat(pg.queryForObject(
            "SELECT COUNT(*) FROM shopify_pending_links WHERE nonce_hash = ?", Integer.class, code)).isEqualTo(0);
        assertThat(pg.queryForObject("SELECT COUNT(*) FROM stores WHERE shop_domain = ?", Integer.class, shop))
            .as("nothing linked until someone signs in").isEqualTo(0);
    }

    @Test
    void p2_coldInstall_withHost_rollback_parksNothing_returnsToAdmin() {
        String shop = shop("p2");
        String host = Base64.getEncoder().encodeToString(
            ("admin.shopify.com/store/" + shop.replace(".myshopify.com", "")).getBytes(StandardCharsets.UTF_8));
        ResponseEntity<Void> r = callback(shop, host);
        assertThat(r.getHeaders().getFirst("Location")).startsWith("https://admin.shopify.com/store/");
        assertThat(pg.queryForObject(
            "SELECT COUNT(*) FROM shopify_pending_links WHERE shop_domain = ?", Integer.class, shop)).isEqualTo(0);
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────

    private String shop(String tag) {
        return "p2g-" + tag + "-" + IDS.incrementAndGet() + ".myshopify.com";
    }

    private UUID tenant(String tag, boolean simulated) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "Path2 " + tag);
        if (simulated) pg.update("INSERT INTO tenant_courier_simulation (tenant_id) VALUES (?)", id);
        return id;
    }

    private UUID store(UUID tenant, String shop, String status, String connectionType, String reason, String token) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, connection_type, " +
                "disconnect_reason, disconnected_at, access_token_encrypted, access_token_expires_at, " +
                "refresh_token_encrypted, refresh_token_expires_at, client_id_encrypted, api_secret_encrypted) " +
                "VALUES (?, ?, 'shopify', ?, ?::store_status, 'completed', ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, tenant, shop, status, connectionType, reason,
            "disconnected".equals(status) ? Timestamp.from(Instant.now().minusSeconds(3600)) : null,
            token == null ? null : encryption.encrypt(token),
            token == null ? null : Timestamp.from(Instant.now().plusSeconds(86_400)),
            token == null || "custom_app_cc".equals(connectionType) ? null : encryption.encrypt("refresh-" + token),
            token == null || "custom_app_cc".equals(connectionType) ? null
                : Timestamp.from(Instant.now().plusSeconds(80L * 86_400)),
            "custom_app_cc".equals(connectionType) ? encryption.encrypt("cc-client") : null,
            "custom_app_cc".equals(connectionType) ? encryption.encrypt("cc-secret") : null);
        return id;
    }

    private String status(UUID store) {
        return pg.queryForObject("SELECT status::text FROM stores WHERE id = ?", String.class, store);
    }

    private String token(UUID store) {
        String enc = pg.queryForObject("SELECT access_token_encrypted FROM stores WHERE id = ?", String.class, store);
        return enc == null ? null : encryption.decrypt(enc);
    }

    /** The whole row (minus updated_at) — a no-write path must leave every column as it was. */
    private String snapshot(UUID store) {
        return pg.queryForObject("SELECT (to_jsonb(s) - 'updated_at')::text FROM stores s WHERE id = ?",
            String.class, store);
    }

    private ResponseEntity<Void> callback(String shop, String host) {
        String code = "code-" + shop;
        when(shopifyGateway.exchangeCode(eq(shop), eq(code))).thenReturn(
            new ShopifyGateway.TokenResponse("new-" + shop, "refresh-new-" + shop, 3600L, 7_776_000L, null));
        byte[] nonceBytes = new byte[16];
        new SecureRandom().nextBytes(nonceBytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        pg.update("INSERT INTO shopify_oauth_state (nonce, tenant_id, shop_domain, host) VALUES (?, NULL, ?, ?)",
            nonce, shop, host);
        Map<String, String> p = new TreeMap<>();
        p.put("code", code);
        p.put("shop", shop);
        p.put("state", nonce);
        p.put("timestamp", String.valueOf(Instant.now().getEpochSecond()));
        p.put("hmac", hmac(p));
        String qs = p.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("&"));
        ResponseEntity<Void> r = rest.getForEntity(
            java.net.URI.create("http://localhost:" + port + "/auth/shopify/callback?" + qs), Void.class);
        assertThat(r.getStatusCode().is3xxRedirection()).as("redirect").isTrue();
        return r;
    }

    private String hmac(Map<String, String> params) {
        String message = new TreeMap<>(params).entrySet().stream()
            .filter(e -> !"hmac".equals(e.getKey()))
            .map(e -> e.getKey() + "=" + e.getValue())
            .collect(Collectors.joining("&"));
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(clientSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
