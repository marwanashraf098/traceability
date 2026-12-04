package com.traceability;

import com.traceability.identity.JwtService;
import com.traceability.identity.model.SignupRequest;
import com.traceability.identity.model.TokenResponse;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyImportJob;
import com.traceability.integrations.shopify.ShopifyReinstallAlerter;
import com.traceability.integrations.shopify.ShopifyWebhookProcessorJob;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.jobs.lambdas.JobLambda;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.http.HttpClient;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static com.traceability.ShopifySessionTokenFilterTest.makeToken;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * App Store review 2.3.1 / 2.3.4 (V266, 2026-12-03) — uninstall vs pause, reinstall relink, no typed shop.
 *
 *   r1  reinstall: an app_uninstalled OAuth row relinks on the embedded token exchange — connected, reconnected_at set,
 *       reason / disconnected_at cleared, import pending, import + webhooks enqueued.
 *   r2  pause (user_pause) stays disconnected — 409, no exchange (te13's rule for NULL is unchanged).
 *   r3  pause, then app/uninstalled → the uninstall wins → the next embedded open relinks.
 *   r4  a late app/uninstalled (received before the relink) is skipped, the store stays connected; a later one applies.
 *   r5  custom_app_cc + app_uninstalled is NOT relinked (409, no exchange).
 *   r6  cross-tenant: shop A's token relinks only tenant A's row — tenant B's uninstalled row is untouched;
 *       positive control: tenant B's own token relinks B.
 *   r7  review (simulated) tenant: relinks the same shop; never touches its other old shop; a review tenant with a
 *       different shop connected is refused.
 *   r8  /oauth/initiate: no body → the tenant's bound shop; a different shop → 409 SHOPIFY_SHOP_MISMATCH, no state row;
 *       no store at all → 409 NO_LINKED_STORE; a review tenant whose rows are all disconnected → NO_LINKED_STORE.
 *   r9  shop/redact after a reinstall: skipped (no PII erased), superseded, operators alerted; control: an uninstalled
 *       shop is erased and nobody is alerted.
 *   r11 a Shopify RETRY of an old app/uninstalled (old X-Shopify-Triggered-At, new received_at) arriving after the
 *       relink, through the real webhook endpoint: Triggered-At stored, ignored, store stays connected; control: an
 *       uninstall that happened after the relink applies; an unreadable header is stored NULL and never refused.
 *   r10 a reason only ever sits on a disconnected row, whoever writes (trigger + CHECK); a bare status flip back stamps
 *       reconnected_at.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyReinstallRelinkTest {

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
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate testRest;
    @Autowired JwtService jwtService;
    @Autowired ShopifyWebhookProcessorJob processorJob;

    @MockBean EmailGateway emailGateway;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyImportJob importJob;
    @MockBean ShopifyReinstallAlerter reinstallAlerter;

    @Value("${shopify.client-secret}") String clientSecret;
    @Value("${shopify.client-id}")     String clientId;

    RestTemplate rest;

    @BeforeAll
    void init() {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        rest = new RestTemplate(new JdkClientHttpRequestFactory(client));
        rest.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override public boolean hasError(ClientHttpResponse r) { return false; }
        });
    }

    @BeforeEach
    void resetMocks() {
        reset(shopifyGateway, jobScheduler, reinstallAlerter);
        when(shopifyGateway.exchangeSessionToken(any(), any())).thenReturn(new ShopifyGateway.TokenResponse(
            "shpat_reinstall_access", "shprt_reinstall_refresh", 3600L, 7776000L,
            "read_orders,write_inventory,read_inventory,read_products,read_fulfillments,write_locations,read_locations,read_customers"));
    }

    // ── r1 ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r1_reinstall_relinksUninstalledOauthRow_reconnectedAtSet_importAndWebhooksEnqueued() throws Exception {
        UUID tenant = tenant("R1");
        String shop = "r1-shop.myshopify.com";
        UUID store = store(tenant, shop, "disconnected", "oauth", "app_uninstalled");

        ResponseEntity<String> r = exchange(shop);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(shopifyGateway).exchangeSessionToken(eq(shop), any());
        Map<String, Object> row = row(store);
        assertThat(row.get("status")).isEqualTo("connected");
        assertThat(row.get("import_status")).isEqualTo("pending");
        assertThat(row.get("disconnect_reason")).isNull();
        assertThat(row.get("disconnected_at")).isNull();
        assertThat(row.get("reconnected_at")).isNotNull();
        assertThat(row.get("tenant_id")).isEqualTo(tenant);
        // enqueueImport: the import job and the webhooks job (Shopify deleted the subscriptions on uninstall).
        verify(jobScheduler, times(2)).enqueue(any(JobLambda.class));
    }

    // ── r2 ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r2_pause_staysDisconnected_409_noExchange() throws Exception {
        UUID tenant = tenant("R2");
        String shop = "r2-shop.myshopify.com";
        UUID store = store(tenant, shop, "disconnected", "oauth", "user_pause");

        ResponseEntity<String> r = exchange(shop);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody()).contains("SHOPIFY_STORE_DISCONNECTED");
        verify(shopifyGateway, never()).exchangeSessionToken(any(), any());
        verify(jobScheduler, never()).enqueue(any(JobLambda.class));
        Map<String, Object> row = row(store);
        assertThat(row.get("status")).isEqualTo("disconnected");
        assertThat(row.get("disconnect_reason")).isEqualTo("user_pause");
        assertThat(row.get("reconnected_at")).isNull();
    }

    // ── r3 ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r3_pauseThenUninstall_uninstallWins_reinstallRelinks() throws Exception {
        Signup owner = signup("R3");
        String shop = "r3-shop.myshopify.com";
        UUID store = store(owner.tenantId(), shop, "connected", "oauth", null);

        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(owner.token());
        assertThat(rest.exchange(base() + "/api/v1/shopify/stores/" + store + "/disconnect", HttpMethod.POST,
            new HttpEntity<>(h), String.class).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(row(store).get("disconnect_reason")).isEqualTo("user_pause");
        assertThat(exchange(shop).getStatusCode()).as("paused: no relink").isEqualTo(HttpStatus.CONFLICT);

        UUID ev = event(owner.tenantId(), shop, "app/uninstalled", Instant.now());
        processorJob.process(ev, owner.tenantId());
        assertThat(row(store).get("disconnect_reason")).isEqualTo("app_uninstalled");

        assertThat(exchange(shop).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(row(store).get("status")).isEqualTo("connected");
        assertThat(row(store).get("reconnected_at")).isNotNull();
    }

    // ── r4 ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r4_lateUninstall_receivedBeforeRelink_ignored_laterOneApplies() {
        UUID tenant = tenant("R4");
        String shop = "r4-shop.myshopify.com";
        UUID store = store(tenant, shop, "connected", "oauth", null);
        jdbc.update("UPDATE stores SET reconnected_at = now() - interval '5 minutes' WHERE id = ?", store);

        UUID late = event(tenant, shop, "app/uninstalled", Instant.now().minusSeconds(600));
        processorJob.process(late, tenant);

        assertThat(row(store).get("status")).isEqualTo("connected");
        assertThat(row(store).get("disconnect_reason")).isNull();
        Map<String, Object> e = jdbc.queryForMap(
            "SELECT processed_at, process_error, superseded_at FROM shopify_webhook_events WHERE id = ?", late);
        assertThat(e.get("processed_at")).isNotNull();
        assertThat(e.get("process_error")).isNull();
        assertThat(e.get("superseded_at")).as("a skipped uninstall is recorded, not retried").isNotNull();

        // Control: an uninstall received AFTER the relink applies.
        UUID fresh = event(tenant, shop, "app/uninstalled", Instant.now());
        processorJob.process(fresh, tenant);
        assertThat(row(store).get("status")).isEqualTo("disconnected");
        assertThat(row(store).get("disconnect_reason")).isEqualTo("app_uninstalled");
        assertThat(row(store).get("disconnected_at")).isNotNull();
    }

    // ── r5 ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r5_customAppCc_uninstalled_notRelinked() throws Exception {
        UUID tenant = tenant("R5");
        String shop = "r5-shop.myshopify.com";
        UUID store = store(tenant, shop, "disconnected", "custom_app_cc", "app_uninstalled");

        ResponseEntity<String> r = exchange(shop);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        verify(shopifyGateway, never()).exchangeSessionToken(any(), any());
        assertThat(row(store).get("status")).isEqualTo("disconnected");
        assertThat(row(store).get("connection_type")).isEqualTo("custom_app_cc");
        assertThat(row(store).get("reconnected_at")).isNull();
    }

    // ── r6 ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r6_crossTenant_onlyTheTokensShopsTenantRelinks_otherTenantUntouched_positiveControl() throws Exception {
        UUID tenantA = tenant("R6A");
        UUID tenantB = tenant("R6B");
        String shopA = "r6-shop-a.myshopify.com";
        String shopB = "r6-shop-b.myshopify.com";
        UUID storeA = store(tenantA, shopA, "disconnected", "oauth", "app_uninstalled");
        UUID storeB = store(tenantB, shopB, "disconnected", "oauth", "app_uninstalled");
        jdbc.update("UPDATE stores SET access_token_encrypted = 'r6-b-sentinel' WHERE id = ?", storeB);
        Map<String, Object> bBefore = row(storeB);

        assertThat(exchange(shopA).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(row(storeA).get("status")).isEqualTo("connected");
        verify(shopifyGateway).exchangeSessionToken(eq(shopA), any());
        verify(shopifyGateway, never()).exchangeSessionToken(eq(shopB), any());
        assertThat(row(storeB)).as("tenant B: no write at all").isEqualTo(bBefore);
        assertThat(jdbc.queryForObject("SELECT access_token_encrypted FROM stores WHERE id = ?", String.class, storeB))
            .isEqualTo("r6-b-sentinel");

        // Positive control: B's own shop relinks B.
        assertThat(exchange(shopB).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(row(storeB).get("status")).isEqualTo("connected");
        assertThat(row(storeB).get("tenant_id")).isEqualTo(tenantB);
    }

    // ── r7 ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r7_reviewTenant_relinksSameShopOnly_neverAnotherShop() throws Exception {
        UUID review = tenant("R7");
        jdbc.update("INSERT INTO tenant_courier_simulation (tenant_id, note) VALUES (?, 'r7')", review);
        String oldShop = "r7-old-round.myshopify.com";
        String shop = "r7-reviewer.myshopify.com";
        UUID oldStore = store(review, oldShop, "disconnected", "oauth", "app_uninstalled");
        UUID store = store(review, shop, "disconnected", "oauth", "app_uninstalled");
        Map<String, Object> oldBefore = row(oldStore);

        assertThat(exchange(shop).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(row(store).get("status")).isEqualTo("connected");
        assertThat(row(oldStore)).as("the old round's shop is never relinked").isEqualTo(oldBefore);
        verify(shopifyGateway, never()).exchangeSessionToken(eq(oldShop), any());

        // Now a different shop is connected: the old round's shop is refused (SameShopGuard: a connected different shop binds).
        assertThat(exchange(oldShop).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(row(oldStore)).isEqualTo(oldBefore);
    }

    // ── r8 ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r8_initiate_boundShopOnly_differentShopRejected_noStore_noLinkedStore() {
        Signup owner = signup("R8");
        String shop = "r8-shop.myshopify.com";
        store(owner.tenantId(), shop, "disconnected", "oauth", "user_pause");

        // No shop sent → the bound shop.
        ResponseEntity<Map> ok = initiate(owner.token(), null);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((String) ok.getBody().get("consentUrl")).contains(shop);
        assertThat(states(owner.tenantId(), shop)).isEqualTo(1);

        // The same shop, any case → fine. A different shop → refused, no state written for it.
        assertThat(initiate(owner.token(), "R8-Shop.myshopify.com").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> other = initiate(owner.token(), "r8-other.myshopify.com");
        assertThat(other.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(other.getBody().get("code")).isEqualTo("SHOPIFY_SHOP_MISMATCH");
        assertThat(states(owner.tenantId(), "r8-other.myshopify.com")).isZero();
        ResponseEntity<Map> junk = initiate(owner.token(), "not a shop at all");
        assertThat(junk.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // A tenant with no store → NO_LINKED_STORE, whatever shop it sends.
        Signup fresh = signup("R8b");
        ResponseEntity<Map> none = initiate(fresh.token(), "r8-new.myshopify.com");
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(none.getBody().get("code")).isEqualTo("NO_LINKED_STORE");
        assertThat(states(fresh.tenantId(), "r8-new.myshopify.com")).isZero();

        // A review tenant whose rows are all disconnected has nothing to reconnect (its old shops are never offered).
        Signup reviewer = signup("R8c");
        jdbc.update("INSERT INTO tenant_courier_simulation (tenant_id, note) VALUES (?, 'r8')", reviewer.tenantId());
        store(reviewer.tenantId(), "r8-review-old.myshopify.com", "disconnected", "oauth", "app_uninstalled");
        ResponseEntity<Map> rv = initiate(reviewer.token(), null);
        assertThat(rv.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(rv.getBody().get("code")).isEqualTo("NO_LINKED_STORE");
        assertThat(states(reviewer.tenantId(), "r8-review-old.myshopify.com")).isZero();
    }

    // ── r9 ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r9_shopRedact_afterReinstall_skipped_alerted_controlErased() {
        UUID tenant = tenant("R9");
        String shop = "r9-shop.myshopify.com";
        UUID store = store(tenant, shop, "connected", "oauth", null);
        jdbc.update("UPDATE stores SET reconnected_at = now() - interval '1 minute' WHERE id = ?", store);
        event(tenant, shop, "app/uninstalled", Instant.now().minusSeconds(3600));   // the uninstall the reinstall answered
        UUID order = order(tenant, store, "R9");

        UUID redact = event(tenant, shop, "shop/redact", Instant.now());
        processorJob.process(redact, tenant);

        assertThat(jdbc.queryForObject("SELECT customer_name FROM orders WHERE id = ?", String.class, order))
            .as("a reinstalled shop's PII is not erased").isEqualTo("Customer R9");
        assertThat(jdbc.queryForObject("SELECT superseded_at IS NOT NULL FROM shopify_webhook_events WHERE id = ?",
            Boolean.class, redact)).isTrue();
        verify(reinstallAlerter).alert(contains(shop), contains("No data was erased"));

        // Control: a shop that stayed uninstalled is erased, nobody alerted.
        UUID tenant2 = tenant("R9b");
        String shop2 = "r9b-shop.myshopify.com";
        UUID store2 = store(tenant2, shop2, "disconnected", "oauth", "app_uninstalled");
        event(tenant2, shop2, "app/uninstalled", Instant.now().minusSeconds(3600));
        UUID order2 = order(tenant2, store2, "R9b");
        UUID redact2 = event(tenant2, shop2, "shop/redact", Instant.now());
        processorJob.process(redact2, tenant2);
        assertThat(jdbc.queryForObject("SELECT customer_name FROM orders WHERE id = ?", String.class, order2)).isNull();
        assertThat(jdbc.queryForObject("SELECT superseded_at IS NULL FROM shopify_webhook_events WHERE id = ?",
            Boolean.class, redact2)).isTrue();
        verifyNoMoreInteractions(reinstallAlerter);
    }

    // ── r10 ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r10_reasonOnlyOnADisconnectedRow_anyWriter() {
        UUID tenant = tenant("R10");
        UUID store = store(tenant, "r10-shop.myshopify.com", "connected", "oauth", null);
        // A reason on a live row is dropped, whoever writes it.
        jdbc.update("UPDATE stores SET disconnect_reason = 'user_pause' WHERE id = ?", store);
        assertThat(row(store).get("disconnect_reason")).isNull();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                jdbc.update("UPDATE stores SET status = 'disconnected', disconnect_reason = 'other' WHERE id = ?", store))
            .hasMessageContaining("stores_disconnect_reason_check");

        // A writer that only flips the status back (hatch #13, an ops script) clears the reason and stamps the relink,
        // so a late app/uninstalled for it is still recognised as stale.
        jdbc.update("UPDATE stores SET status = 'disconnected', disconnect_reason = 'app_uninstalled', disconnected_at = now() WHERE id = ?", store);
        jdbc.update("UPDATE stores SET status = 'connected' WHERE id = ?", store);
        Map<String, Object> r = row(store);
        assertThat(r.get("disconnect_reason")).isNull();
        assertThat(r.get("disconnected_at")).isNull();
        assertThat(r.get("reconnected_at")).isNotNull();
    }

    // ── r11 ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r11_retriedUninstall_oldTriggeredAt_newReceivedAt_afterRelink_ignored() {
        UUID tenant = tenant("R11");
        String shop = "r11-shop.myshopify.com";
        UUID store = store(tenant, shop, "connected", "oauth", null);
        jdbc.update("UPDATE stores SET reconnected_at = now() - interval '5 minutes' WHERE id = ?", store);

        // Shopify retries the uninstall it first tried 30 min ago (before the reinstall): received now.
        Instant firstTry = Instant.now().minusSeconds(1800).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        UUID retry = postUninstall(shop, firstTry.toString());
        Map<String, Object> e = jdbc.queryForMap(
            "SELECT triggered_at, received_at FROM shopify_webhook_events WHERE id = ?", retry);
        assertThat(e.get("triggered_at")).as("X-Shopify-Triggered-At is stored").isNotNull();
        assertThat(((Timestamp) e.get("triggered_at")).toInstant()).isEqualTo(firstTry);
        assertThat(((Timestamp) e.get("received_at")).toInstant()).isAfter(Instant.now().minusSeconds(120));

        processorJob.process(retry, tenant);
        assertThat(row(store).get("status")).isEqualTo("connected");
        assertThat(row(store).get("disconnect_reason")).isNull();
        Map<String, Object> done = jdbc.queryForMap(
            "SELECT processed_at, process_error, superseded_at FROM shopify_webhook_events WHERE id = ?", retry);
        assertThat(done.get("processed_at")).isNotNull();
        assertThat(done.get("process_error")).isNull();
        assertThat(done.get("superseded_at")).as("recorded as stale, never retried").isNotNull();

        // Control: an uninstall that happened after the relink applies.
        UUID fresh = postUninstall(shop, Instant.now().toString());
        processorJob.process(fresh, tenant);
        assertThat(row(store).get("status")).isEqualTo("disconnected");
        assertThat(row(store).get("disconnect_reason")).isEqualTo("app_uninstalled");

        // An unreadable header is stored NULL and the webhook is still accepted.
        UUID garbled = postUninstall(shop, "not-a-time");
        assertThat(jdbc.queryForObject("SELECT triggered_at FROM shopify_webhook_events WHERE id = ?",
            Timestamp.class, garbled)).isNull();
    }

    private UUID postUninstall(String shop, String triggeredAt) {
        byte[] body = ("{\"shop_domain\":\"" + shop + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String webhookId = "r11-" + UUID.randomUUID();
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Shopify-Topic", "app/uninstalled");
        h.set("X-Shopify-Shop-Domain", shop);
        h.set("X-Shopify-Webhook-Id", webhookId);
        h.set("X-Shopify-Triggered-At", triggeredAt);
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                clientSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            h.set("X-Shopify-Hmac-Sha256", java.util.Base64.getEncoder().encodeToString(mac.doFinal(body)));
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
        ResponseEntity<String> r = rest.exchange(base() + "/webhooks/shopify/app/uninstalled", HttpMethod.POST,
            new HttpEntity<>(body, h), String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return jdbc.queryForObject("SELECT id FROM shopify_webhook_events WHERE webhook_id = ?", UUID.class, webhookId);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    private record Signup(String token, UUID tenantId) {}

    private Signup signup(String tag) {
        String t = tag.toLowerCase();
        var req = new SignupRequest("Reinstall " + tag + " Corp", "reinst_" + t, "reinst_" + t + "@test.com",
            "01012345678", "password99", true);
        var resp = testRest.postForEntity(base() + "/api/v1/auth/signup", req, TokenResponse.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String token = resp.getBody().accessToken();
        return new Signup(token, UUID.fromString((String) jwtService.verify(token).getClaim("tenant")));
    }

    private UUID tenant(String tag) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "Reinstall " + tag);
        return id;
    }

    private UUID store(UUID tenant, String shop, String status, String connectionType, String reason) {
        UUID id = UUID.randomUUID();
        boolean cc = "custom_app_cc".equals(connectionType);
        jdbc.update("INSERT INTO stores (id, tenant_id, shop_domain, status, import_status, connection_type, " +
                "access_token_expires_at, disconnect_reason, disconnected_at, client_id_encrypted, api_secret_encrypted) " +
                "VALUES (?, ?, ?, ?::store_status, 'completed', ?, ?, ?::text, CASE WHEN ?::text IS NULL THEN NULL ELSE now() END, ?, ?)",
            id, tenant, shop, status, connectionType, Timestamp.from(Instant.now().plusSeconds(3600)), reason, reason,
            cc ? "enc-client-id" : null, cc ? "enc-secret" : null);
        return id;
    }

    private UUID event(UUID tenant, String shop, String topic, Instant receivedAt) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO shopify_webhook_events (id, tenant_id, topic, shop_domain, webhook_id, payload_raw, received_at) " +
                "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)",
            id, tenant, topic, shop, "reinst-" + id, "{\"shop_domain\":\"" + shop + "\"}", Timestamp.from(receivedAt));
        if ("app/uninstalled".equals(topic) && receivedAt.isBefore(Instant.now().minusSeconds(60))) {
            // A past uninstall the shop already went through: processed, as the processor left it.
            jdbc.update("UPDATE shopify_webhook_events SET processed_at = received_at WHERE id = ? " +
                "AND EXISTS (SELECT 1 FROM stores WHERE tenant_id = ? AND shop_domain = ? AND reconnected_at IS NULL " +
                "  AND status = 'disconnected')", id, tenant, shop);
        }
        return id;
    }

    private UUID order(UUID tenant, UUID store, String tag) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, customer_name, customer_phone, " +
                "payment_method, placed_at, raw) VALUES (?, ?, ?, ?, ?, ?, '+201012345678', " +
                "'prepaid'::order_payment_method, now(), '{}'::jsonb)",
            id, tenant, store, "gid://shopify/Order/" + Math.abs(id.getLeastSignificantBits()), "#" + tag,
            "Customer " + tag);
        return id;
    }

    private Map<String, Object> row(UUID store) {
        return jdbc.queryForMap("SELECT tenant_id, status::text AS status, import_status::text AS import_status, " +
            "connection_type, disconnect_reason, disconnected_at, reconnected_at, access_token_expires_at " +
            "FROM stores WHERE id = ?", store);
    }

    private int states(UUID tenant, String shop) {
        return jdbc.queryForObject("SELECT count(*)::int FROM shopify_oauth_state WHERE tenant_id = ? AND shop_domain = ?",
            Integer.class, tenant, shop);
    }

    private ResponseEntity<String> exchange(String shop) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(makeToken(shop, clientId, clientSecret, 300, false));
        return rest.exchange(base() + "/api/v1/embedded/token-exchange", HttpMethod.POST, new HttpEntity<>(h), String.class);
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> initiate(String jwt, String shop) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(jwt);
        h.setContentType(MediaType.APPLICATION_JSON);
        Object body = shop == null ? Map.of() : Map.of("shop", shop);
        return rest.exchange(base() + "/api/v1/shopify/oauth/initiate", HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private String base() { return "http://localhost:" + port; }
}
