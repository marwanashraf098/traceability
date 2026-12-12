package com.traceability;

import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyGateway.StoredTokenCheck;
import com.traceability.integrations.shopify.ShopifyImportJob;
import com.traceability.integrations.shopify.ShopifyOAuthService;
import com.traceability.notifications.EmailGateway;
import com.traceability.security.EncryptionService;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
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
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Shopify requirement 2.2.2 (non-embedded app), PR 1 / S1: what the App URL ({@code GET /?shop=…&hmac=…&timestamp=…},
 * no {@code embedded}) does after an install or an open from Shopify admin. The whole app runs as app_user, so every
 * store read in {@code ShopifyAppEntryService} must hold the shop owner's tenant context AND a transaction.
 *
 *   e1  bad HMAC → no redirect (landing)                       e2  stale timestamp → landing
 *   e3  unknown shop → install flow                             e4  uninstalled OAuth row → install flow
 *   e5  uninstalled, tenant bound to another shop → the app (no flow) — e4 is its same-tenant control
 *   e6  paused (owner's Disconnect) → the app                   e7  custom_app_cc row → the app, no token check
 *   e8  needs_reauth → install flow                             e9  scopes short of the declared set → install flow
 *   e10 no refresh token → install flow
 *   e11 connected, Shopify 401 → store needs_reauth + install flow
 *   e12 connected, token works → the app, row untouched       e13 connected, timeout / 5xx → the app, row untouched
 *   e14 embedded=1 (+ hmac) still takes the embedded path: no decision, row untouched even on a 401 stub
 *
 * Revert checks: without the root() entry branch every signed non-embedded request goes to the install flow
 * (e6, e7, e12, e13 red); without the readTx around the snapshot query the row is invisible as app_user and every
 * known shop reads as "no row" → install flow (e5, e6, e12 red); without markNeedsReauth e11 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyAppEntryHttpAppUserTest {

    static final String APP_URL = "https://app.entry.test";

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
    @Autowired ShopifyOAuthService oauthService;
    @Value("${shopify.client-secret}") String clientSecret;

    @MockBean ShopifyGateway shopifyGateway;
    @MockBean EmailGateway emailGateway;
    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyImportJob importJob;

    /** Fixtures and assertions only (postgres); the app never uses it. */
    JdbcTemplate pg;
    RestTemplate rest;
    static final AtomicLong IDS = new AtomicLong(71_000_000L);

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
    void stubs() {
        reset(shopifyGateway);
        when(shopifyGateway.checkStoredToken(anyString(), anyString())).thenReturn(StoredTokenCheck.VALID);
    }

    // ── signature / freshness ───────────────────────────────────────────────────────────────────

    @Test
    void e1_badHmac_isTheLandingPage() {
        String shop = shop("e1");
        connected(tenant("e1"), shop);
        Map<String, String> p = signed(shop);
        p.put("hmac", "0".repeat(64));
        ResponseEntity<String> r = open(p);
        assertNotARedirect(r);
        verify(shopifyGateway, never()).checkStoredToken(anyString(), anyString());
    }

    @Test
    void e2_staleTimestamp_isTheLandingPage() {
        String shop = shop("e2");
        connected(tenant("e2"), shop);
        Map<String, String> p = new TreeMap<>();
        p.put("shop", shop);
        p.put("timestamp", String.valueOf(Instant.now().getEpochSecond() - 3600));
        p.put("hmac", hmac(p));
        assertNotARedirect(open(p));
    }

    // ── no store / disconnected ────────────────────────────────────────────────────────────────

    @Test
    void e3_unknownShop_startsTheInstallFlow() {
        assertInstall(open(signed(shop("e3"))));
    }

    @Test
    void e4_uninstalledOAuthRow_startsTheInstallFlow() {
        String shop = shop("e4");
        disconnected(tenant("e4"), shop, "oauth", "app_uninstalled");
        assertInstall(open(signed(shop)));
    }

    @Test
    void e5_uninstalledRow_tenantBoundToAnotherShop_opensTheAppWithoutAFlow() {
        UUID t = tenant("e5");
        String shop = shop("e5");
        disconnected(t, shop, "oauth", "app_uninstalled");
        connected(t, shop("e5-other"));
        assertApp(open(signed(shop)));
    }

    @Test
    void e6_pausedRow_opensTheApp() {
        String shop = shop("e6");
        disconnected(tenant("e6"), shop, "oauth", "user_pause");
        assertApp(open(signed(shop)));
    }

    @Test
    void e7_customAppRow_opensTheApp_noTokenCheck() {
        String shop = shop("e7");
        UUID store = connected(tenant("e7"), shop);
        pg.update("UPDATE stores SET connection_type = 'custom_app_cc', refresh_token_encrypted = NULL, " +
            "refresh_token_expires_at = NULL, client_id_encrypted = 'enc-client', api_secret_encrypted = 'enc-secret' " +
            "WHERE id = ?", store);
        assertApp(open(signed(shop)));
        verify(shopifyGateway, never()).checkStoredToken(anyString(), anyString());
    }

    // ── connected rows that need the flow ──────────────────────────────────────────────────────

    @Test
    void e8_needsReauth_startsTheInstallFlow() {
        String shop = shop("e8");
        UUID store = connected(tenant("e8"), shop);
        pg.update("UPDATE stores SET status = 'needs_reauth' WHERE id = ?", store);
        assertInstall(open(signed(shop)));
    }

    @Test
    void e9_scopesShortOfTheDeclaredSet_startsTheInstallFlow() {
        String shop = shop("e9");
        UUID store = connected(tenant("e9"), shop);
        pg.update("UPDATE stores SET access_token_scopes = 'read_products,read_orders' WHERE id = ?", store);
        assertInstall(open(signed(shop)));
        verify(shopifyGateway, never()).checkStoredToken(anyString(), anyString());
    }

    @Test
    void e10_noRefreshToken_startsTheInstallFlow() {
        String shop = shop("e10");
        UUID store = connected(tenant("e10"), shop);
        pg.update("UPDATE stores SET refresh_token_encrypted = NULL, refresh_token_expires_at = NULL WHERE id = ?", store);
        assertInstall(open(signed(shop)));
    }

    // ── connected: the one shop { id } call (decision 6) ───────────────────────────────────────

    @Test
    void e11_storedTokenRefused401_marksNeedsReauth_andStartsTheFlow() {
        String shop = shop("e11");
        UUID store = connected(tenant("e11"), shop);
        when(shopifyGateway.checkStoredToken(eq(shop), anyString())).thenReturn(StoredTokenCheck.INVALID);
        assertInstall(open(signed(shop)));
        verify(shopifyGateway).checkStoredToken(shop, "tok-e11");
        assertThat(status(store)).isEqualTo("needs_reauth");
    }

    @Test
    void e12_storedTokenWorks_opensTheApp_rowUntouched() {
        String shop = shop("e12");
        UUID store = connected(tenant("e12"), shop);
        assertApp(open(signed(shop)));
        verify(shopifyGateway).checkStoredToken(shop, "tok-e12");
        assertThat(status(store)).isEqualTo("connected");
    }

    @Test
    void e13_storedTokenCheckUnknown_timeoutOr5xx_opensTheApp_rowUntouched() {
        String shop = shop("e13");
        UUID store = connected(tenant("e13"), shop);
        when(shopifyGateway.checkStoredToken(eq(shop), anyString())).thenReturn(StoredTokenCheck.UNKNOWN);
        assertApp(open(signed(shop)));
        assertThat(status(store)).isEqualTo("connected");
    }

    // ── the embedded path is kept for rollback (decision 2) ────────────────────────────────────

    @Test
    void e14_embeddedOpenWithHmac_isNotDecided() {
        String shop = shop("e14");
        UUID store = connected(tenant("e14"), shop);
        when(shopifyGateway.checkStoredToken(anyString(), anyString())).thenReturn(StoredTokenCheck.INVALID);
        Map<String, String> p = new TreeMap<>();
        p.put("embedded", "1");
        p.put("host", "YWRtaW4uc2hvcGlmeS5jb20vc3RvcmUvZTE0");
        p.put("shop", shop);
        p.put("timestamp", String.valueOf(Instant.now().getEpochSecond()));
        p.put("hmac", hmac(p));
        ResponseEntity<String> r = open(p);
        String location = r.getHeaders().getFirst("Location");
        assertThat(location == null || !location.contains("/auth/shopify/install")).isTrue();
        assertThat(location == null || !location.contains("/admin/oauth/authorize")).isTrue();
        verify(shopifyGateway, never()).checkStoredToken(anyString(), anyString());
        assertThat(status(store)).isEqualTo("connected");
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────

    private String shop(String tag) {
        return "entry-" + tag + "-" + IDS.incrementAndGet() + ".myshopify.com";
    }

    private UUID tenant(String tag) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "Entry " + tag);
        return id;
    }

    /** A connected OAuth row whose access token is fresh, so getValidToken returns it without a refresh. */
    private UUID connected(UUID tenant, String shop) {
        UUID id = UUID.randomUUID();
        String tag = shop.substring("entry-".length(), shop.indexOf('-', "entry-".length()));
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, connection_type, " +
                "access_token_encrypted, access_token_expires_at, refresh_token_encrypted, refresh_token_expires_at, " +
                "access_token_scopes) VALUES (?, ?, 'shopify', ?, 'connected', 'completed', 'oauth', ?, ?, ?, ?, ?)",
            id, tenant, shop, encryption.encrypt("tok-" + tag), Timestamp.from(Instant.now().plusSeconds(86_400)),
            encryption.encrypt("refresh-" + tag), Timestamp.from(Instant.now().plusSeconds(80L * 86_400)),
            oauthService.declaredScopes());
        return id;
    }

    private UUID disconnected(UUID tenant, String shop, String connectionType, String reason) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, connection_type, " +
                "disconnect_reason, disconnected_at) VALUES (?, ?, 'shopify', ?, 'disconnected', 'completed', ?, ?, now())",
            id, tenant, shop, connectionType, reason);
        return id;
    }

    private String status(UUID store) {
        return pg.queryForObject("SELECT status::text FROM stores WHERE id = ?", String.class, store);
    }

    private Map<String, String> signed(String shop) {
        Map<String, String> p = new TreeMap<>();
        p.put("shop", shop);
        p.put("timestamp", String.valueOf(Instant.now().getEpochSecond()));
        p.put("hmac", hmac(p));
        return p;
    }

    /** Shopify's OAuth query HMAC: every parameter but hmac, sorted, k=v joined by '&', HMAC-SHA256 hex. */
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

    private ResponseEntity<String> open(Map<String, String> params) {
        String qs = params.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
            .collect(Collectors.joining("&"));
        return rest.getForEntity(java.net.URI.create("http://localhost:" + port + "/?" + qs), String.class);
    }

    private void assertInstall(ResponseEntity<String> r) {
        assertThat(r.getStatusCode().is3xxRedirection()).as("redirect").isTrue();
        String location = r.getHeaders().getFirst("Location");
        // 2.2.2: straight to Shopify's consent page with a fresh state written WITHOUT host — so the callback
        // returns to Traced itself, never into the Shopify admin (which would open this App URL again).
        assertThat(location).contains("/admin/oauth/authorize?").contains("state=");
        String state = location.replaceAll(".*[?&]state=([^&]+).*", "$1");
        assertThat(pg.queryForObject(
            "SELECT COUNT(*) FROM shopify_oauth_state WHERE nonce = ? AND host IS NULL AND tenant_id IS NULL",
            Integer.class, state)).as("host-less, tenant-less state for the consent").isEqualTo(1);
    }

    private static void assertApp(ResponseEntity<String> r) {
        assertThat(r.getStatusCode().is3xxRedirection()).as("redirect").isTrue();
        assertThat(r.getHeaders().getFirst("Location")).isEqualTo(APP_URL + "/");
    }

    private static void assertNotARedirect(ResponseEntity<String> r) {
        assertThat(r.getStatusCode().is3xxRedirection()).as("no redirect").isFalse();
        assertThat(r.getHeaders().getFirst("Location")).isNull();
    }
}
