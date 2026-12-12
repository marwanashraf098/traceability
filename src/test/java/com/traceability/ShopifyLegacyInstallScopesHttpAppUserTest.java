package com.traceability;

import com.traceability.identity.JwtService;
import com.traceability.identity.model.SignupRequest;
import com.traceability.identity.model.TokenResponse;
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
import org.springframework.http.*;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Shopify requirement 2.2.2, PR 1 / S4 with the legacy install flow ON (shopify.legacy-install-flow): new permissions
 * and the optional read_markets go through the owner's Reconnect, and every Traced-started consent keeps the optional
 * scopes the stored token already holds. The whole app runs as app_user, so the stored-scope read must hold the shop
 * owner's tenant context and a transaction.
 *
 *   l1 Reconnect of a store whose token holds read_markets → the consent URL keeps read_markets
 *   l2 the same with a token that never held it → declared scopes only (l1's control)
 *   l3 Reconnect with withMarkets → read_markets asked
 *   l4 GET /connections (owner): reconnect + marketsReconnect, never openAppUrl / marketsRequestUrl
 *   l5 GET /connections (manager): no newPermissions at all
 *   l6 the App URL's install flow for a needs_reauth store that held read_markets keeps it
 *   l7 another tenant's store holding read_markets never leaks into this tenant's consent (l1 is the same-tenant control)
 *
 * Revert checks: without TenantContext.runAs / the transaction in optionalScopesHeld the row is invisible to app_user
 * (l1, l6 red); with the controller still calling buildConsentUrl, l1, l3 red; ConnectionsController without the
 * legacy branch → l4 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyLegacyInstallScopesHttpAppUserTest {

    static final String APP_URL = "https://app.legacy.test";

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
        r.add("shopify.legacy-install-flow", () -> "true");
        r.add("shopify.new-scopes-notice",   () -> "true");
        r.add("shopify.markets-scope-request", () -> "true");
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
    }

    @LocalServerPort int port;
    @Autowired EncryptionService encryption;
    @Autowired ShopifyOAuthService oauthService;
    @Autowired JwtService jwtService;
    @Value("${shopify.client-secret}") String clientSecret;

    @MockBean ShopifyGateway shopifyGateway;
    @MockBean EmailGateway emailGateway;
    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyImportJob importJob;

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
    void stubs() {
        reset(shopifyGateway);
        when(shopifyGateway.checkStoredToken(anyString(), anyString())).thenReturn(StoredTokenCheck.VALID);
    }

    @Test
    void l1_reconnect_keepsAHeldReadMarkets() {
        Owner o = signup("l1");
        String shop = shop("l1");
        store(o.tenantId(), shop, oauthService.declaredScopes() + ",read_markets", "connected");
        assertThat(scope(initiate(o, null))).isEqualTo(oauthService.declaredScopes() + ",read_markets");
    }

    @Test
    void l2_reconnect_tokenWithoutReadMarkets_declaredOnly() {
        Owner o = signup("l2");
        store(o.tenantId(), shop("l2"), oauthService.declaredScopes(), "connected");
        assertThat(scope(initiate(o, null))).isEqualTo(oauthService.declaredScopes());
    }

    @Test
    void l3_reconnectWithMarkets_asksForReadMarkets() {
        Owner o = signup("l3");
        store(o.tenantId(), shop("l3"), oauthService.declaredScopes(), "connected");
        assertThat(scope(initiate(o, true))).isEqualTo(oauthService.declaredScopes() + ",read_markets");
        assertThat(scope(initiate(o, false))).isEqualTo(oauthService.declaredScopes());
    }

    @Test
    void l4_connections_owner_reconnectKeys_neverTheManagedUrls() {
        Owner o = signup("l4");
        store(o.tenantId(), shop("l4"), "read_products,read_orders", "connected");
        marketDriven(o.tenantId());
        Map<String, Object> perms = newPermissions(o.token());
        assertThat(perms).containsEntry("reconnect", true).containsEntry("marketsReconnect", true);
        assertThat(perms).doesNotContainKeys("openAppUrl", "marketsRequestUrl");
    }

    @Test
    void l5_connections_manager_noNewPermissions() {
        Owner o = signup("l5");
        store(o.tenantId(), shop("l5"), "read_products,read_orders", "connected");
        marketDriven(o.tenantId());
        UUID manager = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) " +
            "VALUES (?, ?, ?, ?, 'x', 'manager'::user_role, true)", manager, o.tenantId(), "Manager", "mgr" + manager + "@t.test");
        String token = jwtService.issueAccessToken(manager, o.tenantId(), "manager");
        assertThat(newPermissions(token)).isNull();
    }

    @Test
    void l6_appUrlInstallFlow_needsReauth_keepsAHeldReadMarkets() {
        Owner o = signup("l6");
        String shop = shop("l6");
        store(o.tenantId(), shop, oauthService.declaredScopes() + ",read_markets", "needs_reauth");
        ResponseEntity<String> r = open(signed(shop));
        assertThat(r.getStatusCode().is3xxRedirection()).isTrue();
        String location = r.getHeaders().getFirst("Location");
        assertThat(location).contains("/admin/oauth/authorize?");
        assertThat(scope(location)).isEqualTo(oauthService.declaredScopes() + ",read_markets");
    }

    @Test
    void l7_anotherTenantsReadMarkets_neverLeaks() {
        Owner other = signup("l7o");
        store(other.tenantId(), shop("l7o"), oauthService.declaredScopes() + ",read_markets", "connected");
        Owner o = signup("l7");
        store(o.tenantId(), shop("l7"), oauthService.declaredScopes(), "connected");
        assertThat(scope(initiate(o, null))).isEqualTo(oauthService.declaredScopes());
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────

    private record Owner(String token, UUID tenantId) {}

    private Owner signup(String tag) {
        String u = "legacy_" + tag + "_" + IDS.incrementAndGet();
        var req = new SignupRequest("Legacy " + tag, u, u + "@test.com", "01012345678", "password99", true);
        var resp = rest.postForEntity(base() + "/api/v1/auth/signup", req, TokenResponse.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String token = resp.getBody().accessToken();
        return new Owner(token, UUID.fromString((String) jwtService.verify(token).getClaim("tenant")));
    }

    private String shop(String tag) {
        return "legacy-" + tag + "-" + IDS.incrementAndGet() + ".myshopify.com";
    }

    private void store(UUID tenant, String shop, String scopes, String status) {
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, connection_type, " +
                "access_token_encrypted, access_token_expires_at, refresh_token_encrypted, refresh_token_expires_at, " +
                "access_token_scopes) VALUES (?, ?, 'shopify', ?, ?::store_status, 'completed', 'oauth', ?, ?, ?, ?, ?)",
            UUID.randomUUID(), tenant, shop, status, encryption.encrypt("tok"),
            Timestamp.from(Instant.now().plusSeconds(86_400)), encryption.encrypt("refresh"),
            Timestamp.from(Instant.now().plusSeconds(80L * 86_400)), scopes);
    }

    private void marketDriven(UUID tenant) {
        pg.update("UPDATE locations SET shopify_sync_status = 'linked', shopify_location_id = 'gid://shopify/Location/1', " +
            "shopify_shipping_model = 'market_driven' WHERE tenant_id = ? AND is_fulfillment = true", tenant);
    }

    @SuppressWarnings("unchecked")
    private String initiate(Owner o, Boolean withMarkets) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(o.token());
        h.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = new HashMap<>();
        if (withMarkets != null) body.put("withMarkets", withMarkets);
        ResponseEntity<Map> r = rest.exchange(base() + "/api/v1/shopify/oauth/initiate", HttpMethod.POST,
            new HttpEntity<>(body, h), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (String) r.getBody().get("consentUrl");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> newPermissions(String token) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        ResponseEntity<Map> r = rest.exchange(base() + "/api/v1/connections", HttpMethod.GET, new HttpEntity<>(h), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> shopify = (Map<String, Object>) r.getBody().get("shopify");
        return shopify == null ? null : (Map<String, Object>) shopify.get("newPermissions");
    }

    private static String scope(String url) {
        return url.replaceAll(".*[?&]scope=([^&]+).*", "$1");
    }

    private Map<String, String> signed(String shop) {
        Map<String, String> p = new TreeMap<>();
        p.put("shop", shop);
        p.put("timestamp", String.valueOf(Instant.now().getEpochSecond()));
        String message = p.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("&"));
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(clientSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            p.put("hmac", HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8))));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return p;
    }

    private ResponseEntity<String> open(Map<String, String> params) {
        String qs = params.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("&"));
        return rest.getForEntity(java.net.URI.create(base() + "/?" + qs), String.class);
    }

    private String base() {
        return "http://localhost:" + port;
    }
}
