package com.traceability.billing.kashier;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** Kashier S5 — the card expiry from the session read-back ({@code sourceOfFunds.expiryMonth / expiryYear}). */
class KashierSessionExpiryTest {

    @Test
    void e1_parse() {
        assertThat(KashierClient.expiry("06", "27")).containsExactly(6, 2027);
        assertThat(KashierClient.expiry("12", "2031")).containsExactly(12, 2031);
        assertThat(KashierClient.expiry("1", "30")).containsExactly(1, 2030);
        assertThat(KashierClient.expiry("13", "27")).isNull();
        assertThat(KashierClient.expiry("00", "27")).isNull();
        assertThat(KashierClient.expiry("xx", "27")).isNull();
        assertThat(KashierClient.expiry(null, "27")).isNull();
        assertThat(KashierClient.expiry("06", null)).isNull();
    }

    @Test
    void e2_recordedPaidSession_carriesTheExpiry() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] body = KashierFixtures.body("session-payment-paid").getBytes(StandardCharsets.UTF_8);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(body); }
            ex.close();
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            KashierClient c = new KashierClient(KashierClientTest.config(Duration.ofSeconds(2)), base, base);
            KashierClient.SessionPayment p = c.getSessionPayment("sess123");
            assertThat(p.status()).isEqualTo("PAID");
            assertThat(p.expMonth()).isEqualTo(6);
            assertThat(p.expYear()).isEqualTo(2027);
        } finally {
            server.stop(0);
        }
    }
}
