package com.traceability.billing.kashier;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Kashier S2 client against a real local HTTP server (port 0) answering with the responses RECORDED in the
 * 2026-11-30 test spike (scrubbed — {@link KashierFixtures}): request shapes against what the spike sent, the real
 * response shapes, classification, exactly one request per call (no retry), and no secret in any log line or
 * exception message.
 */
class KashierClientTest {

    static final String PAY_KEY = "PAYKEY-SECRET-VALUE";
    static final String SECRET = "ksk_test_SECRET-VALUE";
    static final String MID = "MID-1-2";
    static final String TOKEN = "LEAK-CDT-SESSION";
    static final String AGREEMENT = "LEAK-AGREEMENT-SESSION";

    record Req(String method, String pathAndQuery, Map<String, List<String>> headers, String body) {
        String header(String name) {
            for (var e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name)) return e.getValue().get(0);
            }
            return null;
        }
    }

    private final ObjectMapper m = new ObjectMapper();
    private HttpServer server;
    private final List<Req> requests = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicReference<String> body = new AtomicReference<>("{}");
    private final AtomicInteger delayMs = new AtomicInteger(0);
    private final AtomicReference<Boolean> drop = new AtomicReference<>(false);
    private KashierClient client;
    private ListAppender<ILoggingEvent> logs;
    private Logger logger;
    private Level oldLevel;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", ex -> {
            String b = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(new Req(ex.getRequestMethod(), ex.getRequestURI().getRawPath()
                    + (ex.getRequestURI().getRawQuery() == null ? "" : "?" + ex.getRequestURI().getRawQuery()),
                    Map.copyOf(ex.getRequestHeaders()), b));
            if (drop.get()) {   // close without any response
                ex.close();
                return;
            }
            if (delayMs.get() > 0) {
                try { Thread.sleep(delayMs.get()); } catch (InterruptedException ignored) { }
            }
            byte[] out = body.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            try {
                ex.sendResponseHeaders(status.get(), out.length == 0 ? -1 : out.length);
                if (out.length > 0) try (OutputStream os = ex.getResponseBody()) { os.write(out); }
            } catch (java.io.IOException ignored) { /* client already gave up */ }
            ex.close();
        });
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        client = new KashierClient(config(Duration.ofMillis(400)), base, base);

        logger = (Logger) LoggerFactory.getLogger(KashierClient.class);
        oldLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void stop() {
        logger.detachAppender(logs);
        logger.setLevel(oldLevel);
        server.stop(0);
    }

    static KashierConfig config(Duration readTimeout) {
        return new KashierConfig(KashierMode.TEST, MID, PAY_KEY, SECRET, 3_000_000,
                URI.create("https://api.traced.example/api/v1/billing/kashier/webhook"),
                URI.create("https://app.traced.example/billing/return"), Duration.ofSeconds(2), readTimeout);
    }

    private void respond(int s, String b) {
        status.set(s);
        body.set(b);
    }

    private JsonNode lastBody() throws Exception {
        return m.readTree(requests.get(requests.size() - 1).body());
    }

    private KashierClient.SessionRequest sessionRequest() {
        return new KashierClient.SessionRequest(KashierAmount.ofMinor(99_900), "tr-abc-1", "cust-77",
                "owner@example.com", Instant.now().plusSeconds(1800), "Traced Pro — monthly");
    }

    /** Answer with a recorded (scrubbed) Kashier response. */
    private void fixture(String name) {
        respond(KashierFixtures.status(name), KashierFixtures.body(name));
    }

    private static java.util.Set<String> keys(JsonNode n) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }

    private static JsonNode fixtureJson(String name) throws Exception {
        return new ObjectMapper().readTree(KashierFixtures.body(name));
    }

    private static final KashierClient.CardCredentials CARD = new KashierClient.CardCredentials(TOKEN, AGREEMENT);

    // ── session ──────────────────────────────────────────────────────────────

    @Test
    void k1_createSession_sameFieldsAsTheSpikesAcceptedRequest_onlyIdAndUrlReturned() throws Exception {
        fixture("session-create-200");
        JsonNode recorded = fixtureJson("session-create-200");
        KashierClient.Session s = client.createSession(sessionRequest());
        assertThat(s.sessionId()).isEqualTo(recorded.path("_id").asText());
        assertThat(s.sessionUrl()).isEqualTo(URI.create(recorded.path("sessionUrl").asText()));
        assertThat(s.sessionUrl().getHost()).isEqualTo("payments.kashier.io");
        assertThat(requests).hasSize(1);
        Req r = requests.get(0);
        JsonNode spike = KashierFixtures.request("session-create-200");
        assertThat(r.method()).isEqualTo(spike.path("method").asText());
        assertThat(r.pathAndQuery()).isEqualTo(spike.path("path").asText());
        assertThat(r.header("Authorization")).isEqualTo(SECRET);
        assertThat(r.header("api-key")).isEqualTo(PAY_KEY);
        JsonNode b = lastBody();
        assertThat(keys(b)).isEqualTo(keys(spike.path("body")));
        // S4 (approved 2026-12-01): numberOfPayments is left out — every other agreement key is the spike's.
        java.util.Set<String> spikeAgreement = new java.util.TreeSet<>(keys(spike.path("body").path("agreement")));
        assertThat(spikeAgreement.remove("numberOfPayments")).isTrue();
        assertThat(keys(b.path("agreement"))).isEqualTo(spikeAgreement);
        assertThat(b.path("agreement").has("numberOfPayments")).isFalse();
        assertThat(keys(b.path("customer"))).isEqualTo(keys(spike.path("body").path("customer")));
        assertThat(b.path("amount").asText()).isEqualTo("999.00").matches("^\\d+(\\.\\d{1,2})?$");   // Kashier's pattern
        assertThat(b.path("order").asText()).isEqualTo("tr-abc-1");
        assertThat(b.path("merchantOrderId").asText()).isEqualTo("tr-abc-1");
        assertThat(b.path("merchantId").asText()).isEqualTo(MID);
        assertThat(b.path("customer").path("reference").asText()).isEqualTo("cust-77");
        assertThat(b.path("saveCard").asText()).isEqualTo("forced");
        assertThat(b.path("interactionSource").asText()).isEqualTo("RECURRING");
        assertThat(b.path("enable3DS").asBoolean()).isTrue();
        assertThat(b.path("agreement").path("type").asText()).isEqualTo("RECURRING");
        assertThat(b.path("agreement").path("paymentFrequency").asText()).isEqualTo("MONTHLY");
        assertThat(b.path("agreement").path("maximumAmountPerPayment").asLong()).isEqualTo(30_000);
        assertThat(b.path("agreement").path("expiryDate").asText()).matches("\\d{4}-12-31");
        assertThat(b.path("serverWebhook").asText()).isEqualTo("https://api.traced.example/api/v1/billing/kashier/webhook");
        assertThat(b.path("merchantRedirect").asText()).isEqualTo("https://app.traced.example/billing/return");
        // every value type matches the spike's (strings stay strings, numbers numbers)
        spike.path("body").fieldNames().forEachRemaining(k ->
                assertThat(b.get(k).getNodeType()).as(k).isEqualTo(spike.path("body").get(k).getNodeType()));
    }

    @Test
    void k2_createSession_rejectedAndOddAnswers() {
        fixture("session-create-customer-missing-400");
        assertThatThrownBy(() -> client.createSession(sessionRequest()))
                .isInstanceOf(KashierException.class)
                .hasMessage("Kashier createSession REJECTED (HTTP 400, code customer_required)");
        respond(200, "{\"_id\":\"abc\",\"sessionUrl\":\"https://evil.example/x\"}");
        assertThatThrownBy(() -> client.createSession(sessionRequest())).isInstanceOf(KashierException.class)
                .satisfies(e -> assertThat(((KashierException) e).kind()).isEqualTo(KashierException.Kind.AMBIGUOUS));
        respond(200, "{\"sessionUrl\":\"https://payments.kashier.io/x\"}");
        assertThatThrownBy(() -> client.createSession(sessionRequest())).isInstanceOf(KashierException.class);
        assertThatThrownBy(() -> client.createSession(new KashierClient.SessionRequest(KashierAmount.ofMinor(100),
                "r", "c", null, Instant.now().minusSeconds(1), null))).isInstanceOf(IllegalArgumentException.class);
        assertThat(requests).hasSize(3);
    }

    @Test
    void k3_getSessionPayment_paid_tokenAndAgreementFromSourceOfFunds() throws Exception {
        fixture("session-payment-paid");
        JsonNode d = fixtureJson("session-payment-paid").path("data");
        KashierClient.SessionPayment p = client.getSessionPayment(d.path("sessionId").asText());
        JsonNode spike = KashierFixtures.request("session-payment-paid");
        assertThat(requests.get(0).method()).isEqualTo("GET");
        assertThat(requests.get(0).pathAndQuery()).isEqualTo(spike.path("path").asText());
        assertThat(requests.get(0).header("Authorization")).isEqualTo(SECRET);
        assertThat(p.status()).isEqualTo("PAID");
        assertThat(p.amountMinor()).isEqualTo(100);                       // whole EGP 1 → 100 piastres
        assertThat(p.merchantOrderId()).isEqualTo("spike-e6-001");
        assertThat(p.kashierOrderId()).isEqualTo(d.path("orderId").asText());
        assertThat(p.transactionId()).isEqualTo(d.path("targetTransactionId").asText());
        assertThat(p.cardBrand()).isEqualTo("Visa");
        assertThat(p.cardLast4()).isEqualTo("0002");
        assertThat(p.credentials().cardToken()).isEqualTo(d.path("sourceOfFunds").path("cardDataToken").asText());
        assertThat(p.credentials().agreementId())
                .isEqualTo(d.path("sourceOfFunds").path("agreement").path("id").asText());
        assertThat(p.toString()).doesNotContain(p.credentials().cardToken())
                .doesNotContain(p.credentials().agreementId());
        assertThatThrownBy(() -> client.getSessionPayment("../orders")).isInstanceOf(IllegalArgumentException.class);
        assertThat(requests).hasSize(1);
    }

    @Test
    void k3b_getSessionPayment_failedSave_pending_noCredentials() throws Exception {
        fixture("session-payment-failed-save-pending");
        JsonNode d = fixtureJson("session-payment-failed-save-pending").path("data");
        assertThat(d.path("sourceOfFunds").path("cardDataToken").isTextual()).isTrue();   // Kashier still issued one
        KashierClient.SessionPayment p = client.getSessionPayment(d.path("sessionId").asText());
        assertThat(p.status()).isEqualTo("PENDING");
        assertThat(p.credentials()).isNull();
        assertThat(p.amountMinor()).isEqualTo(500);
    }

    // ── pay with token ───────────────────────────────────────────────────────

    @Test
    void k4_payWithToken_contauthSuccess_shapeAsTheSpike_kashierHashOnly() throws Exception {
        fixture("pay-contauth-success-200");
        JsonNode resp = fixtureJson("pay-contauth-success-200").path("response");
        KashierClient.PaymentResult r = client.payWithToken("tr-abc-2", KashierAmount.ofMinor(99_900), CARD, "cust-77");
        assertThat(r.outcome()).isEqualTo(KashierClient.Outcome.SUCCEEDED);
        assertThat(r.status()).isEqualTo("CAPTURED");
        assertThat(r.code()).isEqualTo("00");
        assertThat(r.kashierOrderId()).isEqualTo(resp.path("orderId").asText());
        assertThat(r.transactionId()).isEqualTo(resp.path("transactionId").asText());
        JsonNode spike = KashierFixtures.request("pay-contauth-success-200");
        Req q = requests.get(0);
        assertThat(q.method()).isEqualTo("POST");
        assertThat(q.pathAndQuery()).isEqualTo(spike.path("path").asText());
        assertThat(q.header("Authorization")).isNull();                  // the spike sent Kashier-Hash only
        assertThat(q.header("Kashier-Hash")).isEqualTo(KashierSignatures.orderHashWithCustomer(PAY_KEY, MID,
                "tr-abc-2", KashierAmount.ofMinor(99_900), "EGP", "cust-77"));
        JsonNode b = lastBody();
        JsonNode sb = spike.path("body");
        assertThat(keys(b)).isEqualTo(keys(sb));
        assertThat(keys(b.path("paymentMethod").path("card"))).isEqualTo(keys(sb.path("paymentMethod").path("card")));
        assertThat(keys(b.path("reconciliation"))).isEqualTo(keys(sb.path("reconciliation")));
        assertThat(keys(sb.path("order"))).containsAll(keys(b.path("order")));
        assertThat(b.path("apiOperation").asText()).isEqualTo("PAY");
        assertThat(b.path("interactionSource").asText()).isEqualTo("CONTAUTH");
        assertThat(b.path("order").path("reference").asText()).isEqualTo("tr-abc-2");
        assertThat(b.path("order").path("amount").asText()).isEqualTo("999.00");
        assertThat(b.path("paymentMethod").path("type").asText()).isEqualTo("CARD");
        assertThat(b.path("paymentMethod").path("card").path("cardToken").asText()).isEqualTo(TOKEN);
        assertThat(b.path("paymentMethod").path("card").path("agreement").path("id").asText()).isEqualTo(AGREEMENT);
        assertThat(b.path("paymentMethod").path("card").path("enable3DS").asBoolean(true)).isFalse();
        assertThat(b.path("customer").path("reference").asText()).isEqualTo("cust-77");
        assertThat(b.path("reconciliation").path("webhookUrl").asText())
                .isEqualTo("https://api.traced.example/api/v1/billing/kashier/webhook");
    }

    private KashierClient.PaymentResult payWith(int s, String b) {
        requests.clear();
        respond(s, b);
        KashierClient.PaymentResult r = client.payWithToken("tr-x", KashierAmount.ofMinor(1_000), CARD, "cust-77");
        assertThat(requests).as("exactly one request for HTTP %s", s).hasSize(1);
        return r;
    }

    private KashierClient.PaymentResult payFixture(String name) {
        return payWith(KashierFixtures.status(name), KashierFixtures.body(name));
    }

    /** The recorded success with response.status / result / code replaced. */
    private static String success(String status, String result, String code) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode n =
                (com.fasterxml.jackson.databind.node.ObjectNode) fixtureJson("pay-contauth-success-200");
        com.fasterxml.jackson.databind.node.ObjectNode r = (com.fasterxml.jackson.databind.node.ObjectNode) n.get("response");
        r.put("status", status);
        r.put("result", result);
        r.put("transactionResponseCode", code);
        return n.toString();
    }

    @Test
    void k5_payClassification_recordedAnswers_exactlyOneRequestEach() throws Exception {
        assertThat(payFixture("pay-contauth-success-200").outcome()).isEqualTo(KashierClient.Outcome.SUCCEEDED);
        KashierClient.PaymentResult rec1 = payFixture("pay-recurring-missing-days-400");
        assertThat(rec1.outcome()).isEqualTo(KashierClient.Outcome.DECLINED);
        assertThat(rec1.code()).isEqualTo("agreement_incomplete");
        KashierClient.PaymentResult rec2 = payFixture("pay-recurring-failed-order-400");
        assertThat(rec2.outcome()).isEqualTo(KashierClient.Outcome.DECLINED);
        assertThat(rec2.code()).isEqualTo("INVALID_REQUEST");
        assertThat(rec2.status()).isEqualTo("FAILURE");
        assertThat(rec2.kashierOrderId()).isNotNull();
        KashierClient.PaymentResult replay = payFixture("pay-replayed-failure-400");
        assertThat(replay.outcome()).isEqualTo(KashierClient.Outcome.DECLINED);
        KashierClient.PaymentResult paid = payFixture("pay-already-paid-400");   // the reference WAS charged
        assertThat(paid.outcome()).isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        assertThat(paid.code()).isEqualTo("already_paid");
        KashierClient.PaymentResult small = payFixture("pay-amount-too-small-400");
        assertThat(small.outcome()).isEqualTo(KashierClient.Outcome.DECLINED);
        assertThat(small.code()).isEqualTo("amount_too_small");
        KashierClient.PaymentResult deleted = payFixture("pay-deleted-token-400");
        assertThat(deleted.outcome()).isEqualTo(KashierClient.Outcome.DECLINED);
        assertThat(deleted.code()).isEqualTo("invalid_card");

        // unrecorded but specified outcomes, on the recorded shape
        assertThat(payWith(500, KashierFixtures.body("refund-no-amount-500")).outcome())
                .isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        assertThat(payWith(502, "").outcome()).isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        assertThat(payWith(200, "not json").outcome()).isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        assertThat(payWith(200, "").outcome()).isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        for (String st : List.of("PENDING", "SUBMITTED", "UNKNOWN", "TIMED_OUT")) {
            assertThat(payWith(200, success(st, "SUCCESS", "00")).outcome()).as(st)
                    .isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        }
        assertThat(payWith(200, success("FAILURE", "FAILURE", "k_timeout")).outcome())
                .isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        assertThat(payWith(200, success("CAPTURED", "SUCCESS", "05")).outcome())
                .isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        assertThat(payWith(200, success("FAILURE", "FAILURE", "51")).outcome())
                .isEqualTo(KashierClient.Outcome.DECLINED);
        assertThat(payWith(200, success("REFUNDED", "SUCCESS", "00")).outcome())   // not a pay status
                .isEqualTo(KashierClient.Outcome.AMBIGUOUS);
    }

    @Test
    void k6_timeout_isAmbiguous_oneRequest_everyOperation() {
        delayMs.set(1_500);   // read timeout is 400 ms
        fixture("pay-contauth-success-200");
        assertThat(client.payWithToken("tr-t", KashierAmount.ofMinor(1_000), CARD, "c").outcome())
                .isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        assertThat(requests).hasSize(1);
        assertThat(client.refund("ord-9", KashierAmount.ofMinor(1_000), null).outcome())
                .isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        assertThat(requests).hasSize(2);
        assertThatThrownBy(() -> client.createSession(sessionRequest())).isInstanceOf(KashierException.class)
                .satisfies(e -> assertThat(((KashierException) e).kind()).isEqualTo(KashierException.Kind.AMBIGUOUS));
        assertThat(requests).hasSize(3);
        assertThatThrownBy(() -> client.getOrderByReference("tr-t")).isInstanceOf(KashierException.class);
        assertThat(requests).hasSize(4);
        assertThatThrownBy(() -> client.getSessionPayment("s1")).isInstanceOf(KashierException.class);
        assertThat(requests).hasSize(5);
        assertThat(client.deleteToken(TOKEN, "c").outcome()).isEqualTo(KashierClient.DeleteOutcome.AMBIGUOUS);
        assertThat(requests).hasSize(6);
    }

    @Test
    void k7_connectionRefused_isNotSent() throws Exception {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) { closedPort = s.getLocalPort(); }
        URI dead = URI.create("http://127.0.0.1:" + closedPort);
        KashierClient c = new KashierClient(config(Duration.ofMillis(400)), dead, dead);
        assertThat(c.payWithToken("tr-n", KashierAmount.ofMinor(1_000), CARD, "c").outcome())
                .isEqualTo(KashierClient.Outcome.NOT_SENT);
        assertThat(c.refund("ord-9", KashierAmount.ofMinor(1_000), null).outcome())
                .isEqualTo(KashierClient.Outcome.NOT_SENT);
        assertThat(c.deleteToken(TOKEN, "c").outcome()).isEqualTo(KashierClient.DeleteOutcome.NOT_SENT);
        assertThatThrownBy(() -> c.createSession(sessionRequest()))
                .satisfies(e -> assertThat(((KashierException) e).kind()).isEqualTo(KashierException.Kind.NOT_SENT));
    }

    @Test
    void k8_connectionDroppedWithoutAnswer_isAmbiguous_neverResent() {
        drop.set(true);
        assertThat(client.payWithToken("tr-d", KashierAmount.ofMinor(1_000), CARD, "c").outcome())
                .isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        assertThat(requests).hasSize(1);
        assertThat(client.refund("ord-9", KashierAmount.ofMinor(1_000), null).outcome())
                .isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        assertThat(requests).hasSize(2);
    }

    // ── refund ───────────────────────────────────────────────────────────────

    @Test
    void k9_refund_alwaysSendsAmount_recorded500IsAmbiguous_recordedSuccess() throws Exception {
        String orderId = fixtureJson("refund-success-200").path("response").path("orderId").asText();
        fixture("refund-success-200");
        KashierClient.PaymentResult ok = client.refund(orderId, KashierAmount.ofMinor(100), "plan downgrade");
        assertThat(ok.outcome()).isEqualTo(KashierClient.Outcome.SUCCEEDED);
        assertThat(ok.status()).isEqualTo("REFUNDED");
        JsonNode spike = KashierFixtures.request("refund-success-200");
        Req r = requests.get(0);
        assertThat(r.method()).isEqualTo("PUT");
        assertThat(r.pathAndQuery()).isEqualTo(spike.path("path").asText());
        assertThat(r.header("Authorization")).isEqualTo(SECRET);
        JsonNode b = lastBody();
        assertThat(keys(b)).isEqualTo(keys(spike.path("body")));
        assertThat(b.path("apiOperation").asText()).isEqualTo("REFUND");
        assertThat(b.path("transaction").path("amount").isNumber()).isTrue();          // as the spike: a number
        assertThat(b.path("transaction").path("amount").decimalValue()).isEqualByComparingTo("1.00");

        fixture("refund-no-amount-500");
        KashierClient.PaymentResult amb = client.refund(orderId, KashierAmount.ofMinor(500), null);
        assertThat(amb.outcome()).isEqualTo(KashierClient.Outcome.AMBIGUOUS);
        assertThat(amb.code()).isEqualTo("server_error");
        assertThat(requests).hasSize(2);
        assertThat(lastBody().path("transaction").path("amount").decimalValue()).isEqualByComparingTo("5.00");

        assertThatThrownBy(() -> client.refund(orderId, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.refund("ord/../x", KashierAmount.ofMinor(500), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(requests).hasSize(2);
    }

    // ── order lookup ─────────────────────────────────────────────────────────

    @Test
    void k10_getOrderByReference_recordedPaidFailedPartialEmpty() throws Exception {
        fixture("orders-search-paid");
        JsonNode paidOrder = fixtureJson("orders-search-paid").path("data").get(0);
        KashierClient.OrderLookup l = client.getOrderByReference("spike-e3-contauth-1");
        assertThat(requests.get(0).method()).isEqualTo("GET");
        assertThat(requests.get(0).pathAndQuery()).isEqualTo("/v3/payment/orders?search=spike-e3-contauth-1&limit=50");
        assertThat(requests.get(0).header("Authorization")).isEqualTo(SECRET);
        assertThat(l.outcome()).isEqualTo(KashierClient.LookupOutcome.FOUND);
        assertThat(l.order().status()).isEqualTo("CAPTURED");
        assertThat(l.order().kashierOrderId()).isEqualTo(paidOrder.path("orderId").asText())
                .isNotEqualTo(paidOrder.path("_id").asText());
        assertThat(l.order().amountMinor()).isEqualTo(5_000);
        assertThat(l.order().capturedMinor()).isEqualTo(5_000);
        assertThat(l.order().refundedMinor()).isZero();
        assertThat(l.order().transactions()).anySatisfy(t -> {
            assertThat(t.operation()).isEqualTo("pay");
            assertThat(t.status()).isEqualTo("SUCCESS");
            assertThat(t.code()).isEqualTo("00");
        });

        fixture("orders-search-failed");
        KashierClient.OrderLookup f = client.getOrderByReference("spike-e3-recurring-2");
        assertThat(f.outcome()).isEqualTo(KashierClient.LookupOutcome.FOUND);
        assertThat(f.order().status()).isEqualTo("FAILED");
        assertThat(f.order().capturedMinor()).isZero();
        assertThat(f.order().transactions()).anySatisfy(t -> {
            assertThat(t.status()).isEqualTo("FAILURE");
            assertThat(t.code()).isEqualTo("INVALID_REQUEST");
        });

        // Kashier's search is partial: "spike-e5-amt-1" returned 4 orders (…-1, …-10001, …-10_05, …-10_51)
        fixture("orders-search-partial-match");
        assertThat(fixtureJson("orders-search-partial-match").path("data")).hasSize(4);
        KashierClient.OrderLookup p = client.getOrderByReference("spike-e5-amt-1");
        assertThat(p.outcome()).isEqualTo(KashierClient.LookupOutcome.FOUND);
        assertThat(p.order().merchantOrderId()).isEqualTo("spike-e5-amt-1");
        assertThat(p.order().amountMinor()).isEqualTo(100);
        assertThat(client.getOrderByReference("spike-e5-amt-10").outcome())
                .isEqualTo(KashierClient.LookupOutcome.NOT_FOUND);

        fixture("orders-search-empty");
        assertThat(client.getOrderByReference("spike-e8-after-delete-1").outcome())
                .isEqualTo(KashierClient.LookupOutcome.NOT_FOUND);

        // two exact matches, or a cut-short search with no exact one → AMBIGUOUS
        com.fasterxml.jackson.databind.node.ObjectNode dup =
                (com.fasterxml.jackson.databind.node.ObjectNode) fixtureJson("orders-search-paid");
        ((com.fasterxml.jackson.databind.node.ArrayNode) dup.get("data")).add(dup.get("data").get(0).deepCopy());
        respond(200, dup.toString());
        assertThat(client.getOrderByReference("spike-e3-contauth-1").outcome())
                .isEqualTo(KashierClient.LookupOutcome.AMBIGUOUS);
        com.fasterxml.jackson.databind.node.ObjectNode cut =
                (com.fasterxml.jackson.databind.node.ObjectNode) fixtureJson("orders-search-partial-match");
        ((com.fasterxml.jackson.databind.node.ObjectNode) cut.get("pagination")).put("total", 120);
        respond(200, cut.toString());
        assertThat(client.getOrderByReference("spike-e5-amt-1x").outcome())
                .isEqualTo(KashierClient.LookupOutcome.AMBIGUOUS);
        assertThat(requests).hasSize(7);
    }

    // ── tokens ───────────────────────────────────────────────────────────────

    @Test
    void k11_deleteToken_shapeAsTheSpike() {
        fixture("delete-token-200");
        JsonNode spike = KashierFixtures.request("delete-token-200");
        String token = spike.path("path").asText().substring("/v3/cards/tokens/".length());
        assertThat(client.deleteToken(token, "spike-cust-6").outcome()).isEqualTo(KashierClient.DeleteOutcome.DELETED);
        Req r = requests.get(0);
        assertThat(r.method()).isEqualTo("DELETE");
        assertThat(r.pathAndQuery()).isEqualTo("/v3/cards/tokens/" + token
                + "?customerReference=spike-cust-6&merchantId=" + MID);
        assertThat(spike.path("query").asText()).startsWith("customerReference=spike-cust-6&merchantId=");
        assertThat(r.header("Authorization")).isEqualTo(SECRET);
        assertThat(r.header("Kashier-Hash")).isEqualTo(KashierSignatures.tokenHash(PAY_KEY, MID, "spike-cust-6"));
        respond(400, "{\"status\":\"FAILURE\",\"error\":{\"cause\":\"Invalid Card Details\"}}");
        KashierClient.DeleteResult rej = client.deleteToken(token, "spike-cust-6");
        assertThat(rej.outcome()).isEqualTo(KashierClient.DeleteOutcome.REJECTED);
        assertThat(rej.code()).isEqualTo("invalid_card");
        assertThat(requests).hasSize(2);
    }

    // ── guards ───────────────────────────────────────────────────────────────

    @Test
    void k12_refusesInsideATransaction_nothingSent() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> client.payWithToken("tr-x", KashierAmount.ofMinor(1_000), CARD, "c"))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client.getOrderByReference("tr-x")).isInstanceOf(IllegalStateException.class);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertThat(requests).isEmpty();
    }

    /** Every recorded response through every operation (success and error paths): no secret in a log line or exception. */
    @Test
    void k13_noSecretInLogsOrExceptions_recordedResponses() {
        List<String> messages = new ArrayList<>();
        for (String f : KashierFixtures.ALL) {
            fixture(f);
            try { client.createSession(sessionRequest()); } catch (KashierException e) { messages.add(e.getMessage()); }
            try { client.getSessionPayment("s1"); } catch (KashierException e) { messages.add(e.getMessage()); }
            try { client.getOrderByReference("spike-e3-contauth-1"); } catch (KashierException e) { messages.add(e.getMessage()); }
            messages.add(client.payWithToken("tr-x", KashierAmount.ofMinor(1_000), CARD, "cust-77").toString());
            messages.add(client.refund("ord-9", KashierAmount.ofMinor(1_000), null).toString());
            messages.add(client.deleteToken(TOKEN, "cust-77").toString());
            respond(503, KashierFixtures.body(f));
            try { client.getSessionPayment("s1"); } catch (KashierException e) { messages.add(e.getMessage()); }
            respond(400, KashierFixtures.body(f));
            try { client.createSession(sessionRequest()); } catch (KashierException e) { messages.add(e.getMessage()); }
        }
        assertThat(logs.list).anySatisfy(e -> assertThat(e.getLevel()).isEqualTo(Level.DEBUG));   // bodies were logged
        logs.list.forEach(e -> messages.add(e.getFormattedMessage()));
        assertThat(messages).hasSizeGreaterThan(100);
        List<String> secrets = new ArrayList<>(KashierFixtures.secrets());
        secrets.addAll(List.of(PAY_KEY, SECRET, TOKEN, AGREEMENT));
        for (String msg : messages) {
            for (String s : secrets) assertThat(msg).as("leak of %s", s).doesNotContain(s);
        }
    }
}
