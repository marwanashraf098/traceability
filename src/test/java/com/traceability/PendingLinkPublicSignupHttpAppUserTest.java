package com.traceability;

import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyLocationGateway;
import com.traceability.notifications.EmailGateway;
import com.traceability.onboarding.PendingLinkStore;
import com.traceability.security.EncryptionService;
import org.jobrunr.jobs.lambdas.JobLambda;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.http.HttpClient;
import java.sql.DriverManager;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Shopify 2.2.2 (PR 1, S3) — a merchant with no Traced account installs from the App Store (non-embedded
 * install), the callback parks the token under a pending link, and the merchant signs up on
 * {app}/connect/shopify#link=… through the PUBLIC endpoints. The WHOLE app runs as app_user (RLS on for every
 * request). Fixtures and assertions use the postgres owner.
 *
 *   k1 preview: the link's shop for a live link (never consumes); 410 for unknown / missing / used / expired.
 *   k2 signup: tenant + owner + Main Warehouse + oauth store with the link's tokens (encrypted, expiring pair),
 *      attribution shopify_app_store, the shop's one trial claimed and running, the onboarding gate still on
 *      (setup_completed_at NULL, /me setupStep), the refresh cookie set and the access token works, the link
 *      consumed, import + webhooks enqueued.
 *   k3 the shop's trial was claimed by another tenant → this tenant's trial ends at once (shop_already_claimed).
 *   k4 a duplicate email → 409 EMAIL_TAKEN, nothing created, the link still unconsumed and usable afterwards.
 *   k5 a shop already linked → 409 SHOP_LINKED_ELSEWHERE, nothing created, the link unconsumed.
 *   k6 a used or expired link → 410, nothing created.
 *   k7 the same per-shop rate limit as the embedded signup (30 an hour → 429).
 *   k8 the link lives 30 minutes (Shopify 2.2.2 requirement B, was 15).
 *   k9 cross-tenant: a signed-in owner of another tenant calling the public signup gets a NEW tenant — the shop
 *      is never attached to the caller's tenant; positive control: the same owner's signed-in confirm links it
 *      to their own tenant.
 *   k10 the nonce and the Shopify tokens never appear in a log line or a response header (requirement A).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class PendingLinkPublicSignupHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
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
        r.add("shopify.app-handle",         () -> "trace-3");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add("traced.billing.trial.enabled",    () -> "true");
    }

    static final String ACCESS  = "shpat_publiclink_secret_token";
    static final String REFRESH = "shprt_publiclink_secret_refresh";
    static final String SCOPES  = "read_products,read_orders,read_fulfillments,read_customers,write_inventory";

    @LocalServerPort int port;
    @Autowired JdbcTemplate appJdbc;
    @Autowired PendingLinkStore links;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired EncryptionService encryption;

    @MockBean ShopifyGateway shopify;
    @MockBean ShopifyLocationGateway locations;
    @MockBean BostaGateway bosta;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;
    @MockBean JobScheduler jobs;

    JdbcTemplate owner;
    RestTemplate http;

    @BeforeAll
    void setup() {
        owner = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        http = new RestTemplate(new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()));
        http.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override public boolean hasError(org.springframework.http.client.ClientHttpResponse r) { return false; }
        });
    }

    @BeforeEach
    void mocks() {
        reset(shopify, jobs);
        when(shopify.fetchShop(anyString(), eq(ACCESS)))
            .thenReturn(new ShopifyGateway.ShopInfo("owner@shop.test", "Mona's Linen", "Africa/Cairo"));
        owner.update("DELETE FROM embedded_onboarding_attempts");
    }

    // ── k1 ────────────────────────────────────────────────────────────────────

    @Test
    void k1_preview_liveLinkShowsShop_neverConsumes_otherwise410() {
        assertThat(appJdbc.queryForObject("SELECT current_user || ':' || rolbypassrls FROM pg_roles WHERE rolname = current_user",
            String.class)).isEqualTo("app_user:false");
        String shop = newShop("k1");
        String nonce = links.create(shop, tokens());

        ResponseEntity<Map> r = preview(nonce);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("shopDomain", shop);
        assertThat(preview(nonce).getStatusCode()).isEqualTo(HttpStatus.OK);           // twice: still live
        assertThat(consumedAt(shop)).isNull();

        assertThat(preview("not-a-real-link-" + System.nanoTime()).getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(preview(null).getStatusCode()).isEqualTo(HttpStatus.GONE);
        ResponseEntity<Map> empty = http.exchange(base() + "/api/v1/shopify/pending-link/public/preview", HttpMethod.POST,
            new HttpEntity<>(Map.of(), json()), Map.class);
        assertThat(empty.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(empty.getBody()).containsEntry("code", "PENDING_LINK_INVALID");

        owner.update("UPDATE shopify_pending_links SET expires_at = now() - interval '1 minute' WHERE shop_domain = ?", shop);
        assertThat(preview(nonce).getStatusCode()).isEqualTo(HttpStatus.GONE);
    }

    // ── k2 ────────────────────────────────────────────────────────────────────

    @Test
    void k2_signup_createsAccountWithStore_trialClaimed_gateStillOn_signedIn() {
        String shop = newShop("k2");
        String mail = "k2-" + System.nanoTime() + "@pl.test";
        String nonce = links.create(shop, tokens());

        ResponseEntity<Map> r = signup(nonce, mail, "Linen Co", null);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("shopDomain", shop).containsOnlyKeys("accessToken", "shopDomain");
        String access = (String) r.getBody().get("accessToken");
        assertThat(access).isNotBlank();
        String cookie = r.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertThat(cookie).startsWith("traced_refresh=").contains("HttpOnly").contains("Path=/api/v1/auth/refresh");

        UUID tenant = owner.queryForObject("SELECT tenant_id FROM users WHERE email = ?", UUID.class, mail);
        assertThat(owner.queryForObject("SELECT role::text FROM users WHERE email = ?", String.class, mail)).isEqualTo("owner");
        assertThat(owner.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, tenant)).isEqualTo("Linen Co");
        assertThat(owner.queryForObject("SELECT count(*) FROM locations WHERE tenant_id = ? AND is_fulfillment", Integer.class, tenant)).isEqualTo(1);
        Map<String, Object> store = owner.queryForMap(
            "SELECT tenant_id, connection_type, status::text AS status, import_status::text AS import_status, " +
            "  orders_ingest_from IS NOT NULL AS floor_set, access_token_encrypted, refresh_token_encrypted, access_token_scopes " +
            "FROM stores WHERE shop_domain = ?", shop);
        assertThat(store.get("tenant_id")).isEqualTo(tenant);
        assertThat(store).containsEntry("connection_type", "oauth").containsEntry("status", "connected")
            .containsEntry("import_status", "pending").containsEntry("floor_set", true)
            .containsEntry("access_token_scopes", SCOPES);
        assertThat(encryption.decrypt((String) store.get("access_token_encrypted"))).isEqualTo(ACCESS);
        assertThat(encryption.decrypt((String) store.get("refresh_token_encrypted"))).isEqualTo(REFRESH);
        assertThat(owner.queryForObject("SELECT utm_source FROM tenant_ad_attribution WHERE tenant_id = ?", String.class, tenant))
            .isEqualTo("shopify_app_store");

        // The link is used, by this tenant, and its tokens cleared.
        Map<String, Object> link = owner.queryForMap(
            "SELECT consumed_by_tenant, consumed_at IS NOT NULL AS used, access_token_encrypted, refresh_token_encrypted " +
            "FROM shopify_pending_links WHERE shop_domain = ?", shop);
        assertThat(link).containsEntry("consumed_by_tenant", tenant).containsEntry("used", true)
            .containsEntry("access_token_encrypted", null).containsEntry("refresh_token_encrypted", null);

        // One trial per Shopify store (Kashier S8): claimed for this tenant, the trial running.
        assertThat(owner.queryForObject("SELECT tenant_id FROM billing_trial_claims WHERE shop_domain = ?", UUID.class, shop))
            .isEqualTo(tenant);
        assertThat(owner.queryForObject("SELECT state::text FROM billing_subscriptions WHERE tenant_id = ?", String.class, tenant))
            .isEqualTo("trialing");

        // The onboarding gate still applies: setup not completed, /me (with the returned token) names a step.
        assertThat(owner.queryForObject("SELECT setup_completed_at FROM tenants WHERE id = ?", Object.class, tenant)).isNull();
        HttpHeaders auth = json();
        auth.setBearerAuth(access);
        ResponseEntity<Map> me = http.exchange(base() + "/api/v1/me", HttpMethod.GET, new HttpEntity<>(auth), Map.class);
        assertThat(me.getStatusCode()).as("%s", me.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(me.getBody().get("email")).isEqualTo(mail);
        assertThat(me.getBody().get("setupStep")).isNotNull();

        // The refresh cookie works.
        HttpHeaders withCookie = new HttpHeaders();
        withCookie.add(HttpHeaders.COOKIE, cookie.substring(0, cookie.indexOf(';')));
        ResponseEntity<Map> refreshed = http.exchange(base() + "/api/v1/auth/refresh", HttpMethod.POST,
            new HttpEntity<>(withCookie), Map.class);
        assertThat(refreshed.getStatusCode()).as("%s", refreshed.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(refreshed.getBody().get("accessToken")).isNotNull();

        verify(jobs, atLeast(2)).enqueue(any(JobLambda.class));                     // import + webhooks
        verify(shopify, never()).exchangeSessionToken(anyString(), anyString());   // the token came from the link
    }

    // ── k3 ────────────────────────────────────────────────────────────────────

    @Test
    void k3_shopTrialClaimedByAnotherTenant_trialEndsNow() {
        String shop = newShop("k3");
        UUID earlier = tenant("Earlier Co");
        owner.update("INSERT INTO billing_trial_claims (shop_domain, tenant_id) VALUES (?, ?)", shop, earlier);
        String mail = "k3-" + System.nanoTime() + "@pl.test";

        ResponseEntity<Map> r = signup(links.create(shop, tokens()), mail, "Second Co", null);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        UUID tenant = owner.queryForObject("SELECT tenant_id FROM users WHERE email = ?", UUID.class, mail);
        Map<String, Object> sub = owner.queryForMap(
            "SELECT state::text AS state, trial_end_reason FROM billing_subscriptions WHERE tenant_id = ?", tenant);
        assertThat(sub).containsEntry("state", "free").containsEntry("trial_end_reason", "shop_already_claimed");
        assertThat(owner.queryForObject("SELECT tenant_id FROM billing_trial_claims WHERE shop_domain = ?", UUID.class, shop))
            .isEqualTo(earlier);
        assertThat(owner.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ? AND type = 'trial_forfeited'",
            Integer.class, tenant)).isEqualTo(1);
    }

    // ── k4 ────────────────────────────────────────────────────────────────────

    @Test
    void k4_duplicateEmail_409_nothingCreated_linkStillUsable() {
        String shop = newShop("k4");
        String nonce = links.create(shop, tokens());
        UUID other = tenant("Other Co");
        String existing = "k4-taken-" + System.nanoTime() + "@pl.test";
        user(other, "owner", existing);

        ResponseEntity<Map> dup = signup(nonce, existing, "Dup Co", null);
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(dup.getBody()).containsEntry("code", "EMAIL_TAKEN");
        assertThat(dup.getHeaders().get(HttpHeaders.SET_COOKIE)).isNull();
        assertThat(owner.queryForObject("SELECT count(*) FROM stores WHERE shop_domain = ?", Integer.class, shop)).isZero();
        assertThat(owner.queryForObject("SELECT count(*) FROM tenants WHERE name = 'Dup Co'", Integer.class)).isZero();
        assertThat(consumedAt(shop)).isNull();
        verify(jobs, never()).enqueue(any(JobLambda.class));

        String fresh = "k4-new-" + System.nanoTime() + "@pl.test";
        ResponseEntity<Map> ok = signup(nonce, fresh, "Fresh Co", null);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(owner.queryForObject("SELECT u.email FROM stores s JOIN users u ON u.tenant_id = s.tenant_id WHERE s.shop_domain = ?",
            String.class, shop)).isEqualTo(fresh);
    }

    // ── k5 ────────────────────────────────────────────────────────────────────

    @Test
    void k5_shopAlreadyLinked_409_nothingCreated_linkUnconsumed() {
        String shop = newShop("k5");
        String nonce = links.create(shop, tokens());
        UUID holder = tenant("Holder Co");
        owner.update("INSERT INTO stores (tenant_id, shop_domain, status, import_status) VALUES (?, ?, 'connected', 'completed')",
            holder, shop);

        ResponseEntity<Map> r = signup(nonce, "k5-" + System.nanoTime() + "@pl.test", "Late Co", null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody()).containsEntry("code", "SHOP_LINKED_ELSEWHERE");
        assertThat(owner.queryForObject("SELECT count(*) FROM tenants WHERE name = 'Late Co'", Integer.class)).isZero();
        assertThat(owner.queryForObject("SELECT tenant_id FROM stores WHERE shop_domain = ?", UUID.class, shop)).isEqualTo(holder);
        assertThat(consumedAt(shop)).isNull();
    }

    // ── k6 ────────────────────────────────────────────────────────────────────

    @Test
    void k6_usedOrExpiredLink_410_nothingCreated() {
        String shop = newShop("k6");
        String nonce = links.create(shop, tokens());
        assertThat(signup(nonce, "k6a-" + System.nanoTime() + "@pl.test", "First Co", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> again = signup(nonce, "k6b-" + System.nanoTime() + "@pl.test", "Again Co", null);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(again.getBody()).containsEntry("code", "PENDING_LINK_INVALID");
        assertThat(owner.queryForObject("SELECT count(*) FROM tenants WHERE name = 'Again Co'", Integer.class)).isZero();

        String expiredShop = newShop("k6x");
        String expired = links.create(expiredShop, tokens());
        owner.update("UPDATE shopify_pending_links SET expires_at = now() - interval '1 minute' WHERE shop_domain = ?", expiredShop);
        ResponseEntity<Map> late = signup(expired, "k6c-" + System.nanoTime() + "@pl.test", "Late Co 6", null);
        assertThat(late.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(owner.queryForObject("SELECT count(*) FROM stores WHERE shop_domain = ?", Integer.class, expiredShop)).isZero();
        assertThat(owner.queryForObject("SELECT count(*) FROM tenants WHERE name = 'Late Co 6'", Integer.class)).isZero();

        ResponseEntity<Map> none = http.exchange(base() + "/api/v1/shopify/pending-link/public/signup", HttpMethod.POST,
            new HttpEntity<>(form(null, "k6d-" + System.nanoTime() + "@pl.test", "None Co"), json()), Map.class);
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.GONE);
    }

    // ── k7 ────────────────────────────────────────────────────────────────────

    @Test
    void k7_sameRateLimitAsEmbeddedSignup_30PerShopPerHour() {
        String shop = newShop("k7");
        String nonce = links.create(shop, tokens());
        for (int i = 0; i < 30; i++) {
            Map<String, Object> bad = form(nonce, "k7-" + i + "-" + System.nanoTime() + "@pl.test", "Rate Co");
            bad.put("password", "short");                                  // refused after the rate-limit check
            ResponseEntity<Map> r = http.exchange(base() + "/api/v1/shopify/pending-link/public/signup", HttpMethod.POST,
                new HttpEntity<>(bad, json()), Map.class);
            assertThat(r.getStatusCode()).as("attempt %d: %s", i, r.getBody()).isNotEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        }
        ResponseEntity<Map> blocked = signup(nonce, "k7-ok-" + System.nanoTime() + "@pl.test", "Rate Co", null);
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(blocked.getBody()).containsEntry("code", "RATE_LIMITED");
        assertThat(owner.queryForObject("SELECT count(*) FROM stores WHERE shop_domain = ?", Integer.class, shop)).isZero();
        assertThat(consumedAt(shop)).isNull();
    }

    // ── k8 ────────────────────────────────────────────────────────────────────

    @Test
    void k8_linkLives30Minutes() {
        String shop = newShop("k8");
        links.create(shop, tokens());
        assertThat(owner.queryForObject(
            "SELECT expires_at BETWEEN now() + interval '29 minutes' AND now() + interval '30 minutes 5 seconds' " +
            "FROM shopify_pending_links WHERE shop_domain = ?", Boolean.class, shop)).isTrue();
    }

    // ── k9 ────────────────────────────────────────────────────────────────────

    @Test
    void k9_publicSignupNeverAttachesToCallersTenant_signedInConfirmDoes() {
        UUID callerTenant = tenant("Caller Co");
        UUID callerOwner = user(callerTenant, "owner", "k9-owner-" + System.nanoTime() + "@pl.test");
        String jwt = login(callerOwner);

        // Cross-tenant: the caller's bearer token is ignored by the public signup — a NEW tenant gets the shop.
        String shopA = newShop("k9a");
        String mail = "k9-new-" + System.nanoTime() + "@pl.test";
        ResponseEntity<Map> r = signup(links.create(shopA, tokens()), mail, "New K9 Co", jwt);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        UUID newTenant = owner.queryForObject("SELECT tenant_id FROM users WHERE email = ?", UUID.class, mail);
        assertThat(newTenant).isNotEqualTo(callerTenant);
        assertThat(owner.queryForObject("SELECT tenant_id FROM stores WHERE shop_domain = ?", UUID.class, shopA)).isEqualTo(newTenant);
        assertThat(owner.queryForObject("SELECT count(*) FROM stores WHERE tenant_id = ?", Integer.class, callerTenant)).isZero();

        // Positive control: the same owner, signed in, confirms a link → it is linked to their own tenant.
        String shopB = newShop("k9b");
        String nonceB = links.create(shopB, tokens());
        HttpHeaders h = json();
        h.setBearerAuth(jwt);
        ResponseEntity<Map> confirm = http.exchange(base() + "/api/v1/shopify/pending-link/confirm", HttpMethod.POST,
            new HttpEntity<>(Map.of("link", nonceB), h), Map.class);
        assertThat(confirm.getStatusCode()).as("%s", confirm.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(owner.queryForObject("SELECT tenant_id FROM stores WHERE shop_domain = ?", UUID.class, shopB)).isEqualTo(callerTenant);
    }

    // ── k10 ───────────────────────────────────────────────────────────────────

    @Test
    void k10_nonceAndTokensNeverInLogsOrHeaders(CapturedOutput out) {
        String shop = newShop("k10");
        String nonce = links.create(shop, tokens());
        ResponseEntity<Map> p = preview(nonce);
        Map<String, Object> badForm = form(nonce, "k10-bad-" + System.nanoTime() + "@pl.test", "Bad Co");
        badForm.put("password", "short");                                                // a refusal is logged too
        ResponseEntity<Map> bad = http.exchange(base() + "/api/v1/shopify/pending-link/public/signup", HttpMethod.POST,
            new HttpEntity<>(badForm, json()), Map.class);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> r = signup(nonce, "k10-" + System.nanoTime() + "@pl.test", "Quiet Co", null);
        ResponseEntity<Map> used = signup(nonce, "k10b-" + System.nanoTime() + "@pl.test", "Used Co", null);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(used.getStatusCode()).isEqualTo(HttpStatus.GONE);

        assertThat(out.getAll()).contains("PENDING_LINK_SIGNUP shop=" + shop)
            .doesNotContain(nonce).doesNotContain(ACCESS).doesNotContain(REFRESH);
        for (ResponseEntity<Map> resp : List.of(p, bad, r, used)) {
            assertThat(resp.getHeaders().toString()).doesNotContain(nonce).doesNotContain(ACCESS).doesNotContain(REFRESH);
            assertThat(resp.getHeaders().getLocation()).isNull();
            assertThat(String.valueOf(resp.getBody())).doesNotContain(nonce).doesNotContain(ACCESS).doesNotContain(REFRESH);
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static ShopifyGateway.TokenResponse tokens() {
        return new ShopifyGateway.TokenResponse(ACCESS, REFRESH, 3600L, 7776000L, SCOPES);
    }

    private String base() { return "http://localhost:" + port; }

    private static String newShop(String tag) {
        return "pl-" + tag + "-" + System.nanoTime() + ".myshopify.com";
    }

    private Object consumedAt(String shop) {
        return owner.queryForObject("SELECT consumed_at FROM shopify_pending_links WHERE shop_domain = ?", Object.class, shop);
    }

    private UUID tenant(String name) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, name);
        return id;
    }

    private UUID user(UUID tenant, String role, String mail) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'U', ?, ?, ?::user_role)",
            id, tenant, mail, passwordEncoder.encode("pass123"), role);
        return id;
    }

    @SuppressWarnings("unchecked")
    private String login(UUID userId) {
        String mail = owner.queryForObject("SELECT email FROM users WHERE id = ?", String.class, userId);
        ResponseEntity<Map> resp = http.postForEntity(base() + "/api/v1/auth/login",
            new HttpEntity<>(Map.of("email", mail, "password", "pass123"), json()), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (String) resp.getBody().get("accessToken");
    }

    private static HttpHeaders json() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    private static Map<String, Object> form(String nonce, String mail, String tenantName) {
        Map<String, Object> f = new HashMap<>();
        f.put("link", nonce);
        f.put("tenantName", tenantName);
        f.put("name", "Mona Adel");
        f.put("email", mail);
        f.put("phone", "010 1234 5678");
        f.put("password", "pass1234");
        f.put("consent", true);
        return f;
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map> preview(String nonce) {
        Map<String, Object> body = new HashMap<>();
        body.put("link", nonce);
        return http.exchange(base() + "/api/v1/shopify/pending-link/public/preview", HttpMethod.POST,
            new HttpEntity<>(body, json()), Map.class);
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map> signup(String nonce, String mail, String tenantName, String bearer) {
        HttpHeaders h = json();
        if (bearer != null) h.setBearerAuth(bearer);
        return http.exchange(base() + "/api/v1/shopify/pending-link/public/signup", HttpMethod.POST,
            new HttpEntity<>(form(nonce, mail, tenantName), h), Map.class);
    }
}
