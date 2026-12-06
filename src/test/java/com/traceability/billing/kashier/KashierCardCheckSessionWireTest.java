package com.traceability.billing.kashier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.traceability.billing.checkout.BillingCardUpdateSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Change card — the wire shape of the 1.00 EGP card-check session. No new Kashier recording (approved 2026-12-06: no
 * spike re-run): the request must be the recorded first-payment session ({@code session-create-200}, the spike's E6
 * shape) with amount "1.00" and no customer email; the answer is that recording. Proven live by runbook T16.
 */
class KashierCardCheckSessionWireTest {

    private final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
    private HttpServer server;
    private KashierClient client;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = KashierFixtures.body("session-create-200").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(KashierFixtures.status("session-create-200"), out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
            ex.close();
        });
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        client = new KashierClient(new KashierConfig(KashierMode.TEST, "MID-1-2", "PAYKEY", "ksk_test_SECRET", 3_000_000,
                URI.create("https://api.traced.example/api/v1/billing/kashier/webhook"),
                URI.create("https://app.traced.example/billing/return"), Duration.ofSeconds(2), Duration.ofSeconds(2)),
                base, base);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void w1_cardCheckSession_isTheFirstPaymentShape_withAmountOnePound_noEmail() throws Exception {
        // Exactly what BillingCardUpdateService sends (amount from BillingCardUpdateSettings.AMOUNT_MINOR).
        KashierClient.Session s = client.createSession(new KashierClient.SessionRequest(
                KashierAmount.ofMinor(BillingCardUpdateSettings.AMOUNT_MINOR, 3_000_000), "trc-abc-def", "trcc-abc", null,
                Instant.now().plusSeconds(1800), "Traced card check"));
        assertThat(s.sessionUrl().getHost()).isEqualTo("payments.kashier.io");
        assertThat(bodies).hasSize(1);

        JsonNode b = new ObjectMapper().readTree(bodies.get(0));
        JsonNode spike = KashierFixtures.request("session-create-200").path("body");
        assertThat(keys(b)).isEqualTo(keys(spike));
        Set<String> agreement = keys(spike.path("agreement"));
        agreement.remove("numberOfPayments");
        assertThat(keys(b.path("agreement"))).isEqualTo(agreement);
        assertThat(b.path("amount").asText()).isEqualTo("1.00");
        assertThat(b.path("currency").asText()).isEqualTo("EGP");
        assertThat(b.path("saveCard").asText()).isEqualTo("forced");
        assertThat(b.path("interactionSource").asText()).isEqualTo("RECURRING");
        assertThat(b.path("enable3DS").asBoolean()).isTrue();
        assertThat(b.path("merchantOrderId").asText()).isEqualTo("trc-abc-def");
        assertThat(b.path("customer").path("reference").asText()).isEqualTo("trcc-abc");
        assertThat(b.path("customer").has("email")).isFalse();
        assertThat(b.has("manualCapture")).as("no authorise-only — the EGP 1 is captured and kept").isFalse();
        spike.fieldNames().forEachRemaining(k ->
                assertThat(b.get(k).getNodeType()).as(k).isEqualTo(spike.get(k).getNodeType()));
    }

    private static Set<String> keys(JsonNode n) {
        Set<String> out = new TreeSet<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }
}
