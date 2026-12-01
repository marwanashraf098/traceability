package com.traceability.billing.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.TestPostgres;
import com.traceability.billing.kashier.KashierClient.LookupOutcome;
import com.traceability.billing.kashier.KashierClient.OrderInfo;
import com.traceability.billing.kashier.KashierClient.OrderLookup;
import com.traceability.billing.kashier.KashierClient.OrderTransaction;
import com.traceability.billing.kashier.KashierConfig;
import com.traceability.billing.kashier.KashierException;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.kashier.MerchantOrderIds;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.lambdas.IocJobLambda;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kashier S3 — the webhook receiver and its read-back, with the WHOLE app running as app_user (RLS on, the real HTTP
 * path). Bodies are the spike's recorded webhooks (src/test/resources/kashier, scrubbed) with Traced references put
 * in, re-signed here with an independent HMAC over the Payment API Key.
 *
 * Revert checks (see docs/PROGRESS.md, Kashier S3): signature checked after the INSERT → w3 red; ON CONFLICT
 * removed → w2 red; the top-level (unsigned) event read from the body → w1 + w4 red; the Kashier read-back call made
 * inside a transaction → r1 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class KashierWebhookHttpAppUserTest {

    static final String KEY = "test-payment-api-key-fixture";
    static final UUID TENANT_A = UUID.randomUUID();
    static final UUID TENANT_B = UUID.randomUUID();
    /** Exists, but billing is NOT on for it. */
    static final UUID TENANT_OFF = UUID.randomUUID();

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
        r.add("traced.billing.tenants", () -> TENANT_A + "," + TENANT_B);
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> KEY);
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test" + KashierConfig.WEBHOOK_PATH);
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate appJdbc;               // app_user
    @Autowired PlatformTransactionManager txm;
    @Autowired KashierWebhookVerifier verifier;
    @Autowired KashierProvider kashierProvider;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean KashierOrderLookup kashier;

    static final ObjectMapper M = new ObjectMapper();
    /** Fixtures and assertions only (postgres); the app never uses it. */
    JdbcTemplate pg;

    @BeforeAll
    void setup() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.update("INSERT INTO tenants (id, name) VALUES (?, 'Kashier A')", TENANT_A);
        pg.update("INSERT INTO tenants (id, name) VALUES (?, 'Kashier B')", TENANT_B);
        pg.update("INSERT INTO tenants (id, name) VALUES (?, 'Kashier Off')", TENANT_OFF);
    }

    @BeforeEach
    void resetMocks() {
        reset(jobScheduler, kashier);
    }

    // ── receive ─────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void w1_validSignedWebhook_stored_signedValuesOnly_oneJob_200() throws Exception {
        String ref = ref(TENANT_A);
        String tx = tx();
        ObjectNode body = fixture("webhook-pay-success", ref, tx);
        ResponseEntity<String> res = post(body.toString(), sign(KEY, body));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);

        Map<String, Object> row = pg.queryForMap("SELECT * FROM billing_webhook_events WHERE transaction_id = ?", tx);
        assertThat(row.get("tenant_id")).isEqualTo(TENANT_A);
        assertThat(row.get("mode")).isEqualTo("test");
        assertThat(row.get("status")).isEqualTo("SUCCESS");
        assertThat(row.get("merchant_order_id")).isEqualTo(ref);
        assertThat(row.get("kashier_order_id")).isEqualTo("056aedc2-370e-49c0-bb09-73dd4f748432");
        assertThat(row.get("amount_minor")).isEqualTo(5000L);
        assertThat(row.get("currency")).isEqualTo("EGP");
        assertThat(row.get("response_code")).isEqualTo("00");
        assertThat(row.get("verify_result")).isEqualTo("pending");
        assertThat(row.get("verified_at")).isNull();
        assertThat(row.get("event")).as("event is unsigned — filled only by the read-back").isNull();

        ArgumentCaptor<IocJobLambda> job = ArgumentCaptor.forClass(IocJobLambda.class);
        verify(jobScheduler, times(1)).enqueue(job.capture());
        KashierWebhookVerifyJob target = mock(KashierWebhookVerifyJob.class);
        job.getValue().accept(target);
        verify(target).verify((UUID) row.get("id"), TENANT_A);
    }

    @Test
    void w2_sameDeliveryTwice_oneRow_oneJob() {
        String tx = tx();
        ObjectNode body = fixture("webhook-pay-success", ref(TENANT_A), tx);
        String sig = sign(KEY, body);
        assertThat(post(body.toString(), sig).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post(body.toString(), sig).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rows(tx)).isEqualTo(1);
        verify(jobScheduler, times(1)).enqueue(any(IocJobLambda.class));

        // same transaction, another status (e.g. a later FAILURE / refund state) is a new delivery
        body.with("data").put("status", "FAILURE");
        assertThat(post(body.toString(), sign(KEY, body)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rows(tx)).isEqualTo(2);
    }

    @Test
    void w3_unverifiable_200_nothingStored_oneRejectedLine_noBodyInLogs(CapturedOutput out) throws Exception {
        String ref = ref(TENANT_A);
        String tx = tx();
        ObjectNode body = fixture("webhook-pay-success", ref, tx);
        String good = sign(KEY, body);

        ObjectNode tampered = body.deepCopy();
        tampered.with("data").put("amount", 5);                       // signed value changed after signing
        ObjectNode expired = (ObjectNode) M.readTree(rawFixture("webhook-session-expired"));
        expired.with("data").put("merchantOrderId", ref);

        List<String[]> cases = List.of(
            new String[] {tampered.toString(), good},                  // tampered body
            new String[] {body.toString(), sign("another-key", body)}, // wrong key
            new String[] {body.toString(), null},                      // missing header
            new String[] {body.toString(), ""},                        // blank header
            new String[] {expired.toString(), null},                   // session_expired as recorded (no usable sig)
            new String[] {expired.toString(), sign("unknown-recipe", expired)});
        for (String[] c : cases) {
            int before = out.getOut().length();
            assertThat(post(c[0], c[1]).getStatusCode()).isEqualTo(HttpStatus.OK);
            String logs = out.getOut().substring(before);
            assertThat(count(logs, "kashier webhook rejected reason=")).as(logs).isEqualTo(1);
            assertThat(logs).doesNotContain(ref).doesNotContain(tx).doesNotContain("signatureKeys")
                .doesNotContain("fake-card-token").doesNotContain("x-kashier-signature");
            if (c[1] != null && !c[1].isEmpty()) assertThat(logs).doesNotContain(c[1]);
        }
        assertThat(rows(tx)).isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_webhook_events WHERE merchant_order_id = ?",
            Integer.class, ref)).isZero();
        verify(jobScheduler, never()).enqueue(any(IocJobLambda.class));
    }

    @Test
    void w4_unsignedFields_neverReadNorStored(CapturedOutput out) throws Exception {
        String tx = tx();
        // the recorded refund webhook carries cardDataToken + ccvToken + agreement id (never signed)
        ObjectNode body = fixture("webhook-refund-success", ref(TENANT_A), tx);
        // amount still in data but taken OUT of signatureKeys → must not be read
        ArrayNode keys = (ArrayNode) body.with("data").get("signatureKeys");
        for (int i = keys.size() - 1; i >= 0; i--) if (keys.get(i).asText().equals("amount")) keys.remove(i);
        body.with("data").put("amount", 999);
        int before = out.getOut().length();
        assertThat(post(body.toString(), sign(KEY, body)).getStatusCode()).isEqualTo(HttpStatus.OK);

        Map<String, Object> row = pg.queryForMap("SELECT * FROM billing_webhook_events WHERE transaction_id = ?", tx);
        assertThat(row.get("amount_minor")).as("unsigned amount must not be read").isNull();
        assertThat(row.get("event")).as("the top-level event is unsigned — never read").isNull();
        String rowText = pg.queryForObject("SELECT row_to_json(e)::text FROM billing_webhook_events e "
            + "WHERE transaction_id = ?", String.class, tx);
        String logs = out.getOut().substring(before);
        for (String secret : List.of("fake-card-token-1", "fake-ccv-token-1", "fake-agreement-1", "Test Holder",
                "owner@example.com", "400000", "refund")) {
            assertThat(rowText).as(secret).doesNotContain(secret);
            assertThat(logs).as(secret).doesNotContain(secret);
        }
        assertThat(KashierWebhookReceiver.SIGNED_FIELDS)
            .doesNotContain("cardDataToken", "ccvToken", "event", "sourceOfFunds", "card");
    }

    @Test
    void w5_tenantComesFromTheReference_rlsKeepsItThere() {
        String txB = tx();
        ObjectNode b = fixture("webhook-pay-success", ref(TENANT_B), txB);
        assertThat(post(b.toString(), sign(KEY, b)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(appCount(TENANT_B, txB)).as("B sees its own row").isEqualTo(1);
        assertThat(appCount(TENANT_A, txB)).as("A never sees B's row (RLS)").isZero();
        assertThat(pg.queryForObject("SELECT tenant_id FROM billing_webhook_events WHERE transaction_id = ?",
            UUID.class, txB)).isEqualTo(TENANT_B);

        for (String badRef : List.of(ref(TENANT_OFF), ref(UUID.randomUUID()), "spike-e3-contauth-1",
                ref(TENANT_A).toUpperCase())) {
            String tx = tx();
            ObjectNode body = fixture("webhook-pay-success", badRef, tx);
            assertThat(post(body.toString(), sign(KEY, body)).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(rows(tx)).as(badRef).isZero();
        }
    }

    @Test
    void w6_bodyOverTheCap_200_nothingStored(CapturedOutput out) {
        String tx = tx();
        ObjectNode body = fixture("webhook-pay-success", ref(TENANT_A), tx);
        body.put("padding", "x".repeat(KashierWebhookController.MAX_BODY_BYTES));
        int before = out.getOut().length();
        assertThat(post(body.toString(), sign(KEY, body)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count(out.getOut().substring(before), "kashier webhook rejected reason=too_large")).isEqualTo(1);
        assertThat(rows(tx)).isZero();
    }

    @Test
    void w7_noAuthNeeded_cookiesIgnored_andNoKashierCallInTheRequest() {
        String tx = tx();
        ObjectNode body = fixture("webhook-pay-success", ref(TENANT_A), tx);
        HttpHeaders h = headers(sign(KEY, body));
        h.add(HttpHeaders.COOKIE, "refresh_token=garbage");
        h.add(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt");
        ResponseEntity<String> res = rest.postForEntity(url(), new HttpEntity<>(body.toString(), h), String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rows(tx)).isEqualTo(1);
        verify(kashier, never()).byReference(anyString());
    }

    @Test
    void w8_logsNeverCarryTheBody_theSignature_orAnyCardToken(CapturedOutput out) {
        // the recorded refund webhook carries cardDataToken + ccvToken; one stored delivery, one duplicate, one rejected
        ObjectNode body = fixture("webhook-refund-success", ref(TENANT_A), tx());
        String raw = body.toString();
        String sig = sign(KEY, body);
        String wrongSig = sign("another-key", body);
        int before = out.getOut().length();
        assertThat(post(raw, sig).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post(raw, sig).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post(raw, wrongSig).getStatusCode()).isEqualTo(HttpStatus.OK);
        String logs = out.getOut().substring(before) + out.getErr();
        assertThat(logs).contains("kashier webhook stored").contains("kashier webhook duplicate")
            .contains("kashier webhook rejected reason=invalid_signature");
        assertThat(logs).doesNotContain(raw).doesNotContain("\"signatureKeys\"").doesNotContain("sourceOfFunds")
            .doesNotContain(sig).doesNotContain(wrongSig)
            .doesNotContain("fake-card-token-1").doesNotContain("fake-ccv-token-1")
            .doesNotContain("cardDataToken").doesNotContain("ccvToken").doesNotContain(KEY);
    }

    // ── read-back ───────────────────────────────────────────────────────────────

    @Test
    void r1_confirmed_oneLedgerRow_eventFromKashier_idempotent_noTransactionAroundTheCall() {
        Stored s = store(TENANT_A);
        AtomicBoolean txOpen = new AtomicBoolean(true);
        when(kashier.byReference(s.ref)).thenAnswer(inv -> {
            txOpen.set(TransactionSynchronizationManager.isActualTransactionActive());
            return paid(s, 5000L);
        });
        assertThat(verifier.verify(s.id, TENANT_A)).isEqualTo(KashierWebhookVerifier.Result.CONFIRMED);
        assertThat(txOpen.get()).as("Kashier must be asked with no DB transaction open").isFalse();

        Map<String, Object> row = pg.queryForMap("SELECT * FROM billing_webhook_events WHERE id = ?", s.id);
        assertThat(row.get("verify_result")).isEqualTo("confirmed");
        assertThat(row.get("verified_at")).isNotNull();
        assertThat(row.get("event")).isEqualTo("pay");
        assertThat(ledger(s.id)).containsExactly("webhook_verified:confirmed");

        // re-run (retry / sweeper / duplicate job): nothing more
        assertThat(verifier.verify(s.id, TENANT_A)).isNull();
        assertThat(ledger(s.id)).hasSize(1);
        verify(kashier, times(1)).byReference(s.ref);
    }

    @Test
    void r2_mismatch_amountDiffers() {
        Stored s = store(TENANT_A);
        when(kashier.byReference(s.ref)).thenReturn(paid(s, 4900L));
        assertThat(verifier.verify(s.id, TENANT_A)).isEqualTo(KashierWebhookVerifier.Result.MISMATCH);
        assertThat(result(s.id)).isEqualTo("mismatch");
        assertThat(ledger(s.id)).containsExactly("webhook_mismatch:mismatch");
        assertThat(pg.queryForObject("SELECT details->'fields' ->> 0 FROM billing_events WHERE details->>'webhook_event_id' = ?",
            String.class, s.id.toString())).isEqualTo("amount");
        assertThat(verifier.verify(s.id, TENANT_A)).isNull();
        assertThat(ledger(s.id)).hasSize(1);
    }

    @Test
    void r3_notFound() {
        Stored s = store(TENANT_A);
        when(kashier.byReference(s.ref)).thenReturn(new OrderLookup(LookupOutcome.NOT_FOUND, null));
        assertThat(verifier.verify(s.id, TENANT_A)).isEqualTo(KashierWebhookVerifier.Result.NOT_FOUND);
        assertThat(result(s.id)).isEqualTo("not_found");
        assertThat(ledger(s.id)).containsExactly("webhook_mismatch:not_found");
        verifier.verify(s.id, TENANT_A);
        assertThat(ledger(s.id)).hasSize(1);
    }

    @Test
    void r4_ambiguous() {
        Stored s = store(TENANT_A);
        when(kashier.byReference(s.ref)).thenReturn(new OrderLookup(LookupOutcome.AMBIGUOUS, null));
        assertThat(verifier.verify(s.id, TENANT_A)).isEqualTo(KashierWebhookVerifier.Result.AMBIGUOUS);
        assertThat(result(s.id)).isEqualTo("ambiguous");
        assertThat(ledger(s.id)).containsExactly("webhook_mismatch:ambiguous");
        verifier.verify(s.id, TENANT_A);
        assertThat(ledger(s.id)).hasSize(1);
    }

    @Test
    void r5_kashierUnreachable_staysPending_noLedgerRow_throwsForJobRunrRetry() {
        Stored s = store(TENANT_A);
        when(kashier.byReference(s.ref)).thenThrow(
            new KashierException("getOrderByReference", KashierException.Kind.AMBIGUOUS, 503, "server_error"));
        assertThatThrownBy(() -> verifier.verify(s.id, TENANT_A)).isInstanceOf(KashierException.class);
        assertThat(result(s.id)).isEqualTo("pending");
        assertThat(ledger(s.id)).isEmpty();
    }

    @Test
    void r6_readBackNeverTouchesSubscriptionsPeriodsOrAttempts() {
        Stored s = store(TENANT_A);
        when(kashier.byReference(s.ref)).thenReturn(paid(s, 5000L));
        long before = otherBillingRows();
        verifier.verify(s.id, TENANT_A);
        assertThat(otherBillingRows()).isEqualTo(before);
    }

    // ── sweeper ─────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void s1_sweeper_reEnqueuesOnlyStalePending() throws Exception {
        pg.update("UPDATE billing_webhook_events SET verify_result = 'ambiguous', verified_at = now() "
            + "WHERE verify_result = 'pending'");                       // other tests' leftovers out of the way
        Stored stale = store(TENANT_B);
        Stored fresh = store(TENANT_A);
        pg.update("UPDATE billing_webhook_events SET received_at = now() - interval '11 minutes' WHERE id = ?", stale.id);
        clearInvocations(jobScheduler);

        KashierWebhookSweepJob sweep = new KashierWebhookSweepJob(kashierProvider,
            new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"), appJdbc, txm, jobScheduler);
        assertThat(sweep.sweep()).isEqualTo(1);
        ArgumentCaptor<IocJobLambda> job = ArgumentCaptor.forClass(IocJobLambda.class);
        verify(jobScheduler, times(1)).enqueue(job.capture());
        KashierWebhookVerifyJob target = mock(KashierWebhookVerifyJob.class);
        job.getValue().accept(target);
        verify(target).verify(stale.id, TENANT_B);
        assertThat(fresh.id).isNotNull();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    record Stored(UUID id, String ref, String tx) {}

    /** A real delivery through the HTTP path. */
    Stored store(UUID tenant) {
        String ref = ref(tenant);
        String tx = tx();
        ObjectNode body = fixture("webhook-pay-success", ref, tx);
        assertThat(post(body.toString(), sign(KEY, body)).getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID id = pg.queryForObject("SELECT id FROM billing_webhook_events WHERE transaction_id = ?", UUID.class, tx);
        return new Stored(id, ref, tx);
    }

    static OrderLookup paid(Stored s, long amountMinor) {
        return new OrderLookup(LookupOutcome.FOUND, new OrderInfo(s.ref, "056aedc2-370e-49c0-bb09-73dd4f748432",
            "CAPTURED", amountMinor, "EGP", amountMinor, 0L,
            List.of(new OrderTransaction("pay", "SUCCESS", "00", s.tx, amountMinor))));
    }

    List<String> ledger(UUID eventId) {
        return pg.queryForList("SELECT type || ':' || (details->>'verify_result') FROM billing_events "
            + "WHERE details->>'webhook_event_id' = ? ORDER BY created_at", String.class, eventId.toString());
    }

    String result(UUID id) {
        return pg.queryForObject("SELECT verify_result FROM billing_webhook_events WHERE id = ?", String.class, id);
    }

    long otherBillingRows() {
        return pg.queryForObject("SELECT (SELECT count(*) FROM billing_subscriptions) + "
            + "(SELECT count(*) FROM billing_periods) + (SELECT count(*) FROM billing_charge_attempts)", Long.class);
    }

    int rows(String tx) {
        return pg.queryForObject("SELECT count(*) FROM billing_webhook_events WHERE transaction_id = ?",
            Integer.class, tx);
    }

    Integer appCount(UUID tenant, String tx) {
        return TenantContext.runAs(tenant, () -> new TransactionTemplate(txm).execute(s -> appJdbc.queryForObject(
            "SELECT count(*) FROM billing_webhook_events WHERE transaction_id = ?", Integer.class, tx)));
    }

    static String ref(UUID tenant) {
        return MerchantOrderIds.generate(tenant, UUID.randomUUID());
    }

    static String tx() {
        return "TX-" + UUID.randomUUID().toString().substring(0, 12);
    }

    static ObjectNode fixture(String name, String ref, String tx) {
        try {
            ObjectNode body = (ObjectNode) M.readTree(rawFixture(name));
            body.with("data").put("merchantOrderId", ref);
            body.with("data").put("transactionId", tx);
            return body;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String rawFixture(String name) throws Exception {
        try (InputStream in = KashierWebhookHttpAppUserTest.class.getResourceAsStream("/kashier/" + name + ".json")) {
            JsonNode f = M.readTree(in);
            return f.get("raw").asText();
        }
    }

    /** Independent re-implementation of Kashier's webhook signature (sorted signatureKeys, RFC 3986 values). */
    static String sign(String key, ObjectNode body) {
        JsonNode data = body.get("data");
        TreeSet<String> keys = new TreeSet<>();
        data.get("signatureKeys").forEach(k -> keys.add(k.asText()));
        List<String> parts = new ArrayList<>();
        for (String k : keys) {
            JsonNode v = data.get(k);
            if (v == null) continue;
            String s = v.isNumber() ? v.decimalValue().stripTrailingZeros().toPlainString() : v.asText();
            parts.add(enc(k) + "=" + enc(s));
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(String.join("&", parts).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String enc(String s) {
        StringBuilder out = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (Character.isLetterOrDigit(c) && c < 128 || c == '-' || c == '_' || c == '.' || c == '~') out.append((char) c);
            else out.append(String.format("%%%02X", c));
        }
        return out.toString();
    }

    String url() {
        return "http://localhost:" + port + KashierConfig.WEBHOOK_PATH;
    }

    HttpHeaders headers(String signature) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("user-agent", "KASHIER");
        if (signature != null) h.set("x-kashier-signature", signature);
        return h;
    }

    ResponseEntity<String> post(String body, String signature) {
        return rest.postForEntity(url(), new HttpEntity<>(body, headers(signature)), String.class);
    }

    static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) n++;
        return n;
    }
}
